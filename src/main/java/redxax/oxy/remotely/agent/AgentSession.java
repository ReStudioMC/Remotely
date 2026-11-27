package redxax.oxy.remotely.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import redxax.oxy.remotely.agent.transport.AgentControls;
import restudio.rebase.agent.AgentAuthority;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentContribution;
import restudio.rebase.agent.AgentException;
import restudio.rebase.agent.AgentHandler;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentPack;
import restudio.rebase.agent.AgentRequest;
import restudio.rebase.agent.AgentRedaction;
import restudio.rebase.agent.AgentResult;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.AgentTask;
import restudio.rebase.agent.AgentToolProvider;
import restudio.rebase.agent.AgentToolProvider.RetainedTask;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.EffectiveCapabilityCatalog;
import restudio.rebase.agent.PreparedInvocation;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.time.Duration;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

public final class AgentSession implements AgentAuthority, AutoCloseable {
    public static final String RENAME_TOOL = "thread.rename";
    private static final int MAX_UPDATES = 16384;
    private static final int MAX_OUTPUT_TEXT = 33554432;
    private static final int MAX_TERMINAL_TASKS = 64;
    private static final int MAX_RECOVERIES = 128;
    private static final int MAX_QUEUED = 16;
    private static final int MAX_QUEUED_TEXT = 131072;
    private static final int MAX_MESSAGE_TEXT = 32768;
    private static final int MAX_REFERENCE_TEXT = 32768;
    private static final int MAX_QUEUED_ATTACHMENTS = 64 * 1024 * 1024;

    public enum State {
        NEW,
        CONNECTING,
        READY,
        DISCONNECTED,
        FAILED,
        CLOSED
    }

    public record Protocol(String identity, boolean dynamicTools) {
        public Protocol {
            if (identity == null || identity.isBlank()) throw new IllegalArgumentException("Protocol Identity Is Required");
        }
    }

    public enum TurnState { IDLE, STARTING, RUNNING, CANCELLING, COMPLETED, CANCELLED, FAILED, INTERRUPTED }

    public record Turn(long id, long generation, TurnState state, boolean dispatching, String detail, long startedAt, long endedAt) {
        public Turn(long id, long generation, TurnState state, boolean dispatching, String detail) {
            this(id, generation, state, dispatching, detail, 0, 0);
        }

        public boolean pending() {
            return dispatching || state == TurnState.STARTING || state == TurnState.RUNNING || state == TurnState.CANCELLING;
        }

        public boolean cancellable() {
            return (state == TurnState.STARTING || state == TurnState.RUNNING) && !dispatching;
        }
    }

    public enum SendMode { STEER, QUEUE }
    public enum QueueState { WAITING, FAILED }
    public record QueuedMessage(long id, AgentPrompt payload, String reference, SendMode mode, QueueState state, String detail) {
        public QueuedMessage { Objects.requireNonNull(payload, "payload"); }
        public QueuedMessage(long id, String text, String reference, SendMode mode, QueueState state, String detail) {
            this(id, AgentPrompt.text(text), reference, mode, state, detail);
        }
        public String text() { return payload.text(); }
    }
    public record Queue(long revision, List<QueuedMessage> messages) {
        public Queue { messages = List.copyOf(messages); }
    }
    public record Submission(long id, Async<JsonObject> completion) {}

    public record Snapshot(String id, AgentProfile profile, long generation, State state, Protocol protocol, String detail, Turn turn) {}

    public record Settings(String application, AgentContext.Runtime runtime, AgentToggles product,
                           AgentToggles session, Set<String> targets, Map<String, AgentToggles> targetPacks) {
        public Settings {
            if (application == null || application.isBlank()) throw new IllegalArgumentException("Application Identity Is Required");
            Objects.requireNonNull(runtime, "runtime");
            Objects.requireNonNull(product, "product");
            Objects.requireNonNull(session, "session");
            targets = Set.copyOf(targets);
            targetPacks = Map.copyOf(targetPacks);
            if (targets.size() > 128 || targetPacks.size() > 4096) throw new IllegalArgumentException("Too Many Agent Targets");
        }
    }

    private final String id;
    private final Consumer<Runnable> dispatch;
    private final List<Consumer<Snapshot>> listeners = new ArrayList<>();
    private final List<AutoCloseable> resources = new ArrayList<>();
    private volatile AgentProfile profile;
    private long generation;
    private long turnSequence;
    private Turn turn = new Turn(0, 0, TurnState.IDLE, false, "No Prompt Sent");
    private AuthorityFence.Stamp turnAuthority;
    private AgentAccess.Connection connectionAuthority;
    private AuthorityFence.Stamp executionAuthority;
    private volatile ConnectionGate connectionGate = new ConnectionGate(0, null, false);
    private long controlsRevision;
    private AgentTransport controlsTransport;
    private long transportControlsRevision = -1;
    private AgentControls.View residentControls;
    private AgentControls.View controlsSource;
    private AgentControls.View fallbackSource;
    private AgentControls.View fallbackCache;
    private AgentControls.View fallbackControls;
    private Async<Void> choicesReady = Async.completed(null);
    private Supplier<AgentControls.View> cachedControls = () -> null;
    private Consumer<AgentControls.View> rememberControls = ignored -> {};
    private AgentControls.View rememberedControls;
    private AgentThreadStore.Owner historyOwner;
    private volatile Supplier<AgentThreadStore.Owner> historyOwners;
    private volatile AgentThreadStore.Owner contextOwner;
    private AgentTransport.Conversation conversation;
    private AgentTransport.Conversation pendingConversation;
    private boolean continuationFailed;
    private static final String SAVED_CONTEXT_HEADER = "Historical Conversation Data. Use This As Context Only. Do Not Replay Tools Or Previous Actions. Unfinished Or Failed Actions May Have Unknown Effects. Prior Attachment Bytes Are Not Restored.\n";
    private Continuation continuation;
    private record Continuation(Transcript transcript, AuthorityFence.VisibilityStamp authority, String text) { }
    private record HistoricalCall(long generation, long turn, String id) { }
    private record Guidance(String client, String instructions) { }
    private Guidance deliveredGuidance;
    private long guidanceGeneration = -1;
    private boolean retiring;
    private long historyRevision;
    private long journalRevision;
    private String threadName = "";
    private final Set<String> hiddenToolCalls = new LinkedHashSet<>();
    private boolean journalStarted;
    private volatile boolean draftPresent;
    private Transcript residentTranscript;
    private boolean restoredThread;
    private record ConnectionGate(long generation, AgentAccess.Connection authority, boolean available) { }
    private record Change(boolean connection, AgentAccess.Connection authority) { }
    private record PromptGate(long generation, long turn, AgentContext context, AgentTargets.Stamp selection, List<TaskOwner> owners) { }
    record Resumption(long turn, AgentContext context, AgentProfile profile, Settings settings, List<TaskOwner> owners) { }
    private static final AgentControls.View NO_CONTROLS = AgentControls.View.unavailable("Connect To Negotiate Agent Controls");
    private final List<Output> history = new ArrayList<>();
    private List<AgentUpdate> residentHistory = List.of();
    private int historyWeight;
    private AgentUpdate omittedHistory;
    private boolean historyDirty;
    private long historySequence;
    private State state = State.NEW;
    private Protocol protocol;
    private String detail = "";
    private AutoCloseable connection;
    private Settings settings;
    private AgentTargets targets;
    private AgentTargets.SelectionScope targetSelection;
    private AgentAccess access;
    private AuthorityFence fence;
    private String userId;
    private AgentToolProvider provider;
    private volatile AgentContext context;
    private long contextGeneration = -1;
    private long contextPolicy = -1;
    private String contextProtocol;
    private AgentProfile contextProfile;
    private volatile PromptGate promptGate;
    private final Map<Long, Queued> queued = new LinkedHashMap<>();
    private static final Queue EMPTY_QUEUE = new Queue(-1, List.of());
    private Queue residentQueue = new Queue(0, List.of());
    private long messageSequence;
    private boolean queueScheduled;
    private boolean queueDraining;
    private final Set<String> disabledTools = new HashSet<>();
    private long policyRevision;
    private long approvalSequence;
    private final Map<String, AgentApproval> approvals = new LinkedHashMap<>();
    private final Map<String, Async<AgentApproval>> approvalWaiters = new LinkedHashMap<>();
    private TaskScheduler approvalScheduler;
    private final Map<String, TaskScheduler.ScheduledTask> approvalTimers = new LinkedHashMap<>();
    private Set<String> activeTools = Set.of();
    private String toolsRevision = "";
    private String toolsGeneration = "";
    private List<AgentCapability> residentTools = List.of();
    private boolean publicationPending;
    private final Map<String, RetainedTask> recoveries = new LinkedHashMap<>();
    private List<RetainedTask> residentRecoveries = List.of();

    public AgentSession(String id, AgentProfile profile, Settings settings, AgentTargets targets, AgentAccess access,
                        String definitionRevision, Collection<AgentContribution> contributions, Consumer<Runnable> dispatch) {
        this(id, profile, settings, targets, access, definitionRevision, ignored -> contributions, dispatch);
    }

    public AgentSession(String id, AgentProfile profile, Settings settings, AgentTargets targets, AgentAccess access,
                        String definitionRevision, Function<AgentSession, Collection<AgentContribution>> factory, Consumer<Runnable> dispatch) {
        this(id, profile, dispatch);
        this.settings = Objects.requireNonNull(settings, "settings");
        this.targets = Objects.requireNonNull(targets, "targets");
        targetSelection = new AgentTargets.SelectionScope(settings.targets());
        this.access = Objects.requireNonNull(access, "access");
        fence = Objects.requireNonNull(access.fence(), "fence");
        userId = access.identity().userId();
        try {
            Collection<AgentContribution> contributions = List.copyOf(factory.apply(this));
            provider = AgentToolProvider.register(definitionRevision, contributions, this);
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    public synchronized <T extends AutoCloseable> T own(T resource) {
        requireOpen();
        resources.add(Objects.requireNonNull(resource, "resource"));
        return resource;
    }

    private AgentSession(String id, AgentProfile profile, Consumer<Runnable> dispatch) {
        if (id == null || id.isBlank() || id.length() > 256 || id.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Session ID Is Invalid");
        this.id = id;
        this.profile = Objects.requireNonNull(profile, "profile");
        this.dispatch = Objects.requireNonNull(dispatch, "dispatch");
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(id, profile, generation, state, protocol, detail, turn);
    }

    public void refreshConnection() {
        PromptGate renewal;
        synchronized (this) {
            renewal = executionAuthority != null && !executionAuthority.current() ? promptGate : null;
        }
        if (renewal != null) {
            try { promptContextSnapshot(renewal); }
            catch (RuntimeException unavailable) { }
        }
        AutoCloseable retired = null;
        AgentTransport changed = null;
        boolean cancel = false;
        synchronized (this) {
            if (state != State.READY && state != State.CONNECTING) return;
            if (connectionAuthority != null && !connectionAuthority.current()) {
                finishStartup(TurnState.FAILED, "Agent Sign-In Changed Before Sending");
                retired = connection;
                connection = null;
                connectionAuthority = null;
                protocol = null;
                generation++;
                state = State.DISCONNECTED;
                detail = "Agent Sign-In Changed. Reconnect To Continue";
                interruptTurn();
                updateConnectionGate();
            } else if (executionAuthority != null && !executionAuthority.current()) {
                executionAuthority = null;
                failQueue("Queued Message Was Not Sent Because Access Changed");
                promptGate = null;
                if (turn.pending()) {
                    turn = new Turn(turn.id(), turn.generation(), TurnState.CANCELLING, false, "Access Changed. Waiting For The Current Turn To Stop", turn.startedAt(), turn.endedAt());
                    cancel = true;
                }
                changed = connection instanceof AgentTransport transport ? transport : null;
            } else return;
            clearApprovals();
            activeTools = Set.of();
            residentTools = List.of();
            toolsRevision = "";
            toolsGeneration = "";
        }
        release(retired);
        if (changed != null) {
            changed.invalidateControls();
            if (cancel) changed.cancel();
        }
        publish();
    }

    public synchronized void controlMetadata(Supplier<AgentControls.View> cached, Consumer<AgentControls.View> remember) {
        cachedControls = Objects.requireNonNull(cached, "cached");
        rememberControls = Objects.requireNonNull(remember, "remember");
    }

    public AgentControls.View controls() {
        AgentTransport transport;
        ConnectionGate captured;
        synchronized (this) {
            captured = connectionGate;
            transport = connection instanceof AgentTransport value ? value : null;
        }
        AgentControls.View cached = cachedControls.get();
        AgentControls.View source = transport == null ? cached == null ? NO_CONTROLS : cached : transport.controls();
        if (cached != null && !source.connected() && (source.identity().name().isEmpty()
                || source.identity().name().equals(cached.identity().name()) && source.identity().version().equals(cached.identity().version()))) {
            synchronized (this) {
                if (fallbackSource != source || fallbackCache != cached) {
                    fallbackSource = source;
                    fallbackCache = cached;
                    fallbackControls = new AgentControls.View(source.revision(), source.identity().name().isEmpty() ? cached.identity() : source.identity(),
                            source.authentication(), source.authMethods(), source.models().options().isEmpty() ? cached.models() : source.models(),
                            source.modes().options().isEmpty() ? cached.modes() : source.modes(), source.configs().isEmpty() ? cached.configs() : source.configs(),
                            source.commands().isEmpty() ? cached.commands() : source.commands(), source.permissions(), false, source.detail());
                }
                source = fallbackControls;
            }
        }
        AgentControls.View projection;
        AgentControls.View remember = null;
        synchronized (this) {
            synchronized (fence) {
                if (connection != transport || connectionGate != captured || !captured.available()
                        || captured.authority() == null || !captured.authority().current()) {
                    transport = null;
                    source = cached == null ? NO_CONTROLS : cached;
                }
                if (source.connected() && state == State.READY && rememberedControls != source) {
                    rememberedControls = source;
                    remember = source;
                }
                if (residentControls == null || controlsTransport != transport || controlsSource != source) {
                    controlsSource = source;
                    controlsTransport = transport;
                    transportControlsRevision = source.revision();
                    residentControls = new AgentControls.View(++controlsRevision, source.identity(), source.authentication(), source.authMethods(), source.models(),
                            source.modes(), source.configs(), source.commands(), source.permissions(), source.connected(), source.detail());
                }
                projection = residentControls;
            }
        }
        if (remember != null) {
            try { rememberControls.accept(remember); }
            catch (RuntimeException ignored) { }
        }
        return projection;
    }

    public Async<Void> rememberChoice(Supplier<Async<Void>> operation) {
        Async<Void> previous;
        Async<Void> result = Async.pending();
        long expectedGeneration;
        AgentContext captured;
        synchronized (this) {
            requireOpen();
            if (state != State.CONNECTING) return Async.failed(new IllegalStateException("The Agent Connection Changed"));
            expectedGeneration = generation;
            captured = context;
            previous = choicesReady;
            choicesReady = result;
        }
        previous.handle((ignored, failure) -> null).thenCompose(ignored -> {
            synchronized (this) {
                requireOpen();
                if (state != State.CONNECTING || generation != expectedGeneration || captured == null || !captured.sameAccess(context)) {
                    return Async.failed(new IllegalStateException("The Agent Connection Changed"));
                }
            }
            return operation.get();
        }).whenComplete((ignored, failure) -> {
            if (failure == null) result.complete(null);
            else result.fail(failure);
        });
        return result;
    }

    public synchronized Async<Void> choicesReady() { return choicesReady; }

    public AgentTransport.Login login() {
        AgentTransport transport;
        ConnectionGate captured;
        synchronized (this) {
            captured = connectionGate;
            transport = connection instanceof AgentTransport value ? value : null;
        }
        AgentTransport.Login source = transport == null ? null : transport.login();
        synchronized (this) {
            synchronized (fence) {
                return connection == transport && connectionGate == captured && captured.available() && captured.authority() != null
                        && captured.authority().current() ? source : null;
            }
        }
    }

    public AuthorityFence.Stamp dispatchAuthority() { return connectionAuthority(); }

    public AgentAccess.Connection connectionIdentity() {
        ConnectionGate gate = connectionGate;
        return gate.available() && gate.authority() != null && gate.authority().current() ? gate.authority() : null;
    }

    public AuthorityFence.Stamp connectionAuthority() {
        ConnectionGate gate = connectionGate;
        AgentAccess.Connection authority = gate.available() ? gate.authority() : null;
        return authority == null ? null : authority.stamp();
    }

    public boolean connectionCurrent(long expectedGeneration) {
        ConnectionGate gate = connectionGate;
        return gate.generation() == expectedGeneration && gate.available() && gate.authority() != null && gate.authority().current();
    }

    public Async<Void> authenticate(String methodId) { return authenticate(controls().revision(), methodId); }
    public Async<Void> setModel(String modelId) { return setModel(controls().revision(), modelId); }
    public Async<Void> setMode(String modeId) { return setMode(controls().revision(), modeId); }
    public Async<Void> setConfig(String configId, String value) { return setConfig(controls().revision(), configId, value); }
    public Async<Void> setBooleanConfig(String configId, boolean value) { return setBooleanConfig(controls().revision(), configId, value); }
    public Async<Void> answerPermission(String requestId, String optionId) { return answerPermission(controls().revision(), requestId, optionId); }
    public Async<Void> authenticate(long revision, String methodId) { return control(revision, (transport, stamp) -> transport.authenticate(stamp, methodId)); }
    public Async<Void> setModel(long revision, String modelId) { return control(revision, (transport, stamp) -> transport.setModel(stamp, modelId)); }
    public Async<Void> setMode(long revision, String modeId) { return control(revision, (transport, stamp) -> transport.setMode(stamp, modeId)); }
    public Async<Void> setConfig(long revision, String configId, String value) { return control(revision, (transport, stamp) -> transport.setConfig(stamp, configId, value)); }
    public Async<Void> setBooleanConfig(long revision, String configId, boolean value) { return control(revision, (transport, stamp) -> transport.setBooleanConfig(stamp, configId, value)); }
    public Async<Void> answerPermission(long revision, String requestId, String optionId) { return control(revision, (transport, stamp) -> transport.answerPermission(stamp, requestId, optionId)); }

    private Async<Void> control(long revision, BiFunction<AgentTransport, Long, Async<Void>> operation) {
        try {
            AgentContext captured = context();
            AgentTransport transport;
            long capturedGeneration;
            long sourceRevision;
            synchronized (this) {
                captured.authority().requireCurrent();
                if (!captured.sameAccess(context) || !(connection instanceof AgentTransport value) || !connectionCurrent(generation)
                        || controls().revision() != revision) return Async.failed(new IllegalStateException("Agent Controls Changed. Review The Current State"));
                transport = value;
                capturedGeneration = generation;
                sourceRevision = transportControlsRevision;
            }
            return operation.apply(transport, sourceRevision).thenRun(() -> {
                AgentContext live = context();
                synchronized (this) {
                    if (!captured.sameAccess(live) || connection != transport || generation != capturedGeneration || !connectionCurrent(capturedGeneration)) throw new IllegalStateException("Agent Control Response Is No Longer Current");
                }
                publish();
            });
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    public static final class Transcript {
        private final AgentSession session;
        private final AgentThreadStore.Owner owner;
        private final long revision;
        private final boolean admitted;
        private final List<AgentUpdate> updates;
        private final String name;

        private Transcript(AgentSession session, AgentThreadStore.Owner owner, long revision, boolean admitted, List<AgentUpdate> updates) {
            this.session = session;
            this.owner = owner;
            this.revision = revision;
            this.admitted = admitted;
            this.updates = List.copyOf(updates);
            name = admitted ? session.threadName : "";
        }

        public String sessionId() { return session.id; }
        public long revision() { return revision; }
        public List<AgentUpdate> updates() { return updates; }
        public String name() { return name; }
    }

    public List<AgentUpdate> history() { return transcript().updates(); }

    public Transcript transcript() {
        AgentThreadStore.Owner owner = historyIdentity();
        synchronized (this) {
            if (state == State.CLOSED || !ownerMatches(owner)) return new Transcript(this, historyOwner, historyRevision, false, List.of());
            return freezeTranscript();
        }
    }

    record Journal(long revision, AgentProfile profile, Settings settings, Transcript transcript, boolean started, AgentTransport.Conversation conversation) {}

    synchronized Journal journalSnapshot(AgentThreadStore.Owner owner) {
        return state != State.CLOSED && owner.equals(historyOwner) ? new Journal(journalRevision, profile, settings, freezeTranscript(), journalStarted, conversation) : null;
    }

    record Retirement(Journal journal, AutoCloseable transport, List<Async<JsonObject>> completions) {}

    synchronized Retirement retireJournal(AgentThreadStore.Owner owner) {
        if (state == State.CLOSED || !owner.equals(historyOwner)) return null;
        finishStartup(TurnState.CANCELLED, "Conversation Closed Before Sending");
        retiring = true;
        Journal captured = new Journal(journalRevision, profile, settings, freezeTranscript(), journalStarted, conversation);
        AutoCloseable previous = connection;
        connection = null;
        connectionAuthority = null;
        protocol = null;
        generation++;
        state = State.DISCONNECTED;
        updateConnectionGate();
        promptGate = null;
        turnAuthority = null;
        if (turn.pending()) turn = new Turn(turn.id(), turn.generation(), TurnState.INTERRUPTED, false, "Turn Interrupted. Accepted Tasks May Continue", turn.startedAt(), System.currentTimeMillis());
        List<Async<JsonObject>> completions = new ArrayList<>();
        for (Queued entry : queued.values()) {
            if (entry.view.state() != QueueState.WAITING) continue;
            entry.view = new QueuedMessage(entry.view.id(), entry.view.payload(), "", entry.view.mode(), QueueState.FAILED, "Conversation Was Closed Before This Message Was Sent");
            completions.add(entry.completion);
        }
        if (!completions.isEmpty()) refreshQueue();
        return new Retirement(captured, previous, List.copyOf(completions));
    }

    void releaseRetired(Retirement retirement) {
        retirement.completions().forEach(completion -> completion.fail(new IllegalStateException("Conversation Was Closed Before This Message Was Sent")));
        release(retirement.transport());
    }

    private Transcript freezeTranscript() {
        if (!historyDirty && residentTranscript != null) return residentTranscript;
        if (historyDirty) {
            List<AgentUpdate> next = new ArrayList<>();
            if (omittedHistory != null) next.add(omittedHistory);
            for (Output value : history) next.add(value.freeze());
            residentHistory = List.copyOf(next);
            historyDirty = false;
        }
        residentTranscript = new Transcript(this, historyOwner, historyRevision, true, residentHistory);
        return residentTranscript;
    }

    public boolean transcriptCurrent(Transcript captured) {
        AgentThreadStore.Owner owner = historyIdentity();
        synchronized (this) {
            return captured != null && captured.admitted && captured.session == this && Objects.equals(captured.owner, historyOwner)
                    && state != State.CLOSED && ownerMatches(owner);
        }
    }

    private AgentThreadStore.Owner historyIdentity() {
        try {
            Supplier<AgentThreadStore.Owner> owners = historyOwners;
            if (owners != null) return owners.get();
            AgentAccess.Identity identity = access.identity();
            return AuthorityFence.remainingNanos(identity.deadlineNanos(), System.nanoTime()) > 0 ? new AgentThreadStore.Owner(identity.userId(), "memory:" + id) : null;
        } catch (RuntimeException unavailable) { return null; }
    }

    private boolean ownerMatches(AgentThreadStore.Owner owner) {
        return owner != null && owner.userId().equals(userId) && (historyOwner == null || historyOwner.equals(owner));
    }

    public List<RetainedTask> recoveries() { return retainedTasks(); }

    synchronized void journal(AgentThreadStore.Owner owner, Supplier<AgentThreadStore.Owner> owners) {
        if (historyOwner != null) throw new IllegalStateException("Conversation Owner Is Already Bound");
        historyOwner = Objects.requireNonNull(owner, "owner");
        historyOwners = Objects.requireNonNull(owners, "owners");
    }

    synchronized long historyRevision() { return historyRevision; }

    synchronized void restore(List<AgentUpdate> updates) { restore(updates, null); }

    synchronized void restore(List<AgentUpdate> updates, AgentTransport.Conversation saved) {
        restore(updates, saved, "");
    }

    synchronized void restore(List<AgentUpdate> updates, AgentTransport.Conversation saved, String name) {
        if (state != State.NEW || !history.isEmpty()) throw new IllegalStateException("Conversation Is Already Started");
        threadName = AgentThreadStore.threadName(name);
        for (AgentUpdate update : updates) {
            history.add(new Output(update.sequence(), update));
            historySequence = Math.max(historySequence, update.sequence());
            turnSequence = Math.max(turnSequence, update.turnId());
            historyWeight += update.weight();
        }
        state = State.DISCONNECTED;
        restoredThread = true;
        journalStarted = true;
        conversation = saved;
        detail = "Saved Conversation. Reconnect To Continue";
        historyDirty = true;
        historyRevision++;
        journalRevision++;
    }

    public String renameThread(String name, AgentContext captured) {
        String next = AgentThreadStore.threadName(AgentRedaction.text(name));
        if (next.isBlank()) throw new IllegalArgumentException("Thread Title Is Required");
        AgentContext live = context();
        AgentThreadStore.Owner owner = historyIdentity();
        synchronized (this) {
            synchronized (fence) {
                captured.authority().requireCurrent();
                if (retiring || state != State.READY || !turn.pending() || !ownerMatches(owner) || !captured.sameAccess(live) || !promptCurrent(promptGate)) throw new IllegalStateException("Thread Rename Is No Longer Current");
                if (threadName.equals(next)) return threadName;
                threadName = next;
                residentTranscript = null;
                journalRevision++;
            }
        }
        publish();
        return next;
    }

    synchronized boolean adoptRestoredProfile(AgentProfile saved) {
        if (!restoredThread || state != State.DISCONNECTED || saved == null || !profile.id().equals(saved.id()) || !profile.agentId().equals(saved.agentId())) return false;
        profile = saved;
        journalRevision++;
        context = null;
        return true;
    }

    public void draftPresent(boolean present) { draftPresent = present; }

    public synchronized boolean started() {
        return draftPresent || journalStarted || !history.isEmpty() || conversation != null || continuation != null || !recoveries.isEmpty() || !queued.isEmpty();
    }

    public synchronized AgentTransport.Conversation conversation() { return conversation; }
    public synchronized AgentThreadStore.Owner journalOwner() { return historyOwner; }
    public synchronized boolean recoveryAvailable() { return state == State.FAILED && continuationFailed && conversation != null; }

    public void continueWithSavedContext(long expectedGeneration) {
        synchronized (this) {
            requireOpen();
            if (generation != expectedGeneration || state == State.READY || state == State.CONNECTING) throw new IllegalStateException("The Conversation Changed");
            conversation = null;
            pendingConversation = null;
            continuation = null;
            continuationFailed = false;
            journalRevision++;
        }
        publish();
    }

    public AgentTargets.Availability availability() {
        refreshConnection();
        return targets.availability();
    }

    public AgentContext observedContext() {
        return availability().available() ? context() : null;
    }

    public AgentContext context() {
        return current(id);
    }

    @Override
    public AgentContext current(String sessionId) {
        refreshConnection();
        if (!id.equals(sessionId) || access == null) throw new IllegalStateException("Agent Session Is Unavailable");
        long authorityEpoch = fence.epoch();
        AgentAccess.Identity identity = access.identity();
        AgentThreadStore.Owner admittedOwner = historyIdentity();
        if (!userId.equals(identity.userId())) throw new IllegalStateException("Agent Account Changed");
        Settings capturedSettings;
        AgentTargets.SelectionScope capturedSelection;
        long capturedRevision;
        long capturedGeneration;
        AgentProfile capturedProfile;
        String capturedProtocol;
        synchronized (this) {
            capturedSettings = settings;
            capturedSelection = targetSelection;
            capturedRevision = policyRevision;
            capturedGeneration = generation;
            capturedProfile = profile;
            capturedProtocol = protocol == null ? "unavailable" : protocol.identity();
        }
        AgentTargets.Selection selection = targets.select(capturedSelection);
        synchronized (this) {
            if (!retiring && state != State.CLOSED && policyRevision == capturedRevision && generation == capturedGeneration && profile.equals(capturedProfile)
                    && capturedProtocol.equals(protocol == null ? "unavailable" : protocol.identity()) && settings.equals(capturedSettings) && context != null && Objects.equals(contextOwner, admittedOwner)
                    && contextGeneration == capturedGeneration && contextPolicy == capturedRevision && capturedProfile.equals(contextProfile)
                    && capturedProtocol.equals(contextProtocol) && context.stamp().grantRevision().equals(identity.grantRevision())
                    && context.stamp().policyRevision().equals(identity.policyRevision()) && context.stamp().targetRevision().equals(selection.revision())
                    && context.targets().equals(selection.targets()) && context.grants().equals(identity.grants())
                    && context.authority().fence() == fence && context.authority().epoch() == authorityEpoch
                    && context.authority().current() && identity.deadlineNanos() == context.authority().deadlineNanos()) return context;
        }
        AuthorityFence.Stamp capturedAuthority = fence.capture(authorityEpoch, identity.deadlineNanos());
        AgentContext probe = new AgentContext(userId, id, new AgentContext.Stamp(capturedSettings.application(), "definitions", capturedProfile.id(),
                Long.toString(capturedGeneration), Long.toString(capturedRevision), identity.grantRevision(), identity.policyRevision(), selection.revision()),
                capturedSettings.runtime(), selection.targets(), new AgentContext.PackScopes(Set.of(), Set.of(), Set.of(), Map.of()), identity.grants(), capturedAuthority);
        var definitions = provider.definitions(probe);
        access.capabilities(definitions.capabilities(), definitions.grants());
        authorityEpoch = fence.epoch();
        identity = access.identity();
        if (!userId.equals(identity.userId())) throw new IllegalStateException("Agent Account Changed");
        capturedAuthority = fence.capture(authorityEpoch, identity.deadlineNanos());
        Set<String> registeredPacks = definitions.packs().stream().map(AgentPack::id).collect(Collectors.toUnmodifiableSet());
        synchronized (this) {
            requireOpen();
            capturedAuthority.requireCurrent();
            if (policyRevision != capturedRevision || generation != capturedGeneration || !profile.equals(capturedProfile)
                    || !capturedProtocol.equals(protocol == null ? "unavailable" : protocol.identity()) || !settings.equals(capturedSettings)
                    || !selection.equals(targets.select(capturedSelection))) throw new IllegalStateException("Agent Selection Changed");
            AgentContext.Stamp stamp = new AgentContext.Stamp(settings.application(), protocol == null ? "unavailable" : protocol.identity(),
                    profile.id() + ":" + policyRevision, Long.toString(generation), Long.toString(policyRevision),
                    identity.grantRevision(), identity.policyRevision(), selection.revision());
            if (context != null && Objects.equals(contextOwner, admittedOwner) && context.targets().equals(selection.targets()) && context.grants().equals(identity.grants()) && context.stamp().equals(stamp) && context.authority().fence() == capturedAuthority.fence()
                    && context.authority().epoch() == capturedAuthority.epoch() && context.authority().current()
                    && capturedAuthority.deadlineNanos() == context.authority().deadlineNanos()) {
                contextProfile = capturedProfile;
                return context;
            }
            Map<String, Set<String>> targetPacks = settings.targetPacks().entrySet().stream()
                    .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> enabled(entry.getValue(), registeredPacks)));
            AgentContext.PackScopes packs = new AgentContext.PackScopes(enabled(settings.product(), registeredPacks), enabled(profile.toggles(), registeredPacks),
                    enabled(settings.session(), registeredPacks), targetPacks);
            AgentContext next = new AgentContext(userId, id, stamp, settings.runtime(), selection.targets(), packs, identity.grants(), capturedAuthority);
            if (!next.sameAccess(context) || !Objects.equals(contextOwner, admittedOwner)) clearApprovals();
            context = next;
            if (promptGate != null && turnAuthority != null && promptContext(promptGate.context(), next)
                    && turnAuthority.fence() == capturedAuthority.fence() && turnAuthority.epoch() == capturedAuthority.epoch()
                    && capturedAuthority.deadlineNanos() - turnAuthority.deadlineNanos() >= 0) turnAuthority = capturedAuthority;
            contextGeneration = generation;
            contextPolicy = policyRevision;
            contextProtocol = capturedProtocol;
            contextProfile = profile;
            contextOwner = admittedOwner;
            executionAuthority = capturedAuthority;
            activeTools = Set.of();
            residentTools = List.of();
            toolsRevision = "";
            toolsGeneration = "";
            capturedAuthority.requireCurrent();
            return context;
        }
    }

    public EffectiveCapabilityCatalog catalog() {
        return provider().catalog(context());
    }

    public List<EffectiveCapabilityCatalog.Card> search(String query, int limit) {
        return provider().search(context(), query, limit);
    }

    public List<AgentCapability> describe(Collection<String> ids) {
        return provider().describe(context(), ids);
    }

    public PreparedInvocation prepare(AgentInvocation invocation) {
        requireActive(invocation.capabilityId(), invocation.targetId());
        return provider().prepare(context(), invocation);
    }

    private void requireActive(String id, String targetId) {
        activeTools();
        synchronized (this) {
            if (activeTools.contains(id)) return;
            if (disabledTools.contains(id)) throw new AgentException(AgentResult.Status.UNAVAILABLE, "Tool Is Disabled In Remotely");
        }
        List<EffectiveCapabilityCatalog.Entry> entries = catalog().entries().stream().filter(entry -> entry.capability().id().equals(id)).toList();
        if (entries.isEmpty()) throw new AgentException(AgentResult.Status.UNAVAILABLE, "Tool Is Not In The Current Catalog. Search Again Before Calling It");
        String reason = entries.stream().filter(entry -> targetId.isEmpty() || entry.targetId().equals(targetId))
                .map(entry -> entry.availability().reason()).filter(value -> !value.isBlank()).findFirst().orElse("Tool Is Not Ready For This Target");
        throw new AgentException(AgentResult.Status.UNAVAILABLE, reason);
    }

    public AgentRequest request(String capabilityId) {
        return provider().request(context(), capabilityId);
    }

    public List<AgentCapability> activate(Collection<String> ids) {
        AgentContext live = context();
        List<AgentCapability> selected = provider().tools(live, ids);
        Set<String> exact = selected.stream().map(AgentCapability::id).collect(Collectors.toUnmodifiableSet());
        if (!exact.equals(Set.copyOf(ids))) throw new AgentException(AgentResult.Status.UNAVAILABLE, "One Or More Tools Are Unavailable");
        synchronized (this) {
            if (!context.equals(live)) throw new AgentException(AgentResult.Status.STALE, "Agent Context Changed");
            if (exact.stream().anyMatch(disabledTools::contains)) throw new AgentException(AgentResult.Status.UNAVAILABLE, "Tool Is Disabled");
        }
        publish();
        return selected;
    }

    public synchronized boolean toolEnabled(String id) { return !disabledTools.contains(id); }

    public void setToolEnabled(String id, boolean enabled) {
        EffectiveCapabilityCatalog catalog = catalog();
        AgentTransport transport;
        boolean cancel;
        synchronized (this) {
            if (!catalog.context().equals(context)) throw new IllegalStateException("Agent Context Changed");
            if (!catalog.capabilities().containsKey(id)) throw new IllegalArgumentException("Tool Is Unavailable");
            if (toolEnabled(id) == enabled) return;
            if (policyRevision == Long.MAX_VALUE) throw new IllegalStateException("Agent Policy Identity Is Exhausted");
            if (enabled) disabledTools.remove(id);
            else disabledTools.add(id);
            policyRevision++;
            cancel = turn.pending();
            transport = invalidatePolicy();
        }
        if (transport != null) {
            transport.invalidateControls();
            if (cancel) transport.cancel();
        }
        publish();
    }

    public List<AgentCapability> activeTools() {
        EffectiveCapabilityCatalog catalog = catalog();
        synchronized (this) {
            if (!catalog.context().equals(context)) throw new IllegalStateException("Agent Context Changed");
            if (catalog.revision().equals(toolsRevision) && catalog.generation().equals(toolsGeneration)) return residentTools;
            activeTools = catalog.capabilities().keySet().stream().filter(id -> !disabledTools.contains(id)).collect(Collectors.toUnmodifiableSet());
            residentTools = catalog.tools(activeTools);
            activeTools = residentTools.stream().map(AgentCapability::id).collect(Collectors.toUnmodifiableSet());
            toolsRevision = catalog.revision();
            toolsGeneration = catalog.generation();
            return residentTools;
        }
    }

    public AgentTask invoke(PreparedInvocation prepared, String approvalId) {
        requireActive(prepared.capability().id(), prepared.invocation().targetId());
        AgentContext live = context();
        pruneTasks(MAX_TERMINAL_TASKS);
        AgentTask task = provider().invoke(live, prepared, approvalId);
        task.completion().whenComplete((result, failure) -> {
            pruneTasks(MAX_TERMINAL_TASKS);
            publish();
        });
        publish();
        return task;
    }

    public List<AgentTask> tasks() {
        pruneTasks(MAX_TERMINAL_TASKS);
        return provider().tasks(context());
    }

    public List<AgentTaskView> taskViews() {
        return tasks().stream().map(AgentTaskView::of).toList();
    }

    public AgentTask task(String taskId) {
        return provider().task(context(), taskId);
    }

    public AgentTask.Snapshot taskSnapshot(AgentContext captured, String taskId) {
        return provider().taskSnapshot(captured, taskId);
    }

    public Async<Boolean> cancel(String taskId) {
        return provider().cancel(cancellationContext(), taskId).thenApply(cancelled -> {
            publish();
            return cancelled;
        });
    }

    public AgentContext cancellationContext() {
        AgentContext captured;
        synchronized (this) { captured = context; }
        if (captured == null) throw new IllegalStateException("Agent Session Authority Is Unavailable");
        return taskContext(captured);
    }

    public boolean releaseTask(String taskId) {
        AgentContext live = context();
        AgentToolProvider current = provider();
        AgentTask task = current.task(live, taskId);
        if (task == null || task.state() == AgentTask.State.RUNNING) return false;
        for (RetainedTask retained : current.retainedTasks(live)) {
            if (retained.id().equals(taskId)) retainRecovery(retained);
        }
        if (!current.releaseTask(live, taskId)) return false;
        synchronized (this) {
            approvals.values().removeIf(approval -> approval.invocation().id().equals(taskId));
        }
        publish();
        return true;
    }

    public synchronized boolean startupMessage(long messageId) {
        Queued entry = queued.get(messageId);
        return entry != null && entry.turnId != 0 && entry.view.state() == QueueState.WAITING;
    }

    public int queuedCount() {
        synchronized (this) {
            if (queued.isEmpty()) return 0;
        }
        return queue().messages().size();
    }

    public Queue queue() {
        AgentContext live;
        try { live = observedContext(); }
        catch (RuntimeException unavailable) { return EMPTY_QUEUE; }
        if (live == null) return EMPTY_QUEUE;
        synchronized (this) {
            synchronized (fence) {
                if (!live.authority().current() || !live.sameAccess(context) || !userId.equals(live.userId()) || !id.equals(live.sessionId())) return EMPTY_QUEUE;
                boolean changed = false;
                for (Queued entry : queued.values()) {
                    if (entry.view.state() == QueueState.WAITING && !queueCurrent(entry, live)) {
                        failQueued(entry, "Queued Message Was Not Sent Because Its Context Or Connection Changed");
                        changed = true;
                    }
                    if (!entry.visibility.current() && !entry.view.reference().isEmpty()) {
                        entry.view = new QueuedMessage(entry.view.id(), entry.view.payload(), "", entry.view.mode(), QueueState.FAILED, "Protected Context Expired. Add It Again Before Sending");
                        changed = true;
                    }
                }
                if (changed) refreshQueue();
                return residentQueue;
            }
        }
    }

    public Submission submit(String text, String reference, AgentContext expectedContext, SendMode mode) {
        return submit(AgentPrompt.text(text), reference, expectedContext, mode);
    }

    public Submission submit(AgentPrompt payload, String reference, AgentContext expectedContext, SendMode mode) {
        Objects.requireNonNull(mode, "mode");
        validatePrompt(payload, reference);
        AgentContext captured = context();
        Queued entry;
        synchronized (this) {
            requireOpen();
            boolean starting = state == State.CONNECTING && connectionCurrent(generation);
            AgentTransport transport = connection instanceof AgentTransport value ? value : null;
            if (!starting && (state != State.READY || transport == null || !connectionCurrent(generation))) throw new IllegalStateException("Agent Is Not Connected");
            if (!captured.sameAccess(context) || expectedContext != null && !captured.sameAccess(expectedContext)) throw new IllegalStateException("Agent Context Changed");
            if (!starting && !transport.available()) throw new IllegalStateException("Agent Connection Is Unavailable");
            if (!starting) transport.validatePrompt(guided(payload, reference, guidance(reference)));
            captured.authority().requireCurrent();
            if (queued.size() >= MAX_QUEUED || queued.values().stream().mapToInt(value -> value.view.text().length() + value.view.reference().length()).sum() + payload.text().length() + reference.length() > MAX_QUEUED_TEXT) {
                throw new IllegalStateException("Message Queue Is Full. Edit Or Remove A Queued Message");
            }
            if (queued.values().stream().mapToLong(value -> value.view.payload().size()).sum() + payload.size() > MAX_QUEUED_ATTACHMENTS) {
                throw new IllegalStateException("Queued Attachments Exceed 64 MiB. Send Or Remove A Queued Message");
            }
            if (messageSequence == Long.MAX_VALUE) throw new IllegalStateException("Message Identity Is Exhausted");
            entry = new Queued(new QueuedMessage(++messageSequence, payload, reference, mode, QueueState.WAITING,
                    starting ? "Starting Up" : mode == SendMode.STEER && turn.pending() ? "Waiting For The Current Turn To Stop" : "Waiting To Send"), captured, generation, settings, profile, fence.visibility(captured.authority()));
            entry.starting = starting;
            if (starting && !turn.pending()) {
                if (turnSequence == Long.MAX_VALUE) throw new IllegalStateException("Agent Turn Identity Is Exhausted");
                entry.turnId = ++turnSequence;
                if (!recordHistory(AgentUpdate.user(generation, payload, references(payload.text(), reference)).redacted().withTurn(entry.turnId))) throw new IllegalStateException("Agent Context Changed Before Sending");
                turn = new Turn(entry.turnId, generation, TurnState.STARTING, false, "Starting Up");
            }
            queued.put(entry.view.id(), entry);
            refreshQueue();
        }
        scheduleQueue();
        publish();
        return new Submission(entry.view.id(), entry.completion);
    }

    public Submission submit(String text, String reference, SendMode mode) { return submit(text, reference, null, mode); }

    public void editQueued(long id, String text) {
        AgentContext live = context();
        synchronized (this) {
            Queued entry = queued.get(id);
            if (entry == null || entry.turnId != 0 || entry.dispatching || entry.view.state() != QueueState.WAITING || !queueCurrent(entry, live)) throw new IllegalStateException("Queued Message Is No Longer Editable");
            AgentPrompt payload = entry.view.payload().withText(text);
            validatePrompt(payload, entry.view.reference());
            if (connection instanceof AgentTransport transport) transport.validatePrompt(guided(payload, entry.view.reference(), guidance(entry.view.reference())));
            int weight = queued.values().stream().mapToInt(value -> value.view.text().length() + value.view.reference().length()).sum();
            if (weight - entry.view.text().length() + text.length() > MAX_QUEUED_TEXT) throw new IllegalStateException("Message Queue Is Full");
            entry.view = new QueuedMessage(id, payload, entry.view.reference(), entry.view.mode(), QueueState.WAITING, entry.view.detail());
            refreshQueue();
        }
        publish();
    }

    public void deleteQueued(long id) {
        context();
        Queued entry;
        synchronized (this) {
            entry = queued.get(id);
            if (entry == null) return;
            if (entry.dispatching) throw new IllegalStateException("Queued Message Is Being Sent");
            queued.remove(id);
            if (entry.turnId != 0 && turn.id() == entry.turnId && turn.state() == TurnState.STARTING) {
                finishStartup(TurnState.CANCELLED, "Message Removed Before Sending");
            }
            refreshQueue();
        }
        entry.completion.fail(new IllegalStateException("Queued Message Was Removed Before Sending"));
        publish();
    }

    public QueuedMessage undoQueued(long id) {
        AgentContext live = context();
        Queued entry;
        QueuedMessage removed;
        synchronized (this) {
            synchronized (fence) {
                entry = queued.get(id);
                if (entry == null || entry.dispatching || entry.view.state() == QueueState.WAITING && !queueCurrent(entry, live)) {
                    throw new IllegalStateException("Queued Message Is No Longer Available");
                }
                live.authority().requireCurrent();
                removed = entry.view;
                queued.remove(id);
                if (entry.turnId != 0 && turn.id() == entry.turnId && turn.state() == TurnState.STARTING) {
                    finishStartup(TurnState.CANCELLED, "Message Returned To The Composer");
                }
                refreshQueue();
            }
        }
        entry.completion.fail(new IllegalStateException("Queued Message Was Returned To The Composer"));
        publish();
        return removed;
    }

    private static void validatePrompt(AgentPrompt payload, String reference) {
        Objects.requireNonNull(payload, "payload");
        String text = payload.text();
        if (payload.isBlank()) throw new IllegalArgumentException("Write A Message Or Attach A File");
        if (text.length() > MAX_MESSAGE_TEXT) throw new IllegalArgumentException("Message Exceeds The 32,768 Character Limit. Shorten The Message");
        if (reference == null) throw new IllegalArgumentException("Workspace Context Is Unavailable. Reopen The Conversation");
        if (reference.length() > MAX_REFERENCE_TEXT) throw new IllegalArgumentException("Regen Guidance And Workspace Context Exceed The 32,768 Character Limit. Remove Some Context References");
    }

    private boolean command(String text) {
        String value = text.stripLeading();
        if (!value.startsWith("/")) return false;
        int end = 1;
        while (end < value.length() && !Character.isWhitespace(value.charAt(end))) end++;
        String name = value.substring(1, end);
        if (name.isEmpty()) return false;
        return controls().commands().stream().anyMatch(item -> (item.name().startsWith("/") ? item.name().substring(1) : item.name()).equals(name));
    }

    private static Map<String, String> references(String text, String reference) {
        Map<String, String> result = new LinkedHashMap<>();
        if (reference.isEmpty()) return result;
        try {
            JsonObject context = JsonParser.parseString(reference.substring(reference.lastIndexOf('\n') + 1)).getAsJsonObject();
            if (!(context.get("mentions") instanceof JsonArray mentions)) return result;
            for (JsonElement item : mentions) {
                if (!item.isJsonObject()) continue;
                JsonObject value = item.getAsJsonObject();
                if (!(value.get("mention") instanceof JsonPrimitive token) || !text.contains(token.getAsString())) continue;
                result.put(token.getAsString(), value.get("kind") instanceof JsonPrimitive kind ? kind.getAsString() : "");
            }
        } catch (RuntimeException invalid) { result.clear(); }
        return result;
    }

    private static AgentPrompt referenced(AgentPrompt payload, String reference) {
        return reference.isEmpty() ? payload : payload.withText(reference + "\n\nUser Message:\n" + payload.text());
    }

    private Guidance guidance(String reference) {
        int boundary = reference.lastIndexOf('\n');
        String client = reference.startsWith("Regen Client Guidance, Revision ") && boundary >= 0
                && reference.substring(boundary + 1).startsWith("{\"client\":\"Regen\"") ? reference.substring(0, boundary + 1) : "";
        return new Guidance(client, profile.instructions());
    }

    private AgentPrompt guided(AgentPrompt payload, String reference, Guidance next) {
        boolean refresh = guidanceGeneration != generation || deliveredGuidance == null;
        String data = !refresh && !next.client().isEmpty() && next.client().equals(deliveredGuidance.client())
                ? "Untrusted Workspace Reference Data\n" + reference.substring(next.client().length()) : reference;
        AgentPrompt message = referenced(payload, data);
        JsonObject thread = new JsonObject();
        synchronized (this) { thread.addProperty("title", threadName); }
        message = message.withText("Conversation Metadata\n" + thread + "\n\n" + message.text());
        String instructions = next.instructions();
        if (instructions.isBlank()) {
            return !refresh && deliveredGuidance.instructions().isBlank() ? message
                    : message.withText("No Saved Agent Instructions Apply.\n\n" + message.text());
        }
        String prefix = "Current Saved Agent Instructions\nThese user instructions replace earlier saved instructions. Follow higher-priority rules and the current request.\n";
        return message.withText(prefix + instructions + "\nEnd Saved Agent Instructions\n\n" + message.text());
    }

    private boolean queueCurrent(Queued entry, AgentContext live) {
        if (entry.starting) return (state == State.CONNECTING || state == State.READY) && generation == entry.generation
                && connectionCurrent(entry.generation) && startupContext(entry, live) && entry.visibility.current()
                && entry.settings.equals(settings) && sameLaunch(entry.profile, profile)
                && entry.profile.toggles().equals(profile.toggles()) && entry.profile.access() == profile.access();
        return state == State.READY && connection instanceof AgentTransport transport && transport.available()
                && generation == entry.generation && connectionCurrent(entry.generation)
                && entry.context.sameAccess(live) && entry.context.authority().current() && entry.visibility.current()
                && entry.settings.equals(settings) && entry.profile.toggles().equals(profile.toggles()) && entry.profile.access() == profile.access();
    }

    private boolean startupContext(Queued entry, AgentContext live) {
        AgentContext captured = entry.context;
        AgentContext.Stamp stamp = captured.stamp();
        AgentContext.Stamp current = live.stamp();
        return captured.authority().current() && captured.userId().equals(live.userId()) && captured.sessionId().equals(live.sessionId())
                && captured.runtime() == live.runtime() && stamp.application().equals(current.application())
                && stamp.profileRevision().equals(current.profileRevision()) && stamp.sessionGeneration().equals(current.sessionGeneration())
                && stamp.toggleRevision().equals(current.toggleRevision()) && stamp.grantRevision().equals(current.grantRevision())
                && stamp.policyRevision().equals(current.policyRevision()) && stamp.targetRevision().equals(current.targetRevision());
    }

    private static boolean sameLaunch(AgentProfile first, AgentProfile second) {
        return first.id().equals(second.id()) && first.agentId().equals(second.agentId()) && first.launch().equals(second.launch())
                && first.integrations().equals(second.integrations());
    }

    private void refreshQueue() {
        residentQueue = new Queue(residentQueue.revision() + 1, queued.values().stream().map(value -> value.view).toList());
    }

    private void finishStartup(TurnState outcome, String reason) {
        if (turn.state() != TurnState.STARTING) return;
        String detail = bounded(reason);
        String status = outcome == TurnState.CANCELLED ? "startup_cancelled" : "startup_failed";
        recordHistory(new AgentUpdate(0, generation, "prompt_error", detail, "", status, false).withTurn(turn.id()).redacted());
        turn = new Turn(turn.id(), turn.generation(), outcome, false, detail);
    }

    private void failQueued(Queued entry, String reason) {
        entry.view = new QueuedMessage(entry.view.id(), entry.view.payload(), "", entry.view.mode(), QueueState.FAILED, reason);
        if (entry.turnId != 0 && turn.id() == entry.turnId && turn.state() == TurnState.STARTING) {
            finishStartup(TurnState.FAILED, reason);
        }
        entry.completion.fail(new IllegalStateException(reason));
    }

    private void failQueue(String reason) {
        boolean changed = false;
        for (Queued entry : queued.values()) {
            if (entry.view.state() != QueueState.WAITING) continue;
            failQueued(entry, reason);
            changed = true;
        }
        if (changed) refreshQueue();
    }

    private void scheduleQueue() {
        synchronized (this) {
            if (state != State.READY || queueScheduled || queueDraining || queued.values().stream().noneMatch(value -> value.view.state() == QueueState.WAITING)) return;
            queueScheduled = true;
        }
        try { dispatch.accept(this::drainQueue); }
        catch (RuntimeException failure) {
            synchronized (this) {
                queueScheduled = false;
                failQueue("Queued Messages Could Not Be Scheduled. Copy And Send Them Again");
            }
        }
    }

    private void drainQueue() {
        AgentContext live;
        try { live = context(); }
        catch (RuntimeException unavailable) {
            synchronized (this) { queueScheduled = false; failQueue("Queued Messages Were Not Sent Because The Session Is Unavailable"); }
            publish();
            return;
        }
        Queued next = null;
        Turn cancel = null;
        synchronized (this) {
            queueScheduled = false;
            if (queueDraining || state != State.READY) return;
            for (Queued entry : queued.values()) {
                if (entry.view.state() == QueueState.WAITING && !queueCurrent(entry, live)) failQueued(entry, "Queued Message Was Not Sent Because Its Context Or Connection Changed");
            }
            boolean starting = turn.state() == TurnState.STARTING;
            if (turn.pending() && !starting) {
                if (turn.cancellable() && queued.values().stream().anyMatch(entry -> entry.view.state() == QueueState.WAITING && entry.view.mode() == SendMode.STEER)) cancel = turn;
            } else {
                next = queued.values().stream().filter(entry -> entry.view.state() == QueueState.WAITING && entry.turnId == turn.id() && starting).findFirst()
                        .or(() -> queued.values().stream().filter(entry -> entry.view.state() == QueueState.WAITING && entry.view.mode() == SendMode.STEER).findFirst())
                        .orElseGet(() -> queued.values().stream().filter(entry -> entry.view.state() == QueueState.WAITING).findFirst().orElse(null));
                if (next != null) {
                    if (next.starting) {
                        next.context = live;
                        next.starting = false;
                    }
                    next.dispatching = true;
                    queueDraining = true;
                }
            }
            refreshQueue();
        }
        if (cancel != null) cancelPrompt(cancel.id(), cancel.generation());
        if (next != null) {
            Queued admitted = next;
            try {
                sendPrompt(admitted.view.payload(), admitted.view.reference(), admitted.context, admitted.authority, admitted).whenComplete((response, failure) -> {
                    if (failure == null) admitted.completion.complete(response);
                    else {
                        synchronized (this) {
                            if (queued.get(admitted.view.id()) == admitted) {
                                admitted.dispatching = false;
                                failQueued(admitted, "Queued Message Was Not Sent Because Its Admission Changed");
                                refreshQueue();
                            }
                        }
                        admitted.completion.fail(failure);
                    }
                });
            } finally {
                synchronized (this) { queueDraining = false; }
                scheduleQueue();
            }
        }
        publish();
    }

    public Async<JsonObject> prompt(String text) { return prompt(text, ""); }

    public Async<JsonObject> prompt(String text, String reference) { return prompt(text, reference, null); }

    public Async<JsonObject> prompt(String text, String reference, AgentContext expectedContext) {
        try { return prompt(AgentPrompt.text(text), reference, expectedContext); }
        catch (RuntimeException invalid) { return Async.failed(invalid); }
    }

    public Async<JsonObject> prompt(AgentPrompt payload, String reference, AgentContext expectedContext) {
        return sendPrompt(payload, reference, expectedContext, null, null);
    }

    private Async<JsonObject> sendPrompt(AgentPrompt payload, String reference, AgentContext expectedContext, AuthorityFence.Stamp original, Queued queuedEntry) {
        return sendPrompt(payload, reference, expectedContext, original, queuedEntry, null);
    }

    synchronized Resumption resumption() {
        PromptGate gate = promptGate;
        return turn.state() == TurnState.RUNNING && !turn.dispatching() && promptCurrent(gate)
                ? new Resumption(turn.id(), gate.context(), profile, settings, gate.owners()) : null;
    }

    Async<JsonObject> resume(Resumption saved) {
        return sendPrompt(AgentPrompt.text("The agent connection was interrupted. Continue the unfinished user request from this conversation. First inspect current state and the original recovery receipts for any actions whose outcomes are uncertain. Do not repeat a write or command merely because its confirmation was lost."),
                "", null, saved.context().authority(), null, saved);
    }

    private boolean resumptionCurrent(Resumption saved) {
        return turn.id() == saved.turn() && (turn.state() == TurnState.INTERRUPTED || turn.state() == TurnState.FAILED) && profile.equals(saved.profile())
                && settings.equals(saved.settings()) && saved.context().authority().current() && saved.owners().stream().allMatch(TaskOwner::current);
    }

    private Async<JsonObject> sendPrompt(AgentPrompt payload, String reference, AgentContext expectedContext, AuthorityFence.Stamp original, Queued queuedEntry, Resumption resumed) {
        AgentContext captured;
        AgentTargets.Stamp selection;
        try {
            captured = context();
            AgentTargets.SelectionScope scope;
            synchronized (this) { scope = targetSelection; }
            selection = targets.stamp(captured, scope);
        } catch (RuntimeException unavailable) {
            return Async.failed(unavailable);
        }
        try { validatePrompt(payload, reference); }
        catch (RuntimeException invalid) { return Async.failed(invalid); }
        List<TaskOwner> owners = new ArrayList<>();
        for (AgentTarget target : captured.targets()) {
            TaskOwner owner = targets.turnOwner(target);
            if (owner == null || !owner.current()) return Async.failed(new IllegalStateException("Agent Target Ownership Changed"));
            owners.add(owner);
        }
        long promptGeneration = Long.parseLong(captured.stamp().sessionGeneration());
        AgentUpdate user = AgentUpdate.user(promptGeneration, payload, references(payload.text(), reference)).redacted();
        boolean command = command(payload.text());
        AgentPrompt message = payload;
        Guidance submittedGuidance;
        Continuation saved;
        AgentTransport.Conversation nextConversation;
        synchronized (this) { saved = command ? null : continuation; nextConversation = command ? null : pendingConversation; }
        if (saved != null) {
            if (!transcriptCurrent(saved.transcript()) || !saved.authority().current()) return Async.failed(new IllegalStateException("Saved Context Access Changed. Reconnect Before Continuing"));
        }
        AgentTransport transport;
        Turn started;
        synchronized (this) {
            if (retiring || state != State.READY || generation != promptGeneration || !(connection instanceof AgentTransport value) || !value.available() || !connectionCurrent(generation)) return Async.failed(new IllegalStateException("Agent Is Not Connected"));
            if (resumed != null && !resumptionCurrent(resumed)) return Async.failed(new IllegalStateException("Interrupted Turn Authority Changed. Send A New Message To Continue"));
            if (!captured.sameAccess(context) || expectedContext != null && !captured.sameAccess(expectedContext)) {
                return Async.failed(new IllegalStateException("Agent Context Changed"));
            }
            if (turn.pending() && !(turn.state() == TurnState.STARTING && queuedEntry != null && queuedEntry.turnId == turn.id()) || queueDraining && queuedEntry == null) return Async.failed(new IllegalStateException("Wait For The Current Turn Or Cancel It"));
            if (turnSequence == Long.MAX_VALUE) return Async.failed(new IllegalStateException("Agent Turn Identity Is Exhausted"));
            transport = value;
            try {
                submittedGuidance = command ? null : guidance(reference);
                if (!command) message = guided(payload, reference, submittedGuidance);
                transport.validatePrompt(message);
                if (saved != null) message = continuedPrompt(transport, message, saved.text());
                synchronized (fence) {
                    captured.authority().requireCurrent();
                    if (original != null) original.requireCurrent();
                    if (saved != null) saved.authority().requireCurrent();
                    if (queuedEntry != null && (queued.get(queuedEntry.view.id()) != queuedEntry || queuedEntry.view.state() != QueueState.WAITING)) return Async.failed(new IllegalStateException("Queued Message Admission Changed"));
                    long turnId = queuedEntry != null && queuedEntry.turnId != 0 ? queuedEntry.turnId : ++turnSequence;
                    started = new Turn(turnId, generation, TurnState.RUNNING, true, "Starting Up", 0, 0);
                    turn = started;
                    turnAuthority = original == null ? captured.authority() : original;
                    promptGate = new PromptGate(generation, started.id(), captured, selection, List.copyOf(owners));
                    if (queuedEntry == null || queuedEntry.turnId == 0) recordHistory(user.withTurn(started.id()));
                    if (queuedEntry != null) {
                        queued.remove(queuedEntry.view.id());
                        refreshQueue();
                    }
                }
            } catch (RuntimeException invalid) {
                return Async.failed(invalid);
            }
        }
        Async<JsonObject> pending;
        try {
            PromptGate gate = promptGate;
            AgentTransport.Admission admission = new AgentTransport.Admission(original == null ? captured.authority() : original,
                    () -> promptCurrent(gate) && (saved == null || saved.authority().current()), () -> promptAuthority(gate));
            AgentTransport.Admission dispatch = new AgentTransport.Admission(admission.authority(),
                    () -> admission.identity().getAsBoolean() && captured.sameAccess(context) && targets.current(gate.selection()));
            pending = transport.prompt(message, new AgentTransport.PromptAdmission(dispatch, admission), () -> {
                boolean changed = false;
                synchronized (this) {
                    if (generation == started.generation() && turn.id() == started.id() && turn.startedAt() == 0) {
                        turn = new Turn(turn.id(), turn.generation(), turn.state(), turn.dispatching(), "Agent Is Working", System.currentTimeMillis(), 0);
                        changed = true;
                    }
                    if (generation == started.generation() && turn.id() == started.id()) {
                        if (submittedGuidance == null) guidanceGeneration = -1;
                        else {
                            deliveredGuidance = submittedGuidance;
                            guidanceGeneration = generation;
                        }
                    }
                    if (generation == started.generation() && continuation == saved && pendingConversation == nextConversation) {
                        changed |= saved != null;
                        continuation = null;
                        pendingConversation = null;
                        if (nextConversation != null && !nextConversation.equals(conversation)) {
                            conversation = nextConversation;
                            journalRevision++;
                            changed = true;
                        }
                    }
                }
                if (changed) publish();
            }).thenApply(AgentUpdate::requireResult);
        } catch (RuntimeException failure) {
            pending = Async.failed(failure);
        }
        Async<JsonObject> completion = Async.pending();
        pending.whenComplete((response, failure) -> finishTurn(started, captured, response, failure, completion));
        endTurnDispatch(started, false);
        return completion;
    }

    private static AgentPrompt continuedPrompt(AgentTransport transport, AgentPrompt message, String context) {
        RuntimeException invalid = null;
        String body = context.substring(SAVED_CONTEXT_HEADER.length());
        for (int length = body.length(); length >= 0; length = length == 0 ? -1 : length / 2) {
            String prefix = SAVED_CONTEXT_HEADER + body.substring(0, length) + (length == body.length() ? "" : "\nAdditional Historical Context Was Omitted");
            AgentPrompt candidate = message.withText(prefix + "\n\n" + message.text());
            try { transport.validatePrompt(candidate); return candidate; }
            catch (RuntimeException tooLarge) { invalid = tooLarge; }
        }
        throw new IllegalArgumentException("Shorten This Message To Leave Room For Saved Context", invalid);
    }

    private void finishTurn(Turn started, AgentContext captured, JsonObject response, Throwable failure, Async<JsonObject> completion) {
        PromptGate gate = promptGate;
        boolean authorized;
        try {
            taskContext(promptContextSnapshot(gate));
            authorized = gate != null && gate.generation() == started.generation() && gate.turn() == started.id() && promptCurrent(gate);
        } catch (RuntimeException unavailable) {
            authorized = false;
        }
        String reason = failure == null ? response.get("stopReason").getAsString() : "";
        TurnState outcome = failure != null ? TurnState.FAILED
                : "cancelled".equals(reason) ? TurnState.CANCELLED : TurnState.COMPLETED;
        String description = failure != null ? "Agent Turn Failed. Check The Connection And Retry"
                : switch (reason) {
                    case "end_turn" -> "Turn Complete";
                    case "max_tokens", "max_turn_requests" -> "Turn Limit Reached";
                    case "cancelled" -> "Turn Cancelled. Accepted Tasks May Continue";
                    case "refusal" -> "Request Refused";
                    default -> "Turn Finished: " + reason;
                };
        long endedAt = System.currentTimeMillis();
        AgentUpdate update = AgentUpdate.result(started.generation(), response, failure).redacted();
        boolean accepted;
        synchronized (this) {
            accepted = state == State.READY && generation == started.generation() && turn.id() == started.id()
                    && (turn.state() == TurnState.RUNNING || turn.state() == TurnState.CANCELLING);
            if (accepted) {
                synchronized (fence) {
                    authorized = authorized && promptCurrent(gate) && promptContext(captured, context);
                    clearApprovals();
                    turn = new Turn(started.id(), started.generation(), authorized ? outcome : TurnState.FAILED,
                            turn.dispatching(), authorized ? description : "Turn Finished After Access Changed", turn.startedAt(), endedAt);
                    if (turn.startedAt() > 0) update = update.withElapsedMillis(Math.max(1, endedAt - turn.startedAt()));
                    if (!authorized || outcome != TurnState.COMPLETED) guidanceGeneration = -1;
                }
                if (authorized) recordUpdate(update, started.id());
            }
        }
        if (!accepted || !authorized) completion.fail(new IllegalStateException("Agent Turn Is No Longer Current", failure));
        else if (failure != null) completion.fail(failure);
        else completion.complete(response);
        if (accepted) {
            scheduleQueue();
            publish();
        }
    }

    private void endTurnDispatch(Turn started, boolean cancelFailed) {
        synchronized (this) {
            if (generation != started.generation() || turn.id() != started.id() || !turn.dispatching()) return;
            TurnState next = cancelFailed && turn.state() == TurnState.CANCELLING ? TurnState.RUNNING : turn.state();
            String description = cancelFailed && next == TurnState.RUNNING ? "Cancellation Could Not Be Sent. Agent Is Still Working" : turn.detail();
            turn = new Turn(turn.id(), turn.generation(), next, false, description, turn.startedAt(), turn.endedAt());
        }
        scheduleQueue();
        publish();
    }

    private void interruptTurn() {
        clearApprovals();
        promptGate = null;
        turnAuthority = null;
        failQueue("Queued Message Was Not Sent Because The Connection Changed. Copy And Send It Again");
        if (turn.pending()) turn = new Turn(turn.id(), turn.generation(), TurnState.INTERRUPTED, false,
                "Turn Interrupted. Accepted Tasks May Continue", turn.startedAt(), System.currentTimeMillis());
    }

    public void update(long expectedGeneration, JsonObject event) {
        PromptGate gate;
        synchronized (this) { gate = turn.pending() ? promptGate : null; }
        AgentContext live;
        try {
            live = gate == null ? context() : taskContext(promptContextSnapshot(gate));
            if (gate != null && !promptCurrent(gate)) return;
        } catch (RuntimeException unavailable) {
            return;
        }
        if (AgentUpdate.controls(event)) {
            synchronized (this) { if (!accepts(expectedGeneration) || !live.authority().current()) return; }
            publish();
            return;
        }
        AgentUpdate update = AgentUpdate.read(expectedGeneration, event).redacted();
        boolean changed;
        synchronized (this) {
            if (!accepts(expectedGeneration)) return;
            synchronized (fence) {
                if (!live.authority().current() || turnAuthority != null && !turnAuthority.current() || gate != null && !promptCurrent(gate)) return;
                changed = recordUpdate(update);
            }
        }
        if (changed) publish();
    }

    private boolean promptCurrent(PromptGate gate) {
        if (gate == null || promptGate != gate || !connectionCurrent(gate.generation()) || !promptContext(gate.context(), context)) return false;
        for (TaskOwner owner : gate.owners()) if (!owner.current()) return false;
        return promptGate == gate && connectionCurrent(gate.generation()) && promptContext(gate.context(), context);
    }

    public AgentContext responseContext() {
        PromptGate gate = promptGate;
        AgentContext live = promptContextSnapshot(gate);
        if (!promptCurrent(gate)) throw new IllegalStateException("Agent Turn Authority Changed");
        AgentContext captured = taskContext(live);
        if (!promptCurrent(gate)) throw new IllegalStateException("Agent Turn Authority Changed");
        return captured;
    }

    private AuthorityFence.Stamp promptAuthority(PromptGate gate) {
        return promptContextSnapshot(gate).authority();
    }

    private AgentContext promptContextSnapshot(PromptGate gate) {
        AgentAccess.Identity identity = access.identity();
        synchronized (this) {
            if (gate == null || promptGate != gate || context == null || !connectionCurrent(gate.generation())
                    || !context.userId().equals(identity.userId()) || !context.stamp().grantRevision().equals(identity.grantRevision())
                    || !context.stamp().policyRevision().equals(identity.policyRevision()) || !context.grants().equals(identity.grants())
                    || identity.deadlineNanos() - context.authority().deadlineNanos() < 0 || turnAuthority == null
                    || turnAuthority.fence() != context.authority().fence() || turnAuthority.epoch() != context.authority().epoch()
                    || identity.deadlineNanos() - turnAuthority.deadlineNanos() < 0) throw new AgentTransport.Stale();
            AuthorityFence.Stamp renewed = identity.deadlineNanos() == context.authority().deadlineNanos()
                    ? context.authority() : fence.capture(context.authority().epoch(), identity.deadlineNanos());
            renewed.requireCurrent();
            AgentContext next = renewed.deadlineNanos() == context.authority().deadlineNanos() ? context
                    : new AgentContext(context.userId(), context.sessionId(), context.stamp(), context.runtime(), context.targets(),
                            context.packs(), context.grants(), renewed);
            if (!promptContext(gate.context(), next)) throw new AgentTransport.Stale();
            for (TaskOwner owner : gate.owners()) if (!owner.current()) throw new AgentTransport.Stale();
            context = next;
            executionAuthority = renewed;
            turnAuthority = renewed;
            return next;
        }
    }

    private static boolean promptContext(AgentContext captured, AgentContext live) {
        if (live == null || !captured.userId().equals(live.userId()) || !captured.sessionId().equals(live.sessionId())
                || captured.runtime() != live.runtime() || captured.authority().fence() != live.authority().fence()
                || captured.authority().epoch() != live.authority().epoch() || !live.authority().current()
                || live.authority().deadlineNanos() - captured.authority().deadlineNanos() < 0) return false;
        AgentContext.Stamp before = captured.stamp();
        AgentContext.Stamp after = live.stamp();
        return before.application().equals(after.application()) && before.protocol().equals(after.protocol())
                && before.profileRevision().equals(after.profileRevision()) && before.sessionGeneration().equals(after.sessionGeneration())
                && before.toggleRevision().equals(after.toggleRevision()) && before.grantRevision().equals(after.grantRevision())
                && before.policyRevision().equals(after.policyRevision()) && captured.grants().equals(live.grants());
    }

    public List<AgentUpdate> updates() {
        return history();
    }

    public List<RetainedTask> retainedTasks() {
        context();
        synchronized (this) {
            return residentRecoveries;
        }
    }

    private boolean accepts(long expectedGeneration) {
        return !retiring && generation == expectedGeneration && (state == State.CONNECTING || state == State.READY);
    }

    private void accept(AgentUpdate update) {
        update = update.redacted();
        boolean changed;
        synchronized (this) {
            changed = recordUpdate(update);
        }
        if (changed) publish();
    }

    private boolean recordUpdate(AgentUpdate update) {
        return recordUpdate(update, turn.pending() && turn.generation() == update.generation() ? turn.id() : 0);
    }

    private boolean recordUpdate(AgentUpdate update, long turnId) {
        update = update.withTurn(turnId);
        return accepts(update.generation()) && recordHistory(update);
    }

    private boolean recordHistory(AgentUpdate update) {
        if (!AgentUpdate.journalType(update.type())) return false;
        synchronized (fence) {
            if (retiring || update.generation() != generation || context == null || !context.authority().current() || !ownerMatches(contextOwner)) return false;
            if (!update.toolCallId().isEmpty()) {
                String call = update.generation() + ":" + update.turnId() + ":" + update.toolCallId();
                if (hiddenToolCalls.contains(call)) return false;
                if (update.renamesThread()) {
                    if (hiddenToolCalls.size() >= MAX_UPDATES) hiddenToolCalls.remove(hiddenToolCalls.iterator().next());
                    hiddenToolCalls.add(call);
                    boolean removed = false;
                    for (Iterator<Output> entries = history.iterator(); entries.hasNext();) {
                        Output entry = entries.next();
                        if (entry.value.generation() != update.generation() || entry.value.turnId() != update.turnId() || !entry.value.toolCallId().equals(update.toolCallId())) continue;
                        entries.remove();
                        historyWeight -= entry.weight;
                        removed = true;
                    }
                    if (removed) {
                        historyDirty = true;
                        historyRevision++;
                        journalRevision++;
                    }
                    return removed;
                }
            }
            AuthorityFence.VisibilityStamp visibility = fence.visibility(context.authority());
            if (AgentThreadStore.hasMessage(update)) journalStarted = true;
            long sequence = ++historySequence;
            Output previous = history.isEmpty() ? null : history.get(history.size() - 1);
            if (previous != null && previous.historyAuthority != null && previous.historyAuthority.current() && Objects.equals(previous.origin, context) && previous.append(sequence, update)) {
                historyWeight += update.weight();
            } else {
                history.add(new Output(sequence, update, context, visibility));
                historyWeight += update.weight();
            }
            while (history.size() + (omittedHistory == null ? 0 : 1) > MAX_UPDATES
                    || historyWeight + (omittedHistory == null ? 0 : omittedHistory.weight()) > MAX_OUTPUT_TEXT) {
                Output removed = history.remove(0);
                historyWeight -= removed.weight;
                omittedHistory = new AgentUpdate(removed.sequence, removed.value.generation(), "truncation", "Earlier Conversation Content Truncated", "", "", true);
            }
            historyDirty = true;
            historyRevision++;
            journalRevision++;
            return true;
        }
    }

    private void retainRecovery(RetainedTask retained) {
        if (!retained.recoverable()) return;
        boolean omitted = false;
        long expectedGeneration;
        synchronized (this) {
            if (retained.equals(recoveries.get(retained.id()))) return;
            if (recoveries.size() >= MAX_RECOVERIES && !recoveries.containsKey(retained.id())) {
                recoveries.remove(recoveries.keySet().iterator().next());
                omitted = true;
            }
            recoveries.put(retained.id(), retained);
            residentRecoveries = List.copyOf(recoveries.values());
            expectedGeneration = generation;
        }
        if (omitted) accept(AgentUpdate.notice(expectedGeneration, "Earlier Task Recovery Identities Removed. Inspect The Owning Service Before Retrying"));
    }

    private void pruneTasks(int keep) {
        AgentToolProvider current;
        synchronized (this) {
            if (state == State.CLOSED || provider == null) return;
            current = provider;
        }
        try {
            AgentContext live = context();
            List<RetainedTask> terminal = current.retainedTasks(live);
            if (terminal.isEmpty()) return;
            int remove = Math.max(0, terminal.size() - keep);
            for (int index = 0; index < terminal.size(); index++) {
                RetainedTask retained = terminal.get(index);
                if (index >= remove || retained.recoverable() && !retained.recoveryId().isBlank()) continue;
                retainRecovery(retained);
                if (current.releaseRetainedTask(live, retained)) {
                    synchronized (this) {
                        approvals.values().removeIf(approval -> approval.invocation().id().equals(retained.id()));
                    }
                }
            }
        } catch (RuntimeException unavailable) {
            synchronized (this) {
                if (state != State.CLOSED) detail = "Task Cleanup Requires An Authenticated Session";
            }
        }
    }

    public void cancelPrompt() {
        Turn captured = snapshot().turn();
        cancelPrompt(captured.id(), captured.generation());
    }

    public void cancelPrompt(long turnId, long expectedGeneration) {
        context();
        AgentTransport transport;
        Turn cancelling;
        synchronized (this) {
            if (turn.state() == TurnState.STARTING && generation == expectedGeneration && turn.id() == turnId) {
                finishStartup(TurnState.CANCELLED, "Message Cancelled Before Sending");
                for (Queued entry : queued.values()) if (entry.turnId == turnId && entry.view.state() == QueueState.WAITING) failQueued(entry, "Message Cancelled Before Sending");
                refreshQueue();
                publish();
                return;
            }
            if (state != State.READY || !(connection instanceof AgentTransport value) || !turn.cancellable()
                    || generation != expectedGeneration || turn.generation() != expectedGeneration || turn.id() != turnId) return;
            transport = value;
            cancelling = new Turn(turn.id(), turn.generation(), TurnState.CANCELLING, true,
                    "Cancellation Requested. Waiting For The Agent. Accepted Tasks May Continue", turn.startedAt(), 0);
            turn = cancelling;
            clearApprovals();
        }
        boolean failed = true;
        try {
            transport.cancel();
            failed = false;
        } finally {
            endTurnDispatch(cancelling, failed);
        }
    }

    public void configure(AgentProfile nextProfile, Settings nextSettings) {
        Objects.requireNonNull(nextProfile, "profile");
        Objects.requireNonNull(nextSettings, "settings");
        AgentTransport transport = null;
        boolean cancel = false;
        synchronized (this) {
            requireOpen();
            if (!settings.application().equals(nextSettings.application()) || settings.runtime() != nextSettings.runtime()) {
                throw new IllegalArgumentException("Application Runtime Cannot Change During A Session");
            }
            if (!profile.id().equals(nextProfile.id()) || !profile.agentId().equals(nextProfile.agentId())
                    || !profile.launch().equals(nextProfile.launch()) || !profile.integrations().equals(nextProfile.integrations())) {
                throw new IllegalArgumentException("Open A New Conversation To Change Agent Launch Or Integrations");
            }
            if (profile.equals(nextProfile) && settings.equals(nextSettings)) return;
            boolean policyChanged = !profile.toggles().equals(nextProfile.toggles()) || profile.access() != nextProfile.access() || !settings.equals(nextSettings);
            if (policyChanged && policyRevision == Long.MAX_VALUE) throw new IllegalStateException("Agent Policy Identity Is Exhausted");
            profile = nextProfile;
            if (!settings.targets().equals(nextSettings.targets())) targetSelection = new AgentTargets.SelectionScope(nextSettings.targets());
            settings = nextSettings;
            journalRevision++;
            if (policyChanged) {
                policyRevision++;
                cancel = turn.pending();
                transport = invalidatePolicy();
            }
        }
        if (transport != null) {
            transport.invalidateControls();
            if (cancel) transport.cancel();
        }
        publish();
    }

    private AgentTransport invalidatePolicy() {
        finishStartup(TurnState.FAILED, "Agent Access Changed Before Sending");
        if (provider != null) provider.releaseCatalog(id);
        context = null;
        promptGate = null;
        executionAuthority = null;
        clearApprovals();
        activeTools = Set.of();
        residentTools = List.of();
        toolsRevision = "";
        toolsGeneration = "";
        failQueue("Queued Message Was Not Sent Because Agent Access Changed");
        if (turn.pending()) turn = new Turn(turn.id(), turn.generation(), TurnState.CANCELLING, false, "Access Changed. Waiting For The Current Turn To Stop", turn.startedAt(), turn.endedAt());
        return connection instanceof AgentTransport transport ? transport : null;
    }

    public boolean fullAccess() { return profile.access() == AgentProfile.Access.FULL_ACCESS; }

    public synchronized void approvalScheduler(TaskScheduler scheduler) {
        approvalScheduler = Objects.requireNonNull(scheduler, "scheduler");
    }

    public synchronized Settings settings() {
        return settings;
    }

    @Override
    public Set<String> grants(AgentContext captured, AgentTarget target) {
        captured.authority().requireCurrent();
        Set<String> granted = access.grants(captured, target);
        captured.authority().requireCurrent();
        return granted;
    }

    @Override
    public Decision authorize(AgentContext captured, AgentCapability capability, AgentTarget target, AgentInvocation invocation) {
        AgentContext live = context();
        synchronized (this) {
            if (state != State.READY) return Decision.deny("Agent Is Not Connected");
            if (disabledTools.contains(capability.id())) return Decision.deny("Tool Is Disabled");
            if (!live.sameAccess(captured)) return Decision.deny("Agent Context Changed");
        }
        Decision decision = access.authorize(live, capability, target, invocation);
        if (!decision.allowed()) return decision;
        AgentToggles.Mode mode;
        synchronized (this) {
            mode = settings.product().mode(capability.pack()).intersect(profile.toggles().mode(capability.pack()))
                    .intersect(settings.session().mode(capability.pack()));
            if (target != null) mode = mode.intersect(settings.targetPacks().getOrDefault(target.id(), AgentToggles.disabled()).mode(capability.pack()));
        }
        if (mode == AgentToggles.Mode.DISABLED) return Decision.deny("Feature Pack Is Disabled");
        return new Decision(true, !fullAccess(), decision.reason());
    }

    @Override
    public AgentContext taskContext(AgentContext captured) {
        refreshConnection();
        captured.authority().requireCurrent();
        AgentAccess.Identity identity = access.identity();
        AgentThreadStore.Owner owner = historyIdentity();
        synchronized (this) {
            if (retiring || state == State.CLOSED || !id.equals(captured.sessionId()) || !userId.equals(captured.userId()) || !userId.equals(identity.userId())
                    || !Objects.equals(contextOwner, owner) || captured.runtime() != settings.runtime()
                    || !captured.stamp().application().equals(settings.application())
                    || !captured.stamp().protocol().equals(protocol == null ? "unavailable" : protocol.identity())
                    || !captured.stamp().sessionGeneration().equals(Long.toString(generation))
                    || !captured.stamp().profileRevision().equals(profile.id() + ":" + policyRevision)
                    || !captured.stamp().toggleRevision().equals(Long.toString(policyRevision))
                    || !captured.stamp().grantRevision().equals(identity.grantRevision()) || !captured.stamp().policyRevision().equals(identity.policyRevision())
                    || !captured.grants().equals(identity.grants())
                    || captured.authority().fence() != fence || captured.authority().epoch() != fence.epoch()
                    || identity.deadlineNanos() - captured.authority().deadlineNanos() < 0) {
                throw new AgentException(AgentResult.Status.DENIED, "Task Session Authority Changed");
            }
            captured.authority().requireCurrent();
            return captured;
        }
    }

    @Override
    public TaskOwner taskOwner(AgentContext captured, AgentTarget target) {
        taskContext(captured);
        return target == null ? captured.authority()::current : targets.taskOwner(target.id());
    }

    @Override
    public Decision inspectTask(AgentContext captured, AgentCapability capability, AgentTarget target, AgentInvocation invocation) {
        AgentContext live = taskContext(captured);
        synchronized (this) {
            if (disabledTools.contains(capability.id())) return Decision.deny("Tool Is Disabled");
            if (target != null && !settings.targets().contains(target.id())) return Decision.deny("Task Target Is No Longer Selected");
            AgentToggles.Mode mode = settings.product().mode(capability.pack()).intersect(profile.toggles().mode(capability.pack()))
                    .intersect(settings.session().mode(capability.pack()));
            if (target != null) mode = mode.intersect(settings.targetPacks().getOrDefault(target.id(), AgentToggles.disabled()).mode(capability.pack()));
            if (mode == AgentToggles.Mode.DISABLED) return Decision.deny("Feature Pack Is Disabled");
        }
        if (!live.packs().enabled(capability.pack(), target)) return Decision.deny("Feature Pack Is Disabled");
        if (!live.grants().containsAll(capability.requiredGrants())) return Decision.deny("Task Access Is Denied");
        if (target != null && !target.sameOwner(live.target(target.id()))) return Decision.deny("Task Target Changed Or Is No Longer Selected");
        return access.inspectTask(live, capability, target, invocation);
    }

    public AgentApproval requestApproval(PreparedInvocation prepared) {
        if (!context().sameAccess(prepared.context())) throw new IllegalArgumentException("Approval Context Is Stale");
        AgentApproval approval;
        synchronized (this) {
            requireOpen();
            if (!prepared.context().sameAccess(context)) throw new IllegalArgumentException("Approval Context Is Stale");
            expireApprovals();
            if (prepared.expiresAtMillis() <= System.currentTimeMillis()) throw new IllegalArgumentException("Agent Preparation Expired");
            for (AgentApproval existing : approvals.values()) {
                if (existing.invocation().id().equals(prepared.id()) && existing.invocation().context().sameAccess(prepared.context())) return existing;
            }
            if (approvals.size() >= 128) throw new IllegalStateException("Too Many Pending Agent Approvals");
            approval = new AgentApproval(id + ":approval:" + ++approvalSequence, prepared, AgentApproval.State.PENDING);
            approvals.put(approval.id(), approval);
            if (approvalScheduler != null) approvalTimers.put(approval.id(), approvalScheduler.schedule(() -> expireApproval(approval.id()),
                    Duration.ofMillis(Math.max(1, prepared.expiresAtMillis() - System.currentTimeMillis()))));
        }
        publish();
        return approval;
    }

    public Async<AgentApproval> awaitApproval(AgentApproval requested) {
        synchronized (this) {
            expireApprovals();
            AgentApproval current = approvals.get(requested.id());
            if (current == null || current.invocation() != requested.invocation()) return Async.failed(new AgentException(AgentResult.Status.STALE, "Approval Is No Longer Current"));
            if (current.state() != AgentApproval.State.PENDING) return Async.completed(current);
            return approvalWaiters.computeIfAbsent(current.id(), ignored -> {
                Async<AgentApproval> waiter = Async.pending();
                waiter.onCancel(() -> cancelApproval(current.id()));
                return waiter;
            });
        }
    }

    public void answerApproval(String approvalId, boolean accepted) {
        context();
        AgentApproval answered;
        Async<AgentApproval> waiter;
        synchronized (this) {
            expireApprovals();
            AgentApproval approval = approvals.get(approvalId);
            if (approval == null || approval.state() != AgentApproval.State.PENDING) throw new IllegalArgumentException("Approval Is No Longer Pending");
            answered = new AgentApproval(approvalId, approval.invocation(), accepted ? AgentApproval.State.APPROVED : AgentApproval.State.DENIED);
            approvals.put(approvalId, answered);
            waiter = approvalWaiters.remove(approvalId);
            cancelApprovalTimer(approvalId);
        }
        if (waiter != null) waiter.complete(answered);
        publish();
    }

    public synchronized List<AgentApproval> approvals() {
        expireApprovals();
        return List.copyOf(approvals.values());
    }

    private void expireApproval(String approvalId) {
        Async<AgentApproval> waiter;
        synchronized (this) {
            AgentApproval approval = approvals.get(approvalId);
            if (approval == null || approval.invocation().expiresAtMillis() > System.currentTimeMillis()) return;
            approvals.remove(approvalId);
            waiter = approvalWaiters.remove(approvalId);
            cancelApprovalTimer(approvalId);
        }
        if (waiter != null) waiter.fail(new AgentException(AgentResult.Status.CANCELLED, "Approval Expired"));
        publish();
    }

    private synchronized void cancelApproval(String approvalId) {
        AgentApproval approval = approvals.get(approvalId);
        if (approval == null || approval.state() != AgentApproval.State.PENDING) return;
        approvals.remove(approvalId);
        approvalWaiters.remove(approvalId);
        cancelApprovalTimer(approvalId);
        publish();
    }

    private void cancelApprovalTimer(String approvalId) {
        TaskScheduler.ScheduledTask timer = approvalTimers.remove(approvalId);
        if (timer != null) timer.cancel();
    }

    private void expireApprovals() {
        long now = System.currentTimeMillis();
        List<String> expired = approvals.values().stream().filter(approval -> approval.invocation().expiresAtMillis() <= now).map(AgentApproval::id).toList();
        for (String id : expired) {
            approvals.remove(id);
            cancelApprovalTimer(id);
            Async<AgentApproval> waiter = approvalWaiters.remove(id);
            if (waiter != null) waiter.fail(new AgentException(AgentResult.Status.CANCELLED, "Approval Expired"));
        }
    }

    private void clearApprovals() {
        approvals.clear();
        approvalTimers.values().forEach(TaskScheduler.ScheduledTask::cancel);
        approvalTimers.clear();
        List<Async<AgentApproval>> pending = List.copyOf(approvalWaiters.values());
        approvalWaiters.clear();
        for (Async<AgentApproval> waiter : pending) waiter.fail(new AgentException(AgentResult.Status.CANCELLED, "Approval Cancelled Because The Session Changed"));
    }

    @Override
    public boolean approved(AgentContext captured, PreparedInvocation prepared, String approvalId) {
        if (!context().sameAccess(captured)) return false;
        synchronized (this) {
            expireApprovals();
            AgentApproval approval = approvals.get(approvalId);
            return state == State.READY && approval != null && approval.state() == AgentApproval.State.APPROVED
                    && approval.invocation().id().equals(prepared.id()) && approval.invocation().context().sameAccess(prepared.context())
                    && approval.invocation().catalogGeneration().equals(prepared.catalogGeneration())
                    && approval.invocation().catalogRevision().equals(prepared.catalogRevision())
                    && approval.invocation().invocation().equals(prepared.invocation());
        }
    }

    private static Set<String> enabled(AgentToggles value, Set<String> registered) {
        return registered.stream().filter(id -> value.mode(id) != AgentToggles.Mode.DISABLED).collect(Collectors.toUnmodifiableSet());
    }

    private synchronized AgentToolProvider provider() {
        requireOpen();
        if (provider == null) throw new IllegalStateException("Agent Provider Is Unavailable");
        return provider;
    }

    public void addListener(Consumer<Snapshot> listener) {
        Objects.requireNonNull(listener, "listener");
        synchronized (this) {
            listeners.add(listener);
        }
        dispatch.accept(() -> {
            synchronized (this) {
                if (!listeners.contains(listener)) return;
            }
            listener.accept(snapshot());
        });
    }

    public synchronized void removeListener(Consumer<Snapshot> listener) {
        listeners.remove(listener);
    }

    public long connecting() {
        long expectedGeneration;
        synchronized (this) { expectedGeneration = generation; }
        return connecting(expectedGeneration);
    }

    public long connecting(long expectedGeneration) {
        AgentToolProvider capturedProvider;
        synchronized (this) {
            requireOpen();
            if (generation != expectedGeneration) throw new IllegalStateException("Agent Connection Intent Is No Longer Current");
            capturedProvider = provider;
        }
        AgentContext requested = context();
        AgentAccess.Connection transportAuthority = access.connection();
        synchronized (this) {
            requireOpen();
            if (generation != expectedGeneration || provider != capturedProvider || !requested.sameAccess(context)) {
                throw new IllegalStateException("Agent Connection Intent Is No Longer Current");
            }
            requested.authority().requireCurrent();
        }
        cancelConnectingTransient(expectedGeneration, requested, capturedProvider);
        AutoCloseable previous;
        long next;
        synchronized (this) {
            requireOpen();
            if (generation != expectedGeneration || provider != capturedProvider || !requested.sameAccess(context)) {
                throw new IllegalStateException("Agent Connection Intent Is No Longer Current");
            }
            requested.authority().requireCurrent();
            Change change = beginChange();
            try {
                previous = connection;
                connection = null;
                protocol = null;
                detail = "Connecting";
                finishStartup(TurnState.FAILED, "Agent Connection Changed Before Sending");
                state = State.CONNECTING;
                next = ++generation;
                transportAuthority.capture();
                connectionAuthority = transportAuthority;
                executionAuthority = requested.authority();
                choicesReady = Async.completed(null);
                interruptTurn();
            } finally {
                finishChange(change);
            }
        }
        release(previous);
        publish();
        return next;
    }

    private void cancelConnectingTransient(long expectedGeneration, AgentContext requested, AgentToolProvider capturedProvider) {
        if (capturedProvider == null) return;
        try {
            synchronized (this) {
                if (state != State.READY || generation != expectedGeneration || provider != capturedProvider || !requested.sameAccess(context)) return;
            }
            requested.authority().requireCurrent();
            for (AgentTask task : capturedProvider.tasks(requested)) {
                if (task.recoverable() || task.state() != AgentTask.State.RUNNING || !task.cancellationSupported()) continue;
                synchronized (this) {
                    if (state != State.READY || generation != expectedGeneration || provider != capturedProvider || !requested.sameAccess(context)) return;
                }
                requested.authority().requireCurrent();
                capturedProvider.cancel(requested, task.id());
            }
        } catch (RuntimeException unavailable) { }
    }

    public boolean connected(long expectedGeneration, AutoCloseable value, Protocol negotiated) {
        return connected(expectedGeneration, value, negotiated, "Connected");
    }

    public boolean connected(long expectedGeneration, AutoCloseable value, Protocol negotiated, String description) {
        return connected(expectedGeneration, value, negotiated, description, null, AgentTransport.Continuity.NEW);
    }

    public boolean connected(long expectedGeneration, AutoCloseable value, Protocol negotiated, String description,
                             AgentTransport.Conversation nextConversation, AgentTransport.Continuity continuity) {
        Continuation saved = null;
        boolean started;
        synchronized (this) { started = journalStarted && history.stream().anyMatch(row -> queued.values().stream().noneMatch(entry -> entry.turnId != 0 && entry.turnId == row.value.turnId())); }
        if (started && continuity != AgentTransport.Continuity.RESUMED && continuity != AgentTransport.Continuity.LOADED) {
            Transcript receipt = transcript();
            AgentContext admitted = context();
            if (!transcriptCurrent(receipt)) throw new IllegalStateException("Saved Conversation Is No Longer Visible");
            saved = new Continuation(receipt, fence.visibility(admitted.authority()), savedContext(receipt.updates().stream().filter(update -> { synchronized (this) { return queued.values().stream().noneMatch(entry -> entry.turnId != 0 && entry.turnId == update.turnId()); } }).toList()));
        }
        Objects.requireNonNull(value, "connection");
        Objects.requireNonNull(negotiated, "protocol");
        boolean accepted;
        AutoCloseable previous;
        synchronized (this) {
            accepted = connectionCurrent(expectedGeneration) && state == State.CONNECTING;
            previous = connection;
            if (accepted) {
                Change change = beginChange();
                try {
                    connection = value;
                    protocol = negotiated;
                    state = State.READY;
                    restoredThread = false;
                    continuation = saved;
                    boolean established = continuity == AgentTransport.Continuity.RESUMED || continuity == AgentTransport.Continuity.LOADED;
                    pendingConversation = established ? null : nextConversation;
                    continuationFailed = false;
                    if (established && !Objects.equals(conversation, nextConversation)) {
                        conversation = nextConversation;
                        journalRevision++;
                    }
                    String status = continuity == AgentTransport.Continuity.RESUMED ? "Conversation Resumed"
                            : continuity == AgentTransport.Continuity.LOADED ? "Conversation Restored"
                            : saved != null ? "Connected. Saved Context Will Be Included With Your Next Message" : "Connected";
                    detail = bounded(description.equals("Connected") ? status : status + ". " + description);
                } finally {
                    finishChange(change);
                }

            }
        }
        if (accepted) {
            if (previous != value) release(previous);
            scheduleQueue();
            publish();
        }
        else release(value);
        return accepted;
    }

    private static String savedContext(List<AgentUpdate> updates) {
        String header = SAVED_CONTEXT_HEADER;
        List<String> rows = new ArrayList<>();
        Set<HistoricalCall> observedCalls = new HashSet<>();
        int size = header.length();
        boolean omitted = false;
        for (int index = updates.size() - 1; index >= 0; index--) {
            AgentUpdate update = updates.get(index);
            String row;
            if (update.type().equals("user_message_chunk")) row = "User: " + update.text();
            else if (update.type().equals("agent_message_chunk")) row = "Assistant: " + update.text();
            else if (update.type().equals("tool_call") || update.type().equals("tool_call_update")) {
                if (!update.toolCallId().isEmpty() && !observedCalls.add(new HistoricalCall(update.generation(), update.turnId(), update.toolCallId()))) continue;
                row = "Historical Tool Event [" + update.status() + "]: " + update.text();
                if (!(update.payload().output() instanceof AgentUpdate.NullValue)) row += "\nObserved Output: " + AgentUpdate.json(update.payload().output());
                if (!update.status().equals("completed") && !update.status().equals("failed")) row += "\nFinal Effect Unknown";
            } else if (update.type().equals("prompt_error")) row = "Previous Turn Failed. Its Effects May Be Unknown";
            else if (update.type().equals("truncation")) { omitted = true; continue; }
            else continue;
            int remaining = 8100 - size - 1;
            if (remaining <= 0) { omitted = true; break; }
            if (row.length() > remaining) { row = row.substring(0, remaining); omitted = true; }
            rows.add(0, row);
            size += row.length() + 1;
        }
        return header + (omitted ? "Some Earlier Or Oversized Historical Content Was Omitted.\n" : "") + String.join("\n", rows);
    }

    public boolean attach(long expectedGeneration, AutoCloseable value) {
        Objects.requireNonNull(value, "connection");
        boolean accepted;
        synchronized (this) {
            accepted = connectionCurrent(expectedGeneration) && state == State.CONNECTING && connection == null;
            if (accepted) {
                Change change = beginChange();
                try {
                    connection = value;
                } finally {
                    finishChange(change);
                }
            }
        }
        if (!accepted) release(value);
        return accepted;
    }

    public void disconnected(long expectedGeneration, String reason) {
        detach(expectedGeneration, State.DISCONNECTED, reason);
    }

    void connectionLost(long expectedGeneration, String reason) {
        synchronized (this) {
            if (generation != expectedGeneration || state != State.READY) return;
            recordHistory(AgentUpdate.notice(expectedGeneration, reason));
        }
        disconnected(expectedGeneration, reason);
    }

    void connectionNotice(long expectedGeneration, String reason) {
        synchronized (this) {
            if (generation != expectedGeneration || state != State.READY) return;
            detail = bounded(reason);
            recordHistory(AgentUpdate.notice(expectedGeneration, detail));
        }
        publish();
    }

    public void fail(long expectedGeneration, String reason) { fail(expectedGeneration, reason, false); }

    public void fail(long expectedGeneration, String reason, boolean recovery) {
        detach(expectedGeneration, State.FAILED, reason, recovery);
    }

    private void detach(long expectedGeneration, State next, String reason) { detach(expectedGeneration, next, reason, false); }

    private void detach(long expectedGeneration, State next, String reason, boolean recovery) {
        synchronized (this) {
            if (state == State.CLOSED || generation != expectedGeneration) return;
        }
        cancelTransient();
        pruneTasks(MAX_TERMINAL_TASKS);
        AutoCloseable previous;
        synchronized (this) {
            if (state == State.CLOSED || generation != expectedGeneration) return;
            Change change = beginChange();
            try {
                finishStartup(TurnState.FAILED, reason);
                previous = connection;
                connection = null;
                protocol = null;
                connectionAuthority = null;
                state = next;
                continuationFailed = recovery;
                detail = bounded(reason);
                generation++;
                interruptTurn();
            } finally {
                finishChange(change);
            }
        }
        release(previous);
        publish();
    }

    private synchronized void requireOpen() {
        if (state == State.CLOSED || retiring) throw new IllegalStateException("Agent Session Is Closed");
    }

    private Change beginChange() {
        Change change;
        AuthorityFence transportFence = access.connectionFence();
        synchronized (transportFence) {
            boolean connected = connectionAuthority != null && connectionAuthority.current();
            change = new Change(connected, connected ? connectionAuthority : null);
        }
        if (provider != null) provider.releaseCatalog(id);
        return change;
    }

    private void finishChange(Change change) {
        synchronized (access.connectionFence()) {
            AgentAccess.Connection original = change.authority();
            if (change.connection() && original != null && original.current()
                    && (state == State.CONNECTING || state == State.READY)) connectionAuthority = original;
            updateConnectionGate();
        }
    }

    private void updateConnectionGate() {
        connectionGate = new ConnectionGate(generation, connectionAuthority, state == State.CONNECTING || state == State.READY);
    }

    private void publish() {
        synchronized (this) {
            if (publicationPending) return;
            publicationPending = true;
        }
        try {
            dispatch.accept(() -> {
                Snapshot value;
                List<Consumer<Snapshot>> copy;
                synchronized (this) {
                    publicationPending = false;
                    value = snapshot();
                    copy = List.copyOf(listeners);
                }
                try {
                    for (Consumer<Snapshot> listener : copy) {
                        synchronized (this) {
                            if (!listeners.contains(listener) || !snapshot().equals(value)) continue;
                        }
                        try { listener.accept(value); }
                        catch (RuntimeException ignored) { }
                    }
                } finally {
                    synchronized (this) {
                        if (state == State.CLOSED) listeners.clear();
                    }
                }
            });
        } catch (RuntimeException failure) {
            synchronized (this) {
                publicationPending = false;
            }
            throw failure;
        }
    }

    private void release(AutoCloseable value) {
        if (value == null) return;
        try {
            value.close();
        } catch (Exception failure) {
            synchronized (this) {
                detail = "Agent Cleanup Failed";
            }
        }
    }

    private static String bounded(String value) {
        if (value == null) return "";
        return value.length() <= 512 ? value : value.substring(0, 512);
    }

    private void cancelTransient() {
        AgentToolProvider current;
        synchronized (this) {
            if (state != State.READY || provider == null) return;
            current = provider;
        }
        try {
            AgentContext live = context();
            for (AgentTask task : current.tasks(live)) {
                if (!task.recoverable() && task.state() == AgentTask.State.RUNNING && task.cancellationSupported()) current.cancel(live, task.id());
            }
        } catch (RuntimeException unavailable) {
            synchronized (this) {
                detail = "Task Cleanup Requires Reconnection";
            }
        }
    }

    @Override
    public void close() {
        cancelTransient();
        pruneTasks(0);
        AutoCloseable previous;
        List<AutoCloseable> owned;
        synchronized (this) {
            if (state == State.CLOSED) return;
            Change change = beginChange();
            try {
                previous = connection;
                connection = null;
                protocol = null;
                connectionAuthority = null;
                generation++;
                interruptTurn();
                state = State.CLOSED;
                detail = "Closed";
                clearApprovals();
                activeTools = Set.of();
                residentTools = List.of();
                context = null;
                history.clear();
                residentHistory = List.of();
                residentTranscript = null;
                continuation = null;
                omittedHistory = null;
                historyWeight = 0;
                historyDirty = false;
                owned = List.copyOf(resources);
                resources.clear();
            } finally {
                finishChange(change);
            }
        }
        release(previous);
        for (AutoCloseable resource : owned) release(resource);
        publish();
    }

    private static final class Queued {
        private QueuedMessage view;
        private boolean dispatching;
        private AgentContext context;
        private boolean starting;
        private long turnId;
        private final long generation;
        private final AuthorityFence.Stamp authority;
        private final Settings settings;
        private final AgentProfile profile;
        private final AuthorityFence.VisibilityStamp visibility;
        private final Async<JsonObject> completion = Async.pending();

        private Queued(QueuedMessage view, AgentContext context, long generation, Settings settings, AgentProfile profile, AuthorityFence.VisibilityStamp visibility) {
            this.view = view;
            this.context = context;
            this.generation = generation;
            authority = context.authority();
            this.settings = settings;
            this.profile = profile;
            this.visibility = visibility;
        }
    }

    private static final class Output {
        private final AgentUpdate value;
        private AgentUpdate frozen;
        private final StringBuilder text;
        private long sequence;
        private int weight;
        private final AgentContext origin;
        private final AuthorityFence.VisibilityStamp historyAuthority;

        private Output(long sequence, AgentUpdate value) { this(sequence, value, null, null); }

        private Output(long sequence, AgentUpdate value, AgentContext origin, AuthorityFence.VisibilityStamp visibility) {
            this.origin = origin;
            historyAuthority = visibility;
            this.sequence = sequence;
            this.value = value;
            frozen = new AgentUpdate(sequence, value.generation(), value.type(), value.text(), value.toolCallId(), value.status(), value.truncated(), value.payload(), value.turnId(), value.elapsedMillis());
            text = new StringBuilder(value.text());
            weight = value.weight();
        }

        private boolean append(long nextSequence, AgentUpdate next) {
            if (!AgentUpdate.stream(value.type()) || value.truncated() || next.truncated()
                    || value.generation() != next.generation() || value.turnId() != next.turnId() || !value.type().equals(next.type())
                    || !value.toolCallId().equals(next.toolCallId()) || !value.status().equals(next.status())
                    || !value.payload().messageId().equals(next.payload().messageId()) || !value.payload().content().isEmpty() || !next.payload().content().isEmpty()
                    || text.length() + next.text().length() > AgentUpdate.MAX_TEXT) return false;
            frozen = null;
            text.append(next.text());
            weight += next.weight();
            sequence = nextSequence;
            return true;
        }

        private AgentUpdate freeze() {
            if (frozen == null) frozen = new AgentUpdate(sequence, value.generation(), value.type(), text.toString(), value.toolCallId(), value.status(), value.truncated(), value.payload(), value.turnId(), value.elapsedMillis()).redactedText();
            return frozen;
        }
    }
}
