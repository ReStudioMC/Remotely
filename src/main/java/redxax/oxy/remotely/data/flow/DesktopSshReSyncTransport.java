package redxax.oxy.remotely.data.flow;

import restudio.rebase.backend.feature.PortForwardFeature;
import restudio.rebase.backend.feature.PortForwardFeature.Forward;
import restudio.rebase.backend.impl.SshBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;
import restudio.rebase.util.Executors;
import restudio.rebase.util.ssh.SSHManager.ConnectionBinding;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.util.Objects;

record DesktopSshReSyncTransport(Instance instance, SshBackend backend, String stamp, String path,
                                ConnectionBinding connection) implements ReSyncFrameTransportFactory {
    DesktopSshReSyncTransport(Instance instance, SshBackend backend, String stamp, String path) {
        this(instance, backend, stamp, path, backend.captureConnection());
    }

    @Override public ReSyncFrameTransport create(String endpoint) {
        return SshReSyncFrameTransport.create(endpoint, new JvmWebSocketTransport(ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES),
                this::forward, this::current, Executors.STREAMS::execute);
    }

    private Async<Forward> forward(String host, int port) {
        Async<Forward> result = Async.pending();
        try {
            Executors.IO.execute(() -> {
                if (result.isCancelled()) return;
                try {
                    if (!current()) throw new IOException("Reconnect This SSH Host Before Opening ReSync");
                    Forward opened = backend.getFeature(PortForwardFeature.class)
                            .orElseThrow(() -> new IOException("The ReSync SSH Tunnel Is Unavailable")).open(host, port);
                    if (!result.complete(opened)) opened.close();
                } catch (Exception failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    @Override public boolean current() {
        return connection.current() && instance.currentBackend() == backend && path.equals(instance.getPath()) && stamp.equals(instance.backendStamp());
    }

    @Override public boolean equals(Object other) {
        return other instanceof DesktopSshReSyncTransport route && instance == route.instance && backend == route.backend
            && stamp.equals(route.stamp) && path.equals(route.path) && connection.sameSession(route.connection);
    }

    @Override public int hashCode() {
        return Objects.hash(System.identityHashCode(instance), System.identityHashCode(backend), stamp, path);
    }

}
