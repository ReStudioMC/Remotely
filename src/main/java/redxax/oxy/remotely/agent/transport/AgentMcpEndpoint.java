package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import redxax.oxy.remotely.agent.AgentPrompt;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.AgentException;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import java.util.UUID;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

public final class AgentMcpEndpoint implements AutoCloseable {
    public static final int MAX_MESSAGE_BYTES = 1_048_576;
    public static final int MAX_PROMPT_BYTES = 48 * 1024 * 1024;
    public static final int MAX_RESPONSE_BYTES = MAX_MESSAGE_BYTES - 8192;
    public static final int MAX_ACTIVE_REQUESTS = 32;
    public static final int MAX_DEPTH = 64;
    public static final int MAX_NODES = 65536;
    public static final int MAX_STRING_CHARS = 262144;
    public static final int MAX_TEXT_CHARS = 524288;
    public static final int MAX_NUMBER_CHARS = 128;
    private static final String VERSION_KEY = "io.modelcontextprotocol/protocolVersion";
    private static final String CAPABILITIES_KEY = "io.modelcontextprotocol/clientCapabilities";
    private final Bridge bridge;
    private final BooleanSupplier current;
    private final BooleanSupplier metadataCurrent;
    private final Map<String, Pending> active = new HashMap<>();
    private Catalog cachedCatalog;
    private JsonArray cachedTools;
    private boolean closed;

    public interface Bridge {
        Catalog catalog();
        Async<Reply> call(String name, JsonObject arguments, JsonObject request);
    }

    public record Reply(JsonObject value, AuthorityFence.Stamp authority) {
        public Reply {
            Objects.requireNonNull(value, "value");
        }
    }

    public record Catalog(String stamp, String toolsJson, AuthorityFence.Stamp authority) {
        public Catalog {
            if (stamp == null || stamp.isBlank()) throw new IllegalArgumentException("Catalog Stamp Is Required");
            Objects.requireNonNull(toolsJson, "toolsJson");
            Objects.requireNonNull(authority, "authority");
        }
    }

    public static final class Failure extends RuntimeException {
        private final int code;
        private final JsonElement data;

        public Failure(int code, String message, JsonElement data) {
            super(message);
            this.code = code;
            if (data == null) this.data = null;
            else if (fits(data, MAX_RESPONSE_BYTES - 4096)) this.data = data.deepCopy();
            else {
                JsonObject omitted = new JsonObject();
                omitted.addProperty("outputOmitted", true);
                this.data = omitted;
            }
        }

        public int code() { return code; }
        public JsonElement data() { return data == null ? null : data.deepCopy(); }
    }

    public AgentMcpEndpoint(Bridge bridge, BooleanSupplier current) { this(bridge, current, current); }

    public AgentMcpEndpoint(Bridge bridge, BooleanSupplier current, BooleanSupplier metadataCurrent) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.current = Objects.requireNonNull(current, "current");
        this.metadataCurrent = Objects.requireNonNull(metadataCurrent, "metadataCurrent");
    }

    public static boolean metadata(String method) {
        return "initialize".equals(method) || "notifications/initialized".equals(method) || "ping".equals(method) || "server/discover".equals(method) || "tools/list".equals(method);
    }

    public AgentMcpEndpoint connection() { return new AgentMcpEndpoint(bridge, current, metadataCurrent); }

    public Async<JsonObject> receive(JsonObject request, boolean legacyAllowed) {
        if (request == null || !fits(request, MAX_MESSAGE_BYTES)) return Async.completed(error(JsonNull.INSTANCE, new Failure(-32600, "MCP Request Exceeds Structural Bounds", null)));
        JsonElement id = request.get("id");
        try {
            if (!"2.0".equals(string(request, "jsonrpc"))) throw new Failure(-32600, "Invalid JSON-RPC Request", null);
            String method = string(request, "method");
            BooleanSupplier gate = metadata(method) ? metadataCurrent : current;
            JsonObject params = object(request, "params", false);
            if (id == null) {
                if ("notifications/cancelled".equals(method)) cancel(params.get("requestId"));
                return Async.completed(null);
            }
            String key = key(id);
            synchronized (this) {
                if (closed || !gate.getAsBoolean()) throw new Failure(-32000, "Agent Session Is Unavailable", null);
                if (active.containsKey(key)) throw new Failure(-32600, "Request Is Already Active", null);
                if (active.size() >= MAX_ACTIVE_REQUESTS) throw new Failure(-32000, "Too Many Active Requests", null);
            }
            String revision = version(method, params, legacyAllowed);
            Async<JsonObject> result = Async.pending();
            Pending pending = new Pending(result);
            synchronized (this) {
                if (closed || !gate.getAsBoolean()) throw new Failure(-32000, "Agent Session Is Unavailable", null);
                if (active.size() >= MAX_ACTIVE_REQUESTS) throw new Failure(-32000, "Too Many Active Requests", null);
                if (active.putIfAbsent(key, pending) != null) throw new Failure(-32600, "Request Is Already Active", null);
            }
            result.onCancel(() -> cancel(key, pending));
            Async<Reply> operation;
            try { operation = execute(method, params, revision); }
            catch (Throwable failure) { operation = Async.failed(failure); }
            boolean cancelled;
            boolean available = gate.getAsBoolean();
            synchronized (this) {
                pending.operation = operation;
                cancelled = closed || !available || active.get(key) != pending;
            }
            if (cancelled) {
                cancel(key, pending);
                operation.cancel();
            }
            operation.whenComplete((value, failure) -> {
                JsonObject prepared;
                AuthorityFence.Stamp authority = failure == null && value != null ? value.authority() : null;
                if (failure != null) prepared = error(id, failure);
                else if (value == null || !fits(value.value(), MAX_RESPONSE_BYTES)) prepared = error(id, new Failure(-32000, "MCP Response Exceeds Byte Budget. Request Less Output", null));
                else prepared = response(id, "result", value.value());
                JsonObject retired = error(id, new Failure(-32000, "Agent Access Changed Or Expired", null));
                boolean connected = gate.getAsBoolean();
                boolean unavailable;
                synchronized (this) {
                    if (active.get(key) != pending) return;
                    active.remove(key);
                    unavailable = closed || !connected;
                }
                if (unavailable) result.fail(new IllegalStateException("Agent Session Changed"));
                else if (pending.admit(prepared, authority)) result.complete(pending.admitted);
                else result.complete(retired);
            });
            return result;
        } catch (Throwable failure) {
            return Async.completed(error(validId(id) ? id : JsonNull.INSTANCE, failure));
        }
    }

    private String version(String method, JsonObject params, boolean legacyAllowed) {
        JsonObject meta = object(params, "_meta", false);
        String revision = optionalString(meta, VERSION_KEY);
        if (revision != null) {
            if (!AgentTransport.MCP_VERSION.equals(revision)) throw unsupported(revision, false);
            object(meta, CAPABILITIES_KEY, true);
            return revision;
        }
        if (legacyAllowed && "initialize".equals(method)) {
            String requested = string(params, "protocolVersion");
            object(params, "capabilities", true);
            object(params, "clientInfo", true);
            if (!List.of(AgentTransport.LEGACY_MCP_VERSION, "2025-06-18", "2025-03-26", "2024-11-05").contains(requested)) {
                throw unsupported(requested, true);
            }
            return AgentTransport.LEGACY_MCP_VERSION;
        }
        throw new Failure(-32602, "Per-Request MCP Metadata Is Required", null);
    }

    public Async<JsonObject> receiveLegacy(JsonObject request, String revision) {
        if (request == null || !fits(request, MAX_MESSAGE_BYTES)) return Async.completed(error(JsonNull.INSTANCE, new Failure(-32600, "MCP Request Exceeds Structural Bounds", null)));
        if (!AgentTransport.LEGACY_MCP_VERSION.equals(revision)) return receive(request, true);
        if ("initialize".equals(optionalString(request, "method"))) return receive(request, true);
        JsonObject adapted = request.deepCopy();
        JsonObject params = object(adapted, "params", false);
        JsonObject meta = object(params, "_meta", false);
        if (meta.has(VERSION_KEY)) return receive(request, true);
        meta.addProperty(VERSION_KEY, AgentTransport.MCP_VERSION);
        meta.add(CAPABILITIES_KEY, new JsonObject());
        params.add("_meta", meta);
        adapted.add("params", params);
        return receive(adapted, true).thenApply(response -> {
            if (response != null && response.has("result") && response.get("result").isJsonObject()) {
                response.getAsJsonObject("result").remove("resultType");
            }
            return response;
        });
    }

    private Async<Reply> execute(String method, JsonObject params, String revision) {
        boolean legacy = AgentTransport.LEGACY_MCP_VERSION.equals(revision);
        if ("initialize".equals(method) && legacy) {
            JsonObject result = base();
            result.remove("resultType");
            result.addProperty("protocolVersion", revision);
            result.add("capabilities", capabilities());
            result.add("serverInfo", serverInfo());
            return Async.completed(new Reply(result, null));
        }
        if ("ping".equals(method)) return Async.completed(new Reply(base(), null));
        if ("server/discover".equals(method)) {
            JsonObject result = base();
            JsonArray versions = new JsonArray();
            versions.add(AgentTransport.MCP_VERSION);
            result.add("supportedVersions", versions);
            result.add("capabilities", capabilities());
            result.addProperty("ttlMs", 0);
            result.addProperty("cacheScope", "private");
            return Async.completed(new Reply(result, null));
        }
        if ("tools/list".equals(method)) {
            if (params.has("cursor")) throw new Failure(-32602, "Catalog Has No Further Pages", null);
            Catalog catalog = bridge.catalog();
            JsonObject result = base();
            synchronized (this) {
                if (cachedCatalog == null || !cachedCatalog.stamp().equals(catalog.stamp())) {
                    admitFrame(catalog.toolsJson());
                    cachedTools = JsonParser.parseString(catalog.toolsJson()).getAsJsonArray();
                    cachedCatalog = catalog;
                }
                result.add("tools", cachedTools.deepCopy());
            }
            result.addProperty("ttlMs", 0);
            result.addProperty("cacheScope", "private");
            result.getAsJsonObject("_meta").addProperty("dev.restudio/catalogStamp", catalog.stamp());
            return Async.completed(new Reply(result, catalog.authority()));
        }
        if ("tools/call".equals(method)) {
            String name = string(params, "name");
            JsonObject arguments = object(params, "arguments", false);
            return bridge.call(name, arguments.deepCopy(), params.deepCopy()).thenApply(value -> {
                Objects.requireNonNull(value.authority(), "Tool Reply Authority Is Required");
                if (!fits(value.value(), MAX_RESPONSE_BYTES)) throw new Failure(-32000, "MCP Response Exceeds Byte Budget. Request Less Output", null);
                JsonObject result = value.value().deepCopy();
                if (!result.has("resultType")) result.addProperty("resultType", "complete");
                JsonObject meta = object(result, "_meta", false);
                meta.add("io.modelcontextprotocol/serverInfo", serverInfo());
                result.add("_meta", meta);
                return new Reply(result, value.authority());
            });
        }
        throw new Failure(-32601, "MCP Method Is Unavailable", null);
    }

    public boolean cancel(JsonElement id) {
        if (!validId(id)) return false;
        String key = key(id);
        Pending pending;
        synchronized (this) { pending = active.get(key); }
        return pending != null && cancel(key, pending);
    }

    private boolean cancel(String key, Pending pending) {
        Async<Reply> operation;
        synchronized (this) {
            if (!active.remove(key, pending)) return false;
            operation = pending.operation;
        }
        pending.result.cancel();
        if (operation != null) operation.cancel();
        return true;
    }

    @Override
    public void close() {
        List<Pending> pending;
        synchronized (this) {
            if (closed) return;
            closed = true;
            pending = List.copyOf(active.values());
            active.clear();
            cachedCatalog = null;
            cachedTools = null;
        }
        pending.forEach(item -> {
            item.result.fail(new IllegalStateException("Agent Connection Closed"));
            if (item.operation != null) item.operation.cancel();
        });
    }

    private static Failure unsupported(String requested, boolean legacy) {
        JsonObject data = new JsonObject();
        JsonArray supported = new JsonArray();
        supported.add(AgentTransport.MCP_VERSION);
        if (legacy) supported.add(AgentTransport.LEGACY_MCP_VERSION);
        data.add("supported", supported);
        data.addProperty("requested", requested);
        return new Failure(-32022, "Unsupported Protocol Version", data);
    }

    private static JsonObject capabilities() {
        JsonObject result = new JsonObject();
        result.add("tools", new JsonObject());
        return result;
    }

    private static JsonObject serverInfo() {
        JsonObject result = new JsonObject();
        result.addProperty("name", "ReStudio");
        result.addProperty("version", "1");
        return result;
    }

    public static JsonObject base() {
        JsonObject result = new JsonObject();
        result.addProperty("resultType", "complete");
        JsonObject meta = new JsonObject();
        meta.add("io.modelcontextprotocol/serverInfo", serverInfo());
        result.add("_meta", meta);
        return result;
    }

    static JsonObject response(JsonElement id, String field, JsonElement value) {
        JsonObject result = new JsonObject();
        result.addProperty("jsonrpc", "2.0");
        result.add("id", id == null ? JsonNull.INSTANCE : id.deepCopy());
        result.add(field, value == null ? JsonNull.INSTANCE : value);
        return result;
    }

    static JsonObject error(JsonElement id, Throwable failure) {
        if (failure instanceof AgentException known) {
            JsonObject data = new JsonObject();
            data.addProperty("status", known.status().name());
            failure = new Failure(-32000, known.getMessage(), data);
        }
        String incident = null;
        if (!(failure instanceof Failure)) {
            incident = UUID.randomUUID().toString();
            ReLog.logger(LogTypes.PROCESS_MANAGEMENT).component(AgentMcpEndpoint.class).with("incident", incident).error("Agent MCP Request Failed", failure);
        }
        JsonObject error = new JsonObject();
        error.addProperty("code", failure instanceof Failure typed ? typed.code() : -32603);
        String message = failure instanceof Failure ? failure.getMessage() : "MCP Operation Failed";
        if (message == null || !validUnicode(message)) message = "MCP Operation Failed";
        int end = Math.min(message.length(), 256);
        if (end < message.length() && Character.isHighSurrogate(message.charAt(end - 1))) end--;
        error.addProperty("message", message.substring(0, end));
        if (failure instanceof Failure typed) {
            JsonElement data = typed.data();
            if (data != null) error.add("data", data);
        } else {
            JsonObject data = new JsonObject();
            data.addProperty("incident", incident);
            error.add("data", data);
        }
        return response(validId(id) ? id : JsonNull.INSTANCE, "error", error);
    }

    static JsonObject object(JsonObject parent, String name, boolean required) {
        JsonElement value = parent.get(name);
        if (value == null || value.isJsonNull()) {
            if (required) throw new Failure(-32602, name + " Is Required", null);
            return new JsonObject();
        }
        if (!value.isJsonObject()) throw new Failure(-32602, name + " Must Be An Object", null);
        return value.getAsJsonObject();
    }

    static String string(JsonObject parent, String name) {
        String value = optionalString(parent, name);
        if (value == null || value.isBlank()) throw new Failure(-32602, name + " Is Required", null);
        return value;
    }

    static String optionalString(JsonObject parent, String name) {
        JsonElement value = parent.get(name);
        if (value == null || value.isJsonNull()) return null;
        if (!(value instanceof JsonPrimitive primitive) || !primitive.isString()) throw new Failure(-32602, name + " Must Be A String", null);
        return value.getAsString();
    }

    static boolean validId(JsonElement id) {
        if (!(id instanceof JsonPrimitive primitive)) return false;
        if (primitive.isString()) {
            String text = primitive.getAsString();
            return !text.isBlank() && text.length() <= 256 && validUnicode(text);
        }
        return primitive.isNumber() && primitive.getAsString().matches("-?(0|[1-9][0-9]{0,14})");
    }

    public static boolean fits(JsonElement value, int limit) {
        return measure(value, 0, new int[]{limit, MAX_NODES, MAX_TEXT_CHARS});
    }

    public static boolean fitsLine(String text, int limit) {
        return fitsLine(text, limit, true);
    }

    private static boolean fitsLine(String text, int limit, boolean scalar) {
        if (text == null || text.length() > limit) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') return false;
            if (c < 128) limit--;
            else if (c < 2048) limit -= 2;
            else if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                limit -= 4;
                i++;
            } else {
                if (scalar && Character.isSurrogate(c)) return false;
                limit -= 3;
            }
            if (limit < 0) return false;
        }
        return true;
    }

    public static JsonObject parseFrame(String text) {
        admitFrame(text);
        JsonElement value = JsonParser.parseString(text);
        if (!value.isJsonObject()) throw new Failure(-32600, "Protocol Frame Must Be An Object", null);
        return value.getAsJsonObject();
    }

    public static JsonObject parseClientFrame(String text) {
        if (!fitsLine(text, MAX_PROMPT_BYTES, false)) throw new Failure(-32600, "Protocol Frame Exceeds Byte Bounds", null);
        new Admission(text, MAX_PROMPT_BYTES, MAX_PROMPT_BYTES).validate();
        JsonElement value = JsonParser.parseString(text);
        if (!value.isJsonObject()) throw new Failure(-32600, "Protocol Frame Must Be An Object", null);
        JsonObject message = value.getAsJsonObject();
        validateClientMessage(message);
        if (!prompt(message) && !fitsLine(text, MAX_MESSAGE_BYTES, false)) throw new Failure(-32600, "Protocol Frame Exceeds Byte Bounds", null);
        return message;
    }

    public static void admitClientFrame(String text) {
        parseClientFrame(text);
    }

    public static ClientFrame clientFrame(JsonObject message) {
        JsonObject owned = message.deepCopy();
        validateClientMessage(owned);
        String text = owned.toString();
        int maximum = prompt(owned) ? MAX_PROMPT_BYTES : MAX_MESSAGE_BYTES;
        if (!fitsLine(text, maximum)) throw new Failure(-32600, "Protocol Frame Exceeds Byte Bounds", null);
        return new ClientFrame(text.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean prompt(JsonObject message) {
        return message.get("method") instanceof JsonPrimitive method && method.isString() && method.getAsString().equals("session/prompt");
    }

    private static void validateClientMessage(JsonObject message) {
        if (!prompt(message)) {
            if (!fits(message, MAX_MESSAGE_BYTES)) throw new Failure(-32600, "Protocol Frame Exceeds Structural Bounds", null);
            return;
        }
        if (!(message.get("params") instanceof JsonObject params) || !(params.get("prompt") instanceof JsonArray blocks)
                || blocks.size() > AgentPrompt.MAX_ATTACHMENTS + 1) throw invalidPrompt();
        JsonObject envelope = message.deepCopy();
        JsonArray stripped = envelope.getAsJsonObject("params").getAsJsonArray("prompt");
        long total = 0;
        int files = 0;
        int texts = 0;
        for (int index = 0; index < blocks.size(); index++) {
            if (!(blocks.get(index) instanceof JsonObject block) || !(block.get("type") instanceof JsonPrimitive type) || !type.isString()) throw invalidPrompt();
            JsonObject admitted = stripped.get(index).getAsJsonObject();
            String kind = type.getAsString();
            if (kind.equals("text")) {
                if (++texts > 1 || !(block.get("text") instanceof JsonPrimitive text) || !text.isString() || text.getAsString().length() > 131072) throw invalidPrompt();
                continue;
            }
            JsonObject content;
            String key;
            if (kind.equals("image")) { content = block; key = "data"; }
            else if (kind.equals("resource") && block.get("resource") instanceof JsonObject resource) { content = resource; key = "blob"; admitted = admitted.getAsJsonObject("resource"); }
            else throw invalidPrompt();
            if (++files > AgentPrompt.MAX_ATTACHMENTS || !(content.get(key) instanceof JsonPrimitive data) || !data.isString()
                    || !(content.get("mimeType") instanceof JsonPrimitive mime) || !mime.isString()
                    || !mime.getAsString().matches("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+")) throw invalidPrompt();
            if (kind.equals("image") && !mime.getAsString().startsWith("image/")) throw invalidPrompt();
            total += attachmentBytes(data.getAsString());
            if (total > AgentPrompt.MAX_BYTES) throw invalidPrompt();
            admitted.remove(key);
        }
        if (!fits(envelope, MAX_MESSAGE_BYTES)) throw invalidPrompt();
    }

    private static int attachmentBytes(String data) {
        int length = data.length();
        if (length == 0 || length % 4 != 0 || length > ((long) AgentPrompt.MAX_FILE_BYTES + 2) / 3 * 4) throw invalidPrompt();
        int padding = data.charAt(length - 1) == '=' ? data.charAt(length - 2) == '=' ? 2 : 1 : 0;
        int size = length / 4 * 3 - padding;
        if (size <= 0 || size > AgentPrompt.MAX_FILE_BYTES) throw invalidPrompt();
        for (int index = 0; index < length; index++) {
            char symbol = data.charAt(index);
            boolean valid = index >= length - padding ? symbol == '=' : symbol >= 'A' && symbol <= 'Z' || symbol >= 'a' && symbol <= 'z' || symbol >= '0' && symbol <= '9' || symbol == '+' || symbol == '/';
            if (!valid) throw invalidPrompt();
        }
        return size;
    }

    private static Failure invalidPrompt() { return new Failure(-32600, "Agent Attachments Must Fit 20 MiB Per File And 32 MiB Per Message", null); }

    public static final class ClientFrame {
        private final byte[] bytes;

        private ClientFrame(byte[] bytes) { this.bytes = bytes; }
        public int size() { return bytes.length + 1; }
        public String text() { return new String(bytes, StandardCharsets.UTF_8); }
        public void writeTo(OutputStream output) throws IOException { output.write(bytes); output.write('\n'); }
    }

    public static void admitFrame(String text) {
        if (!fitsLine(text, MAX_MESSAGE_BYTES, false)) throw new Failure(-32600, "Protocol Frame Exceeds Byte Bounds", null);
        new Admission(text).validate();
    }

    private static final class Admission {
        private static final int ARRAY_FIRST = 0;
        private static final int ARRAY_END = 1;
        private static final int OBJECT_FIRST = 2;
        private static final int OBJECT_COLON = 3;
        private static final int OBJECT_VALUE = 4;
        private static final int OBJECT_END = 5;
        private static final int ARRAY_VALUE = 6;
        private static final int OBJECT_KEY = 7;
        private final String text;
        private final int maxString;
        private final int maxText;
        private final int[] stack = new int[MAX_DEPTH];
        private int position;
        private int depth;
        private int nodes;
        private int characters;

        private Admission(String text) { this(text, MAX_STRING_CHARS, MAX_TEXT_CHARS); }

        private Admission(String text, int maxString, int maxText) {
            this.text = text;
            this.maxString = maxString;
            this.maxText = maxText;
        }

        private void validate() {
            whitespace();
            value();
            while (depth > 0) {
                whitespace();
                int state = stack[depth - 1];
                char next = peek();
                if (state == ARRAY_FIRST || state == ARRAY_VALUE) {
                    if (state == ARRAY_FIRST && next == ']') { position++; depth--; }
                    else { stack[depth - 1] = ARRAY_END; value(); }
                } else if (state == ARRAY_END || state == OBJECT_END) {
                    if (next == (state == ARRAY_END ? ']' : '}')) { position++; depth--; }
                    else {
                        require(',');
                        stack[depth - 1] = state == ARRAY_END ? ARRAY_VALUE : OBJECT_KEY;
                    }
                } else if (state == OBJECT_FIRST || state == OBJECT_KEY) {
                    if (state == OBJECT_FIRST && next == '}') { position++; depth--; }
                    else {
                        node();
                        string();
                        stack[depth - 1] = OBJECT_COLON;
                    }
                } else if (state == OBJECT_COLON) {
                    require(':');
                    stack[depth - 1] = OBJECT_VALUE;
                } else {
                    stack[depth - 1] = OBJECT_END;
                    value();
                }
            }
            whitespace();
            if (position != text.length()) reject();
        }

        private void value() {
            whitespace();
            node();
            char next = peek();
            if (next == '[' || next == '{') {
                if (depth >= MAX_DEPTH) reject();
                stack[depth++] = next == '[' ? ARRAY_FIRST : OBJECT_FIRST;
                position++;
            } else if (next == '"') string();
            else if (next == 't') literal("true");
            else if (next == 'f') literal("false");
            else if (next == 'n') literal("null");
            else number();
        }

        private void string() {
            require('"');
            int length = 0;
            boolean high = false;
            while (position < text.length()) {
                char next = text.charAt(position++);
                if (next == '"') {
                    if (high) reject();
                    return;
                }
                if (next < 32) reject();
                if (next == '\\') {
                    if (position == text.length()) reject();
                    char escape = text.charAt(position++);
                    if (escape == 'u') {
                        int unit = 0;
                        for (int i = 0; i < 4; i++) {
                            if (position == text.length()) reject();
                            int digit = hex(text.charAt(position++));
                            if (digit < 0) reject();
                            unit = unit * 16 + digit;
                        }
                        next = (char) unit;
                    } else {
                        if (escape != '"' && escape != '\\' && escape != '/' && escape != 'b' && escape != 'f'
                                && escape != 'n' && escape != 'r' && escape != 't') reject();
                        next = escape;
                    }
                }
                if (high) {
                    if (!Character.isLowSurrogate(next)) reject();
                    high = false;
                } else {
                    if (Character.isLowSurrogate(next)) reject();
                    high = Character.isHighSurrogate(next);
                }
                if (++length > maxString || ++characters > maxText) reject();
            }
            reject();
        }

        private void number() {
            int start = position;
            if (peek() == '-') position++;
            if (peek() == '0') position++;
            else {
                if (peek() < '1' || peek() > '9') reject();
                digits();
            }
            if (peek() == '.') { position++; digits(); }
            if (peek() == 'e' || peek() == 'E') {
                position++;
                if (peek() == '+' || peek() == '-') position++;
                digits();
            }
            if (position - start > MAX_NUMBER_CHARS) reject();
        }

        private void digits() {
            int start = position;
            while (peek() >= '0' && peek() <= '9') {
                if (position++ - start >= MAX_NUMBER_CHARS) reject();
            }
            if (position == start) reject();
        }

        private void literal(String value) {
            if (!text.startsWith(value, position)) reject();
            position += value.length();
        }

        private void node() { if (++nodes > MAX_NODES) reject(); }
        private char peek() { return position < text.length() ? text.charAt(position) : '\0'; }
        private void require(char next) { if (peek() != next) reject(); position++; }
        private void whitespace() { while (peek() == ' ' || peek() == '\t') position++; }
        private static int hex(char value) {
            if (value >= '0' && value <= '9') return value - '0';
            if (value >= 'a' && value <= 'f') return value - 'a' + 10;
            if (value >= 'A' && value <= 'F') return value - 'A' + 10;
            return -1;
        }
        private static void reject() { throw new Failure(-32600, "Protocol Frame Is Invalid Or Exceeds Structural Bounds", null); }
    }

    private static boolean measure(JsonElement value, int depth, int[] budget) {
        if (depth > MAX_DEPTH || --budget[1] < 0 || budget[0] < 0) return false;
        if (value == null || value.isJsonNull()) budget[0] -= 4;
        else if (value.isJsonObject()) {
            if (depth >= MAX_DEPTH) return false;
            budget[0] -= 2;
            JsonObject object = value.getAsJsonObject();
            if (object.size() > budget[1]) return false;
            boolean first = true;
            for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
                budget[0] -= first ? 1 : 2;
                first = false;
                if (--budget[1] < 0 || !measureString(entry.getKey(), budget) || !measure(entry.getValue(), depth + 1, budget)) return false;
            }
        } else if (value.isJsonArray()) {
            if (depth >= MAX_DEPTH) return false;
            budget[0] -= 2;
            if (value.getAsJsonArray().size() > budget[1]) return false;
            boolean first = true;
            for (JsonElement item : value.getAsJsonArray()) {
                if (!first) budget[0]--;
                first = false;
                if (!measure(item, depth + 1, budget)) return false;
            }
        } else {
            JsonPrimitive primitive = value.getAsJsonPrimitive();
            if (primitive.isString()) return measureString(primitive.getAsString(), budget);
            String token = primitive.getAsString();
            if (token.length() > MAX_NUMBER_CHARS) return false;
            budget[0] -= token.length();
        }
        return budget[0] >= 0;
    }

    private static boolean measureString(String text, int[] budget) {
        budget[0] -= 2;
        budget[2] -= text.length();
        if (text.length() > MAX_STRING_CHARS || text.length() > budget[0] || budget[2] < 0) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\' || c == '\b' || c == '\f' || c == '\n' || c == '\r' || c == '\t') budget[0] -= 2;
            else if (c < 32 || c == '\u2028' || c == '\u2029') budget[0] -= 6;
            else if (c < 128) budget[0]--;
            else if (c < 2048) budget[0] -= 2;
            else if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                budget[0] -= 4;
                i++;
            } else {
                if (Character.isSurrogate(c)) return false;
                budget[0] -= 3;
            }
            if (budget[0] < 0) return false;
        }
        return budget[0] >= 0;
    }

    private static boolean validUnicode(String text) {
        for (int i = 0; i < text.length(); i++) {
            char next = text.charAt(i);
            if (Character.isHighSurrogate(next)) {
                if (++i == text.length() || !Character.isLowSurrogate(text.charAt(i))) return false;
            } else if (Character.isLowSurrogate(next)) return false;
        }
        return true;
    }

    private static String key(JsonElement id) {
        if (!validId(id)) throw new Failure(-32600, "Request ID Is Invalid", null);
        return id.toString();
    }

    private static final class Pending {
        private final Async<JsonObject> result;
        private volatile Async<Reply> operation;
        private JsonObject admitted;

        private Pending(Async<JsonObject> result) { this.result = result; }

        private boolean admit(JsonObject prepared, AuthorityFence.Stamp authority) {
            if (authority == null) {
                admitted = prepared;
                return true;
            }
            synchronized (authority.fence()) {
                if (!authority.current()) return false;
                admitted = prepared;
                return true;
            }
        }
    }
}
