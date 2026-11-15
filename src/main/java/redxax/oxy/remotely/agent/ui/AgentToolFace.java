package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.AgentUpdate;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;

record AgentToolFace(String name, String icon, String hint, String player) {
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_-]*(\\.[a-z0-9_-]+)+");
    private static final Pattern DIRECT_ACTION = Pattern.compile("(?<![a-z0-9.])(?:mcp\\.)?(?:restudio\\.)?actions\\.([a-z]+)(?![a-z0-9.])");
    private static final List<String> SUBJECTS = List.of("player", "playerName", "username", "user", "name", "path", "file", "resourceKey", "resource", "query", "command");

    private static final List<String[]> DOMAINS = List.of(
            new String[]{"restart", "reload.png"}, new String[]{"start", "start.png"}, new String[]{"stop", "stop.png"}, new String[]{"kill", "stop.png"},
            new String[]{"console", "terminal.png"}, new String[]{"command", "terminal.png"}, new String[]{"player", "steve.png"},
            new String[]{"resync", "ReSync.png"}, new String[]{"resource", "resources.png"}, new String[]{"workspace", "explorer.png"},
            new String[]{"file", "explorer.png"}, new String[]{"folder", "explorer.png"}, new String[]{"network", "reverse.png"},
            new String[]{"proxy", "reverse.png"}, new String[]{"port", "reverse.png"}, new String[]{"http", "reverse.png"},
            new String[]{"browser", "minibrowser.png"}, new String[]{"backup", "backup.png"}, new String[]{"world", "earth.png"},
            new String[]{"rewind", "Rewind.png"}, new String[]{"java", "java.png"}, new String[]{"schedule", "history.png"},
            new String[]{"log", "text.png"}, new String[]{"metric", "graph.png"}, new String[]{"overview", "graph.png"},
            new String[]{"search", "search.png"}, new String[]{"find", "search.png"});

    static AgentToolFace of(AgentUpdate.Payload payload, String title, Function<String, String> titles) {
        String raw = title.isBlank() ? payload.toolName() : title;
        String hint = raw + (payload.toolName().isBlank() || raw.contains(payload.toolName()) ? "" : "\n" + payload.toolName());
        String probe = (payload.toolName() + " " + raw).toLowerCase(Locale.ROOT).replace('_', '.');
        if (probe.contains("capabilities.call")) {
            AgentUpdate.ObjectValue call = call(payload.input(), titles, 0);
            String id = call == null ? "" : scalar(call, "name");
            String known = id.isBlank() ? "" : titles.apply(id);
            String name = !known.isBlank() ? known : id.isBlank() ? "ReStudio Action" : humanize(id);
            AgentUpdate.Value arguments = call == null ? new AgentUpdate.NullValue() : call.fields().get("arguments");
            String subject = subject(arguments);
            String player = id.contains("player") && !subject.isBlank() && subject.matches("[A-Za-z0-9_]{1,16}") ? subject : "";
            return new AgentToolFace(subject.isBlank() ? name : name + " · " + subject, domain(id), id.isBlank() ? hint : id + "\n" + hint, player);
        }
        if (probe.contains("capabilities.batch")) return new AgentToolFace("Batch Independent Reads", "search.png", hint, "");
        if (probe.contains("capabilities.search")) return new AgentToolFace("Search ReStudio Tools", "search.png", hint, "");
        if (probe.contains("capabilities.context")) return new AgentToolFace("Read Workspace Context", "restudio.png", hint, "");
        if (probe.contains("capabilities.describe")) return new AgentToolFace("Read Tool Details", "info.png", hint, "");
        if (probe.contains("capabilities.request")) return new AgentToolFace("Check ReStudio Access", "restudio.png", hint, "");
        var action = DIRECT_ACTION.matcher(probe);
        if (action.find()) {
            AgentToolFace face = switch (action.group(1)) {
                case "status" -> new AgentToolFace("Read Server Status", "graph.png", hint, "");
                case "install" -> new AgentToolFace("Install Resource", "download.png", hint, "");
                case "installstatus" -> new AgentToolFace("Check Installation", "checkmark.png", hint, "");
                case "resources" -> new AgentToolFace("List Installed Resources", "resources.png", hint, "");
                case "players" -> new AgentToolFace("List Players", "steve.png", hint, "");
                case "console" -> new AgentToolFace("Read Server Console", "terminal.png", hint, "");
                case "restart" -> new AgentToolFace("Restart Server", "reload.png", hint, "");
                case "restartstatus" -> new AgentToolFace("Check Restart", "checkmark.png", hint, "");
                default -> null;
            };
            if (face != null) return face;
        }
        if (probe.contains("invalid tool") || probe.contains("invalid.tool")) return new AgentToolFace("Unavailable Tool", "404.png", hint, "");
        if (payload.toolName().startsWith("resync.")) {
            String known = titles.apply(payload.toolName());
            return new AgentToolFace(known.isBlank() ? shorten(raw) : known, domain(payload.toolName()), hint, "");
        }
        String location = payload.locations().isEmpty() ? "" : payload.locations().getFirst().path();
        if (location.isBlank()) location = payload.content().stream().map(AgentUpdate.Block::path).filter(path -> !path.isBlank()).findFirst().orElse("");
        String file = location.isBlank() ? "" : leaf(location);
        String text = shorten(raw.replace("`", "").strip());
        return switch (payload.kind()) {
            case "edit" -> new AgentToolFace(file.isBlank() ? verb("Edit", text) : "Edit " + file, "edit.png", hint, "");
            case "read" -> new AgentToolFace(file.isBlank() ? verb("Read", text) : "Read " + file, "file.png", hint, "");
            case "delete" -> new AgentToolFace(file.isBlank() ? verb("Delete", text) : "Delete " + file, "delete.png", hint, "");
            case "move" -> new AgentToolFace(file.isBlank() ? verb("Move", text) : "Move " + file, "explorer.png", hint, "");
            case "search" -> new AgentToolFace(verb("Search", text), "search.png", hint, "");
            case "fetch" -> new AgentToolFace(verb("Fetch", text), "minibrowser.png", hint, "");
            case "think" -> new AgentToolFace(text.isBlank() ? "Think" : text, "chat.png", hint, "");
            case "switch_mode" -> new AgentToolFace(text.isBlank() ? "Switch Mode" : text, "settings.png", hint, "");
            case "execute" -> new AgentToolFace(verb("Run", text), "terminal.png", hint, "");
            default -> new AgentToolFace(text.isBlank() ? "Action" : text, "terminal.png", hint, "");
        };
    }

    private static String verb(String verb, String text) {
        if (text.isBlank()) return verb;
        String lower = text.toLowerCase(Locale.ROOT);
        String start = verb.toLowerCase(Locale.ROOT);
        return lower.startsWith(start) || lower.startsWith(start.substring(0, Math.min(3, start.length()))) ? text : verb + " " + text;
    }

    private static String domain(String id) {
        String lower = id.toLowerCase(Locale.ROOT);
        String[] parts = lower.split("[.:/]");
        int end = parts.length;
        if (end > 0 && parts[end - 1].matches("r[0-9a-f]{64}")) end--;
        String action = end == 0 ? "" : parts[end - 1];
        String icon = switch (action) {
            case "edit", "plan", "patch" -> "edit.png";
            case "search", "find", "query" -> "search.png";
            case "apply", "save", "write", "commit" -> "save.png";
            case "download", "install", "import" -> "download.png";
            case "refresh", "reload", "reconnect" -> "reload.png";
            case "delete", "remove", "trash", "purge" -> "delete.png";
            case "create", "template" -> "create.png";
            case "validate", "check" -> "checkmark.png";
            default -> "";
        };
        if (!icon.isBlank()) return icon;
        if (lower.startsWith("resync.")) return switch (action) {
            case "read", "schema" -> "text.png";
            case "diagnostics" -> "info.png";
            case "references" -> "reverse.png";
            case "status" -> "history.png";
            default -> "ReSync.png";
        };
        for (String[] entry : DOMAINS) if (lower.contains(entry[0])) return entry[1];
        return "restudio.png";
    }

    private static String humanize(String id) {
        String[] parts = id.split("[.:/]");
        List<String> words = new ArrayList<>();
        int end = parts.length;
        if (end > 0 && parts[end - 1].matches("r[0-9a-f]{64}")) end--;
        for (int index = Math.max(0, end - 2); index < end; index++) {
            for (String word : parts[index].split("[_\\-]")) {
                if (!word.isBlank()) words.add(Character.toUpperCase(word.charAt(0)) + word.substring(1));
            }
        }
        return words.isEmpty() ? id : String.join(" ", words);
    }

    private static String leaf(String path) {
        String trimmed = path.endsWith("/") || path.endsWith("\\") ? path.substring(0, path.length() - 1) : path;
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        return slash < 0 ? trimmed : trimmed.substring(slash + 1);
    }

    private static String shorten(String text) {
        StringBuilder result = new StringBuilder();
        for (String token : text.split(" ", -1)) {
            if (!result.isEmpty()) result.append(' ');
            boolean path = !token.contains("://") && (token.startsWith("/") || token.startsWith("~/") || token.matches("[A-Za-z]:\\\\.*")) && token.length() > 1;
            result.append(path ? leaf(token) : token);
        }
        String value = result.toString();
        return value.length() > 160 ? value.substring(0, 159) + "…" : value;
    }

    private static AgentUpdate.ObjectValue call(AgentUpdate.Value value, Function<String, String> titles, int depth) {
        if (depth > 3 || !(value instanceof AgentUpdate.ObjectValue object)) return null;
        String id = scalar(object, "name");
        if (!id.isBlank() && (ID.matcher(id).matches() || !titles.apply(id).isBlank())) return object;
        for (String nested : List.of("arguments", "input", "params", "request")) {
            AgentUpdate.ObjectValue found = call(object.fields().get(nested), titles, depth + 1);
            if (found != null) return found;
        }
        return null;
    }

    private static String subject(AgentUpdate.Value value) {
        if (!(value instanceof AgentUpdate.ObjectValue object)) return "";
        for (String key : SUBJECTS) {
            String found = scalar(object, key);
            if (found.isBlank()) continue;
            if (key.equals("path") || key.equals("file")) found = leaf(found);
            return found.length() > 48 ? found.substring(0, 47) + "…" : found;
        }
        return "";
    }

    private static String scalar(AgentUpdate.ObjectValue object, String name) {
        return object.fields().get(name) instanceof AgentUpdate.ScalarValue scalar && scalar.type().equals("string") ? scalar.value().strip() : "";
    }
}
