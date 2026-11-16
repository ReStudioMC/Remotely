package redxax.oxy.remotely.host;

import restudio.rebase.agent.AgentRedaction;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.agent.transport.AgentMcpEndpoint;
import redxax.oxy.remotely.agent.transport.AgentTransport;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.Objects;
import java.util.concurrent.CompletionException;

final class DesktopAgentRelay implements AgentTransport.Relay {
    private final AgentMcpEndpoint endpoint;
    private final Path directory;
    private final Path socketPath;
    private final ServerSocketChannel listener;
    private final JsonObject declaration;
    private volatile boolean closed;
    private volatile SocketChannel channel;
    private volatile Supplier<AgentTransport.Admission> admissions;
    private volatile Supplier<AgentTransport.Admission> connections;
    private Consumer<Throwable> closeListener;
    private Throwable failure;

    DesktopAgentRelay(AgentMcpEndpoint endpoint, Path parent, Path javaExecutable, String classpath) throws IOException {
        if (!javaExecutable.isAbsolute() || !Files.isExecutable(javaExecutable) || classpath.isBlank()) {
            throw new IOException("Stdio Relay Java Runtime Is Unavailable");
        }
        this.endpoint = endpoint;
        directory = DesktopAgentSocketSecurity.create(parent);
        socketPath = directory.resolve("mcp.sock");
        ServerSocketChannel opened = null;
        try {
            opened = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
            opened.bind(UnixDomainSocketAddress.of(socketPath));
            DesktopAgentSocketSecurity.protect(directory, socketPath);
            DesktopAgentSocketSecurity.verify(socketPath);
            listener = opened;
            declaration = new JsonObject();
            declaration.addProperty("name", "ReStudio");
            declaration.addProperty("command", javaExecutable.toString());
            JsonArray args = new JsonArray();
            args.add("-cp");
            args.add(classpath);
            args.add(DesktopAgentRelayMain.class.getName());
            args.add(socketPath.toString());
            args.add(Long.toString(ProcessHandle.current().pid()));
            declaration.add("args", args);
            declaration.add("env", new JsonArray());
            Thread.startVirtualThread(this::accept);
        } catch (Throwable failure) {
            try { if (opened != null) opened.close(); }
            finally {
                try { Files.deleteIfExists(socketPath); }
                finally { Files.deleteIfExists(directory); }
            }
            throw failure;
        }
    }

    @Override
    public void admissions(Supplier<AgentTransport.Admission> source) { admissions(source, source); }

    @Override
    public synchronized void admissions(Supplier<AgentTransport.Admission> source, Supplier<AgentTransport.Admission> connection) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(connection, "connection");
        if (closed || admissions != null) throw new IllegalStateException("MCP Relay Admission Is Already Bound Or Closed");
        connections = connection;
        admissions = source;
    }

    @Override
    public JsonObject declaration() {
        if (admissions == null) throw new IllegalStateException("Captured MCP Relay Admission Is Required");
        return declaration.deepCopy();
    }

    @Override
    public void onClosed(Consumer<Throwable> listener) {
        Throwable previous;
        synchronized (this) { closeListener = listener; previous = failure; }
        if (previous != null) listener.accept(previous);
    }

    private void accept() {
        try {
            while (!closed) {
                try (SocketChannel accepted = listener.accept()) {
                    if (closed) return;
                    channel = accepted;
                    accepted.configureBlocking(false);
                    serve(accepted);
                } finally { channel = null; }
            }
        } catch (Throwable ignored) {
        } finally {
            failed();
        }
    }

    private void failed() {
        Consumer<Throwable> observer;
        Throwable terminal;
        synchronized (this) {
            if (closed || failure != null) return;
            failure = new IllegalStateException("Stdio Relay Worker Stopped");
            terminal = failure;
            observer = closeListener;
        }
        try { close(); }
        finally { if (observer != null) observer.accept(terminal); }
    }

    private void serve(SocketChannel connected) throws IOException {
        AgentMcpEndpoint connection = endpoint.connection();
        ArrayBlockingQueue<Frame> writes = new ArrayBlockingQueue<>(16);
        Lifetime lifetime = new Lifetime();
        Thread writer = Thread.startVirtualThread(() -> {
            try {
                while (!closed && connected.isOpen()) {
                    Frame frame = writes.poll(1, TimeUnit.SECONDS);
                    if (frame == null) continue;
                    try { writeFrame(connected, frame.message(), frame.admission()); }
                    catch (AgentTransport.Stale stale) {
                        if (frame.denial() != null) {
                            try { writeFrame(connected, frame.denial(), frame.connection()); }
                            catch (AgentTransport.Stale retired) { }
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (!closed && connected.isOpen()) failed();
            }
        });
        AtomicReference<String> legacy = new AtomicReference<>();
        boolean initialized = false;
        try (FrameReader reader = new FrameReader(connected)) {
            String line;
            while (!closed && (line = reader.next()) != null) {
                Supplier<AgentTransport.Admission> source = admissions;
                Supplier<AgentTransport.Admission> physical = connections;
                if (source == null || physical == null) throw new IOException("Captured MCP Relay Admission Is Required");
                AgentTransport.Admission connectionAdmission = narrow(Objects.requireNonNull(physical.get(), "connection"), connected, lifetime);
                connectionAdmission.admit();
                JsonObject request = AgentMcpEndpoint.parseFrame(line);
                JsonElement method = request.get("method");
                if (method == null || !method.isJsonPrimitive() || !method.getAsJsonPrimitive().isString()) throw new IOException("Invalid Stdio MCP Request");
                String name = method.getAsString();
                AgentTransport.Admission requested;
                String rejection = null;
                try { requested = AgentMcpEndpoint.metadata(name) ? connectionAdmission : narrow(Objects.requireNonNull(source.get(), "admission"), connected, lifetime); }
                catch (RuntimeException stale) { requested = null; rejection = failed(stale); }
                String denial = rejection == null ? denial(request.get("id")) : denial(request.get("id"), rejection);
                if (requested == null || !requested.current()) {
                    offer(writes, new Frame(denial, connectionAdmission, null, connectionAdmission), connected);
                    continue;
                }
                AgentTransport.Admission requestAdmission = requested;
                if ("notifications/initialized".equals(name)) {
                    if (legacy.get() == null) throw new IOException("MCP Initialization Was Not Negotiated");
                    initialized = true;
                    continue;
                }
                if (legacy.get() != null && !initialized && !"initialize".equals(name)) throw new IOException("MCP Initialization Is Incomplete");
                String negotiated = legacy.get();
                if ("initialize".equals(name) && negotiated != null) throw new IOException("MCP Was Already Initialized");
                connection.receiveLegacy(request, negotiated).whenComplete((response, failure) -> {
                    if (closed || !connected.isOpen()) return;
                    if (failure != null || !requestAdmission.current()) {
                        String refusal = !requestAdmission.current() ? denial : denial(request.get("id"), failed(failure));
                        offer(writes, new Frame(refusal, connectionAdmission, null, connectionAdmission), connected);
                        return;
                    }
                    if ("initialize".equals(name) && response != null && response.has("result")) {
                        legacy.set(AgentTransport.LEGACY_MCP_VERSION);
                    }
                    if (response != null) {
                        if (!AgentMcpEndpoint.fits(response, AgentMcpEndpoint.MAX_MESSAGE_BYTES)) { closeChannel(connected); return; }
                        Frame frame = new Frame(response.toString(), requestAdmission, denial, connectionAdmission);
                        offer(writes, frame, connected);
                    }
                });
            }
        } finally {
            lifetime.open = false;
            writes.clear();
            connection.close();
            closeChannel(connected);
            writer.interrupt();
        }
    }

    private AgentTransport.Admission narrow(AgentTransport.Admission captured, SocketChannel connected, Lifetime lifetime) {
        return new AgentTransport.Admission(captured.authority(),
                () -> !closed && channel == connected && lifetime.open && captured.identity().getAsBoolean(), captured::authority);
    }

    private static String denial(JsonElement id) {
        return denial(id, "Agent Access Changed. Retry The Request");
    }

    private static String failed(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        String message = cause == null || cause.getMessage() == null ? "" : cause.getMessage().replaceAll("[\\p{Cntrl}]", " ").strip();
        if (message.isEmpty() || message.length() > 512) return "Agent Request Failed";
        return "Agent Request Failed. " + AgentRedaction.text(message);
    }

    private static String denial(JsonElement id, String message) {
        if (id == null) return null;
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id.deepCopy());
        JsonObject error = new JsonObject();
        error.addProperty("code", -32000);
        error.addProperty("message", message);
        response.add("error", error);
        return response.toString();
    }

    private static void offer(ArrayBlockingQueue<Frame> writes, Frame frame, SocketChannel connected) {
        if (frame.message() == null) return;
        if (!writes.offer(frame)) closeChannel(connected);
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        closeChannel(channel);
        IOException failure = null;
        try { listener.close(); } catch (IOException error) { failure = error; }
        try { Files.deleteIfExists(socketPath); }
        catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        try { Files.deleteIfExists(directory); }
        catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        if (failure != null) throw new IllegalStateException("Stdio Relay Cleanup Failed", failure);
    }

    static void closeChannel(SocketChannel channel) {
        if (channel == null) return;
        try { channel.close(); } catch (IOException ignored) { }
    }

    static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int value;
        while ((value = input.read()) >= 0) {
            if (value == '\n') return decode(buffer.toByteArray());
            if (value == '\r' || buffer.size() >= AgentMcpEndpoint.MAX_MESSAGE_BYTES) throw new IOException("Protocol Frame Exceeds Bounds");
            buffer.write(value);
        }
        if (buffer.size() != 0) throw new IOException("Protocol Frame Is Truncated");
        return null;
    }

    static void writeFrame(SocketChannel channel, String line) throws IOException {
        writeFrame(channel, line, null);
    }

    private static void writeFrame(SocketChannel channel, String line, AgentTransport.Admission admission) throws IOException {
        if (!AgentMcpEndpoint.fitsLine(line, AgentMcpEndpoint.MAX_MESSAGE_BYTES)) throw new IOException("Protocol Frame Exceeds Bounds");
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        ByteBuffer buffer = ByteBuffer.allocate(bytes.length + 1);
        buffer.put(bytes).put((byte) '\n').flip();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (Selector selector = Selector.open()) {
            channel.register(selector, SelectionKey.OP_WRITE);
            while (buffer.hasRemaining()) {
                if (System.nanoTime() > deadline) throw new IOException("Protocol Writer Timed Out");
                if (buffer.position() == 0 && admission != null) admission.admit();
                if (channel.write(buffer) == 0) selector.select(1000);
                selector.selectedKeys().clear();
            }
        }
    }

    private record Frame(String message, AgentTransport.Admission admission, String denial, AgentTransport.Admission connection) {
        private Frame {
            Objects.requireNonNull(admission, "admission");
            Objects.requireNonNull(connection, "connection");
        }
    }

    private static final class Lifetime {
        private volatile boolean open = true;
    }

    private static String decode(byte[] bytes) throws CharacterCodingException {
        String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        AgentMcpEndpoint.admitFrame(text);
        return text;
    }

    static final class FrameReader implements AutoCloseable {
        private final SocketChannel channel;
        private final Selector selector;
        private final ByteBuffer bytes = ByteBuffer.allocate(8192);

        FrameReader(SocketChannel channel) throws IOException {
            this.channel = channel;
            selector = Selector.open();
            channel.register(selector, SelectionKey.OP_READ);
            bytes.limit(0);
        }

        String next() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            long started = 0;
            while (channel.isOpen()) {
                while (bytes.hasRemaining()) {
                    int value = bytes.get() & 255;
                    if (value == '\n') return decode(line.toByteArray());
                    if (started == 0) started = System.nanoTime();
                    if (value == '\r' || line.size() >= AgentMcpEndpoint.MAX_MESSAGE_BYTES) throw new IOException("Protocol Frame Exceeds Bounds");
                    line.write(value);
                }
                if (started != 0 && System.nanoTime() - started > TimeUnit.SECONDS.toNanos(30)) throw new IOException("Protocol Reader Timed Out");
                bytes.clear();
                int count = channel.read(bytes);
                bytes.flip();
                if (count < 0) {
                    if (line.size() > 0) throw new IOException("Protocol Frame Is Truncated");
                    return null;
                }
                if (count == 0) selector.select(1000);
                selector.selectedKeys().clear();
            }
            return null;
        }

        @Override
        public void close() throws IOException { selector.close(); }
    }
}
