package redxax.oxy.remotely.agent.resync;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import restudio.rebase.agent.AgentSchema;

import java.util.Set;
import java.util.List;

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
            schemaRead(properties);
            return new AgentSchema(object(properties, "definition"));
        }
        if (tool.equals("TEMPLATE")) {
            properties.add("resourceKey", resourceKey());
            return new AgentSchema(object(properties, "resourceKey"));
        }
        if (tool.equals("EDIT")) {
            properties.add("resourceKey", resourceKey());
            properties.add("expectedRevision", revision());
            properties.add("document", described(text(2, 32768), "Complete document from a template, read or previous edit. For custom content, pass the entire resource-document containing graph and abilities. Omit to start from the current saved resource. The returned document stays in the same resource format for Plan, Validate and Apply."));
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
            for (String name : List.of("addParameter", "setParameter")) {
                JsonObject parameter = new JsonObject();
                parameter.add("op", constant(name));
                if (name.equals("addParameter")) {
                    JsonObject direction = text(5, 6);
                    JsonArray directions = new JsonArray(); directions.add("input"); directions.add("output");
                    direction.add("enum", directions);
                    parameter.add("direction", direction);
                } else parameter.add("parameterId", text(36, 36));
                parameter.add("name", described(text(1, 128), "Unique parameter name, such as player. Keep the existing name when changing only its type or default."));
                parameter.add("type", described(text(1, 512), "Acknowledged type from a node schema, such as player, string, builtin:player or list<string>."));
                parameter.add("required", bool());
                parameter.add("defaultJson", described(text(1, 8192), "An ordinary JSON default value. Omit to preserve an existing default. New parameters without a default are required unless required is false."));
                parameter.add("clearDefault", bool());
                choices.add(object(parameter, "op", name.equals("addParameter") ? "direction" : "parameterId", "name", "type"));
            }
            JsonObject parameter = new JsonObject();
            parameter.add("op", constant("removeParameter"));
            parameter.add("parameterId", text(36, 36));
            choices.add(object(parameter, "op", "parameterId"));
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
            properties.add("path", described(text(0, 1024), "For create, a canonical relative asset path beneath defaultFolder from a resource read or graph template, ending with the new resource ID and .json. For save, an empty string. Apply must match the validated plan exactly."));
            if (tool.equals("PLAN")) {
                properties.add("document", text(2, 32768));
                properties.add("expectedRevision", revision());
                properties.add("mutationId", text(36, 36));
                properties.add("validate", described(bool(), "Set true to validate this exact plan with the server before returning. Valid plans can be applied immediately without a separate validate call."));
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
            for (ReSyncResourceType value : ReSyncResourceType.values()) {
                if (value.enabled() && value != ReSyncResourceType.PROJECT_METADATA) types.add(value.typeId());
            }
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
                properties.add("nodeId", described(text(1, 128), "For a graph, select a node from resource.read. Omit for a GUI or another resource document to read its server authoring contract."));
                schemaRead(properties);
                yield new AgentSchema(object(properties, "resourceKey"));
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
                if (tool.equals("DEFINITION")) schemaPage(row);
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
                if (tool.equals("TEMPLATE")) {
                    properties.add("expectedRevision", revision());
                    properties.add("defaultFolder", text(0, 1024));
                    properties.add("createPath", text(0, 4096));
                }
                if (tool.equals("EDIT")) {
                    properties.add("expectedRevision", revision());
                    JsonObject node = new JsonObject();
                    node.add("ref", text(1, 64));
                    node.add("nodeId", text(36, 36));
                    node.add("definition", text(3, 257));
                    properties.add("addedNodes", array(object(node, "ref", "nodeId", "definition"), 32));
                    JsonObject parameter = new JsonObject();
                    parameter.add("parameterId", text(36, 36));
                    parameter.add("name", text(1, 128));
                    parameter.add("direction", text(5, 6));
                    parameter.add("typeJson", text(2, 8192));
                    parameter.add("nodeId", text(36, 36));
                    parameter.add("pin", text(1, 128));
                    properties.add("parameters", array(object(parameter, "parameterId", "name", "direction", "typeJson", "nodeId", "pin"), 256));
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
                properties.add("validationStatus", text(1, 32));
                properties.add("diagnostics", diagnostics());
                properties.add("next", text(1, 512));
            } else if (tool.equals("APPLY")) {
                properties.add("planId", text(64, 64));
                properties.add("resourceKey", resourceKey());
                properties.add("mutationId", text(36, 36));
                properties.add("revision", revision());
                properties.add("payloadHash", text(0, 64));
                properties.add("status", text(1, 64));
                properties.add("durable", bool());
                properties.add("recovered", bool());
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
                properties.add("diagnostics", diagnostics());
                if (tool.equals("VALIDATE")) properties.add("planId", text(64, 64));
            }
            return new AgentSchema(object(properties, properties.keySet().toArray(String[]::new)));
        }
        JsonObject properties = tool.equals("SEARCH") ? stamp() : resource();
        switch (tool) {
            case "SEARCH" -> {
                properties.add("scope", constant("Authoritative Typed Resources"));
                properties.add("viewRevision", text(64, 64));
                JsonObject complete = new JsonObject();
                complete.addProperty("const", true);
                properties.add("serverComplete", complete);
                properties.add("viewComplete", bool());
                properties.add("next", text(0, 386));
                JsonObject row = summary();
                properties.add("resources", array(object(row, row.keySet().toArray(String[]::new)), 50));
            }
            case "READ" -> {
                properties.add("scope", constant("Authoritative Typed Resources"));
                properties.add("payload", text(0, 32768));
                properties.add("format", text(1, 64));
                properties.add("payloadKind", text(0, 64));
                properties.add("defaultFolder", text(0, 1024));
                properties.add("createPath", text(0, 4096));
            }
            case "SCHEMA" -> {
                properties.add("mutationId", text(0, 36));
                properties.add("exists", bool());
                properties.add("scope", text(1, 64));
                properties.add("nodeId", text(0, 128));
                properties.add("definition", text(3, 257));
                properties.add("definitionRevision", revision());
                properties.add("state", text(1, 64));
                schemaPage(properties);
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

    private static void schemaRead(JsonObject properties) {
        properties.add("pointer", described(text(0, 2048), "JSON pointer into the acknowledged schema. Use /pins to page pins, /pins/0 for one pin, or a pointer returned by a field-index view."));
        properties.add("offset", integer(0, 65536));
        properties.add("limit", integer(1, 50));
        properties.add("maxChars", integer(128, 32768));
    }

    private static JsonObject diagnostics() {
        JsonObject diagnostic = new JsonObject();
        diagnostic.add("code", text(1, 256));
        diagnostic.add("message", text(0, 512));
        for (String field : List.of("remediation", "nodeId", "pinId", "sourceId", "value", "reason", "branchId", "elementId")) diagnostic.add(field, text(0, 512));
        return array(object(diagnostic, "code", "message"), 50);
    }

    private static void schemaPage(JsonObject properties) {
        properties.add("descriptor", text(1, 32768));
        properties.add("pointer", text(0, 2048));
        properties.add("view", text(1, 32));
        properties.add("complete", bool());
        properties.add("nextOffset", integer(0, 65536));
        properties.add("total", integer(0, 65536));
    }

    private static JsonObject resourceKey() {
        JsonObject schema = text(5, 386);
        JsonArray examples = new JsonArray();
        examples.add("restudio.resync/flow/00000000-0000-0000-0000-000000000000");
        schema.add("examples", examples);
        schema.addProperty("pattern", "^[^/]+/[^/]+/[^/]+$");
        schema.addProperty("description", "Canonical owner/type/id from resource search or current screen facts. Preserve the exact registered type, such as restudio.resync/gui/<id> or restudio.resync/recipe_definition/<id>. Graphs use flow, function or command.");
        return schema;
    }

    private static JsonObject resource() {
        JsonObject properties = stamp();
        summary().entrySet().forEach(entry -> properties.add(entry.getKey(), entry.getValue()));
        return properties;
    }

    private static JsonObject summary() {
        JsonObject properties = new JsonObject();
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
