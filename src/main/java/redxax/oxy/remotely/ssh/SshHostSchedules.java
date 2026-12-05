package redxax.oxy.remotely.ssh;

import redxax.oxy.remotely.ssh.SshHostServers.Source;
import restudio.rebase.backend.feature.AsyncServerScheduleFeature;
import restudio.rebase.collaboration.CollaborationControllerCodecs;
import restudio.rebase.collaboration.CollaborationControllerRoutes;
import restudio.rebase.collaboration.CollaborationControllerRoutes.Route;
import restudio.rebase.collaboration.CollaborationControllerWire;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.controller.ControllerOperations;
import restudio.rebase.controller.ControllerRejected;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.controller.ControllerScope;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.schedule.ControllerScheduleClient;
import restudio.rebase.schedule.ControllerScheduleModels.RunReceipt;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.util.List;
import java.util.function.Supplier;

public final class SshHostSchedules implements ControllerTransport {
    private static final String FEATURE = "schedules";
    private static final String OPERATION = "controller.schedules.";
    private static final ControllerCodecs CODECS = CollaborationControllerCodecs.create();
    private static final CollaborationControllerWire WIRE = new CollaborationControllerWire(CODECS);
    private static final List<String> OPERATIONS = List.of("snapshot", "create", "update", "delete", "run");
    private final Supplier<Source> selected;
    private final ControllerOperations.Reader receipts;
    private final TaskScheduler scheduler;

    private SshHostSchedules(Supplier<Source> selected, ControllerOperations.Reader receipts, TaskScheduler scheduler) {
        this.selected = selected;
        this.receipts = receipts;
        this.scheduler = scheduler;
    }

    public static AsyncServerScheduleFeature create(Supplier<Source> selected, ControllerOperations.Reader receipts, TaskScheduler scheduler) {
        Source source = selected.get();
        ControllerCatalogue catalogue = source == null ? null : source.known().get();
        if (catalogue == null || !source.binding().equals(catalogue.binding())
                || OPERATIONS.stream().anyMatch(path -> SshHostServers.operation(catalogue, OPERATION + path) == null)
                || SshHostServers.operation(catalogue, "controller.jobs.read") == null) return null;
        String revision = SshHostServers.operation(catalogue, OPERATION + "snapshot").revision();
        var transport = new SshHostSchedules(selected, receipts, scheduler);
        return new ControllerScheduleClient(transport, () -> transport.binding(source.binding()), () -> transport.revision(revision),
                accepted -> transport.settle(accepted.scope(), accepted.id(), "schedule.run", accepted));
    }

    private ControllerBinding binding(ControllerBinding fallback) {
        Source source = selected.get();
        return source == null ? fallback : source.binding();
    }

    private String revision(String fallback) {
        Source source = selected.get();
        ControllerCatalogue catalogue = source == null ? null : source.known().get();
        var snapshot = catalogue == null ? null : SshHostServers.operation(catalogue, OPERATION + "snapshot");
        return snapshot == null ? fallback : snapshot.revision();
    }

    private boolean current(ControllerBinding binding) {
        Source source = selected.get();
        return source != null && binding.equals(source.binding());
    }

    @Override public <T> Async<T> get(String path, Class<T> result) {
        return Async.failed(new UnsupportedOperationException("Controller Schedule Request Is Unavailable"));
    }

    @Override public <Q, T> Async<T> post(String path, Q request, Class<T> result) {
        return Async.supply(() -> CollaborationControllerRoutes.endpoint(path)).thenCompose(route -> {
            if (!FEATURE.equals(route.feature()) || route.output() != result || !(request instanceof ControllerCall<?> call)) {
                return Async.failed(new IllegalArgumentException("Controller Schedule Request Is Invalid"));
            }
            return invoke(route, call, result).exceptionallyCompose(failure -> {
                if ("snapshot".equals(route.path()) || failure instanceof ControllerRejected || failure instanceof Async.Cancellation
                        || failure instanceof IllegalArgumentException || failure instanceof SecurityException || failure instanceof UnsupportedOperationException) {
                    return Async.failed(failure);
                }
                return settle(call.scope(), call.id(), "schedule." + route.path(), null).thenAccept(SshHostRepairs::requireSuccess)
                        .thenCompose(ignored -> invoke(route, call, result));
            });
        });
    }

    private <T> Async<T> invoke(Route<?, ?> route, ControllerCall<?> call, Class<T> result) {
        Source source = selected.get();
        if (source == null || !source.binding().equals(call.binding())) return Async.failed(new Async.Cancellation());
        return source.catalogue().get().thenCompose(catalogue -> {
            String operation = OPERATION + route.path();
            var entry = SshHostServers.operation(catalogue, operation);
            if (entry == null) return Async.failed(new UnsupportedOperationException("Controller Schedule Operation Is Unavailable"));
            if (!call.binding().equals(catalogue.binding()) || !current(call.binding()) || !call.revision().equals(entry.revision())) {
                return Async.failed(new SecurityException("The Controller Schedule Capability Changed"));
            }
            return source.invoke().apply(SshHostServers.call(catalogue, entry, operation, call.request(), WIRE.publicInput(route, call.input())))
                    .thenApply(reply -> {
                        if (!current(call.binding())) throw new Async.Cancellation();
                        T decoded = CODECS.require(result).decode(reply.value());
                        if (decoded instanceof RunReceipt receipt) {
                            SshHostCreation.checkReceipt(call.scope(), call.request(), FEATURE, "schedule.run", receipt.operation());
                        }
                        return decoded;
                    });
        });
    }

    private Async<ControllerOperation> settle(ControllerScope scope, String id, String kind, ControllerOperation accepted) {
        ControllerRequest request = new ControllerRequest(scope.requestNamespace(), id);
        return SshHostCreation.settle(scope, FEATURE, request, kind, Async.completed(accepted),
                () -> receipts.operation(scope, FEATURE, request),
                () -> {
                    Source source = selected.get();
                    return source != null && scope.equals(source.binding().scope());
                }, scheduler, null);
    }
}
