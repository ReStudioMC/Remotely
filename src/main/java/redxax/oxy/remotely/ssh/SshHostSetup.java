package redxax.oxy.remotely.ssh;

import redxax.oxy.remotely.ui.server.ServerScreenHost.RemoteHostDraft;
import redxax.oxy.remotely.ui.server.ServerScreenHost.SshHostKeyChanged;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.platform.TaskScheduler;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.BiFunction;
import java.util.function.Consumer;

public final class SshHostSetup {
    private final SshSetup ssh;
    private final SshSetup.Assets assets;
    private final KeyValueStore fingerprints;
    private final BooleanSupplier active;
    private final Consumer<Runnable> dispatch;
    private final boolean embeddedFallback;
    private final ReStudioEnvironment packageEnvironment;

    public SshHostSetup(SshSetup ssh, SshSetup.Assets assets, KeyValueStore fingerprints, BooleanSupplier active, Consumer<Runnable> dispatch) {
        this(ssh, assets, fingerprints, active, dispatch, true, null);
    }

    public SshHostSetup(SshSetup ssh, SshSetup.Assets assets, KeyValueStore fingerprints, BooleanSupplier active, Consumer<Runnable> dispatch,
                        boolean embeddedFallback, ReStudioEnvironment packageEnvironment) {
        this.embeddedFallback = embeddedFallback;
        this.packageEnvironment = packageEnvironment;
        this.ssh = ssh;
        this.assets = assets;
        this.fingerprints = fingerprints;
        this.active = active;
        this.dispatch = dispatch;
    }

    public <T> Async<T> run(RemoteHostDraft draft, byte[] key, boolean install, String environment, BiConsumer<String, Runnable> confirm,
                            Consumer<String> status, Finish<T> finish) {
        boolean keyMode = "KEY".equals(draft.authMode());
        byte[] password = keyMode ? new byte[0] : draft.password().getBytes(StandardCharsets.UTF_8);
        byte[] passphrase = keyMode ? draft.keyPassphrase().getBytes(StandardCharsets.UTF_8) : new byte[0];
        if (!active.getAsBoolean() || draft.port() < 1 || draft.port() > 65535 || draft.user().isBlank()
                || draft.address().isBlank() || draft.name().isBlank() || keyMode && key.length == 0 || !keyMode && password.length == 0) {
            erase(password, key, passphrase);
            return Async.failed(new IllegalArgumentException("Enter The SSH Host, User, And Credentials"));
        }
        SshSetup.Target target = new SshSetup.Target(draft.address(), draft.port(), draft.user());
        String hostKey = hostKey(target.address(), target.port());
        SshSetup.Session[] session = new SshSetup.Session[1];
        String[] offer = new String[1];
        boolean[] retained = { false };
        Async<T> result = Async.pending();
        Consumer<String> fingerprint = value -> dispatch.accept(() -> {
            if (result.isDone()) return;
            offer[0] = value;
            if (session[0] != null) confirm(session[0], hostKey, value, confirm, result);
        });
        Async<SshSetup.Connection> opening;
        try {
            opening = ssh.open(target, new SshSetup.Credentials(password, key, passphrase), fingerprint);
        } catch (RuntimeException failure) {
            erase(password, key, passphrase);
            return Async.failed(failure);
        }
        opening.whenComplete((connection, failure) -> dispatch.accept(() -> {
            if (failure != null) {
                result.fail(failure);
                return;
            }
            SshSetup.Session current = connection.session();
            if (result.isDone() || !active.getAsBoolean()) {
                current.close();
                result.fail(new Async.Cancellation());
                return;
            }
            session[0] = current;
            if (offer[0] != null) confirm(current, hostKey, offer[0], confirm, result);
            SshControllerInstaller installer = new SshControllerInstaller(current, assets, connection.attempt(), environment, embeddedFallback, packageEnvironment);
            Async<T> work = owner(current.authenticated()).thenCompose(ignored -> {
                if (!active.getAsBoolean()) return Async.failed(new Async.Cancellation());
                status.accept("Checking The Host Controller");
                return owner(install ? installer.install(message -> dispatch.accept(() -> {
                    if (!result.isDone() && active.getAsBoolean()) status.accept(message);
                })) : installer.prepare());
            }).thenCompose(ignored -> {
                if (!active.getAsBoolean()) return Async.failed(new Async.Cancellation());
                return owner(finish.complete(new InstalledController(installer, connection.attempt(), current), () -> retained[0] = true));
            });
            result.onCancel(work::cancel);
            work.whenComplete((value, error) -> {
                if (error == null) result.complete(value);
                else result.fail(error);
            });
        }));
        result.onCancel(opening::cancel);
        result.whenComplete((value, failure) -> dispatch.accept(() -> {
            erase(password, key, passphrase);
            if (session[0] != null && (failure != null || !retained[0])) session[0].close();
        }));
        return result;
    }

    private <T> Async<T> owner(Async<T> operation) {
        Async<T> result = Async.<T>pending().onCancel(operation::cancel);
        operation.whenComplete((value, failure) -> dispatch.accept(() -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        }));
        return result;
    }

    private void confirm(SshSetup.Session session, String host, String fingerprint, BiConsumer<String, Runnable> confirm, Async<?> result) {
        if (!active.getAsBoolean() || result.isDone()) return;
        String known = fingerprints.read(host);
        if (known != null) {
            if (known.equals(fingerprint)) session.confirm(fingerprint);
            else session.reject(new SshHostKeyChanged());
        } else if (confirm == null) {
            session.reject(new SshHostKeyChanged());
        } else {
            confirm.accept(fingerprint, () -> {
                if (active.getAsBoolean() && !result.isDone() && session.confirm(fingerprint)) fingerprints.write(host, fingerprint);
            });
        }
    }

    public void forget(String address, int port) { fingerprints.remove(hostKey(address, port)); }

    private static String hostKey(String address, int port) {
        String host = address.strip().toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        return host + ":" + port;
    }

    private static void erase(byte[]... credentials) {
        for (byte[] secret : credentials) Arrays.fill(secret, (byte) 0);
    }

    @FunctionalInterface
    public interface Finish<T> {
        Async<T> complete(InstalledController controller, Runnable retainSession);
    }

    public record Endpoint(int port, String token, String serviceId, String epoch) {
        @Override public String toString() { return "Endpoint[Redacted]"; }
    }

    public record Proof(String deviceId, String publicKey) { }

    public record Direct(String deviceId, String endpoint, String endpointRevision) { }

    public record InstalledController(SshControllerInstaller installer, UUID attempt, SshSetup.Session session) {
        public Async<Endpoint> discover() { return installer.discover(); }
        public String releaseBuild() { return installer.releaseBuild(); }
        public Async<String> update(String client, TaskScheduler scheduler, BooleanSupplier current, Consumer<String> progress) {
            return installer.update(client, scheduler, current, progress);
        }

        public Async<String> serverStorage() { return installer.serverStorage(); }

        public Async<Direct> enroll(boolean approveRoot, BiFunction<UUID, Proof, Async<String>> approve) {
            return installer.setupProof().thenCompose(proof -> approve.apply(attempt, new Proof(proof.deviceId(), proof.publicKey())))
                    .thenCompose(ticket -> installer.configureDirect(ticket, approveRoot))
                    .thenApply(route -> new Direct(route.deviceId(), route.endpoint(), route.endpointRevision()));
        }
    }
}
