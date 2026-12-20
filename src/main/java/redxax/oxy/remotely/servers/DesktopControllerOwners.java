package redxax.oxy.remotely.servers;

import redxax.oxy.remotely.RemotelyInit;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import restudio.rebase.collaboration.ServerCollaborationRuntime;
import restudio.rebase.controller.jvm.DesktopControllerSession;
import restudio.rebase.instance.Instance;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rescreen.platform.Async;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public final class DesktopControllerOwners implements DesktopControllerSession.ServerOwners {
    private final Set<String> retired = new HashSet<>();
    private final Map<String, Retirement> retirements = new HashMap<>();
    private CollaborationComposition collaboration;
    private ServerCollaborationRuntime runtime;

    public void attach(CollaborationComposition owner) {
        Objects.requireNonNull(owner);
        synchronized (this) {
            if (collaboration == owner) return;
            if (collaboration != null) throw new IllegalStateException("The Original Collaboration Owner Is Already Attached");
            collaboration = owner;
        }
        owner.onClose(() -> released(owner));
        ServerCollaborationRuntime admitted = owner.runtime();
        if (admitted == null) owner.onPreparing(value -> preparing(owner, value));
        else preparing(owner, admitted);
    }

    private void preparing(CollaborationComposition owner, ServerCollaborationRuntime admitted) {
        List<Watching> started = new ArrayList<>();
        synchronized (this) {
            if (collaboration != owner || runtime != null && runtime != admitted) throw new IllegalStateException("The Original Collaboration Runtime Changed");
            runtime = admitted;
            for (String source : retired) {
                Watching watching = start(source);
                if (watching != null) started.add(watching);
            }
        }
        started.forEach(this::observe);
    }

    private void released(CollaborationComposition owner) {
        List<CompletableFuture<Void>> settled = new ArrayList<>();
        synchronized (this) {
            if (collaboration != owner) return;
            for (Retirement retirement : retirements.values()) {
                if (retirement.owner == owner) {
                    retirement.settled = true;
                    settled.add(retirement.receipt);
                }
            }
            retirements.entrySet().removeIf(entry -> entry.getValue().owner == owner);
            runtime = null;
            collaboration = null;
        }
        settled.forEach(receipt -> receipt.complete(null));
    }

    private Watching start(String source) {
        Retirement retirement = retirements.get(source);
        if (retirement == null || retirement.owner != collaboration) {
            if (retirement != null && !retirement.settled) throw new IllegalStateException("Original Collaboration Retirement Is Pending");
            retirement = new Retirement(collaboration);
            retirements.put(source, retirement);
        }
        if (runtime == null) return null;
        if (retirement.runtime != null && retirement.runtime != runtime) throw new IllegalStateException("Original Collaboration Retirement Runtime Changed");
        if (retirement.settled || retirement.work != null && (!retirement.work.isDone() || retirement.work.failure() == null)) return null;
        retirement.runtime = runtime;
        if (retirement.receipt.isDone()) retirement.receipt = new CompletableFuture<>();
        try { retirement.work = runtime.retireSource(source); }
        catch (Throwable failure) { retirement.work = Async.failed(failure); }
        return new Watching(retirement, retirement.work, retirement.receipt);
    }

    private void observe(Watching watching) {
        watching.work().whenComplete((ignored, failure) -> {
            synchronized (DesktopControllerOwners.this) {
                if (watching.retirement().work != watching.work() || watching.retirement().receipt != watching.receipt()
                        || watching.retirement().settled) return;
                if (failure == null) watching.retirement().settled = true;
            }
            if (failure == null) watching.receipt().complete(null);
            else watching.receipt().completeExceptionally(failure);
        });
    }

    @Override
    public CompletableFuture<Void> proxy(Instance.Binding binding, Instant deadline) {
        try {
            requireCurrent(binding);
            Instance instance = binding.owner();
            String id = binding.metadata().id();
            if (id == null || id.isBlank()) id = instance == null ? null : instance.getInstanceId();
            if (instance == null || id == null || id.isBlank()) {
                return CompletableFuture.failedFuture(new IllegalStateException("The Original Server Identity Is Missing"));
            }
            RemotelyInit.retireProxy(instance);
            return JvmAsyncBridge.toFuture(ReProxyManager.retireServer(JvmReProxyConnectorCapability.server(instance, id), deadline))
                    .thenRun(() -> requireCurrent(binding));
        } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }

    @Override
    public CompletableFuture<Void> collaboration(Instance.Binding binding, Instant deadline) {
        try {
            requireCurrent(binding);
            String source = "client:" + binding.metadata().id();
            Watching watching;
            CompletableFuture<Void> actual;
            synchronized (this) {
                watching = collaboration == null ? null : start(source);
                retired.add(source);
                Retirement retirement = retirements.get(source);
                actual = collaboration == null || retirement != null && retirement.settled
                        ? CompletableFuture.completedFuture(null) : retirement.receipt;
            }
            if (watching != null) observe(watching);
            CompletableFuture<Void> receipt = new CompletableFuture<>();
            actual.whenComplete((ignored, failure) -> {
                if (failure != null) receipt.completeExceptionally(failure);
                else {
                    try { requireCurrent(binding); receipt.complete(null); }
                    catch (RuntimeException changed) { receipt.completeExceptionally(changed); }
                }
            });
            return receipt.orTimeout(Math.max(1, Duration.between(Instant.now(), deadline).toMillis()), TimeUnit.MILLISECONDS);
        } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }

    private static final class Retirement {
        private final CollaborationComposition owner;
        private ServerCollaborationRuntime runtime;
        private Async<Void> work;
        private CompletableFuture<Void> receipt = new CompletableFuture<>();
        private boolean settled;

        private Retirement(CollaborationComposition owner) { this.owner = owner; }
    }

    private record Watching(Retirement retirement, Async<Void> work, CompletableFuture<Void> receipt) {}

    private static void requireCurrent(Instance.Binding binding) {
        if (binding == null || !binding.current() || !binding.metadata().server()
                || !("LOCAL".equalsIgnoreCase(binding.metadata().backend()) || "SSH".equalsIgnoreCase(binding.metadata().backend()))) {
            throw new IllegalStateException("The Original Server Owner Changed");
        }
    }
}
