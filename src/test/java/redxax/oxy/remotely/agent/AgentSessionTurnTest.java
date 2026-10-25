package redxax.oxy.remotely.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import redxax.oxy.remotely.agent.transport.SessionMcpBridge;
import restudio.rebase.agent.AgentAuthority;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.server.AgentServerRegistry;
import restudio.rescreen.platform.Async;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentSessionTurnTest {
    @Test
    void promptSurvivesCatalogRefreshButRequiresOriginalOwnerAndAuthority() {
        AuthorityFence fence = new AuthorityFence();
        AuthorityFence connection = new AuthorityFence();
        AtomicReference<AgentAccess.Identity> identity = new AtomicReference<>(new AgentAccess.Identity("user", "grants", "policy", Set.of(), System.nanoTime() + 60_000_000_000L));
        AgentAccess access = new AgentAccess() {
            @Override public AuthorityFence fence() { return fence; }
            @Override public AuthorityFence connectionFence() { return connection; }
            @Override public Identity identity() { return identity.get(); }
            @Override public AgentAuthority.Decision authorize(AgentContext context, AgentCapability capability, AgentTarget target, AgentInvocation invocation) {
                return AgentAuthority.Decision.allow();
            }
        };
        Registry registry = new Registry();
        Transport transport = new Transport();
        AgentToggles toggles = AgentToggles.ready();
        AgentProfile profile = new AgentProfile("qa", "QA", "manual", toggles);
        AgentSession.Settings settings = new AgentSession.Settings("app", AgentContext.Runtime.DESKTOP, toggles, toggles, Set.of("server"), Map.of());
        try (AgentSession session = new AgentSession("session", profile, settings, new AgentTargets(registry), access, "definitions", List.of(), Runnable::run)) {
            long generation = session.connecting();
            assertTrue(session.connected(generation, transport, new AgentSession.Protocol("acp", true)));
            JsonObject malformed = new JsonObject();
            malformed.addProperty("includeTools", "true");
            JsonObject rejected = new SessionMcpBridge(session).call("capabilities.context", malformed, new JsonObject()).value().value();
            assertTrue(rejected.get("isError").getAsBoolean());
            assertTrue(rejected.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString().contains("INVALID"));
            Async<JsonObject> first = session.prompt("Save", "");
            assertFalse(first.isDone());
            assertTrue(transport.admissions.dispatch().current());
            AgentContext before = session.context();
            identity.set(new AgentAccess.Identity("user", "grants", "policy", Set.of(), identity.get().deadlineNanos() + 60_000_000_000L));
            AgentContext renewed = session.context();
            assertEquals(identity.get().deadlineNanos(), renewed.authority().deadlineNanos());
            assertNotEquals(before.authority().deadlineNanos(), renewed.authority().deadlineNanos());
            assertEquals(renewed, session.context());
            assertTrue(before.authority().current());
            assertTrue(transport.admissions.response().current());
            registry.snapshot = registry.snapshot("updated");
            assertFalse(transport.admissions.dispatch().current());
            assertTrue(transport.admissions.response().current());
            AgentContext refreshed = session.context();
            assertNotEquals(before.stamp().targetRevision(), refreshed.stamp().targetRevision());
            assertNotEquals(before.targets().getFirst().revision(), refreshed.targets().getFirst().revision());
            assertFalse(transport.admissions.dispatch().current());
            assertTrue(transport.admissions.response().current());
            session.update(generation, JsonParser.parseString("{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Model Response\"}}").getAsJsonObject());
            registry.loading = true;
            assertThrows(IllegalStateException.class, session::context);
            assertTrue(transport.admissions.response().current());
            session.update(generation, JsonParser.parseString("{\"sessionUpdate\":\"tool_call_update\",\"toolCallId\":\"save\",\"status\":\"completed\",\"rawOutput\":{\"receipt\":\"original\"}}").getAsJsonObject());
            JsonObject response = JsonParser.parseString("{\"stopReason\":\"end_turn\"}").getAsJsonObject();
            transport.pending.complete(response);
            assertEquals(response, first.value());
            assertEquals(AgentSession.TurnState.COMPLETED, session.snapshot().turn().state());
            assertTrue(session.history().stream().anyMatch(update -> update.text().equals("Model Response")));
            AgentUpdate receipt = session.history().stream().filter(update -> update.toolCallId().equals("save")).findFirst().orElseThrow();
            assertEquals("completed", receipt.status());
            assertEquals(new AgentUpdate.ObjectValue(Map.of("receipt", new AgentUpdate.ScalarValue("string", "original"))), receipt.payload().output());
            assertTrue(session.history().stream().anyMatch(update -> update.type().equals("prompt_result") && update.status().equals("end_turn")));
            registry.loading = false;
            Async<JsonObject> replaced = session.prompt("Next", "");
            assertFalse(replaced.isDone());
            AgentTransport.Admission original = transport.admissions.response();
            int rows = session.history().size();
            registry.owner.set(false);
            registry.owner = new AtomicBoolean(true);
            assertFalse(original.current());
            session.update(generation, JsonParser.parseString("{\"sessionUpdate\":\"agent_message_chunk\",\"content\":{\"type\":\"text\",\"text\":\"Replaced Response\"}}").getAsJsonObject());
            transport.pending.complete(response);
            assertInstanceOf(IllegalStateException.class, replaced.failure());
            assertThrows(IllegalStateException.class, replaced::value);
            assertEquals(AgentSession.TurnState.FAILED, session.snapshot().turn().state());
            assertEquals(rows, session.history().size());
            Async<JsonObject> revoked = session.prompt("Last", "");
            assertFalse(revoked.isDone());
            assertTrue(transport.admissions.response().current());
            rows = session.history().size();
            fence.begin();
            fence.end();
            assertFalse(transport.admissions.response().current());
            transport.pending.complete(response);
            assertInstanceOf(IllegalStateException.class, revoked.failure());
            assertThrows(IllegalStateException.class, revoked::value);
            assertEquals(AgentSession.TurnState.FAILED, session.snapshot().turn().state());
            assertEquals(rows, session.history().size());
        }
    }

    private static final class Registry implements AgentServerRegistry {
        private Snapshot snapshot = snapshot("initial");
        private AtomicBoolean owner = new AtomicBoolean(true);
        private boolean loading;
        private Snapshot snapshot(String revision) {
            return new Snapshot(revision, List.of(new Server("server", "Server", "local", "connection", revision, new Software("", "", "", "", ""))));
        }
        @Override public Snapshot snapshot() { return snapshot; }
        @Override public Admission admission() { return loading ? Admission.LOADING : Admission.READY; }
        @Override public Target resolve(String id) { return null; }
        @Override public AgentAuthority.TaskOwner taskOwner(String id) { return owner::get; }
        @Override public AgentAuthority.TaskOwner turnOwner(AgentTarget target) { return owner::get; }
    }

    private static final class Transport implements AgentTransport {
        private Async<JsonObject> pending;
        private PromptAdmission admissions;
        @Override public boolean available() { return true; }
        @Override public Async<Ready> connect() { throw new AssertionError("Use Session Connection Admission"); }
        @Override public Async<JsonObject> prompt(String text) { throw new AssertionError("Prompt Admission Is Required"); }
        @Override public Async<JsonObject> prompt(AgentPrompt prompt, PromptAdmission admissions, Runnable dispatched) {
            admissions.dispatch().admit();
            this.admissions = admissions;
            pending = Async.pending();
            dispatched.run();
            return pending;
        }
        @Override public void cancel() { }
        @Override public void close() { }
    }
}
