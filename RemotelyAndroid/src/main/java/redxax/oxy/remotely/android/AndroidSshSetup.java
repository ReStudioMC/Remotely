package redxax.oxy.remotely.android;

import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.common.Buffer;
import net.schmizz.sshj.common.SecurityUtils;
import net.schmizz.sshj.connection.channel.direct.LocalPortForwarder;
import net.schmizz.sshj.connection.channel.direct.Parameters;
import net.schmizz.sshj.sftp.FileAttributes;
import net.schmizz.sshj.sftp.OpenMode;
import net.schmizz.sshj.transport.verification.HostKeyVerifier;
import net.schmizz.sshj.userauth.method.AuthPassword;
import net.schmizz.sshj.userauth.password.PasswordUtils;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import redxax.oxy.remotely.ssh.SshSetup;
import restudio.rebase.backend.TerminalSession;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.feature.PortForwardFeature.Forward;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.Provider;
import java.security.PublicKey;
import java.security.Security;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class AndroidSshSetup implements SshSetup {
    private static final String PROVIDER = "RemotelySSH";

    static {
        SecurityUtils.setRegisterBouncyCastle(false);
        Security.addProvider(new SshCryptoProvider());
        SecurityUtils.setSecurityProvider(PROVIDER);
    }

    private static final class SshCryptoProvider extends Provider {
        SshCryptoProvider() {
            super(PROVIDER, 1.0, "Remotely SSH Cryptography");
            putAll(new BouncyCastleProvider());
        }
    }

    @Override public Async<Connection> open(Target target, Credentials credentials, Consumer<String> fingerprint) {
        SshSession ssh = new SshSession();
        ssh.start(target, credentials, fingerprint);
        return Async.completed(new Connection(UUID.randomUUID(), ssh));
    }

    static final class SshSession implements Session {
        private final SSHClient client = new SSHClient();
        private final Async<Void> ready = Async.pending();
        private final CompletableFuture<Boolean> verified = new CompletableFuture<>();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Set<Forward> reSyncForwards = ConcurrentHashMap.newKeySet();
        private final Set<AndroidSshShell> shells = ConcurrentHashMap.newKeySet();
        private final Object tunnelLock = new Object();
        private volatile String offer;
        private volatile ServerSocket tunnel;
        private LocalPortForwarder tunnelForwarder;
        private Thread tunnelWorker;

        void start(Target target, Credentials credentials, Consumer<String> fingerprint) {
            client.setConnectTimeout(15_000);
            client.setTimeout(120_000);
            client.getConnection().getKeepAlive().setKeepAliveInterval(45);
            client.addHostKeyVerifier(new HostKeyVerifier() {
                @Override public boolean verify(String host, int port, PublicKey key) {
                    try {
                        byte[] wire = new Buffer.PlainBuffer().putPublicKey(key).getCompactData();
                        String value = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(wire));
                        if (verified.isDone()) return !closed.get() && value.equals(offer) && verified.getNow(false);
                        offer = value;
                        fingerprint.accept(value);
                        return verified.get(90, TimeUnit.SECONDS) && !closed.get();
                    } catch (TimeoutException failure) {
                        ready.fail(new IOException("SSH Host Fingerprint Confirmation Timed Out", failure));
                        return false;
                    } catch (Exception failure) {
                        ready.fail(new IOException("The SSH Host Fingerprint Could Not Be Confirmed", failure));
                        return false;
                    }
                }

                @Override public List<String> findExistingAlgorithms(String hostname, int port) { return List.of(); }
            });
            Async.supplyAsync(() -> {
                char[] secret = decode(credentials.password().length == 0 ? credentials.passphrase() : credentials.password());
                try {
                    if (closed.get()) throw new Async.Cancellation();
                    client.useCompression();
                    client.connect(target.address(), target.port());
                    if (credentials.key().length == 0) client.auth(target.user(), new AuthPassword(PasswordUtils.createOneOff(secret)));
                    else client.authPublickey(target.user(), client.loadKeys(new String(credentials.key(), StandardCharsets.UTF_8), null,
                            PasswordUtils.createOneOff(secret)));
                    if (closed.get()) throw new Async.Cancellation();
                    ready.complete(null);
                } catch (Exception failure) {
                    ready.fail(new IOException("SSH Connection Or Authentication Failed", failure));
                    close();
                } finally {
                    Arrays.fill(secret, '\0');
                }
                return null;
            });
        }

        private static char[] decode(byte[] bytes) {
            CharBuffer text = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(bytes));
            char[] chars = new char[text.remaining()];
            text.get(chars);
            if (text.hasArray()) Arrays.fill(text.array(), '\0');
            return chars;
        }

        @Override public Async<Void> authenticated() { return ready; }

        @Override public boolean confirm(String fingerprint) {
            return !closed.get() && fingerprint.equals(offer) && verified.complete(true);
        }

        @Override public void reject(RuntimeException failure) {
            ready.fail(failure);
            close();
        }

        @Override public Async<Output> execute(String command, long timeoutMillis, byte[] input) {
            return Async.supplyAsync(() -> {
                try (var session = client.startSession(); var process = session.exec(command)) {
                    var error = CompletableFuture.supplyAsync(() -> read(process.getErrorStream()));
                    try (var stdin = process.getOutputStream()) {
                        if (input.length != 0) stdin.write(input);
                    }
                    String output = read(process.getInputStream());
                    process.join(timeoutMillis, TimeUnit.MILLISECONDS);
                    Integer exit = process.getExitStatus();
                    if (exit == null) throw new IOException("SSH Setup Command Did Not Return A Status");
                    return new Output(exit, output, error.get(timeoutMillis, TimeUnit.MILLISECONDS));
                } catch (Exception failure) {
                    throw new IllegalStateException("SSH Setup Command Failed", failure);
                } finally {
                    Arrays.fill(input, (byte) 0);
                }
            }).onCancel(this::close);
        }

        private static String read(InputStream input) {
            try {
                byte[] bytes = input.readNBytes(65_537);
                if (bytes.length > 65_536) throw new IOException("SSH Setup Command Output Is Too Large");
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }

        @Override public Async<Void> upload(String path, byte[] bytes) {
            return Async.<Void>supplyAsync(() -> {
                try (var sftp = client.newSFTPClient();
                     var file = sftp.open(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL),
                             new FileAttributes.Builder().withPermissions(0600).build());
                     var output = file.new RemoteFileOutputStream(0, 15)) {
                    for (int offset = 0; offset < bytes.length;) {
                        int count = Math.min(32_768, bytes.length - offset);
                        output.write(bytes, offset, count);
                        offset += count;
                    }
                    return null;
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }).onCancel(this::close);
        }

        Async<Integer> forward(int port) {
            return Async.supplyAsync(() -> {
                ServerSocket listener = null;
                try {
                    if (closed.get() || tunnel != null) throw new IOException("SSH Controller Forward Is Unavailable");
                    listener = new ServerSocket();
                    listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
                    var forwarding = client.newLocalPortForwarder(new Parameters("127.0.0.1", listener.getLocalPort(), "127.0.0.1", port), listener);
                    Thread worker = new Thread(() -> {
                        if (closed.get() || Thread.currentThread().isInterrupted()) return;
                        try { forwarding.listen(); }
                        catch (IOException failure) { close(); }
                    }, "Remotely SSH Controller Forward");
                    worker.setDaemon(true);
                    synchronized (tunnelLock) {
                        if (closed.get() || tunnel != null) {
                            listener.close();
                            throw new IOException("SSH Controller Forward Is Unavailable");
                        }
                        tunnel = listener;
                        tunnelForwarder = forwarding;
                        tunnelWorker = worker;
                    }
                    worker.start();
                    if (closed.get()) closeTunnel();
                    return listener.getLocalPort();
                } catch (IOException failure) {
                    if (listener != null) {
                        try { listener.close(); }
                        catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
                    }
                    close();
                    throw new UncheckedIOException(failure);
                }
            }).onCancel(this::close);
        }

        Async<Forward> forwardReSync(String host, int port) {
            Async<Forward> result = Async.pending();
            Async.supplyAsync(() -> {
                if (!current() || result.isCancelled()) { result.cancel(); return null; }
                ServerSocket listener = null;
                try {
                    listener = new ServerSocket();
                    listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
                    int localPort = listener.getLocalPort();
                    ServerSocket bound = listener;
                    var forwarding = client.newLocalPortForwarder(new Parameters("127.0.0.1", localPort, host, port), bound);
                    class Tunnel implements Forward {
                        private final Thread worker = new Thread(this::listen, "Remotely SSH ReSync Forward");
                        private volatile boolean stopped;

                        @Override public int localPort() { return localPort; }
                        @Override public void close() throws IOException {
                            if (reSyncForwards.remove(this)) {
                                stopped = true;
                                worker.interrupt();
                                try { forwarding.close(); }
                                finally { bound.close(); }
                            }
                        }

                        private void listen() {
                            try {
                                if (!stopped && !Thread.currentThread().isInterrupted()) forwarding.listen();
                            }
                            catch (IOException ignored) { }
                            finally { closeForward(this); }
                        }
                    }
                    Tunnel tunnel = new Tunnel();
                    reSyncForwards.add(tunnel);
                    if (!current() || result.isCancelled()) {
                        tunnel.close();
                        result.cancel();
                        return null;
                    }
                    tunnel.worker.setDaemon(true);
                    tunnel.worker.start();
                    if (!result.complete(tunnel)) tunnel.close();
                } catch (IOException | RuntimeException failure) {
                    if (listener != null) {
                        try { listener.close(); }
                        catch (IOException closeFailure) { failure.addSuppressed(closeFailure); }
                    }
                    result.fail(failure);
                }
                return null;
            }).whenComplete((ignored, failure) -> { if (failure != null) result.fail(failure); });
            return result;
        }

        private static void closeForward(Forward forward) {
            try { forward.close(); }
            catch (IOException ignored) { }
        }

        private void closeTunnel() {
            ServerSocket listener;
            LocalPortForwarder forwarding;
            Thread worker;
            synchronized (tunnelLock) {
                listener = tunnel;
                forwarding = tunnelForwarder;
                worker = tunnelWorker;
                tunnel = null;
                tunnelForwarder = null;
                tunnelWorker = null;
            }
            if (worker != null) worker.interrupt();
            if (forwarding != null) {
                try { forwarding.close(); }
                catch (IOException ignored) { }
            }
            if (listener != null) {
                try { listener.close(); }
                catch (IOException ignored) { }
            }
        }

        boolean current() { return !closed.get() && client.isConnected() && client.isAuthenticated() && tunnel != null; }

        TerminalSession openShell(TerminalSize size) throws IOException {
            if (!shellConnected()) throw new IOException("SSH Host Is Disconnected");
            var channel = client.startSession();
            AndroidSshShell shell;
            try {
                channel.allocatePTY("xterm-256color", size.columns(), size.rows(), 0, 0, Map.of());
                shell = new AndroidSshShell(channel.startShell(), size, this::shellConnected, shells::remove);
            } catch (IOException | RuntimeException failure) {
                try { channel.close(); }
                catch (IOException cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
            shells.add(shell);
            if (!shellConnected()) {
                shell.disconnect();
                throw new IOException("SSH Host Disconnected While Opening The Terminal");
            }
            return TerminalSession.of(shell, size);
        }

        private boolean shellConnected() {
            return !closed.get() && verified.getNow(false) && client.isConnected() && client.isAuthenticated();
        }

        String sharingFingerprint() {
            if (!current() || !verified.getNow(false) || offer == null) throw new SecurityException("The Verified SSH Host Changed");
            return HexFormat.of().formatHex(Base64.getDecoder().decode(offer.substring("SHA256:".length())));
        }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            verified.complete(false);
            ready.fail(new Async.Cancellation());
            Async.supplyAsync(() -> {
                List.copyOf(shells).forEach(AndroidSshShell::disconnect);
                List.copyOf(reSyncForwards).forEach(SshSession::closeForward);
                closeTunnel();
                try { client.close(); }
                catch (IOException ignored) { }
                return null;
            });
        }
    }
}
