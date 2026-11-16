package redxax.oxy.remotely.agent.runtime;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.agent.AgentAccess;
import redxax.oxy.remotely.agent.transport.AgentMcpEndpoint;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import restudio.rescreen.platform.Async;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class AgentProcessPool implements AutoCloseable {
    private final AgentTransport.Host host;
    private final AgentAccess.Connection authority;
    private final Map<Long, Channel> channels = new LinkedHashMap<>();
    private final Map<String, Route> requests = new HashMap<>();
    private final Map<String, Channel> sessions = new HashMap<>();
    private final Map<String, Channel> servers = new HashMap<>();
    private final Map<String, Inbound> inbound = new HashMap<>();
    private final List<Init> initializing = new ArrayList<>();
    private final ArrayDeque<Frame> openingSessions = new ArrayDeque<>();
    private AgentTransport.Duplex duplex;
    private Async<AgentTransport.Duplex> opening;
    private JsonObject initialization;
    private JsonObject initializationParams;
    private boolean initializationSent;
    private Channel creating;
    private long sequence;
    private int reservations;
    private boolean draining;
    private volatile boolean closed;

    private record Route(Channel channel, JsonElement id, String method, String sessionId) {}
    private record Inbound(Channel channel, JsonElement id) {}
    private record Init(Channel channel, JsonElement id) {}
    private record Frame(Channel channel, JsonObject message, AgentTransport.Admission admission, Async<Void> completion) {}

    AgentProcessPool(AgentTransport.Host host, AgentAccess.Connection authority) {
        this.host = Objects.requireNonNull(host, "host");
        this.authority = Objects.requireNonNull(authority, "authority");
    }

    boolean current() { return !closed && authority.current(); }

    boolean accepting() { synchronized (this) { return current() && !draining && reservations == 0; } }

    void drain() {
        boolean retire;
        synchronized (this) { draining = true; retire = channels.isEmpty(); }
        if (retire) close();
    }

    AgentTransport.Host lease(BooleanSupplier current) {
        Objects.requireNonNull(current, "current");
        return new AgentTransport.Host() {
            @Override public boolean terminalAuthentication() { return host.terminalAuthentication(); }
            @Override public Async<AgentTransport.Login> login(AgentTransport.TerminalAuth method, AgentTransport.Admission admission) {
                return host.login(method, admission);
            }
            @Override public Async<AgentTransport.Duplex> open() {
                return Async.failed(new IllegalStateException("Captured Agent Start Admission Is Required"));
            }
            @Override public Async<AgentTransport.Duplex> open(AgentTransport.Admission admission) {
                return acquire(admission, current);
            }
            @Override public Async<AgentTransport.Relay> relay(AgentMcpEndpoint endpoint) { return host.relay(endpoint); }
        };
    }

    private Async<AgentTransport.Duplex> acquire(AgentTransport.Admission admission, BooleanSupplier current) {
        if (!current() || admission == null || !admission.current() || admission.authority().fence() != authority.fence()
                || admission.authority().epoch() != authority.epoch()) return Async.failed(new AgentTransport.Stale());
        Channel channel;
        boolean start;
        AgentTransport.Duplex resident;
        synchronized (this) {
            if (closed || draining || reservations != 0) return Async.failed(new IllegalStateException("This Agent Process Already Owns A Conversation"));
            reservations++;
            channel = new Channel(++sequence, admission, current);
            channels.put(channel.id, channel);
            resident = duplex;
            start = resident == null && opening == null;
            if (start) opening = Async.pending();
        }
        channel.opened.onCancel(channel::close);
        if (resident != null) {
            if (admission.current()) channel.opened.complete(channel);
            else channel.close();
        }
        else if (start) start();
        return channel.opened;
    }

    private void start() {
        Async<AgentTransport.Duplex> requested;
        try { requested = host.open(new AgentTransport.Admission(authority.capture(), this::openingClaimant)); }
        catch (RuntimeException failure) { shutdown(failure); return; }
        boolean cancel;
        synchronized (this) {
            cancel = closed;
            if (!cancel) opening = requested;
        }
        if (cancel) requested.cancel();
        requested.whenComplete((value, failure) -> {
            if (failure != null || value == null) { shutdown(failure == null ? new IllegalStateException("Agent Process Did Not Open") : failure); return; }
            List<Channel> admitted;
            synchronized (this) {
                if (closed) { admitted = List.of(); }
                else { duplex = value; opening = null; admitted = List.copyOf(channels.values()); }
            }
            if (closed) { value.close(); return; }
            try { value.start(this::receive, this::shutdown); }
            catch (RuntimeException rejected) { shutdown(rejected); return; }
            for (Channel channel : admitted) {
                if (channel.live() && channel.admission.current()) channel.opened.complete(channel);
                else channel.close();
            }
        });
    }

    private boolean openingClaimant() {
        List<Channel> claims;
        synchronized (this) {
            if (closed) return false;
            claims = List.copyOf(channels.values());
        }
        return claims.stream().anyMatch(channel -> !channel.closed && channel.admission.current());
    }

    private Async<Void> send(Channel channel, String line, AgentTransport.Admission admission) {
        if (!channel.live() || admission == null || !admission.current()) return Async.failed(new AgentTransport.Stale());
        JsonObject message;
        try { message = AgentMcpEndpoint.parseClientFrame(line); }
        catch (RuntimeException invalid) { return Async.failed(invalid); }
        return send(channel, message, admission);
    }

    private Async<Void> send(Channel channel, JsonObject source, AgentTransport.Admission admission) {
        if (!channel.live() || admission == null || !admission.current()) return Async.failed(new AgentTransport.Stale());
        String selectedMethod = string(source, "method");
        if (!selectedMethod.equals("session/prompt") && !AgentMcpEndpoint.fits(source, AgentMcpEndpoint.MAX_MESSAGE_BYTES)) {
            return Async.failed(new IllegalArgumentException("ACP Message Exceeds Structural Bounds"));
        }
        JsonObject message = source.deepCopy();
        String method = string(message, "method");
        if ("initialize".equals(method)) return initialize(channel, message, admission);
        if (lifecycle(method)) {
            Frame frame = new Frame(channel, message, admission, Async.pending());
            boolean send;
            synchronized (this) {
                if (closed || openingSessions.size() >= 32) return Async.failed(new IllegalStateException("Agent Session Queue Is Full"));
                send = creating == null;
                if (send) creating = channel;
                else openingSessions.add(frame);
            }
            if (send) transmit(frame);
            return frame.completion();
        }
        return transmit(new Frame(channel, message, admission, Async.pending()));
    }

    private Async<Void> initialize(Channel channel, JsonObject message, AgentTransport.Admission admission) {
        JsonObject cached;
        boolean send;
        JsonElement id = message.get("id");
        synchronized (this) {
            if (closed) return Async.failed(new AgentTransport.Stale());
            JsonObject params = object(message, "params", true);
            if (initializationParams != null && !initializationParams.equals(params)) return Async.failed(new IllegalStateException("Agent Initialization Capabilities Changed"));
            initializationParams = params.deepCopy();
            cached = initialization;
            send = cached == null && !initializationSent;
            if (cached == null) initializing.add(new Init(channel, id.deepCopy()));
            if (send) initializationSent = true;
        }
        if (cached != null) {
            JsonObject response = cached.deepCopy();
            response.add("id", id.deepCopy());
            channel.deliver(response);
            return Async.completed(null);
        }
        if (!send) return Async.completed(null);
        return transmit(new Frame(channel, message, admission, Async.pending()));
    }

    private Async<Void> transmit(Frame frame) {
        Channel channel = frame.channel();
        boolean initializationFrame = "initialize".equals(string(frame.message(), "method"));
        if (initializationFrame ? !current() : !channel.live() || !frame.admission().current()) {
            frame.completion().fail(new AgentTransport.Stale());
            if (lifecycle(string(frame.message(), "method"))) nextSession();
            return frame.completion();
        }
        JsonObject message = frame.message().deepCopy();
        AgentTransport.Duplex destination;
        boolean unavailable;
        synchronized (this) { unavailable = closed || duplex == null || requests.size() >= 256; }
        if (unavailable) {
            frame.completion().fail(new IllegalStateException("Agent Connection Is Unavailable"));
            if (lifecycle(string(message, "method"))) nextSession();
            return frame.completion();
        }
        String method = string(message, "method");
        String requestedSession = lifecycle(method) && !method.equals("session/new") ? string(object(message, "params", true), "sessionId") : "";
        boolean conflict;
        synchronized (this) {
            conflict = !requestedSession.isEmpty() && sessions.containsKey(requestedSession) && sessions.get(requestedSession) != channel;
            if (!conflict && !requestedSession.isEmpty()) sessions.put(requestedSession, channel);
            if (lifecycle(method)) channel.openingId = requestedSession;
        }
        if (conflict) {
            frame.completion().fail(new IllegalStateException("This Provider Conversation Is Already Open"));
            nextSession();
            return frame.completion();
        }
        synchronized (this) {
            destination = duplex;
            JsonElement id = message.get("id");
            if (id != null && message.has("method")) {
                String wire = "connection:" + ++sequence;
                requests.put(wire, new Route(channel, id.deepCopy(), string(message, "method"), requestedSession));
                message.addProperty("id", wire);
            } else if (id != null) {
                Inbound request = inbound.remove(id.getAsString());
                if (request == null || request.channel() != channel) return Async.failed(new AgentTransport.Stale());
                message.add("id", request.id().deepCopy());
            }
            if (lifecycle(string(message, "method"))) {
                JsonObject params = object(message, "params", true);
                if (params.has("mcpServers")) for (JsonElement server : params.getAsJsonArray("mcpServers")) {
                    if (server.isJsonObject() && server.getAsJsonObject().has("serverId")) servers.put(string(server.getAsJsonObject(), "serverId"), channel);
                }
            }
        }
        boolean shared = "initialize".equals(string(message, "method"));
        AgentTransport.Admission admitted = shared ? new AgentTransport.Admission(authority.capture(), () -> !closed)
                : new AgentTransport.Admission(frame.admission().authority(), () -> !closed && !channel.closed && frame.admission().identity().getAsBoolean(), frame.admission()::authority);
        String requestId = message.has("method") && message.has("id") ? message.get("id").getAsString() : "";
        if (destination == null) {
            frame.completion().fail(new AgentTransport.Stale());
            return frame.completion();
        }
        destination.send(message, admitted).whenComplete((ignored, failure) -> {
            if (failure == null) frame.completion().complete(null);
            else {
                synchronized (this) {
                    requests.remove(requestId);
                    if (!requestedSession.isEmpty() && sessions.get(requestedSession) == channel) sessions.remove(requestedSession);
                }
                frame.completion().fail(failure);
                if (failure instanceof AgentTransport.Stale && !shared) {
                    if (lifecycle(string(message, "method"))) nextSession();
                } else shutdown(failure);
            }
        });
        return frame.completion();
    }

    private void receive(String line) {
        try {
            JsonObject message = AgentMcpEndpoint.parseFrame(line);
            JsonElement id = message.get("id");
            if (!message.has("method")) {
                Route route;
                List<Init> initial = List.of();
                boolean session;
                synchronized (this) {
                    route = id == null ? null : requests.remove(id.getAsString());
                    if (route == null) return;
                    session = lifecycle(route.method());
                    if ("initialize".equals(route.method())) {
                        initialization = message.deepCopy();
                        initialization.remove("id");
                        initial = List.copyOf(initializing);
                        initializing.clear();
                    } else if (session && message.has("result")) {
                        String sessionId = route.sessionId().isEmpty() ? string(object(message, "result", true), "sessionId") : route.sessionId();
                        Channel existing = sessions.get(sessionId);
                        if (sessionId.isBlank() || existing != null && existing != route.channel()) throw new IllegalStateException("Agent Session Identity Is Not Unique");
                        if (!route.channel().closed) sessions.put(sessionId, route.channel());
                        else if (sessions.get(sessionId) == route.channel()) sessions.remove(sessionId);
                    } else if (session && !route.sessionId().isEmpty() && sessions.get(route.sessionId()) == route.channel()) sessions.remove(route.sessionId());
                }
                if ("initialize".equals(route.method())) {
                    for (Init waiter : initial) {
                        JsonObject reply = message.deepCopy();
                        reply.add("id", waiter.id().deepCopy());
                        waiter.channel().deliver(reply);
                    }
                } else {
                    message.add("id", route.id().deepCopy());
                    route.channel().deliver(message);
                }
                if (session) nextSession();
                if ("initialize".equals(route.method()) && message.has("error")) shutdown(new IllegalStateException("Agent Initialization Failed"));
                return;
            }
            Channel channel;
            JsonObject params = object(message, "params", false);
            synchronized (this) {
                channel = sessions.get(string(params, "sessionId"));
                if (channel == null) channel = servers.get(string(params, "serverId"));
                if (channel == null && "$/cancel_request".equals(string(message, "method"))) {
                    JsonElement cancelled = params.get("requestId");
                    for (Map.Entry<String, Inbound> entry : inbound.entrySet()) {
                        if (Objects.equals(entry.getValue().id(), cancelled)) {
                            channel = entry.getValue().channel();
                            params.addProperty("requestId", entry.getKey());
                            break;
                        }
                    }
                }
                if (channel == null && "session/update".equals(string(message, "method")) && creating != null && creating.openingId.isEmpty()) channel = creating;
                if (channel == null) return;
                if (id != null) {
                    if (inbound.size() >= 256) throw new IllegalStateException("Too Many Agent Client Requests");
                    String local = "agent:" + ++sequence;
                    inbound.put(local, new Inbound(channel, id.deepCopy()));
                    message.addProperty("id", local);
                }
            }
            channel.deliver(message);
        } catch (RuntimeException failure) { shutdown(failure); }
    }

    private static boolean lifecycle(String method) {
        return method.equals("session/new") || method.equals("session/load") || method.equals("session/resume");
    }

    private static String string(JsonObject parent, String name) {
        JsonElement value = parent.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString() ? value.getAsString() : "";
    }

    private static JsonObject object(JsonObject parent, String name, boolean required) {
        JsonElement value = parent.get(name);
        if (value != null && value.isJsonObject()) return value.getAsJsonObject();
        if (required) throw new IllegalArgumentException("Agent Frame Object Is Required");
        return new JsonObject();
    }

    private void nextSession() {
        Frame frame;
        synchronized (this) {
            creating = null;
            frame = openingSessions.poll();
            if (frame != null) creating = frame.channel();
        }
        if (frame != null) transmit(frame);
    }

    private void shutdown(Throwable failure) {
        List<Channel> retired;
        List<Frame> waiting;
        AgentTransport.Duplex previous;
        Async<AgentTransport.Duplex> requested;
        synchronized (this) {
            if (closed) return;
            closed = true;
            retired = List.copyOf(channels.values());
            channels.clear();
            waiting = List.copyOf(openingSessions);
            openingSessions.clear();
            previous = duplex;
            duplex = null;
            requested = opening;
            opening = null;
            requests.clear();
            sessions.clear();
            servers.clear();
            inbound.clear();
            initializing.clear();
        }
        Throwable reason = failure == null ? new IllegalStateException("Agent Connection Closed") : failure;
        if (requested != null) requested.cancel();
        if (previous != null) previous.close();
        waiting.forEach(frame -> frame.completion().fail(reason));
        retired.forEach(channel -> channel.failed(reason));
    }

    @Override public void close() { shutdown(null); }

    private final class Channel implements AgentTransport.Duplex {
        private final long id;
        private final AgentTransport.Admission admission;
        private final BooleanSupplier current;
        private final Async<AgentTransport.Duplex> opened = Async.pending();
        private volatile boolean closed;
        private String openingId = "";
        private Consumer<String> receive;
        private Consumer<Throwable> failure;

        private Channel(long id, AgentTransport.Admission admission, BooleanSupplier current) {
            this.id = id;
            this.admission = admission;
            this.current = current;
        }
        private boolean live() { return !closed && AgentProcessPool.this.current() && current.getAsBoolean(); }
        @Override public void start(Consumer<String> receive, Consumer<Throwable> failure) {
            synchronized (AgentProcessPool.this) {
                if (closed || this.receive != null) throw new IllegalStateException("Agent Session Channel Is Unavailable");
                this.receive = Objects.requireNonNull(receive);
                this.failure = Objects.requireNonNull(failure);
            }
        }
        @Override public Async<Void> send(String message) { return Async.failed(new AgentTransport.Stale()); }
        @Override public Async<Void> send(String message, AgentTransport.Admission admission) { return AgentProcessPool.this.send(this, message, admission); }
        @Override public Async<Void> send(JsonObject message, AgentTransport.Admission admission) { return AgentProcessPool.this.send(this, message, admission); }
        private void deliver(JsonObject message) {
            Consumer<String> listener;
            synchronized (AgentProcessPool.this) { listener = closed ? null : receive; }
            if (listener != null && live()) listener.accept(message.toString());
        }
        private void failed(Throwable reason) {
            Consumer<Throwable> listener;
            synchronized (AgentProcessPool.this) { if (closed) return; closed = true; listener = failure; }
            opened.fail(reason);
            if (listener != null) listener.accept(reason);
        }
        @Override public void close() {
            List<Frame> abandoned;
            boolean retire;
            synchronized (AgentProcessPool.this) {
                if (closed) return;
                closed = true;
                channels.remove(id);
                sessions.values().removeIf(channel -> channel == this);
                servers.values().removeIf(channel -> channel == this);
                inbound.values().removeIf(request -> request.channel() == this);
                initializing.removeIf(request -> request.channel() == this);
                abandoned = openingSessions.stream().filter(frame -> frame.channel() == this).toList();
                openingSessions.removeIf(frame -> frame.channel() == this);
                requests.values().removeIf(request -> request.channel() == this && !"initialize".equals(request.method()) && !lifecycle(request.method()));
                retire = channels.isEmpty();
            }
            opened.fail(new AgentTransport.Stale());
            abandoned.forEach(frame -> frame.completion().fail(new AgentTransport.Stale()));
            if (retire) AgentProcessPool.this.close();
        }
    }
}
