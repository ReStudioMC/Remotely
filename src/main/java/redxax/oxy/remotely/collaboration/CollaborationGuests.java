package redxax.oxy.remotely.collaboration;

import com.google.gson.JsonObject;
import restudio.rebase.backend.ServerExecutionRequests.Appearance;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.JsonTreeParser;
import restudio.resync.contract.canonical.CanonicalDigests;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.CollaborationGuestAccess;
import restudio.rebase.collaboration.CollaborationGuestSessions;

import restudio.rebase.collaboration.ServerCollaborationModels.Authorization;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.backend.CapabilityDescriptor;

import redxax.oxy.remotely.ui.server.ServerScreenHost.ServerState;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import restudio.rescreen.platform.Async;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;

import static restudio.rebase.backend.ServerExecutionCodecs.APPEARANCE;

public final class CollaborationGuests implements CollaborationGuestSessions, AutoCloseable {
    private final Runnable appearanceChanged;
    private final CollaborationFileSystem.DeviceDownloads deviceDownloads;
    private final Map<String, CollaborationGuestTarget> sessions = new LinkedHashMap<>();
    private final Map<String, ClientServerView> views = new LinkedHashMap<>();
    private final Map<String, Identity> identities = new LinkedHashMap<>();
    private final Map<String, Presentation> presentations = new LinkedHashMap<>();
    private final Map<String, AppearanceLoad> appearanceLoads = new LinkedHashMap<>();
    private record AppearanceLoad(String revision, long retryAt) { }
    private record Presentation(String directoryName, String name, String directoryAppearance, Appearance appearance) {
        private String name(Server server) { return name != null && directoryName.equals(server.name()) ? name : server.name(); }
    }
    private KeyValueStore store;
    private String subject = "";
    private record Identity(String owner, String source, String kind) {
        private static Identity of(Server server) { return new Identity(server.ownerId(), server.sourceId(), server.kind()); }
    }

    public CollaborationGuests(Runnable appearanceChanged) {
        this(appearanceChanged, null);
    }

    CollaborationGuests(Runnable appearanceChanged, CollaborationFileSystem.DeviceDownloads deviceDownloads) {
        this.appearanceChanged = Objects.requireNonNull(appearanceChanged);
        this.deviceDownloads = deviceDownloads;
    }

    public void discover(String account, List<Server> servers) {
        List<CollaborationGuestTarget> retired = new ArrayList<>();
        Map<CollaborationGuestTarget, Server> renamed = new LinkedHashMap<>();
        synchronized (sessions) {
            selectAccount(account, retired);
            for (String id : List.copyOf(views.keySet())) {
                if (servers.stream().noneMatch(server -> server.id().equals(id))) {
                    ServerIconProvider.releaseSharedIcon(views.remove(id));
                    identities.remove(id);
                    presentations.remove(id);
                    appearanceLoads.remove(id);
                    forget(id);
                    sessions.values().removeIf(target -> {
                        if (!target.id().equals(id)) return false;
                        retired.add(target);
                        return true;
                    });
                }
            }
            for (Server server : servers) {
                Identity identity = Identity.of(server);
                Identity previous = identities.put(server.id(), identity);
                if (previous != null && !identity.equals(previous)) {
                    ClientServerView old = views.remove(server.id());
                    if (old != null) ServerIconProvider.releaseSharedIcon(old);
                    presentations.remove(server.id());
                    appearanceLoads.remove(server.id());
                    forget(server.id());
                    sessions.values().removeIf(target -> {
                        if (!target.id().equals(server.id())) return false;
                        retired.add(target);
                        return true;
                    });
                }
                ClientServerView view = views.get(server.id());
                if (view == null) {
                    view = new ClientServerView();
                    view.identifier = server.id();
                    view.uuid = server.id();
                    view.backendType = "COLLABORATION";
                    view.nodeName = server.plugin() ? "RemotelyLink" : "ReCollab";
                    view.environment = new LinkedHashMap<>(Map.of("backend", "COLLABORATION"));
                    views.put(server.id(), view);
                }
                CollaborationGuestTarget connected = connectedTarget(server.id());
                if (connected != null) {
                    if (server.plugin() && !server.name().equals(connected.directoryServer().name())) renamed.put(connected, server);
                    continue;
                }
                Presentation saved = presentation(server);
                if (!saved.directoryName().equals(server.name())) {
                    saved = new Presentation(server.name(), null, saved.directoryAppearance(), saved.appearance());
                    save(server, saved);
                }
                AppearanceLoad loading = appearanceLoads.get(server.id());
                if (loading != null && (server.appearance() == null || !loading.revision().equals(server.appearance().revision()))) {
                    appearanceLoads.remove(server.id());
                }
                view.name = saved.name(server);
                Appearance appearance = saved.appearance() == null ? server.appearance() : saved.appearance();
                if (appearance != null) apply(view, appearance);
            }
        }
        retired.forEach(CollaborationGuestTarget::close);
        renamed.forEach(CollaborationGuestTarget::updateDirectoryName);
    }

    public void loadAppearances(String account, List<Server> servers, Predicate<Server> hostedLocally,
                                Function<Server, Async<Appearance>> load) {
        synchronized (sessions) {
            if (!subject.equals(account)) return;
            for (Server server : servers) {
                Appearance published = server.appearance();
                if (published == null || connected(server.id())) continue;
                if (published.revision().equals(presentation(server).directoryAppearance())) continue;
                AppearanceLoad previous = appearanceLoads.get(server.id());
                if (previous != null && previous.revision().equals(published.revision()) && previous.retryAt() > System.currentTimeMillis()) continue;
                ClientServerView view = views.get(server.id());
                if (view == null) continue;
                if (server.ownerId().equals(account) && hostedLocally.test(server)) continue;
                AppearanceLoad request = new AppearanceLoad(published.revision(), Long.MAX_VALUE);
                appearanceLoads.put(server.id(), request);
                load.apply(server).whenComplete((appearance, failure) -> ScreenManager.getInstance().execute(() -> {
                    synchronized (sessions) {
                        if (!subject.equals(account) || views.get(server.id()) != view || appearanceLoads.get(server.id()) != request
                                || !Identity.of(server).equals(identities.get(server.id()))) return;
                        if (failure != null || appearance == null || !published.revision().equals(appearance.revision())) {
                            appearanceLoads.put(server.id(), new AppearanceLoad(published.revision(), System.currentTimeMillis() + 30000));
                            return;
                        }
                        appearanceLoads.remove(server.id());
                        if (connected(server.id())) return;
                        Presentation saved = presentation(server);
                        save(server, new Presentation(saved.directoryName(), saved.name(), published.revision(), appearance));
                        apply(view, appearance);
                    }
                    appearanceChanged.run();
                }));
            }
        }
    }

    private boolean connected(String serverId) {
        return connectedTarget(serverId) != null;
    }

    private CollaborationGuestTarget connectedTarget(String serverId) {
        return sessions.values().stream().filter(target -> target.id().equals(serverId) && target.active()).findFirst().orElse(null);
    }

    private void selectAccount(String account, List<CollaborationGuestTarget> retired) {
        String selected = Objects.requireNonNullElse(account, "");
        if (subject.equals(selected)) return;
        retired.addAll(sessions.values());
        sessions.clear();
        views.values().forEach(ServerIconProvider::releaseSharedIcon);
        views.clear();
        identities.clear();
        presentations.clear();
        appearanceLoads.clear();
        subject = selected;
        try { store = subject.isBlank() ? null : ScreenManager.getInstance().getHostActionHandler().persistentStore("collaboration.appearance." + subject); }
        catch (RuntimeException failure) { store = null; }
    }

    private static String key(String id) { return CanonicalDigests.hex(CanonicalDigests.sha256(id.getBytes(StandardCharsets.UTF_8))); }

    private void forget(String id) {
        if (store != null) try { store.remove(key(id)); } catch (RuntimeException ignored) { }
    }

    private Presentation presentation(Server server) {
        return presentations.computeIfAbsent(server.id(), ignored -> {
            Presentation value = read(server);
            return value == null ? new Presentation(server.name(), null, "", null) : value;
        });
    }

    private Presentation read(Server server) {
        if (store == null) return null;
        try {
            String text = store.read(key(server.id()));
            if (text == null || text.length() > 400000) return null;
            JsonObject value = JsonTreeParser.parse(text).getAsJsonObject();
            if (!server.id().equals(value.get("server").getAsString()) || !server.ownerId().equals(value.get("owner").getAsString())
                    || !server.sourceId().equals(value.get("source").getAsString()) || !server.kind().equals(value.get("kind").getAsString())) return null;
            Appearance appearance = value.has("appearance") ? APPEARANCE.decode(value.get("appearance")) : null;
            if (!value.has("format")) return new Presentation(server.name(), null, "", appearance);
            if (value.get("format").getAsInt() != 1) return null;
            String directoryName = value.get("directoryName").getAsString();
            String name = value.has("name") ? value.get("name").getAsString() : null;
            if (directoryName.length() > 255 || name != null && (name.isBlank() || name.length() > 255)) return null;
            return new Presentation(directoryName, name, value.get("directoryAppearance").getAsString(), appearance);
        } catch (RuntimeException failure) { return null; }
    }

    private void save(Server server, Presentation value) {
        if (value.equals(presentations.put(server.id(), value)) || store == null) return;
        JsonObject record = new JsonObject();
        record.addProperty("format", 1);
        record.addProperty("server", server.id());
        record.addProperty("owner", server.ownerId());
        record.addProperty("source", server.sourceId());
        record.addProperty("kind", server.kind());
        record.addProperty("directoryName", value.directoryName());
        if (value.name() != null) record.addProperty("name", value.name());
        record.addProperty("directoryAppearance", value.directoryAppearance());
        if (value.appearance() != null) record.add("appearance", APPEARANCE.encode(value.appearance()));
        try { store.write(key(server.id()), JsonTreeParser.write(record)); } catch (RuntimeException ignored) { }
    }

    private void remember(String account, CollaborationGuestTarget target, String name, Appearance appearance) {
        Server server = target.directoryServer();
        synchronized (sessions) {
            if (!subject.equals(account) || views.get(server.id()) != target.view() || !Identity.of(server).equals(identities.get(server.id()))) return;
            Presentation saved = presentation(server);
            if (appearance != null) appearanceLoads.remove(server.id());
            save(server, new Presentation(name == null ? saved.directoryName() : server.name(), name == null ? saved.name() : name,
                    appearance == null || server.appearance() == null ? saved.directoryAppearance() : server.appearance().revision(),
                    appearance == null ? saved.appearance() : appearance));
        }
        appearanceChanged.run();
    }

    static void apply(ClientServerView view, Appearance value) {
        if (!value.software().isBlank()) view.software = value.software();
        String loader = resourceLoader(value.software(), value.loader());
        if (!loader.isBlank()) view.loader = loader;
        if (!value.version().isBlank()) view.version = value.version();
        view.environment.put("collaboration.icon", value.icon());
    }

    static String resourceLoader(String software, String loader) {
        String selected = Objects.requireNonNullElse(loader, "");
        String runtime = Objects.requireNonNullElse(software, "");
        return selected.isBlank() || "NONE".equalsIgnoreCase(selected) || "VANILLA".equalsIgnoreCase(selected) && !runtime.isBlank()
                ? runtime : selected;
    }

    public List<ClientServerView> views() { synchronized (sessions) { return List.copyOf(views.values()); } }

    public CollaborationGuestTarget admit(String accountId, Server server, Authorization authorization,
                                          Map<String, CapabilityDescriptor> hostActions, CollaborationGuestAccess access,
                                          int maxMessageBytes, BooleanSupplier active) {
        Objects.requireNonNull(authorization);
        CollaborationGuestTarget previous;
        List<CollaborationGuestTarget> retired = new ArrayList<>();
        synchronized (sessions) {
            selectAccount(access.participant().userId(), retired);
            previous = sessions.get(authorization.sessionId());
        }
        retired.forEach(CollaborationGuestTarget::close);
        if (previous != null && previous.matches(accountId, server, authorization)) {
            previous.refresh(server, hostActions);
            return previous;
        }
        CollaborationGuestTarget target = new CollaborationGuestTarget(accountId, server, authorization, hostActions, access, maxMessageBytes, active,
                null, deviceDownloads);
        boolean changed;
        synchronized (sessions) {
            changed = sessions.get(authorization.sessionId()) != previous;
            if (!changed) {
                sessions.put(authorization.sessionId(), target);
                views.put(server.id(), target.view());
                appearanceLoads.remove(server.id());
                Identity identity = Identity.of(server);
                Identity previousIdentity = identities.put(server.id(), identity);
                if (previousIdentity != null && !previousIdentity.equals(identity)) {
                    presentations.remove(server.id());
                    forget(server.id());
                }
                Presentation saved = presentation(server);
                target.restoreName(saved.name(server));
                Appearance appearance = saved.appearance() == null ? server.appearance() : saved.appearance();
                if (appearance != null) target.restoreAppearance(appearance);
                String expected = subject;
                target.observeAppearance(value -> remember(expected, target, null, value));
                target.observeName(value -> remember(expected, target, value, null));
            }
        }
        if (changed) {
            target.close();
            throw new IllegalStateException("Collaboration Session Changed. Try Again");
        }
        if (previous != null) previous.close();
        target.refreshMetadata();
        return target;
    }

    public CollaborationGuestTarget get(String sessionId) {
        CollaborationGuestTarget target = retained(sessionId);
        return target != null && target.active() ? target : null;
    }

    CollaborationGuestTarget retained(String sessionId) {
        synchronized (sessions) { return sessions.get(sessionId); }
    }

    @Override public boolean needsState(String sessionId) {
        CollaborationGuestTarget target = get(sessionId);
        return target != null && target.state() == ServerState.UNKNOWN;
    }

    @Override public Async<Void> refreshState(String sessionId) {
        CollaborationGuestTarget target = get(sessionId);
        if (target == null || !target.capabilities().action("server.state").available()) return Async.completed(null);
        return target.capabilities().status(target.view()).thenApply(ignored -> null);
    }

    public List<CollaborationGuestTarget> targets() {
        List<CollaborationGuestTarget> snapshot;
        synchronized (sessions) { snapshot = List.copyOf(sessions.values()); }
        return snapshot.stream().filter(CollaborationGuestTarget::active).toList();
    }

    public void event(CollaborationWire.Message message) {
        CollaborationGuestTarget target = get(message.sessionId());
        if (target != null) target.event(message);
    }

    public void remove(String sessionId) {
        CollaborationGuestTarget target;
        synchronized (sessions) { target = sessions.remove(sessionId); }
        if (target != null) {
            target.close();
            synchronized (sessions) {
                if (views.get(target.id()) == target.view()) {
                    Map<String, String> environment = new LinkedHashMap<>(target.view().environment);
                    environment.remove("collaboration.session");
                    environment.put("state", "UNKNOWN");
                    environment.put("currentState", "UNKNOWN");
                    target.view().environment = environment;
                }
            }
        }
    }

    public void clear() {
        List<CollaborationGuestTarget> previous;
        synchronized (sessions) { previous = List.copyOf(sessions.values()); sessions.clear(); views.values().forEach(ServerIconProvider::releaseSharedIcon); views.clear(); identities.clear(); presentations.clear(); appearanceLoads.clear(); store = null; subject = ""; }
        previous.forEach(CollaborationGuestTarget::close);
    }

    @Override public void close() { clear(); }
}
