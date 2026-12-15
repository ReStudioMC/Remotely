package redxax.oxy.remotely.servercontroller;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.capability.WorldMapCapabilities;
import restudio.rebase.collaboration.CapabilityCollaborationExecution;
import restudio.rebase.collaboration.CollaborationAccess;
import restudio.rebase.collaboration.CollaborationAccess.Descriptor;
import restudio.rebase.collaboration.CollaborationAccess.Grant;
import restudio.rebase.collaboration.CollaborationAccess.IssuerGate;
import restudio.rebase.collaboration.CollaborationAccess.Principal;
import restudio.rebase.collaboration.CollaborationAccess.ReadPartition;
import restudio.rebase.collaboration.CollaborationAccess.Request;
import restudio.rebase.collaboration.CollaborationAccess.Target;
import restudio.rebase.collaboration.CollaborationAccess.VerifiedAdmission;
import restudio.rebase.collaboration.CollaborationRetainedOperation.Job;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.jvm.ControllerCollaborationServices;
import restudio.rebase.collaboration.ServerCollaborationModels.Authorization;
import restudio.rebase.collaboration.ServerCollaborationModels.Scope;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.settings.MinecraftPropertySettings;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.TaskScheduler.ScheduledTask;
import restudio.rescreen.util.JsonTreeParser;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class PlayerAccess implements ControllerCollaborationServices.LocalAccess {
    private static final String PLAYERS = "players.list";
    private static final Set<String> GENERAL = Set.of("server.state", PLAYERS, "terminal.view", "terminal.sendCommand",
            "file.list", "file.read", "file.write", "file.create", "file.delete", "file.move", MinecraftPropertySettings.READ, MinecraftPropertySettings.SAVE);
    private static final Instant CONNECTION_DEADLINE = Instant.parse("9999-12-31T23:59:59Z");
    private static final Duration LEASE_RENEWAL = Duration.ofSeconds(10);
    private static final int MAX_SESSIONS = 64;
    private static final int MAX_CALLS = 4;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Clock clock;
    private final TaskScheduler scheduler;
    private final Executor worker;
    private final BooleanSupplier hosting;
    private final IssuerGate gate;
    private final Supplier<ControllerBinding> workspace;
    private CapabilityCollaborationExecution execution;
    private PluginServices services;
    private volatile boolean retired;

    PlayerAccess(Supplier<ControllerBinding> workspace, Clock clock, TaskScheduler scheduler, Executor worker, BooleanSupplier hosting) {
        this.clock = clock;
        this.scheduler = scheduler;
        this.worker = worker;
        this.hosting = hosting;
        this.workspace = workspace;
        ControllerBinding binding = workspace.get();
        var issuer = new CollaborationAccess.Issuer(CollaborationAccess.Kind.LOCAL, binding.scope().serviceId(), binding.scope().epoch());
        gate = new IssuerGate(issuer, (credential, resource, sessionId) -> {
            Session session = sessions.get(sessionId);
            return session != null && session.id.equals(credential) && session.target.equals(resource) && session.connected()
                    ? session.grant.stamp().principal() : null;
        }, (principal, resource, sessionId) -> {
            Session session = sessions.get(sessionId);
            return session != null && session.target.equals(resource) && principal.equals(session.grant.stamp().principal()) && session.connected()
                    ? session.grant : null;
        });
    }

    void install(CapabilityCollaborationExecution execution, PluginServices services) {
        this.execution = execution;
        this.services = services;
    }

    private Map<String, Descriptor> descriptors() {
        Map<String, Descriptor> routes = new HashMap<>();
        execution.capabilityGrants().forEach((action, grants) -> {
            boolean world = WorldMapCapabilities.byId().containsKey(action);
            if (world || resource(action) || GENERAL.contains(action)) routes.put(action, gate.descriptor(action, grants, world || resource(action)));
        });
        for (String action : PlayerControllerSession.RESOURCE_READ) declareResource(routes, action);
        for (String action : PlayerControllerSession.RESOURCE_INSTALL) declareResource(routes, action);
        return Map.copyOf(routes);
    }

    private void declareResource(Map<String, Descriptor> routes, String action) {
        routes.computeIfAbsent(action, key -> gate.descriptor(key, Set.copyOf(CollaborationAccess.permissions(key)), true));
    }

    private static boolean resource(String action) {
        return PlayerControllerSession.RESOURCE_READ.contains(action) || PlayerControllerSession.RESOURCE_INSTALL.contains(action);
    }

    synchronized PlayerControllerSession open(UUID player, BooleanSupplier connection, List<PlayerControllerSession.Scope> requested) {
        Objects.requireNonNull(player);
        Objects.requireNonNull(connection);
        if (retired || !hosting.getAsBoolean() || !connection.getAsBoolean()) throw ended();
        if (requested.isEmpty() || requested.size() > 64) throw new SecurityException("No RemotelyLink Access Is Granted");
        List<Scope> scopes = requested.stream().map(scope -> new Scope(scope.root(), scope.recursive(), scope.actions())).toList();
        Map<String, Descriptor> descriptors = descriptors();
        ControllerBinding binding = workspace.get();
        Target target = new Target(binding.authorityResourceId(), binding.scope().revision());
        String revision = binding.scope().revision();
        Set<String> actions = new HashSet<>();
        Set<String> grants = new HashSet<>();
        for (Scope scope : scopes) for (String action : scope.actions()) {
            Descriptor descriptor = descriptors.get(action);
            if (descriptor == null || !action.startsWith("file.") && !scope.root().equals("/")
                    || descriptor.controller() && !scope.recursive()) throw new IllegalArgumentException("Invalid RemotelyLink Player Access Scope");
            actions.add(action);
            grants.addAll(descriptor.permissions());
        }
        if (sessions.size() >= MAX_SESSIONS) throw new IllegalStateException("Too Many Players Are Using RemotelyLink");
        String id = UUID.randomUUID().toString();
        var stamp = new CollaborationAccess.Stamp(gate.issuer(), new Principal(player.toString()), target, id, revision);
        List<CollaborationAccess.Scope> limits = scopes.stream()
                .map(scope -> new CollaborationAccess.Scope(scope.root(), scope.recursive(), Set.copyOf(scope.actions()))).toList();
        Grant grant = new Grant(stamp, grants, limits, false, false, CONNECTION_DEADLINE, CONNECTION_DEADLINE);
        Authorization authorization = new Authorization(id, player.toString(), target.id(), target.generation(), revision, List.copyOf(grants), scopes,
                false, CONNECTION_DEADLINE.toString(), CONNECTION_DEADLINE.toString());
        Session session = new Session(id, authorization, grant, connection, Set.copyOf(actions), binding, target, descriptors);
        sessions.put(id, session);
        try {
            session.verified = gate.admit(id, target, id, clock.instant());
            session.partition = ReadPartition.admitted(gate, session.verified, clock.instant(), false, revision);
            execution.messageLimit(authorization, CollaborationWire.MAX_PAYLOAD_BYTES);
            return session;
        } catch (RuntimeException failure) {
            sessions.remove(id, session);
            throw failure;
        }
    }

    private Session session(Authorization authorization) {
        Session session = sessions.get(authorization.sessionId());
        return session != null && session.authorization == authorization ? session : null;
    }

    @Override public boolean owns(Authorization authorization) { return session(authorization) != null; }

    boolean owns(ExecutionAdmission.Stamp stamp) {
        Session session = sessions.get(stamp.sessionId());
        return session != null && session.id.equals(stamp.authorityId()) && session.authorization.participantId().equals(stamp.principalId());
    }

    void require(Authorization authorization) {
        Session session = session(authorization);
        if (session == null) throw ended();
        session.requireCurrent();
    }

    @Override public boolean permits(Authorization authorization, String action, Set<String> grants) {
        Session session = session(authorization);
        Descriptor descriptor = session == null ? null : session.descriptors.get(action);
        return descriptor != null && (descriptor.controller() || PLAYERS.equals(action)) && descriptor.permissions().equals(grants)
                && session.available(action) && session.permits(descriptor, session.request(descriptor, "/", ""));
    }

    @Override public ReadPartition partition(Authorization authorization, ExecutionAdmission admission) {
        admission.check();
        Session session = session(authorization);
        if (session == null || !session.id.equals(admission.stamp().authorityId())) throw ended();
        session.requireCurrent();
        return session.partition;
    }

    Async<Void> retire() {
        List<Session> closing;
        synchronized (this) {
            retired = true;
            closing = List.copyOf(sessions.values());
        }
        return Async.allOf(closing.stream().map(Session::shutdown).toArray(Async<?>[]::new));
    }

    private static SecurityException ended() { return new SecurityException("RemotelyLink Player Access Has Ended"); }

    private static void closeConsole(AutoCloseable console) {
        if (console == null) return;
        try { console.close(); }
        catch (Exception ignored) { }
    }

    private static void conditionalWrite(JsonObject arguments) {
        if (CollaborationWire.string(arguments, "expectedIdentity").isBlank()
                || arguments.has("offset") && !"0".equals(CollaborationWire.string(arguments, "offset"))
                || arguments.has("finalChunk") && !CollaborationWire.bool(arguments, "finalChunk")
                || arguments.has("directory") && CollaborationWire.bool(arguments, "directory")) {
            throw new IllegalArgumentException("Saving Requires One Complete File And Its Original Version");
        }
    }

    private final class Session implements PlayerControllerSession {
        private final String id;
        private final Authorization authorization;
        private final Grant grant;
        private final BooleanSupplier connection;
        private final Set<String> actions;
        private final ControllerBinding binding;
        private final Target target;
        private final Map<String, Descriptor> descriptors;
        private final Set<Call> pending = new HashSet<>();
        private volatile VerifiedAdmission verified;
        private volatile ReadPartition partition;
        private volatile boolean closed;
        private AutoCloseable console;
        private Async<Void> closing;

        private record Call(Async<JsonObject> response, Async<Void> settled) {
            Call() { this(Async.pending(), Async.pending()); }
        }

        Session(String id, Authorization authorization, Grant grant, BooleanSupplier connection, Set<String> actions,
                ControllerBinding binding, Target target, Map<String, Descriptor> descriptors) {
            this.id = id;
            this.authorization = authorization;
            this.grant = grant;
            this.connection = connection;
            this.actions = actions;
            this.binding = binding;
            this.target = target;
            this.descriptors = descriptors;
        }

        private boolean connected() { return !closed && !retired && hosting.getAsBoolean() && connection.getAsBoolean() && binding.equals(workspace.get()); }

        private Request request(Descriptor descriptor, String path, String destination) {
            return new Request(descriptor.action(), target.id(), path, destination, "server", descriptor.controller());
        }

        @Override public Access access() {
            requireCurrent();
            var stamp = grant.stamp();
            var association = binding.association();
            Set<String> available = new HashSet<>();
            List<PlayerControllerSession.Scope> scopes = grant.scopes().stream().map(scope -> {
                scope.actions().stream().filter(this::available).forEach(available::add);
                return new PlayerControllerSession.Scope(scope.root(), scope.recursive(), List.copyOf(scope.actions()));
            }).toList();
            return new Access(stamp.principal().id(), stamp.target().id(), stamp.target().generation(), stamp.sessionId(), stamp.revision(),
                    stamp.issuer().id(), stamp.issuer().epoch(), grant.leaseExpiresAt(), grant.expiresAt(), grant.permissions(), scopes, available,
                    association.sourceId(), association.ownerId());
        }

        @Override public boolean active() { return gate.current(verified, clock.instant()); }

        private void requireCurrent() { if (!active()) throw ended(); }

        private boolean available(String action) {
            if (!active() || !actions.contains(action)) return false;
            CapabilityDescriptor capability = execution.capabilities().get(action);
            return capability != null && capability.available();
        }

        private boolean permits(Descriptor descriptor, Request request) {
            return gate.evaluate(verified, descriptor, request, clock.instant()) == CollaborationAccess.Decision.ALLOW;
        }

        @Override public CompletableFuture<String> request(String action, String path, String arguments) {
            try {
                JsonObject input = JsonTreeParser.parseStrict(arguments).getAsJsonObject();
                return JvmAsyncBridge.toFuture(invoke(action, path, input).thenApply(JsonTreeParser::write));
            } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
        }

        private Async<JsonObject> invoke(String action, String path, JsonObject input) {
            if (resource(action)) {
                if (!"/".equals(path)) throw new IllegalArgumentException("Resource Request Requires The Server Scope");
                return dispatch(action, path, input);
            }
            if (PLAYERS.equals(action) && "/".equals(path) && input.keySet().equals(Set.of("controller"))) return dispatch(action, path, input);
            if (!GENERAL.contains(action)) throw new IllegalArgumentException("RemotelyLink Action Is Unavailable");
            if (input.has("controllerInvoke") || input.has("controllerCatalogue") || input.has("controller") || input.has("roster")) {
                throw new IllegalArgumentException("Invalid RemotelyLink Player Request");
            }
            if (action.equals("file.write")) conditionalWrite(input);
            return dispatch(action, path, input);
        }

        @Override public CompletableFuture<String> world(String operation, String arguments) {
            try {
                JsonElement input = JsonTreeParser.parseStrict(arguments);
                if (!WorldMapCapabilities.byId().containsKey(operation)) throw new IllegalArgumentException("RemotelyLink Operation Is Unavailable");
                return JvmAsyncBridge.toFuture(dispatch(operation, "/", services.playerInvocation(binding, operation, input))
                        .thenApply(PluginServices::playerResult).thenApply(JsonTreeParser::write));
            } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
        }

        private Async<JsonObject> dispatch(String action, String path, JsonObject input) {
            Descriptor descriptor = descriptors.get(action);
            if (descriptor == null) throw new UnsupportedOperationException("RemotelyLink Action Is Unavailable");
            String destination = action.equals("file.move") ? CollaborationWire.string(input, "to") : "";
            Request request = request(descriptor, path, destination);
            Call call = new Call();
            synchronized (this) {
                if (!available(action) || !permits(descriptor, request)) {
                    throw new SecurityException("The RemotelyLink Action Is Outside Your Scope");
                }
                if (pending.size() >= MAX_CALLS) throw new IllegalStateException("RemotelyLink Is Busy");
                pending.add(call);
            }
            try { worker.execute(() -> run(call, descriptor, request, input)); }
            catch (RuntimeException failure) { finish(call, null, failure, null); }
            return call.response();
        }

        private void run(Call call, Descriptor descriptor, Request request, JsonObject input) {
            ExecutionAdmission admission = null;
            try {
                if (call.response().isCancelled()) { finish(call, null, null, null); return; }
                requireCurrent();
                String action = descriptor.action();
                CollaborationWire.Message message = CollaborationWire.request(UUID.randomUUID().toString(), id, authorization.generation(),
                        action, target.id(), request.path(), input);
                long started = clock.millis();
                var stamp = new ExecutionAdmission.Stamp(id, authorization.participantId(), target.id(), id, authorization.generation(),
                        authorization.revision(), message.requestId(), CollaborationWire.requestIdentity(message), action,
                        Instant.ofEpochMilli(started + ExecutionAdmission.MAX_LEASE_MILLIS).toString());
                Runnable current = () -> {
                    if (call.response().isCancelled() || !permits(descriptor, request)) throw ended();
                };
                Job job = Job.CONTENT_INSTALL.action().equals(action) ? execution.retainedJob(action, input) : null;
                if (job != null) {
                    var lease = ExecutionAdmission.renewable(stamp, clock, current, started + job.lifetime().toMillis());
                    admission = lease.admission();
                    runInstall(call, lease, input, job);
                    return;
                }
                admission = new ExecutionAdmission(stamp, clock, current);
                Async<JsonObject> running = execution.invoke(authorization, admission, action, request.path(), input);
                call.response().onCancel(running::cancel);
                ExecutionAdmission issued = admission;
                running.whenComplete((value, failure) -> finish(call, value, failure, issued));
            } catch (RuntimeException failure) { finish(call, null, failure, admission); }
        }

        private void runInstall(Call call, ExecutionAdmission.Lease lease, JsonObject input, Job job) {
            ExecutionAdmission admission = lease.admission();
            Async<JsonObject> response = Async.pending();
            ScheduledTask renewal = scheduler.scheduleAtFixedRate(() -> {
                if (response.isDone()) return;
                try {
                    long expires = Math.min(admission.totalDeadlineMillis(), clock.millis() + ExecutionAdmission.MAX_LEASE_MILLIS);
                    ExecutionAdmission.Stamp current = admission.stamp();
                    if (expires <= clock.millis()) throw ended();
                    if (expires > Instant.parse(current.expiresAt()).toEpochMilli()) {
                        var next = new ExecutionAdmission.Stamp(current.authorityId(), current.principalId(), current.serverId(), current.sessionId(),
                                current.generation(), current.revision(), current.requestId(), current.requestIdentity(), current.action(), Instant.ofEpochMilli(expires).toString());
                        lease.renewal().renew(current, next);
                    }
                } catch (RuntimeException failure) { response.fail(failure); }
            }, LEASE_RENEWAL, LEASE_RENEWAL);
            response.whenComplete((value, failure) -> {
                renewal.cancel();
                finish(call, value, failure, admission);
            });
            call.response().onCancel(response::cancel);
            try {
                execution.invokeRetained(job, authorization, admission, input).whenComplete((operation, failure) -> {
                    if (failure != null) response.fail(failure);
                    else operation.settled().whenComplete((value, terminal) -> {
                        if (terminal == null) response.complete(value);
                        else response.fail(terminal);
                    });
                });
            } catch (RuntimeException failure) { response.fail(failure); }
        }

        private void finish(Call call, JsonObject value, Throwable failure, ExecutionAdmission admission) {
            Async<Void> revoked = admission == null ? Async.completed(null) : admission.revoke();
            revoked.whenComplete((ignored, settlement) -> {
                synchronized (this) { pending.remove(call); }
                if (settlement == null) call.settled().complete(null);
                else call.settled().fail(settlement);
                if (settlement != null) call.response().fail(settlement);
                else if (failure != null) call.response().fail(failure);
                else if (!active()) call.response().fail(ended());
                else call.response().complete(value);
            });
        }

        @Override public synchronized AutoCloseable observeConsole(Consumer<String> output, Consumer<Throwable> failure) {
            Objects.requireNonNull(output);
            Objects.requireNonNull(failure);
            Descriptor descriptor = descriptors.get("terminal.view");
            if (!available("terminal.view") || !permits(descriptor, request(descriptor, "/", ""))) {
                throw new SecurityException("Player Console Access Is Unavailable");
            }
            if (console != null) throw new IllegalStateException("Player Console Is Already Open");
            AutoCloseable observed = execution.subscribe(authorization, update -> {
                requireCurrent();
                output.accept(update.get("output").getAsString());
            }, failure);
            console = observed;
            return () -> {
                synchronized (this) { if (console == observed) console = null; }
                closeConsole(observed);
            };
        }

        @Override public void close() { shutdown(); }

        private Async<Void> shutdown() {
            List<Call> calls;
            AutoCloseable previous;
            Async<Void> stopped;
            synchronized (this) {
                if (closing != null) return closing;
                closed = true;
                stopped = closing = Async.pending();
                calls = new ArrayList<>(pending);
                previous = console;
                console = null;
            }
            closeConsole(previous);
            for (Call call : calls) call.response().cancel();
            Async.allOf(calls.stream().map(Call::settled).toArray(Async<?>[]::new))
                    .thenCompose(ignored -> execution.revoke(authorization)).whenComplete((ignored, failure) -> {
                        execution.invalidate(authorization);
                        sessions.remove(id, this);
                        if (failure == null) stopped.complete(null);
                        else stopped.fail(failure);
                    });
            return stopped;
        }
    }
}
