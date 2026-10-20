package redxax.oxy.remotely.servers;

import redxax.oxy.remotely.RemotelyInit;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import restudio.rebase.controller.jvm.DesktopControllerSession;
import restudio.rebase.instance.Instance;
import restudio.rebase.platform.jvm.JvmAsyncBridge;

import java.time.Instant;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.time.Duration;

public final class DesktopControllerOwners implements DesktopControllerSession.ServerOwners {
    private final Set<String> retired = new HashSet<>();
    private CollaborationComposition collaboration;

    public synchronized void attach(CollaborationComposition owner) {
        Objects.requireNonNull(owner);
        if (collaboration != null && collaboration != owner) throw new IllegalStateException("The Original Collaboration Owner Is Already Attached");
        for (String source : retired) owner.runtime().retireSource(source);
        collaboration = owner;
    }

    @Override
    public CompletableFuture<Void> proxy(Instance.Binding binding, Instant deadline) {
        try {
            requireCurrent(binding);
            Instance instance = binding.owner();
            RemotelyInit.retireProxy(instance);
            return JvmAsyncBridge.toFuture(ReProxyManager.retireServer(JvmReProxyConnectorCapability.server(instance), deadline))
                    .thenRun(() -> requireCurrent(binding));
        } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }

    @Override
    public synchronized CompletableFuture<Void> collaboration(Instance.Binding binding, Instant deadline) {
        try {
            requireCurrent(binding);
            String source = "client:" + binding.metadata().id();
            retired.add(source);
            if (collaboration == null) return CompletableFuture.completedFuture(null);
            return JvmAsyncBridge.toFuture(collaboration.runtime().retireSource(source)).orTimeout(Math.max(1, Duration.between(Instant.now(), deadline).toMillis()), TimeUnit.MILLISECONDS)
                    .thenRun(() -> requireCurrent(binding));
        } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }

    private static void requireCurrent(Instance.Binding binding) {
        if (binding == null || !binding.current() || !binding.metadata().server()
                || !("LOCAL".equalsIgnoreCase(binding.metadata().backend()) || "SSH".equalsIgnoreCase(binding.metadata().backend()))) {
            throw new IllegalStateException("The Original Server Owner Changed");
        }
    }
}
