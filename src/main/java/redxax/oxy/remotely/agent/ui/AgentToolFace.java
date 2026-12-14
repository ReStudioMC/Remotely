package redxax.oxy.remotely.agent.ui;

import restudio.rebase.agent.AgentClient;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentRedaction;
import restudio.rebase.agent.AgentUpdate;
import restudio.rebase.agent.catalog.AgentIntegration;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;

record AgentToolFace(String name, String icon, String player) {
    private static final Pattern SPACE = Pattern.compile("[\\s\\p{Cntrl}\\u2028\\u2029\\u2400-\\u2426]+");
    private static final Pattern ANSI = Pattern.compile("\\x1B\\[[0-?]*[ -/]*[@-~]");

    AgentToolFace {
        name = SPACE.matcher(ANSI.matcher(name).replaceAll("")).replaceAll(" ").strip();
        if (name.isEmpty()) name = "Action";
    }

    static String statusLabel(String value) {
        return switch (value) {
            case "pending" -> "Queued";
            case "in_progress" -> "Working";
            case "completed" -> "Success";
            case "failed" -> "Failed";
            case "cancelled" -> "Stopped";
            default -> value.replace('_', ' ');
        };
    }

    static boolean shell(AgentUpdate.Payload payload) {
        String tool = payload.toolName().toLowerCase(Locale.ROOT);
        if (tool.equals("exec_command") || tool.equals("shell") || tool.equals("shell_command")) return true;
        return payload.kind().equals("execute") && server(payload).isBlank() && !payload.title().startsWith("mcp.") && !tool.startsWith("mcp.");
    }

    static String command(AgentUpdate.Payload payload) {
        if (!shell(payload)) return "";
        AgentUpdate.Value input = payload.input();
        if (input instanceof AgentUpdate.ObjectValue object) {
            input = object.fields().getOrDefault("command", object.fields().get("cmd"));
            if (input == null && object.fields().get("arguments") instanceof AgentUpdate.ObjectValue arguments) {
                input = arguments.fields().getOrDefault("command", arguments.fields().get("cmd"));
            }
        }
        String command = "";
        if (input instanceof AgentUpdate.ArrayValue array) {
            List<String> parts = new ArrayList<>();
            for (AgentUpdate.Value item : array.items()) {
                if (!(item instanceof AgentUpdate.ScalarValue scalar) || !scalar.type().equals("string")) return "";
                parts.add(scalar.value());
            }
            if (parts.size() == 3 && List.of("-lc", "-c", "-Command", "/c").contains(parts.get(1))) command = parts.getLast();
            else command = String.join(" ", parts);
        } else if (input instanceof AgentUpdate.ScalarValue scalar && scalar.type().equals("string")) command = scalar.value();
        return AgentRedaction.text(command).replace("\r\n", "\n").replace('\r', '\n');
    }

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

    private static final Pattern MCP_CALL = Pattern.compile("^(?:Run )?([^\\s]{1,128}): [A-Za-z0-9_.-]+$");

    static String server(AgentUpdate.Payload payload) {
        if (payload.input() instanceof AgentUpdate.ObjectValue object && !scalar(object, "tool").isBlank()) {
            String server = scalar(object, "server");
            if (!server.isBlank()) return server;
        }
        var match = MCP_CALL.matcher(payload.title().isBlank() ? payload.toolName() : payload.title());
        return match.matches() ? match.group(1) : "";
    }

    static Set<String> observedServers(AgentClient service, AgentProfile profile) {
        AgentThread thread = service == null ? null : service.session();
        if (thread == null || !profile.agentId().equals("codex-acp") || !thread.snapshot().profile().id().equals(profile.id())) return Set.of();
        AgentThread.Transcript transcript = thread.transcript();
        if (transcript == null || !thread.transcriptCurrent(transcript)) return Set.of();
        Set<String> names = new LinkedHashSet<>();
        for (AgentUpdate update : transcript.updates()) {
            if (update.toolCallId().isBlank()) continue;
            String name = server(update.payload());
            if (name.isBlank()) continue;
            if (AgentIntegration.validServerName(name) && !name.equalsIgnoreCase("ReStudio") && !name.startsWith("integration:")) names.add(name);
        }
        return names;
    }

    static AgentToolFace of(AgentUpdate.Payload payload, String title, Function<String, String> titles) {
        String raw = title.isBlank() ? payload.toolName() : title;
        String command = command(payload);
        if (!command.isBlank()) {
            String preview = raw.isBlank() || raw.equals(payload.toolName()) || raw.equalsIgnoreCase("Run") ? command : raw;
            return new AgentToolFace(commandTitle(preview), "terminal.png", "");
        }
        if (raw.regionMatches(true, 0, "Web search:", 0, 11)) return new AgentToolFace("Search The Web · " + raw.substring(11).strip(), "search.png", "");
        String probe = (payload.toolName() + " " + raw).toLowerCase(Locale.ROOT).replace('_', '.');
        if (probe.contains("capabilities.call")) {
            AgentUpdate.ObjectValue call = call(payload.input(), titles, 0);
            String id = call == null ? "" : scalar(call, "name");
            String known = id.isBlank() ? "" : titles.apply(id);
            String name = !known.isBlank() ? known : id.isBlank() ? "ReStudio Action" : humanize(id);
            AgentUpdate.Value arguments = call == null ? new AgentUpdate.NullValue() : call.fields().get("arguments");
            String subject = subject(arguments);
            String player = id.contains("player") && !subject.isBlank() && subject.matches("[A-Za-z0-9_]{1,16}") ? subject : "";
            return new AgentToolFace(subject.isBlank() ? name : name + " · " + subject, domain(id), player);
        }
        if (probe.contains("capabilities.batch")) return new AgentToolFace("Batch Independent Reads", "search.png", "");
        if (probe.contains("capabilities.search")) return new AgentToolFace("Search ReStudio Tools", "search.png", "");
        if (probe.contains("capabilities.context")) return new AgentToolFace("Read Workspace Context", "restudio.png", "");
        if (probe.contains("capabilities.describe")) return new AgentToolFace("Read Tool Details", "info.png", "");
        if (probe.contains("capabilities.request")) return new AgentToolFace("Check ReStudio Access", "restudio.png", "");
        var action = DIRECT_ACTION.matcher(probe);
        if (action.find()) {
            AgentToolFace face = switch (action.group(1)) {
                case "status" -> new AgentToolFace("Read Server Status", "graph.png", "");
                case "install" -> new AgentToolFace("Install Resource", "download.png", "");
                case "installstatus" -> new AgentToolFace("Check Installation", "checkmark.png", "");
                case "resources" -> new AgentToolFace("List Installed Resources", "resources.png", "");
                case "players" -> new AgentToolFace("List Players", "steve.png", "");
                case "console" -> new AgentToolFace("Read Server Console", "terminal.png", "");
                case "restart" -> new AgentToolFace("Restart Server", "reload.png", "");
                case "restartstatus" -> new AgentToolFace("Check Restart", "checkmark.png", "");
                default -> null;
            };
            if (face != null) return face;
        }
        if (probe.contains("invalid tool") || probe.contains("invalid.tool")) return new AgentToolFace("Unavailable Tool", "404.png", "");
        if (payload.toolName().startsWith("resync.")) {
            String known = titles.apply(payload.toolName());
            return new AgentToolFace(known.isBlank() ? shorten(raw) : known, domain(payload.toolName()), "");
        }
        String server = server(payload);
        if (!server.isBlank() && payload.input() instanceof AgentUpdate.ObjectValue object) {
            String tool = scalar(object, "tool");
            if (!tool.isBlank()) return new AgentToolFace(server + " · " + humanize(tool), "settings.png", "");
        }
        String location = payload.locations().isEmpty() ? "" : payload.locations().getFirst().path();
        if (location.isBlank()) location = payload.content().stream().map(AgentUpdate.Block::path).filter(path -> !path.isBlank()).findFirst().orElse("");
        String file = location.isBlank() ? "" : leaf(location);
        String text = shorten(raw.replace("`", "").strip());
        return switch (payload.kind()) {
            case "edit" -> edit(payload, file, text);
            case "read" -> new AgentToolFace(file.isBlank() ? verb("Read", text) : "Read " + file, "file.png", "");
            case "delete" -> new AgentToolFace(file.isBlank() ? verb("Delete", text) : "Delete " + file, "delete.png", "");
            case "move" -> new AgentToolFace(file.isBlank() ? verb("Move", text) : "Move " + file, "explorer.png", "");
            case "search" -> new AgentToolFace(verb("Search", text), "search.png", "");
            case "fetch" -> new AgentToolFace(verb("Fetch", text), "minibrowser.png", "");
            case "think" -> new AgentToolFace(text.isBlank() ? "Think" : text, "chat.png", "");
            case "switch_mode" -> new AgentToolFace(text.isBlank() ? "Switch Mode" : text, "settings.png", "");
            case "execute" -> new AgentToolFace(commandTitle(raw), "terminal.png", "");
            default -> new AgentToolFace(text.isBlank() ? "Action" : text, "terminal.png", "");
        };
    }

    private static AgentToolFace edit(AgentUpdate.Payload payload, String file, String text) {
        Set<String> paths = new LinkedHashSet<>();
        String kind = null;
        for (AgentUpdate.Block block : payload.content()) {
            if (!block.type().equals("diff") || block.path().isBlank()) continue;
            paths.add(block.path());
            String change = AgentContent.changeKind(block);
            if (kind == null) kind = change;
            else if (!kind.equals(change)) kind = "update";
        }
        if (paths.isEmpty()) return new AgentToolFace(file.isBlank() ? verb("Edit", text) : "Edit " + file, "edit.png", "");
        String action = "add".equals(kind) ? "Create" : "delete".equals(kind) ? "Delete" : "Edit";
        String target = paths.size() == 1 ? leaf(paths.iterator().next()) : paths.size() + " Files";
        return new AgentToolFace(action + " " + target, action.equals("Delete") ? "delete.png" : "edit.png", "");
    }

    private static String commandTitle(String value) {
        String text = value.strip();
        int newline = text.indexOf('\n');
        if (newline < 0) return verb("Run", text);
        String first = text.substring(0, newline).strip();
        if (first.equals("@'") || first.equals("@\"")) {
            int end = text.indexOf("\n" + first.charAt(1) + "@");
            if (end < 0) return "Run PowerShell Script";
            String pipe = text.substring(end + 3).stripLeading();
            if (!pipe.startsWith("|")) return "Run PowerShell Script";
            String command = pipe.substring(1).stripLeading();
            int lineEnd = 0;
            while (lineEnd < command.length() && command.charAt(lineEnd) != '\n' && command.charAt(lineEnd) != '\r') lineEnd++;
            String interpreter = command.substring(0, lineEnd);
            return interpreter.isBlank() ? "Run PowerShell Script" : "Run Script With " + interpreter;
        }
        return verb("Run", first);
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
        return result.toString();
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
            return found;
        }
        return "";
    }

    private static String scalar(AgentUpdate.ObjectValue object, String name) {
        return object.fields().get(name) instanceof AgentUpdate.ScalarValue scalar && scalar.type().equals("string") ? scalar.value().strip() : "";
    }
}
