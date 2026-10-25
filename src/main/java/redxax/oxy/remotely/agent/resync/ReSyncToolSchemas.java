package redxax.oxy.remotely.agent.resync;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import restudio.rebase.agent.AgentSchema;

import java.util.Set;

final class ReSyncToolSchemas {
    private ReSyncToolSchemas() {
    }

    static AgentSchema input(String tool) {
        JsonObject properties = new JsonObject();
        if (tool.equals("CATALOG")) {
            properties.add("query", text(0, 512));
            properties.add("after", text(0, 257));
            properties.add("limit", integer(1, 30));
            return new AgentSchema(object(properties));
        }
        if (tool.equals("DEFINITION")) {
            properties.add("definition", text(3, 257));
            return new AgentSchema(object(properties, "definition"));
        }
        if (tool.equals("TEMPLATE")) {
            properties.add("resourceKey", resourceKey());
            return new AgentSchema(object(properties, "resourceKey"));
        }
        if (tool.equals("EDIT")) {
            properties.add("resourceKey", resourceKey());
            properties.add("expectedRevision", revision());
            properties.add("document", described(text(2, 32768), "Exact document returned by Create ReSync Draft or a previous Edit ReSync Draft. Omit to start from the current saved resource."));
            JsonArray choices = new JsonArray();
            JsonObject add = new JsonObject();
            add.add("op", constant("addNode"));
            JsonObject ref = described(text(1, 64), "A short unique alias for this node. Later operations in this request can use it instead of its generated UUID.");
            add.add("ref", ref);
            add.add("definition", described(text(3, 257), "Exact acknowledged definition from Find ReSync Nodes."));
            add.add("x", number(-1000000, 1000000));
            add.add("y", number(-1000000, 1000000));
            add.add("valuesJson", described(text(2, 8192), "JSON object mapping exact input pin IDs to ordinary JSON values. Types and defaults come from the catalog. Example: {\"message\":\"Hello\"}."));
            choices.add(object(add, "op", "ref", "definition"));
            JsonObject set = new JsonObject();
            set.add("op", constant("setInput"));
            set.add("node", text(1, 64));
            set.add("pin", text(1, 128));
            set.add("valueJson", described(text(1, 8192), "One ordinary JSON value for this input, for example 5, true or \"Hello\". Do not supply a typed-value wrapper."));
            choices.add(object(set, "op", "node", "pin", "valueJson"));
            JsonObject connect = new JsonObject();
            connect.add("op", constant("connect"));
            connect.add("source", endpoint());
            connect.add("target", endpoint());
            choices.add(object(connect, "op", "source", "target"));
            JsonObject remove = new JsonObject();
            remove.add("op", constant("removeNode"));
            remove.add("node", text(1, 64));
            choices.add(object(remove, "op", "node"));
            JsonObject disconnect = new JsonObject();
            disconnect.add("op", constant("disconnect"));
            disconnect.add("connectionId", text(36, 36));
            choices.add(object(disconnect, "op", "connectionId"));
            JsonObject operation = new JsonObject();
            operation.add("oneOf", choices);
            JsonObject operations = array(operation, 32);
            operations.addProperty("minItems", 1);
            properties.add("operations", operations);
            return new AgentSchema(object(properties, "resourceKey", "expectedRevision", "operations"));
        }
        if (tool.equals("STATUS")) {
            properties.add("resourceKey", resourceKey());
            properties.add("mutationId", text(36, 36));
            return new AgentSchema(object(properties, "resourceKey", "mutationId"));
        }
        if (tool.equals("VALIDATE")) {
            properties.add("planId", text(64, 64));
            return new AgentSchema(object(properties, "planId"));
        }
        if (tool.equals("PLAN") || tool.equals("APPLY")) {
            properties.add("resourceKey", resourceKey());
            JsonObject operation = text(4, 6);
            JsonArray operations = new JsonArray(); operations.add("create"); operations.add("save");
            operation.add("enum", operations);
            properties.add("operation", operation);
            JsonObject activation = text(6, 8);
            JsonArray activations = new JsonArray(); activations.add("active"); activations.add("inactive");
            activation.add("enum", activations);
            properties.add("activationState", activation);
            properties.add("displayName", described(text(0, 256), "For create, a nonempty display name. For save, an empty string. Apply must match the validated plan exactly."));
            properties.add("path", described(text(0, 1024), "For create, a nonempty canonical relative asset path ending with the exact resource ID and .json. Use createPath from graph.template, or a path beneath its defaultFolder. For save, an empty string. Apply must match the validated plan exactly."));
            if (tool.equals("PLAN")) {
                properties.add("document", text(2, 32768));
                properties.add("expectedRevision", revision());
                properties.add("mutationId", text(36, 36));
                return new AgentSchema(object(properties, "resourceKey", "operation", "activationState", "displayName", "path", "document", "expectedRevision"));
            }
            properties.add("planId", text(64, 64));
            properties.add("payloadHash", text(64, 64));
            return new AgentSchema(object(properties, "resourceKey", "operation", "activationState", "displayName", "path", "planId", "payloadHash"));
        }
        if (tool.equals("SEARCH")) {
            properties.add("query", text(0, 512));
            JsonObject type = text(1, 128);
            JsonArray types = new JsonArray();
            for (String value : new String[]{"flow", "function", "command"}) types.add(value);
            type.add("enum", types);
            properties.add("type", type);
            properties.add("after", text(0, 386));
            properties.add("viewRevision", text(64, 64));
            properties.add("limit", integer(1, 50));
            return new AgentSchema(object(properties));
        }
        properties.add("resourceKey", resourceKey());
        return switch (tool) {
            case "READ" -> {
                properties.add("maxChars", integer(128, 32768));
                yield new AgentSchema(object(properties, "resourceKey"));
            }
            case "SCHEMA" -> {
                properties.add("nodeId", text(1, 128));
                properties.add("maxChars", integer(128, 32768));
                yield new AgentSchema(object(properties, "resourceKey", "nodeId"));
            }
            case "REFERENCES" -> {
                properties.add("offset", integer(0, 4096));
                properties.add("limit", integer(1, 50));
                yield new AgentSchema(object(properties, "resourceKey"));
            }
            case "DIAGNOSTICS" -> new AgentSchema(object(properties, "resourceKey"));
            default -> throw new IllegalArgumentException("Unknown ReSync tool");
        };
    }

    static AgentSchema output(String tool) {
        if (Set.of("CATALOG", "DEFINITION", "TEMPLATE", "EDIT", "PLAN", "VALIDATE", "APPLY", "STATUS", "DIAGNOSTICS").contains(tool)) {
            JsonObject properties = stamp();
            if (tool.equals("CATALOG") || tool.equals("DEFINITION")) {
                JsonObject row = new JsonObject();
                row.add("definition", text(3, 257));
                row.add("revision", revision());
                if (tool.equals("DEFINITION")) row.add("descriptor", text(1, 32768));
                else { row.add("name", text(0, 512)); row.add("description", text(0, 8192)); }
                properties.add("definitions", array(object(row, row.keySet().toArray(String[]::new)), 30));
                properties.add("complete", bool());
                properties.add("next", text(0, 257));
            } else if (tool.equals("TEMPLATE") || tool.equals("EDIT")) {
                properties.add("resourceKey", resourceKey());
                properties.add("authoringChecksum", text(64, 64));
                properties.add("document", text(2, 32768));
                properties.add("format", text(1, 32));
                properties.add("next", text(1, 512));
                if (tool.equals("EDIT")) {
                    properties.add("expectedRevision", revision());
                    JsonObject node = new JsonObject();
                    node.add("ref", text(1, 64));
                    node.add("nodeId", text(36, 36));
                    node.add("definition", text(3, 257));
                    properties.add("addedNodes", array(object(node, "ref", "nodeId", "definition"), 32));
                }
            } else if (tool.equals("PLAN")) {
                properties.add("planId", text(64, 64));
                properties.add("resourceKey", resourceKey());
                properties.add("operation", text(4, 6));
                properties.add("expectedRevision", revision());
                properties.add("mutationId", text(36, 36));
                properties.add("payloadHash", text(64, 64));
                properties.add("activationState", text(6, 8));
                properties.add("displayName", text(0, 256));
                properties.add("path", text(0, 1024));
                properties.add("validated", bool());
                properties.add("next", text(1, 512));
            } else if (tool.equals("APPLY")) {
                properties.add("planId", text(64, 64));
                properties.add("resourceKey", resourceKey());
                properties.add("mutationId", text(36, 36));
                properties.add("revision", revision());
                properties.add("payloadHash", text(0, 64));
                properties.add("status", text(1, 64));
                properties.add("durable", bool());
            } else {
                properties = new JsonObject();
                properties.add("resource", text(5, 1024));
                properties.add("mutationId", text(36, 36));
                properties.add("authorityEpoch", revision());
                properties.add("revision", revision());
                properties.add("payloadHash", text(0, 64));
                properties.add("status", text(1, 64));
                if (tool.equals("STATUS")) {
                    properties.add("settled", bool());
                    properties.add("deleted", bool());
                    properties.add("reason", text(0, 512));
                    return new AgentSchema(object(properties, "resource", "mutationId", "authorityEpoch", "status", "settled", "reason"));
                }
                properties.add("valid", bool());
                JsonObject diagnostic = new JsonObject();
                diagnostic.add("code", text(1, 256)); diagnostic.add("message", text(0, 512));
                properties.add("diagnostics", array(object(diagnostic, "code", "message"), 50));
                if (tool.equals("VALIDATE")) properties.add("planId", text(64, 64));
            }
            return new AgentSchema(object(properties, properties.keySet().toArray(String[]::new)));
        }
        JsonObject properties = tool.equals("SEARCH") ? stamp() : resource();
        switch (tool) {
            case "SEARCH" -> {
                properties.add("scope", constant("Authoritative Graph Resources"));
                properties.add("viewRevision", text(64, 64));
                JsonObject complete = new JsonObject();
                complete.addProperty("const", true);
                properties.add("serverComplete", complete);
                properties.add("viewComplete", bool());
                properties.add("next", text(0, 386));
                properties.add("resources", array(object(resource(), resource().keySet().toArray(String[]::new)), 50));
            }
            case "READ" -> {
                properties.add("scope", constant("Authoritative Graph Resources"));
                properties.add("payload", text(0, 32768));
                properties.add("format", text(1, 64));
                properties.add("payloadKind", text(0, 64));
            }
            case "SCHEMA" -> {
                properties.add("scope", constant("Selected Node Definition"));
                properties.add("nodeId", text(1, 128));
                properties.add("definition", text(3, 257));
                properties.add("definitionRevision", revision());
                properties.add("state", text(1, 64));
                properties.add("descriptor", text(1, 32768));
            }
            case "REFERENCES" -> {
                properties.add("scope", constant("Declared Function Bindings"));
                properties.add("direction", constant("outbound"));
                properties.add("complete", bool());
                properties.add("nextOffset", integer(0, 4096));
                JsonObject reference = new JsonObject();
                reference.add("serverId", text(1, 128));
                reference.add("resourceKey", resourceKey());
                reference.add("revision", revision());
                properties.add("references", array(object(reference, "serverId", "resourceKey", "revision"), 50));
            }
            case "DIAGNOSTICS" -> {
                properties.add("scope", constant("Revision Bound Diagnostics"));
                properties.add("diagnostics", array(text(1, 2048), 50));
            }
            default -> throw new IllegalArgumentException("Unknown ReSync tool");
        }
        return new AgentSchema(object(properties, properties.keySet().toArray(String[]::new)));
    }

    private static JsonObject resourceKey() {
        JsonObject schema = text(5, 386);
        JsonArray examples = new JsonArray();
        examples.add("restudio.resync/flow/00000000-0000-0000-0000-000000000000");
        schema.add("examples", examples);
        schema.addProperty("pattern", "^[^/]+/[^/]+/[^/]+$");
        schema.addProperty("description", "Canonical owner/type/id From Find ReSync Resources Or The Current Screen Facts. For Graphs Use restudio.resync/flow/<id>, restudio.resync/function/<id> Or restudio.resync/command/<id>");
        return schema;
    }

    private static JsonObject resource() {
        JsonObject properties = stamp();
        properties.add("resourceKey", resourceKey());
        properties.add("revision", revision());
        properties.add("mutationId", text(36, 36));
        properties.add("payloadHash", text(64, 64));
        properties.add("deleted", bool());
        return properties;
    }

    private static JsonObject stamp() {
        JsonObject properties = new JsonObject();
        properties.add("serverId", text(1, 128));
        properties.add("connectionGeneration", text(1, 512));
        properties.add("transportGeneration", text(1, 20));
        properties.add("authorityEpoch", revision());
        properties.add("catalogKey", text(1, 512));
        properties.add("catalogRevision", revision());
        return properties;
    }

    private static JsonObject object(JsonObject properties, String... required) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "object");
        result.add("properties", properties);
        JsonArray names = new JsonArray();
        for (String name : required) names.add(name);
        result.add("required", names);
        result.addProperty("additionalProperties", false);
        return result;
    }

    private static JsonObject array(JsonObject items, int maximum) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "array");
        result.add("items", items);
        result.addProperty("maxItems", maximum);
        return result;
    }

    private static JsonObject revision() {
        JsonObject result = text(1, 19);
        result.addProperty("pattern", "^(0|[1-9][0-9]{0,18})$");
        return result;
    }

    private static JsonObject text(int minimum, int maximum) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "string");
        result.addProperty("minLength", minimum);
        result.addProperty("maxLength", maximum);
        return result;
    }

    private static JsonObject integer(int minimum, int maximum) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "integer");
        result.addProperty("minimum", minimum);
        result.addProperty("maximum", maximum);
        return result;
    }

    private static JsonObject bool() {
        JsonObject result = new JsonObject();
        result.addProperty("type", "boolean");
        return result;
    }

    private static JsonObject described(JsonObject schema, String description) {
        schema.addProperty("description", description);
        return schema;
    }

    private static JsonObject number(int min, int max) {
        JsonObject result = new JsonObject();
        result.addProperty("type", "number");
        result.addProperty("minimum", min);
        result.addProperty("maximum", max);
        return result;
    }

    private static JsonObject endpoint() {
        JsonObject properties = new JsonObject();
        properties.add("node", described(text(1, 64), "Existing node UUID or an addNode ref from this request."));
        properties.add("pin", described(text(1, 128), "Exact output pin for source or input pin for target from its acknowledged definition."));
        properties.add("elementId", text(36, 36));
        properties.add("branchId", text(1, 128));
        return object(properties, "node", "pin");
    }

    private static JsonObject constant(String value) {
        JsonObject result = new JsonObject();
        result.addProperty("const", value);
        return result;
    }
}
