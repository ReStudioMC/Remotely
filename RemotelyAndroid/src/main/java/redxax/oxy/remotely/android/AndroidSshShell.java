package redxax.oxy.remotely.android;

import net.schmizz.sshj.connection.channel.direct.Session.Shell;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.TerminalTransport;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class AndroidSshShell implements TerminalTransport {
    private static final int INPUT_LIMIT = 1024 * 1024;
    private static final Executor IO = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "Remotely SSH Shell");
        thread.setDaemon(true);
        return thread;
    });
    private final Shell shell;
    private final InputStream stdout;
    private final InputStreamReader reader;
    private final OutputStream writer;
    private final BooleanSupplier connected;
    private final Consumer<AndroidSshShell> release;
    private final ArrayDeque<byte[]> input = new ArrayDeque<>();
    private TerminalSize size;
    private TerminalSize pendingSize;
    private int inputBytes;
    private boolean writing;
    private volatile boolean started;
    private volatile boolean closed;
    private String closeReason;
    private Consumer<String> disconnected;

    AndroidSshShell(Shell shell, TerminalSize size, BooleanSupplier connected, Consumer<AndroidSshShell> release) {
        this.shell = shell;
        this.size = size;
        this.connected = connected;
        this.release = release;
        stdout = shell.getInputStream();
        reader = new InputStreamReader(stdout, StandardCharsets.UTF_8);
        writer = shell.getOutputStream();
    }

    @Override public int read(char[] buffer, int offset, int length) throws IOException {
        if (closed) return -1;
        try {
            int count = reader.read(buffer, offset, length);
            if (count < 0) finish(connected.getAsBoolean() ? "SSH Terminal Closed" : "SSH Host Disconnected");
            return count;
        } catch (IOException failure) {
            if (closed) return -1;
            finish("SSH Terminal Connection Lost");
            throw failure;
        }
    }

    @Override public void start(Consumer<String> output, Consumer<String> disconnect) {
        String ended;
        synchronized (this) {
            if (started) return;
            started = true;
            disconnected = disconnect;
            ended = closeReason;
            if (!closed) {
                IO.execute(() -> pump(output));
                return;
            }
        }
        if (ended != null) disconnect.accept(ended);
    }

    private void pump(Consumer<String> output) {
        char[] buffer = new char[4096];
        try {
            int count;
            while ((count = read(buffer, 0, buffer.length)) >= 0) {
                if (count > 0 && !closed) output.accept(new String(buffer, 0, count));
            }
        } catch (IOException | RuntimeException failure) {
            finish("SSH Terminal Connection Lost");
        }
    }

    @Override public void write(byte[] bytes) throws IOException {
        boolean start;
        synchronized (this) {
            if (!isConnected()) throw new IOException("SSH Terminal Is Closed");
            if (bytes.length == 0) return;
            if (bytes.length > INPUT_LIMIT - inputBytes) throw new IOException("SSH Terminal Input Queue Is Full");
            input.addLast(bytes.clone());
            inputBytes += bytes.length;
            start = claimWriter();
        }
        if (start) IO.execute(this::drainInput);
    }

    @Override public void resize(TerminalSize next) {
        boolean start;
        synchronized (this) {
            if (closed || next.equals(size)) return;
            size = next;
            pendingSize = next;
            start = claimWriter();
        }
        if (start) IO.execute(this::drainInput);
    }

    private boolean claimWriter() {
        if (writing) return false;
        writing = true;
        return true;
    }

    private void drainInput() {
        try {
            while (true) {
                TerminalSize resize;
                byte[] bytes;
                synchronized (this) {
                    if (closed || pendingSize == null && input.isEmpty()) {
                        writing = false;
                        return;
                    }
                    resize = pendingSize;
                    pendingSize = null;
                    bytes = input.pollFirst();
                    if (bytes != null) inputBytes -= bytes.length;
                }
                try {
                    if (resize != null) shell.changeWindowDimensions(resize.columns(), resize.rows(), 0, 0);
                    if (bytes != null) {
                        writer.write(bytes);
                        writer.flush();
                    }
                } finally {
                    if (bytes != null) Arrays.fill(bytes, (byte) 0);
                }
            }
        } catch (IOException | RuntimeException failure) {
            finish("SSH Terminal Connection Lost");
        }
    }

    @Override public boolean isConnected() { return !closed && connected.getAsBoolean(); }
    @Override public boolean ready() throws IOException { return !closed && (started ? stdout.available() > 0 : reader.ready()); }
    @Override public boolean pushBased() { return true; }
    @Override public boolean backpressuredOutput() { return true; }
    @Override public String name() { return "SSH Terminal"; }

    @Override public int waitFor() throws InterruptedException {
        try {
            shell.join();
            return 0;
        } catch (IOException failure) {
            if (failure.getCause() instanceof InterruptedException interrupted) throw interrupted;
            finish("SSH Terminal Connection Lost");
            return -1;
        }
    }

    void disconnect() { finish("SSH Host Disconnected"); }
    @Override public void close() { finish(null); }

    private void finish(String reason) {
        Consumer<String> notify;
        synchronized (this) {
            if (closed) return;
            closeReason = reason;
            closed = true;
            input.forEach(bytes -> Arrays.fill(bytes, (byte) 0));
            input.clear();
            inputBytes = 0;
            pendingSize = null;
            notify = disconnected;
            disconnected = null;
        }
        release.accept(this);
        IO.execute(() -> {
            try { stdout.close(); }
            catch (IOException ignored) { }
            try { shell.close(); }
            catch (IOException ignored) { }
        });
        if (reason != null && notify != null) {
            try { notify.accept(reason); }
            catch (RuntimeException ignored) { }
        }
    }
}
