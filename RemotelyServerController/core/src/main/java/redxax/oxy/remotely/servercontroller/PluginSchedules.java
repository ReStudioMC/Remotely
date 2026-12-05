package redxax.oxy.remotely.servercontroller;

import restudio.rebase.backend.ExecutionProvider;
import restudio.rebase.backend.ExecutionStatus;
import restudio.rebase.backend.feature.BackupFeature;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.process.ManagedControllerAuthority;
import restudio.rebase.process.ManagedControllerJobs;
import restudio.rebase.process.ManagedServerSchedules;
import restudio.rebase.schedule.ControllerScheduleModels;
import restudio.rebase.schedule.ServerScheduleModels;

import java.io.IOException;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

final class PluginSchedules extends PluginFeature {
    private static final String PANEL = MinecraftExecution.PANEL;
    private static final Set<String> ROUTES = Set.of("snapshot", "create", "update", "delete", "run");
    private static final Set<String> OWNER_ROUTES = Set.of("create", "update", "run");
    private final List<Route<?, ?>> routes;

    PluginSchedules(Context context, MinecraftHost host, Supplier<PluginBackups> backups, ScheduledExecutorService scheduler,
                    Executor worker) throws Exception {
        super(new ManagedServerSchedules.Factory(new Ports(host, backups, scheduler, worker), Clock.systemUTC(), scheduler).create(context));
        routes = select(ROUTES).stream().<Route<?, ?>>map(PluginSchedules::guard).toList();
    }

    @Override public List<Route<?, ?>> routes() { return routes; }

    private static <Q, R> Route<Q, R> guard(Route<Q, R> route) {
        if (!OWNER_ROUTES.contains(route.path())) return route;
        return new RouteGuard<>(route) {
            @Override public R handle(ControllerCall<Q> call, ManagedControllerAuthority authority) throws Exception {
                requireOwner(call.binding(), authority);
                switch (call.input()) {
                    case ServerScheduleModels.Mutation mutation -> validate(mutation);
                    case ControllerScheduleModels.Update update -> validate(update.mutation());
                    default -> { }
                }
                return route.handle(call, authority);
            }
        };
    }

    private static void requireOwner(ControllerBinding binding, ManagedControllerAuthority authority) throws IOException {
        authority.check();
        if (authority.kind().remote() && !authority.readPartition(binding).map(partition -> partition.owner()).orElse(false)) {
            throw new IOException("Only The Server Owner Can Set Up Or Run Scheduled Actions");
        }
    }

    private static void validate(ServerScheduleModels.Mutation mutation) throws IOException {
        if (mutation == null) throw new IOException("Schedule Is Required");
        for (var task : mutation.tasks()) {
            if (task.action() == ServerScheduleModels.Action.START || task.action() == ServerScheduleModels.Action.RESTART) throw new IOException(PANEL);
        }
    }

    private record Ports(MinecraftHost host, Supplier<PluginBackups> backups, ScheduledExecutorService scheduler, Executor worker) implements ManagedServerSchedules.Ports {
        @Override public ExecutionProvider execution(Context context, ManagedControllerAuthority authority) {
            return new Execution(context, authority, host, scheduler, worker);
        }

        @Override public BackupFeature backups(Context context, ManagedControllerAuthority authority) {
            return backups(context, authority, null);
        }

        @Override public BackupFeature backups(Context context, ManagedControllerAuthority authority, ManagedControllerJobs.Context job) {
            PluginBackups owner = backups.get();
            return owner == null ? null : owner.provider(authority, job);
        }
    }

    private record Execution(Context context, ManagedControllerAuthority authority, MinecraftHost host, ScheduledExecutorService scheduler,
                             Executor worker) implements ExecutionProvider {
        @Override public CompletableFuture<String> startServer() { return panel(); }
        @Override public CompletableFuture<Void> restartServer() { return panel(); }
        @Override public CompletableFuture<Void> killServer() { return panel(); }
        @Override public CompletableFuture<Void> stopServer() {
            return dispatch(host::stop);
        }

        @Override public CompletableFuture<ExecutionStatus> getStatus() {
            try {
                context.requireCurrent();
                authority.check();
                return CompletableFuture.completedFuture(new ExecutionStatus(InstanceState.RUNNING, true, ""));
            } catch (IOException | RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
        }

        @Override public CompletableFuture<Void> sendCommand(String command) {
            return dispatch(() -> {
                if (!host.command(command.strip())) throw new IllegalArgumentException("Minecraft Rejected The Scheduled Command");
            });
        }

        private CompletableFuture<Void> dispatch(Runnable action) {
            CompletableFuture<Void> result = new CompletableFuture<>();
            AtomicBoolean started = new AtomicBoolean();
            try {
                context.requireCurrent();
                requireOwner(context.workspace().binding(), authority);
                var timeout = scheduler.schedule(() -> {
                    if (started.compareAndSet(false, true)) result.completeExceptionally(new IOException("Minecraft Did Not Accept The Scheduled Action In Time"));
                }, 10, TimeUnit.SECONDS);
                result.whenComplete((ignored, failure) -> timeout.cancel(false));
                host.execute(() -> {
                    if (!started.compareAndSet(false, true)) return;
                    Exception failure = null;
                    try (ManagedControllerAuthority.Permit permit = authority.admit()) {
                        context.requireCurrent();
                        requireOwner(context.workspace().binding(), authority);
                        action.run();
                    } catch (IOException | RuntimeException rejected) { failure = rejected; }
                    complete(result, failure);
                });
            } catch (IOException | RuntimeException failure) {
                started.set(true);
                result.completeExceptionally(failure);
            }
            return result;
        }

        private void complete(CompletableFuture<Void> result, Exception failure) {
            try {
                worker.execute(() -> {
                    if (failure == null) result.complete(null);
                    else result.completeExceptionally(failure);
                });
            } catch (RuntimeException stopped) { result.completeExceptionally(stopped); }
        }

        private static <T> CompletableFuture<T> panel() {
            return CompletableFuture.failedFuture(new UnsupportedOperationException(PANEL));
        }
    }
}
