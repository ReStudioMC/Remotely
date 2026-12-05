package redxax.oxy.remotely.servercontroller;

import restudio.rebase.capability.CapabilityBinary;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerRequest;
import restudio.rebase.process.ManagedControllerAuthority;
import restudio.rebase.process.ManagedControllerFeature;
import restudio.rebase.process.ManagedControllerStream;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

abstract class PluginFeature implements ManagedControllerFeature {
    protected final ManagedControllerFeature feature;

    PluginFeature(ManagedControllerFeature feature) { this.feature = feature; }

    @Override public final String id() { return feature.id(); }
    @Override public void start() throws Exception { feature.start(); }
    @Override public void drain(Instant deadline) throws Exception { feature.drain(deadline); }
    @Override public final void beforeWorkspaceRemoval(Instant deadline) throws IOException { feature.beforeWorkspaceRemoval(deadline); }
    @Override public void close() { feature.close(); }

    final List<Route<?, ?>> select(Set<String> paths) {
        return feature.routes().stream().filter(route -> paths.contains(route.path())).toList();
    }

    static void requireRoot(Context context, ServerFiles files, Path root) throws IOException {
        context.requireCurrent();
        if (!context.root().equals(root)) throw new IOException("Minecraft Server Directory Changed");
        files.requireResourceRoot(root);
    }

    abstract static class RouteGuard<Q, R> implements Route<Q, R> {
        protected final Route<Q, R> route;

        RouteGuard(Route<Q, R> route) { this.route = route; }

        @Override public Exposure<Q, R> exposure() { return route.exposure(); }
        @Override public String path() { return route.path(); }
        @Override public Class<Q> requestType() { return route.requestType(); }
        @Override public Class<R> responseType() { return route.responseType(); }
        @Override public boolean localOnly() { return route.localOnly(); }
        @Override public boolean directOwnerAllowed() { return route.directOwnerAllowed(); }
        @Override public boolean directOwnerOnly() { return route.directOwnerOnly(); }
        @Override public boolean sensitive() { return route.sensitive(); }
        @Override public boolean readOnly() { return route.readOnly(); }
        @Override public boolean receiptOnly() { return route.receiptOnly(); }
        @Override public Recovery recovery() { return route.recovery(); }
        @Override public boolean recoverySafe(Q input) { return route.recoverySafe(input); }
        @Override public ControllerRequest taskReference(ControllerCall<Q> call) { return route.taskReference(call); }
        @Override public String failureMessage(Exception failure) { return route.failureMessage(failure); }
        @Override public CapabilityBinary.Limits downloadLimits() { return route.downloadLimits(); }
        @Override public BinaryDownload handleDownload(ControllerCall<Q> call, ManagedControllerAuthority authority, int creditBytes) throws Exception {
            return route.handleDownload(call, authority, creditBytes);
        }
        @Override public R handleBinary(ControllerCall<Q> call, ManagedControllerAuthority authority, InputStream input) throws Exception {
            return route.handleBinary(call, authority, input);
        }
        @Override public ManagedControllerStream openStream(ControllerCall<Q> call, ManagedControllerAuthority authority, Runnable updated) throws Exception {
            return route.openStream(call, authority, updated);
        }
    }
}
