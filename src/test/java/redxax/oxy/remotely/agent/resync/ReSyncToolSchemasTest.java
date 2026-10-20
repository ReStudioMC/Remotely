package redxax.oxy.remotely.agent.resync;

import com.google.gson.JsonObject;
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
