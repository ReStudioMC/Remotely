package redxax.oxy.remotely.ssh;

import com.google.gson.JsonElement;
import redxax.oxy.remotely.ui.server.ServerIconProvider;
import redxax.oxy.remotely.ui.server.ServerScreenHost.ServerMetrics;
import restudio.rebase.backend.ExecutionStatus;
import restudio.rebase.backend.ServerExecutionActions;
import restudio.rebase.backend.ServerExecutionRequests;
import restudio.rebase.backend.feature.ExecutionControl;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.controller.ControllerAssociation;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerInvocationResult;
import restudio.rebase.controller.ControllerInvoke;
import restudio.rebase.controller.ControllerOwner;
import restudio.rebase.controller.ControllerReady;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerWorkspace;
import restudio.rebase.controller.ControllerWorkspaceKind;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.restudio.api.models.ServerModels.ServerStatus;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

public final class SshHostServers {
    public static final String STATUS = "controller.server-execution.status";
    public static final String HEALTH = "controller.server-execution.health";
    public static final String RESOURCES = "controller.server-execution.resources";
    private static final String APPEARANCE = "controller.server-execution.appearance";
    public static final String NATIVE_SCOPE = "controller.server-execution.scope";
    public static final String NATIVE_FIND = "controller.server-execution.find";
    public static final String SUBMIT = ServerExecutionActions.SUBMIT;

    private SshHostServers() { }

    public record Source(ControllerBinding binding, Supplier<ControllerCatalogue> known, Supplier<Async<ControllerCatalogue>> catalogue,
                         Function<ControllerCall<ControllerInvoke>, Async<ControllerInvocationResult>> invoke) { }

    public static boolean visible(ControllerWorkspace workspace) {
        return !workspace.removing() && "remotely".equals(workspace.product()) && workspace.kind() == ControllerWorkspaceKind.INSTANCE;
    }

    public static boolean sharingReady(ControllerWorkspace workspace) {
        return visible(workspace) && workspace.features().stream().anyMatch(feature -> "collaboration".equals(feature.id())
                && feature.owner() == ControllerOwner.SERVICE && feature.ready() == ControllerReady.READY);
    }

    public static boolean sharingMatches(ControllerAssociation association, Server registered) {
        return association.state() == ControllerAssociation.State.LINKED && association.kind() == ControllerAssociation.ResourceKind.SERVER
                && association.source() == ControllerAssociation.Source.SSH && association.source().name().equals(registered.kind())
                && association.resourceId().equals(registered.id()) && association.sourceId().equals(registered.sourceId())
                && association.ownerId().equals(registered.ownerId());
    }

    public static ClientServerView view(String host, String address, String type, ControllerWorkspace workspace) {
        String id = host + "/" + workspace.scope().workspaceId();
        ClientServerView view = new ClientServerView();
        view.identifier = id;
        view.uuid = id;
        view.name = workspace.name();
        view.nodeName = address;
        view.backendType = type;
        view.environment = new LinkedHashMap<>();
        return view;
    }

    public static ControllerCatalogue.Entry operation(ControllerCatalogue catalogue, String id) {
        return catalogue.operations().stream().filter(entry -> entry.ready() == ControllerReady.READY
                && entry.descriptor().capability().id().equals(id)).findFirst().orElse(null);
    }

    public static ControllerCall<ControllerInvoke> call(ControllerCatalogue catalogue, ControllerCatalogue.Entry entry, String id,
                                                         ControllerRequest request, JsonElement input) {
        return new ControllerCall<>(request, catalogue.binding(), entry.revision(), new ControllerInvoke(catalogue.stamp(), id, input));
    }

    @FunctionalInterface
    public interface Read {
        <Q, T> Async<T> read(String operation, Q input, Class<Q> request, Class<T> result);
    }

    public static final class Appearance {
        private Async<Void> resident;

        public synchronized Async<Void> load(Read read, ClientServerView view, BooleanSupplier current) {
            if (resident == null) {
                var input = new ServerExecutionRequests.AppearanceRead("");
                Async<Void> request = read.read(APPEARANCE, input, ServerExecutionRequests.AppearanceRead.class,
                        ServerExecutionRequests.Appearance.class).thenAccept(value -> {
                    if (!current.getAsBoolean()) throw new Async.Cancellation();
                    view.software = value.software();
                    view.loader = value.loader();
                    view.version = value.version();
                    synchronized (view) {
                        var environment = new LinkedHashMap<>(view.environment);
                        if (value.icon().isBlank()) environment.remove(ServerIconProvider.CONTROLLER_ICON);
                        else environment.put(ServerIconProvider.CONTROLLER_ICON, value.icon());
                        view.environment = environment;
                    }
                });
                resident = request;
                request.whenComplete((ignored, failure) -> {
                    if (failure != null) clear(request);
                });
                return observe(request);
            }
            return observe(resident);
        }

        private static Async<Void> observe(Async<Void> request) {
            Async<Void> observer = Async.pending();
            request.whenComplete((ignored, failure) -> observer.complete(null));
            return observer;
        }

        private synchronized void clear(Async<Void> expected) {
            if (resident == expected) resident = null;
        }
    }

    public static Async<ServerStatus> status(Read read) {
        return read.read(STATUS, new ServerExecutionRequests.Empty(), ServerExecutionRequests.Empty.class, ExecutionStatus.class).thenApply(value -> {
            ServerStatus status = new ServerStatus();
            status.currentState = value.state().name();
            return status;
        });
    }

    public static Async<ServerMetrics> metrics(Read read) {
        return read.read(RESOURCES, new ServerExecutionRequests.Empty(), ServerExecutionRequests.Empty.class, ServerExecutionRequests.Resources.class)
                .thenApply(result -> {
                    var usage = result.value();
                    return new ServerMetrics(usage.uptimeMs(), usage.cpuPercent(), usage.memoryBytes(), usage.memoryLimitBytes(), 0, 0);
                });
    }

    public static Async<Void> power(Read read, String scope, String find, String signal, TaskScheduler scheduler, BooleanSupplier current) {
        ExecutionControl.Action action = switch (signal == null ? "" : signal.toLowerCase(Locale.ROOT)) {
            case "start" -> ExecutionControl.Action.START;
            case "stop" -> ExecutionControl.Action.STOP;
            case "restart" -> ExecutionControl.Action.RESTART;
            case "kill" -> ExecutionControl.Action.KILL;
            default -> null;
        };
        return action == null ? Async.failed(new IllegalArgumentException("Server Lifecycle Action Is Invalid")) : control(read, scope, find, action, "", scheduler, current);
    }

    public static Async<Void> control(Read read, String scopeOperation, String findOperation, ExecutionControl.Action action, String command,
                                      TaskScheduler scheduler, BooleanSupplier current) {
        ExecutionControl.Attempt attempt = new ExecutionControl.Attempt() {
            @Override public void check() { if (!current.getAsBoolean()) throw new Async.Cancellation(); }
            @Override public Async<ExecutionControl.Scope> scope() {
                return read.read(scopeOperation, new ServerExecutionRequests.Empty(), ServerExecutionRequests.Empty.class, ServerExecutionRequests.Scope.class)
                        .thenApply(ServerExecutionRequests.Scope::value);
            }
            @Override public Async<ExecutionControl.Operation> submit(ExecutionControl.Request request) {
                return read.read(SUBMIT, ServerExecutionRequests.Request.from(request), ServerExecutionRequests.Request.class, ServerExecutionRequests.Operation.class)
                        .thenApply(ServerExecutionRequests.Operation::value);
            }
            @Override public Async<ExecutionControl.Operation> find(String id, String epoch) {
                return read.read(findOperation, new ServerExecutionRequests.Find(id, epoch), ServerExecutionRequests.Find.class, ServerExecutionRequests.Operation.class)
                        .thenApply(ServerExecutionRequests.Operation::value);
            }
        };
        return ServerExecutionActions.execute(attempt, action, command, () -> { }, scheduler).thenApply(ignored -> null);
    }
}
