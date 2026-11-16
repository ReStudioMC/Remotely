package redxax.oxy.remotely.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import restudio.rebase.agent.AgentRedaction;

import java.io.IOException;
import java.io.StringReader;
import java.util.Set;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.regex.Pattern;

public record AgentUpdate(long sequence, long generation, String type, String text, String toolCallId,
                          String status, boolean truncated, Payload payload, long turnId, long elapsedMillis) {
    public AgentUpdate(long sequence, long generation, String type, String text, String toolCallId, String status, boolean truncated, Payload payload, long turnId) {
        this(sequence, generation, type, text, toolCallId, status, truncated, payload, turnId, 0);
    }
    public AgentUpdate(long sequence, long generation, String type, String text, String toolCallId, String status, boolean truncated, Payload payload) {
        this(sequence, generation, type, text, toolCallId, status, truncated, payload, 0);
    }

    public AgentUpdate(long sequence, long generation, String type, String text, String toolCallId, String status, boolean truncated) {
        this(sequence, generation, type, text, toolCallId, status, truncated, Payload.empty());
    }

    public AgentUpdate withTurn(long value) {
        if (value < 0) throw new IllegalArgumentException("Agent Turn Identity Is Invalid");
        return turnId == value ? this : new AgentUpdate(sequence, generation, type, text, toolCallId, status, truncated, payload, value, elapsedMillis);
    }

    public AgentUpdate withElapsedMillis(long value) {
        if (value < 0) throw new IllegalArgumentException("Agent Work Duration Is Invalid");
        return elapsedMillis == value ? this : new AgentUpdate(sequence, generation, type, text, toolCallId, status, truncated, payload, turnId, value);
    }

    public sealed interface Value permits ObjectValue, ArrayValue, ScalarValue, NullValue { }

    public record ObjectValue(Map<String, Value> fields) implements Value {
        public ObjectValue { fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields)); }
    }

    public record ArrayValue(List<Value> items) implements Value {
        public ArrayValue { items = List.copyOf(items); }
    }

    public record ScalarValue(String type, String value) implements Value { }
    public record NullValue() implements Value { }

    public record Block(String type, String text, String mimeType, String uri, String path, String oldText, String newText, Value value) { }
    public record Location(String path, int line) { }

    public record Payload(String title, String kind, String toolName, String messageId, List<Block> content,
                          List<Location> locations, Value input, Value output, Value structured, int size) {
        public Payload {
            content = List.copyOf(content);
            locations = List.copyOf(locations);
        }

        public static Payload empty() {
            return new Payload("", "", "", "", List.of(), List.of(), new NullValue(), new NullValue(), new NullValue(), 0);
        }
    }

    public int weight() { return text.length() + payload.size(); }

    boolean renamesThread() {
        if (!Set.of("tool_call", "tool_call_update").contains(type)) return false;
        if (renameTool(payload.toolName()) || renameTool(payload.title())) return true;
        if (payload.toolName().isBlank() && payload.title().equals("Rename Thread") && payload.input() instanceof ObjectValue input
                && input.fields().keySet().equals(Set.of("title")) && input.fields().get("title") instanceof ScalarValue title && title.type().equals("string")) return true;
        String tool = payload.toolName().toLowerCase(Locale.ROOT);
        return (tool.isBlank() || tool.contains("mcp") || tool.contains("restudio")) && renameCall(payload.input(), 0);
    }

    private static boolean renameTool(String value) {
        String name = value.strip().toLowerCase(Locale.ROOT).replace(" ", "").replace("__", ".").replace('_', '.').replace('/', '.').replace(':', '.');
        return name.equals(AgentSession.RENAME_TOOL) || name.equals("restudio." + AgentSession.RENAME_TOOL) || name.equals("mcp.restudio." + AgentSession.RENAME_TOOL);
    }

    private static boolean renameCall(Value value, int depth) {
        if (depth > 3 || !(value instanceof ObjectValue object)) return false;
        if (object.fields().get("arguments") instanceof ObjectValue) {
            for (String key : List.of("name", "tool", "toolName")) {
                if (object.fields().get(key) instanceof ScalarValue name && name.type().equals("string") && renameTool(name.value())) return true;
            }
        }
        for (String key : List.of("input", "params", "request")) if (renameCall(object.fields().get(key), depth + 1)) return true;
        return false;
    }

    static final int MAX_TEXT = 16384;
    private static final int MAX_BYTES = 65536;
    private static final int MAX_NODES = 2048;
    private static final int MAX_DEPTH = 16;
    private static final String OMITTED = "[Additional Agent Output Omitted]";
    private static final String PROJECTION = "_restudio_projection";

    public static final class OutputOverflow extends IllegalArgumentException {
        private OutputOverflow() { super("Agent Tool Call Exceeds Its Limits"); }
    }

    static boolean controls(JsonObject event) {
        JsonElement update = event == null ? null : event.get("update");
        return update != null && update.isJsonObject() && "_restudio_controls".equals(string(update.getAsJsonObject(), "sessionUpdate"));
    }

    static AgentUpdate read(long generation, JsonObject event) {
        if (event == null) return notice(generation, "Agent Update Is Missing");
        JsonElement nested = event.get("update");
        JsonObject body = nested == null ? event : nested.isJsonObject() ? nested.getAsJsonObject() : null;
        if (body == null) return notice(generation, "Agent Update Has Invalid Content");
        String type = string(body, "sessionUpdate");
        boolean projected = body.has(PROJECTION);
        if (!fits(event, 0, new int[]{MAX_BYTES, MAX_NODES})) {
            if (stream(type) && type.length() <= 64) {
                JsonElement content = body.get("content");
                if (content == null || !content.isJsonObject() || !"text".equals(string(content.getAsJsonObject(), "type"))) {
                    return notice(generation, "Agent Message Content Was Omitted");
                }
                JsonElement rawText = content.getAsJsonObject().get("text");
                if (!(rawText instanceof JsonPrimitive primitive) || !primitive.isString()) return notice(generation, "Agent Message Has Invalid Text");
                String text = primitive.getAsString();
                String messageId;
                try { messageId = identity(body, "messageId", 256, false); }
                catch (IllegalArgumentException invalid) { return notice(generation, "Agent Message Has Invalid Identity"); }
                AgentUpdate value = value(generation, type, limit(text, MAX_TEXT - OMITTED.length() - 1) + "\n" + OMITTED, "", "");
                return new AgentUpdate(0, generation, type, value.text(), "", "", true,
                        new Payload("", "", "", messageId, List.of(), List.of(), new NullValue(), new NullValue(), new NullValue(), 0));
            }
            if (!"tool_call".equals(type) && !"tool_call_update".equals(type)) {
                return notice(generation, "Agent Update Truncated: Event Exceeds Size Or Structure Limits");
            }
            try { body = display(body); }
            catch (IllegalArgumentException invalid) { return notice(generation, "Agent Tool Update Has Invalid Identity"); }
            projected = true;
        }
        if (type.isEmpty()) return notice(generation, "Agent Update Has No Update Type");
        String text;
        if (stream(type)) {
            JsonElement content = body.get("content");
            if (content == null || !content.isJsonObject()) return notice(generation, "Agent Message Has Invalid Content");
            JsonObject block = content.getAsJsonObject();
            if ("text".equals(string(block, "type"))) {
                JsonElement value = block.get("text");
                if (!(value instanceof JsonPrimitive primitive) || !primitive.isString()) {
                    return notice(generation, "Agent Message Has Invalid Text");
                }
                text = primitive.getAsString();
            } else text = "Agent Content: " + string(block, "type");
        } else text = string(body, "title");
        AgentUpdate value = value(generation, type, text, string(body, "toolCallId"), string(body, "status"));
        boolean tool = "tool_call".equals(type) || "tool_call_update".equals(type);
        JsonElement duration = tool ? event.get("_restudio_toolElapsedMillis") : null;
        long elapsed = duration instanceof JsonPrimitive number && number.isNumber() ? Math.max(0, number.getAsLong()) : 0;
        return new AgentUpdate(value.sequence(), generation, value.type(), value.text(), value.toolCallId(), value.status(), value.truncated() || projected, stream(type) && body.get("content").isJsonObject()
                && "text".equals(string(body.getAsJsonObject("content"), "type"))
                ? new Payload("", "", "", string(body, "messageId"), List.of(), List.of(), new NullValue(), new NullValue(), new NullValue(), 0)
                : payload(body, !tool), 0, elapsed);
    }

    static AgentUpdate result(long generation, JsonObject response, Throwable failure) {
        if (failure != null) return value(generation, "prompt_error", "Agent Prompt Failed. Inspect The Connection And Retry", "", "failed");
        if (response == null) return value(generation, "prompt_error", "Agent Returned No Prompt Result", "", "failed");
        if (!fits(response, 0, new int[]{MAX_BYTES, MAX_NODES})) {
            return notice(generation, "Agent Prompt Result Truncated: Result Exceeds Size Or Structure Limits");
        }
        AgentUpdate value = value(generation, "prompt_result", "", "", string(response, "stopReason"));
        return new AgentUpdate(0, generation, value.type(), value.text(), "", value.status(), false, payload(response, true));
    }

    static JsonObject requireResult(JsonObject response) {
        if (response == null || string(response, "stopReason").isBlank() || string(response, "stopReason").length() > 64) {
            throw new IllegalStateException("Agent Returned An Invalid Prompt Result");
        }
        if (!fits(response, 0, new int[]{MAX_BYTES, MAX_NODES})) {
            throw new IllegalStateException("Agent Prompt Result Exceeds Size Or Structure Limits");
        }
        return response;
    }

    static AgentUpdate notice(long generation, String text) {
        return new AgentUpdate(0, generation, "truncation", text, "", "", true);
    }

    static boolean journalType(String type) { return stream(type) || Set.of("tool_call", "tool_call_update", "prompt_result", "prompt_error", "truncation", "plan").contains(type); }

    static boolean stream(String type) {
        return "agent_message_chunk".equals(type) || "agent_thought_chunk".equals(type) || "user_message_chunk".equals(type);
    }

    private static AgentUpdate value(long generation, String type, String text, String toolCallId, String status) {
        boolean truncated = type.length() > 64 || text.length() > MAX_TEXT || toolCallId.length() > 256 || status.length() > 64;
        String projected = text.length() > MAX_TEXT ? limit(text, MAX_TEXT - 25) + "\n[Agent Output Truncated]" : text;
        return new AgentUpdate(0, generation, limit(type, 64), projected, limit(toolCallId, 256), limit(status, 64), truncated);
    }

    static AgentUpdate user(long generation, String text) {
        return value(generation, "user_message_chunk", text, "", "");
    }

    static AgentUpdate user(long generation, AgentPrompt prompt, Map<String, String> mentions) {
        AgentUpdate value = user(generation, prompt.text());
        List<Block> blocks = new ArrayList<>();
        int size = 0;
        for (Map.Entry<String, String> mention : mentions.entrySet()) {
            blocks.add(new Block("mention", mention.getKey(), limit(mention.getValue(), 64), "", "", "", "", new NullValue()));
            size += mention.getKey().length() + mention.getValue().length();
        }
        for (AgentPrompt.Attachment file : prompt.attachments()) {
            blocks.add(new Block("attachment", file.name(), file.mimeType(), "", "", "", "", new NullValue()));
            size += file.name().length() + file.mimeType().length();
        }
        if (blocks.isEmpty()) return value;
        Payload payload = new Payload("", "", "", "", blocks, List.of(), new NullValue(), new NullValue(), new NullValue(), size);
        return new AgentUpdate(value.sequence, value.generation, value.type, value.text, value.toolCallId, value.status, value.truncated, payload);
    }

    public static Payload toolCall(JsonObject body) {
        if (body == null) throw new IllegalArgumentException("Agent Tool Call Is Missing");
        if (body.has(PROJECTION) || !fits(body, 0, new int[]{MAX_BYTES, MAX_NODES})) throw new OutputOverflow();
        return payload(body, true);
    }

    public static JsonObject display(JsonObject body) {
        JsonObject result = new JsonObject();
        for (String field : List.of("sessionUpdate", "toolCallId", "status", "messageId")) {
            int length = "toolCallId".equals(field) || "messageId".equals(field) ? 256 : 64;
            String value = identity(body, field, length, "toolCallId".equals(field));
            if (!value.isEmpty()) result.addProperty(field, value);
        }
        for (String field : List.of("title", "kind", "name")) {
            String value = string(body, field);
            result.addProperty(field, limit(value, "title".equals(field) ? 1024 : 256));
        }
        for (String field : List.of("content", "rawOutput", "rawInput", "locations")) {
            JsonElement value = body.get(field);
            if (value == null) continue;
            int bytes = switch (field) {
                case "content" -> 12288;
                case "rawOutput" -> 16384;
                case "rawInput" -> 8192;
                default -> 4096;
            };
            JsonElement projected = new Projection(bytes).copy(value, 0);
            if ("locations".equals(field) && projected.isJsonArray()) {
                for (JsonElement item : projected.getAsJsonArray()) {
                    if (!item.isJsonObject()) continue;
                    JsonObject location = item.getAsJsonObject();
                    JsonElement line = location.get("line");
                    if (line instanceof JsonPrimitive primitive && primitive.isNumber()) {
                        try { primitive.getAsInt(); }
                        catch (NumberFormatException invalid) { location.remove("line"); }
                    }
                }
            }
            result.add(field, projected);
        }
        JsonObject omission = new JsonObject();
        omission.addProperty("complete", false);
        omission.addProperty("reason", "Additional Agent Output Was Omitted");
        result.add(PROJECTION, omission);
        return result;
    }

    private static String identity(JsonObject body, String field, int length, boolean required) {
        JsonElement raw = body.get(field);
        if ((raw == null || raw.isJsonNull()) && !required) return "";
        if (!(raw instanceof JsonPrimitive primitive) || !primitive.isString()) {
            throw new IllegalArgumentException("Agent Update Has An Invalid " + field);
        }
        String value = primitive.getAsString();
        if (value.length() > length || required && value.isBlank()) throw new IllegalArgumentException("Agent Update Has An Invalid " + field);
        return value;
    }

    private static final class Projection {
        private int bytes;
        private int nodes = 384;

        private Projection(int bytes) { this.bytes = bytes; }

        private JsonElement omitted() {
            bytes -= OMITTED.length() + 2;
            return new JsonPrimitive(OMITTED);
        }

        private JsonElement copy(JsonElement value, int depth) {
            if (depth > 12 || --nodes < 0 || bytes < 64) return omitted();
            if (value == null || value.isJsonNull()) { bytes -= 4; return JsonNull.INSTANCE; }
            if (value.isJsonObject()) {
                JsonObject result = new JsonObject();
                bytes -= 2;
                int entries = 0;
                for (Map.Entry<String, JsonElement> entry : value.getAsJsonObject().entrySet()) {
                    String key = entry.getKey();
                    if (++entries > 128 || nodes < 1 || bytes < 96 || key.length() > 256 || key.length() * 6 + 4 > bytes) {
                        result.addProperty("_restudio_omitted", OMITTED);
                        break;
                    }
                    bytes -= key.length() * 6 + 4;
                    result.add(key, copy(entry.getValue(), depth + 1));
                }
                return result;
            }
            if (value.isJsonArray()) {
                JsonArray result = new JsonArray();
                bytes -= 2;
                for (JsonElement item : value.getAsJsonArray()) {
                    if (nodes < 1 || bytes < 64) { result.add(OMITTED); break; }
                    bytes--;
                    result.add(copy(item, depth + 1));
                }
                return result;
            }
            JsonPrimitive primitive = value.getAsJsonPrimitive();
            if (!primitive.isString()) {
                String text = primitive.getAsString();
                if (text.length() > 128 || text.length() > bytes) return omitted();
                bytes -= text.length();
                return primitive.deepCopy();
            }
            String text = primitive.getAsString();
            int remaining = Math.min(8192, bytes - 48);
            int available = remaining;
            int end = 0;
            while (end < text.length()) {
                char c = text.charAt(end);
                int width = c == '"' || c == '\\' || c == '\b' || c == '\f' || c == '\n' || c == '\r' || c == '\t' ? 2
                        : c < 32 || c == '\u2028' || c == '\u2029' ? 6 : c < 128 ? 1 : c < 2048 ? 2
                        : Character.isHighSurrogate(c) && end + 1 < text.length() && Character.isLowSurrogate(text.charAt(end + 1)) ? 4 : 3;
                if (remaining < width) break;
                remaining -= width;
                end += width == 4 ? 2 : 1;
            }
            bytes -= available - remaining + 2;
            if (end == text.length()) return new JsonPrimitive(text);
            bytes -= OMITTED.length() + 2;
            return new JsonPrimitive(text.substring(0, end) + "\n" + OMITTED);
        }
    }

    private static Payload payload(JsonObject body, boolean full) {
        List<Block> blocks = new ArrayList<>();
        JsonElement content = body.get("content");
        if (content != null && content.isJsonObject()) blocks.add(block(content.getAsJsonObject()));
        else if (content != null && content.isJsonArray()) {
            for (JsonElement item : content.getAsJsonArray()) if (item.isJsonObject()) blocks.add(block(item.getAsJsonObject()));
        }
        List<Location> locations = new ArrayList<>();
        JsonElement rawLocations = body.get("locations");
        if (rawLocations != null && rawLocations.isJsonArray()) {
            for (JsonElement item : rawLocations.getAsJsonArray()) {
                if (!item.isJsonObject()) continue;
                JsonObject location = item.getAsJsonObject();
                JsonElement line = location.get("line");
                int number = line instanceof JsonPrimitive primitive && primitive.isNumber() ? primitive.getAsInt() : 0;
                locations.add(new Location(string(location, "path"), Math.max(0, number)));
            }
        }
        return new Payload(string(body, "title"), string(body, "kind"), string(body, "name"), string(body, "messageId"),
                blocks, locations, immutable(body.get("rawInput")), immutable(body.get("rawOutput")),
                full ? immutable(body) : new NullValue(), body.toString().length());
    }

    private static Block block(JsonObject item) {
        String type = string(item, "type");
        JsonObject content = item;
        JsonElement nested = item.get("content");
        if ("content".equals(type) && nested != null && nested.isJsonObject()) content = nested.getAsJsonObject();
        return new Block(string(content, "type"), string(content, "text"), string(content, "mimeType"), string(content, "uri"),
                string(item, "path"), string(item, "oldText"), string(item, "newText"), immutable(item));
    }

    public AgentUpdate redacted() {
        Payload safe = new Payload(redactText(payload.title()), payload.kind(), payload.toolName(), payload.messageId(), payload.content().stream()
                .map(block -> new Block(block.type(), redactText(block.text()), block.mimeType(), redactUri(block.uri()), redactPath(block.path()), redactText(block.oldText()), redactText(block.newText()), redact(block.value()))).toList(),
                payload.locations().stream().map(location -> new Location(redactPath(location.path()), location.line())).toList(), redact(payload.input()), redact(payload.output()), redact(payload.structured()), payload.size());
        return redactedText(safe);
    }

    AgentUpdate redactedText() { return redactedText(payload); }

    private AgentUpdate redactedText(Payload safe) {
        String safeText = redactText(text);
        boolean omitted = safeText.length() > MAX_TEXT;
        if (omitted) safeText = limit(safeText, MAX_TEXT - 25) + "\n[Agent Output Truncated]";
        return new AgentUpdate(sequence, generation, type, safeText, toolCallId, status, truncated || omitted, safe, turnId, elapsedMillis);
    }

    private static final Pattern NUMBER = Pattern.compile("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
    private static final AgentRedaction.Tree<Value> VALUES = new AgentRedaction.Tree<>() {
        public String string(Value value) { return value instanceof ScalarValue scalar && "string".equals(scalar.type()) ? scalar.value() : null; }
        public Map<String, Value> fields(Value value) { return value instanceof ObjectValue object ? object.fields() : null; }
        public Iterable<Value> items(Value value) { return value instanceof ArrayValue array ? array.items() : null; }
        public JsonPrimitive primitive(Value value) { return value instanceof ScalarValue ? json(value).getAsJsonPrimitive() : null; }
        public Value object(Map<String, Value> fields) { return new ObjectValue(fields); }
        public Value array(List<Value> items) { return new ArrayValue(items); }
        public Value scalar(JsonPrimitive value) { return immutable(value); }
    };

    private static boolean canonical(Value value) {
        if (value instanceof ObjectValue object) {
            for (Map.Entry<String, Value> field : object.fields().entrySet()) {
                if (field.getKey() == null || !canonical(field.getValue())) return false;
            }
        } else if (value instanceof ArrayValue array) {
            for (Value item : array.items()) if (!canonical(item)) return false;
        } else if (value instanceof ScalarValue scalar) {
            if (scalar.value() == null) return false;
            return switch (scalar.type() == null ? "" : scalar.type()) {
                case "string" -> true;
                case "boolean" -> "true".equals(scalar.value()) || "false".equals(scalar.value());
                case "number" -> NUMBER.matcher(scalar.value()).matches();
                default -> false;
            };
        }
        return true;
    }

    private static Value redact(Value value) {
        return canonical(value) ? AgentRedaction.redact(value, VALUES) : immutable(AgentRedaction.json(json(value)));
    }

    private static String redactPath(String value) { return value.contains("://") ? redactUri(value) : value; }

    private static String redactUri(String value) {
        int end = value.length();
        int query = value.indexOf('?');
        int fragment = value.indexOf('#');
        if (query >= 0) end = Math.min(end, query);
        if (fragment >= 0) end = Math.min(end, fragment);
        String safe = value.substring(0, end);
        int start = safe.indexOf("://");
        start = start >= 0 ? start + 3 : safe.startsWith("//") ? 2 : -1;
        if (start >= 0) {
            int path = safe.indexOf('/', start);
            int authorityEnd = path < 0 ? safe.length() : path;
            int user = safe.lastIndexOf('@', authorityEnd - 1);
            if (user >= start) safe = safe.substring(0, start) + safe.substring(user + 1);
        }
        return safe;
    }

    private static String redactText(String text) {
        text = AgentRedaction.text(text);
        if (text.length() > MAX_BYTES) return text;
        String direct = redactJson(text);
        if (direct != null) return direct;
        if (!text.contains("```") && !text.contains("~~~")) return text;
        StringBuilder result = new StringBuilder();
        StringBuilder block = null;
        String fence = "";
        for (String line : text.split("\n", -1)) {
            String stripped = line.stripLeading();
            if (block == null && (stripped.startsWith("```") || stripped.startsWith("~~~"))) {
                fence = stripped.substring(0, 3);
                result.append(line).append('\n');
                block = new StringBuilder();
            } else if (block != null && stripped.startsWith(fence)) {
                String safe = redactJson(block.toString());
                result.append(safe == null ? block : safe);
                if (!result.isEmpty() && result.charAt(result.length() - 1) != '\n') result.append('\n');
                result.append(line).append('\n');
                block = null;
            } else if (block != null) block.append(line).append('\n');
            else result.append(line).append('\n');
        }
        if (block != null) result.append(block);
        if (!result.isEmpty()) result.setLength(result.length() - 1);
        return result.toString();
    }

    private static String redactJson(String text) {
        String trimmed = text.stripLeading();
        if (!(trimmed.startsWith("{") || trimmed.startsWith("[")) || !boundedJson(text)) return null;
        try (JsonReader reader = new JsonReader(new StringReader(text))) {
            reader.setLenient(false);
            reader.skipValue();
            if (reader.peek() != JsonToken.END_DOCUMENT) return null;
            JsonElement parsed = JsonParser.parseString(text);
            if (!fits(parsed, 0, new int[]{MAX_BYTES, MAX_NODES})) return null;
            return AgentRedaction.json(parsed).toString();
        } catch (IOException | RuntimeException invalid) { return null; }
    }

    private static boolean boundedJson(String text) { return jsonShape(text, MAX_BYTES, MAX_DEPTH, MAX_NODES); }

    static boolean jsonShape(String text, int bytes, int maxDepth, int maxNodes) {
        if (text.length() > bytes) return false;
        boolean quoted = false;
        boolean escaped = false;
        int depth = 0;
        int nodes = 0;
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (quoted) {
                if (escaped) escaped = false;
                else if (character == '\\') escaped = true;
                else if (character == '"') quoted = false;
            } else if (character == '"') {
                quoted = true;
                if (++nodes > maxNodes) return false;
            } else if (character == '{' || character == '[') {
                if (++depth > maxDepth || ++nodes > maxNodes) return false;
            } else if (character == '}' || character == ']') {
                if (--depth < 0) return false;
            } else if (character == ',' && ++nodes > maxNodes) return false;
        }
        return depth == 0 && !quoted;
    }

    JsonObject stored() {
        JsonObject value = new JsonObject();
        value.addProperty("sequence", Long.toString(sequence));
        value.addProperty("generation", Long.toString(generation));
        value.addProperty("turnId", Long.toString(turnId));
        value.addProperty("elapsedMillis", Long.toString(elapsedMillis));
        value.addProperty("type", type);
        value.addProperty("text", text);
        value.addProperty("toolCallId", toolCallId);
        value.addProperty("status", status);
        value.addProperty("truncated", truncated);
        JsonObject data = new JsonObject();
        data.addProperty("size", payload.size());
        data.addProperty("title", payload.title());
        data.addProperty("kind", payload.kind());
        data.addProperty("name", payload.toolName());
        data.addProperty("messageId", payload.messageId());
        JsonArray content = new JsonArray();
        for (Block block : payload.content()) {
            JsonObject item = new JsonObject();
            item.addProperty("type", block.type());
            item.addProperty("text", block.text());
            item.addProperty("mimeType", block.mimeType());
            item.addProperty("uri", block.uri());
            item.addProperty("path", block.path());
            item.addProperty("oldText", block.oldText());
            item.addProperty("newText", block.newText());
            item.add("value", json(block.value()));
            content.add(item);
        }
        data.add("content", content);
        JsonArray locations = new JsonArray();
        for (Location location : payload.locations()) {
            JsonObject item = new JsonObject();
            item.addProperty("path", location.path());
            item.addProperty("line", location.line());
            locations.add(item);
        }
        data.add("locations", locations);
        data.add("rawInput", json(payload.input()));
        data.add("rawOutput", json(payload.output()));
        data.add("structured", json(payload.structured()));
        value.add("payload", data);
        return value;
    }

    static AgentUpdate restore(JsonObject value) {
        if (!fits(value, -4, new int[]{MAX_BYTES * 4, MAX_NODES * 4})) throw new IllegalArgumentException("Saved Agent Update Exceeds Its Limits");
        JsonObject data = value.getAsJsonObject("payload");
        List<Block> blocks = new ArrayList<>();
        for (JsonElement item : data.getAsJsonArray("content")) {
            JsonObject block = item.getAsJsonObject();
            blocks.add(new Block(string(block, "type"), string(block, "text"), string(block, "mimeType"), string(block, "uri"),
                    string(block, "path"), string(block, "oldText"), string(block, "newText"), immutable(block.get("value"))));
        }
        List<Location> locations = new ArrayList<>();
        JsonElement saved = data.get("locations");
        for (JsonElement item : saved != null && saved.isJsonArray() ? saved.getAsJsonArray() : new JsonArray()) {
            if (!item.isJsonObject()) continue;
            JsonObject location = item.getAsJsonObject();
            JsonElement line = location.get("line");
            int number = line instanceof JsonPrimitive primitive && primitive.isNumber() ? primitive.getAsInt() : 0;
            locations.add(new Location(string(location, "path"), Math.max(0, number)));
        }
        Payload restored = new Payload(string(data, "title"), string(data, "kind"), string(data, "name"), string(data, "messageId"), blocks, locations,
                immutable(data.get("rawInput")), immutable(data.get("rawOutput")), immutable(data.get("structured")), data.get("size").getAsInt());
        if (restored.size() < 0 || restored.size() > MAX_BYTES) throw new IllegalArgumentException("Saved Agent Payload Exceeds Its Limits");
        long sequence = Long.parseLong(value.get("sequence").getAsString());
        long generation = Long.parseLong(value.get("generation").getAsString());
        long turnId = value.has("turnId") ? Long.parseLong(identity(value, "turnId", 19, true)) : 0;
        if (value.has("turnId") && !Long.toString(turnId).equals(value.get("turnId").getAsString())) throw new IllegalArgumentException("Saved Agent Turn Identity Is Invalid");
        long elapsedMillis = value.has("elapsedMillis") ? Long.parseLong(identity(value, "elapsedMillis", 19, true)) : 0;
        if (value.has("elapsedMillis") && !Long.toString(elapsedMillis).equals(value.get("elapsedMillis").getAsString())) throw new IllegalArgumentException("Saved Agent Work Duration Is Invalid");
        String type = string(value, "type");
        String text = string(value, "text");
        if (elapsedMillis < 0 || sequence < 0 || generation < 0 || turnId < 0 || !journalType(type) || type.length() > 64 || text.length() > MAX_TEXT
                || string(value, "toolCallId").length() > 256 || string(value, "status").length() > 64) throw new IllegalArgumentException("Saved Agent Update Is Invalid");
        return new AgentUpdate(sequence, generation, type, text, string(value, "toolCallId"), string(value, "status"), value.get("truncated").getAsBoolean(), restored, turnId, elapsedMillis);
    }

    static JsonElement json(Value value) {
        if (value instanceof ObjectValue object) {
            JsonObject result = new JsonObject();
            object.fields().forEach((key, item) -> result.add(key, json(item)));
            return result;
        }
        if (value instanceof ArrayValue array) {
            JsonArray result = new JsonArray();
            array.items().forEach(item -> result.add(json(item)));
            return result;
        }
        if (value instanceof ScalarValue scalar) {
            if ("boolean".equals(scalar.type())) return new JsonPrimitive(Boolean.parseBoolean(scalar.value()));
            if ("number".equals(scalar.type())) return JsonParser.parseString(scalar.value());
            return new JsonPrimitive(scalar.value());
        }
        return JsonNull.INSTANCE;
    }

    private static Value immutable(JsonElement value) {
        if (value == null || value.isJsonNull()) return new NullValue();
        if (value.isJsonObject()) {
            Map<String, Value> fields = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> entry : value.getAsJsonObject().entrySet()) fields.put(entry.getKey(), immutable(entry.getValue()));
            return new ObjectValue(fields);
        }
        if (value.isJsonArray()) {
            List<Value> items = new ArrayList<>();
            for (JsonElement item : value.getAsJsonArray()) items.add(immutable(item));
            return new ArrayValue(items);
        }
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        return new ScalarValue(primitive.isString() ? "string" : primitive.isBoolean() ? "boolean" : "number", primitive.getAsString());
    }

    private static String limit(String value, int length) {
        if (value.length() <= length) return value;
        int end = length;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end);
    }

    private static String string(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value instanceof JsonPrimitive primitive && primitive.isString() ? primitive.getAsString() : "";
    }

    private static boolean fits(JsonElement value, int depth, int[] budget) {
        if (depth > MAX_DEPTH || --budget[1] < 0 || budget[0] < 0) return false;
        if (value == null || value.isJsonNull()) budget[0] -= 4;
        else if (value.isJsonObject()) {
            budget[0] -= 2;
            JsonObject object = value.getAsJsonObject();
            if (object.size() > budget[1]) return false;
            boolean first = true;
            for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
                budget[0] -= first ? 1 : 2;
                first = false;
                if (!stringFits(entry.getKey(), budget) || !fits(entry.getValue(), depth + 1, budget)) return false;
            }
        } else if (value.isJsonArray()) {
            budget[0] -= 2;
            if (value.getAsJsonArray().size() > budget[1]) return false;
            boolean first = true;
            for (JsonElement child : value.getAsJsonArray()) {
                if (!first) budget[0]--;
                first = false;
                if (!fits(child, depth + 1, budget)) return false;
            }
        } else {
            JsonPrimitive primitive = value.getAsJsonPrimitive();
            if (primitive.isString()) return stringFits(primitive.getAsString(), budget);
            budget[0] -= primitive.getAsString().length();
        }
        return budget[0] >= 0;
    }

    private static boolean stringFits(String text, int[] budget) {
        budget[0] -= 2;
        if (text.length() > budget[0]) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\' || c == '\b' || c == '\f' || c == '\n' || c == '\r' || c == '\t') budget[0] -= 2;
            else if (c < 32 || c == '\u2028' || c == '\u2029') budget[0] -= 6;
            else if (c < 128) budget[0]--;
            else if (c < 2048) budget[0] -= 2;
            else if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                budget[0] -= 4;
                i++;
            } else budget[0] -= 3;
            if (budget[0] < 0) return false;
        }
        return budget[0] >= 0;
    }
}
