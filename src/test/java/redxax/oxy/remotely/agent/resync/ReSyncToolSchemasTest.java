package redxax.oxy.remotely.agent.resync;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentSchema;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.AuthorityFence;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReSyncToolSchemasTest {
    @Test
    void validationResponsesAcceptWorldGenEvidenceAndStagedDiagnostics() {
        JsonObject evidence = JsonParser.parseString("""
            {"valid":true,"structurallyValid":true,"evaluationSupported":true,"worldGenerationVerified":false,
             "supportScope":"Hybrid Pipeline Compilation","elapsedMillis":1,"omittedDiagnostics":0,
             "diagnostics":[{"stage":"project","severity":"info","message":"World generation has not been verified"}]}
            """).getAsJsonObject();
        JsonObject response = JsonParser.parseString("""
            {"status":"valid","valid":true}
            """).getAsJsonObject();
        response.add("diagnostics", evidence.get("diagnostics").deepCopy());
        response.add("validation", evidence);
        for (String tool : List.of("VALIDATE", "DIAGNOSTICS")) {
            JsonObject result = response.deepCopy();
            AgentSchema schema = ReSyncToolSchemas.output(tool);
            assertDoesNotThrow(() -> schema.validate(result));
            result.remove("validation");
            result.getAsJsonArray("diagnostics").get(0).getAsJsonObject().remove("severity");
            assertThrows(IllegalArgumentException.class, () -> schema.validate(result));
            result.getAsJsonArray("diagnostics").get(0).getAsJsonObject().addProperty("code", "RESOURCE.INVALID_PAYLOAD");
            assertDoesNotThrow(() -> schema.validate(result));
        }
        JsonObject plan = JsonParser.parseString("""
            {"mutationId":"00000000-0000-0000-0000-000000000001","validated":true,"validationStatus":"valid"}
            """).getAsJsonObject();
        plan.addProperty("planId", "a".repeat(64));
        plan.add("diagnostics", evidence.get("diagnostics").deepCopy());
        plan.add("validation", evidence);
        AgentSchema schema = ReSyncToolSchemas.output("PLAN");
        assertDoesNotThrow(() -> schema.validate(plan));
        plan.remove("validation");
        assertDoesNotThrow(() -> schema.validate(plan));
        JsonObject apply = new JsonObject();
        apply.add("planId", plan.get("planId"));
        assertDoesNotThrow(() -> ReSyncToolSchemas.input("APPLY").validate(apply));
        assertDoesNotThrow(() -> ReSyncToolSchemas.output("APPLY").validate(JsonParser.parseString("{\"revision\":\"4\"}")));
    }

    @Test
    void schemaResponsesAllowAnAbsentResourceWithoutAMutationOrPayloadHash() {
        AgentSchema schema = ReSyncToolSchemas.output("SCHEMA");
        for (String type : List.of("worldgen", "recipe_definition")) {
            JsonObject response = JsonParser.parseString("""
                {"revision":"0","exists":false,"definition":"restudio.resync/%s","definitionRevision":"1",
                 "descriptor":{},"pointer":"","view":"value","complete":true,"nextOffset":0,"total":1}
                """.formatted(type)).getAsJsonObject();
            assertDoesNotThrow(() -> schema.validate(response));
            response.addProperty("exists", true);
            response.addProperty("revision", "1");
            assertDoesNotThrow(() -> schema.validate(response));
        }
    }

    @Test
    void nodeDiscoveryAndFocusedInspectionHaveSeparateProjections() {
        AgentSchema search = ReSyncToolSchemas.output("CATALOG");
        JsonObject result = JsonParser.parseString("""
                {"definitions":[{"definition":"restudio.resync/player","name":"Player"}],"complete":true,"next":""}
                """).getAsJsonObject();
        assertDoesNotThrow(() -> search.validate(result));
        result.getAsJsonArray("definitions").get(0).getAsJsonObject().addProperty("description", "A player");
        assertThrows(IllegalArgumentException.class, () -> search.validate(result));
        AgentSchema inspect = ReSyncToolSchemas.output("DEFINITION");
        assertDoesNotThrow(() -> inspect.validate(JsonParser.parseString("""
                {"definition":"restudio.resync/player","name":"Player","description":"Select a player",
                 "pins":[{"id":"player","direction":"output","type":"player"}],"complete":true}
                """)));
        AgentSchema edit = ReSyncToolSchemas.input("EDIT");
        assertDoesNotThrow(() -> edit.validate(JsonParser.parseString("""
                {"resourceKey":"restudio.resync/flow/sample","expectedRevision":"1",
                 "operations":[{"op":"setInput","node":"existing","pin":"message","value":"Hello"}]}
                """)));
    }

    @Test
    void assistantToolsInitializeAndRequireDiscoverableResourceKeys() {
        try (ReSyncAgentTools tools = new ReSyncAgentTools(id -> null)) {
            assertDoesNotThrow(tools::contribution);
            AgentTarget target = new AgentTarget("server", "server", "connection", "workspace-revision");
            AuthorityFence fence = new AuthorityFence();
            AgentContext context = new AgentContext("user", "session",
                new AgentContext.Stamp("app", "protocol", "profile", "session", "toggles", "grants", "policy", "targets"),
                AgentContext.Runtime.DESKTOP, List.of(target), new AgentContext.PackScopes(Set.of(), Set.of(), Set.of(), Map.of()),
                Set.of(), fence.capture(fence.epoch(), System.nanoTime() + 60_000_000_000L));
            for (var handler : tools.contribution().handlers()) {
                String id = handler.capability().id();
                if (!Set.of("resync.resource.read", "resync.resource.schema", "resync.resource.references", "resync.resource.diagnostics").contains(id)) continue;
                JsonObject arguments = new JsonObject();
                arguments.addProperty("resourceKey", "restudio.resync/command/test");
                if (id.equals("resync.resource.schema")) arguments.addProperty("nodeId", "node");
                AgentInvocation initial = new AgentInvocation(id, target.id(), arguments, "", "");
                if (id.equals("resync.resource.diagnostics")) assertThrows(IllegalArgumentException.class, () -> handler.validate(context, target, initial));
                else assertDoesNotThrow(() -> handler.validate(context, target, initial));
                assertDoesNotThrow(() -> handler.validate(context, target, new AgentInvocation(id, target.id(), arguments, "", "7")));
                IllegalArgumentException invalid = assertThrows(IllegalArgumentException.class,
                    () -> handler.validate(context, target, new AgentInvocation(id, target.id(), arguments, "", target.revision())));
                assertTrue(invalid.getMessage().contains("Resource revision"));
            }
        }
        AgentSchema schema = ReSyncToolSchemas.input("READ");
        JsonObject input = new JsonObject();
        input.addProperty("resourceKey", "restudio.resync/flow/00000000-0000-0000-0000-000000000000");
        assertDoesNotThrow(() -> schema.validate(input));
        input.addProperty("resourceKey", "00000000-0000-0000-0000-000000000000");
        assertThrows(IllegalArgumentException.class, () -> schema.validate(input));
    }
}
