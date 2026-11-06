package redxax.oxy.remotely.agent;

import com.google.gson.JsonObject;
import com.google.gson.Gson;
import redxax.oxy.remotely.agent.resync.ReSyncAgentTools;
import redxax.oxy.remotely.agent.resync.ReSyncQaAgentTools;
import redxax.oxy.remotely.agent.catalog.AgentDirectory;
import redxax.oxy.remotely.agent.transport.AcpAgentTransport;
import redxax.oxy.remotely.agent.transport.AgentMcpEndpoint;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import redxax.oxy.remotely.agent.transport.AgentControls;
import redxax.oxy.remotely.data.flow.ReSyncAccess;
import restudio.rebase.agent.AgentAvailability;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentContribution;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.files.AgentFileRegistry;
import restudio.rebase.agent.files.FileAgentTools;
import restudio.rebase.agent.resources.ResourceAgentContribution;
import restudio.rebase.agent.resources.ResourceAgentTarget;
import restudio.rebase.agent.server.AgentServerRegistry;
import restudio.rebase.agent.server.ServerAgentTools;
import restudio.rebase.agent.server.AgentControllerTools;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.Async;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.HashSet;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class AgentService implements AutoCloseable {
    public enum HistoryState { LOADING, READY, FAILED }
    public record History(HistoryState state, String detail) {}

    public interface Connector {
        AgentAvailability availability(AgentProfile profile);

        AgentTransport create(AgentSession session);

        default boolean initialTarget(AgentSession session, String serverId) { return true; }

        default Async<AgentTransport> prepare(AgentSession session) { return Async.supply(() -> create(session)); }

        default Async<AgentTransport> prepare(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current) {
            if (!current.getAsBoolean()) return Async.failed(new IllegalStateException("Agent Connection Request Was Retired"));
            return prepare(session).thenApply(transport -> {
                if (!current.getAsBoolean()) {
                    transport.close();
                    throw new IllegalStateException("Agent Connection Request Was Retired");
                }
                return transport;
            });
        }

        default Async<AgentTransport> prepare(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current, Consumer<Throwable> onClosed) {
            return prepare(session, profile, generation, current);
        }
    }

    public record Ports(AgentServerRegistry servers, AgentFileRegistry files, TaskScheduler scheduler,
                        Function<String, ResourceAgentTarget> resources, ReSyncAccess resync,
                        AgentAccess access) {
        public Ports {
            Objects.requireNonNull(servers, "servers");
            Objects.requireNonNull(files, "files");
            Objects.requireNonNull(scheduler, "scheduler");
            Objects.requireNonNull(resources, "resources");
            Objects.requireNonNull(resync, "resync");
            Objects.requireNonNull(access, "access");
        }
    }

    private final String application;
    private final String definitionRevision;
    private final AgentContext.Runtime runtime;
    private final Ports ports;
    private final Connector connector;
    private final Consumer<Runnable> dispatch;
    private final AuthorityFence fence;
    private final AgentTargets targets;
    private final AgentDirectory directory;
    private final AgentThreadStore threadStore;
    private final Supplier<AgentThreadStore.Owner> historyOwners;
    private final Map<JournalKey, AgentThreadStore.Thread> journals = new LinkedHashMap<>();
    private final Set<AgentThreadStore.Owner> restoredOwners = new HashSet<>();
    private final Set<AgentThreadStore.Owner> restoringOwners = new HashSet<>();
    private long journalRevision;
    private long savedJournalRevision;
    private boolean flushing;
    private final Map<AgentSession, Long> journalStamps = new LinkedHashMap<>();
    private final Map<Long, Async<Void>> journalAcks = new LinkedHashMap<>();
    private String historyFailure = "";
    private History historyState = new History(HistoryState.LOADING, "Loading Saved Conversations");
    private Async<Void> historyReady = Async.pending();
    private record JournalKey(AgentThreadStore.Owner owner, String id) {}
    private final Map<String, SessionEntry> sessions = new LinkedHashMap<>();
    private boolean publishingProfiles;
    private long sessionsRevision;
    private long retainedRevision = -1;
    private List<AgentSession> retainedSessions = List.of();
    private long visibleRevision = -1;
    private String visibleUser = "";
    private List<AgentSession> visibleSessions = List.of();
    private AgentSession session;
    private volatile Map<String, ConnectIntent> connectIntents = Map.of();
    private long connectSequence;
    private final Set<String> starting = new HashSet<>();
    private final Map<String, Recovery> recovering = new LinkedHashMap<>();

    private static final class Recovery {
        private final ConnectIntent origin;
        private final AgentProfile profile;
        private final AgentSession.Settings settings;
        private final AgentSession.Resumption resumption;
        private long generation;
        private int attempts;
        private TaskScheduler.ScheduledTask timer;

        private Recovery(ConnectIntent origin, AgentSession.Settings settings, AgentSession.Resumption resumption, long generation) {
            this.origin = origin;
            this.profile = origin.session().snapshot().profile();
            this.settings = settings;
            this.resumption = resumption;
            this.generation = generation;
        }
    }

    private record ConnectIntent(long id, String sessionId, AgentSession session, long generation, AgentProfile profile,
                                 AgentAccess.Connection authority) {}

    private record SessionEntry(AgentSession session, AgentThreadStore.Owner owner) {}
    private final List<AutoCloseable> resources = new ArrayList<>();
    private volatile boolean closed;
    private volatile boolean closing;

    public AgentService(String application, String definitionRevision, AgentContext.Runtime runtime,
                        Ports ports, Connector connector, Consumer<Runnable> dispatch) {
        this(application, definitionRevision, runtime, ports, connector, dispatch, null);
    }

    public AgentService(String application, String definitionRevision, AgentContext.Runtime runtime,
                        Ports ports, Connector connector, Consumer<Runnable> dispatch, AgentDirectory directory) {
        this(application, definitionRevision, runtime, ports, connector, dispatch, directory, null, null);
    }

    public AgentService(String application, String definitionRevision, AgentContext.Runtime runtime,
                        Ports ports, Connector connector, Consumer<Runnable> dispatch, AgentDirectory directory,
                        AgentThreadStore threadStore, Supplier<AgentThreadStore.Owner> historyOwners) {
        if (application == null || application.isBlank()) throw new IllegalArgumentException("Application Identity Is Required");
        if (definitionRevision == null || definitionRevision.isBlank()) throw new IllegalArgumentException("Definition Revision Is Required");
        this.application = application;
        this.definitionRevision = definitionRevision;
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.ports = Objects.requireNonNull(ports, "ports");
        this.connector = Objects.requireNonNull(connector, "connector");
        fence = Objects.requireNonNull(ports.access().fence(), "fence");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
        targets = new AgentTargets(ports.servers());
        this.directory = directory;
        this.threadStore = threadStore;
        this.historyOwners = historyOwners;
        if (threadStore != null && historyOwners == null) throw new IllegalArgumentException("Conversation Owner Provider Is Required");
        if (directory != null) {
            directory.publication(this::publishProfiles);
            own(directory);
        }
        if (threadStore == null) {
            historyState = new History(HistoryState.READY, "");
            historyReady.complete(null);
        } else {
            Async<Void> loading = historyReady;
            try { threadStore.execute(() -> loadJournal(loading)); }
            catch (RuntimeException failure) { historyLoadFailed(loading, failure); }
        }
    }

    private void loadJournal(Async<Void> loading) {
        try {
            List<AgentThreadStore.Thread> stored = threadStore.load();
            boolean pruning = threadStore.pruning();
            synchronized (this) {
                if (closed || closing || historyReady != loading) throw new IllegalStateException("Agent Service Is Closed Or Loading Was Retired");
                for (AgentThreadStore.Thread thread : stored) journals.put(new JournalKey(thread.owner(), thread.id()), thread);
                if (pruning) journalRevision++;
                historyState = new History(HistoryState.READY, "");
            }
            loading.complete(null);
            scheduleFlush();
        } catch (RuntimeException failure) { historyLoadFailed(loading, failure); }
    }

    private void historyLoadFailed(Async<Void> loading, RuntimeException failure) {
        synchronized (this) {
            if (historyReady == loading) {
                historyState = new History(HistoryState.FAILED, "Saved Conversations Could Not Be Loaded. Retry Loading To Continue");
                historyFailure = historyState.detail();
            }
        }
        loading.fail(failure);
    }

    public synchronized History historyState() { return historyState; }
    public synchronized boolean historyLoading() { return historyState.state() == HistoryState.LOADING; }
    public synchronized Async<Void> historyReady() { return historyReady; }

    public Async<Void> reloadHistory() {
        Async<Void> result;
        synchronized (this) {
            if (closed) return Async.failed(new IllegalStateException("Agent Service Is Closed"));
            if (threadStore == null || historyState.state() != HistoryState.FAILED) return historyReady;
            historyState = new History(HistoryState.LOADING, "Loading Saved Conversations");
            historyFailure = "";
            historyReady = Async.pending();
            result = historyReady;
        }
        try { threadStore.execute(() -> loadJournal(result)); }
        catch (RuntimeException failure) { historyLoadFailed(result, failure); }
        return result;
    }

    public static Connector unavailable(String reason) {
        AgentAvailability availability = AgentAvailability.unavailable(reason);
        return new Connector() {
            @Override
            public AgentAvailability availability(AgentProfile profile) {
                return availability;
            }

            @Override
            public AgentTransport create(AgentSession session) {
                throw new IllegalStateException(availability.reason());
            }
        };
    }

    public static Connector connector(AgentAvailability availability, AgentTransport.Host host, TaskScheduler scheduler,
                                      Function<AgentSession, AgentMcpEndpoint.Bridge> bridge, String cwd,
                                      boolean allowDraft, Consumer<JsonObject> updates) {
        Objects.requireNonNull(availability, "availability");
        Objects.requireNonNull(host, "host");
        Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(bridge, "bridge");
        Objects.requireNonNull(updates, "updates");
        return new Connector() {
            @Override
            public AgentAvailability availability(AgentProfile profile) {
                return availability;
            }

            @Override
            public AgentTransport create(AgentSession session) {
                AgentSession.Snapshot captured = session.snapshot();
                return transport(session, captured.profile(), captured.generation(), () -> session.connectionCurrent(captured.generation()));
            }

            @Override
            public Async<AgentTransport> prepare(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current) {
                if (!current.getAsBoolean()) return Async.failed(new IllegalStateException("Agent Connection Request Was Retired"));
                return Async.supply(() -> transport(session, profile, generation, current));
            }

            @Override
            public Async<AgentTransport> prepare(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current, Consumer<Throwable> onClosed) {
                if (!current.getAsBoolean()) return Async.failed(new AgentTransport.Stale());
                return Async.supply(() -> transport(session, profile, generation, current, onClosed));
            }

            private AgentTransport transport(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current) {
                return transport(session, profile, generation, current, failure -> session.disconnected(generation, "Agent Connection Closed"));
            }

            private AgentTransport transport(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current, Consumer<Throwable> onClosed) {
                return new AcpAgentTransport(host, scheduler, bridge.apply(session), current,
                        cwd, allowDraft, profile.integrations(), event -> {
                            session.update(generation, event);
                            updates.accept(event);
                        }, onClosed);
            }
        };
    }

    public AgentAvailability availability(AgentProfile profile) {
        synchronized (this) {
            if (closed || closing) return AgentAvailability.unavailable("Agent Service Is Closed");
        }
        if (directory != null) {
            AgentDirectory.HostAvailability host = directory.snapshot().host().get(AgentDirectory.Operation.CONNECT);
            if (host != null && !host.available()) return AgentAvailability.unavailable(host.reason());
            if (!savedConnection(profile)) return AgentAvailability.unavailable("Save The Current Agent Profile Before Connecting");
        }
        return connector.availability(profile);
    }

    public AgentSession open(String sessionId, AgentProfile profile, AgentToggles product, AgentToggles sessionPacks,
                             Set<String> selected, Map<String, AgentToggles> targetPacks) {
        return open(sessionId, profile, product, sessionPacks, selected, targetPacks, "");
    }

    public AgentSession open(String sessionId, AgentProfile profile, AgentToggles product, AgentToggles sessionPacks,
                             Set<String> selected, Map<String, AgentToggles> targetPacks, String initialTarget) {
        AgentThreadStore.Owner owner = currentOwner();
        synchronized (this) {
            if (closed || closing || publishingProfiles) throw new IllegalStateException("Agent Service Is Closed Or Publishing Profiles");
            if (historyState.state() != HistoryState.READY) throw new IllegalStateException(historyState.detail());
            if (sessions.containsKey(sessionId) || journals.containsKey(new JournalKey(owner, sessionId))) throw new IllegalArgumentException("Agent Session ID Already Exists");
            if (directory != null) {
                AgentProfile saved = directory.snapshot().profiles().get(profile.id());
                if (saved == null) throw new IllegalArgumentException("Save And Select An Agent Profile First");
                if (profile.revision().equals("legacy")) profile = saved;
                else if (!profile.equals(saved)) throw new IllegalArgumentException("Agent Profile Changed. Reload It Before Opening A Conversation");
            }
            if (sessions.values().stream().filter(entry -> entry.owner().equals(owner)).count() >= 32) throw new IllegalStateException("Conversation Limit Reached. Delete A Conversation First");
        }
        AgentSession.Settings settings = new AgentSession.Settings(application, runtime, product, sessionPacks, selected, targetPacks);
        AgentSession next = createSession(sessionId, profile, settings, owner);
        try {
            if (!connector.initialTarget(next, initialTarget)) throw new IllegalStateException("The Initial Agent Workspace Is Already Bound");
        } catch (RuntimeException failure) {
            next.close();
            throw failure;
        }
        boolean accepted;
        boolean authenticated = historyAccess(owner);
        synchronized (this) {
            accepted = !closed && !closing && !publishingProfiles && authenticated && !sessions.containsKey(sessionId)
                    && !journals.containsKey(new JournalKey(owner, sessionId))
                    && sessions.values().stream().filter(entry -> entry.owner().equals(owner)).count() < 32;
            if (accepted) {
                session = next;
                sessions.put(sessionId, new SessionEntry(next, owner));
                sessionsRevision++;
            }
        }
        if (!accepted) {
            next.close();
            throw new IllegalStateException("Conversation Could Not Be Opened. Refresh And Try Again");
        }
        journalChanged(next, owner);
        connect(next);
        return next;
    }

    public void draftPresent(String id, boolean present) {
        AgentThreadStore.Owner owner = conversationOwner();
        AgentSession retained;
        synchronized (this) {
            SessionEntry entry = sessions.get(id);
            if (closed || entry == null || !entry.owner().equals(owner)) return;
            retained = entry.session();
        }
        retained.draftPresent(present);
    }

    public AgentDirectory directory() {
        if (directory == null) throw new IllegalStateException("Agent Directory Is Unavailable");
        return directory;
    }

    public Async<AgentDirectory.Snapshot> selectProfile(String profileId, String expectedRevision) {
        return directory().select(profileId, expectedRevision);
    }

    public AgentSession openSelected(String sessionId, AgentToggles product, AgentToggles sessionPacks,
                                     Set<String> selected, Map<String, AgentToggles> targetPacks) {
        return openSelected(sessionId, product, sessionPacks, selected, targetPacks, "");
    }

    public AgentSession openSelected(String sessionId, AgentToggles product, AgentToggles sessionPacks,
                                     Set<String> selected, Map<String, AgentToggles> targetPacks, String initialTarget) {
        AgentProfile profile = directory().snapshot().selectedProfile();
        if (profile == null) throw new IllegalStateException("Select An Agent Profile");
        AgentSession current = session();
        AgentSession.Settings requested = new AgentSession.Settings(application, runtime, product, sessionPacks, selected, targetPacks);
        if (current != null && !current.started() && current.snapshot().profile().equals(profile) && current.settings().equals(requested)) {
            AgentSession.Snapshot captured = current.snapshot();
            if (captured.state() != AgentSession.State.CLOSED && connector.initialTarget(current, initialTarget)) {
                if (captured.state() != AgentSession.State.READY && captured.state() != AgentSession.State.CONNECTING) connect(current);
                return current;
            }
        }
        return open(sessionId, profile, product, sessionPacks, selected, targetPacks, initialTarget);
    }

    public List<AgentSession> sessions() {
        List<AgentSession> retained;
        synchronized (this) {
            if (retainedRevision != sessionsRevision) {
                retainedSessions = sessions.values().stream().map(SessionEntry::session).toList();
                retainedRevision = sessionsRevision;
            }
            retained = retainedSessions;
        }
        retained.forEach(AgentSession::refreshConnection);
        AgentThreadStore.Owner owner;
        try { owner = currentOwner(); }
        catch (RuntimeException unavailable) { return List.of(); }
        restoreLater(owner);
        boolean authenticated = historyAccess(owner);
        List<AgentSession> visible;
        synchronized (this) {
            if (closed || !authenticated || historyState.state() != HistoryState.READY) return List.of();
            String ownerKey = owner.userId() + "\n" + owner.realm();
            if (visibleRevision != sessionsRevision || !visibleUser.equals(ownerKey)) {
                visibleSessions = sessions.values().stream().filter(value -> value.owner().equals(owner)).map(SessionEntry::session).toList();
                visibleRevision = sessionsRevision;
                visibleUser = ownerKey;
            }
            visible = visibleSessions;
        }
        return visible;
    }

    public AgentSession selectSession(String id) {
        sessions();
        AgentThreadStore.Owner owner = currentOwner();
        AgentSession selected;
        synchronized (this) {
            if (closed || closing || publishingProfiles) throw new IllegalStateException("Agent Service Is Closed Or Publishing Profiles");
            SessionEntry entry = sessions.get(id);
            if (entry == null || !entry.owner().equals(owner)) throw new IllegalArgumentException("Conversation Is Unavailable");
            selected = entry.session();
            session = selected;
        }
        selected.refreshConnection();
        reconcileProfile(selected);
        return selected;
    }

    private AgentThreadStore.Owner currentOwner() {
        if (historyOwners != null) {
            AgentThreadStore.Owner owner = historyOwners.get();
            if (owner == null) throw new IllegalStateException("Sign In To Read Conversations");
            return owner;
        }
        AgentAccess.Identity identity = ports.access().identity();
        if (AuthorityFence.remainingNanos(identity.deadlineNanos(), System.nanoTime()) <= 0) throw new IllegalStateException("Sign In To Read Conversations");
        return new AgentThreadStore.Owner(identity.userId(), application + ":" + runtime.name());
    }

    private boolean historyAccess(AgentThreadStore.Owner owner) {
        try { return owner.equals(currentOwner()); }
        catch (RuntimeException unavailable) { return false; }
    }

    private AgentSession createSession(String id, AgentProfile profile, AgentSession.Settings settings, AgentThreadStore.Owner owner) {
        AgentSession created = new AgentSession(id, profile, settings, targets, ports.access(), definitionRevision,
                session -> {
                    List<AgentContribution> contributions = List.of(new ServerAgentTools(targets).contribution(), session.own(new AgentControllerTools(targets, ports.scheduler())).contribution(),
                            new FileAgentTools(ports.files(), ports.scheduler(), session, targets).contribution(),
                            new ResourceAgentContribution(session, ports.resources(), targets).contribution(),
                            session.own(new ReSyncAgentTools(ports.resync())).contribution(),
                            session.own(new ReSyncQaAgentTools(ports.resync())).contribution());
                    return contributions;
                }, dispatch);
        try {
            created.approvalScheduler(ports.scheduler());
            if (directory != null) created.controlMetadata(() -> directory.cachedControls(created.snapshot().profile()),
                    controls -> directory.rememberControls(created.snapshot().profile(), controls));
            created.journal(owner, this::conversationOwner);
            created.addListener(ignored -> journalChanged(created, owner));
            return created;
        } catch (RuntimeException failure) {
            try { created.close(); }
            catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private void restoreLater(AgentThreadStore.Owner owner) {
        synchronized (this) {
            if (closed || closing || historyState.state() != HistoryState.READY || restoredOwners.contains(owner) || !restoringOwners.add(owner)) return;
        }
        if (threadStore == null) {
            restoreOwner(owner);
            return;
        }
        try { threadStore.execute(() -> restoreOwner(owner)); }
        catch (RuntimeException failure) {
            synchronized (this) { restoringOwners.remove(owner); }
        }
    }

    private void restoreOwner(AgentThreadStore.Owner owner) {
        try {
            List<AgentThreadStore.Thread> stored;
            synchronized (this) {
                if (closed || closing || historyState.state() != HistoryState.READY || restoredOwners.contains(owner)) return;
                stored = journals.values().stream().filter(thread -> thread.owner().equals(owner) && !sessions.containsKey(thread.id())).toList();
            }
            for (AgentThreadStore.Thread thread : stored) {
                AgentSession restored = null;
                boolean accepted = false;
                boolean authenticated;
                try {
                    AgentProfile saved = directory == null ? null : directory.snapshot().profiles().get(thread.profileId());
                    AgentProfile profile = saved != null && saved.agentId().equals(thread.agentId()) ? saved
                            : new AgentProfile(thread.profileId(), thread.title(), thread.agentId(), thread.toggles());
                    AgentSession.Settings old = thread.settings();
                    AgentSession.Settings settings = new AgentSession.Settings(application, runtime, old.product(), old.session(), old.targets(), old.targetPacks());
                    restored = createSession(thread.id(), profile, settings, owner);
                    restored.restore(thread.updates(), thread.conversation(), thread.name());
                    authenticated = historyAccess(owner);
                    synchronized (this) {
                        accepted = !closed && !closing && authenticated && journals.containsKey(new JournalKey(owner, thread.id())) && !sessions.containsKey(thread.id());
                        if (accepted) {
                            sessions.put(thread.id(), new SessionEntry(restored, owner));
                            if (session == null) session = restored;
                            sessionsRevision++;
                        }
                    }
                } finally {
                    if (restored != null && !accepted) restored.close();
                }
                if (!authenticated) return;
            }
            boolean authenticated = historyAccess(owner);
            synchronized (this) {
                if (!closed && !closing && authenticated && journals.values().stream().filter(thread -> thread.owner().equals(owner)).allMatch(thread -> {
                    SessionEntry entry = sessions.get(thread.id());
                    return entry != null && entry.owner().equals(owner);
                })) restoredOwners.add(owner);
            }
        } finally {
            synchronized (this) { restoringOwners.remove(owner); }
        }
    }

    private void journalChanged(AgentSession value, AgentThreadStore.Owner owner) {
        acceptJournal(value, owner, value.journalSnapshot(owner));
        scheduleFlush();
    }

    private void acceptJournal(AgentSession value, AgentThreadStore.Owner owner, AgentSession.Journal captured) {
        if (captured == null) return;
        AgentProfile profile = captured.profile();
        AgentThreadStore.Thread next = new AgentThreadStore.Thread(owner, captured.transcript().sessionId(), profile.id(), profile.title(), profile.agentId(), profile.toggles(),
                captured.settings(), AgentThreadStore.retained(captured.transcript().updates()), captured.conversation(), captured.transcript().name());
        synchronized (this) {
            SessionEntry entry = sessions.get(next.id());
            if (closed || entry == null || entry.session() != value || !entry.owner().equals(owner)
                    || captured.revision() < journalStamps.getOrDefault(value, -1L)) return;
            journalStamps.put(value, captured.revision());
            JournalKey key = new JournalKey(owner, next.id());
            if (!captured.started() && !journals.containsKey(key)) return;
            if (!next.equals(journals.get(key))) {
                journals.put(key, next);
                journalRevision++;
            }
        }
    }

    private void scheduleFlush() {
        synchronized (this) {
            if (threadStore == null || historyState.state() != HistoryState.READY || flushing || journalRevision == savedJournalRevision) return;
            flushing = true;
        }
        try { threadStore.execute(this::flushJournal); }
        catch (RuntimeException failure) { saveFailed(failure); }
    }

    private void flushJournal() {
        while (true) {
            List<AgentThreadStore.Thread> captured;
            long revision;
            synchronized (this) { captured = List.copyOf(journals.values()); revision = journalRevision; }
            try { threadStore.save(captured); }
            catch (RuntimeException failure) {
                saveFailed(failure);
                return;
            }
            List<Async<Void>> completed = new ArrayList<>();
            boolean done;
            synchronized (this) {
                savedJournalRevision = revision;
                historyFailure = "";
                journalAcks.entrySet().removeIf(entry -> {
                    if (entry.getKey() > revision) return false;
                    completed.add(entry.getValue());
                    return true;
                });
                done = journalRevision == revision;
                if (done) flushing = false;
            }
            completed.forEach(ack -> ack.complete(null));
            if (done) return;
        }
    }

    private void saveFailed(RuntimeException failure) {
        List<Async<Void>> failed;
        boolean changed;
        String detail = saveFailure(failure);
        synchronized (this) {
            flushing = false;
            changed = !historyFailure.equals(detail);
            historyFailure = detail;
            failed = List.copyOf(journalAcks.values());
            journalAcks.clear();
        }
        if (changed) ReLog.logger(LogTypes.CONFIGURATION).component(AgentService.class).error("Agent Conversations Could Not Be Saved", failure);
        failed.forEach(ack -> ack.fail(failure));
    }

    private static String saveFailure(RuntimeException failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() || message.length() > 256 ? "Conversations Could Not Be Saved. Keep This Window Open And Retry" : message + ". Keep This Window Open Until Saving Succeeds";
    }

    public synchronized String historyFailure() { return historyFailure; }
    public synchronized boolean historyPending() { return journalRevision != savedJournalRevision; }
    public AgentThreadStore.Owner conversationOwner() {
        try { return currentOwner(); }
        catch (RuntimeException unavailable) { return null; }
    }
    public void saveHistory() { scheduleFlush(); }

    public Async<Void> deleteSession(String id) {
        AgentThreadStore.Owner owner = currentOwner();
        AgentSession removed;
        Async<Void> completion = Async.pending();
        synchronized (this) {
            if (closed || closing) throw new IllegalStateException("Agent Service Is Closed");
            SessionEntry entry = sessions.get(id);
            if (entry == null || !entry.owner().equals(owner)) throw new IllegalStateException("Conversation Is Unavailable");
            removed = entry.session();
            sessions.remove(id);
            journalStamps.remove(removed);
            removeIntent(id);
            journals.remove(new JournalKey(entry.owner(), id));
            journalRevision++;
            journalAcks.put(journalRevision, completion);
            sessionsRevision++;
            if (session == removed) session = sessions.values().stream().filter(value -> value.owner().equals(entry.owner())).map(SessionEntry::session).findFirst().orElse(null);
        }
        removed.close();
        if (threadStore == null) {
            synchronized (this) { journalAcks.values().remove(completion); }
            completion.complete(null);
        }
        else scheduleFlush();
        return completion;
    }

    private static void disconnect(AgentSession value, String reason) {
        AgentSession.Snapshot captured = value.snapshot();
        if (captured.state() != AgentSession.State.CLOSED) {
            value.disconnected(captured.generation(), reason);
        }
    }

    private static boolean sameConnection(AgentProfile previous, AgentProfile next) {
        return next != null && previous.id().equals(next.id()) && previous.agentId().equals(next.agentId())
                && previous.launch().equals(next.launch()) && previous.integrations().equals(next.integrations());
    }

    private void reconcileProfile(AgentSession value) {
        if (directory == null || value.snapshot().state() == AgentSession.State.CLOSED) return;
        AgentProfile captured = value.snapshot().profile();
        AgentProfile saved = directory.snapshot().profiles().get(captured.id());
        if (captured.equals(saved)) return;
        if (value.adoptRestoredProfile(saved)) return;
        if (sameConnection(captured, saved) && !captured.equals(saved)) value.configure(saved, value.settings());
    }

    private void publishProfiles(AgentDirectory.Stored previous, AgentDirectory.Stored next, Runnable expose) {
        List<AgentSession> retained;
        synchronized (this) {
            if (closed || closing || publishingProfiles) throw new IllegalStateException("Agent Profile Publication Is Unavailable");
            publishingProfiles = true;
            retained = sessions.values().stream().map(SessionEntry::session).toList();
        }
        boolean retiring = false;
        try {
            boolean policyChanged = retained.stream().filter(value -> value.snapshot().state() != AgentSession.State.CLOSED).anyMatch(value -> {
                AgentProfile captured = value.snapshot().profile();
                AgentProfile saved = next.profiles().stream().filter(profile -> profile.id().equals(captured.id())).findFirst().orElse(null);
                return !samePolicy(captured, saved);
            });
            if (policyChanged) {
                fence.beginLocal();
                retiring = true;
            }
            for (AgentSession current : retained) {
                AgentSession.Snapshot captured = current.snapshot();
                if (captured.state() == AgentSession.State.CLOSED) continue;
                AgentProfile saved = next.profiles().stream().filter(value -> value.id().equals(captured.profile().id())).findFirst().orElse(null);
                if (!sameConnection(captured.profile(), saved)) {
                    removeIntent(captured.id());
                    disconnect(current, "Saved Agent Launch Changed. Open A New Conversation To Continue");
                } else if (!captured.profile().equals(saved)) current.configure(saved, current.settings());
            }
            synchronized (this) {
                if (closed) throw new IllegalStateException("Agent Service Closed During Profile Publication");
            }
            expose.run();
        } finally {
            try {
                if (retiring) fence.endLocal();
            } finally {
                synchronized (this) { publishingProfiles = false; }
            }
        }
    }

    public AgentSession session() {
        List<AgentSession> visible = sessions();
        AgentSession current;
        AgentThreadStore.Owner owner;
        synchronized (this) {
            if (closed || closing || visible.isEmpty()) return null;
            if (!visible.contains(session)) session = visible.getFirst();
            current = session;
            SessionEntry entry = sessions.get(current.snapshot().id());
            if (entry == null || entry.session() != current) return null;
            owner = entry.owner();
        }
        current.refreshConnection();
        reconcileProfile(current);
        return historyAccess(owner) ? current : null;
    }

    public synchronized <T extends AutoCloseable> T own(T resource) {
        if (closed || closing) throw new IllegalStateException("Agent Service Is Closed");
        if (resources.size() >= 128) throw new IllegalStateException("Too Many Agent Service Resources");
        resources.add(Objects.requireNonNull(resource, "resource"));
        return resource;
    }

    public AgentTargets targets() {
        return targets;
    }

    public AgentAccess access() {
        return ports.access();
    }

    public void reconnect() {
        AgentSession current = session();
        synchronized (this) {
            if (closed || closing || publishingProfiles || current == null || session != current) throw new IllegalStateException("Agent Session Is Unavailable");
        }
        connect(current);
    }

    public void continueWithSavedContext(AgentSession expected, long generation) {
        AgentThreadStore.Owner owner = currentOwner();
        synchronized (this) {
            SessionEntry entry = sessions.get(expected.snapshot().id());
            if (closed || session != expected || entry == null || entry.session() != expected || !entry.owner().equals(owner)) {
                throw new IllegalStateException("The Conversation Changed");
            }
        }
        expected.continueWithSavedContext(generation);
        connect(expected);
    }

    private boolean savedConnection(AgentProfile captured) {
        if (directory == null) return true;
        AgentProfile saved = directory.snapshot().profiles().get(captured.id());
        return sameConnection(captured, saved);
    }

    private static boolean samePolicy(AgentProfile previous, AgentProfile next) {
        return sameConnection(previous, next) && previous.toggles().equals(next.toggles()) && previous.access() == next.access();
    }

    private boolean savedPolicy(AgentProfile profile) {
        return directory == null || samePolicy(profile, directory.snapshot().profiles().get(profile.id()));
    }

    private boolean owns(ConnectIntent intent) {
        ConnectIntent selected = connectIntents.get(intent.sessionId());
        return selected != null && selected.id() == intent.id();
    }

    private boolean active(ConnectIntent intent) {
        return !closed && !closing && owns(intent) && intent.authority().current();
    }

    private boolean intentCurrent(ConnectIntent intent, long generation) {
        if (!active(intent)) return false;
        AgentSession.Snapshot captured = intent.session().snapshot();
        return captured.generation() == generation && sameConnection(intent.profile(), captured.profile())
                && savedConnection(intent.profile()) && intent.session().connectionCurrent(generation) && active(intent);
    }

    private synchronized void removeIntent(String id) {
        if (!connectIntents.containsKey(id)) return;
        Map<String, ConnectIntent> next = new LinkedHashMap<>(connectIntents);
        next.remove(id);
        connectIntents = Map.copyOf(next);
    }

    private synchronized void retire(ConnectIntent intent) {
        if (owns(intent)) removeIntent(intent.sessionId());
    }

    private void fail(ConnectIntent intent, long generation, String detail) { fail(intent, generation, detail, false); }

    private void fail(ConnectIntent intent, long generation, String detail, boolean recovery) {
        synchronized (this) {
            if (closed || !owns(intent) || !starting.add(intent.sessionId())) return;
            removeIntent(intent.sessionId());
        }
        try { intent.session().fail(generation, detail, recovery); }
        finally { synchronized (this) { starting.remove(intent.sessionId()); } }
        Recovery retry;
        synchronized (this) { retry = recovering.get(intent.sessionId()); }
        if (retry != null && retry.generation == generation) {
            if (recovery) stopRecovery(retry);
            else {
                retry.generation = intent.session().snapshot().generation();
                scheduleRecovery(retry);
            }
        }
    }

    private void connectionClosed(ConnectIntent intent, long generation, Throwable failure) {
        AgentSession current = intent.session();
        AgentSession.Resumption resume = current.resumption();
        dispatch.accept(() -> {
            if (!intentCurrent(intent, generation)) return;
            if (current.snapshot().state() != AgentSession.State.READY) {
                fail(intent, generation, "Agent Connection Closed Before It Was Ready. Retry To Continue");
                return;
            }
            String reason = failure == null || failure.getMessage() == null || failure.getMessage().isBlank() ? "Agent Connection Closed" : failure.getMessage();
            if (reason.length() > 512) reason = reason.substring(0, 512);
            current.connectionLost(generation, reason + ". Reconnecting");
            Recovery retry = new Recovery(intent, current.settings(), resume, current.snapshot().generation());
            Recovery previous;
            synchronized (this) { previous = recovering.put(intent.sessionId(), retry); }
            if (previous != null && previous.timer != null) previous.timer.cancel();
            scheduleRecovery(retry);
        });
    }

    private boolean recoveryCurrent(Recovery retry) {
        AgentSession current = retry.origin.session();
        AgentSession.Snapshot captured = current.snapshot();
        AgentThreadStore.Owner owner;
        try { owner = currentOwner(); }
        catch (RuntimeException unavailable) { return false; }
        synchronized (this) {
            SessionEntry entry = sessions.get(retry.origin.sessionId());
            return !closed && !closing && !publishingProfiles && recovering.get(retry.origin.sessionId()) == retry
                    && entry != null && entry.session() == current && entry.owner().equals(owner) && retry.origin.authority().current()
                    && captured.generation() == retry.generation && captured.profile().equals(retry.profile)
                    && current.settings().equals(retry.settings) && savedPolicy(captured.profile());
        }
    }

    private void stopRecovery(Recovery retry) {
        synchronized (this) { recovering.remove(retry.origin.sessionId(), retry); }
        if (retry.timer != null) retry.timer.cancel();
    }

    private void scheduleRecovery(Recovery retry) {
        if (!recoveryCurrent(retry) || retry.attempts >= 3) {
            stopRecovery(retry);
            return;
        }
        Duration delay = Duration.ofSeconds(1L << retry.attempts++);
        try {
            TaskScheduler.ScheduledTask timer = ports.scheduler().schedule(() -> dispatch.accept(() -> {
                if (!recoveryCurrent(retry)) { stopRecovery(retry); return; }
                try { connect(retry.origin.session(), retry); }
                catch (RuntimeException unavailable) { stopRecovery(retry); }
            }), delay);
            retry.timer = timer;
            synchronized (this) { if (recovering.get(retry.origin.sessionId()) != retry) timer.cancel(); }
        } catch (RuntimeException unavailable) { stopRecovery(retry); }
    }

    private void connect(AgentSession current) {
        Recovery previous;
        synchronized (this) { previous = recovering.get(current.snapshot().id()); }
        if (previous != null) stopRecovery(previous);
        connect(current, null);
    }

    private void connect(AgentSession current, Recovery retry) {
        AgentSession.Snapshot captured = current.snapshot();
        current.context();
        AgentAccess.Connection authority = ports.access().connection();
        AgentThreadStore.Owner owner = currentOwner();
        ConnectIntent intent;
        synchronized (this) {
            SessionEntry entry = sessions.get(captured.id());
            if (closed || publishingProfiles || entry == null || entry.session() != current || !entry.owner().equals(owner)) throw new IllegalStateException("Agent Conversation Is Unavailable");
            if (starting.contains(captured.id())) throw new IllegalStateException("An Agent Connection Transition Is In Progress");
            if (retry != null && (!recoveryCurrent(retry) || captured.state() != AgentSession.State.DISCONNECTED && captured.state() != AgentSession.State.FAILED)) {
                throw new IllegalStateException("Agent Recovery Request Was Retired");
            }
            if (!savedPolicy(captured.profile())) throw new IllegalStateException("Agent Profile Changed Or Was Removed. Open A New Conversation");
            if (connectSequence == Long.MAX_VALUE || captured.generation() == Long.MAX_VALUE) throw new IllegalStateException("Agent Connection Identity Is Exhausted");
            intent = new ConnectIntent(++connectSequence, captured.id(), current, captured.generation(), captured.profile(), authority);
            Map<String, ConnectIntent> next = new LinkedHashMap<>(connectIntents);
            next.put(captured.id(), intent);
            connectIntents = Map.copyOf(next);
            starting.add(captured.id());
        }
        long generation;
        try {
            AgentSession.Snapshot before = current.snapshot();
            if (!active(intent) || before.generation() != intent.generation() || !samePolicy(intent.profile(), before.profile()) || !savedPolicy(intent.profile())) {
                retire(intent);
                return;
            }
            generation = current.connecting(intent.generation());
            if (retry != null) retry.generation = generation;
            if (generation != intent.generation() + 1 || !intentCurrent(intent, generation)) {
                retire(intent);
                current.fail(generation, "Agent Connection Request Was Retired");
                return;
            }
        } catch (RuntimeException failure) {
            retire(intent);
            throw failure;
        } finally {
            synchronized (this) { starting.remove(captured.id()); }
        }
        AgentAvailability availability = connector.availability(intent.profile());
        if (availability.state() != AgentAvailability.State.READY) {
            fail(intent, generation, availability.reason());
            return;
        }
        if (!intentCurrent(intent, generation)) {
            fail(intent, generation, "Agent Connection Request Was Retired");
            return;
        }
        BooleanSupplier live = () -> active(intent) && current.connectionCurrent(generation);
        Async<AgentTransport> preparing;
        try {
            preparing = Objects.requireNonNull(connector.prepare(current, intent.profile(), generation, live,
                    failure -> connectionClosed(intent, generation, failure)), "preparing");
        } catch (RuntimeException failure) {
            fail(intent, generation, commandDetail(failure));
            return;
        }
        preparing.whenComplete((transport, failure) -> dispatch.accept(() -> {
            if (failure != null || transport == null) {
                fail(intent, generation, commandDetail(failure));
                return;
            }
            if (!intentCurrent(intent, generation)) {
                transport.close();
                fail(intent, generation, "Agent Connection Request Was Retired");
                return;
            }
            if (!current.attach(generation, transport)) return;
            if (!intentCurrent(intent, generation)) {
                transport.close();
                fail(intent, generation, "Agent Connection Request Was Retired");
                return;
            }
            Async<AgentTransport.Ready> handshake;
            try {
                handshake = Objects.requireNonNull(transport.connect(current.conversation()), "handshake");
            } catch (RuntimeException connectFailure) {
                transport.close();
                fail(intent, generation, "Agent Connection Could Not Start");
                return;
            }
            handshake.whenComplete((ready, connectFailure) -> dispatch.accept(() -> {
                if (connectFailure != null || ready == null || ready.negotiation().mode() == AgentTransport.Mode.UNAVAILABLE) {
                    transport.close();
                    boolean recovery = connectFailure instanceof AgentTransport.ConversationFailure;
                    String reason = recovery ? "Saved Provider Conversation Was Rejected. Continue With Saved Context Or Retry From Connection Settings"
                            : ready == null ? "Agent Connection Failed. Retry To Continue" : ready.negotiation().detail();
                    fail(intent, generation, reason, recovery);
                    return;
                }
                if (!intentCurrent(intent, generation)) {
                    transport.close();
                    fail(intent, generation, "Agent Connection Request Was Retired");
                    return;
                }
                completeConnection(intent, generation, transport, ready);
            }));
        }));
    }

    private void completeConnection(ConnectIntent intent, long generation, AgentTransport transport, AgentTransport.Ready ready) {
        AgentSession current = intent.session();
        Async<Void> choices = current.choicesReady();
        Async<String> restoring;
        try { restoring = choices.thenCompose(ignored -> restorePreferences(transport, intent.profile(), () -> intentCurrent(intent, generation))); }
        catch (RuntimeException failure) { restoring = Async.failed(failure); }
        restoring.whenComplete((description, failure) -> dispatch.accept(() -> {
            if (!intentCurrent(intent, generation)) {
                transport.close();
                fail(intent, generation, "Agent Connection Request Was Retired");
                return;
            }
            if (current.choicesReady() != choices) {
                completeConnection(intent, generation, transport, ready);
                return;
            }
            if (failure != null) {
                transport.close();
                fail(intent, generation, "Saved Agent Choices Could Not Be Applied. Review The Agent Configuration");
                return;
            }
            AgentTransport.Negotiation negotiated = ready.negotiation();
            String identity = negotiated.acpVersion() + ":" + negotiated.mcpVersion() + ":" + negotiated.mode().name();
            try {
                if (current.connected(generation, transport, new AgentSession.Protocol(identity, false), description, ready.conversation(), ready.continuity())) {
                    Recovery retry;
                    synchronized (this) { retry = recovering.get(intent.sessionId()); }
                    if (retry != null && retry.generation == generation) {
                        boolean resume = recoveryCurrent(retry) && retry.resumption != null
                                && (ready.continuity() == AgentTransport.Continuity.RESUMED || ready.continuity() == AgentTransport.Continuity.LOADED);
                        stopRecovery(retry);
                        if (resume) current.resume(retry.resumption).whenComplete((response, rejected) -> {
                            if (rejected != null && current.snapshot().turn().id() == retry.resumption.turn()) current.connectionNotice(generation,
                                    "Reconnected. Automatic Continuation Was Not Sent Because The Turn Or Its Access Changed. Send A New Message To Continue");
                        });
                        else if (retry.resumption != null) current.connectionNotice(generation,
                                "Reconnected. The Interrupted Provider Conversation Could Not Be Restored For Automatic Continuation. Send A New Message To Continue");
                    }
                }
            }
            catch (RuntimeException unavailable) { transport.close(); fail(intent, generation, "Saved Conversation Is No Longer Visible. Reconnect To Continue"); }
        }));
    }

    private static String commandDetail(Throwable failure) {
        if (failure instanceof AgentCommandFailure rejected) return rejected.reason().detail();
        if (failure instanceof AgentTransport.Stale) return "Agent Connection Request Changed. Reconnect To Continue";
        return "Agent Command Could Not Be Validated. Review Its Connection Settings And Retry";
    }

    private Async<String> restorePreferences(AgentTransport transport, AgentProfile profile, BooleanSupplier current) {
        if (directory == null) return Async.completed("Connected");
        AgentControls.View advertised = transport.controls();
        List<AgentDirectory.Preference> choices = directory.preferences(profile).values().stream().sorted((left, right) -> {
            int order = Integer.compare(preferenceOrder(left, advertised), preferenceOrder(right, advertised));
            return order == 0 ? left.id().compareTo(right.id()) : order;
        }).toList();
        Async<Boolean> restoring = Async.completed(false);
        for (AgentDirectory.Preference choice : choices) restoring = restoring.thenCompose(skipped -> {
            if (!current.getAsBoolean()) return Async.failed(new AgentTransport.Stale());
            return restorePreference(transport, choice).thenApply(applied -> skipped || !applied);
        });
        return restoring.thenApply(skipped -> skipped ? "Connected. Saved Choices Changed. Review The Current Settings" : "Connected");
    }

    private static int preferenceOrder(AgentDirectory.Preference choice, AgentControls.View controls) {
        AgentControls.Config config = controls.configs().stream().filter(value -> ("config:" + value.id()).equals(choice.id())).findFirst().orElse(null);
        if (config != null && (config.id() + " " + config.category() + " " + config.name()).toLowerCase(Locale.ROOT).contains("provider")) return 0;
        return choice.id().equals("model") || config != null && config.category().equals("model") ? 1 : 2;
    }

    private static Async<Boolean> restorePreference(AgentTransport transport, AgentDirectory.Preference choice) {
        AgentControls.View controls = transport.controls();
        if (choice.id().equals("model") || choice.id().equals("mode")) {
            AgentControls.Selector selector = choice.id().equals("model") ? controls.models() : controls.modes();
            String name = choice.id().equals("model") ? "Model" : "Mode";
            if (!selector.available() || !matchesPreference(choice, controls, choice.id(), "select", name, selector.options())) {
                return Async.completed(false);
            }
            if (!choice.id().equals("model") && selector.current().equals(choice.value())) return Async.completed(true);
            return (choice.id().equals("model") ? transport.setModel(controls.revision(), choice.value()) : transport.setMode(controls.revision(), choice.value())).thenApply(ignored -> true);
        }
        AgentControls.Config config = controls.configs().stream().filter(value -> ("config:" + value.id()).equals(choice.id())).findFirst().orElse(null);
        if (config == null || !config.available() || !matchesPreference(choice, controls, config.category(), config.type(), config.name(), config.options())) {
            return Async.completed(false);
        }
        if (config.type().equals("boolean")) {
            if (!choice.value().equals("true") && !choice.value().equals("false")) return Async.completed(false);
            boolean selected = Boolean.parseBoolean(choice.value());
            return selected == config.currentBoolean() ? Async.completed(true) : transport.setBooleanConfig(controls.revision(), config.id(), selected).thenApply(ignored -> true);
        }
        boolean selection = config.category().equals("model") || (config.id() + " " + config.category() + " " + config.name()).toLowerCase(Locale.ROOT).contains("provider");
        return !selection && config.currentValue().equals(choice.value()) ? Async.completed(true)
                : transport.setConfig(controls.revision(), config.id(), choice.value()).thenApply(ignored -> true);
    }

    private static boolean matchesPreference(AgentDirectory.Preference choice, AgentControls.View controls, String category, String type, String name, List<AgentControls.Choice> options) {
        if (!type.equals("boolean") && (!type.equals("select") || options.stream().noneMatch(option -> option.id().equals(choice.value())))) return false;
        String schema = new Gson().toJson(List.of(controls.identity().name(), controls.identity().version(), choice.id(), category, type, name,
                options.stream().map(option -> List.of(option.id(), option.name(), option.group())).toList()));
        return schema.equals(choice.schema());
    }

    @Override
    public void close() {
        List<SessionEntry> latest;
        synchronized (this) {
            if (closed || closing) return;
            closing = true;
            for (Recovery retry : recovering.values()) if (retry.timer != null) retry.timer.cancel();
            recovering.clear();
            connectIntents = Map.of();
            latest = List.copyOf(sessions.values());
        }
        List<AgentSession.Retirement> retired = new ArrayList<>();
        for (SessionEntry entry : latest) {
            AgentSession.Retirement retirement = entry.session().retireJournal(entry.owner());
            retired.add(retirement);
            if (retirement != null) acceptJournal(entry.session(), entry.owner(), retirement.journal());
        }
        scheduleFlush();
        for (int index = 0; index < latest.size(); index++) {
            AgentSession.Retirement retirement = retired.get(index);
            if (retirement != null) latest.get(index).session().releaseRetired(retirement);
        }
        List<AgentSession> retained;
        List<AutoCloseable> owned;
        synchronized (this) {
            closed = true;
            retained = sessions.values().stream().map(SessionEntry::session).toList();
            sessions.clear();
            journalStamps.clear();
            sessionsRevision++;
            retainedSessions = List.of();
            visibleSessions = List.of();
            session = null;
            owned = List.copyOf(resources);
            resources.clear();
        }
        RuntimeException failure = null;
        for (AgentSession value : retained) {
            try { value.close(); }
            catch (RuntimeException exception) {
                if (failure == null) failure = new IllegalStateException("Agent Service Cleanup Failed", exception);
                else failure.addSuppressed(exception);
            }
        }
        for (int index = owned.size() - 1; index >= 0; index--) {
            try { owned.get(index).close(); }
            catch (Exception exception) {
                if (failure == null) failure = new IllegalStateException("Agent Service Cleanup Failed", exception);
                else failure.addSuppressed(exception);
            }
        }
        if (failure != null) throw failure;
    }
}
