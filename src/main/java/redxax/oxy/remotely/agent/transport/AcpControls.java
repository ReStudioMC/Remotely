package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Set;

final class AcpControls {
    private AcpControls() { }

    static AgentControls.Identity identity(JsonObject response) {
        JsonObject info = AgentMcpEndpoint.object(response, "agentInfo", false);
        return new AgentControls.Identity(text(info, "name", 256), text(info, "title", 256), text(info, "version", 128));
    }

    static List<AgentControls.AuthMethod> authMethods(JsonObject response, boolean terminal) {
        List<AgentControls.AuthMethod> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonElement value : array(response, "authMethods", 32)) {
            JsonObject item = object(value);
            String id = required(item, "id", 256);
            if (!ids.add(id)) throw new IllegalArgumentException("Agent Authentication Methods Have Duplicate IDs");
            String type = text(item, "type", 64);
            if (type.isEmpty()) type = "agent";
            boolean available = "agent".equals(type) || "terminal".equals(type) && terminal;
            String detail = available ? "The Agent Owns Sign In. No Provider Credentials Are Copied Into Remotely"
                    : "terminal".equals(type) ? "This Connection Has No Interactive Login Terminal. Sign In With The Agent Outside Remotely And Reconnect"
                    : "This Authentication Method Type Is Not Supported";
            List<String> arguments = new ArrayList<>();
            Map<String, String> environment = new LinkedHashMap<>();
            if ("terminal".equals(type)) {
                for (JsonElement argument : array(item, "args", 64)) {
                    if (!(argument instanceof JsonPrimitive primitive) || !primitive.isString() || primitive.getAsString().length() > 8192
                            || primitive.getAsString().indexOf('\0') >= 0) throw new IllegalArgumentException("Terminal Login Argument Is Invalid");
                    arguments.add(primitive.getAsString());
                }
                JsonObject env = AgentMcpEndpoint.object(item, "env", false);
                if (env.size() > 64) throw new IllegalArgumentException("Terminal Login Environment Exceeds Its Limit");
                for (String name : env.keySet()) {
                    if (name.isBlank() || name.length() > 256 || name.indexOf('=') >= 0 || name.indexOf('\0') >= 0) throw new IllegalArgumentException("Terminal Login Environment Name Is Invalid");
                    environment.put(name, text(env, name, 8192));
                }
                if (available) detail = "Review The Exact Login Arguments And Environment. The Configured Agent Runs In A Contained Interactive Terminal";
            }
            result.add(new AgentControls.AuthMethod(id, required(item, "name", 1024), text(item, "description", 4096), type, available, detail, arguments, environment));
        }
        return List.copyOf(result);
    }

    static List<AgentControls.Config> configs(JsonObject response) {
        List<AgentControls.Config> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonElement value : array(response, "configOptions", 64)) {
            JsonObject item = object(value);
            String id = required(item, "id", 256);
            if (!ids.add(id)) throw new IllegalArgumentException("Agent Configuration Options Have Duplicate IDs");
            String type = required(item, "type", 64);
            boolean supported = "select".equals(type) || "boolean".equals(type);
            List<AgentControls.Choice> options = "select".equals(type) ? choices(array(item, "options", 256), "", 0) : List.of();
            String selected = "select".equals(type) ? required(item, "currentValue", 256) : "";
            if ("select".equals(type) && options.stream().noneMatch(option -> option.id().equals(selected))) {
                throw new IllegalArgumentException("Agent Configuration Value Is Not Advertised");
            }
            boolean current = false;
            if ("boolean".equals(type)) {
                JsonElement raw = item.get("currentValue");
                if (!(raw instanceof JsonPrimitive primitive) || !primitive.isBoolean()) throw new IllegalArgumentException("Agent Boolean Configuration Is Invalid");
                current = primitive.getAsBoolean();
            }
            result.add(new AgentControls.Config(id, required(item, "name", 1024), text(item, "description", 4096),
                    text(item, "category", 128), type, selected, current, options, supported,
                    supported ? "" : "This Agent Configuration Type Is Not Supported"));
        }
        return List.copyOf(result);
    }

    static AgentControls.Selector selector(List<AgentControls.Config> configs, String category, JsonObject response) {
        for (AgentControls.Config config : configs) {
            if (category.equals(config.category())) return new AgentControls.Selector(config.currentValue(), config.options(),
                    config.available() && "select".equals(config.type()), config.detail());
        }
        if ("mode".equals(category) && configs.isEmpty() && response.has("modes") && !response.get("modes").isJsonNull()) {
            JsonObject modes = AgentMcpEndpoint.object(response, "modes", true);
            List<AgentControls.Choice> options = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (JsonElement value : array(modes, "availableModes", 128)) {
                JsonObject mode = object(value);
                String id = required(mode, "id", 256);
                if (!ids.add(id)) throw new IllegalArgumentException("Agent Modes Have Duplicate IDs");
                options.add(new AgentControls.Choice(id, required(mode, "name", 1024), text(mode, "description", 4096), ""));
            }
            String selected = required(modes, "currentModeId", 256);
            if (options.stream().noneMatch(option -> option.id().equals(selected))) throw new IllegalArgumentException("Agent Current Mode Is Not Advertised");
            return new AgentControls.Selector(selected, options, true, "Legacy ACP Session Modes");
        }
        return AgentControls.Selector.unavailable("model".equals(category)
                ? "The Agent Has Not Advertised A Model Config Option. Legacy Model Extensions Are Unsupported"
                : "The Agent Has Not Advertised A Mode Config Option Or Session Modes");
    }

    static List<AgentControls.Command> commands(JsonObject response) {
        List<AgentControls.Command> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JsonElement value : array(response, "availableCommands", 128)) {
            JsonObject command = object(value);
            String name = required(command, "name", 256);
            if (!names.add(name)) throw new IllegalArgumentException("Agent Commands Have Duplicate Names");
            JsonObject input = AgentMcpEndpoint.object(command, "input", false);
            result.add(new AgentControls.Command(name, text(command, "description", 4096), text(input, "hint", 4096)));
        }
        return List.copyOf(result);
    }

    static List<AgentControls.Option> permissionOptions(JsonObject params) {
        List<AgentControls.Option> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonElement value : array(params, "options", 32)) {
            JsonObject option = object(value);
            String id = required(option, "optionId", 256);
            String kind = required(option, "kind", 64);
            if (!ids.add(id) || !List.of("allow_once", "allow_always", "reject_once", "reject_always").contains(kind)) {
                throw new IllegalArgumentException("Agent Permission Option Is Invalid");
            }
            result.add(new AgentControls.Option(id, required(option, "name", 1024), kind));
        }
        if (result.isEmpty()) throw new IllegalArgumentException("Agent Permission Request Has No Options");
        return List.copyOf(result);
    }

    static String text(JsonObject object, String name, int limit) {
        JsonElement raw = object.get(name);
        if (raw == null || raw.isJsonNull()) return "";
        if (!(raw instanceof JsonPrimitive primitive) || !primitive.isString()) throw new IllegalArgumentException("Agent Field Is Not Text");
        String result = primitive.getAsString();
        if (result.length() > limit || result.indexOf('\0') >= 0) throw new IllegalArgumentException("Agent Field Exceeds Its Limit");
        return result;
    }

    static String required(JsonObject object, String name, int limit) {
        String value = text(object, name, limit);
        if (value.isBlank()) throw new IllegalArgumentException("Agent Required Field Is Empty");
        return value;
    }

    static JsonArray array(JsonObject object, String name, int limit) {
        JsonElement value = object.get(name);
        if (value == null || value.isJsonNull()) return new JsonArray();
        if (!value.isJsonArray() || value.getAsJsonArray().size() > limit) throw new IllegalArgumentException("Agent List Exceeds Its Limit");
        return value.getAsJsonArray();
    }

    private static JsonObject object(JsonElement value) {
        if (!value.isJsonObject()) throw new IllegalArgumentException("Agent List Entry Is Invalid");
        return value.getAsJsonObject();
    }

    private static List<AgentControls.Choice> choices(JsonArray values, String group, int depth) {
        if (depth > 1) throw new IllegalArgumentException("Agent Option Groups Are Nested");
        List<AgentControls.Choice> result = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonElement value : values) {
            JsonObject item = object(value);
            if (item.has("options")) {
                String name = required(item, "name", 1024);
                result.addAll(choices(array(item, "options", 256), name, depth + 1));
            } else result.add(new AgentControls.Choice(required(item, "value", 256), required(item, "name", 1024), text(item, "description", 4096), group));
            if (result.size() > 256) throw new IllegalArgumentException("Agent Options Exceed Their Limit");
        }
        for (AgentControls.Choice choice : result) if (!ids.add(choice.id())) throw new IllegalArgumentException("Agent Options Have Duplicate IDs");
        return List.copyOf(result);
    }
}
