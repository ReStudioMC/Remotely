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
        if (tool.equals("MUTATE")) {
            properties.add("resourceKey", resourceKey());
            JsonObject action = text(4, 9);
            JsonArray actions = new JsonArray();
            for (String value : List.of("delete", "duplicate", "rename", "move", "activate")) actions.add(value);
            action.add("enum", actions);
            properties.add("action", action);
            properties.add("targetKey", described(resourceKey(), "For duplicate, the new resource key of the same type and server. Recover the duplicate receipt using this target key."));
            properties.add("displayName", described(text(1, 256), "Required for rename and duplicate."));
            properties.add("path", described(text(1, 1024), "Required for move and duplicate. Use the canonical relative resource path ending in the resource ID and .json."));
            JsonObject state = text(6, 8);
            JsonArray states = new JsonArray(); states.add("active"); states.add("inactive");
            state.add("enum", states);
            properties.add("activationState", state);
            JsonArray choices = new JsonArray();
            for (String value : List.of("delete", "duplicate", "rename", "move", "activate")) {
                JsonObject fields = new JsonObject();
                fields.add("resourceKey", resourceKey());
                fields.add("action", constant(value));
                List<String> inputs = switch (value) {
                    case "duplicate" -> List.of("targetKey", "displayName", "path");
                    case "rename" -> List.of("displayName");
                    case "move" -> List.of("path");
                    case "activate" -> List.of("activationState");
                    default -> List.of();
                };
                for (String name : inputs) fields.add(name, properties.get(name));
                choices.add(object(fields, fields.keySet().toArray(String[]::new)));
            }
            JsonObject schema = object(properties, "resourceKey", "action");
            schema.add("oneOf", choices);
            return new AgentSchema(schema);
        }
        if (tool.equals("CATALOG")) {
            properties.add("query", text(0, 512));
            properties.add("after", text(0, 257));
            properties.add("limit", integer(1, 30));
            return new AgentSchema(object(properties));
        }
        if (tool.equals("DEFINITION")) {
            properties.add("definition", text(3, 257));
            nodeRead(properties);
            return new AgentSchema(object(properties, "definition"));
        }
        if (tool.equals("TEMPLATE")) {
            properties.add("resourceKey", resourceKey());
            properties.add("includeDocument", described(bool(), "Include the draft body for inspection when needed."));
            return new AgentSchema(object(properties, "resourceKey"));
        }
        if (tool.equals("EDIT")) {
            properties.add("resourceKey", resourceKey());
            properties.add("expectedRevision", revision());
            properties.add("document", document());
            properties.add("draftId", draftId());
            properties.add("includeDocument", described(bool(), "Include the edited body for inspection when needed."));
            JsonArray choices = new JsonArray();
            JsonObject add = new JsonObject();
            add.add("op", constant("addNode"));
            JsonObject ref = described(text(1, 64), "A short unique alias for this node. Later operations in this request can use it instead of its generated UUID.");
            add.add("ref", ref);
            add.add("definition", described(text(3, 257), "Exact acknowledged definition from Find ReSync Nodes."));
            add.add("x", number(-1000000, 1000000));
            add.add("y", number(-1000000, 1000000));
            JsonObject values = new JsonObject();
            values.addProperty("type", "object");
            add.add("values", described(values, "Map exact input pin IDs to JSON values."));
            add.add("valuesJson", text(2, 8192));
            choices.add(object(add, "op", "ref", "definition"));
            JsonObject set = new JsonObject();
            set.add("op", constant("setInput"));
            set.add("node", text(1, 64));
            set.add("pin", text(1, 128));
            set.add("value", described(new JsonObject(), "A JSON value for this pin."));
            set.add("valueJson", text(1, 8192));
            JsonObject setInput = object(set, "op", "node", "pin");
            JsonArray encodings = new JsonArray();
            for (String field : List.of("value", "valueJson")) {
                JsonObject encoding = new JsonObject();
                JsonArray required = new JsonArray();
                required.add(field);
                encoding.add("required", required);
                encodings.add(encoding);
            }
            setInput.add("oneOf", encodings);
            choices.add(setInput);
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
                parameter.add("default", described(new JsonObject(), "A JSON default. Omit to keep the existing default."));
                parameter.add("defaultJson", text(1, 8192));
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
            properties.add("path", described(text(0, 1024), "Optional create path beneath the default folder. Omit to use the canonical path."));
            if (tool.equals("PLAN")) {
                properties.add("document", document());
                properties.add("draftId", draftId());
                JsonObject change = new JsonObject();
                change.add("path", described(text(2, 512), "Exact JSON pointer into a resource document. Array entries use zero-based indexes."));
                change.add("value", new JsonObject());
                JsonObject set = change.deepCopy();
                set.add("op", constant("set"));
                change.remove("value");
                change.add("op", constant("remove"));
                JsonArray choices = new JsonArray();
                choices.add(object(set, "op", "path", "value"));
                choices.add(object(change, "op", "path"));
                JsonObject item = new JsonObject();
                item.add("oneOf", choices);
                properties.add("changes", described(array(item, 32), "For typed resource documents, change only these fields on the saved resource or supplied draft."));
                properties.add("expectedRevision", revision());
                properties.add("mutationId", text(36, 36));
                properties.add("validate", described(bool(), "Set true to validate this exact plan with the server before returning. Valid plans can be applied immediately without a separate validate call."));
                return new AgentSchema(object(properties, "resourceKey", "operation", "activationState", "expectedRevision"));
            }
            properties.add("planId", text(64, 64));
            properties.add("payloadHash", text(64, 64));
            return new AgentSchema(object(properties, "planId"));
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
                properties.add("includePayload", described(bool(), "Set false to read only revision and resource state."));
                properties.add("draftId", draftId());
                yield new AgentSchema(object(properties, "resourceKey"));
            }
            case "SCHEMA" -> {
                properties.add("nodeId", described(text(1, 128), "For a graph, select a node from resource.read. Omit for a GUI or another resource document to read its server authoring contract."));
                nodeRead(properties);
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
        if (tool.equals("TEMPLATE") || tool.equals("EDIT")) {
            JsonObject fields = new JsonObject();
            fields.add("draftId", draftId());
            fields.add("document", new JsonObject());
            fields.add("encoding", constant("json-text"));
            if (tool.equals("TEMPLATE")) {
                fields.add("format", text(1, 32));
                fields.add("expectedRevision", revision());
                fields.add("defaultFolder", text(0, 1024));
                fields.add("createPath", text(0, 4096));
                return new AgentSchema(object(fields, "draftId", "format", "expectedRevision", "defaultFolder", "createPath"));
            }
            JsonObject node = new JsonObject();
            node.add("ref", text(1, 64));
            node.add("nodeId", text(36, 36));
            fields.add("addedNodes", array(object(node, "ref", "nodeId"), 32));
            JsonObject parameter = new JsonObject();
            parameter.add("parameterId", text(36, 36));
            parameter.add("name", text(1, 128));
            parameter.add("direction", text(5, 6));
            parameter.add("typeJson", text(2, 8192));
            parameter.add("nodeId", text(36, 36));
            parameter.add("pin", text(1, 128));
            fields.add("parameters", array(object(parameter, "parameterId", "name", "direction", "typeJson", "nodeId", "pin"), 256));
            return new AgentSchema(object(fields, "draftId"));
        }
        if (tool.equals("MUTATE") || tool.equals("APPLY")) {
            JsonObject properties = new JsonObject();
            properties.add("revision", revision());
            if (tool.equals("APPLY")) properties.add("recovered", bool());
            return new AgentSchema(object(properties, "revision"));
        }
        if (tool.equals("PLAN") || tool.equals("VALIDATE") || tool.equals("DIAGNOSTICS")) {
            JsonObject properties = new JsonObject();
            properties.add("revision", revision());
            properties.add("diagnostics", diagnostics());
            properties.add("validation", authoringValidation());
            if (tool.equals("PLAN")) {
                properties.add("planId", text(64, 64));
                properties.add("mutationId", text(36, 36));
                properties.add("validated", bool());
                properties.add("validationStatus", text(1, 32));
                return new AgentSchema(object(properties, "planId", "validated"));
            }
            properties.add("valid", bool());
            properties.add("status", text(1, 64));
            return new AgentSchema(object(properties, "valid"));
        }
        if (tool.equals("STATUS")) {
            JsonObject properties = new JsonObject();
            properties.add("status", text(1, 64));
            properties.add("settled", bool());
            properties.add("revision", revision());
            properties.add("deleted", bool());
            properties.add("reason", text(0, 512));
            return new AgentSchema(object(properties, "status", "settled"));
        }
        if (tool.equals("CATALOG")) {
            JsonObject properties = new JsonObject();
            JsonObject row = new JsonObject();
            row.add("definition", text(3, 257));
            row.add("name", text(0, 512));
            properties.add("definitions", array(object(row, "definition", "name"), 30));
            properties.add("complete", bool());
            properties.add("next", text(0, 257));
            return new AgentSchema(object(properties, properties.keySet().toArray(String[]::new)));
        }
        if (tool.equals("DEFINITION")) {
            JsonObject properties = new JsonObject();
            properties.add("definition", text(3, 257));
            nodePage(properties);
            return new AgentSchema(object(properties, "definition", "name"));
        }
        JsonObject properties = new JsonObject();
        if (!tool.equals("SEARCH")) properties.add("revision", revision());
        switch (tool) {
            case "SEARCH" -> {
                properties.add("viewRevision", text(64, 64));
                properties.add("viewComplete", bool());
                properties.add("next", text(0, 386));
                JsonObject row = new JsonObject();
                row.add("resourceKey", resourceKey());
                row.add("revision", revision());
                row.add("deleted", bool());
                properties.add("resources", array(object(row, "resourceKey", "revision"), 50));
            }
            case "READ" -> {
                properties.add("deleted", bool());
                properties.add("payload", new JsonObject());
                properties.add("encoding", constant("json-text"));
                properties.add("format", text(1, 64));
                return new AgentSchema(object(properties, "revision", "format"));
            }
            case "SCHEMA" -> {
                properties.add("exists", bool());
                properties.add("nodeId", text(36, 36));
                properties.add("definition", text(3, 257));
                properties.add("definitionRevision", revision());
                nodePage(properties);
                return new AgentSchema(object(properties, "revision", "exists", "definition", "definitionRevision"));
            }
            case "REFERENCES" -> {
                properties.add("complete", bool());
                properties.add("nextOffset", integer(0, 4096));
                JsonObject reference = new JsonObject();
                reference.add("serverId", text(1, 128));
                reference.add("resourceKey", resourceKey());
                reference.add("revision", revision());
                properties.add("references", array(object(reference, "serverId", "resourceKey", "revision"), 50));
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

    private static void nodeRead(JsonObject properties) {
        schemaRead(properties);
        JsonObject view = text(4, 7);
        JsonArray views = new JsonArray();
        List.of("summary", "pins", "schema").forEach(views::add);
        view.add("enum", views);
        properties.add("view", described(view, "Node description and compact pins by default. Use pins for just pin IDs and types, or schema for detailed fields. A pointer implies schema except /pins, which returns compact pins."));
    }

    private static JsonObject draftId() {
        return described(text(36, 36), "Draft handle returned by a template or edit in this conversation.");
    }

    private static JsonObject document() {
        JsonObject value = new JsonObject();
        JsonArray variants = new JsonArray();
        variants.add(text(2, 32768));
        JsonObject json = new JsonObject();
        json.addProperty("type", "object");
        variants.add(json);
        value.add("oneOf", variants);
        return described(value, "Complete resource document. Prefer a draftId when already available.");
    }

    private static JsonObject diagnostics() {
        return diagnostics(512, 50);
    }

    private static JsonObject diagnostics(int messageLimit, int entryLimit) {
        JsonObject diagnostic = new JsonObject();
        diagnostic.add("code", text(1, 256));
        diagnostic.add("message", text(0, messageLimit));
        diagnostic.add("stage", text(0, 128));
        diagnostic.add("severity", text(1, 32));
        for (String field : List.of("remediation", "nodeId", "pinId", "sourceId", "value", "reason", "branchId", "elementId")) diagnostic.add(field, text(0, 512));
        JsonObject item = object(diagnostic, "message");
        JsonArray variants = new JsonArray();
        for (List<String> fields : List.of(List.of("code"), List.of("stage", "severity"))) {
            JsonObject variant = new JsonObject();
            JsonArray required = new JsonArray();
            fields.forEach(required::add);
            variant.add("required", required);
            variants.add(variant);
        }
        item.add("anyOf", variants);
        return array(item, entryLimit);
    }

    private static JsonObject authoringValidation() {
        JsonObject properties = new JsonObject();
        for (String field : List.of("valid", "structurallyValid", "evaluationSupported", "worldGenerationVerified")) properties.add(field, bool());
        properties.add("supportScope", text(0, 256));
        JsonObject elapsed = new JsonObject();
        elapsed.addProperty("type", "integer");
        elapsed.addProperty("minimum", 0);
        properties.add("elapsedMillis", elapsed);
        properties.add("diagnostics", diagnostics(2048, 100));
        properties.add("omittedDiagnostics", integer(0, Integer.MAX_VALUE));
        properties.add("resourceType", text(1, 128));
        properties.add("operation", text(1, 64));
        properties.add("reason", text(0, 512));
        return object(properties);
    }

    private static void schemaPage(JsonObject properties) {
        properties.add("descriptor", new JsonObject());
        properties.add("encoding", constant("json-text"));
        properties.add("pointer", text(0, 2048));
        properties.add("view", text(1, 32));
        properties.add("complete", bool());
        properties.add("nextOffset", integer(0, 65536));
        properties.add("total", integer(0, 65536));
    }

    private static void nodePage(JsonObject properties) {
        schemaPage(properties);
        properties.add("name", text(0, 512));
        properties.add("description", text(0, 8192));
        JsonObject pin = new JsonObject();
        pin.add("id", text(1, 128));
        pin.add("direction", text(1, 16));
        pin.add("type", new JsonObject());
        pin.add("name", text(1, 512));
        pin.add("requirement", text(1, 32));
        pin.add("repeatable", bool());
        properties.add("pins", array(object(pin, "id", "direction", "type"), 50));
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
