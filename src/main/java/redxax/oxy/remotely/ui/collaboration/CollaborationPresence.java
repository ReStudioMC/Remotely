package redxax.oxy.remotely.ui.collaboration;

import com.google.gson.JsonObject;
import com.google.gson.JsonElement;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.collaboration.CollaborationService;
import restudio.rebase.collaboration.CollaborationRoom;
import java.util.function.Function;
import java.util.Collections;
import restudio.rescreen.ui.collaboration.CollaborationPresentation;
import restudio.rebase.collaboration.CollaborationService.Presence;
import restudio.rebase.collaboration.CollaborationService.Identity;
import restudio.rebase.collaboration.ServerCollaborationModels.Participant;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.widgets.CollaborationBadge;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.TabsManager;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.util.JsonTreeParser;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.IdentityHashMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CollaborationPresence implements AutoCloseable {
    private final RemotelyClient client;
    private final CollaborationComposition composition;
    private final CollaborationFollow follow;
    private final CollaborationAvatarResolver avatars = new CollaborationAvatarResolver();
    private final CollaborationRoom<Publication> room;
    private final Runnable presentationListener = () -> ScreenManager.getInstance().execute(this::presentationChanged);
    private final Map<CollaborationService, Source> sources = new IdentityHashMap<>();
    private final Map<Screen, Page> pages = new WeakHashMap<>();
    private final Map<RemoteFileSystemProvider, FileLocations> fileLocations = new WeakHashMap<>();
    private final Map<ReSyncFlowClient, FollowSession> reSyncSessions = new WeakHashMap<>();
    private record FollowSession(long revision, int generation, Object target, String session) { }
    private Map<String, CollaborationService> observed = Map.of();
    private Map<String, List<Participant>> observedParticipants = Map.of();
    private Map<Object, Map<String, Member>> reSyncAliases = Map.of();
    private List<Visit> visits = List.of();
    private List<Visit> followers = List.of();
    private List<Member> members = List.of();
    private Page publicationPage;
    private boolean dirty;
    private boolean selectionDirty;
    private boolean closed;
    private String followed = "";
    private String followedName = "";
    private boolean following;
    private CollaborationLocation destination;
    private Source destinationSource;
    private Object destinationTarget;
    private long retryAt;
    private Async<Void> navigation;
    private int navigationFailures;
    private boolean navigationWarning;
    private long generation;
    private long revision;
    private long avatarRevision = -1;
    private String account;

    public CollaborationPresence(RemotelyClient client, CollaborationComposition composition) {
        this.client = client;
        this.composition = composition;
        room = new CollaborationRoom<>(ScreenManager.getInstance()::execute, () -> { selectionDirty = true; FrameSchedule.request(); }, context -> new PublicationDecoder(), composition.scheduler()::execute);
        ScreenManager.getInstance().addPresentationListener(presentationListener);
        room.demand(ScreenManager.getInstance().presentationActive());
        account = composition.accountAuthority().get();
        follow = new CollaborationFollow(client, composition, screen -> {
            Page page = pages.get(screen);
            return page == null ? null : page.view;
        });
    }

    public String following() { return following ? followed : ""; }

    public String reSyncSession(ReSyncFlowClient source) {
        if (!following || source == null) return "";
        Object target = composition.reSyncTarget(source);
        int generation = source.collaborationGeneration();
        FollowSession resident = reSyncSessions.get(source);
        if (resident != null && resident.revision() == revision && resident.generation() == generation && resident.target() == target) return resident.session();
        String server = resource(target);
        String session = "";
        for (Visit visit : visits) {
            if (!followed.equals(principal(visit.source, visit.entry))) continue;
            if (visit.source.target == source) { session = visit.entry.presence.sessionId(); break; }
            if (sameRoom(server, visit.entry.location.serverId())) { session = visit.entry.reSyncSession; break; }
        }
        reSyncSessions.put(source, new FollowSession(revision, generation, target, session));
        return session;
    }

    public boolean follows(CollaborationService service, Presence presence) {
        if (closed || !following || presence == null) return false;
        Source source = sources.get(service);
        Entry entry = source == null ? null : source.entries.get(presence.sessionId());
        return entry != null && entry.presence.identity() != null && followed.equals(principal(source, entry))
                && visits.stream().anyMatch(visit -> visit.source == source && visit.entry == entry);
    }

    public CollaborationLocation fileLocation(Object target, RemoteFileSystemProvider provider, RemotePath path, boolean editor) {
        if (provider == null || path == null) return null;
        String server = resource(target);
        if (server.isBlank()) server = Objects.requireNonNullElse(provider.getMetadata("serverId"), "");
        if (server.isBlank()) return null;
        String type = Objects.requireNonNullElse(provider.getMetadata("type"), "");
        String rootPath = "";
        if (!"COLLABORATION".equalsIgnoreCase(type) && !"RESTUDIO".equalsIgnoreCase(type)) {
            if (target == null) return null;
            rootPath = host().identity(target).path();
            if (rootPath == null || rootPath.isBlank()) return null;
        }
        FileLocations resident = fileLocations.get(provider);
        if (resident == null || !resident.server.equals(server) || !resident.rootStamp.equals(rootPath) || !resident.type.equals(type)) {
            resident = new FileLocations(server, type, rootPath);
            fileLocations.put(provider, resident);
        }
        FileLocations owner = resident;
        FilePaths paths = owner.paths.computeIfAbsent(path, owner::resolve);
        return editor ? paths.editor : paths.explorer;
    }

    public String resource(Object target) {
        if (target == null) return "";
        for (Source source : sources.values()) if (source.external && source.target == target) return source.server;
        String direct = host().collaborationServiceId(target);
        return direct == null || direct.isBlank() ? composition.cursorResource(target) : direct;
    }

    public Object target(String roomId) {
        Object target = composition.cursorTarget(roomId);
        if (target != null) return target;
        for (Source source : sources.values()) if (source.server.equals(roomId) && source.target != null && source.service.channel().available()
                && (source.external || roomId.equals(host().collaborationServiceId(source.target)))) return source.target;
        return null;
    }

    public void observe(Screen screen, List<CollaborationCursors.Channel> channels) {
        if (channels == null) return;
        for (CollaborationCursors.Channel channel : channels) {
            if (channel == null || channel.service() == null || channel.target() == null) continue;
            watch(channel.roomId(), channel.service(), channel.target(), channel.id(), channel.issuer(), channel.presentation(), true);
        }
    }

    public boolean presents(CollaborationService service) {
        Source source = sources.get(service);
        return source == null || source.presentation;
    }

    public boolean overridesReSyncCursor(ReSyncFlowClient client, String session) {
        return overridesReSyncCursor(client, session, null);
    }

    public boolean overridesReSyncCursor(ReSyncFlowClient client, String session, Screen graph) {
        if (closed || client == null || session == null || session.isBlank()) return false;
        Presence nativePresence = client.collaboration().navigation().presence(session);
        if (nativePresence == null || !nativePresence.active()) return false;
        Object target = composition.reSyncTarget(client);
        String resource = target == client ? "" : resource(target);
        long now = System.currentTimeMillis();
        for (Source source : sources.values()) {
            if (!source.presentation || source.target instanceof ReSyncFlowClient || !source.available
                || source.serviceGeneration != source.service.generation()
                || !(source.server.equals(resource) && !resource.isBlank() || roomTarget(source) == target)) continue;
            CursorMirror mirror = source.reSyncMirrors.get(session);
            if (mirror != null && now < mirror.expiresAt() && mirror.view().equals(nativePresence.viewId())
                    && (graph == null || mirror.graph() && graph.collaborationScope().equals(mirror.scope())
                        && graph.collaborationScopeKey().equals(mirror.scopeKey()))) return true;
        }
        return false;
    }

    public void observe(Object target) {
        if (target == null) return;
        if (target instanceof ReSyncFlowClient source) {
            String server = source.getServerId();
            int generation = source.collaborationGeneration();
            if (source.isConnectedState() && source.handshakeObservation().authenticated() && source.collaboration().current(server, generation)) {
                watch(server, source.collaboration().navigation(), source, "resync:" + server + ':' + generation, "resync:" + server, false, true);
            }
            return;
        }
        for (Source source : sources.values()) if (source.external && source.target == target && !source.admitted.issuer().startsWith("reactor:")) return;
        String direct = host().collaborationServiceId(target);
        CollaborationService service = direct == null || direct.isBlank() ? null : host().collaborationService(target);
        for (Source source : List.copyOf(sources.values())) {
            if (source.target == target && source.admitted.issuer().startsWith("reactor:") && source.service != service) remove(source);
        }
        if (service != null) watch(direct, service, target, "reactor:" + direct, "reactor:" + direct, true, true);
        String shared = composition.cursorResource(target);
        if (!shared.isBlank()) {
            CollaborationService collaboration = composition.cursorService(shared, true);
            if (collaboration != null) watch(shared, collaboration, target, "recollab:" + shared, "restudio", true, false);
        }
    }

    public CollaborationService service(Object target, String roomId, boolean active) {
        if (target != null) {
            observe(target);
            for (Source source : sources.values()) if (source.server.equals(roomId) && source.target == target) return source.service;
        }
        return composition.cursorService(roomId, active);
    }

    public List<CollaborationService> services(String roomId) {
        Source selected = sources.values().stream().filter(source -> source.server.equals(roomId)).findFirst().orElse(null);
        return sources.values().stream().filter(source -> source.server.equals(roomId) || selected != null && selected.target != null && source.target == selected.target)
                .map(source -> source.service).distinct().toList();
    }

    public CollaborationPresentation.Frame frame(CollaborationService service, Presence presence) {
        Source source = sources.get(service);
        Entry entry = source == null ? null : source.entries.get(presence.sessionId());
        return entry == null ? null : entry.frame;
    }

    public String participant(CollaborationService service, Presence presence) {
        Source source = sources.get(service);
        return (source == null ? "" : source.admitted.channel()) + ":" + presence.sessionId();
    }

    public Presence display(CollaborationService service, Presence presence) {
        Source source = sources.get(service);
        Entry entry = source == null ? null : source.entries.get(presence.sessionId());
        return entry == null ? presence : entry.display;
    }

    public String roomId(CollaborationService service) {
        Source source = sources.get(service);
        return source == null ? "" : source.server;
    }

    public String reSyncSession(CollaborationService service, Presence presence) {
        Source source = sources.get(service);
        Entry entry = source == null ? null : source.entries.get(presence.sessionId());
        return entry == null ? "" : entry.reSyncSession;
    }

    private boolean sameRoom(String left, String right) {
        if (left.equals(right)) return true;
        Object first = sources.values().stream().filter(source -> source.server.equals(left)).map(this::roomTarget).filter(Objects::nonNull).findFirst().orElse(null);
        return first != null && sources.values().stream().anyMatch(source -> source.server.equals(right) && roomTarget(source) == first);
    }

    private Object roomTarget(Source source) {
        return source.target instanceof ReSyncFlowClient client ? composition.reSyncTarget(client) : source.target;
    }

    private String serverName(String roomId) {
        Object target = target(roomId);
        if (target != null && !(target instanceof ReSyncFlowClient)) {
            String name = host().identity(target).name();
            if (name != null && !name.isBlank()) return name;
        }
        String name = composition.cursorServerName(roomId);
        return name == null || name.isBlank() || name.equals(roomId) ? "Shared Server" : name;
    }

    private ServerScreenHost host() { return client.getHost().serverScreenHost(client); }

    public List<Presence> snapshot(CollaborationService service) {
        Source source = sources.get(service);
        if (source == null) return List.of();
        source.update();
        source = sources.get(service);
        return source == null ? List.of() : source.presences;
    }

    public Identifier avatar(Identity identity) { return avatars.resolve(identity); }

    public boolean isSelf(CollaborationService service, Presence presence) {
        if (service.isSelf(presence)) return true;
        Source source = sources.get(service);
        Identity local = service.localIdentity();
        Identity remote = presence.identity();
        return source != null && (source.admitted.issuer().equals("restudio") || source.admitted.issuer().startsWith("reactor:")) && remote != null && "collaboration".equals(remote.source())
                && (remote.subjectId().equals(composition.accountSubject().get()) || local != null && local.source().equals(remote.source()) && local.subjectId().equals(remote.subjectId()));
    }

    public JsonObject awareness(CollaborationService service, Presence presence) {
        Source source = sources.get(service);
        Entry entry = source == null ? null : source.entries.get(presence.sessionId());
        return entry == null || !Objects.equals(entry.encoded, presence.awareness()) ? null : entry.awareness;
    }

    public void render(Screen screen, CollaborationCursors.View view, CollaborationService service, boolean active) {
        if (closed) return;
        if (view == null && screen != ScreenManager.getInstance().getWindowTitleScreen()) {
            if (active && publicationPage != null) { publicationPage = null; bindPages(); }
            Page page = pages.remove(screen);
            if (page != null) page.clear();
            return;
        }
        String currentAccount = composition.accountAuthority().get();
        if (!Objects.equals(account, currentAccount)) {
            account = currentAccount;
            publicationPage = null;
            detach();
            followed = "";
            followedName = "";
            for (Source source : List.copyOf(sources.values())) remove(source);
            observed = Map.of();
            observedParticipants = Map.of();
            fileLocations.clear();
            reSyncSessions.clear();
        }
        Map<String, CollaborationService> next = composition.cursorServices();
        if (observed != next) {
            observed = next;
            for (Map.Entry<String, CollaborationService> entry : next.entrySet()) watch(entry.getKey(), entry.getValue());
            for (Source source : List.copyOf(sources.values())) {
                if (!source.direct && !next.containsValue(source.service) && source.service != service) remove(source);
            }
        }
        if (service != null && view != null && !sources.containsKey(service)) watch(view.serverId(), service);
        Page owner = pages.get(screen);
        if (owner != null) owner.service = service;
        retireSources(service);
        Map<String, List<Participant>> participants = composition.cursorParticipants();
        if (observedParticipants != participants) { observedParticipants = participants; dirty = true; }
        long pictures = CollaborationAvatarResolver.revision();
        if (pictures != avatarRevision) { avatarRevision = pictures; dirty = true; }
        long now = System.currentTimeMillis();
        room.expire(now);
        for (Source source : List.copyOf(sources.values())) source.update();
        for (Source source : sources.values()) source.expire(now);
        if (dirty || selectionDirty) project();
        Page page = pages.computeIfAbsent(screen, Page::new);
        page.service = service;
        Source source = sources.get(service);
        Object target = source == null ? null : source.target;
        boolean changed = page.source != source || page.target != target;
        page.source = source;
        page.target = target;
        if (!Objects.equals(page.view, view)) {
            page.view = view;
            CollaborationLocation wholeScreen = view == null ? null : new CollaborationLocation(view.serverId(), "file".equals(view.type()) && "editor".equals(view.view()) ? "editor" : view.type(), view.path(), view.view()).wholeScreen();
            if (!Objects.equals(page.wholeScreen, wholeScreen)) { page.wholeScreen = wholeScreen; changed = true; }
            page.revision = -1;
        }
        boolean ready = service != null && service.channel().available();
        if (page.ready != ready) { page.ready = ready; changed = true; }
        if (changed) { page.stamp++; page.revision = -1; }
        if (active && publicationPage != page) { publicationPage = page; changed = true; }
        if (changed) bindPages();
        Object tabs = page.tabs();
        if (page.tabs != tabs || page.revision != revision) {
            page.tabs = tabs;
            page.revision = revision;
            page.update();
        }
        if (active) navigate(screen);
    }

    private void watch(String server, CollaborationService service) {
        watch(server, service, composition.cursorTarget(server), "recollab:" + server, "restudio", true, false);
    }

    private void watch(String server, CollaborationService service, Object target, String channel, String issuer, boolean presentation, boolean external) {
        Source source = sources.get(service);
        if (source != null && source.serviceGeneration != service.generation()) { remove(source); source = null; }
        if (source != null) {
            if (target != null && source.target != target) { source.target = target; dirty = true; }
            source.update();
            return;
        }
        for (Source previous : List.copyOf(sources.values())) if (previous.admitted.channel().equals(channel)) remove(previous);
        String authority = account;
        service.setColorOverride(() -> Objects.equals(authority, composition.accountAuthority().get())
                ? client.getComposition().configManager().getCollaborationColorOverride() : null);
        source = new Source(server, service, target, channel, issuer, presentation, external);
        sources.put(service, source);
        source.update();
    }

    private void remove(Source source) {
        sources.remove(source.service);
        for (Entry entry : source.entries.values()) entry.clearPage();
        source.admitted.close();
        dirty = true;
    }

    private void retireSources(CollaborationService current) {
        for (Source source : List.copyOf(sources.values())) {
            if (!source.external || source.service == current || pages.values().stream().anyMatch(page -> page.service == source.service)) continue;
            boolean available;
            try { available = source.service.channel().available(); }
            catch (RuntimeException unavailable) { available = false; }
            if (!available) remove(source);
        }
    }

    private void project() {
        if (dirty) {
            Map<Object, Map<String, Member>> aliases = new IdentityHashMap<>();
            for (Source source : sources.values()) {
                Object target = roomTarget(source);
                if (!source.presentation || !source.available || target == null || source.serviceGeneration != source.service.generation()) continue;
                for (Entry entry : source.entries.values()) {
                    Identity identity = entry.presence.identity();
                    if (identity == null || entry.boundReSyncSession.isBlank() || isSelf(source.service, entry.presence)) continue;
                    Map<String, Member> sessions = aliases.computeIfAbsent(target, ignored -> new HashMap<>());
                    Member member = new Member(source.server, source.admitted.issuer(), identity);
                    if (!sessions.containsKey(entry.boundReSyncSession)) sessions.put(entry.boundReSyncSession, member);
                    else {
                        Member previous = sessions.get(entry.boundReSyncSession);
                        if (previous != null && !previous.principal().equals(member.principal())) sessions.put(entry.boundReSyncSession, null);
                    }
                }
            }
            reSyncAliases = aliases;
            for (Source source : sources.values()) if (source.target instanceof ReSyncFlowClient) for (Entry entry : source.entries.values()) {
                Identity identity = entry.presence.identity();
                Member alias = alias(source, entry);
                if (identity != null && alias != null && followed.equals(principal(source, identity))) followed = alias.principal();
            }
        }
        Map<String, Visit> current = new TreeMap<>();
        for (Source source : sources.values()) if (source.available) for (Entry entry : source.entries.values()) {
            if (entry.location == null || !entry.presence.active() || isSelf(source.service, entry.presence)) continue;
            String person = principal(source, entry);
            Visit previous = current.get(person);
            if (previous == null || previous.entry.presence.updatedAt() < entry.presence.updatedAt()) current.put(person, new Visit(source, entry));
        }
        for (Visit previous : visits) {
            String person = principal(previous.source, previous.entry);
            Visit next = current.get(person);
            if (next != null && previous.source.available && previous.entry.location != null && previous.entry.presence.active()
                    && (next.source == previous.source || sameVisitLocation(previous.entry.location, next.entry.location))
                    && previous.source.entries.get(previous.entry.presence.sessionId()) == previous.entry) {
                current.put(person, previous);
            }
        }
        List<Visit> next = List.copyOf(current.values());
        if (dirty || !visits.equals(next)) {
            for (Visit visit : visits) if (!next.contains(visit)) visit.entry.clearPage();
            visits = next;
            Map<String, Member> people = new TreeMap<>();
            observedParticipants.forEach((server, participants) -> {
                CollaborationService service = observed.get(server);
                if (service == null || !service.channel().available()) return;
                participants.stream().filter(participant -> !participant.userId().equals(composition.accountSubject().get())).forEach(participant -> people.putIfAbsent("restudio|" + participant.userId(),
                        new Member(server, new Identity(participant.userId(), participant.displayName(), participant.avatarUrl(), "collaboration"))));
            });
            for (Source source : sources.values()) if (source.available) for (Entry entry : source.entries.values()) {
                if (entry.presence.identity() == null || isSelf(source.service, entry.presence)) continue;
                Member member = alias(source, entry);
                if (member == null) member = new Member(source.server, source.admitted.issuer(), entry.presence.identity());
                people.put(member.principal(), member);
            }
            members = List.copyOf(people.values());
            followers = visits.stream().filter(visit -> !visit.entry.following.isBlank() && sources.values().stream().anyMatch(source -> source.service.localIdentity() != null
                    && visit.entry.following.equals(principal(source, source.service.localIdentity())))).toList();
            revision++;
            bindPages();
        }
        dirty = false;
        selectionDirty = false;
        if (followed.startsWith("reactor:") && members.stream().noneMatch(member -> followed.equals(member.principal()))) {
            String issuer = followed.substring(0, followed.indexOf('|'));
            boolean refreshed = sources.values().stream().anyMatch(source -> source.available && source.admitted.issuer().equals(issuer)
                    && source.service.localIdentity() != null && "collaboration".equals(source.service.localIdentity().source()));
            if (refreshed) {
                boolean wasFollowing = following;
                detach();
                followed = "";
                followedName = "";
                if (wasFollowing) new Notification("Follow Stopped", "Select The Collaborator Again After Reconnecting", Notification.Type.INFO);
            }
        }
        if (following && cycle(followed)) {
            detach();
            new Notification("Follow Stopped", "These Follow Choices Form A Loop", Notification.Type.WARN);
        }
    }

    private boolean sameVisitLocation(CollaborationLocation first, CollaborationLocation second) {
        return first.surface().equals(second.surface()) && first.path().equals(second.path()) && first.view().equals(second.view())
            && sameRoom(first.serverId(), second.serverId());
    }

    private void bindPages() {
        boolean changed = false;
        for (Visit visit : visits) {
            boolean related = followers.contains(visit) || following && followed.equals(principal(visit.source, visit.entry));
            Page page = related && publicationPage != null && publicationPage.contains(visit) ? publicationPage : null;
            long stamp = page == null ? -1 : page.stamp;
            if (visit.entry.page != page || visit.entry.pageStamp != stamp) {
                visit.entry.page = page;
                visit.entry.pageStamp = stamp;
                changed = true;
            }
        }
        if (changed) { revision++; FrameSchedule.request(); }
    }

    private void choose(Screen screen, Presence presence) {
        if (presence == null || presence.identity() == null) return;
        for (Source source : sources.values()) {
            Entry entry = source.entries.values().stream().filter(value -> value.display.sessionId().equals(presence.sessionId())).findFirst().orElse(null);
            if (entry == null || entry.presence.identity() == null || !entry.presence.identity().subjectId().equals(presence.identity().subjectId())
                    || !entry.presence.identity().source().equals(presence.identity().source())) continue;
            choose(screen, presence.identity(), principal(source, entry));
            return;
        }
    }

    private void choose(Screen screen, Identity identity, String principal) {
        if (identity == null) return;
        if (cycle(principal)) {
            new Notification("Follow Unavailable", "These Follow Choices Form A Loop", Notification.Type.WARN);
            return;
        }
        followed = principal;
        followedName = identity.displayName();
        following = true;
        destination = null;
        destinationSource = null;
        destinationTarget = null;
        retryAt = 0;
        generation++;
        cancelNavigation();
        navigationFailures = 0;
        navigationWarning = false;
        revision++;
        bindPages();
        navigate(screen);
        FrameSchedule.request();
    }

    private boolean cycle(String person) {
        HashSet<String> visited = new HashSet<>();
        for (Source source : sources.values()) if (source.service.localIdentity() != null) visited.add(principal(source, source.service.localIdentity()));
        while (!person.isBlank()) {
            if (!visited.add(person)) return true;
            String current = person;
            Visit visit = visits.stream().filter(value -> principal(value.source, value.entry).equals(current)).findFirst().orElse(null);
            if (visit == null) return false;
            person = visit.entry.following;
        }
        return false;
    }

    private void detach() {
        following = false;
        destination = null;
        destinationSource = null;
        destinationTarget = null;
        retryAt = 0;
        generation++;
        cancelNavigation();
        navigationFailures = 0;
        navigationWarning = false;
        revision++;
        bindPages();
        FrameSchedule.request();
    }

    private void reattach() {
        if (followed.isBlank()) return;
        if (cycle(followed)) {
            new Notification("Follow Unavailable", "These Follow Choices Form A Loop", Notification.Type.WARN);
            return;
        }
        following = true;
        destination = null;
        destinationSource = null;
        destinationTarget = null;
        retryAt = 0;
        generation++;
        cancelNavigation();
        navigationFailures = 0;
        navigationWarning = false;
        revision++;
        bindPages();
        FrameSchedule.request();
    }

    private void cancelNavigation() {
        Async<Void> previous = navigation;
        navigation = null;
        if (previous != null) previous.cancel();
    }

    private void navigate(Screen screen) {
        if (!following) return;
        Visit visit = visits.stream().filter(value -> principal(value.source, value.entry).equals(followed)).findFirst().orElse(null);
        if (visit == null) {
            if (destination != null) {
                destination = null;
                destinationSource = null;
                destinationTarget = null;
                retryAt = 0;
                generation++;
                cancelNavigation();
            }
            return;
        }
        CollaborationLocation next = visit.entry.location;
        Object target = target(next.serverId());
        boolean same = next.equals(destination) && visit.source == destinationSource && target == destinationTarget;
        if (same && retryAt == 0) return;
        if (same && System.currentTimeMillis() < retryAt) { FrameSchedule.deadline(retryAt); return; }
        if (!same) { navigationFailures = 0; navigationWarning = false; }
        destination = next;
        destinationSource = visit.source;
        destinationTarget = target;
        retryAt = 0;
        long expected = ++generation;
        cancelNavigation();
        ScreenManager.getInstance().execute(() -> {
            if (!current(visit, next, target, expected)) {
                if (expected == generation) { destination = null; destinationSource = null; destinationTarget = null; FrameSchedule.request(); }
                return;
            }
            Async<Void> request = follow.navigateAsync(screen, List.copyOf(pages.keySet()), next, target, () -> current(visit, next, target, expected));
            navigation = request;
            request.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                if (expected != generation) return;
                navigation = null;
                if (!current(visit, next, target, expected)) {
                    destination = null;
                    destinationSource = null;
                    destinationTarget = null;
                    retryAt = 0;
                    FrameSchedule.request();
                    return;
                }
                if (failure == null) {
                    navigationFailures = 0;
                    navigationWarning = false;
                    return;
                }
                navigationFailures++;
                retryAt = System.currentTimeMillis() + Math.min(2000, 250L << Math.min(3, navigationFailures - 1));
                FrameSchedule.deadline(retryAt);
                if (navigationFailures >= 3 && !navigationWarning) {
                    navigationWarning = true;
                    new Notification.Builder().message("Follow Unavailable").description("This Location Is Not Available In Your Session").type(Notification.Type.WARN).cause(failure).build();
                }
            }));
        });
    }

    private boolean current(Visit visit, CollaborationLocation location, Object target, long expected) {
        return !closed && following && expected == generation && followed.equals(principal(visit.source, visit.entry))
                && sources.get(visit.source.service) == visit.source && visit.source.entries.containsValue(visit.entry)
                && visit.entry.presence.active() && System.currentTimeMillis() - visit.entry.presence.updatedAt() <= 5000
                && visit.source.service.channel().available() && location.equals(visit.entry.location)
                && target(location.serverId()) == target;
    }

    public void removed(Screen screen) {
        Page page = pages.remove(screen);
        if (page != null) page.clear();
        retireSources(null);
    }

    private void presentationChanged() {
        if (closed) return;
        boolean active = ScreenManager.getInstance().presentationActive();
        if (room.demanded() == active) return;
        room.demand(active);
        if (active) {
            selectionDirty = true;
            FrameSchedule.request();
        }
    }

    @Override public void close() {
        closed = true;
        ScreenManager.getInstance().removePresentationListener(presentationListener);
        publicationPage = null;
        generation++;
        cancelNavigation();
        for (Source source : List.copyOf(sources.values())) remove(source);
        for (Page page : List.copyOf(pages.values())) page.clear();
        pages.clear();
        fileLocations.clear();
        room.close();
        visits = List.of();
        followers = List.of();
        members = List.of();
    }

    private final class Source {
        private final String server;
        private final CollaborationService service;
        private final CollaborationRoom<Publication>.Source admitted;
        private final Map<String, Entry> entries = new LinkedHashMap<>();
        private List<Presence> presences = List.of();
        private Map<String, CursorMirror> reSyncMirrors = Map.of();
        private final long serviceGeneration;
        private final boolean direct;
        private final boolean presentation;
        private final boolean external;
        private Object target;
        private Object targetStamp;
        private boolean available;
        private List<CollaborationRoom.Entry<Publication>> snapshot;

        private Source(String server, CollaborationService service, Object target, String channel, String issuer, boolean presentation, boolean external) {
            this.server = server;
            this.service = service;
            serviceGeneration = service.generation();
            this.target = target;
            direct = external;
            this.presentation = presentation;
            this.external = external;
            admitted = room.attach(channel, issuer, server, service);
        }

        private void update() {
            Object resolved = roomTarget(this);
            if (targetStamp != resolved) { targetStamp = resolved; dirty = true; selectionDirty = true; }
            boolean connected = service.channel().available();
            if (available != connected) { available = connected; dirty = true; selectionDirty = true; }
            if (serviceGeneration != service.generation()) {
                watch(server, service, target, admitted.channel(), admitted.issuer(), presentation, external);
                entries.clear();
                return;
            }
            admitted.refresh();
            List<CollaborationRoom.Entry<Publication>> snapshot = admitted.entries();
            if (this.snapshot == snapshot) return;
            this.snapshot = snapshot;
            Map<String, Entry> next = new LinkedHashMap<>();
            Map<String, CursorMirror> mirrors = new HashMap<>();
            for (CollaborationRoom.Entry<Publication> value : snapshot) {
                Presence presence = value.presence();
                Entry entry = entries.get(presence.sessionId());
                if (entry == null) entry = new Entry();
                Presence previous = entry.presence;
                CollaborationLocation location = entry.location;
                String following = entry.following;
                String reSyncSession = entry.reSyncSession;
                String binding = entry.boundReSyncSession;
                String scope = entry.scope;
                entry.accept(value, server);
                if (previous == null || !Objects.equals(location, entry.location) || previous.active() != presence.active()
                        || !Objects.equals(following, entry.following) || !Objects.equals(reSyncSession, entry.reSyncSession) || !Objects.equals(binding, entry.boundReSyncSession)
                        || !Objects.equals(scope, entry.scope) || !Objects.equals(previous.identity(), presence.identity())
                        || previous.color() != presence.color() || previous.customColor() != presence.customColor()) dirty = true;
                next.put(presence.sessionId(), entry);
                if (presence.active() && presence.identity() != null && !entry.reSyncSession.isBlank() && !isSelf(service, presence)
                        && entry.awareness != null && entry.awareness.has("pointer") && entry.awareness.get("pointer").isJsonObject()) {
                    CursorMirror mirror = new CursorMirror(presence.viewId(), entry.scope, entry.scopeKey,
                        CollaborationPointer.graphAnchor(entry.awareness.getAsJsonObject("pointer")), presence.updatedAt() + 5001);
                    mirrors.merge(entry.reSyncSession, mirror, (first, second) -> first.expiresAt() >= second.expiresAt() ? first : second);
                }
            }
            if (!entries.keySet().equals(next.keySet())) dirty = true;
            entries.clear();
            entries.putAll(next);
            presences = entries.values().stream().map(entry -> entry.presence).toList();
            reSyncMirrors = Map.copyOf(mirrors);
            selectionDirty = true;
            FrameSchedule.request();
        }

        private void expire(long now) {
            for (Entry entry : entries.values()) if (entry.presence.active() && entry.presence.updatedAt() + 5001 > now) FrameSchedule.deadline(entry.presence.updatedAt() + 5001);
        }
    }

    private static final class PublicationDecoder implements CollaborationRoom.Decoder<Publication> {
        private final CollaborationPresentation.Reader reader = new CollaborationPresentation.Reader();
        @Override public Publication decode(Presence presence, JsonObject awareness, Function<String, CollaborationService.Snapshot> snapshots) {
            CollaborationPresentation.Frame frame = null;
            try {
                if (awareness != null) frame = reader.frame(awareness, presence.updatedAt(), id -> {
                    CollaborationService.Snapshot snapshot = snapshots.apply(id);
                    return snapshot == null ? null : new CollaborationPresentation.Payload(snapshot, snapshot.payload(), snapshot.bytes());
                });
            } catch (RuntimeException unavailable) { }
            return new Publication(awareness, frame);
        }
        @Override public Publication pending(Publication previous, Presence presence, JsonObject awareness) {
            CollaborationPresentation.Frame frame = null;
            try {
                if (previous.frame != null) frame = CollaborationPresentation.Frame.pending(previous.frame, awareness, presence.updatedAt());
            } catch (RuntimeException unavailable) { }
            return new Publication(awareness, frame);
        }
        @Override public void retain(Publication value) { if (value.frame != null) value.frame.retain(); }
        @Override public void release(Publication value) { if (value.frame != null) value.frame.close(); }
        @Override public void close() { reader.close(); }
    }

    private static final class Publication {
        private final JsonObject awareness;
        private final CollaborationPresentation.Frame frame;
        private Publication(JsonObject awareness, CollaborationPresentation.Frame frame) { this.awareness = awareness; this.frame = frame; }
    }

    private static final class Entry {
        private Presence presence;
        private Presence display;
        private String encoded;
        private JsonObject awareness;
        private CollaborationPresentation.Frame frame;
        private CollaborationLocation location;
        private CollaborationLocation wholeScreen;
        private Page page;
        private long pageStamp = -1;
        private String following = "";
        private String reSyncSession = "";
        private String boundReSyncSession = "";
        private String scope;
        private String scopeKey;
        private boolean locationReady;

        private void clearPage() { page = null; pageStamp = -1; }

        private void accept(CollaborationRoom.Entry<Publication> value, String server) {
            Presence next = value.presence();
            Identity identity = presence == null ? null : presence.identity();
            if (identity != null && (next.identity() == null || !identity.subjectId().equals(next.identity().subjectId())
                    || !identity.source().equals(next.identity().source()) || !presence.clientId().equals(next.clientId()))) boundReSyncSession = "";
            if (!next.active() || identity != null && (next.identity() == null || !identity.subjectId().equals(next.identity().subjectId())
                    || !identity.source().equals(next.identity().source()))) clearPage();
            String previousFollowing = following;
            display = new Presence(value.key().channel() + ":" + next.sessionId(), next.clientId(), next.identity(), next.resourceType(), next.resourceId(),
                    next.viewId(), next.x(), next.y(), next.active(), next.typing(), next.color(), next.customColor(), next.updatedAt(), next.awareness());
            boolean unchanged = presence != null && presence.target().equals(next.target()) && Objects.equals(presence.identity(), next.identity())
                    && Objects.equals(encoded, next.awareness());
            presence = next;
            encoded = next.awareness();
            Publication publication = value.projection();
            awareness = publication == null ? null : publication.awareness;
            frame = publication == null ? null : publication.frame;
            JsonElement session = awareness == null ? null : awareness.get("resyncSession");
            reSyncSession = session != null && session.isJsonPrimitive() && session.getAsJsonPrimitive().isString() && session.getAsString().length() <= 128 ? session.getAsString() : "";
            if (!unchanged) locationReady = false;
            if (locationReady) {
                if (location == null) { awareness = null; frame = null; }
                return;
            }
            if (publication == null) { location = null; wholeScreen = null; following = ""; scope = null; clearPage(); return; }
            locationReady = true;
            following = "";
            scope = null;
            scopeKey = null;
            try {
                if (awareness != null && awareness.has("following") && awareness.get("following").isJsonPrimitive()
                        && awareness.getAsJsonPrimitive("following").isString()) following = awareness.get("following").getAsString();
                if (awareness != null && awareness.has("scope") && awareness.get("scope").isJsonPrimitive()
                        && awareness.getAsJsonPrimitive("scope").isString()) scope = awareness.get("scope").getAsString();
                if (awareness != null && awareness.has("scopeKey") && awareness.get("scopeKey").isJsonPrimitive()
                        && awareness.getAsJsonPrimitive("scopeKey").isString()) scopeKey = awareness.get("scopeKey").getAsString();
                CollaborationLocation location = CollaborationLocation.from(next, server, awareness);
                if (!Objects.equals(this.location, location)) {
                    this.location = location;
                    CollaborationLocation wholeScreen = location.wholeScreen();
                    if (!Objects.equals(this.wholeScreen, wholeScreen)) { this.wholeScreen = wholeScreen; clearPage(); }
                }
                if (!previousFollowing.equals(following)) clearPage();
                if (next.active() && !reSyncSession.isBlank()) boundReSyncSession = reSyncSession;
            } catch (RuntimeException invalid) { awareness = null; frame = null; location = null; wholeScreen = null; following = ""; scope = null; clearPage(); }
        }
    }

    private record Visit(Source source, Entry entry) { }
    private record CursorMirror(String view, String scope, String scopeKey, boolean graph, long expiresAt) { }
    private record Member(String server, String issuer, Identity identity) {
        private Member(String server, Identity identity) { this(server, "restudio", identity); }
        private String source() {
            if (issuer.startsWith("reactor:") && !"collaboration".equals(identity.source())) return "Reactor";
            return issuer.startsWith("resync:") ? "ReSync" : "ReCollab";
        }
        private String principal() { return CollaborationPresence.principal(issuer, identity); }
    }

    private String principal(Source source, Identity identity) { return principal(source.admitted.issuer(), identity); }

    private Member alias(Source source, Entry entry) {
        if (!(source.target instanceof ReSyncFlowClient)) return null;
        Map<String, Member> aliases = reSyncAliases.get(roomTarget(source));
        return aliases == null ? null : aliases.get(entry.presence.sessionId());
    }

    private String principal(Source source, Entry entry) {
        Member alias = alias(source, entry);
        return alias == null ? principal(source, entry.presence.identity()) : alias.principal();
    }

    private static String principal(String issuer, Identity identity) {
        return (issuer.startsWith("reactor:") && "collaboration".equals(identity.source()) ? "restudio" : issuer) + "|" + identity.subjectId();
    }

    private record FilePaths(CollaborationLocation explorer, CollaborationLocation editor) { }

    private static final class FileLocations {
        private final String server;
        private final String type;
        private final String rootStamp;
        private final RemotePath root;
        private final Map<RemotePath, FilePaths> paths = new LinkedHashMap<>() {
            @Override protected boolean removeEldestEntry(Map.Entry<RemotePath, FilePaths> eldest) { return size() > 16384; }
        };

        private FileLocations(String server, String type, String root) {
            this.server = server;
            this.type = type;
            rootStamp = root;
            this.root = root.isBlank() ? null : RemotePath.of(root);
        }

        private FilePaths resolve(RemotePath path) {
            if (root != null && !path.startsWith(root)) return new FilePaths(null, null);
            RemotePath shared = RemotePath.root().resolve(root == null ? path : root.relativize(path));
            try {
                return new FilePaths(new CollaborationLocation(server, "file", shared.asString(), "files"),
                        new CollaborationLocation(server, "editor", shared.asString(), "editor"));
            } catch (RuntimeException invalid) { return new FilePaths(null, null); }
        }
    }

    private final class Page {
        private final Screen screen;
        private final Runnable action = this::menu;
        private ContextMenuWidget plainMenu;
        private final Map<TabsManager.Tab, CollaborationBadge> badges = new IdentityHashMap<>();
        private final Map<RemoteFileSystemProvider, Object> targets = new IdentityHashMap<>();
        private CollaborationCursors.View view;
        private CollaborationLocation wholeScreen;
        private CollaborationService service;
        private Source source;
        private Object target;
        private Object tabs;
        private boolean ready;
        private long stamp;
        private long revision = -1;

        private Page(Screen screen) { this.screen = screen; }

        private Object tabs() {
            if (screen instanceof FileExplorerScreen explorer) return explorer.collaborationTabs();
            if (screen instanceof FileEditorScreen editor) return editor.collaborationTabs();
            if (screen instanceof ServerDetailsScreen details) return details.collaborationTabs();
            return List.of();
        }

        private void update() {
            Map<TabsManager.Tab, CollaborationLocation> locations = new LinkedHashMap<>();
            targets.clear();
            if (screen instanceof FileExplorerScreen explorer) {
                for (FileExplorerScreen.CollaborationTab tab : explorer.collaborationTabs()) {
                    observe(tab.target());
                    targets.put(tab.provider(), tab.target());
                    locations.put(tab.tab(), fileLocation(tab.target(), tab.provider(), tab.path(), false));
                }
                explorer.collaborationPresence(this::files, avatars::resolve, person -> choose(screen, person));
            } else if (screen instanceof FileEditorScreen editor) {
                for (FileEditorScreen.CollaborationTab tab : editor.collaborationTabs()) {
                    observe(tab.target());
                    targets.put(tab.provider(), tab.target());
                    locations.put(tab.tab(), fileLocation(tab.target(), tab.provider(), tab.path(), true));
                }
            } else if (screen instanceof ServerDetailsScreen details) {
                for (ServerDetailsScreen.CollaborationTab tab : details.collaborationTabs()) {
                    observe(tab.target());
                    String server = resource(tab.target());
                    locations.put(tab.tab(), server.isBlank() ? null : new CollaborationLocation(server, "screen", "/", "details:" + tab.view()));
                }
                details.collaborationPresence(this::views, avatars::resolve, person -> choose(screen, person));
            }
            for (Map.Entry<TabsManager.Tab, CollaborationLocation> entry : locations.entrySet()) {
                TabsManager.Tab tab = entry.getKey();
                CollaborationLocation location = entry.getValue();
                if (location != null) composition.cursorService(location.serverId(), true);
                tab.setCanonicalId(location == null ? "" : location.tabId());
                if (screen instanceof FileEditorScreen editor) editor.bindCollaborationTabKey(tab, tab.getCanonicalId());
                List<Presence> people = location == null ? List.of() : visits.stream().filter(visit -> screen instanceof ServerDetailsScreen
                                ? sameRoom(location.serverId(), visit.entry.location.serverId()) : location.tabId().equals(visit.entry.location.tabId()))
                        .map(visit -> visit.entry.display).toList();
                CollaborationBadge badge = badges.get(tab);
                if (people.isEmpty()) {
                    if (badge != null) badge.update(List.of(), avatars::resolve, null);
                } else {
                    if (badge == null) { badge = new CollaborationBadge(); badges.put(tab, badge); tab.setAccessory(badge); }
                    badge.update(people, avatars::resolve, person -> choose(screen, person));
                }
            }
            badges.keySet().removeIf(tab -> !locations.containsKey(tab));
            if (members.isEmpty()) { screen.presence(Screen.PresenceInfo.EMPTY, null); return; }
            List<Screen.PresenceAvatar> people = members.stream().map(member -> new Screen.PresenceAvatar(member.principal(),
                    member.identity.displayName() + " · " + member.source(), avatars.resolve(member.identity))).toList();
            int accent = 0;
            if (following) {
                Visit selected = visits.stream().filter(visit -> principal(visit.source, visit.entry).equals(followed)).findFirst().orElse(null);
                if (selected != null && matches(selected)) accent = CollaborationVisuals.collaboratorColor(selected.entry.presence, avatars.resolve(selected.entry.presence.identity()));
            }
            List<Visit> here = followers.stream().filter(this::matches).toList();
            if (accent == 0 && !here.isEmpty()) accent = CollaborationVisuals.blend(here.stream().map(visit -> CollaborationVisuals.collaboratorColor(
                    visit.entry.presence, avatars.resolve(visit.entry.presence.identity()))).toList(), 0);
            String label = following ? "Following " + followedName
                    : !here.isEmpty() ? here.size() == 1 ? here.getFirst().entry.presence.identity().displayName() + " Is Following You" : here.size() + " Collaborators Are Following You"
                    : "";
            String hint = followed.isBlank() ? "See Locations And Follow A Collaborator" : "Open Follow Controls";
            if (!here.isEmpty() && !followed.isBlank()) hint += "\n" + String.join(", ", here.stream().map(visit -> visit.entry.presence.identity().displayName()).toList()) + " Following You";
            screen.presence(new Screen.PresenceInfo(label, hint, people, accent), action);
        }

        private boolean matches(Visit visit) {
            return visit.entry.page == this && visit.entry.pageStamp == stamp && contains(visit);
        }

        private boolean contains(Visit visit) {
            CollaborationLocation remote = visit.entry.wholeScreen;
            return ready && target != null && source != null && sources.get(service) == source && source.available && source.target == target
                    && sources.get(visit.source.service) == visit.source && visit.source.available && visit.entry.presence.active()
                    && wholeScreen != null && remote != null && sameRoom(wholeScreen.serverId(), remote.serverId()) && wholeScreen.surface().equals(remote.surface())
                    && wholeScreen.path().equals(remote.path()) && wholeScreen.view().equals(remote.view());
        }

        private List<Presence> files(RemoteFileSystemProvider provider, RemoteFileSystemProvider.FileEntry entry) {
            CollaborationLocation row = fileLocation(targets.get(provider), provider, entry.path, false);
            if (row == null) return List.of();
            RemotePath path = RemotePath.of(row.path());
            return visits.stream().filter(visit -> visit.entry.location.files() && sameRoom(visit.entry.location.serverId(), row.serverId()))
                    .filter(visit -> entry.isDirectory ? RemotePath.of(visit.entry.location.path()).startsWith(path) : visit.entry.location.path().equals(row.path()))
                    .map(visit -> visit.entry.display).toList();
        }

        private List<Presence> views(Object target, String name) {
            String server = resource(target);
            return visits.stream().filter(visit -> sameRoom(visit.entry.location.serverId(), server) && !visit.entry.location.files())
                    .filter(visit -> visit.entry.location.view().equalsIgnoreCase("details:" + name))
                    .map(visit -> visit.entry.display).toList();
        }

        private void menu() {
            ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(screen).collaboration(false);
            if (following) menu.addIconItem("Detach", "close.png", CollaborationPresence.this::detach, "Stop Following " + followedName);
            else if (!followed.isBlank()) menu.addIconItem("Reattach", "ReCollab.png", CollaborationPresence.this::reattach, "Follow " + followedName);
            for (Member member : members) {
                Visit visit = visits.stream().filter(value -> principal(value.source, value.entry).equals(member.principal())).findFirst().orElse(null);
                String name = member.identity.displayName();
                String location = member.source() + " · " + serverName(member.server) + " · " + (visit == null ? "Connected" : visit.entry.location.label());
                if (visit != null && followers.contains(visit)) location += " · Following You";
                Identifier avatar = avatars.resolve(member.identity);
                String description = "Follow " + name + "\n" + location;
                menu.addIconItem(name + " · " + location, avatar == null ? Identifier.icon("ReCollab.png") : avatar,
                        () -> choose(screen, member.identity, member.principal()), description);
            }
            if (members.isEmpty()) menu.addIconItem(view != null && !ready ? "Connecting" : "No Connected Collaborators", "ReCollab.png", () -> {}, "Live Collaborators Appear Here");
            if (screen instanceof ReScreen reScreen) reScreen.showContextMenu(screen.mouseX, screen.mouseY, menu);
            else {
                if (plainMenu != null) screen.remove(plainMenu);
                plainMenu = menu.build();
                screen.addDrawableChild(plainMenu);
                plainMenu.show(screen.mouseX, screen.mouseY);
            }
        }

        private void clear() {
            ready = false;
            stamp++;
            if (publicationPage == this) publicationPage = null;
            bindPages();
            if (screen instanceof FileExplorerScreen explorer) explorer.collaborationPresence(null, null, null);
            if (screen instanceof ServerDetailsScreen details) details.collaborationPresence(null, null, null);
            for (Map.Entry<TabsManager.Tab, CollaborationBadge> entry : badges.entrySet()) {
                if (entry.getKey().getAccessory() == entry.getValue()) entry.getKey().setAccessory(null);
            }
            badges.clear();
            screen.presence(Screen.PresenceInfo.EMPTY, null);
            if (plainMenu != null) { screen.remove(plainMenu); plainMenu = null; }
        }
    }
}
