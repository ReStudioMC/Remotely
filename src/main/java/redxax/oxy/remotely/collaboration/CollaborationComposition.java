package redxax.oxy.remotely.collaboration;

import restudio.rebase.collaboration.ServerCollaborationRuntime;
import restudio.rebase.collaboration.ServerCollaborationOwner;
import restudio.rebase.collaboration.ServerCollaborationModels;
import restudio.rebase.collaboration.ServerCollaborationClient;
import restudio.rebase.collaboration.CollaborationGuestAccess;
import restudio.rebase.collaboration.CollaborationService;
import restudio.rescreen.render.FrameSchedule;
import redxax.oxy.remotely.ui.collaboration.CollaborationCursors;
import restudio.rebase.collaboration.CollaborationRecovery;
import restudio.rebase.collaboration.CollaborationGuestSessions;
import restudio.rebase.collaboration.CollaborationControllerTransport;
import restudio.rebase.controller.ControllerOperation;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.collaboration.ServerCollaborationModels.Participant;
import restudio.rebase.collaboration.ServerCollaborationModels.RespondRequest;
import restudio.rebase.collaboration.ServerCollaborationModels.Session;
import restudio.rebase.collaboration.ServerCollaborationRuntime.Snapshot;
import redxax.oxy.remotely.host.ApplicationHost;
import restudio.rebase.ui.screens.collaboration.CollaborationScreen;
import restudio.rebase.restudio.community.ReStudioCommunityProviders;
import restudio.rebase.restudio.community.ReStudioCommunityProvider;
import restudio.rebase.restudio.community.ReStudioCommunityProvider.AccountSnapshot;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.ServerDetailsTarget;
import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import redxax.oxy.remotely.ui.server.ServerTerminalPlatform;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsController;
import redxax.oxy.remotely.ui.settings.controllers.ServerCollaborationSettingsProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.websocket.WebSocketTransport;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rebase.collaboration.ServerCollaborationModels.JoinRequest;

import java.time.Duration;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.HashSet;
import java.util.function.Consumer;
import java.util.Objects;
import java.util.function.Supplier;

public final class CollaborationComposition implements AutoCloseable {
    private static final long REJOIN_DELAY_MS = 3_000;
    private static final long REJOIN_MAX_DELAY_MS = 60_000;
    private static final int REJOIN_ATTEMPTS = 8;
    private static final ServerTerminalPlatform.Access SIGN_IN = new ServerTerminalPlatform.Access("Sign In To Connect", Identifier.icon("ReCollab.png"), "", null);
    private static final ServerTerminalPlatform.Access UNAVAILABLE = new ServerTerminalPlatform.Access("Server Access Is Unavailable", Identifier.icon("ReCollab.png"), "", null);
    private volatile ServerCollaborationRuntime runtime;
    private volatile boolean ready;
    private final WebSocketTransport transport;
    private final Clock clock;
    private final Supplier<Async<CollaborationRecovery>> recoveryFactory;
    private final List<Runnable> readyActions = new ArrayList<>();
    private final List<Consumer<ServerCollaborationRuntime>> preparingActions = new ArrayList<>();
    private volatile Async<Void> recoveryAttempt;
    private Throwable recoveryFailure;
    private Notification recoveryNotice;
    private final ServerCollaborationClient client;
    private final TaskScheduler scheduler;
    private Presence presence;
    private TaskScheduler.ScheduledTask presencePoll;
    private final Set<String> receiptNotices = new HashSet<>();
    private final Set<String> receiptReads = new HashSet<>();
    private ServerCollaborationOwner localOwner;
    private final Map<String, ServerCollaborationOwner> remoteOwners = new LinkedHashMap<>();
    private final Map<String, Consumer<Snapshot>> ownerListeners = new LinkedHashMap<>();
    private RemotelyClient attachedClient;
    private CollaborationCursors cursors;
    private final Map<ReSyncFlowClient, ReSyncTarget> reSyncTargets = new WeakHashMap<>();
    private record ReSyncTarget(Object target, int generation, String authority) { }
    private final Map<String, CursorAttempt> cursorAttempts = new LinkedHashMap<>();
    private record CursorAttempt(String session, long retryAt) { }
    private final CollaborationGuests guests = new CollaborationGuests(this::appearanceChanged);
    private final Supplier<String> accountAuthority;
    private final Supplier<String> accountSubject;
    private final List<Runnable> cleanup = new ArrayList<>();
    private volatile boolean closed;
    private boolean released;
    private boolean closeRunning;
    private Async<Void> closeAttempt;
    private String authority;
    private final Map<String, Object> owners = new LinkedHashMap<>();
    private final Map<String, String> resources = new LinkedHashMap<>();
    private final Set<String> notices = new HashSet<>();
    private Consumer<Snapshot> listener;
    private JoinPrompt joinPrompt;
    private Async<List<Server>> directoryLoading;
    private final Map<String, Async<Participant>> joining = new LinkedHashMap<>();
    private final Map<String, String> joinFailures = new LinkedHashMap<>();
    private final Map<String, Rejoin> rejoins = new LinkedHashMap<>();
    private Map<String, Server> directory = Map.of();
    private Map<String, String> ownedResources = Map.of();
    private Map<String, ServerTerminalPlatform.Access> connections = Map.of();
    private Map<String, CollaborationService> cursorServices = Map.of();
    private AccountSnapshot identityProfile;
    private CollaborationService.Identity ownerIdentity;
    private Map<String, List<Participant>> cursorParticipants = Map.of();

    public CollaborationComposition(ServerCollaborationClient client, WebSocketTransport transport, Clock clock,
                                    TaskScheduler scheduler, Supplier<String> accountAuthority, Supplier<String> accountSubject,
                                    CollaborationRecovery recovery) {
        this(client, transport, clock, scheduler, accountAuthority, accountSubject, () -> Async.completed(Objects.requireNonNull(recovery)), false);
        runtime = new ServerCollaborationRuntime(client, transport, clock, scheduler, accountAuthority, accountSubject, guests, () -> null, Objects.requireNonNull(recovery), server -> !reactor(server));
        localOwner = ServerCollaborationOwner.local(runtime);
        ready = true;
        presencePoll = scheduler.schedule(this::keepPresence, Duration.ZERO);
    }

    public CollaborationComposition(ServerCollaborationClient client, WebSocketTransport transport, Clock clock,
                                    TaskScheduler scheduler, Supplier<String> accountAuthority, Supplier<String> accountSubject,
                                    Supplier<Async<CollaborationRecovery>> recoveryFactory) {
        this(client, transport, clock, scheduler, accountAuthority, accountSubject, recoveryFactory, true);
    }

    private CollaborationComposition(ServerCollaborationClient client, WebSocketTransport transport, Clock clock,
                                     TaskScheduler scheduler, Supplier<String> accountAuthority, Supplier<String> accountSubject,
                                     Supplier<Async<CollaborationRecovery>> recoveryFactory, boolean opening) {
        this.accountAuthority = Objects.requireNonNull(accountAuthority);
        this.accountSubject = Objects.requireNonNull(accountSubject);
        this.client = Objects.requireNonNull(client);
        this.scheduler = Objects.requireNonNull(scheduler);
        this.transport = Objects.requireNonNull(transport);
        this.clock = Objects.requireNonNull(clock);
        this.recoveryFactory = Objects.requireNonNull(recoveryFactory);
        authority = currentAuthority();
        if (opening) retryRecovery();
    }

    public synchronized void onPreparing(Consumer<ServerCollaborationRuntime> action) {
        if (closed || ready) throw new IllegalStateException("Collaboration Preparation Has Already Ended");
        preparingActions.add(Objects.requireNonNull(action));
    }

    public synchronized void onReady(Runnable action) {
        if (closed) throw new IllegalStateException("Collaboration Is Closed");
        if (ready) Objects.requireNonNull(action).run();
        else readyActions.add(Objects.requireNonNull(action));
    }

    public Async<Void> observeRecovery() {
        Async<Void> attempt = recoveryAttempt;
        if (attempt == null) return Async.completed(null);
        Async<Void> result = Async.pending();
        attempt.whenComplete((ignored, failure) -> {
            if (failure == null) result.complete(null);
            else result.fail(failure);
        });
        return result;
    }

    public synchronized Async<Void> retryRecovery() {
        if (closed) return Async.failed(new IllegalStateException("Collaboration Is Closed"));
        if (ready) return Async.completed(null);
        if (recoveryAttempt != null && !recoveryAttempt.isDone()) return recoveryAttempt;
        Async<Void> result = Async.pending();
        recoveryAttempt = result;
        recoveryFailure = null;
        if (recoveryNotice != null) recoveryNotice.update().message("Preparing Collaboration").loading(true).autoSlideOut(false).action(null).commit();
        Async<CollaborationRecovery> opening;
        try { opening = runtime == null ? Objects.requireNonNull(recoveryFactory.get()) : Async.completed(null); }
        catch (Throwable failure) { opening = Async.failed(failure); }
        Async.withTimeout(opening, scheduler, Duration.ofSeconds(10)).whenComplete((store, failure) -> {
            synchronized (CollaborationComposition.this) {
                if (closed) { result.complete(null); return; }
                try {
                    if (failure instanceof Async.Cancellation cancelled) throw cancelled;
                    if (failure != null) throw new IllegalStateException("Collaboration Recovery Storage Is Unavailable", failure);
                    if (runtime == null) {
                        runtime = new ServerCollaborationRuntime(client, transport, clock, scheduler, accountAuthority, accountSubject, guests, () -> null, Objects.requireNonNull(store), server -> !reactor(server));
                        localOwner = ServerCollaborationOwner.local(runtime);
                    }
                    for (Consumer<ServerCollaborationRuntime> action : List.copyOf(preparingActions)) {
                        action.accept(runtime);
                        preparingActions.remove(action);
                    }
                    ready = true;
                    authority = currentAuthority();
                    presencePoll = scheduler.schedule(this::keepPresence, Duration.ZERO);
                    if (attachedClient != null) attach(attachedClient);
                    for (Runnable action : List.copyOf(readyActions)) {
                        action.run();
                        readyActions.remove(action);
                    }
                    if (recoveryNotice != null) recoveryNotice.update().message("Collaboration Ready").description("Sharing Is Available")
                            .loading(false).type(Notification.Type.SUCCESS).autoSlideOut(true).action(null).commit();
                    result.complete(null);
                } catch (Throwable problem) {
                    ready = false;
                    if (presencePoll != null) presencePoll.cancel();
                    if (problem instanceof Async.Cancellation) { result.fail(problem); return; }
                    recoveryFailure = problem;
                    ReLog.logger(LogTypes.APPLICATION).component(CollaborationComposition.class).warn("Collaboration Preparation Failed", problem);
                    showRecoveryFailure();
                    result.fail(problem);
                }
            }
        });
        return result;
    }

    private synchronized void showRecoveryFailure() {
        if (closed || attachedClient == null || recoveryFailure == null) return;
        attachedClient.getHost().execute(() -> {
            synchronized (CollaborationComposition.this) {
                if (closed || ready || recoveryFailure == null) return;
                if (recoveryNotice == null || !recoveryNotice.visible) recoveryNotice = new Notification.Builder().message("Collaboration Unavailable")
                        .description("Recovery Storage Could Not Open. Try Again")
                        .type(Notification.Type.WARN).autoSlideOut(false).cause(recoveryFailure).action("Retry", this::retryRecovery).build();
                else recoveryNotice.update().message("Collaboration Unavailable").description("Recovery Storage Could Not Open. Try Again")
                        .loading(false).type(Notification.Type.WARN).autoSlideOut(false).cause(recoveryFailure).action("Retry", this::retryRecovery).commit();
            }
        });
    }

    private synchronized void keepPresence() {
        if (closed || !ready) return;
        String account = currentAuthority();
        if (!account.equals(authority)) { accountChanged(); return; }
        if (account.isBlank()) {
            presencePoll = scheduler.schedule(this::keepPresence, Duration.ofSeconds(15));
            return;
        }
        refreshDirectory();
        if (presence == null) presence = new Presence(account);
        Presence lease = presence;
        if (lease.work != null && !lease.work.isDone()) return;
        Async<Void> actual;
        try { actual = client.presence(lease.opened ? "PUT" : "POST", lease.id); }
        catch (Throwable failure) { actual = Async.failed(failure); }
        Async<Void> sent = actual;
        Async<Void> request = Async.withTimeout(actual, scheduler, Duration.ofSeconds(15));
        lease.work = request;
        request.whenComplete((ignored, failure) -> {
            if (failure != null) sent.cancel();
            synchronized (CollaborationComposition.this) {
                if (closed) return;
                if (presence != lease || lease.closed || !lease.account.equals(currentAuthority())) {
                    retirePresence(lease);
                    return;
                }
                if (failure == null) {
                    lease.opened = true;
                    presencePoll = scheduler.schedule(this::keepPresence, Duration.ofSeconds(15));
                } else {
                    presence = null;
                    retirePresence(lease).whenComplete((nothing, cleanup) -> {
                        synchronized (CollaborationComposition.this) {
                            if (!closed && presence == null) presencePoll = scheduler.schedule(this::keepPresence, Duration.ofSeconds(15));
                        }
                    });
                }
            }
        });
    }

    private synchronized Async<Void> stopPresence() {
        if (presencePoll != null) presencePoll.cancel();
        presencePoll = null;
        Presence lease = presence;
        presence = null;
        return lease == null ? Async.completed(null) : retirePresence(lease);
    }

    private synchronized Async<Void> retirePresence(Presence lease) {
        if (lease.retirement != null) return lease.retirement;
        lease.closed = true;
        Async<Void> result = Async.pending();
        lease.retirement = result;
        Async<Void> pending = lease.work == null ? Async.completed(null) : lease.work.handle((ignored, failure) -> null);
        pending.thenCompose(ignored -> lease.account.equals(currentAuthority()) ? Async.withTimeout(client.presence("DELETE", lease.id), scheduler, Duration.ofSeconds(15)) : Async.completed(null))
                .whenComplete((ignored, failure) -> result.complete(null));
        return result;
    }

    private static final class Presence {
        private final String account;
        private final String id = UUID.randomUUID().toString();
        private boolean opened;
        private boolean closed;
        private Async<Void> work;
        private Async<Void> retirement;
        private Presence(String account) { this.account = account; }
    }

    private synchronized void refreshDirectory() {
        if (closed || directoryLoading != null || authority.isBlank()) return;
        String expected = authority;
        Async<List<Server>> work = runtime.discover();
        directoryLoading = work;
        refreshConnections(runtime.snapshot());
        work.whenComplete((values, failure) -> {
            synchronized (CollaborationComposition.this) {
                if (directoryLoading == work) directoryLoading = null;
                if (closed || !expected.equals(currentAuthority())) return;
                refreshConnections(runtime.snapshot());
                RemotelyClient client = attachedClient;
                if (failure == null && client != null) client.getHost().execute(() -> {
                    if (expected.equals(currentAuthority())) notifyOwner(client, runtime.snapshot());
                });
            }
        });
    }

    public ServerCollaborationRuntime runtime() { return ready ? runtime : null; }
    public TaskScheduler scheduler() { return scheduler; }
    public Supplier<String> accountAuthority() { return accountAuthority; }
    public Supplier<String> accountSubject() { return accountSubject; }

    public synchronized void accountChanged() {
        if (!ready) { authority = currentAuthority(); return; }
        synchronized (receiptNotices) { receiptNotices.clear(); }
        synchronized (receiptReads) { receiptReads.clear(); }
        String current = currentAuthority();
        if (closed) return;
        if (current.equals(authority)) { refreshConnections(runtime.snapshot()); return; }
        stopPresence();
        authority = current;
        if (directoryLoading != null) directoryLoading.cancel();
        directoryLoading = null;
        joining.values().forEach(Async::cancel);
        joining.clear();
        joinFailures.clear();
        rejoins.clear();
        directory = Map.of();
        ownedResources = Map.of();
        connections = Map.of();
        cursorServices = Map.of();
        identityProfile = null;
        ownerIdentity = null;
        cursorParticipants = Map.of();
        cursorAttempts.clear();
        presencePoll = scheduler.schedule(this::keepPresence, Duration.ZERO);
        closeRemoteOwners();
        owners.clear();
        reSyncTargets.clear();
        resources.clear();
        notices.clear();
        closeJoinPrompt();
        runtime.accountChanged();
    }

    private String currentAuthority() {
        String value = accountAuthority.get();
        return value == null ? "" : value;
    }

    public synchronized void owner(String sourceId, Object target) {
        accountChanged();
        if (!closed) owners.put(Objects.requireNonNull(sourceId), Objects.requireNonNull(target));
    }

    public synchronized void owner(String sourceId, Object target, ServerCollaborationOwner control) {
        owner(sourceId, target);
        ServerCollaborationOwner previous = remoteOwners.get(sourceId);
        if (previous != null && previous != control) throw new IllegalStateException("Retire The Previous Owner Projection First");
        if (previous == control) return;
        remoteOwners.put(sourceId, Objects.requireNonNull(control));
        Consumer<Snapshot> listener = ignored -> {
            RemotelyClient current = attachedClient;
            if (current != null && ready) current.getHost().execute(() -> { if (ready && !closed) notifyOwner(current, runtime.snapshot()); });
        };
        ownerListeners.put(sourceId, listener);
        control.addListener(listener);
    }

    public synchronized void retireOwner(String sourceId, ServerCollaborationOwner expected) {
        if (!remoteOwners.remove(sourceId, expected)) return;
        Consumer<Snapshot> listener = ownerListeners.remove(sourceId);
        if (listener != null) expected.removeListener(listener);
        expected.close();
    }

    public synchronized ServerCollaborationOwner ownerControl(String sourceId) { return remoteOwners.getOrDefault(sourceId, ready ? localOwner : null); }

    private Snapshot ownerSnapshot(Snapshot local) {
        Map<String, ServerCollaborationRuntime.Binding> bindings = new LinkedHashMap<>();
        Map<String, Server> servers = new LinkedHashMap<>();
        Map<String, Session> sessions = new LinkedHashMap<>();
        Map<String, ServerCollaborationRuntime.Approval> approvals = new LinkedHashMap<>();
        Map<String, ServerCollaborationRuntime.Allowance> allowances = new LinkedHashMap<>();
        local.bindings().forEach(value -> bindings.put(value.sourceId(), value)); local.servers().forEach(value -> servers.put(value.id(), value));
        local.sessions().forEach(value -> sessions.put(value.id(), value)); local.approvals().forEach(value -> approvals.put(value.id(), value)); local.allowances().forEach(value -> allowances.put(value.id(), value));
        Set<String> remoteServers = new HashSet<>();
        remoteOwners.values().forEach(owner -> owner.snapshot().bindings().stream().filter(value -> value.server() != null).forEach(value -> remoteServers.add(value.server().id())));
        Set<String> replacedSessions = new HashSet<>();
        sessions.values().stream().filter(value -> remoteServers.contains(value.serverId())).forEach(value -> replacedSessions.add(value.id()));
        sessions.values().removeIf(value -> remoteServers.contains(value.serverId()));
        approvals.values().removeIf(value -> remoteServers.contains(value.serverId()));
        allowances.values().removeIf(value -> replacedSessions.contains(value.sessionId()));
        for (ServerCollaborationOwner owner : remoteOwners.values()) {
            Snapshot view = owner.snapshot();
            view.bindings().forEach(value -> bindings.put(value.sourceId(), value)); view.servers().forEach(value -> servers.put(value.id(), value));
            view.sessions().forEach(value -> sessions.put(value.id(), value)); view.approvals().forEach(value -> approvals.put(value.id(), value)); view.allowances().forEach(value -> allowances.put(value.id(), value));
        }
        return new Snapshot(List.copyOf(bindings.values()), List.copyOf(servers.values()), List.copyOf(sessions.values()), List.copyOf(approvals.values()), List.copyOf(allowances.values()), local.error());
    }

    private ServerCollaborationOwner sessionOwner(String sessionId) {
        List<ServerCollaborationOwner> matches = remoteOwners.values().stream().filter(owner -> owner.snapshot().sessions().stream().anyMatch(value -> value.id().equals(sessionId))).toList();
        if (matches.size() > 1) throw new IllegalStateException("Owner Source Association Is Ambiguous");
        return matches.isEmpty() ? localOwner : matches.getFirst();
    }

    private void closeRemoteOwners() {
        remoteOwners.forEach((source, owner) -> { Consumer<Snapshot> listener = ownerListeners.get(source); if (listener != null) owner.removeListener(listener); owner.close(); });
        ownerListeners.clear(); remoteOwners.clear();
    }

    public synchronized String resourceId(String sourceId) {
        return closed ? "" : resources.getOrDefault(sourceId, ownedResources.getOrDefault(sourceId, ""));
    }

    public synchronized void attach(RemotelyClient client) {
        if (closed || listener != null) return;
        attachedClient = client;
        if (cursors == null) {
            cursors = new CollaborationCursors(client, this);
            onClose(cursors::close);
        }
        if (!ready) { showRecoveryFailure(); return; }
        onClose(CollaborationScreen.installServers(ReStudioCommunityProviders.current(), runtime, scheduler, accountAuthority, this::hostControls, this::nativeServer,
                (screen, server) -> { if (!closed) open(screen, server, client); }, this::serverPanel));
        listener = value -> {
            String expected = runtime.snapshotAuthority();
            client.getHost().execute(() -> { if (expected.equals(currentAuthority())) notifyOwner(client, value); });
        };
        runtime.addListener(listener);
        notifyOwner(client, runtime.snapshot());
    }

    public synchronized void bindCursorSource(Screen screen, Supplier<CollaborationCursors.View> view, Supplier<List<CollaborationCursors.Channel>> sources) {
        if (!closed && cursors != null) cursors.bind(screen, view, sources);
    }

    public synchronized void bindReSyncTarget(ReSyncFlowClient source, Object target) {
        if (closed || source == null || target == null || !source.isConnectedState() || !source.handshakeObservation().authenticated()) return;
        ReSyncTarget next = new ReSyncTarget(target, source.collaborationGeneration(), currentAuthority());
        if (next.equals(reSyncTargets.get(source))) return;
        reSyncTargets.entrySet().removeIf(entry -> entry.getKey().collaborationGeneration() != entry.getValue().generation()
                || !entry.getKey().isConnectedState() || !entry.getValue().authority().equals(currentAuthority()));
        if (reSyncTargets.size() < 64 || reSyncTargets.containsKey(source)) reSyncTargets.put(source, next);
    }

    public synchronized Object reSyncTarget(ReSyncFlowClient source) {
        ReSyncTarget target = reSyncTargets.get(source);
        if (closed || target == null) return source;
        if (source.collaborationGeneration() != target.generation() || !source.isConnectedState() || !target.authority().equals(currentAuthority())) {
            reSyncTargets.remove(source);
            return source;
        }
        return target.target();
    }

    public synchronized String followingReSyncSession(ReSyncFlowClient source) {
        return closed || cursors == null ? "" : cursors.reSyncSession(source);
    }

    public synchronized boolean overridesReSyncCursor(ReSyncFlowClient source, String session) {
        return !closed && cursors != null && cursors.overridesReSyncCursor(source, session);
    }

    public synchronized boolean overridesReSyncGraphCursor(ReSyncFlowClient source, String session, Screen graph) {
        return !closed && cursors != null && cursors.overridesReSyncGraphCursor(source, session, graph);
    }

    private void appearanceChanged() {
        ServerCollaborationRuntime selected = runtime;
        if (!closed && selected != null) selected.presentationChanged();
    }

    private synchronized void notifyOwner(RemotelyClient client, Snapshot snapshot) {
        if (closed || !authority.equals(currentAuthority())) return;
        snapshot = ownerSnapshot(snapshot);
        List<Server> shared = snapshot.servers().stream().filter(server -> !reactor(server)).toList();
        guests.discover(accountSubject.get(), shared);
        guests.loadAppearances(accountSubject.get(), shared, client.getHost().serverScreenHost(client)::collaborationHostedLocally,
                runtime::appearance);
        Map<String, Server> listed = new LinkedHashMap<>();
        snapshot.servers().forEach(server -> listed.put(server.id(), server));
        directory = Map.copyOf(listed);
        Map<String, String> owned = new LinkedHashMap<>();
        listed.values().stream().filter(server -> !reactor(server) && server.ownerId().equals(accountSubject.get())).forEach(server -> owned.put(server.sourceId(), server.id()));
        ownedResources = Map.copyOf(owned);
        Map<String, List<Participant>> participants = new LinkedHashMap<>();
        for (Server server : listed.values()) {
            if (reactor(server) || !server.ownerId().equals(accountSubject.get())) continue;
            ServerCollaborationOwner control = ownerControl(server.sourceId());
            if (control == null) continue;
            List<Participant> connected = control.connectedParticipants(server.id()).stream().filter(peer -> !peer.userId().equals(accountSubject.get())).toList();
            if (!connected.isEmpty()) participants.put(server.id(), connected);
        }
        if (!cursorParticipants.equals(participants)) cursorParticipants = Map.copyOf(participants);
        refreshConnections(snapshot);
        FrameSchedule.request();
        Map<String, Owner> targets = new LinkedHashMap<>();
        resources.clear();
        snapshot.bindings().forEach(binding -> {
            if (binding.bound() && binding.server() != null && !reactor(binding.server())) resources.put(binding.sourceId(), binding.server().id());
            if (binding.bound() && binding.server() != null && !reactor(binding.server()) && owners.containsKey(binding.sourceId())) {
                targets.put(binding.server().id(), new Owner(binding.server(), owners.get(binding.sourceId())));
            }
        });
        Set<String> pending = new HashSet<>();
        String account = authority;
        for (Session session : snapshot.sessions()) {
            Owner target = targets.get(session.serverId());
            if (target == null || !"ACTIVE".equals(session.state())) continue;
            for (Participant participant : session.participants()) {
                if (!"PENDING".equals(participant.state())) continue;
                String key = "join:" + session.id() + ":" + participant.id() + ":" + participant.revision();
                pending.add(key);
                if (notices.contains(key)) continue;
                Notification notification = new Notification.Builder().message("User Requested To Join")
                        .description((participant.displayName().isBlank() ? participant.username() : participant.displayName())
                                + " Wants To Join " + target.server().name())
                        .image(Identifier.icon("steve.png")).type(Notification.Type.INFO).dismissAfterSeconds(20)
                        .action("Accept", Identifier.icon("checkmark.png"), () -> acceptJoin(client, account, key, session, participant))
                        .action("Deny", Identifier.icon("close.png"), () -> respondJoin(client, account, key, session, participant, null))
                        .action("Review", () -> openJoin(client, account, key, target.server(), session, participant)).build();
                ReStudioCommunityProvider provider = ReStudioCommunityProviders.current();
                provider.loadAvatarId(participant.userId(), participant.avatarUrl()).whenComplete((icon, error) -> client.getHost().execute(() -> {
                    if (!closed && account.equals(currentAuthority()) && ReStudioCommunityProviders.current() == provider && icon != null) {
                        notification.update().image(icon).commit();
                    }
                }));
            }
        }
        for (ServerCollaborationRuntime.Approval approval : snapshot.approvals()) {
            Owner target = targets.get(approval.serverId());
            if (target == null) continue;
            String key = "approval:" + approval.id();
            pending.add(key);
            if (notices.contains(key)) continue;
            new Notification.Builder().message("Collaboration Approval")
                    .description(approval.displayName() + " Requested " + approval.action() + " " + approval.path())
                    .type(Notification.Type.INFO).action("Review", () -> openOwner(client, account, key, target.target())).build();
        }
        notices.clear();
        notices.addAll(pending);
        if (joinPrompt != null && (!pending.contains(joinPrompt.notice()) || !currentJoin(joinPrompt))) closeJoinPrompt();
    }

    private synchronized void openJoin(RemotelyClient client, String account, String notice, Server server, Session session, Participant participant) {
        if (closed || !account.equals(currentAuthority()) || !notices.contains(notice)) return;
        Screen owner = ScreenManager.getInstance().getCurrentScreen();
        if (owner == null) return;
        closeJoinPrompt();
        PopupWidget popup = new PopupWidget.Builder("Join Request").build();
        popup.setVisible(false);
        JoinPrompt prompt = new JoinPrompt(account, notice, session, participant, popup);
        if (!currentJoin(prompt)) return;
        joinPrompt = prompt;
        PopupWidget.Builder builder = new PopupWidget.Builder(popup).width(Math.min(620, Math.max(280, owner.width - 30)))
                .setMinSize(280, 0).setAntiOutOfBound(true).setResizable(false).virtualizeRows(true)
                .padding(5).rowGap(4).onClose(() -> closeJoinPrompt(prompt));
        ServerCollaborationSettingsController.joinPrompt(builder, server, participant,
                review -> decideJoin(client, prompt, review), () -> decideJoin(client, prompt, null),
                () -> joinPrompt == prompt && currentJoin(prompt));
        builder.build();
        popup.setOwnerScreen(owner);
        popup.setAnimateLayout(false);
        popup.fitContentHeight(Math.max(120, ScreenManager.getInstance().getDesktopWorkArea().height() - 20));
        popup.centerOnOwner();
        popup.show();
    }

    private synchronized void decideJoin(RemotelyClient client, JoinPrompt prompt, Boolean review) {
        if (joinPrompt != prompt || !currentJoin(prompt)) return;
        respondJoin(client, prompt.account(), prompt.notice(), prompt.session(), prompt.participant(), review);
    }

    private synchronized void acceptJoin(RemotelyClient client, String account, String notice, Session session, Participant participant) {
        if (!currentJoin(account, session, participant)) return;
        boolean review = participant.reviewRequired() || ownerSnapshot(runtime.snapshot()).servers().stream()
                .anyMatch(server -> server.id().equals(session.serverId()) && server.policy().reviewRequired());
        respondJoin(client, account, notice, session, participant, review);
    }

    private synchronized void respondJoin(RemotelyClient client, String account, String notice, Session session, Participant participant, Boolean review) {
        if (!notices.contains(notice) || !currentJoin(account, session, participant)) return;
        if (joinPrompt != null && joinPrompt.notice().equals(notice)) closeJoinPrompt();
        Async<Participant> result = review == null ? sessionOwner(session.id()).deny(session.id(), participant.id())
                : sessionOwner(session.id()).accept(session.id(), participant.id(), new RespondRequest(participant.revision(), "ACCEPT",
                participant.permissions(), participant.scopes(), review));
        result.whenComplete((accepted, failure) -> client.getHost().execute(() -> {
            if (closed || !account.equals(currentAuthority())) return;
            if (failure != null) Notification.error("Join Request Failed", failure);
            else new Notification(review == null ? "Join Denied" : "Join Accepted",
                    participant.displayName().isBlank() ? participant.username() : participant.displayName(), Notification.Type.INFO);
        }));
    }

    private boolean currentJoin(JoinPrompt prompt) {
        return currentJoin(prompt.account(), prompt.session(), prompt.participant());
    }

    private boolean currentJoin(String account, Session session, Participant participant) {
        if (closed || !account.equals(currentAuthority())) return false;
        Snapshot current = ownerSnapshot(runtime.snapshot());
        boolean bound = current.bindings().stream().anyMatch(binding -> binding.bound() && binding.server() != null
                && binding.server().enabled() && binding.server().id().equals(session.serverId())
                && binding.server().ownerId().equals(session.ownerId()));
        return bound && current.sessions().stream().anyMatch(value -> value.id().equals(session.id())
                && value.serverId().equals(session.serverId()) && value.ownerId().equals(session.ownerId())
                && value.generation().equals(session.generation()) && "ACTIVE".equals(value.state())
                && value.participants().stream().anyMatch(peer -> peer.equals(participant) && "PENDING".equals(peer.state())));
    }

    private synchronized void closeJoinPrompt(JoinPrompt prompt) {
        if (joinPrompt == prompt) closeJoinPrompt();
    }

    private void closeJoinPrompt() {
        JoinPrompt prompt = joinPrompt;
        joinPrompt = null;
        if (prompt != null) ScreenManager.getInstance().execute(() -> {
            prompt.popup().getRows().forEach(row -> row.getWidgets().forEach(WidgetCleanup::cleanup));
            prompt.popup().hide();
        });
    }

    private record Owner(Server server, Object target) {}
    private record JoinPrompt(String account, String notice, Session session, Participant participant, PopupWidget popup) {}

    private synchronized void openOwner(RemotelyClient client, String account, String notice, Object target) {
        if (closed || !account.equals(currentAuthority()) || !notices.contains(notice)) return;
        Screen screen = ScreenManager.getInstance().getCurrentScreen();
        ServerScreenHost host = client.getHost().serverScreenHost(client);
        ClientServerView server = host.serverView(target);
        if (server == null) host.openServerConfiguration(screen, target);
        else host.openServerConfiguration(screen, server, "ReCollab", "");
    }

    public synchronized void onClose(Runnable action) {
        if (released) action.run();
        else cleanup.add(Objects.requireNonNull(action));
    }

    public static boolean isGuest(Object value) {
        if (value instanceof CollaborationGuestTarget) return true;
        if (value instanceof ServerDetailsTarget target) return isGuest(target.value());
        if (value instanceof RemoteServerConfigurationTarget target) return isGuest(target.view());
        return value instanceof ClientServerView server && "COLLABORATION".equalsIgnoreCase(server.backendType);
    }

    private static boolean reactor(Server server) {
        return server != null && "HOSTED".equals(server.kind());
    }

    public CollaborationGuestTarget guest(Object value) {
        if (closed || !ready) return null;
        if (value instanceof CollaborationGuestTarget target) {
            CollaborationGuestTarget current = guest(target.view());
            return current != null && current.accountId().equals(target.accountId()) ? current : null;
        }
        if (value instanceof ServerDetailsTarget target) return guest(target.value());
        if (value instanceof RemoteServerConfigurationTarget target) return guest(target.view());
        if (!(value instanceof ClientServerView server) || !isGuest(server) || server.environment == null) return null;
        if (reactor(directory.get(server.identifier))) return null;
        String session = server.environment.get("collaboration.session");
        CollaborationGuestTarget target = session == null ? null : guests.get(session);
        if (target == null) {
            CollaborationGuestAccess access = runtime.guest(server.identifier);
            if (access != null && access.authorization() != null) target = guests.get(access.authorization().sessionId());
        }
        return target != null && target.id().equals(server.identifier) ? target : null;
    }

    public synchronized Async<Void> disconnectTerminal(ClientServerView server) {
        if (closed || !ready || !authority.equals(currentAuthority()) || server == null || !isGuest(server) || server.environment == null) return Async.completed(null);
        rejoins.remove(server.identifier);
        String session = server.environment.get("collaboration.session");
        CollaborationGuestTarget target = session == null ? null : guests.retained(session);
        if (target == null || !target.id().equals(server.identifier)) return Async.completed(null);
        return runtime.disconnect(session, target.authorization().participantId());
    }

    public synchronized List<ClientServerView> views() {
        if (closed || !ready || !authority.equals(currentAuthority())) return List.of();
        return guests.views().stream().filter(view -> {
            Server server = directory.get(view.identifier);
            return server != null && !reactor(server) && (attachedClient == null || !attachedClient.getHost().serverScreenHost(attachedClient).collaborationHostedLocally(server));
        }).toList();
    }

    public synchronized String sourceId(ClientServerView view) {
        Server server = directory.get(view.identifier);
        return server == null ? "" : server.sourceId();
    }

    public synchronized ServerTerminalPlatform.Access connection(ClientServerView view) {
        if (closed || !authority.equals(currentAuthority())) return SIGN_IN;
        if (guest(view) != null) return null;
        return connections.getOrDefault(view.identifier, UNAVAILABLE);
    }

    private void refreshConnections(Snapshot snapshot) {
        Map<String, ServerTerminalPlatform.Access> values = new LinkedHashMap<>();
        Map<String, CollaborationService> services = new LinkedHashMap<>();
        CollaborationService.Identity identity = ownerIdentity();
        List<String> due = new ArrayList<>();
        for (Server server : directory.values()) {
            if (reactor(server)) continue;
            CollaborationGuestAccess guest = runtime.guest(server.id());
            ServerCollaborationOwner control = server.ownerId().equals(accountSubject.get()) ? ownerControl(server.sourceId()) : null;
            CollaborationService service = control == null ? null : control.collaboration(server.id());
            if (service == null) service = guest == null ? runtime.collaboration(server.id()) : guest.collaboration();
            if (service != null) {
                if (identity != null && server.ownerId().equals(identity.subjectId()) && !identity.equals(service.localIdentity())) service.identify(identity);
                services.put(server.id(), service);
            }
            if (guest != null) {
                rejoins.computeIfAbsent(server.id(), ignored -> new Rejoin()).attempts = 0;
                continue;
            }
            Session session = server.session();
            for (Session candidate : snapshot.sessions()) {
                if (!candidate.serverId().equals(server.id())) continue;
                if (session == null || Long.parseLong(candidate.generation()) > Long.parseLong(session.generation())
                        || candidate.generation().equals(session.generation()) && Long.parseLong(candidate.revision()) >= Long.parseLong(session.revision())) session = candidate;
            }
            String participantId = session == null ? "" : session.guestParticipantId();
            Participant participant = session == null || participantId.isBlank() ? null : session.participants().stream()
                    .filter(value -> value.id().equals(participantId)).findFirst().orElse(null);
            boolean active = server.enabled() && server.hostingAllowed() && session != null && "ACTIVE".equals(session.state());
            boolean pending = active && participant != null && participant.state().equals("PENDING");
            boolean accepted = active && participant != null && participant.state().equals("ACCEPTED");
            boolean sending = joining.containsKey(server.id());
            boolean owner = server.ownerId().equals(accountSubject.get());
            if (active && participant != null && "REVOKED".equals(participant.state())) rejoins.remove(server.id());
            Rejoin rejoin = rejoins.get(server.id());
            if (rejoin != null && active && !pending && !accepted && !sending && clock.millis() >= rejoin.next) due.add(server.id());
            String failure = joinFailures.getOrDefault(server.id(), "");
            boolean refreshing = !active && directoryLoading != null;
            String message = refreshing ? "Refreshing Servers" : sending || accepted ? "Connecting" : pending ? "Waiting For The Owner To Accept"
                    : !server.enabled() ? "Sharing Is Turned Off" : !active ? "Host Unavailable"
                    : !failure.isBlank() ? failure : owner ? "Connect To Your Server" : "Request Access To Connect";
            boolean ready = active && !pending && !accepted && !sending;
            boolean refreshable = !active && !refreshing && !sending;
            String label = ready ? owner ? "Connect" : "Request Access" : refreshable ? "Refresh" : "";
            Identifier icon = sending || accepted || refreshing ? Identifier.animatedIcon("loadingGreen") : Identifier.icon("ReCollab.png");
            values.put(server.id(), new ServerTerminalPlatform.Access(message, icon, label, ready ? () -> connect(server.id()) : refreshable ? this::refreshDirectory : null));
        }
        connections = Map.copyOf(values);
        if (!cursorServices.equals(services)) cursorServices = Map.copyOf(services);
        due.forEach(this::rejoin);
    }

    private void rejoin(String id) {
        Rejoin rejoin = rejoins.get(id);
        if (rejoin.attempts >= REJOIN_ATTEMPTS) { rejoins.remove(id); return; }
        rejoin.next = clock.millis() + Math.min(REJOIN_MAX_DELAY_MS, REJOIN_DELAY_MS << rejoin.attempts);
        rejoin.attempts++;
        ReLog.logger(LogTypes.NETWORK).component(CollaborationComposition.class).operation("Rejoin").with("server", id)
                .with("attempt", rejoin.attempts).info("Rejoining Shared Server");
        scheduler.execute(() -> connect(id));
    }

    private static boolean refused(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SecurityException || cause instanceof ServerCollaborationRuntime.Failure rejected && !rejected.retryable()) return true;
        }
        return false;
    }

    private static final class Rejoin {
        private long next;
        private int attempts;
    }

    private CollaborationService.Identity ownerIdentity() {
        AccountSnapshot profile = ReStudioCommunityProviders.current().accountSnapshot();
        if (currentAuthority().isBlank() || !profile.authenticated() || profile.userId().isBlank() || !profile.userId().equals(accountSubject.get())) return null;
        if (!profile.equals(identityProfile)) {
            String name = profile.displayName().isBlank() ? profile.username() : profile.displayName();
            ownerIdentity = CollaborationService.Identity.owner(profile.userId(), name.trim(), profile.avatarUrl().trim());
            identityProfile = profile;
        }
        return ownerIdentity;
    }

    private synchronized void connect(String id) {
        if (closed || !authority.equals(currentAuthority()) || joining.containsKey(id)) return;
        Server server = directory.get(id);
        if (server == null || reactor(server)) return;
        String expected = authority;
        joinFailures.remove(id);
        Async<Participant> work = runtime.join(server, new JoinRequest(UUID.randomUUID().toString(), List.of(), List.of(), false));
        joining.put(id, work);
        refreshConnections(runtime.snapshot());
        work.whenComplete((participant, failure) -> ScreenManager.getInstance().execute(() -> {
            synchronized (CollaborationComposition.this) {
                if (closed || !expected.equals(currentAuthority()) || !joining.remove(id, work)) return;
                if (failure != null) joinFailures.put(id, Objects.requireNonNullElse(failure.getMessage(), "Connection Failed"));
                if (failure != null ? refused(failure) : !"ACCEPTED".equals(participant.state())) rejoins.remove(id);
                refreshConnections(runtime.snapshot());
            }
        }));
    }

    public synchronized CollaborationService cursorService(String resourceId, boolean attach) {
        if (closed || !ready || !authority.equals(currentAuthority())) return null;
        Server server = directory.get(resourceId);
        if (reactor(server)) return null;
        if (server != null && server.ownerId().equals(accountSubject.get())) {
            Object target = ownedTarget(server);
            if (target != null) {
                if (attach && attachedClient != null) attachedClient.getHost().serverScreenHost(attachedClient).prepareCollaboration(target);
                ServerCollaborationOwner control = ownerControl(server.sourceId());
                return control == null ? null : control.collaboration(resourceId);
            }
        }
        CollaborationGuestAccess guest = runtime.guest(resourceId);
        if (guest != null) return guest.collaboration();
        CollaborationService service = runtime.collaboration(resourceId);
        if (service != null) return service;
        if (!attach) return null;
        if (server == null || !server.ownerId().equals(accountSubject.get()) || !server.enabled() || !server.hostingAllowed()
                || server.session() == null || !"ACTIVE".equals(server.session().state()) || joining.containsKey(resourceId)) return null;
        CursorAttempt previous = cursorAttempts.get(resourceId);
        if (previous == null || !previous.session().equals(server.session().id()) || previous.retryAt() <= System.currentTimeMillis()) {
            cursorAttempts.put(resourceId, new CursorAttempt(server.session().id(), System.currentTimeMillis() + 30000));
            connect(resourceId);
        }
        return null;
    }

    public synchronized Map<String, CollaborationService> cursorServices() {
        return closed || !ready || !authority.equals(currentAuthority()) ? Map.of() : cursorServices;
    }

    public synchronized Map<String, List<Participant>> cursorParticipants() {
        return closed || !ready || !authority.equals(currentAuthority()) ? Map.of() : cursorParticipants;
    }

    public synchronized Object cursorTarget(String resourceId) {
        if (closed || !ready || !authority.equals(currentAuthority())) return null;
        Server server = directory.get(resourceId);
        if (reactor(server)) return reactorTarget(server);
        Object owner = server == null ? null : ownedTarget(server);
        if (owner != null) return owner;
        CollaborationGuestAccess access = runtime.guest(resourceId);
        CollaborationGuestTarget target = access == null || access.authorization() == null ? null : guests.get(access.authorization().sessionId());
        if (target != null && target.active()) return target.view();
        return null;
    }

    private Object reactorTarget(Server server) {
        if (closed || attachedClient == null || !authority.equals(currentAuthority())) return null;
        ServerScreenHost host = attachedClient.getHost().serverScreenHost(attachedClient);
        Object target = host.collaborationTarget(server);
        return target != null && !isGuest(target) && "RESTUDIO".equalsIgnoreCase(host.identity(target).backendType()) ? target : null;
    }

    private Object ownedTarget(Server server) {
        if (attachedClient == null || !server.ownerId().equals(accountSubject.get())) return null;
        ServerScreenHost host = attachedClient.getHost().serverScreenHost(attachedClient);
        Object target = host.collaborationTarget(server);
        if (target == null) {
            Object previous = owners.get(server.sourceId());
            if (host.collaborationTargetCurrent(server, previous)) target = previous;
            else owners.remove(server.sourceId());
        }
        if (target != null && !isGuest(target)) owners.put(server.sourceId(), target);
        return target != null && !isGuest(target) ? target : null;
    }

    private synchronized boolean nativeServer(Server server) {
        if (closed) return false;
        if (reactor(server)) return true;
        Object target = ownedTarget(server);
        if (target == null) return false;
        attachedClient.getHost().serverScreenHost(attachedClient).prepareCollaboration(target);
        return true;
    }

    public synchronized String cursorServerName(String resourceId) {
        Server server = directory.get(resourceId);
        return server == null ? resourceId : server.name();
    }

    public synchronized String cursorResource(Object target) {
        if (closed || attachedClient == null || target == null) return "";
        ServerScreenHost host = attachedClient.getHost().serverScreenHost(attachedClient);
        if ("RESTUDIO".equalsIgnoreCase(host.identity(target).backendType())) return "";
        CollaborationGuestTarget guest = guest(target);
        if (guest != null) return guest.id();
        String resource = Objects.requireNonNullElse(host.collaborationResourceId(target), "");
        return reactor(directory.get(resource)) ? "" : resource;
    }

    public void openShared(Screen parent, RemotelyClient client) {
        if (!closed) CollaborationScreen.openTab(parent, "SERVERS", ReStudioCommunityProviders.current());
    }

    private CollaborationScreen.ServerPanel serverPanel(Screen screen, Server server) {
        if (reactor(server)) return new CollaborationScreen.ServerPanel() {
            @Override public List<Setting> settings() { return List.of(); }
            @Override public boolean current() { return !closed; }
            @Override public void close() { }
        };
        RemotelyClient client;
        Object target;
        synchronized (this) {
            client = closed ? null : attachedClient;
            target = ownedTarget(server);
        }
        ServerCollaborationSettingsProvider connected = client == null ? ServerCollaborationSettingsProvider.unavailable()
                : client.getHost().serverScreenHost(client).collaborationSettings(target == null ? server : target);
        ServerCollaborationOwner control;
        boolean available;
        boolean local;
        synchronized (this) {
            control = ownerControl(server.sourceId());
            available = serverControlAvailable(control, server);
            local = control == localOwner;
        }
        ServerCollaborationSettingsProvider provider = available && connected.runtime() == control ? connected
                : available && local ? new ServerCollaborationSettingsProvider(control, server.sourceId(), "", connected.reviewRecovery())
                : ServerCollaborationSettingsProvider.unavailable(connected.reason().isBlank()
                ? "Access Can Be Shared Here. Open This Server On Its Host To Connect Sharing Controls" : connected.reason());
        ServerCollaborationSettingsController controller = new ServerCollaborationSettingsController(() -> screen, provider,
                () -> { if (screen instanceof ReScreen owner) owner.requestLayoutUpdate(); });
        return new CollaborationScreen.ServerPanel() {
            @Override public List<Setting> settings() { return controller.getSettings(); }
            @Override public boolean current() {
                synchronized (CollaborationComposition.this) {
                    return !closed && ownerControl(server.sourceId()) == control && serverControlAvailable(control, server) == available;
                }
            }
            @Override public void close() { controller.cleanup(); }
        };
    }

    private boolean serverControlAvailable(ServerCollaborationOwner control, Server server) {
        return !closed && !reactor(server) && control != null && server.ownerId().equals(accountSubject.get())
                && (remoteOwners.get(server.sourceId()) == control || serverBound(control, server));
    }

    private synchronized boolean hostControls(Server server) {
        return serverControlAvailable(ownerControl(server.sourceId()), server);
    }

    private boolean serverBound(ServerCollaborationOwner control, Server server) {
        return !closed && server.ownerId().equals(accountSubject.get()) && control.snapshot().bindings().stream()
                .anyMatch(value -> value.sourceId().equals(server.sourceId()) && value.server() != null
                        && value.server().id().equals(server.id()) && value.server().ownerId().equals(server.ownerId()));
    }

    public void open(Screen parent, Server server, RemotelyClient client) {
        if (!ready) { showRecoveryFailure(); return; }
        Object owner;
        synchronized (this) { owner = reactor(server) ? reactorTarget(server) : ownedTarget(server); }
        if (owner != null) {
            if (!reactor(server)) client.getHost().serverScreenHost(client).prepareCollaboration(owner);
            if (!ServerDetailsScreen.reuse(parent, client, owner, false)) client.getHost().setScreen(new ServerDetailsScreen(parent, client, owner));
            return;
        }
        if (reactor(server)) { unavailable(); return; }
        CollaborationGuestAccess access = runtime.guest(server.id());
        CollaborationGuestTarget target = access == null || access.authorization() == null ? null
                : guests.get(access.authorization().sessionId());
        ClientServerView view = target == null ? views().stream().filter(value -> value.identifier.equals(server.id())).findFirst().orElse(null) : target.view();
        open(parent, view, client);
    }

    public void open(Screen parent, Object value, RemotelyClient client) {
        CollaborationGuestTarget target = guest(value);
        ClientServerView requested = target == null && value instanceof ClientServerView listed ? listed : target == null ? null : target.view();
        ClientServerView view = requested == null || !isGuest(requested) ? null : views().stream().filter(listed -> listed.identifier.equals(requested.identifier)).findFirst().orElse(null);
        if (view == null) {
            unavailable();
            return;
        }
        if (target != null) receiptNotice(target);
        if (!ServerDetailsScreen.reuse(parent, client, view, false)) client.getHost().setScreen(new ServerDetailsScreen(parent, client, view));
    }

    private void receiptNotice(CollaborationGuestTarget target) {
        List<CollaborationControllerTransport.Pending> pending = target.controllerTransport().pendingReceipts();
        if (pending.isEmpty() || !target.active()) return;
        CollaborationControllerTransport.Pending original = pending.getFirst();
        String key = target.sessionId() + ":" + original.read().request().namespace() + ":" + original.read().request().id();
        synchronized (receiptNotices) { if (receiptNotices.size() >= 256) receiptNotices.clear(); if (!receiptNotices.add(key)) return; }
        Notification[] owner = new Notification[1];
        owner[0] = new Notification.Builder().message("Server Action Needs Review")
                .description(target.name() + " Has An Action Awaiting Confirmation")
                .type(Notification.Type.WARN).autoSlideOut(false).action("Check Status", () -> checkReceipt(target, original, key, owner[0])).build();
    }

    private void checkReceipt(CollaborationGuestTarget target, CollaborationControllerTransport.Pending original, String key, Notification notice) {
        if (!target.active()) return;
        synchronized (receiptReads) { if (!receiptReads.add(key)) return; }
        notice.update().message("Checking Server Action").loading(true).action(null).commit();
        target.controllerTransport().recover(original).whenComplete((receipt, failure) -> ScreenManager.getInstance().execute(() -> {
            synchronized (receiptReads) { receiptReads.remove(key); }
            if (!target.active()) { notice.update().message("Receipt Session Has Ended").loading(false).action(null).commit(); return; }
            if (failure != null) {
                notice.update().message("Receipt Needs Recovery").description("The Original Action Could Not Be Confirmed. Check Its Status Again").cause(failure)
                        .loading(false).type(Notification.Type.WARN).action("Check Status", () -> checkReceipt(target, original, key, notice)).commit();
                return;
            }
            boolean complete = receipt.terminal();
            String message = receipt.state() == ControllerOperation.State.SUCCEEDED ? "Server Action Completed"
                    : receipt.state() == ControllerOperation.State.CANCELLED ? "Server Action Cancelled"
                    : complete ? "Server Action Ended" : receipt.state() == ControllerOperation.State.RECOVERY || receipt.state() == ControllerOperation.State.EXPIRED ? "Server Action Needs Recovery" : "Server Action Is Pending";
            Notification.Updater update = notice.update().message(message).description(receipt.detail()).cause(null).loading(false)
                    .type(receipt.state() == ControllerOperation.State.SUCCEEDED ? Notification.Type.SUCCESS
                            : receipt.state() == ControllerOperation.State.CANCELLED ? Notification.Type.INFO : Notification.Type.WARN)
                    .action(null);
            if (!complete) update.action("Check Status", () -> checkReceipt(target, original, key, notice));
            update.commit();
            if (complete) receiptNotice(target);
        }));
    }

    public void openFiles(Screen parent, Object value, ApplicationHost host) {
        CollaborationGuestTarget target = guest(value);
        if (target == null) {
            unavailable();
            return;
        }
        List<RemotePath> roots = target.files().roots();
        if (roots.isEmpty() || !target.capabilities().action("file.list").available()) {
            new Notification("Files Unavailable", "This Session Has No Shared Folder", Notification.Type.WARN);
            return;
        }
        if (roots.size() == 1) {
            openFolder(parent, target, roots.getFirst(), host);
            return;
        }
        ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(parent);
        for (RemotePath root : roots) menu.addIconItem(root.asString(), "explorer.png",
                () -> openFolder(parent, target, root, host), "Open Shared Folder");
        if (parent instanceof ReScreen screen) screen.showContextMenu(parent.width / 2, parent.height / 2, menu);
        else new Notification("Choose A Shared Folder", "Open Files From The Server Screen", Notification.Type.WARN);
    }

    private void openFolder(Screen parent, CollaborationGuestTarget target, RemotePath root, ApplicationHost host) {
        if (guest(target) == null) {
            unavailable();
            return;
        }
        host.setScreen(new FileExplorerScreen(parent, target.view(), root, root, false, target.files()));
    }

    private static void unavailable() {
        new Notification("Collaboration Unavailable", "The Shared Session Has Ended", Notification.Type.WARN);
    }

    public Async<Void> drainedClose() {
        Async<Void> attempt;
        synchronized (this) {
            closed = true;
            closeJoinPrompt();
            if (released) return Async.completed(null);
            if (closeRunning) return closeAttempt;
            attempt = Async.pending();
            closeAttempt = attempt;
            closeRunning = true;
        }
        Async<Void> drain;
        try { drain = (runtime == null ? Async.<Void>completed(null) : runtime.drainedClose()).thenCompose(ignored -> stopPresence()); }
        catch (Throwable failure) {
            synchronized (this) { closeRunning = false; }
            attempt.fail(failure);
            return attempt;
        }
        attempt.onCancel(drain::cancel);
        drain.whenComplete((ignored, failure) -> {
            if (failure != null) {
                synchronized (this) { closeRunning = false; }
                attempt.fail(failure);
                return;
            }
            try {
                release();
                synchronized (this) { closeRunning = false; }
                attempt.complete(null);
            } catch (Throwable error) {
                synchronized (this) { closeRunning = false; }
                attempt.fail(error);
            }
        });
        return attempt;
    }

    private void release() {
        if (listener != null) {
            runtime.removeListener(listener);
            listener = null;
        }
        Throwable failure = null;
        while (true) {
            List<Runnable> actions;
            synchronized (this) {
                actions = List.copyOf(cleanup);
                if (actions.isEmpty()) {
                    released = true;
                    readyActions.clear();
                    preparingActions.clear();
                    if (recoveryNotice != null) recoveryNotice.update().loading(false).action(null).commit();
                    closeRemoteOwners();
                    attachedClient = null;
                    owners.clear();
                    reSyncTargets.clear();
                    resources.clear();
                    notices.clear();
                    closeJoinPrompt();
                    return;
                }
            }
            for (Runnable action : actions) {
                try {
                    action.run();
                    synchronized (this) { cleanup.remove(action); }
                } catch (Throwable error) {
                    if (failure == null) failure = error;
                    else failure.addSuppressed(error);
                }
            }
            if (failure != null) break;
        }
        if (failure instanceof RuntimeException error) throw error;
        if (failure instanceof Error error) throw error;
        if (failure != null) throw new IllegalStateException("Could Not Close Collaboration", failure);
    }

    @Override
    public void close() {
        drainedClose().whenComplete((ignored, failure) -> {
            if (failure != null) ScreenManager.getInstance().execute(() -> new Notification.Builder().message("Collaboration Recovery Pending")
                    .description("Server Actions Are Still Settling. Keep This Session Open And Retry Close")
                    .type(Notification.Type.WARN).cause(failure).action("Retry Close", this::close).build());
        });
    }
}
