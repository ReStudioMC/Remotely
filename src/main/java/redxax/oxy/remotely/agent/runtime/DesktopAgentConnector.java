package redxax.oxy.remotely.agent.runtime;

import com.google.gson.JsonObject;
import com.google.gson.Gson;
import redxax.oxy.remotely.agent.AgentThreadStore;
import redxax.oxy.remotely.agent.AgentAccess;
import redxax.oxy.remotely.agent.AgentProfile;
import redxax.oxy.remotely.agent.AgentService;
import redxax.oxy.remotely.agent.AgentSession;
import redxax.oxy.remotely.agent.catalog.AgentDirectory;
import redxax.oxy.remotely.agent.catalog.AgentLaunch;
import redxax.oxy.remotely.agent.transport.AcpAgentTransport;
import redxax.oxy.remotely.agent.transport.AgentMcpEndpoint;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import redxax.oxy.remotely.agent.transport.SessionMcpBridge;
import redxax.oxy.remotely.host.DesktopAgentHost;
import restudio.rebase.agent.AgentAvailability;
import restudio.rebase.agent.AuthorityFence;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class DesktopAgentConnector implements AgentService.Connector, AutoCloseable {
    private final TaskScheduler scheduler;
    private final Path relayDirectory;
    private final Function<AgentProfile, Async<AgentLaunch>> resolve;
    private final Supplier<AgentAccess.Identity> identities;
    private final Function<AgentProfile, List<AgentDirectory.Candidate>> sources;
    private final Function<AgentProfile, Async<Void>> discovery;
    private final DesktopAgentWorkspace workspaces;
    private final Map<Key, Async<AgentProcessPool>> pools = new LinkedHashMap<>();
    private final List<AgentProcessPool> draining = new ArrayList<>();
    private volatile boolean closed;
    private long sequence;

    private record Key(String thread, long generation, AgentLaunch launch, String user, AuthorityFence fence, long epoch,
                       List<AgentDirectory.Candidate> sources, long isolated) {
        private Key { sources = List.copyOf(sources); }
    }

    public DesktopAgentConnector(TaskScheduler scheduler, Path relayDirectory, Function<AgentProfile, Async<AgentLaunch>> resolve) {
        this(scheduler, relayDirectory, resolve, null, profile -> List.of());
    }

    public DesktopAgentConnector(TaskScheduler scheduler, Path relayDirectory, Function<AgentProfile, Async<AgentLaunch>> resolve,
                                 Supplier<AgentAccess.Identity> identities, Function<AgentProfile, List<AgentDirectory.Candidate>> sources) {
        this(scheduler, relayDirectory, resolve, identities, sources, profile -> Async.completed(null));
    }

    public DesktopAgentConnector(TaskScheduler scheduler, Path relayDirectory, Function<AgentProfile, Async<AgentLaunch>> resolve,
                                 Supplier<AgentAccess.Identity> identities, Function<AgentProfile, List<AgentDirectory.Candidate>> sources,
                                 Function<AgentProfile, Async<Void>> discovery) {
        this(scheduler, relayDirectory, resolve, identities, sources, discovery, null);
    }

    public DesktopAgentConnector(TaskScheduler scheduler, Path relayDirectory, Function<AgentProfile, Async<AgentLaunch>> resolve,
                                 Supplier<AgentAccess.Identity> identities, Function<AgentProfile, List<AgentDirectory.Candidate>> sources,
                                 Function<AgentProfile, Async<Void>> discovery, DesktopAgentWorkspace workspaces) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.relayDirectory = Objects.requireNonNull(relayDirectory, "relayDirectory");
        this.resolve = Objects.requireNonNull(resolve, "resolve");
        this.identities = identities;
        this.sources = Objects.requireNonNull(sources, "sources");
        this.discovery = Objects.requireNonNull(discovery, "discovery");
        this.workspaces = workspaces;
    }

    @Override public AgentAvailability availability(AgentProfile profile) {
        return !closed && profile.launch().configured() ? AgentAvailability.ready()
                : AgentAvailability.unavailable("Choose An Installed ACP Agent Or Install An Adapter, Then Save A Working Directory");
    }

    @Override public boolean initialTarget(AgentSession session, String serverId) {
        return workspaces == null || workspaces.initialTarget(session, serverId);
    }

    @Override public Async<AgentTransport> prepare(AgentSession session) {
        AgentSession.Snapshot captured = session.snapshot();
        return prepare(session, captured.profile(), captured.generation(), () -> session.connectionCurrent(captured.generation()));
    }

    @Override public Async<AgentTransport> prepare(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current) {
        return prepare(session, profile, generation, current, failure -> session.disconnected(generation, detail(failure)));
    }

    @Override public Async<AgentTransport> prepare(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current, Consumer<Throwable> onClosed) {
        try {
            if (!current.getAsBoolean() || !session.connectionCurrent(generation)) return Async.failed(new AgentTransport.Stale());
            return Objects.requireNonNull(discovery.apply(profile), "discovery request")
                    .thenCompose(ignored -> prepareDiscovered(session, profile, generation, current, onClosed));
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Async<AgentTransport> prepareDiscovered(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current, Consumer<Throwable> onClosed) {
        try {
            Objects.requireNonNull(profile, "profile");
            Objects.requireNonNull(current, "current");
            if (!current.getAsBoolean() || !session.connectionCurrent(generation)) return Async.failed(new AgentTransport.Stale());
            AgentAccess.Connection authority = Objects.requireNonNull(session.connectionIdentity(), "connectionIdentity");
            AgentAccess.Identity identity = identities == null ? null : identities.get();
            List<AgentDirectory.Candidate> evidence = sources.apply(profile);
            boolean reusable = identity != null && !evidence.isEmpty();
            long isolated;
            synchronized (this) { isolated = reusable ? 0 : ++sequence; }
            String thread = session.snapshot().id();
            Key key = new Key(thread, generation, profile.launch(), identity == null ? "" : identity.userId(), authority.fence(), authority.epoch(), evidence, isolated);
            Async<DesktopAgentWorkspace.View> workspace = workspaces == null
                    ? Async.completed(new DesktopAgentWorkspace.View(profile.launch().directory(), "", "", true)) : workspaces.prepare(session, profile, current);
            return workspace.thenCompose(view -> pool(key, profile, authority, reusable, current).thenApply(pool -> {
                if (!current.getAsBoolean() || !session.connectionCurrent(generation) || !evidence.equals(sources.apply(profile))) throw new AgentTransport.Stale();
                return transport(session, profile, generation, current, new PooledHost(key, profile, authority, reusable, pool, current),
                        scope(thread, session.journalOwner(), profile, evidence, view.directory()), view.directory(), onClosed);
            }));
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Async<AgentProcessPool> pool(Key key, AgentProfile profile, AgentAccess.Connection authority, boolean reusable, BooleanSupplier current) {
        if (!authority.current() || closed || !current.getAsBoolean()) return Async.failed(new AgentTransport.Stale());
        Async<AgentProcessPool> pending;
        List<Async<AgentProcessPool>> retired = new ArrayList<>();
        AgentProcessPool exhausted = null;
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return Async.failed(new AgentTransport.Stale());
            Async<AgentProcessPool> existing = reusable ? pools.get(key) : null;
            if (existing != null && (!existing.isDone() || existing.failure() == null && existing.value().accepting())) return existing;
            if (existing != null && existing.isDone() && existing.failure() == null && existing.value().current()) {
                exhausted = existing.value();
                draining.add(exhausted);
                pools.remove(key);
            }
            draining.removeIf(value -> !value.current());
            pools.entrySet().removeIf(entry -> {
                Key previous = entry.getKey();
                boolean obsolete = !previous.user().equals(key.user()) || previous.fence() != key.fence() || previous.epoch() != key.epoch()
                        || previous.thread().equals(key.thread()) && !previous.equals(key)
                        || entry.getValue().isDone() && (entry.getValue().failure() != null || !entry.getValue().value().current())
                        || previous.launch().equals(key.launch()) && !previous.sources().equals(key.sources());
                if (obsolete || entry.getValue() == existing) { retired.add(entry.getValue()); return true; }
                return false;
            });
            pending = pools.size() >= 32 ? Async.failed(new IllegalStateException("Agent Process Capacity Is Reached")) : Async.pending();
            if (!pending.isDone()) pools.put(key, pending);
        }
        if (exhausted != null) exhausted.drain();
        retired.forEach(value -> value.whenComplete((pool, failure) -> { if (pool != null) pool.close(); }));
        if (pending.isDone()) return pending;
        try {
            resolve.apply(profile).whenComplete((validated, failure) -> {
                if (failure != null) { pending.fail(failure); return; }
                try {
                    if (closed || !authority.current() || !current.getAsBoolean() || !key.launch().equals(validated) || !key.sources().equals(sources.apply(profile))) throw new AgentTransport.Stale();
                    AgentProcessPool created = new AgentProcessPool(host(validated), authority);
                    if (!pending.complete(created)) created.close();
                    if (closed) created.close();
                } catch (RuntimeException rejected) { pending.fail(rejected); }
            });
        } catch (RuntimeException failure) { pending.fail(failure); }
        return pending;
    }

    private DesktopAgentHost host(AgentLaunch launch) {
        DesktopAgentHost.Command command = new DesktopAgentHost.Command(launch.argv(), Path.of(launch.directory()), launch.environment());
        String executable = System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java";
        Path java = Path.of(System.getProperty("java.home"), "bin", executable).toAbsolutePath();
        return new DesktopAgentHost(command, relayDirectory, java, System.getProperty("java.class.path", ""));
    }

    @Override public AgentTransport create(AgentSession session) {
        throw new IllegalStateException("Desktop Agent Connections Require Asynchronous Command Validation");
    }

    private AgentTransport transport(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current, AgentTransport.Host host, String scope, String directory, Consumer<Throwable> onClosed) {
        AgentLaunch launch = profile.launch();
        return new AcpAgentTransport(host, scheduler, new SessionMcpBridge(session), current,
                directory, launch.allowDraft(), profile.integrations(), update -> session.update(generation, update),
                onClosed, scope);
    }

    private static String scope(String thread, AgentThreadStore.Owner owner, AgentProfile profile, List<AgentDirectory.Candidate> sources, String directory) {
        if (owner == null || sources.isEmpty() || sources.stream().anyMatch(value -> !value.facts().containsKey("Command Stamp"))) return "";
        Gson gson = new Gson();
        JsonObject value = new JsonObject();
        value.addProperty("transport", "thread-process-2");
        value.addProperty("thread", thread);
        value.addProperty("user", owner.userId());
        value.addProperty("realm", owner.realm());
        value.addProperty("profile", profile.id());
        value.addProperty("agent", profile.agentId());
        value.add("argv", gson.toJsonTree(profile.launch().argv()));
        value.addProperty("cwd", directory);
        value.addProperty("draft", profile.launch().allowDraft());
        value.add("environment", gson.toJsonTree(new TreeMap<>(profile.launch().environment())));
        value.add("integrations", gson.toJsonTree(profile.integrations()));
        List<Map<String, String>> identities = sources.stream().map(candidate -> {
            Map<String, String> identity = new TreeMap<>();
            identity.put("provider", candidate.key().providerId());
            identity.put("candidate", candidate.key().id());
            for (String name : List.of("Command Stamp", "Receipt Stamp", "Payload Hash", "Installation")) {
                if (candidate.facts().containsKey(name)) identity.put(name, candidate.facts().get(name));
            }
            return identity;
        }).sorted((left, right) -> left.toString().compareTo(right.toString())).toList();
        value.add("sources", gson.toJsonTree(identities));
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toString().getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException unavailable) { throw new IllegalStateException("Agent Conversation Identity Is Unavailable", unavailable); }
    }

    private static String detail(Throwable failure) {
        String message = failure == null ? "" : Objects.requireNonNullElse(failure.getMessage(), "");
        return message.isBlank() ? "Agent Connection Closed" : message;
    }

    @Override public void close() {
        List<Async<AgentProcessPool>> retired;
        synchronized (this) {
            if (closed) return;
            closed = true;
            retired = new ArrayList<>(pools.values());
            draining.forEach(value -> retired.add(Async.completed(value)));
            draining.clear();
            pools.clear();
        }
        retired.forEach(value -> value.whenComplete((pool, failure) -> { if (pool != null) pool.close(); }));
    }

    private final class PooledHost implements AgentTransport.Host {
        private final Key key;
        private final AgentProfile profile;
        private final AgentAccess.Connection authority;
        private final boolean reusable;
        private final BooleanSupplier current;
        private AgentProcessPool resident;
        private volatile boolean restart;

        private PooledHost(Key key, AgentProfile profile, AgentAccess.Connection authority, boolean reusable, AgentProcessPool resident, BooleanSupplier current) {
            this.key = key;
            this.profile = profile;
            this.authority = authority;
            this.reusable = reusable;
            this.resident = resident;
            this.current = current;
        }
        @Override public boolean terminalAuthentication() { return resident.lease(current).terminalAuthentication(); }
        @Override public Async<AgentTransport.Login> login(AgentTransport.TerminalAuth method, AgentTransport.Admission admission) {
            return resident.lease(current).login(method, admission).thenApply(login -> {
                login.completion().whenComplete((code, failure) -> { if (failure == null && code != null && code == 0) restart = true; });
                return login;
            });
        }
        @Override public Async<AgentTransport.Duplex> open() { return Async.failed(new AgentTransport.Stale()); }
        @Override public Async<AgentTransport.Duplex> open(AgentTransport.Admission admission) {
            if (!current.getAsBoolean() || admission == null || !admission.current() || !key.sources().equals(sources.apply(profile))) return Async.failed(new AgentTransport.Stale());
            if (!restart && resident.current()) return resident.lease(current).open(admission);
            restart = false;
            resident.close();
            return pool(key, profile, authority, reusable, current).thenCompose(replacement -> {
                resident = replacement;
                return replacement.lease(current).open(admission);
            });
        }
        @Override public Async<AgentTransport.Relay> relay(AgentMcpEndpoint endpoint) { return resident.lease(current).relay(endpoint); }
    }
}
