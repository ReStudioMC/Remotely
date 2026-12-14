package redxax.oxy.remotely.agent.ui;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import restudio.rebase.agent.AgentUpdate;
import restudio.rebase.agent.AgentRedaction;
import restudio.rescreen.text.rich.RichText;
import restudio.rebase.rewind.RewindDiffDocument;
import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rebase.ui.widgets.editor.language.EditorLanguageRegistry;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffPlugin;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffSyntaxHighlighter;
import restudio.rebase.ui.widgets.editor.plugins.impl.StandardSyntaxHighlighter;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class AgentContent {
    private static final int LIMIT = 65536;
    private static final Gson DISPLAY = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();

    record Review(String text, boolean complete) { }

    record Diff(String text, Map<Integer, DiffPlugin.LineType> lines, Map<Integer, String> languages) { }

    record Resource(String name, String uri, String mime, String data) { }

    record Display(AgentUpdate.Payload source, boolean omitted, String text, Diff diff, String command, String heading, List<Resource> resources) {
        boolean matches(AgentUpdate.Payload payload, boolean truncated) {
            return omitted == truncated && source.output().equals(payload.output()) && source.content().equals(payload.content())
                    && source.input().equals(payload.input()) && source.kind().equals(payload.kind()) && source.toolName().equals(payload.toolName())
                    && source.title().equals(payload.title()) && source.locations().equals(payload.locations());
        }

        String raw() {
            JsonObject data = new JsonObject();
            if (!(source.input() instanceof AgentUpdate.NullValue)) data.add("rawInput", displayValue(source.input()));
            if (!(source.output() instanceof AgentUpdate.NullValue)) data.add("rawOutput", displayValue(source.output()));
            if (!source.content().isEmpty()) {
                JsonArray blocks = new JsonArray();
                for (AgentUpdate.Block block : source.content()) {
                    if (block.value() instanceof AgentUpdate.NullValue) blocks.add(AgentRedaction.text(block.text()));
                    else blocks.add(displayValue(block.value()));
                }
                data.add("content", blocks);
            }
            if (omitted) data.addProperty("truncated", true);
            return data.size() == 0 ? "" : DISPLAY.toJson(data);
        }
    }

    static String copyText(String text) { return RichText.copyMarkdown(AgentEmbed.copyText(text)); }

    static Resource media(AgentUpdate.Block block) {
        Output output = new Output(false);
        output.append(displayValue(block.value()), 0);
        return output.resources.values().stream().findFirst().orElse(null);
    }

    static Display prepare(AgentUpdate.Payload payload, boolean omitted) {
        Diff diff = diff(payload);
        String command = AgentToolFace.command(payload);
        Output output = new Output(AgentToolFace.shell(payload));
        output.read(payload);
        String heading = output.error ? "Error" : diff != null ? "Changes" : output.shell ? "Output" : "Result";
        String text = bounded(output.text.toString());
        if (diff != null) text = diff.text() + (text.isBlank() ? "" : "\n" + text);
        if (omitted) text += "\n[Additional Agent Output Omitted]";
        return new Display(payload, omitted, diff == null ? bounded(text) : text, diff, command, heading, List.copyOf(output.resources.values()));
    }

    static void applySyntax(CodeEditorWidget editor, Display display, Map<Integer, DiffPlugin.LineType> lines) {
        String language = "plain";
        if (!display.command().isBlank()) {
            AgentToolSyntax syntax = new AgentToolSyntax(editor);
            syntax.command(display.command(), validJson(display.text().strip()));
            editor.setSyntaxHighlighter(syntax);
            language = "shell";
        } else if (display.diff() != null) {
            Map<Integer, String> languages = display.diff().languages();
            if (languages.size() > 1) {
                AgentToolSyntax syntax = new AgentToolSyntax(editor);
                syntax.changes(languages, lines);
                editor.setSyntaxHighlighter(syntax);
                language = "diff";
            } else {
                DiffSyntaxHighlighter syntax = editor.getSyntaxHighlighter() instanceof DiffSyntaxHighlighter active ? active : new DiffSyntaxHighlighter();
                syntax.setLineTypes(lines);
                editor.setSyntaxHighlighter(syntax);
                language = languages.isEmpty() ? "plain" : languages.values().iterator().next();
            }
        } else {
            if (!(editor.getSyntaxHighlighter() instanceof StandardSyntaxHighlighter)) editor.setSyntaxHighlighter(new StandardSyntaxHighlighter());
            if (validJson(display.text().strip())) language = "json";
            else if (display.source().kind().equals("read") && display.source().locations().size() == 1 && !display.heading().equals("Error")) {
                language = EditorLanguageRegistry.detect(display.source().locations().getFirst().path());
            }
        }
        editor.setLanguage(language);
    }

    static String changeKind(AgentUpdate.Block block) {
        if (block.value() instanceof AgentUpdate.ObjectValue value && value.fields().get("_meta") instanceof AgentUpdate.ObjectValue meta
                && meta.fields().get("kind") instanceof AgentUpdate.ScalarValue kind) return kind.value();
        return "";
    }

    static Diff diff(AgentUpdate.Payload payload) {
        StringBuilder text = new StringBuilder();
        Map<Integer, DiffPlugin.LineType> lines = new LinkedHashMap<>();
        Map<Integer, String> languages = new LinkedHashMap<>();
        int offset = 0;
        String previousPath = "";
        for (AgentUpdate.Block block : payload.content()) {
            if (!block.type().equals("diff") || block.path().isBlank()) continue;
            String kind = changeKind(block);
            Map<String, AgentUpdate.Value> fields = block.value() instanceof AgentUpdate.ObjectValue value ? value.fields() : Map.of();
            String before = side(block.oldText(), fields.get("oldText"));
            String after = side(block.newText(), fields.get("newText"));
            if (kind.equals("delete")) after = null;
            else if (after == null) continue;
            if (kind.equals("add")) before = null;
            RewindDiffDocument diff;
            try {
                diff = RewindDiffDocument.compare(AgentRedaction.text(block.path()), before, after);
            } catch (IllegalArgumentException unsupported) {
                text.append(AgentRedaction.text(block.path())).append(" · Text Preview Unavailable\n");
                offset++;
                continue;
            }
            if (text.length() + diff.text().length() > 262144) {
                text.append("[Additional Changes Omitted]");
                break;
            }
            int start = offset;
            if (!block.path().equals(previousPath)) languages.put(start, EditorLanguageRegistry.detect(block.path()));
            previousPath = block.path();
            diff.lineTypes().forEach((line, type) -> lines.put(start + line, type));
            text.append(diff.text());
            offset += diff.lineTypes().size();
        }
        if (!text.isEmpty()) return new Diff(text.toString(), Map.copyOf(lines), Map.copyOf(languages));
        return diff(reviewValue(payload.input(), new boolean[]{true}));
    }

    private static String side(String text, AgentUpdate.Value field) {
        if (!text.isEmpty()) return AgentRedaction.text(text);
        if (field instanceof AgentUpdate.ScalarValue scalar && scalar.type().equals("string")) return AgentRedaction.text(scalar.value());
        return null;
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
                return new Diff(text.toString(), Map.copyOf(lines), Map.of(0, EditorLanguageRegistry.detect(path)));
            }
            if (object.has("kind") && "CONDITIONAL".equals(object.get("kind").getAsString()) && object.has("paths")
                    && object.getAsJsonArray("paths").size() == 1 && object.has("expectedExists") && object.has("content")) {
                String before = object.get("expectedExists").getAsBoolean() ? AgentRedaction.text(object.get("expectedContent").getAsString()) : null;
                String after = object.get("content").isJsonNull() ? null : AgentRedaction.text(object.get("content").getAsString());
                String path = AgentRedaction.text(object.getAsJsonArray("paths").get(0).getAsString());
                RewindDiffDocument diff = RewindDiffDocument.compare(path, before, after);
                return new Diff(diff.text(), diff.lineTypes(), Map.of(0, EditorLanguageRegistry.detect(path)));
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
        Display display = prepare(payload, false);
        if (!display.command().isBlank()) return display.command() + "\n" + display.text();
        if (display.text().isBlank() && !(payload.input() instanceof AgentUpdate.NullValue)) return bounded(DISPLAY.toJson(displayValue(payload.input())));
        return display.text();
    }

    private static final class Output {
        private static final Set<String> METADATA = Set.of("terminalId", "terminal_id", "metadata", "_meta", "isError", "is_error", "signal",
                "duration", "duration_ms", "durationMs", "exitCode", "exit_code", "exitStatus", "truncated", "toolCallId", "session_id", "sessionId");
        private final StringBuilder text = new StringBuilder();
        private final Map<String, Resource> resources = new LinkedHashMap<>();
        private final boolean shell;
        private boolean error;

        private Output(boolean shell) { this.shell = shell; }

        private void read(AgentUpdate.Payload payload) {
            append(displayValue(payload.output()), 0);
            boolean hasOutput = !text.isEmpty();
            for (AgentUpdate.Block block : payload.content()) {
                if (block.type().equals("terminal") || block.type().equals("diff")) continue;
                if (block.type().equals("resource_link") && !block.uri().isBlank()) {
                    resource(block.text(), block.uri(), block.mimeType(), "");
                    continue;
                }
                if (hasOutput && !block.type().equals("image") && !block.type().equals("resource")) continue;
                if (!block.text().isBlank()) append(new JsonPrimitive(AgentRedaction.text(block.text())), 0);
                else append(displayValue(block.value()), 0);
                if (text.length() >= LIMIT) break;
            }
        }

        private void resource(String name, String uri, String mime, String data) {
            if (uri.isBlank() && data.isBlank()) return;
            String key = uri.isBlank() ? data : uri;
            if (resources.containsKey(key)) return;
            if (resources.size() >= 16) {
                line(uri.isBlank() ? "Additional Image" : uri);
                return;
            }
            String label = name.isBlank() ? uri : name;
            int slash = Math.max(label.lastIndexOf('/'), label.lastIndexOf('\\'));
            if (slash >= 0 && slash + 1 < label.length()) label = label.substring(slash + 1);
            resources.put(key, new Resource(label.isBlank() ? "Image" : label, uri, mime, data));
        }

        private void line(String value) {
            if (value.isBlank() || text.length() >= LIMIT) return;
            if (!text.isEmpty() && text.charAt(text.length() - 1) != '\n') text.append('\n');
            text.append(value);
        }

        private void append(JsonElement value, int depth) {
            if (value == null || value.isJsonNull() || text.length() >= LIMIT) return;
            if (value.isJsonPrimitive()) {
                String raw = value.getAsString();
                if (depth < 8 && validJson(raw.strip())) {
                    append(AgentRedaction.json(JsonParser.parseString(raw)), depth + 1);
                } else line(raw);
                return;
            }
            if (value.isJsonArray() && blocks(value.getAsJsonArray())) {
                for (JsonElement block : value.getAsJsonArray()) append(block, depth + 1);
                return;
            }
            if (!value.isJsonObject() || depth >= 12) {
                line(DISPLAY.toJson(value));
                return;
            }
            JsonObject object = value.getAsJsonObject();
            String type = field(object, "type");
            if (type.equals("terminal")) return;
            if (type.equals("resource_link") || type.equals("image") || type.equals("resource")) {
                JsonObject item = object.has("resource") && object.get("resource").isJsonObject() ? object.getAsJsonObject("resource") : object;
                String uri = field(item, "uri");
                String mime = field(item, "mimeType");
                String data = mime.startsWith("image/") ? field(item, type.equals("image") ? "data" : "blob") : "";
                resource(field(item, "name"), uri, mime, data);
                if (type.equals("resource")) line(field(item, "text"));
                return;
            }
            error |= "true".equals(field(object, "isError")) || "true".equals(field(object, "is_error"));
            JsonElement failure = object.get("error");
            if (failure != null && !failure.isJsonNull() && !"false".equals(field(object, "error"))) {
                error = true;
                if (failure.isJsonPrimitive() && failure.getAsJsonPrimitive().isBoolean()) {
                    if (object.has("message")) {
                        append(object.get("message"), depth + 1);
                        return;
                    }
                } else {
                    append(failure, depth + 1);
                    return;
                }
            }
            if (object.has("result") && (object.get("result").isJsonObject() && object.getAsJsonObject("result").has("content")
                    || object.keySet().stream().allMatch(key -> METADATA.contains(key) || Set.of("result", "jsonrpc", "id", "error").contains(key)))) {
                append(object.get("result"), depth + 1);
                return;
            }
            JsonElement content = object.get("content");
            if (type.equals("content") || object.has("isError") || object.has("is_error") || object.has("structuredContent")
                    || content != null && content.isJsonArray() && blocks(content.getAsJsonArray())) {
                int start = text.length();
                int before = resources.size();
                if (content != null && !(content.isJsonArray() && content.getAsJsonArray().isEmpty())) append(content, depth + 1);
                if (text.length() == start && resources.size() == before) append(object.get("structuredContent"), depth + 1);
                if (text.length() != start || content != null) return;
            }
            if ((type.equals("text") || object.size() == 1) && object.has("text")) {
                append(object.get("text"), depth + 1);
                return;
            }
            if (object.has("stdout") || object.has("stderr") || object.has("aggregated_output") || object.has("aggregatedOutput") || shell && object.has("output")) {
                int start = text.length();
                append(object.get("stdout"), depth + 1);
                append(object.get("stderr"), depth + 1);
                if (text.length() == start) {
                    for (String key : List.of("aggregated_output", "aggregatedOutput", "output")) {
                        append(object.get(key), depth + 1);
                        if (text.length() != start) break;
                    }
                }
                exit(object);
                return;
            }
            if (METADATA.containsAll(object.keySet())) {
                exit(object);
                return;
            }
            line(DISPLAY.toJson(object));
        }

        private void exit(JsonObject object) {
            String code = field(object, object.has("exitCode") ? "exitCode" : "exit_code");
            String signal = field(object, "signal");
            if (!signal.isBlank()) {
                error = true;
                line("Signal " + signal);
            }
            if (!code.isBlank() && !code.equals("0")) {
                error = true;
                line("Exit Code " + code);
            }
        }

        private static String field(JsonObject object, String name) {
            JsonElement value = object.get(name);
            return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
        }

        private static boolean blocks(JsonArray array) {
            for (JsonElement item : array) {
                if (!item.isJsonObject()) return false;
                JsonObject block = item.getAsJsonObject();
                if (!Set.of("text", "terminal", "content", "resource", "resource_link", "image", "audio").contains(field(block, "type"))
                        && !(block.size() == 1 && block.has("text"))) return false;
            }
            return !array.isEmpty();
        }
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

    private static boolean validJson(String value) {
        if (value.length() > LIMIT || !(value.startsWith("{") || value.startsWith("["))) return false;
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
            else if (character == '{' || character == '[') { if (++depth > 16) return false; }
            else if (character == '}' || character == ']') { if (--depth < 0) return false; }
        }
        if (depth != 0 || quoted) return false;
        try (JsonReader reader = new JsonReader(new StringReader(value))) {
            reader.setLenient(false);
            reader.skipValue();
            if (reader.peek() != JsonToken.END_DOCUMENT) return false;
        } catch (IOException | RuntimeException invalid) { return false; }
        return true;
    }

    static String formatJson(String source) {
        String value = source.strip();
        if (!validJson(value)) return source;
        int depth = 0;
        boolean quoted = false;
        boolean escaped = false;
        StringBuilder result = new StringBuilder();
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

    private static JsonElement displayValue(AgentUpdate.Value value) {
        return AgentRedaction.json(reviewValue(value, new boolean[]{true}));
    }
}
