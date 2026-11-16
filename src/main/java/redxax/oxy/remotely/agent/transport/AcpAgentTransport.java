package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.agent.AgentPrompt;

import com.google.gson.JsonPrimitive;
import redxax.oxy.remotely.agent.catalog.AgentIntegration;
import redxax.oxy.remotely.agent.AgentUpdate;
import restudio.rescreen.platform.Async;
import restudio.rebase.agent.AuthorityFence;
import restudio.rescreen.platform.TaskScheduler;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class AcpAgentTransport implements AgentTransport {
    private final Host host;
    private final Authority authority;
    private final TaskScheduler scheduler;
    private final BooleanSupplier current;
    private final AgentMcpEndpoint endpoint;
    private final String cwd;
    private final String scope;
    private Conversation previousConversation;
    private Continuity continuity = Continuity.NEW;
    private final boolean allowDraft;
    private final List<AgentIntegration> integrations;
    private final Consumer<JsonObject> updates;
    private final Consumer<Throwable> onClosed;
    private final String serverId = "restudio:" + UUID.randomUUID();
    private final Map<String, Pending> pending = new HashMap<>();
    private final Map<String, String> inbound = new HashMap<>();
    private volatile Duplex duplex;
    private Async<Duplex> opening;
    private Relay relay;
    private volatile Ready ready;
    private boolean started;
    private volatile boolean closed;
    private boolean terminating;
    private boolean nativeMcp;
    private long nextId;
    private Async<Ready> connecting;
    private TaskScheduler.ScheduledTask connectTimeout;
    private volatile AgentControls.View controls = AgentControls.View.unavailable("Connect To Negotiate Agent Controls");
    private final Map<String, PermissionRequest> permissions = new LinkedHashMap<>();
    private final Set<String> permissionIds = new HashSet<>();
    private JsonObject declaration;
    private Negotiation negotiation;
    private JsonObject agentCapabilities = new JsonObject();
    private volatile PromptCapabilities promptCapabilities = new PromptCapabilities(false, false);
    private boolean sessionOpening;
    private boolean controlPending;
    private int pendingControls;
    private Async<Void> controlReady = Async.completed(null);
    private Async<Void> turnReady = Async.completed(null);
    private Async<JsonObject> waitingPrompt;
    private volatile long controlEpoch;
    private String remoteSessionId = "";
    private volatile Login login;
    private boolean terminalAuthenticated;
    private boolean prompting;
    private long promptSequence;
    private volatile long activePrompt;
    private volatile long permissionPrompt;
    private volatile Admission promptAdmission;
    private volatile Admission executionAdmission;
    private TaskScheduler.ScheduledTask cancelTimeout;
    private final Map<String, ToolCall> toolCalls = new LinkedHashMap<>();
    private int toolCallWeight;
    private final Set<String> incompleteToolCalls = new HashSet<>();
    private long toolReviewPrompt;
    private boolean toolReviewFull;
    private final List<JsonObject> initialUpdates = new ArrayList<>();
    private int initialUpdateBytes;

    private sealed interface PromptPlan permits PromptWait, PromptDispatch { }
    private record PromptWait(Async<JsonObject> result, Async<Void> controls) implements PromptPlan { }
    private record PromptDispatch(Ready ready, long id, Admission prepared, Admission response, Async<Void> settled) implements PromptPlan { }

    public AcpAgentTransport(Host host, TaskScheduler scheduler, AgentMcpEndpoint.Bridge bridge, BooleanSupplier current,
                             String cwd, boolean allowDraft, Consumer<JsonObject> updates, Consumer<Throwable> onClosed) {
        this(host, scheduler, bridge, current, cwd, allowDraft, List.of(), updates, onClosed);
    }

    public AcpAgentTransport(Host host, TaskScheduler scheduler, AgentMcpEndpoint.Bridge bridge, BooleanSupplier current,
                             String cwd, boolean allowDraft, List<AgentIntegration> integrations,
                             Consumer<JsonObject> updates, Consumer<Throwable> onClosed) {
        this(host, scheduler, bridge, current, cwd, allowDraft, integrations, updates, onClosed, "");
    }

    public AcpAgentTransport(Host host, TaskScheduler scheduler, AgentMcpEndpoint.Bridge bridge, BooleanSupplier current,
                             String cwd, boolean allowDraft, List<AgentIntegration> integrations,
                             Consumer<JsonObject> updates, Consumer<Throwable> onClosed, String scope) {
        this.scope = Objects.requireNonNull(scope, "scope");
        this.integrations = List.copyOf(integrations);
        if (this.integrations.size() > 32 || this.integrations.stream().map(AgentIntegration::id).distinct().count() != this.integrations.size()) {
            throw new IllegalArgumentException("Agent Integrations Must Be Unique And Bounded");
        }
        this.host = Objects.requireNonNull(host, "host");
        this.authority = bridge instanceof Authority value ? value : null;
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.current = Objects.requireNonNull(current, "current");
        this.endpoint = new AgentMcpEndpoint(bridge, this::executionCurrent, () -> !closed && current.getAsBoolean());
        if (cwd == null || cwd.isBlank()) throw new IllegalArgumentException("Agent Working Directory Is Required");
        this.cwd = cwd;
        this.allowDraft = allowDraft;
        this.updates = Objects.requireNonNull(updates, "updates");
        this.onClosed = Objects.requireNonNull(onClosed, "onClosed");
    }

    @Override
    public Async<Ready> connect() { return connect(null); }

    @Override
    public synchronized Async<Ready> connect(Conversation previous) {
        if (started) return connecting;
        previousConversation = previous != null && previous.scope().equals(scope) ? previous : null;
        if (previous != null) continuity = Continuity.SAVED_CONTEXT;
        started = true;
        connecting = Async.pending();
        if (closed || !current.getAsBoolean()) {
            connecting.fail(new IllegalStateException("Agent Session Is Unavailable"));
            return connecting;
        }
        try {
            connectTimeout = scheduler.schedule(() -> terminate(new IllegalStateException("ACP Connection Timed Out")), Duration.ofSeconds(30));
            openAgent();
        } catch (Throwable error) { terminate(error); }
        return connecting;
    }

    private void openAgent() {
        Admission start;
        try { start = admission(controlEpoch, null); }
        catch (RuntimeException failure) { terminate(failure); return; }
        Async<Duplex> requested = host.open(start);
        synchronized (this) {
            if (closed || !start.current()) requested.cancel();
            else opening = requested;
        }
        requested.whenComplete((opened, failure) -> {
                synchronized (this) { if (opening == requested) opening = null; }
                if (failure != null) { terminate(failure); return; }
                synchronized (this) {
                    if (closed || !start.current() || !current.getAsBoolean()) { opened.close(); return; }
                    clearToolCalls();
                    duplex = opened;
                }
                try {
                    opened.start(this::receive, this::terminate);
                    JsonObject init = new JsonObject();
                    init.addProperty("protocolVersion", ACP_VERSION);
                    JsonObject clientCapabilities = new JsonObject();
                    JsonObject configCapabilities = new JsonObject();
                    configCapabilities.add("boolean", new JsonObject());
                    JsonObject sessionCapabilities = new JsonObject();
                    sessionCapabilities.add("configOptions", configCapabilities);
                    clientCapabilities.add("session", sessionCapabilities);
                    if (host.terminalAuthentication()) {
                        JsonObject authCapabilities = new JsonObject();
                        authCapabilities.addProperty("terminal", true);
                        clientCapabilities.add("auth", authCapabilities);
                    }
                    init.add("clientCapabilities", clientCapabilities);
                    JsonObject info = new JsonObject();
                    info.addProperty("name", "ReStudio");
                    info.addProperty("version", "1");
                    init.add("clientInfo", info);
                    request("initialize", init, Duration.ofSeconds(15)).whenComplete(this::initialized);
                } catch (Throwable error) { terminate(error); }
            });
    }

    private void initialized(JsonObject response, Throwable failure) {
        if (failure != null) { terminate(failure); return; }
        try {
            JsonElement version = response.get("protocolVersion");
            if (version == null || !version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber()
                    || !"1".equals(version.getAsString())) throw new IllegalStateException("ACP Version 1 Is Required");
            JsonObject capabilities = AgentMcpEndpoint.object(response, "agentCapabilities", false);
            agentCapabilities = capabilities.deepCopy();
            JsonObject promptTypes = AgentMcpEndpoint.object(capabilities, "promptCapabilities", false);
            promptCapabilities = new PromptCapabilities(advertised(promptTypes, "image"), advertised(promptTypes, "embeddedContext"));
            AgentControls.View previous = controls;
            controls = new AgentControls.View(previous.revision() + 1, AcpControls.identity(response), terminalAuthenticated ? AgentControls.Authentication.CONFIRMED : AgentControls.Authentication.UNKNOWN,
                    AcpControls.authMethods(response, host.terminalAuthentication()), previous.models(), previous.modes(), List.of(), List.of(), List.of(), false,
                    "Protocol Negotiated. External Agent Processes Use Your Operating System Account And Are Not Sandboxed By ReStudio Tool Permissions");
            changed();
            JsonObject mcp = AgentMcpEndpoint.object(capabilities, "mcpCapabilities", false);
            JsonElement advertised = mcp.get("acp");
            nativeMcp = allowDraft && advertised instanceof JsonPrimitive value && value.isBoolean() && value.getAsBoolean();
            if (nativeMcp) {
                JsonObject declaration = new JsonObject();
                declaration.addProperty("type", "acp");
                declaration.addProperty("name", "ReStudio");
                declaration.addProperty("serverId", serverId);
                setup(declaration, new Negotiation(ACP_VERSION, MCP_VERSION, Mode.ACP_DRAFT, "Draft MCP-over-ACP Explicitly Enabled"));
            } else {
                host.relay(endpoint).whenComplete((opened, error) -> {
                    if (error != null) { terminate(error); return; }
                    try { opened.admissions(this::executionAdmission, () -> admission(controlEpoch, duplex)); }
                    catch (Throwable bindingFailure) {
                        try { opened.close(); }
                        finally { terminate(bindingFailure); }
                        return;
                    }
                    synchronized (this) {
                        if (closed || !current.getAsBoolean()) { opened.close(); return; }
                        relay = opened;
                    }
                    opened.onClosed(this::terminate);
                    setup(opened.declaration(), new Negotiation(ACP_VERSION, "per-request", Mode.STDIO_RELAY,
                            "Stdio Supports MCP 2026-07-28 Per Request Or An Explicit 2025-11-25 Handshake"));
                });
            }
        } catch (Throwable error) { terminate(error); }
    }

    private void setup(JsonObject declaration, Negotiation negotiation) {
        synchronized (this) {
            this.declaration = declaration.deepCopy();
            this.negotiation = negotiation;
        }
        openSession();
    }

    private Async<Void> openSession() {
        JsonObject params = new JsonObject();
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return unavailable();
            if (sessionOpening) return Async.failed(new IllegalStateException("Agent Session Is Already Opening"));
            sessionOpening = true;
            params.addProperty("cwd", cwd);
            JsonArray servers = new JsonArray();
            servers.add(declaration.deepCopy());
            JsonObject mcp = AgentMcpEndpoint.object(agentCapabilities, "mcpCapabilities", false);
            for (AgentIntegration integration : integrations) {
                if (!integration.enabled()) continue;
                JsonObject server = new JsonObject();
                server.addProperty("name", "integration:" + integration.id());
                if (integration.transport() == AgentIntegration.Transport.STDIO) {
                    server.addProperty("command", integration.endpoint());
                    JsonArray args = new JsonArray();
                    integration.arguments().forEach(args::add);
                    server.add("args", args);
                    server.add("env", new JsonArray());
                } else {
                    String type = integration.transport() == AgentIntegration.Transport.HTTP ? "http" : "sse";
                    JsonElement supported = mcp.get(type);
                    if (!(supported instanceof JsonPrimitive primitive) || !primitive.isBoolean() || !primitive.getAsBoolean()) {
                        sessionOpening = false;
                        IllegalStateException failure = new IllegalStateException("The Agent Does Not Support The Selected " + type.toUpperCase() + " Integration");
                        terminate(failure);
                        return Async.failed(failure);
                    }
                    server.addProperty("type", type);
                    server.addProperty("url", integration.endpoint());
                    server.add("headers", new JsonArray());
                }
                servers.add(server);
            }
            params.add("mcpServers", servers);
        }
        String method = "session/new";
        Conversation previous = previousConversation;
        if (previous != null) {
            JsonObject sessions = AgentMcpEndpoint.object(agentCapabilities, "sessionCapabilities", false);
            if (sessions.has("resume") && sessions.get("resume").isJsonObject()) {
                method = "session/resume";
                continuity = Continuity.RESUMED;
            } else if (advertised(agentCapabilities, "loadSession")) {
                method = "session/load";
                continuity = Continuity.LOADED;
            }
            if (!method.equals("session/new")) params.addProperty("sessionId", previous.sessionId());
        }
        String operation = method;
        Async<Void> completion = Async.pending();
        request(operation, params, Duration.ofSeconds(20)).whenComplete((response, failure) -> {
            synchronized (this) { sessionOpening = false; }
            if (operation.equals("session/new") && failure instanceof Rejected rejected && rejected.code() == -32000) {
                synchronized (this) {
                    if (closed || !current.getAsBoolean()) { completion.fail(new IllegalStateException("Agent Connection Changed")); return; }
                    if (connectTimeout != null) connectTimeout.cancel();
                    connectTimeout = scheduler.schedule(() -> terminate(new IllegalStateException("Agent Sign In Timed Out")), Duration.ofMinutes(10));
                    replace(AgentControls.Authentication.REQUIRED, false, "Sign In With An Advertised Agent Method To Continue");
                }
                changed();
                completion.fail(failure);
                return;
            }
            if (failure != null) {
                if (!operation.equals("session/new") && failure instanceof Rejected) {
                    failure = new ConversationFailure(failure);
                    connecting.fail(failure);
                }
                completion.fail(failure);
                terminate(failure);
                return;
            }
            try {
                String id = operation.equals("session/new") ? AcpControls.required(response, "sessionId", 256) : previous.sessionId();
                List<JsonObject> early;
                List<AgentControls.Config> configs = AcpControls.configs(response);
                Ready value = new Ready(id, negotiation, scope.isEmpty() ? null : new Conversation(id, scope), continuity);
                synchronized (this) {
                    if (closed || !current.getAsBoolean()) { completion.fail(new IllegalStateException("Agent Connection Changed")); return; }
                    remoteSessionId = id;
                    ready = value;
                    AgentControls.View old = controls;
                    controls = new AgentControls.View(old.revision() + 1, old.identity(), old.authentication(), old.authMethods(),
                            AcpControls.selector(configs, "model", response), AcpControls.selector(configs, "mode", response), configs,
                            response.has("availableCommands") ? AcpControls.commands(response) : old.commands(), List.of(), true,
                            "Connected. External Integrations Have Their Own Permissions And Do Not Receive ReStudio Access Grants");
                    if (connectTimeout != null) connectTimeout.cancel();
                    early = List.copyOf(initialUpdates);
                    initialUpdates.clear();
                    initialUpdateBytes = 0;
                }
                for (JsonObject event : early) if (id.equals(AgentMcpEndpoint.string(event, "sessionId"))) {
                    String type = AgentMcpEndpoint.string(AgentMcpEndpoint.object(event, "update", true), "sessionUpdate");
                    if (!operation.equals("session/load") || type.equals("config_option_update") || type.equals("available_commands_update") || type.equals("current_mode_update")) updated(event);
                }
                changed();
                connecting.complete(value);
                completion.complete(null);
            } catch (Throwable error) { completion.fail(error); terminate(error); }
        });
        return completion;
    }

    @Override
    public boolean available() { return !closed && ready != null && current.getAsBoolean(); }

    @Override
    public AgentControls.View controls() { return controls; }

    @Override
    public Async<Void> authenticate(String methodId) { return authenticate(controls.revision(), methodId); }

    @Override
    public Async<Void> authenticate(long revision, String methodId) {
        AgentControls.AuthMethod selected;
        long epoch;
        Admission prepared;
        synchronized (this) {
            if (closed || !current.getAsBoolean() || declaration == null) return unavailable();
            if (controls.revision() != revision) return staleControls();
            if (controlPending || sessionOpening || ready != null) return Async.failed(new IllegalStateException("Sign In Is Available Before Session Creation"));
            selected = controls.authMethods().stream().filter(method -> method.id().equals(methodId)).findFirst().orElse(null);
            if (selected == null) return Async.failed(new IllegalArgumentException("Choose An Advertised Authentication Method"));
            if (!selected.available()) return Async.failed(new IllegalStateException(selected.detail()));
            controlPending = true;
            epoch = controlEpoch;
            try { prepared = admission(epoch, duplex); }
            catch (RuntimeException failure) { controlPending = false; return Async.failed(failure); }
            replace(AgentControls.Authentication.IN_PROGRESS, false, "Complete Sign In In The Agent's Own Login Flow");
            if (connectTimeout != null) connectTimeout.cancel();
            connectTimeout = scheduler.schedule(() -> terminate(new IllegalStateException("Agent Sign In Timed Out")), Duration.ofMinutes(10));
        }
        changed();
        Async<Void> result = Async.pending();
        if ("terminal".equals(selected.type())) {
            terminalAuthenticate(selected, epoch, prepared, result);
            return result;
        }
        JsonObject params = new JsonObject();
        params.addProperty("methodId", selected.id());
        request("authenticate", params, Duration.ofMinutes(10), prepared, prepared).whenComplete((response, failure) -> {
            synchronized (this) {
                controlPending = false;
                if (closed || !current.getAsBoolean() || controlEpoch != epoch) { result.fail(new IllegalStateException("Agent Connection Changed")); return; }
                replace(failure == null ? AgentControls.Authentication.CONFIRMED : AgentControls.Authentication.REQUIRED, false,
                        failure == null ? "Agent Confirmed Authentication. Opening Conversation" : "Agent Sign In Failed. Choose A Method And Retry");
            }
            changed();
            if (failure != null) { result.fail(failure); return; }
            openSession().whenComplete((ignored, error) -> { if (error == null) result.complete(null); else result.fail(error); });
        });
        return result;
    }

    @Override
    public Login login() { return login; }

    private void terminalAuthenticate(AgentControls.AuthMethod selected, long epoch, Admission prepared, Async<Void> result) {
        host.login(new TerminalAuth(selected.id(), selected.arguments(), selected.environment()), prepared).whenComplete((opened, failure) -> {
            if (failure != null) {
                synchronized (this) {
                    controlPending = false;
                    if (!closed && current.getAsBoolean() && controlEpoch == epoch) replace(AgentControls.Authentication.REQUIRED, false, "Could Not Open The Agent Login Terminal");
                }
                changed();
                result.fail(failure);
                return;
            }
            synchronized (this) {
                if (closed || !current.getAsBoolean() || controlEpoch != epoch) { opened.close(); result.fail(new IllegalStateException("Agent Sign In Changed")); return; }
                login = opened;
                replace(AgentControls.Authentication.IN_PROGRESS, false, "Complete Sign In In The Agent Login Terminal");
            }
            changed();
            opened.completion().whenComplete((code, error) -> {
                Duplex previous;
                Relay previousRelay;
                synchronized (this) {
                    if (login == opened) login = null;
                    controlPending = false;
                    if (closed || !current.getAsBoolean() || controlEpoch != epoch) { result.fail(new IllegalStateException("Agent Sign In Changed")); return; }
                    if (error != null || code == null || code != 0) {
                        replace(AgentControls.Authentication.REQUIRED, false, "Agent Sign In Did Not Finish Successfully");
                        changed();
                        result.fail(new IllegalStateException("Agent Sign In Did Not Finish Successfully"));
                        return;
                    }
                    previous = duplex;
                    duplex = null;
                    previousRelay = relay;
                    relay = null;
                    declaration = null;
                    terminalAuthenticated = true;
                    replace(AgentControls.Authentication.CONFIRMED, false, "Agent Login Finished. Reinitializing The ACP Connection");
                }
                try {
                    if (previousRelay != null) previousRelay.close();
                    if (previous != null) previous.close();
                    connecting.whenComplete((ready, rejected) -> { if (rejected == null) result.complete(null); else result.fail(rejected); });
                    openAgent();
                    changed();
                } catch (Throwable rejected) { result.fail(rejected); terminate(rejected); }
            });
        });
    }

    @Override
    public Async<Void> setModel(String modelId) { return setModel(controls.revision(), modelId); }

    @Override
    public Async<Void> setModel(long revision, String modelId) { return setCategory(revision, "model", modelId); }

    @Override
    public Async<Void> setMode(String modeId) { return setMode(controls.revision(), modeId); }

    @Override
    public Async<Void> setMode(long revision, String modeId) {
        AgentControls.View state = controls;
        if (!state.configs().isEmpty()) return setCategory(revision, "mode", modeId);
        if (!state.modes().available() || state.modes().options().stream().noneMatch(option -> option.id().equals(modeId))) {
            return Async.failed(new IllegalArgumentException("Choose An Advertised Session Mode"));
        }
        return change(revision, "session/set_mode", "modeId", new JsonPrimitive(modeId), null,
                () -> controls.configs().isEmpty() && state.modes().options().equals(controls.modes().options()), response -> {
            synchronized (this) {
                AgentControls.View old = controls;
                controls = new AgentControls.View(old.revision() + 1, old.identity(), old.authentication(), old.authMethods(), old.models(),
                        new AgentControls.Selector(modeId, old.modes().options(), true, old.modes().detail()), old.configs(), old.commands(), old.permissions(), true, old.detail());
            }
            changed();
        });
    }

    private Async<Void> setCategory(long revision, String category, String value) {
        for (AgentControls.Config config : controls.configs()) if (category.equals(config.category())) return setConfig(revision, config.id(), value);
        return Async.failed(new IllegalStateException("The Agent Has Not Advertised A " + category + " Config Option"));
    }

    @Override
    public Async<Void> setConfig(String configId, String value) { return setConfig(controls.revision(), configId, value); }

    @Override
    public Async<Void> setConfig(long revision, String configId, String value) {
        AgentControls.Config config = config(configId);
        if (config == null || !config.available() || !"select".equals(config.type()) || config.options().stream().noneMatch(option -> option.id().equals(value))) {
            return Async.failed(new IllegalArgumentException("Choose An Advertised Configuration Value"));
        }
        return change(revision, "session/set_config_option", "configId", new JsonPrimitive(configId), new JsonPrimitive(value),
                () -> sameConfig(config, config(configId)), this::configured);
    }

    @Override
    public Async<Void> setBooleanConfig(String configId, boolean value) { return setBooleanConfig(controls.revision(), configId, value); }

    @Override
    public Async<Void> setBooleanConfig(long revision, String configId, boolean value) {
        AgentControls.Config config = config(configId);
        if (config == null || !config.available() || !"boolean".equals(config.type())) return Async.failed(new IllegalArgumentException("Choose An Advertised Boolean Option"));
        return change(revision, "session/set_config_option", "configId", new JsonPrimitive(configId), new JsonPrimitive(value),
                () -> sameConfig(config, config(configId)), this::configured);
    }

    private AgentControls.Config config(String id) {
        return controls.configs().stream().filter(config -> config.id().equals(id)).findFirst().orElse(null);
    }

    private static boolean sameConfig(AgentControls.Config previous, AgentControls.Config current) {
        return current != null && previous.id().equals(current.id()) && previous.name().equals(current.name())
                && previous.category().equals(current.category()) && previous.type().equals(current.type()) && previous.options().equals(current.options()) && current.available();
    }

    private Async<Void> change(long revision, String method, String key, JsonPrimitive selected, JsonPrimitive value,
                               BooleanSupplier valid, Consumer<JsonObject> apply) {
        JsonObject params = new JsonObject();
        long epoch;
        Admission prepared;
        Async<Void> previous;
        Async<Void> turn;
        Async<Void> settled;
        synchronized (this) {
            if (closed || !current.getAsBoolean() || ready == null) return Async.failed(new IllegalStateException("Agent Is Not Connected"));
            if (controls.revision() != revision) return Async.failed(new IllegalStateException("Agent Controls Changed. Review The Current State"));
            epoch = controlEpoch;
            try { prepared = admission(epoch, duplex); }
            catch (RuntimeException failure) { return Async.failed(failure); }
            if (pendingControls >= 16) return Async.failed(new IllegalStateException("Too Many Agent Choices Are Waiting"));
            previous = controlReady;
            turn = turnReady;
            settled = Async.pending();
            controlReady = settled;
            pendingControls++;
            controlPending = true;
            params.addProperty("sessionId", ready.sessionId());
        }
        params.add(key, selected);
        if (value != null) {
            params.add("value", value);
            if (value.isBoolean()) params.addProperty("type", "boolean");
        }
        return previous.handle((ignored, failure) -> null).thenCompose(ignored -> turn).thenCompose(ignored -> {
            prepared.admit();
            if (!valid.getAsBoolean()) return Async.failed(new IllegalStateException("The Agent Choice Changed While Waiting"));
            return request(method, params, Duration.ofSeconds(20), prepared, prepared);
        }).thenAccept(response -> {
            prepared.admit();
            apply.accept(response);
        }).whenComplete((ignored, failure) -> {
            synchronized (this) {
                pendingControls--;
                controlPending = pendingControls > 0;
            }
            if (failure == null) settled.complete(null);
            else settled.fail(failure);
        });
    }

    private void configured(JsonObject response) {
        if (!response.has("configOptions")) throw new IllegalArgumentException("Agent Did Not Return Configuration State");
        List<AgentControls.Config> configs = AcpControls.configs(response);
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return;
            AgentControls.View old = controls;
            controls = new AgentControls.View(old.revision() + 1, old.identity(), old.authentication(), old.authMethods(),
                    AcpControls.selector(configs, "model", response), AcpControls.selector(configs, "mode", response), configs,
                    old.commands(), old.permissions(), old.connected(), old.detail());
        }
        changed();
    }

    private synchronized void replace(AgentControls.Authentication authentication, boolean connected, String detail) {
        AgentControls.View old = controls;
        controls = new AgentControls.View(old.revision() + 1, old.identity(), authentication, old.authMethods(), old.models(), old.modes(),
                old.configs(), old.commands(), old.permissions(), connected, detail);
    }

    private void changed() {
        JsonObject event = new JsonObject();
        event.addProperty("sessionId", remoteSessionId);
        JsonObject update = new JsonObject();
        update.addProperty("sessionUpdate", "_restudio_controls");
        event.add("update", update);
        updates.accept(event);
    }

    @Override
    public void invalidateControls() {
        synchronized (this) {
            permissionPrompt = 0;
            promptAdmission = null;
            replace(controls.authentication(), controls.connected(), "Agent Access Changed. Review Current Controls");
            refreshPermissions();
        }
        cancelPermissions();
        changed();
    }

    private static Async<Void> staleControls() { return Async.failed(new IllegalStateException("Agent Controls Changed. Review The Current State")); }

    private static Async<Void> unavailable() { return Async.failed(new IllegalStateException("Agent Connection Is Unavailable")); }

    private static boolean advertised(JsonObject capabilities, String name) {
        return capabilities.get(name) instanceof JsonPrimitive value && value.isBoolean() && value.getAsBoolean();
    }

    @Override public PromptCapabilities promptCapabilities() { return promptCapabilities; }

    @Override public void validatePrompt(AgentPrompt prompt) {
        AgentTransport.super.validatePrompt(prompt);
        Ready value = ready;
        if (value == null || closed || !current.getAsBoolean()) throw new IllegalStateException("Agent Is Not Connected");
    }

    private static JsonObject promptParams(AgentPrompt payload, String sessionId) {
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", sessionId);
        JsonArray prompt = new JsonArray();
        if (!payload.text().isBlank()) {
            JsonObject content = new JsonObject();
            content.addProperty("type", "text");
            content.addProperty("text", payload.text());
            prompt.add(content);
        }
        int index = 0;
        for (AgentPrompt.Attachment file : payload.attachments()) {
            JsonObject content = new JsonObject();
            if (file.image()) {
                content.addProperty("type", "image");
                content.addProperty("mimeType", file.mimeType());
                content.addProperty("data", file.data());
            } else {
                content.addProperty("type", "resource");
                JsonObject resource = new JsonObject();
                resource.addProperty("uri", "attachment:///" + ++index + "/" + uriName(file.name()));
                resource.addProperty("mimeType", file.mimeType());
                resource.addProperty("blob", file.data());
                content.add("resource", resource);
            }
            prompt.add(content);
        }
        params.add("prompt", prompt);
        return params;
    }

    private static String uriName(String name) {
        StringBuilder encoded = new StringBuilder();
        for (byte value : name.getBytes(StandardCharsets.UTF_8)) {
            int octet = value & 255;
            if (octet >= 'a' && octet <= 'z' || octet >= 'A' && octet <= 'Z' || octet >= '0' && octet <= '9' || octet == '-' || octet == '_' || octet == '.') encoded.append((char) octet);
            else encoded.append('%').append("0123456789ABCDEF".charAt(octet >>> 4)).append("0123456789ABCDEF".charAt(octet & 15));
        }
        return encoded.toString();
    }

    @Override public Async<JsonObject> prompt(String text) { return prompt(AgentPrompt.text(text)); }
    @Override public Async<JsonObject> prompt(String text, Admission origin) { return prompt(AgentPrompt.text(text), origin); }
    @Override public Async<JsonObject> prompt(AgentPrompt payload) { return prompt(payload, null); }

    @Override
    public Async<JsonObject> prompt(AgentPrompt payload, Admission origin) { return prompt(payload, origin, () -> { }); }

    @Override
    public Async<JsonObject> prompt(AgentPrompt payload, Admission origin, Runnable dispatched) {
        return prompt(payload, origin == null ? null : new PromptAdmission(origin, origin), dispatched, null);
    }

    @Override
    public Async<JsonObject> prompt(AgentPrompt payload, PromptAdmission origin, Runnable dispatched) { return prompt(payload, origin, dispatched, null); }

    private Async<JsonObject> prompt(AgentPrompt payload, PromptAdmission origin, Runnable dispatched, Async<JsonObject> waiting) {
        PromptPlan plan;
        try {
            validatePrompt(payload);
            plan = admitPrompt(origin, waiting);
        } catch (RuntimeException failure) { return Async.failed(failure); }
        if (plan instanceof PromptWait deferred) return waitForControls(payload, origin, dispatched, deferred.result(), deferred.controls());
        PromptDispatch started = (PromptDispatch) plan;
        JsonObject params = promptParams(payload, started.ready().sessionId());
        return request("session/prompt", params, null, started.prepared(), started.response(), dispatched).whenComplete((reply, failure) -> {
            TaskScheduler.ScheduledTask cancelled;
            synchronized (this) {
                if (activePrompt != started.id()) return;
                permissionPrompt = 0;
                promptAdmission = null;
                activePrompt = 0;
                prompting = false;
                cancelled = cancelTimeout;
                cancelTimeout = null;
            }
            if (cancelled != null) cancelled.cancel();
            cancelPermissions();
            started.settled().complete(null);
        });
    }

    private synchronized PromptPlan admitPrompt(PromptAdmission origin, Async<JsonObject> waiting) {
        Ready value = ready;
        if (value == null || closed || !current.getAsBoolean()) throw new IllegalStateException("Agent Is Not Connected");
        if (waiting != null && waitingPrompt != waiting || waitingPrompt != null && waitingPrompt != waiting) throw new Stale();
        if (prompting) throw new IllegalStateException("An Agent Turn Is Already Running");
        if (controlPending) {
            Async<JsonObject> deferred = waiting == null ? Async.pending() : waiting;
            waitingPrompt = deferred;
            return new PromptWait(deferred, controlReady);
        }
        waitingPrompt = null;
        if (promptSequence == Long.MAX_VALUE) throw new IllegalStateException("Agent Prompt Identity Is Exhausted");
        Admission base = admission(controlEpoch, duplex);
        if (origin != null) {
            origin.dispatch().admit();
            origin.response().admit();
            Admission channel = base;
            base = new Admission(origin.response().authority(), () -> origin.response().identity().getAsBoolean() && channel.current(), origin.response()::authority);
        }
        long promptId = ++promptSequence;
        prompting = true;
        Async<Void> settled = Async.pending();
        turnReady = settled;
        activePrompt = promptId;
        permissionPrompt = promptId;
        Admission response = narrow(base, () -> activePrompt == promptId);
        Admission prepared = narrow(response, () -> permissionPrompt == promptId);
        promptAdmission = prepared;
        executionAdmission = prepared;
        Admission dispatch = origin == null ? prepared
                : new Admission(origin.dispatch().authority(), () -> origin.dispatch().current() && prepared.current());
        return new PromptDispatch(value, promptId, dispatch, response, settled);
    }

    private Async<JsonObject> waitForControls(AgentPrompt payload, PromptAdmission origin, Runnable dispatched, Async<JsonObject> result, Async<Void> controls) {
        controls.whenComplete((ignored, failure) -> {
            if (failure != null) {
                synchronized (this) { if (waitingPrompt == result) waitingPrompt = null; }
                result.fail(failure);
                return;
            }
            Async<JsonObject> resumed = prompt(payload, origin, dispatched, result);
            if (resumed != result) resumed.whenComplete((response, rejected) -> {
                if (rejected == null) result.complete(response);
                else result.fail(rejected);
            });
        });
        return result;
    }

    @Override
    public void cancel() {
        Async<JsonObject> waiting;
        synchronized (this) { waiting = waitingPrompt; waitingPrompt = null; }
        if (waiting != null) {
            JsonObject cancelled = new JsonObject();
            cancelled.addProperty("stopReason", "cancelled");
            waiting.complete(cancelled);
            return;
        }
        Ready value;
        Admission prepared;
        long promptId;
        synchronized (this) {
            value = ready;
            if (value == null || !prompting || activePrompt == 0) return;
            promptId = activePrompt;
            permissionPrompt = 0;
            promptAdmission = null;
            try { prepared = narrow(admission(controlEpoch, duplex), () -> activePrompt == promptId); }
            catch (RuntimeException unavailable) { prepared = null; }
        }
        if (prepared == null) {
            cancelFailed(promptId, new IllegalStateException("Agent Cancellation Authority Is Unavailable"));
            return;
        }
        TaskScheduler.ScheduledTask timer;
        try {
            timer = scheduler.schedule(() -> cancelFailed(promptId,
                    new IllegalStateException("Agent Did Not Finish Cancelling. Reconnect To Continue")), Duration.ofSeconds(5));
        } catch (RuntimeException failure) {
            cancelFailed(promptId, failure);
            return;
        }
        synchronized (this) {
            if (closed || activePrompt != promptId || cancelTimeout != null) {
                timer.cancel();
                return;
            }
            cancelTimeout = timer;
        }
        JsonObject params = new JsonObject();
        params.addProperty("sessionId", value.sessionId());
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.addProperty("method", "session/cancel");
        message.add("params", params);
        sendAsync(message, prepared).whenComplete((ignored, failure) -> {
            if (failure != null) cancelFailed(promptId, failure);
        });
        try { cancelPermissions(); }
        catch (RuntimeException failure) { cancelFailed(promptId, failure); }
    }

    private void cancelFailed(long promptId, Throwable failure) {
        synchronized (this) {
            if (closed || activePrompt != promptId || !prompting) return;
            ready = null;
        }
        terminate(failure);
    }

    private boolean executionCurrent() {
        Admission original = executionAdmission;
        return !closed && current.getAsBoolean() && original != null && original.current();
    }

    private Admission executionAdmission() {
        Admission original = executionAdmission;
        if (original == null) throw new IllegalStateException("No Agent Turn Has Started. Send A Message Before Calling Tools");
        if (!prompting || activePrompt == 0) throw new IllegalStateException("The Agent Turn Has Finished. Send A New Message Before Calling Tools");
        if (permissionPrompt != activePrompt) throw new IllegalStateException("The Agent Turn Was Cancelled Or Its Access Was Changed");
        if (!original.authority().current()) throw new IllegalStateException("The Original Agent Access Changed Or Expired. Reconnect The Agent");
        if (!original.identity().getAsBoolean()) throw new IllegalStateException("The Agent Turn Context Changed. Send A New Message With The Current Selection");
        Admission channel = admission(controlEpoch, duplex);
        if (!channel.current()) throw new IllegalStateException("The Agent Connection Changed. Reconnect The Agent");
        return new Admission(original.authority(), () -> original.current() && channel.current(), original::authority);
    }

    private Admission activeAdmission() {
        Admission original = promptAdmission;
        if (original == null || !original.current()) throw new Stale();
        Admission channel = admission(controlEpoch, duplex);
        return new Admission(original.authority(), () -> original.current() && channel.current(), original::authority);
    }

    private Admission admission(long epoch, Duplex expected) {
        AuthorityFence.Stamp captured = authority == null ? null : authority.dispatchAuthority();
        if (captured == null) throw new IllegalStateException("Captured Agent Dispatch Authority Is Unavailable");
        return new Admission(captured, () -> !closed && current.getAsBoolean() && controlEpoch == epoch && duplex == expected,
                authority::dispatchAuthority);
    }

    private static Admission narrow(Admission admitted, BooleanSupplier identity) {
        return new Admission(admitted.authority(), () -> admitted.identity().getAsBoolean() && identity.getAsBoolean(), admitted::authority);
    }

    private Async<JsonObject> request(String method, JsonObject params, Duration timeout) {
        try {
            Admission prepared = admission(controlEpoch, duplex);
            return request(method, params, timeout, prepared, prepared);
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Async<JsonObject> request(String method, JsonObject params, Duration timeout, Admission prepared, Admission response) {
        return request(method, params, timeout, prepared, response, () -> { });
    }

    private Async<JsonObject> request(String method, JsonObject params, Duration timeout, Admission prepared, Admission response, Runnable dispatched) {
        Pending value = new Pending(Async.pending(), response);
        Admission dispatch = narrow(prepared, () -> value.live);
        String id;
        synchronized (this) {
            if (closed || duplex == null || !current.getAsBoolean()) return Async.failed(new IllegalStateException("ACP Transport Is Unavailable"));
            if (!dispatch.current()) return Async.failed(new Stale());
            if (pending.size() >= 8) return Async.failed(new IllegalStateException("Too Many ACP Requests"));
            id = "restudio:" + ++nextId;
            pending.put(id, value);
        }
        value.result.onCancel(() -> rejectPending(id, value, new Stale()));
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.addProperty("id", id);
        message.addProperty("method", method);
        message.add("params", params);
        try {
            TaskScheduler.ScheduledTask timer = timeout == null ? null : scheduler.schedule(() -> timeoutPending(id, value), timeout);
            boolean live;
            synchronized (this) {
                value.timeout = timer;
                live = value.live && pending.get(id) == value;
            }
            if (!live) { if (timer != null) timer.cancel(); return value.result; }
            sendAsync(message, dispatch).whenComplete((ignored, failure) -> {
                if (failure != null) rejectPending(id, value, failure);
                else dispatched.run();
            });
        } catch (Throwable failure) { rejectPending(id, value, failure); }
        return value.result;
    }

    private void timeoutPending(String id, Pending value) {
        synchronized (this) {
            if (!value.live || pending.get(id) != value) return;
            pending.remove(id);
            value.live = false;
        }
        IllegalStateException failure = new IllegalStateException("ACP Request Timed Out");
        try { terminate(failure); }
        finally { value.result.fail(failure); }
    }

    private void rejectPending(String id, Pending value, Throwable failure) {
        synchronized (this) {
            if (pending.get(id) != value) return;
            pending.remove(id);
            value.live = false;
        }
        if (value.timeout != null) value.timeout.cancel();
        value.result.fail(failure);
    }

    private void receive(String line) {
        try {
            synchronized (this) { if (closed || !current.getAsBoolean()) return; }
            JsonObject message = AgentMcpEndpoint.parseFrame(line);
            if (!"2.0".equals(AgentMcpEndpoint.string(message, "jsonrpc"))) throw new IllegalArgumentException("Invalid ACP Message");
            JsonElement id = message.get("id");
            if (!message.has("method")) {
                if (id == null || !id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()) return;
                Pending value;
                synchronized (this) { value = pending.remove(id.getAsString()); }
                if (value == null) return;
                value.live = false;
                if (value.timeout != null) value.timeout.cancel();
                if (!value.admission.current()) { value.result.fail(new Stale()); return; }
                try {
                    if (message.has("error")) {
                        JsonObject error = AgentMcpEndpoint.object(message, "error", true);
                        JsonElement code = error.get("code");
                        if (code == null || !code.isJsonPrimitive() || !code.getAsJsonPrimitive().isNumber()
                                || code.getAsDouble() != code.getAsInt()) throw new IllegalArgumentException("Invalid ACP Error");
                        value.result.fail(new Rejected(code.getAsInt()));
                    } else value.result.complete(AgentMcpEndpoint.object(message, "result", true));
                } catch (Throwable error) { value.result.fail(error); throw error; }
                return;
            }
            String method = AgentMcpEndpoint.string(message, "method");
            JsonObject params = AgentMcpEndpoint.object(message, "params", false);
            if (id == null) {
                if ("$/cancel_request".equals(method)) {
                    JsonElement cancelled = params.get("requestId");
                    String logical;
                    synchronized (this) { logical = cancelled == null ? null : inbound.get(cancelled.toString()); }
                    if (logical != null) endpoint.cancel(new JsonPrimitive(logical));
                    if (cancelled != null) cancelPermission(cancelled.toString());
                } else if ("session/update".equals(method)) updated(params);
                return;
            }
            if (!"mcp/message".equals(method)) {
                if ("session/request_permission".equals(method)) {
                    permission(id, params);
                    return;
                }
                send(AgentMcpEndpoint.error(id, new AgentMcpEndpoint.Failure(-32601, "ACP Client Capability Is Unavailable", null)));
                return;
            }
            mcp(id, params);
        } catch (Throwable failure) { terminate(failure); }
    }

    private void mcp(JsonElement outerId, JsonObject envelope) {
        try {
            String method = AgentMcpEndpoint.string(envelope, "method");
            Admission prepared = AgentMcpEndpoint.metadata(method) ? admission(controlEpoch, duplex) : executionAdmission();
            prepared.admit();
            if (!AgentMcpEndpoint.validId(outerId)) throw new AgentMcpEndpoint.Failure(-32600, "ACP Request ID Is Invalid", null);
            if (!nativeMcp || !serverId.equals(AgentMcpEndpoint.string(envelope, "serverId"))) {
                throw new AgentMcpEndpoint.Failure(-33001, "MCP Server Registration Is Unavailable", null);
            }
            String requestId = AgentMcpEndpoint.string(envelope, "requestId");
            if (requestId.length() > 256) throw new AgentMcpEndpoint.Failure(-32602, "MCP Request ID Exceeds Limit", null);
            JsonObject params = AgentMcpEndpoint.object(envelope, "params", false);
            synchronized (this) {
                if (inbound.size() >= AgentMcpEndpoint.MAX_ACTIVE_REQUESTS) throw new AgentMcpEndpoint.Failure(-33000, "MCP Request Limit Reached", null);
                if (inbound.containsKey(outerId.toString()) || inbound.containsValue(requestId)) {
                    throw new AgentMcpEndpoint.Failure(-32602, "MCP Request Is Already Active", null);
                }
                inbound.put(outerId.toString(), requestId);
            }
            JsonObject inner = new JsonObject();
            inner.addProperty("jsonrpc", "2.0");
            inner.addProperty("id", requestId);
            inner.addProperty("method", method);
            inner.add("params", params);
            endpoint.receive(inner, false).whenComplete((response, failure) -> {
                synchronized (this) { inbound.remove(outerId.toString()); if (closed || !current.getAsBoolean()) return; }
                if (failure != null) sendAsync(AgentMcpEndpoint.error(outerId, new AgentMcpEndpoint.Failure(-33002, "MCP Provider Failed", null)), prepared);
                else if (response == null) sendAsync(AgentMcpEndpoint.error(outerId, new AgentMcpEndpoint.Failure(-33002, "MCP Provider Returned No Outcome", null)), prepared);
                else {
                    JsonObject carrier = new JsonObject();
                    String outcome = response.has("result") ? "result" : "error";
                    carrier.add(outcome, response.get(outcome));
                    sendAsync(AgentMcpEndpoint.response(outerId, "result", carrier), prepared);
                }
            });
        } catch (Throwable failure) { send(AgentMcpEndpoint.error(outerId, failure)); }
    }

    private void updated(JsonObject params) {
        JsonObject update = AgentMcpEndpoint.object(params, "update", true);
        String id = AcpControls.required(params, "sessionId", 256);
        String type = AgentMcpEndpoint.string(update, "sessionUpdate");
        boolean control = "config_option_update".equals(type) || "available_commands_update".equals(type) || "current_mode_update".equals(type);
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return;
            if (ready == null) {
                if (continuity == Continuity.LOADED && !control) return;
                if (sessionOpening && initialUpdates.size() >= 128 && control) throw new IllegalStateException("Agent Initial Configuration Exceeds Its Limits");
                if (sessionOpening && initialUpdates.size() < 128) {
                    JsonObject pendingUpdate = params;
                    boolean fits = AgentMcpEndpoint.fits(params, 65536);
                    if (!fits) {
                        if ("tool_call".equals(type) || "tool_call_update".equals(type)) {
                            pendingUpdate = new JsonObject();
                            pendingUpdate.addProperty("sessionId", id);
                            pendingUpdate.add("update", AgentUpdate.display(update));
                            fits = AgentMcpEndpoint.fits(pendingUpdate, 65536);
                        }
                    }
                    if (fits) {
                        int size = pendingUpdate.toString().length();
                        if (initialUpdateBytes + size <= 262144) {
                            initialUpdates.add(pendingUpdate.deepCopy());
                            initialUpdateBytes += size;
                        } else if (control) throw new IllegalStateException("Agent Initial Configuration Exceeds Its Limits");
                    } else if (control) throw new IllegalStateException("Agent Initial Configuration Exceeds Its Limits");
                }
                return;
            }
            if (!ready.sessionId().equals(id)) return;
        }
        if (!control && !executionCurrent()) return;
        if ("tool_call".equals(type) || "tool_call_update".equals(type)) {
            synchronized (this) {
                ToolCall admitted = mergeToolCall(update);
                params = params.deepCopy();
                JsonObject merged = admitted.raw.deepCopy();
                merged.addProperty("sessionUpdate", type);
                params.add("update", merged);
                params.remove("_restudio_toolElapsedMillis");
                if (admitted.started != null && terminalTool(merged)) {
                    params.addProperty("_restudio_toolElapsedMillis", Math.max(1, (System.nanoTime() - admitted.started) / 1_000_000L));
                }
            }
            cancelObsoletePermissions();
        }
        if ("config_option_update".equals(type)) configured(update);
        else if ("available_commands_update".equals(type)) {
            List<AgentControls.Command> commands = AcpControls.commands(update);
            synchronized (this) {
                AgentControls.View old = controls;
                controls = new AgentControls.View(old.revision() + 1, old.identity(), old.authentication(), old.authMethods(), old.models(), old.modes(),
                        old.configs(), commands, old.permissions(), old.connected(), old.detail());
            }
        } else if ("current_mode_update".equals(type) && controls.configs().isEmpty()) {
            String mode = AcpControls.required(update, "currentModeId", 256);
            synchronized (this) {
                AgentControls.View old = controls;
                if (old.modes().options().stream().noneMatch(option -> option.id().equals(mode))) throw new IllegalArgumentException("Agent Updated An Unknown Mode");
                controls = new AgentControls.View(old.revision() + 1, old.identity(), old.authentication(), old.authMethods(), old.models(),
                        new AgentControls.Selector(mode, old.modes().options(), true, old.modes().detail()), old.configs(), old.commands(), old.permissions(), old.connected(), old.detail());
            }
        }
        updates.accept(params.deepCopy());
    }

    private void permission(JsonElement id, JsonObject params) {
        try {
            if (!AgentMcpEndpoint.validId(id)) throw new AgentMcpEndpoint.Failure(-32600, "ACP Request ID Is Invalid", null);
            if (!AgentMcpEndpoint.fits(params, 65536)) throw new AgentMcpEndpoint.Failure(-32602, "ACP Permission Request Exceeds Bounds", null);
            boolean cancelled;
            synchronized (this) {
                if (closed || !current.getAsBoolean() || ready == null || !ready.sessionId().equals(AgentMcpEndpoint.string(params, "sessionId"))) {
                    throw new AgentMcpEndpoint.Failure(-32602, "ACP Session Is Unavailable", null);
                }
                cancelled = !prompting || activePrompt == 0 || permissionPrompt != activePrompt || promptAdmission == null || !promptAdmission.current();
            }
            if (cancelled) { send(permissionResponse(id, null)); return; }
            JsonObject call = AgentMcpEndpoint.object(params, "toolCall", true);
            List<AgentControls.Option> options = AcpControls.permissionOptions(params);
            String callId = AcpControls.required(call, "toolCallId", 256);
            String token = UUID.randomUUID().toString();
            PermissionRequest request = null;
            synchronized (this) {
                if (closed || !current.getAsBoolean() || ready == null || !ready.sessionId().equals(AgentMcpEndpoint.string(params, "sessionId"))) {
                    throw new AgentMcpEndpoint.Failure(-32602, "ACP Session Is Unavailable", null);
                }
                if (prompting && activePrompt != 0 && permissionPrompt == activePrompt && promptAdmission != null && promptAdmission.current()) {
                    if (permissionIds.size() >= 16 || permissionIds.contains(id.toString())) throw new AgentMcpEndpoint.Failure(-32602, "ACP Permission Request Is Duplicate Or Exceeds Its Limit", null);
                    ToolCall action = mergeToolCall(call);
                    String title = action.payload.title();
                    String reason = action.complete ? reviewReason(action.payload) : "The Complete Tool Action Is Unavailable. Reject Or Cancel It";
                    AgentControls.Permission view = new AgentControls.Permission(token, callId, title.isBlank() ? "Agent Action" : title, options,
                            "This Decision Applies To This Agent Request Only. Agent Actions Can Access Your Operating System Account And External Services",
                            action.payload, controls.identity(), ready.sessionId(), reason.isEmpty(), reason);
                    Admission base = activeAdmission();
                    request = new PermissionRequest(id.deepCopy(), ready.sessionId(), view, activePrompt, action, base, duplex);
                    permissions.put(token, request);
                    permissionIds.add(id.toString());
                    request.timeout = scheduler.schedule(() -> expirePermission(token), Duration.ofMinutes(5));
                    refreshPermissions();
                }
            }
            if (request == null) {
                send(permissionResponse(id, null));
                return;
            }
            cancelObsoletePermissions();
            JsonObject event = new JsonObject();
            event.addProperty("sessionId", request.sessionId);
            JsonObject update = request.action.raw.deepCopy();
            update.addProperty("sessionUpdate", "tool_call_update");
            event.add("update", update);
            updates.accept(event);
            changed();
            if (authority != null && authority.fullAccess()) {
                String once = request.view.options().stream().filter(option -> "allow_once".equals(option.kind())).map(AgentControls.Option::id).findFirst().orElse(null);
                if (once != null) answerPermission(controls.revision(), token, once, true);
            }
        } catch (Throwable failure) {
            cancelObsoletePermissions();
            send(AgentMcpEndpoint.error(id, failure));
        }
    }

    @Override
    public Async<Void> answerPermission(String requestId, String optionId) { return answerPermission(controls.revision(), requestId, optionId); }

    @Override
    public Async<Void> answerPermission(long revision, String requestId, String optionId) {
        return answerPermission(revision, requestId, optionId, false);
    }

    private Async<Void> answerPermission(long revision, String requestId, String optionId, boolean automatic) {
        JsonObject response;
        PermissionRequest request;
        Admission decision;
        synchronized (this) {
            if (closed || !current.getAsBoolean() || !prompting || ready == null) return unavailable();
            if (controls.revision() != revision) return staleControls();
            if (automatic && (authority == null || !authority.fullAccess())) return Async.failed(new Stale());
            request = permissions.get(requestId);
            if (request == null || !ready.sessionId().equals(request.sessionId) || request.promptId != activePrompt
                    || permissionPrompt != request.promptId || !request.action.current || !request.admission.current()) {
                return Async.failed(new IllegalStateException("Permission Request Is No Longer Pending"));
            }
            AgentControls.Option selected = optionId == null ? null : request.view.options().stream().filter(option -> option.id().equals(optionId)).findFirst().orElse(null);
            if (optionId != null && selected == null) return Async.failed(new IllegalArgumentException("Choose An Exact Permission Option"));
            if (selected != null && selected.kind().endsWith("_always")) return Async.failed(new IllegalArgumentException("Only A Decision For This Request Is Supported. Choose A Once Option Or Cancel"));
            if (selected != null && "allow_once".equals(selected.kind()) && !automatic && !request.view.complete()) {
                return Async.failed(new IllegalStateException(request.view.reason()));
            }
            long promptId = request.promptId;
            decision = narrow(request.admission, () -> activePrompt == promptId && permissionPrompt == promptId && request.action.current
                    && (!automatic || authority != null && authority.fullAccess()));
            permissions.remove(requestId);
            if (request.timeout != null) request.timeout.cancel();
            response = permissionResponse(request.wireId, optionId);
            refreshPermissions();
        }
        changed();
        return sendAsync(response, decision).whenComplete((ignored, failure) -> {
            if (failure == null) settlePermission(request);
            else if (failure instanceof Stale) sendCancellation(request);
        });
    }

    private ToolCall mergeToolCall(JsonObject update) {
        String id = AcpControls.required(update, "toolCallId", 256);
        if (toolReviewPrompt != activePrompt) {
            incompleteToolCalls.clear();
            toolReviewFull = false;
            toolReviewPrompt = activePrompt;
        }
        ToolCall previous = toolCalls.get(id);
        if (previous != null && previous.promptId != activePrompt) {
            previous.current = false;
            toolCalls.remove(id);
            toolCallWeight -= previous.weight;
            previous = null;
        }
        JsonObject merged = previous == null ? new JsonObject() : previous.raw.deepCopy();
        for (Map.Entry<String, JsonElement> field : update.entrySet()) {
            if (!"sessionUpdate".equals(field.getKey()) && !field.getValue().isJsonNull()) merged.add(field.getKey(), field.getValue().deepCopy());
        }
        if (previous != null && previous.current && (!toolReviewFull || !previous.complete) && previous.raw.equals(merged)) return previous;
        if (previous != null) {
            previous.current = false;
            toolCalls.remove(id);
            toolCallWeight -= previous.weight;
        }
        AgentUpdate.Payload payload;
        boolean complete = !toolReviewFull && !incompleteToolCalls.contains(id) && (previous == null || previous.complete);
        try {
            payload = AgentUpdate.toolCall(merged);
            if (!complete) payload = AgentUpdate.Payload.empty();
        } catch (AgentUpdate.OutputOverflow overflow) {
            payload = AgentUpdate.Payload.empty();
            complete = false;
            if (incompleteToolCalls.size() < 128) incompleteToolCalls.add(id);
            else toolReviewFull = true;
        }
        if (!complete) merged = AgentUpdate.display(merged);
        int weight = merged.toString().length();
        while (!toolCalls.isEmpty() && (toolCalls.size() >= 128 || toolCallWeight + weight > 262144)) {
            String first = toolCalls.keySet().iterator().next();
            ToolCall removed = toolCalls.remove(first);
            removed.current = false;
            toolCallWeight -= removed.weight;
        }
        Long started = previous != null ? previous.started : terminalTool(merged) ? null : Long.valueOf(System.nanoTime());
        ToolCall admitted = new ToolCall(merged, payload, weight, activePrompt, complete, started);
        toolCalls.put(id, admitted);
        toolCallWeight += weight;
        return admitted;
    }

    private static boolean terminalTool(JsonObject update) {
        JsonElement status = update.get("status");
        return status instanceof JsonPrimitive value && value.isString()
                && ("completed".equals(value.getAsString()) || "failed".equals(value.getAsString()));
    }

    private void cancelObsoletePermissions() {
        List<String> tokens;
        synchronized (this) {
            tokens = permissions.entrySet().stream().filter(entry -> !entry.getValue().action.current).map(Map.Entry::getKey).toList();
        }
        tokens.forEach(this::expirePermission);
    }

    private void clearToolCalls() {
        for (ToolCall call : toolCalls.values()) call.current = false;
        toolCalls.clear();
        toolCallWeight = 0;
        incompleteToolCalls.clear();
        toolReviewPrompt = 0;
        toolReviewFull = false;
    }

    private static String reviewReason(AgentUpdate.Payload payload) {
        if (!payload.toolName().isBlank() && meaningful(payload.input())) return "";
        if (exactInput(payload.kind(), payload.input())) return "";
        if ("edit".equals(payload.kind()) && !payload.content().isEmpty() && payload.content().stream().allMatch(block ->
                "diff".equals(block.type()) && !block.path().isBlank() && block.value() instanceof AgentUpdate.ObjectValue object
                        && object.fields().get("newText") instanceof AgentUpdate.ScalarValue value && "string".equals(value.type()))) return "";
        return "The Agent Has Not Reported A Complete Operation With Exact Input Or An Exact File Diff. Allow Is Unavailable";
    }

    private static boolean exactInput(String kind, AgentUpdate.Value input) {
        if (input instanceof AgentUpdate.ScalarValue scalar && "string".equals(scalar.type()) && !scalar.value().isBlank()) {
            return Set.of("read", "delete", "search", "execute", "fetch", "switch_mode").contains(kind);
        }
        if (!(input instanceof AgentUpdate.ObjectValue object)) return false;
        return switch (kind) {
            case "execute" -> hasInput(object, "command", "argv", "code", "script");
            case "read", "delete" -> hasInput(object, "path", "paths", "file_path", "filePath", "directory");
            case "move" -> hasInput(object, "source", "from", "oldPath") && hasInput(object, "destination", "to", "newPath");
            case "search" -> hasInput(object, "query", "pattern", "regex");
            case "fetch" -> hasInput(object, "url", "uri");
            case "switch_mode" -> hasInput(object, "modeId", "mode");
            default -> false;
        };
    }

    private static boolean hasInput(AgentUpdate.ObjectValue object, String... fields) {
        for (String field : fields) {
            AgentUpdate.Value value = object.fields().get(field);
            if (value instanceof AgentUpdate.ScalarValue scalar && "string".equals(scalar.type()) && !scalar.value().isBlank()) return true;
            if (value instanceof AgentUpdate.ArrayValue array && !array.items().isEmpty() && array.items().stream().allMatch(item ->
                    item instanceof AgentUpdate.ScalarValue scalar && "string".equals(scalar.type()) && !scalar.value().isBlank())) return true;
        }
        return false;
    }

    private static boolean meaningful(AgentUpdate.Value value) {
        if (value instanceof AgentUpdate.ScalarValue scalar) return !"string".equals(scalar.type()) || !scalar.value().isBlank();
        if (value instanceof AgentUpdate.ObjectValue object) return object.fields().values().stream().anyMatch(AcpAgentTransport::meaningful);
        if (value instanceof AgentUpdate.ArrayValue array) return array.items().stream().anyMatch(AcpAgentTransport::meaningful);
        return false;
    }

    private static JsonObject permissionResponse(JsonElement id, String optionId) {
        JsonObject outcome = new JsonObject();
        outcome.addProperty("outcome", optionId == null ? "cancelled" : "selected");
        if (optionId != null) outcome.addProperty("optionId", optionId);
        JsonObject result = new JsonObject();
        result.add("outcome", outcome);
        return AgentMcpEndpoint.response(id, "result", result);
    }

    private void expirePermission(String token) {
        PermissionRequest request;
        synchronized (this) {
            request = permissions.remove(token);
            if (request == null) return;
            refreshPermissions();
        }
        sendCancellation(request);
        changed();
    }

    private void sendCancellation(PermissionRequest request) {
        try {
            Admission cancelled = admission(controlEpoch, request.channel);
            sendAsync(permissionResponse(request.wireId, null), cancelled).whenComplete((ignored, failure) -> {
                if (failure == null) settlePermission(request);
            });
        } catch (RuntimeException ignored) { }
    }

    private synchronized void settlePermission(PermissionRequest request) {
        permissionIds.remove(request.wireId.toString());
    }

    private void cancelPermission(String wireId) {
        String token;
        synchronized (this) {
            token = permissions.entrySet().stream().filter(entry -> entry.getValue().wireId.toString().equals(wireId)).map(Map.Entry::getKey).findFirst().orElse(null);
        }
        if (token != null) expirePermission(token);
    }

    private void cancelPermissions() {
        List<String> tokens;
        synchronized (this) { tokens = List.copyOf(permissions.keySet()); }
        tokens.forEach(this::expirePermission);
    }

    private synchronized void refreshPermissions() {
        AgentControls.View old = controls;
        controls = new AgentControls.View(old.revision() + 1, old.identity(), old.authentication(), old.authMethods(), old.models(), old.modes(),
                old.configs(), old.commands(), permissions.values().stream().filter(request -> permissionPrompt != 0 && request.promptId == permissionPrompt
                        && request.action.current && request.admission.current()).map(request -> request.view).toList(), old.connected(), old.detail());
    }

    private Async<Void> sendAsync(JsonObject message, Admission prepared) {
        if (!prepared.current()) return Async.failed(new Stale());
        Duplex value;
        synchronized (this) {
            if (closed || !current.getAsBoolean() || duplex == null) return unavailable();
            value = duplex;
        }
        if (!prepared.current()) return Async.failed(new Stale());
        if ((message.has("result") || message.has("error")) && !AgentMcpEndpoint.fits(message, AgentMcpEndpoint.MAX_MESSAGE_BYTES)) {
            message = AgentMcpEndpoint.error(message.get("id"), new AgentMcpEndpoint.Failure(-33002, "ACP Response Exceeds Byte Budget", null));
        }
        try {
            return value.send(message, prepared).whenComplete((ignored, failure) -> {
                if (failure != null && !(failure instanceof Stale)) terminate(failure);
            });
        } catch (Throwable failure) {
            if (!(failure instanceof Stale)) terminate(failure);
            return Async.failed(failure);
        }
    }

    private void send(JsonObject message) {
        try { sendAsync(message, admission(controlEpoch, duplex)); }
        catch (RuntimeException failure) { if (!(failure instanceof Stale) && !closed) terminate(failure); }
    }

    private void terminate(Throwable failure) {
        boolean notify;
        synchronized (this) {
            if (closed || terminating) return;
            terminating = true;
            notify = connecting != null && connecting.isDone() && connecting.failure() == null;
        }
        try { if (notify) onClosed.accept(failure == null ? new IllegalStateException("ACP Connection Closed") : failure); }
        finally { close(); }
    }

    @Override
    public void close() {
        Duplex previous;
        Relay previousRelay;
        Login previousLogin;
        Async<Duplex> previousOpening;
        Async<JsonObject> previousWaiting;
        Async<Void> previousTurn;
        Async<Void> previousControl;
        ArrayList<Pending> requests;
        synchronized (this) {
            if (closed) return;
            closed = true;
            previousWaiting = waitingPrompt;
            waitingPrompt = null;
            previousTurn = turnReady;
            previousControl = controlReady;
            permissionPrompt = 0;
            promptAdmission = null;
            activePrompt = 0;
            prompting = false;
            if (cancelTimeout != null) cancelTimeout.cancel();
            cancelTimeout = null;
            clearToolCalls();
            previousOpening = opening;
            opening = null;
            previous = duplex;
            duplex = null;
            previousLogin = login;
            login = null;
            previousRelay = relay;
            relay = null;
            ready = null;
            for (PermissionRequest request : permissions.values()) if (request.timeout != null) request.timeout.cancel();
            permissions.clear();
            permissionIds.clear();
            AgentControls.View old = controls;
            controls = new AgentControls.View(old.revision() + 1, old.identity(), AgentControls.Authentication.UNKNOWN, old.authMethods(),
                    old.models(), old.modes(), old.configs(), old.commands(), List.of(), false, "Agent Connection Closed");
            requests = new ArrayList<>(pending.values());
            pending.clear();
            inbound.clear();
            initialUpdates.clear();
            initialUpdateBytes = 0;
            if (connectTimeout != null) connectTimeout.cancel();
        }
        IllegalStateException retired = new IllegalStateException("ACP Transport Closed");
        if (previousWaiting != null) previousWaiting.fail(retired);
        previousTurn.fail(retired);
        previousControl.fail(retired);
        if (previousOpening != null) previousOpening.cancel();
        if (previousLogin != null) previousLogin.close();
        endpoint.close();
        RuntimeException cleanup = null;
        try { if (previousRelay != null) previousRelay.close(); }
        catch (RuntimeException failure) { cleanup = failure; }
        try { if (previous != null) previous.close(); }
        catch (RuntimeException failure) { if (cleanup == null) cleanup = failure; else cleanup.addSuppressed(failure); }
        IllegalStateException failure = new IllegalStateException("ACP Transport Closed");
        for (Pending value : requests) {
            value.live = false;
            if (value.timeout != null) value.timeout.cancel();
            value.result.fail(failure);
        }
        if (connecting != null && !connecting.isDone()) connecting.fail(failure);
        if (cleanup != null) throw cleanup;
    }

    public static final class Rejected extends RuntimeException {
        private final int code;

        private Rejected(int code) {
            super(code == -32000 ? "ACP Authentication Is Required" : "ACP Agent Rejected The Request");
            this.code = code;
        }

        public int code() { return code; }
    }

    private static final class PermissionRequest {
        private final JsonElement wireId;
        private final String sessionId;
        private final AgentControls.Permission view;
        private final long promptId;
        private final ToolCall action;
        private final Admission admission;
        private final Duplex channel;
        private TaskScheduler.ScheduledTask timeout;

        private PermissionRequest(JsonElement wireId, String sessionId, AgentControls.Permission view, long promptId, ToolCall action, Admission admission, Duplex channel) {
            this.wireId = wireId;
            this.sessionId = sessionId;
            this.view = view;
            this.promptId = promptId;
            this.action = action;
            this.admission = admission;
            this.channel = channel;
        }
    }

    private static final class ToolCall {
        private final JsonObject raw;
        private final AgentUpdate.Payload payload;
        private final int weight;
        private final long promptId;
        private final boolean complete;
        private final Long started;
        private volatile boolean current = true;

        private ToolCall(JsonObject raw, AgentUpdate.Payload payload, int weight, long promptId, boolean complete, Long started) {
            this.raw = raw;
            this.payload = payload;
            this.weight = weight;
            this.promptId = promptId;
            this.complete = complete;
            this.started = started;
        }
    }

    private static final class Pending {
        private final Async<JsonObject> result;
        private final Admission admission;
        private volatile boolean live = true;
        private volatile TaskScheduler.ScheduledTask timeout;

        private Pending(Async<JsonObject> result, Admission admission) {
            this.result = result;
            this.admission = admission;
        }
    }
}
