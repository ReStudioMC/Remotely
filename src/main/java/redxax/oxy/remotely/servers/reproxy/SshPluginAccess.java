package redxax.oxy.remotely.servers.reproxy;

import redxax.oxy.remotely.network.NetworkHostScope;
import redxax.oxy.remotely.servers.ReProxyTarget;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.RootedFileSystem;
import restudio.rebase.backend.feature.RemoteShellFeature;
import restudio.rebase.backend.impl.SshBackend.SshFileSystem;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceRepairer;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.localcontrol.LocalServerControllerClient;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rebase.reproxy.ReProxyModels.Operation;
import restudio.rebase.util.Executors;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Sha256;
import restudio.rescreen.platform.TaskScheduler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.IntSupplier;

public final class SshPluginAccess implements PluginForwarding.Access {
    public interface Relay {
        boolean current();
        ReProxyTarget target();
        Async<Connection> selected();
        Async<Void> reconcile(Connection connection);
        Async<Void> reconcilePending(Operation operation);
    }

    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private final Instance instance;
    private final String root;
    private final RemotePath remoteRoot;
    private final String stamp;
    private final IntSupplier port;
    private final Relay relay;
    private volatile SecretProof secretProof;
    private int changes;
    private record SecretProof(String script, PluginForwarding.Document document, boolean changesDirectory, Object backend) { }
    private record Script(String path, PluginForwarding.Document document) { }
    private record Target(FileSystemProvider files, Path path, RemotePath remotePath, RootedFileSystem rooted, Runnable authority) { }

    public SshPluginAccess(Instance instance, IntSupplier port) {
        this(instance, port, null);
    }

    public SshPluginAccess(Instance instance, IntSupplier port, Relay relay) {
        this.instance = Objects.requireNonNull(instance, "Server Is Required");
        this.port = Objects.requireNonNull(port, "Server Port Is Required");
        this.relay = relay;
        root = canonical(instance.getPath());
        remoteRoot = RemotePath.of(root);
        stamp = location();
    }

    @Override
    public String serverKey() { return "ssh:" + instance.getInstanceId(); }

    @Override
    public String authorityStamp() { return stamp; }

    @Override
    public String name() { return instance.getName(); }

    @Override
    public int serverPort() { return port.getAsInt(); }

    @Override
    public boolean local() { return false; }

    @Override
    public Ports ports() { return relay == null ? Ports.PRIVATE : Ports.RELAY; }

    @Override
    public boolean nativeRelay() { return false; }

    @Override
    public boolean proxy() { return instance.isProxyServer(); }

    @Override
    public AutoCloseable networkChange(String id, long revision) { return change(); }

    @Override
    public synchronized AutoCloseable change() {
        if (changes++ == 0) secretProof = null;
        return new AutoCloseable() {
            private boolean closed;
            @Override
            public void close() {
                synchronized (SshPluginAccess.this) {
                    if (closed) return;
                    closed = true;
                    if (--changes == 0) secretProof = null;
                }
            }
        };
    }

    @Override
    public Async<Void> secretFiles() { return secretFiles(true); }

    private Async<Void> secretFiles(boolean admit) {
        SecretProof proof = secretProof;
        if (!admit && proof == null) return Async.failed(new IllegalStateException("Check The Host Again Before Configuring Plasmo Voice"));
        List<String> scripts = InstanceRepairer.usesForgeScript(instance) ? List.of("run.sh") : instance.startupScriptCandidates(false);
        return script(scripts, 0).thenCompose(found -> JvmAsyncBridge.fromFuture(CompletableFuture.runAsync(() -> {
                    try {
                        files();
                        boolean changesDirectory;
                        if (proof == null) changesDirectory = LocalServerControllerClient.requirePluginSecretScript(found.document().content(), false);
                        else {
                            if (!proof.script().equals(found.path()) || !proof.document().equals(found.document()) || proof.backend() != instance.getBackend()) {
                                throw new IllegalStateException("Server Startup Script Changed Before Configuration");
                            }
                            changesDirectory = proof.changesDirectory();
                        }
                        RemoteShellFeature shell = instance.getBackend().getFeature(RemoteShellFeature.class)
                                .orElseThrow(() -> new IllegalStateException("Server Launch Environment Is Unavailable For This Host"));
                        String flags = shell.output("if [ \"${PLASMO_VOICE_FORWARDING_SECRET+x}\" = x ] || [ \"${PLASMO_VOICE_FORWARDING_SECRET_FILE+x}\" = x ] || [ \"${BASH_ENV+x}\" = x ] || [ \"${ENV+x}\" = x ]; then printf override; else printf clear; fi");
                        if (!"clear".equals(flags.strip())) throw new IllegalStateException("Remove Plasmo Voice Secret Overrides And Shell Startup Hooks Before Configuring Network Voice Chat");
                        if (changesDirectory) shell.run("test \"$(readlink -f -- " + shell.quote(shell.toRemote(Path.of(root))) + ")\" = \"$(readlink -f -- "
                                + shell.quote(shell.toRemote(path(found.path()).getParent())) + ")\"", 10000L);
                        if (proof == null) secretProof = new SecretProof(found.path(), found.document(), changesDirectory, instance.getBackend());
                    } catch (Exception failure) {
                        if (secretProof == proof) secretProof = null;
                        throw new CompletionException(failure);
                    }
                }, Executors.STREAMS)));
    }

    private Async<Script> script(List<String> candidates, int index) {
        if (index >= candidates.size()) return Async.failed(new IllegalStateException("Create The Server Startup Script Before Configuring Plasmo Voice"));
        String candidate = candidates.get(index);
        return observe(candidate).thenCompose(document -> document.exists() ? Async.completed(new Script(candidate, document)) : script(candidates, index + 1));
    }

    @Override
    public Async<Boolean> running() {
        files();
        return JvmAsyncBridge.fromFuture(instance.getBackend().getExecution().getStatus()).thenApply(status ->
                status.state() != InstanceState.STOPPED && status.state() != InstanceState.CRASHED);
    }

    @Override
    public Async<PluginForwarding.Document> observe(String value) {
        return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> target(value), Executors.IO)).thenCompose(this::observe);
    }

    private Async<PluginForwarding.Document> observe(Target target) {
        requireCurrent(target);
        Async<Optional<String>> read = target.files() instanceof SshFileSystem ssh
                ? JvmAsyncBridge.fromFuture(ssh.readWithin(Path.of(root), target.path()))
                : guardedRead(target).thenApply(snapshot -> snapshot.exists() ? Optional.of(snapshot.text()) : Optional.empty());
        return read.thenApply(content -> {
            requireCurrent(target);
            return content.map(text -> new PluginForwarding.Document(true, text, Sha256.hex(text.getBytes(StandardCharsets.UTF_8))))
                    .orElseGet(() -> new PluginForwarding.Document(false, "", ""));
        });
    }

    @Override
    public Async<PluginForwarding.Document> mutate(String value, PluginForwarding.Document expected, String content, String operationId) {
        return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> target(value), Executors.IO)).thenCompose(target ->
                write(target, expected, content).thenCompose(ignored -> observe(target)));
    }

    private Async<Void> write(Target target, PluginForwarding.Document expected, String content) {
        requireCurrent(target);
        if (target.files() instanceof SshFileSystem ssh) {
            return JvmAsyncBridge.fromFuture(ssh.writeConditionalWithin(Path.of(root), target.path(), expected.exists(), expected.content(), content));
        }
        if (content != null && (content.length() > MAX_FILE_BYTES || content.getBytes(StandardCharsets.UTF_8).length > MAX_FILE_BYTES)) {
            return Async.failed(new IllegalArgumentException("Plugin Settings Exceed The Host's 8 MiB File Limit"));
        }
        return guardedRead(target).thenCompose(snapshot -> {
            requireCurrent(target);
            if (snapshot.exists() != expected.exists() || !snapshot.text().equals(expected.content())) {
                throw new IllegalStateException("Plugin Configuration Changed Before Save");
            }
            return target.rooted().writeConditional(remoteRoot, target.remotePath(), snapshot, content);
        });
    }

    private Async<RootedFileSystem.TextSnapshot> guardedRead(Target target) {
        return target.rooted().read(remoteRoot, target.remotePath(), MAX_FILE_BYTES);
    }

    @Override
    public Async<PluginForwarding.Document> mutate(ReProxyIntegrations.Integration integration, String value, PluginForwarding.Document expected, String content, String operationId) {
        Async<Void> proof = ReProxyIntegrations.forwardingSecret(integration, value) ? secretFiles(false) : Async.completed(null);
        return proof.thenCompose(ignored -> mutate(value, expected, content, operationId));
    }

    @Override
    public Async<AutoCloseable> watchAsync(ReProxyIntegrations.Integration integration, String value, Runnable changed) {
        return JvmAsyncBridge.fromFuture(CompletableFuture.<AutoCloseable>supplyAsync(() -> {
            target(value);
            return new FileWatch(value, Objects.requireNonNull(changed, "Changed Handler Is Required"));
        }, Executors.IO));
    }

    @Override
    public Async<PluginForwarding.Port> reserve(ReProxyIntegrations.Integration integration, int desiredPort, String operationId) {
        return Async.failed(new PluginForwarding.ReservationRejected("This Host Must Provide A Reachable " + integration.protocol() + " Port Before Connecting " + integration.name()));
    }

    @Override
    public Async<Void> release(ReProxyIntegrations.Integration integration, PluginForwarding.Port port) {
        return Async.completed(null);
    }

    @Override
    public Async<Void> reload(ReProxyIntegrations.Integration integration, String value, PluginForwarding.Document expected) {
        return observe(value).thenCompose(current -> {
            if (!current.equals(expected)) throw new IllegalStateException("Plugin Settings Changed Before Reload");
            Async<Void> result = Async.completed(null);
            for (String command : integration.reloadCommands()) result = result.thenCompose(ignored ->
                    JvmAsyncBridge.fromFuture(instance.getBackend().getExecution().sendCommand(command)));
            return result;
        });
    }

    @Override
    public ReProxyTarget localTarget() { return relay == null || !currentLocation() ? null : relay.target(); }

    @Override
    public Async<Connection> selectedRelay() {
        return relay == null ? Async.completed(null) : Async.supply(this::requireRelay).thenCompose(Relay::selected);
    }

    @Override
    public Async<Void> reconcileRelay(Connection connection) {
        return Async.supply(this::requireRelay).thenCompose(current -> current.reconcile(connection));
    }

    @Override
    public Async<Void> reconcilePendingRelay(Operation operation) {
        return Async.supply(this::requireRelay).thenCompose(current -> current.reconcilePending(operation));
    }

    private Relay requireRelay() {
        if (relay == null || !currentLocation()) throw new IllegalStateException("ReProxy Is Unavailable For This Host");
        return relay;
    }

    @Override
    public String hostScope() { return NetworkHostScope.resolve(instance); }

    private FileSystemProvider files() {
        if (!currentLocation()) throw new IllegalStateException("Server Location Changed. Reopen Server Details");
        if (instance.getBackend() == null || !instance.getBackend().isConnected()) throw new IllegalStateException("Connect To The Host Before Configuring Plugins");
        FileSystemProvider files = instance.getBackend().getFileSystem();
        if (files == null || !files.supportsConditionalWrites()) throw new IllegalStateException("Safe Plugin Configuration Is Unavailable For This Host");
        return files;
    }

    private Target target(String value) {
        FileSystemProvider provider = files();
        Runnable authority = provider.captureFileView();
        RootedFileSystem rooted = provider.rooted();
        if (rooted == null) throw new IllegalStateException("Safe Plugin Configuration Is Unavailable For This Host");
        Path path = path(value);
        Target target = new Target(provider, path, RemotePath.of(path.toString()), rooted, authority);
        requireCurrent(target);
        return target;
    }

    private void requireCurrent(Target target) {
        if (files() != target.files()) throw new IllegalStateException("Server Files Changed. Reopen Server Details");
        target.authority().run();
    }

    private Path path(String value) {
        String relative = ReProxyIntegrations.relativePath(value);
        Path target = Path.of(root).resolve(relative).normalize();
        if (!target.startsWith(Path.of(root))) throw new IllegalArgumentException("Plugin File Is Outside The Server Folder");
        return target;
    }

    private String location() {
        BackendConfig config = instance.getBackendConfig();
        if (config == null || !"SSH".equalsIgnoreCase(config.type)) throw new IllegalStateException("SSH Server Is Unavailable");
        Map<String, String> credentials = config.credentials == null ? Map.of() : config.credentials;
        String identity = instance.getInstanceId() + "\n" + canonical(instance.getPath()) + "\n"
                + credentials.getOrDefault("hostId", "") + "\n" + credentials.getOrDefault("host", "") + "\n"
                + credentials.getOrDefault("port", "22") + "\n" + credentials.getOrDefault("user", "");
        return Sha256.hex(identity.getBytes(StandardCharsets.UTF_8));
    }

    public boolean currentLocation() { return stamp.equals(location()) && (relay == null || relay.current()); }

    private static String canonical(String value) {
        return Path.of(value).normalize().toString().replace('\\', '/');
    }

    private final class FileWatch implements AutoCloseable {
        private final String path;
        private final Runnable changed;
        private PluginForwarding.Document admitted;
        private TaskScheduler.ScheduledTask task;
        private boolean closed;
        private boolean observing;

        private FileWatch(String path, Runnable changed) {
            this.path = path;
            this.changed = changed;
            poll();
        }

        private void poll() {
            synchronized (this) {
                if (closed || observing) return;
                observing = true;
            }
            try { observe(path).whenComplete(this::observed); }
            catch (RuntimeException failure) { observed(null, failure); }
        }

        private void observed(PluginForwarding.Document document, Throwable failure) {
            boolean notify = false;
            synchronized (this) {
                observing = false;
                if (closed) return;
                if (failure == null && !Objects.equals(document, admitted)) {
                    notify = admitted != null;
                    admitted = document;
                }
            }
            if (notify) {
                try { changed.run(); } catch (RuntimeException ignored) { }
            }
            synchronized (this) {
                if (!closed) task = TaskSchedulers.current().schedule(this::poll, Duration.ofSeconds(4));
            }
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (task != null) task.cancel();
        }
    }
}
