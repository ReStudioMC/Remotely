package redxax.oxy.remotely.flow.ui;

import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.data.flow.ReSyncServerIdentity;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceOperation;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.util.Executors;
import restudio.rescreen.platform.Async;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.resync.contract.install.ReSyncInstallationStatus;

import java.util.Optional;
import java.util.Map;
import java.util.HashMap;
import java.util.Objects;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class DesktopReSyncProvisioningAdapter implements ReSyncProvisioningService.Adapter {
    private final DesktopReSyncProvisioningService delegate = new DesktopReSyncProvisioningService();
    private final Map<String, StartupRead> startupReads = new HashMap<>();
    private final AtomicLong readGeneration = new AtomicLong();
    private final AtomicLong readSequence = new AtomicLong();

    private record ReadTarget(Object value, ServerScreenHost host, BooleanSupplier current) {
    }

    private record StartupRead(long generation, BooleanSupplier current, Async<ReSyncProvisioningService.StartupProbeResult> result) {
    }

    @Override
    public BooleanSupplier readFence(String serverId, ServerModels.ClientServerView startupServer) {
        return readTarget(serverId, startupServer).current();
    }

    @Override
    public Async<ReSyncProvisioningService.StartupProbeResult> computeStartupState(String serverId, ServerModels.ClientServerView startupServer, String loaderHint) {
        String id = ReSyncServerIdentity.from(serverId, startupServer).serverId();
        synchronized (startupReads) {
            StartupRead existing = startupReads.get(id);
            if (existing != null && !existing.result().isDone() && existing.current().getAsBoolean()) return ReSyncProvisioningService.observeStartup(existing.result(), existing.current());
            if (existing == null && startupReads.size() >= 128) {
                String retired = startupReads.entrySet().stream().filter(entry -> entry.getValue().result().isDone())
                    .map(Map.Entry::getKey).findFirst().orElse(null);
                if (retired == null) return Async.failed(new IllegalStateException("ReSync Checks Are Busy"));
                startupReads.remove(retired);
            }
            ReadTarget target = readTarget(serverId, startupServer);
            long generation = readSequence.incrementAndGet();
            BooleanSupplier fence = () -> target.current().getAsBoolean() && readCurrent(id, generation);
            Async<ReSyncProvisioningService.StartupProbeResult> source = Async.pending();
            Async<ReSyncProvisioningService.StartupProbeResult> result = ReSyncProvisioningService.boundedRead(source, Duration.ofSeconds(5));
            StartupRead admitted = new StartupRead(generation, fence, result);
            startupReads.put(id, admitted);
            BooleanSupplier current = () -> !result.isDone() && fence.getAsBoolean();
            freshState(target, current).whenComplete((state, failure) -> {
                if (!current.getAsBoolean()) return;
                if (failure != null) {
                    source.fail(failure);
                } else if (state == ServerScreenHost.ServerState.STOPPED || state == ServerScreenHost.ServerState.CRASHED) {
                    source.complete(new ReSyncProvisioningService.StartupProbeResult(
                        ReSyncProvisioningService.StartupStatus.SERVER_STOPPED, false, false).fenced(fence));
                } else {
                    delegate.computeStartupState(id, startupServer, loaderHint, target.value() instanceof Instance instance ? instance : null, current)
                        .whenComplete((value, error) -> {
                            if (!current.getAsBoolean()) return;
                            if (error == null) source.complete(new ReSyncProvisioningService.StartupProbeResult(
                                ReSyncProvisioningService.StartupStatus.valueOf(value.status().name()), value.updateAvailable(), value.updateChecked(),
                                value.readinessReason(), value.readinessMessage()).fenced(fence));
                            else source.fail(error);
                        });
                }
            });
            return ReSyncProvisioningService.observeStartup(result, fence);
        }
    }

    private boolean readCurrent(String id, long generation) {
        synchronized (startupReads) {
            StartupRead read = startupReads.get(id);
            return read != null && read.generation() == generation;
        }
    }

    @Override
    public Async<Boolean> isUpdateAvailable(String serverId, ServerModels.ClientServerView startupServer) {
        return read(() -> delegate.isReSyncUpdateAvailable(serverId, startupServer));
    }

    @Override
    public Async<ReSyncProvisioningService.OperationResult> setup(String serverId, ServerModels.ClientServerView startupServer) {
        readGeneration.incrementAndGet();
        return execute(() -> delegate.setup(serverId, startupServer));
    }

    @Override
    public Async<ReSyncProvisioningService.OperationResult> update(String serverId, ServerModels.ClientServerView startupServer) {
        readGeneration.incrementAndGet();
        return execute(() -> delegate.update(serverId, startupServer));
    }

    @Override
    public boolean isInstalled(Object instance) {
        return instance instanceof Instance value && delegate.isInstalled(value);
    }

    @Override
    public ReSyncProvisioningService.OperationResult installLatest(Object instance) {
        if (!(instance instanceof Instance value)) {
            return ReSyncProvisioningService.OperationResult.failed("Server Not Found");
        }
        readGeneration.incrementAndGet();
        DesktopReSyncProvisioningService.OperationResult result = delegate.installLatest(value);
        return new ReSyncProvisioningService.OperationResult(result.success(), result.failureMessage());
    }

    @Override
    public String instanceId(Object instance) {
        return instance instanceof Instance value ? value.getInstanceId() : ReSyncProvisioningService.Adapter.super.instanceId(instance);
    }

    @Override
    public String instanceName(Object instance) {
        return instance instanceof Instance value ? value.getName() : ReSyncProvisioningService.Adapter.super.instanceName(instance);
    }

    @Override
    public String installedMessage(String serverId, ServerModels.ClientServerView startupServer) {
        Instance instance = findInstance(serverId, startupServer);
        boolean running = instance != null && DesktopReSyncProvisioningService.running(instance.getState());
        boolean ssh = instance != null && instance.getBackendConfig() != null && "SSH".equalsIgnoreCase(instance.getBackendConfig().type);
        StringBuilder message = new StringBuilder("ReSync Installed!");
        message.append(running ? "\nRestart Your Server To Activate" : "\nStart Your Server To Activate");
        if (ssh) {
            message.append("\nOpen Port ").append(ReSyncProvisioningService.RESYNC_PORT).append(" On Your Host");
        }
        return message.toString();
    }

    @Override
    public String updatedMessage(String serverId, ServerModels.ClientServerView startupServer) {
        Instance instance = findInstance(serverId, startupServer);
        return instance != null && DesktopReSyncProvisioningService.running(instance.getState())
            ? "Updated! Restart Server To Activate" : "Updated! Start Server To Activate";
    }

    @Override
    public void clearReleaseCache() {
        readGeneration.incrementAndGet();
        delegate.clearReleaseCache();
    }

    @Override
    public Async<Optional<ReSyncInstallationStatus>> installationStatus(String serverId,
                                                                        ServerModels.ClientServerView startupServer) {
        ReadTarget target = readTarget(serverId, startupServer);
        if (!(target.value() instanceof Instance instance)) {
            FlowManager manager = FlowManager.getInstance();
            if (manager == null || manager.getApiClient() == null || !target.current().getAsBoolean()) return Async.completed(Optional.empty());
            String id = ReSyncServerIdentity.from(serverId, startupServer).serverId();
            return ReSyncProvisioningService.boundedRead(manager.getApiClient().getFileContent(id, ReSyncInstallationStatus.FILE_PATH), Duration.ofSeconds(2))
                .thenApply(content -> target.current().getAsBoolean() ? Optional.of(ReSyncInstallationStatus.decode(content)) : Optional.<ReSyncInstallationStatus>empty());
        }
        Async<Optional<ReSyncInstallationStatus>> result = Async.pending();
        Async<Optional<ReSyncInstallationStatus>> bounded = ReSyncProvisioningService.boundedRead(result, Duration.ofSeconds(2));
        delegate.installationStatus(instance, () -> !bounded.isDone() && target.current().getAsBoolean()).whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return bounded;
    }

    @Override
    public Async<ReSyncProvisioningService.OperationResult> archiveLegacyData(String serverId,
                                                                              ServerModels.ClientServerView startupServer,
                                                                              ReSyncInstallationStatus status) {
        readGeneration.incrementAndGet();
        return execute(() -> delegate.archiveLegacyData(serverId, startupServer, status));
    }

    private Instance findInstance(String serverId, ServerModels.ClientServerView startupServer) {
        FlowManager manager = FlowManager.getInstance();
        return manager == null ? null : (Instance) manager.findInstanceByServerId(serverId, startupServer);
    }

    private ReadTarget readTarget(String serverId, ServerModels.ClientServerView server) {
        FlowManager manager = FlowManager.getInstance();
        ApplicationHost application = manager == null ? null : manager.getApplicationHost();
        ServerScreenHost host = application == null ? null : application.serverScreenHost(manager.getClient());
        Object value = host == null ? null : server == null ? manager.getInstanceByServerId(serverId) : host.iconTarget(server);
        if (value == null) value = server;
        Instance instance = value instanceof Instance selected ? selected : null;
        Instance.Binding binding = instance == null ? null : instance.catalogBinding();
        String backend = instance == null ? "" : instance.backendStamp();
        Object backendOwner = instance == null ? null : instance.currentBackend();
        InstanceOperation operation = instance == null ? null : instance.getOperation();
        ReStudio studio = ReStudio.getInstance();
        ReStudio.Authority account = studio == null ? null : studio.authority();
        RemotelyServerApi api = manager == null ? null : manager.getApiClient();
        ServerScreenHost.ServerIdentity identity = host == null ? null : host.identity(value);
        long generation = readGeneration.get();
        Object target = value;
        BooleanSupplier current = () -> application != null && ApplicationHostRegistry.current() == application
            && application.provisioningAdapter() == this && FlowManager.getInstance() == manager && manager.getApiClient() == api
            && generation == readGeneration.get() && ReStudio.getInstance() == studio
            && Objects.equals(account, studio == null ? null : studio.authority())
            && sameTarget(identity, host.identity(target))
            && (instance == null || backendOwner == instance.currentBackend() && Objects.equals(backend, instance.backendStamp())
                && Objects.equals(operation, instance.getOperation())
                && (binding == null ? instance.catalogBinding() == null : binding.current()));
        return new ReadTarget(value, host, current);
    }

    private boolean sameTarget(ServerScreenHost.ServerIdentity expected, ServerScreenHost.ServerIdentity current) {
        return expected != null && current != null && expected.id().equals(current.id())
            && expected.backendType().equals(current.backendType()) && expected.path().equals(current.path());
    }

    private Async<ServerScreenHost.ServerState> freshState(ReadTarget target, BooleanSupplier current) {
        if (target.host() == null || target.value() == null || !current.getAsBoolean()) return Async.failed(new Async.Cancellation());
        Async<ServerScreenHost.ServerState> result = Async.pending();
        if (target.host().identity(target.value()).local()) {
            target.host().localStatus(target.value()).whenComplete((status, failure) -> target.host().application().execute(() -> {
                if (!current.getAsBoolean()) { result.fail(new Async.Cancellation()); return; }
                if (failure != null || status == null || !status.current() || !status.controllerAvailable()) {
                    result.fail(failure == null ? new IllegalStateException("Server Status Is Unavailable") : failure);
                    return;
                }
                target.host().applyLocalStatus(target.value(), status, null);
                result.complete(target.host().state(target.value()));
            }));
        } else {
            FlowManager manager = FlowManager.getInstance();
            target.host().serverStatus(manager.getApiClient(), target.host().serverView(target.value()))
                .whenComplete((status, failure) -> target.host().application().execute(() -> {
                    if (!current.getAsBoolean()) { result.fail(new Async.Cancellation()); return; }
                    if (failure != null || status == null) {
                        result.fail(failure == null ? new IllegalStateException("Server Status Is Unavailable") : failure);
                        return;
                    }
                    ServerScreenHost.ServerState state = status.installing ? ServerScreenHost.ServerState.INSTALLING
                        : ServerScreenHost.ServerState.parse(status.currentState);
                    if (state == ServerScreenHost.ServerState.UNKNOWN) {
                        result.fail(new IllegalStateException("Server Status Is Unavailable"));
                        return;
                    }
                    target.host().setState(target.value(), state);
                    result.complete(state);
                }));
        }
        return result;
    }

    private <T> Async<T> read(Callable<T> task) {
        try {
            return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> {
                try { return task.call(); }
                catch (Exception failure) { throw new CompletionException(failure); }
            }, Executors.IO));
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Async<ReSyncProvisioningService.OperationResult> execute(Operation operation) {
        return read(() -> {
            DesktopReSyncProvisioningService.OperationResult result = operation.run();
            return new ReSyncProvisioningService.OperationResult(result.success(), result.failureMessage());
        });
    }

    @FunctionalInterface
    private interface Operation {
        DesktopReSyncProvisioningService.OperationResult run() throws Exception;
    }
}
