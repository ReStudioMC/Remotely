package redxax.oxy.remotely.agent.ui;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import restudio.rebase.agent.AgentUpdate;
import restudio.rebase.agent.AgentRedaction;
import restudio.rescreen.text.rich.RichText;
import restudio.rebase.rewind.RewindDiffDocument;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffPlugin;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

final class AgentContent {
    private static final int LIMIT = 65536;
    private static final Gson DISPLAY = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();

    record Review(String text, boolean complete) { }

    record Diff(String text, Map<Integer, DiffPlugin.LineType> lines) { }

    record Display(AgentUpdate.Value output, List<AgentUpdate.Block> content, AgentUpdate.Value input, boolean omitted, String text, Diff diff) {
        boolean matches(AgentUpdate.Payload payload, boolean truncated) {
            return omitted == truncated && output.equals(payload.output()) && content.equals(payload.content()) && input.equals(payload.input());
        }
    }

    static String copyText(String text) { return RichText.copyMarkdown(AgentEmbed.copyText(text)); }

    static Display prepare(AgentUpdate.Payload payload, boolean omitted) {
        Diff diff = diff(payload);
        return new Display(payload.output(), payload.content(), payload.input(), omitted, diff == null ? describe(payload, omitted) : diff.text(), diff);
    }

    static Diff diff(AgentUpdate.Payload payload) {
        StringBuilder text = new StringBuilder();
        Map<Integer, DiffPlugin.LineType> lines = new LinkedHashMap<>();
        try {
            for (AgentUpdate.Block block : payload.content()) {
                if (!block.type().equals("diff") || block.path().isBlank() || !(block.value() instanceof AgentUpdate.ObjectValue value)
                        || !(value.fields().get("newText") instanceof AgentUpdate.ScalarValue proposed) || !proposed.type().equals("string")) continue;
                AgentUpdate.Value original = value.fields().get("oldText");
                String before = original instanceof AgentUpdate.ScalarValue scalar && scalar.type().equals("string") ? scalar.value() : null;
                if (before == null && !(original instanceof AgentUpdate.NullValue)) return null;
                RewindDiffDocument diff = RewindDiffDocument.compare(AgentRedaction.text(block.path()), before == null ? null : AgentRedaction.text(before), AgentRedaction.text(proposed.value()));
                int offset = (int) text.chars().filter(character -> character == '\n').count();
                diff.lineTypes().forEach((line, type) -> lines.put(offset + line, type));
                text.append(diff.text()).append('\n');
            }
        } catch (IllegalArgumentException invalid) { return null; }
        if (!text.isEmpty() && text.length() <= 262144) return new Diff(text.toString(), Map.copyOf(lines));
        return diff(reviewValue(payload.input(), new boolean[]{true}));
    }

    static Diff diff(JsonElement value) {
        return diff(value, 0);
    }

    private static Diff diff(JsonElement value, int depth) {
        if (depth > 4 || value == null || !value.isJsonObject()) return null;
        JsonObject object = value.getAsJsonObject();
        try {
            if (object.has("path") && object.has("edits") && object.get("edits").isJsonArray()) {
                String path = AgentRedaction.text(object.get("path").getAsString());
                StringBuilder text = new StringBuilder();
                Map<Integer, DiffPlugin.LineType> lines = new LinkedHashMap<>();
                JsonArray edits = object.getAsJsonArray("edits");
                if (edits.isEmpty() || edits.size() > 32) return null;
                for (int index = 0; index < edits.size(); index++) {
                    JsonObject edit = edits.get(index).getAsJsonObject();
                    RewindDiffDocument diff = RewindDiffDocument.compare(path + " (Replacement " + (index + 1) + ")",
                            AgentRedaction.text(edit.get("before").getAsString()), AgentRedaction.text(edit.get("after").getAsString()));
                    int offset = (int) text.chars().filter(character -> character == '\n').count();
                    diff.lineTypes().forEach((line, type) -> lines.put(offset + line, type));
                    text.append(diff.text()).append('\n');
                    if (text.length() > 262144) return null;
                }
                return new Diff(text.toString(), Map.copyOf(lines));
            }
            if (object.has("kind") && "CONDITIONAL".equals(object.get("kind").getAsString()) && object.has("paths")
                    && object.getAsJsonArray("paths").size() == 1 && object.has("expectedExists") && object.has("content")) {
                String before = object.get("expectedExists").getAsBoolean() ? AgentRedaction.text(object.get("expectedContent").getAsString()) : null;
                String after = object.get("content").isJsonNull() ? null : AgentRedaction.text(object.get("content").getAsString());
                RewindDiffDocument diff = RewindDiffDocument.compare(AgentRedaction.text(object.getAsJsonArray("paths").get(0).getAsString()), before, after);
                return new Diff(diff.text(), diff.lineTypes());
            }
            for (String key : List.of("input", "arguments", "request")) {
                Diff nested = diff(object.get(key), depth + 1);
                if (nested != null) return nested;
            }
        } catch (RuntimeException invalid) { return null; }
        return null;
    }

    private AgentContent() { }

    static Review review(AgentUpdate.Payload payload) {
        boolean[] complete = {true};
        JsonElement raw = reviewValue(payload.structured(), complete);
        JsonElement value = AgentRedaction.json(raw);
        if (!value.equals(raw)) complete[0] = false;
        String text = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(value);
        if (text.length() > 262144) return new Review("This Action Exceeds The Complete Review Display Limit. Reject Or Cancel It", false);
        if (!complete[0]) text += "\nCredential Fields Are Hidden. This Action Cannot Be Approved In This Workspace";
        return new Review(text, complete[0] && !(payload.structured() instanceof AgentUpdate.NullValue));
    }

    private static JsonElement reviewValue(AgentUpdate.Value value, boolean[] complete) {
        return switch (value) {
            case null -> { complete[0] = false; yield JsonNull.INSTANCE; }
            case AgentUpdate.NullValue ignored -> JsonNull.INSTANCE;
            case AgentUpdate.ScalarValue scalar -> switch (scalar.type()) {
                case "boolean" -> new JsonPrimitive(Boolean.parseBoolean(scalar.value()));
                case "number" -> number(scalar.value(), complete);
                default -> new JsonPrimitive(scalar.value());
            };
            case AgentUpdate.ArrayValue array -> {
                JsonArray result = new JsonArray();
                for (AgentUpdate.Value item : array.items()) result.add(reviewValue(item, complete));
                yield result;
            }
            case AgentUpdate.ObjectValue object -> {
                JsonObject result = new JsonObject();
                object.fields().forEach((name, item) -> result.add(name, reviewValue(item, complete)));
                yield result;
            }
        };
    }

    private static JsonElement number(String value, boolean[] complete) {
        try { return new JsonPrimitive(new BigDecimal(value)); }
        catch (NumberFormatException invalid) { complete[0] = false; return new JsonPrimitive(value); }
    }

    static String describe(AgentUpdate.Payload payload) {
        return describe(payload, false);
    }

    static String describe(AgentUpdate.Payload payload, boolean omitted) {
        StringBuilder text = new StringBuilder();
        if (omitted) text.append("[Additional Agent Output Omitted]\n");
        if (!(payload.output() instanceof AgentUpdate.NullValue)) append(text, payload.output());
        else if (!payload.content().isEmpty()) {
            for (int index = 0; index < payload.content().size(); index++) {
                AgentUpdate.Block block = payload.content().get(index);
                if (!text.isEmpty()) text.append('\n');
                if (!block.text().isEmpty()) text.append(formatJson(block.text()));
                else append(text, block.value());
                if (text.length() >= LIMIT) {
                    if (index + 1 < payload.content().size()) text.append("\n[Display Limit Reached]");
                    break;
                }
            }
        } else if (!(payload.input() instanceof AgentUpdate.NullValue)) append(text, payload.input());
        return bounded(text.toString());
    }

    static String formatMarkdown(String source) {
        StringBuilder result = new StringBuilder();
        StringBuilder block = null;
        String fence = "";
        for (String line : source.split("\n", -1)) {
            String stripped = line.stripLeading();
            if (block == null && (stripped.startsWith("```") || stripped.startsWith("~~~"))) {
                int length = 0;
                while (length < stripped.length() && stripped.charAt(length) == stripped.charAt(0)) length++;
                fence = stripped.substring(0, length);
                block = new StringBuilder();
                result.append(line).append('\n');
            } else if (block != null && stripped.startsWith(fence) && stripped.substring(fence.length()).isBlank()) {
                String raw = block.toString();
                if (raw.endsWith("\n")) raw = raw.substring(0, raw.length() - 1);
                if (!block.isEmpty()) result.append(formatJson(raw)).append('\n');
                result.append(line).append('\n');
                block = null;
            } else if (block == null) result.append(line).append('\n');
            else block.append(line).append('\n');
        }
        if (block != null) result.append(block);
        if (!result.isEmpty()) result.setLength(result.length() - 1);
        return result.toString();
    }

    static String formatJson(String source) {
        String value = source.strip();
        if (value.length() > LIMIT || !(value.startsWith("{") || value.startsWith("["))) return source;
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (quoted) {
                if (escaped) escaped = false;
                else if (character == '\\') escaped = true;
                else if (character == '"') quoted = false;
            } else if (character == '"') quoted = true;
            else if (character == '{' || character == '[') { if (++depth > 16) return source; }
            else if (character == '}' || character == ']') { if (--depth < 0) return source; }
        }
        if (depth != 0 || quoted) return source;
        try (JsonReader reader = new JsonReader(new StringReader(value))) {
            reader.setLenient(false);
            reader.skipValue();
            if (reader.peek() != JsonToken.END_DOCUMENT) return source;
        } catch (IOException | RuntimeException invalid) { return source; }
        StringBuilder result = new StringBuilder();
        quoted = false;
        escaped = false;
        char previous = 0;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (quoted) {
                result.append(character);
                if (escaped) escaped = false;
                else if (character == '\\') escaped = true;
                else if (character == '"') quoted = false;
            } else if (character == '"') {
                result.append(character);
                quoted = true;
            } else if (character == '{' || character == '[') {
                result.append(character);
                depth++;
                int next = index + 1;
                while (next < value.length() && Character.isWhitespace(value.charAt(next))) next++;
                if (next < value.length() && value.charAt(next) != '}' && value.charAt(next) != ']') newline(result, depth);
            } else if (character == '}' || character == ']') {
                depth--;
                if (previous != '{' && previous != '[') newline(result, depth);
                result.append(character);
            } else if (character == ',') {
                result.append(character);
                newline(result, depth);
            } else if (character == ':') result.append(": ");
            else if (!Character.isWhitespace(character)) result.append(character);
            if (!Character.isWhitespace(character)) previous = character;
            if (result.length() > LIMIT) return source;
        }
        return result.toString();
    }

    private static void newline(StringBuilder text, int depth) {
        text.append('\n').append("  ".repeat(depth));
    }

    private static String bounded(String value) {
        if (value.length() <= LIMIT) return value;
        String marker = "\n[Display Limit Reached]";
        int end = LIMIT - marker.length();
        if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end) + marker;
    }

    private static void append(StringBuilder text, AgentUpdate.Value value) {
        if (value instanceof AgentUpdate.ScalarValue scalar && scalar.type().equals("string")) text.append(formatJson(scalar.value()));
        else text.append(DISPLAY.toJson(displayValue(value)));
    }

    private static JsonElement displayValue(AgentUpdate.Value value) {
        return AgentRedaction.json(reviewValue(value, new boolean[]{true}));
    }
}
