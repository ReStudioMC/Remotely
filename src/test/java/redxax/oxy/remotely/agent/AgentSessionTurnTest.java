package redxax.oxy.remotely.agent;

import restudio.rebase.agent.AgentSession;
import restudio.rebase.agent.AgentService;
import restudio.rebase.agent.JvmAgentService;
import restudio.rebase.agent.AgentPrompt;
import restudio.rebase.agent.AgentUpdate;
import restudio.rebase.agent.AgentToggles;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentAccess;
import restudio.rebase.agent.AgentTargets;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import restudio.rebase.agent.transport.AcpAgentTransport;
import restudio.rebase.agent.transport.AgentMcpEndpoint;
import restudio.rebase.agent.transport.AgentTransport;
import restudio.rebase.agent.transport.SessionMcpBridge;
import redxax.oxy.remotely.data.flow.ReSyncAccess;
import redxax.oxy.remotely.agent.resync.ReSyncAgentContributions;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import restudio.rebase.agent.AgentAuthority;
import restudio.rebase.agent.AgentAvailability;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentContribution;
import restudio.rebase.agent.AgentHandler;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentPack;
import restudio.rebase.agent.AgentResult;
import restudio.rebase.agent.AgentSchema;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.files.AgentFileRegistry;
import restudio.rebase.agent.server.AgentServerRegistry;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentSessionTurnTest {
    @Test
    void targetSelectionsStayResidentAcrossConversations() {
        Registry registry = new Registry();
        AgentTargets targets = new AgentTargets(registry);
        var server = new AgentTargets.SelectionScope(Set.of("server"));
        var missing = new AgentTargets.SelectionScope(Set.of("missing"));
        var first = targets.select(server);
        var second = targets.select(missing);
        assertSame(first, targets.select(server));
        assertSame(second, targets.select(missing));
        assertTrue(second.targets().isEmpty());
        registry.loading = true;
        assertThrows(IllegalStateException.class, () -> targets.select(server));
        registry.loading = false;
        assertSame(first, targets.select(server));
        registry.snapshot = registry.snapshot("updated");
        var refreshed = targets.select(server);
        assertNotEquals(first.revision(), refreshed.revision());
        assertEquals("updated", refreshed.targets().getFirst().revision());
        assertSame(second, targets.select(missing));
        assertSame(refreshed, targets.select(server));
    }

    @Test
    void relayAdmissionCompletesDuringSessionAuthorityRead() throws Exception {
        AuthorityFence fence = new AuthorityFence();
        AuthorityFence.Stamp authority = fence.capture(fence.epoch(), System.nanoTime() + Duration.ofMinutes(1).toNanos());
        Object session = new Object();
        CountDownLatch owned = new CountDownLatch(1);
        CountDownLatch checking = new CountDownLatch(1);
        CompletableFuture<Boolean> observed = new CompletableFuture<>();
        CompletableFuture<Boolean> admitted = new CompletableFuture<>();
        AgentTransport.Admission admission = new AgentTransport.Admission(authority, () -> {
            checking.countDown();
            synchronized (session) { return true; }
        });
        Thread.ofPlatform().daemon().start(() -> {
            synchronized (session) {
                owned.countDown();
                try {
                    if (!checking.await(2, TimeUnit.SECONDS)) throw new IllegalStateException("Relay Admission Did Not Start");
                    observed.complete(authority.current());
                } catch (Throwable failure) { observed.completeExceptionally(failure); }
            }
        });
        Thread.ofPlatform().daemon().start(() -> {
            try {
                if (!owned.await(2, TimeUnit.SECONDS)) throw new IllegalStateException("Session Read Did Not Start");
                admitted.complete(admission.current());
            } catch (Throwable failure) { admitted.completeExceptionally(failure); }
        });
        assertTrue(observed.get(3, TimeUnit.SECONDS));
        assertTrue(admitted.get(3, TimeUnit.SECONDS));
        assertFalse(new AgentTransport.Admission(authority, () -> {
            fence.begin();
            fence.end();
            return true;
        }).current());
    }

    @Test
    void longRunningTurnSurvivesTenMinutesAndContinuesAfterTransportLoss() {
        AuthorityFence fence = new AuthorityFence();
        AgentAccess access = new AgentAccess() {
            @Override public AuthorityFence fence() { return fence; }
            @Override public Identity identity() { return new Identity("user", "grants", "policy", Set.of(), System.nanoTime() + Duration.ofHours(1).toNanos()); }
            @Override public AgentAuthority.Decision authorize(AgentContext context, AgentCapability capability, AgentTarget target, AgentInvocation invocation) { return AgentAuthority.Decision.allow(); }
        };
        Timer timer = new Timer();
        Harness harness = new Harness();
        AgentFileRegistry files = new AgentFileRegistry() {
            @Override public List<Root> roots(String targetId) { return List.of(); }
            @Override public Root resolve(String targetId, String rootId) { return null; }
        };
        ReSyncAccess resync = new ReSyncAccess() {
            @Override public ReSyncFlowClient current(String id) { return null; }
            @Override public String unavailableReason(String id) { return "Unavailable"; }
            @Override public Async<ReSyncFlowClient> acquire(String id, BooleanSupplier admission) { return Async.failed(new IllegalStateException("Unavailable")); }
        };
        AgentService.Ports ports = new AgentService.Ports(new Registry(), files, timer, id -> null, ReSyncAgentContributions.from(resync), access);
        AgentService.Connector connector = new AgentService.Connector() {
            @Override public AgentAvailability availability(AgentProfile profile) { return AgentAvailability.ready(); }
            @Override public AgentTransport create(AgentSession session) { throw new AssertionError("Captured Connection Is Required"); }
            @Override public Async<AgentTransport> prepare(AgentSession session, AgentProfile profile, long generation, BooleanSupplier current, Consumer<Throwable> onClosed) {
                return Async.completed(new AcpAgentTransport(harness, timer, new SessionMcpBridge(session, timer), current, "/workspace", true,
                        List.of(), update -> session.update(generation, update), onClosed, "test-scope"));
            }
        };
        AgentToggles toggles = AgentToggles.ready();
        try (AgentService service = new JvmAgentService("app", "definitions", AgentContext.Runtime.DESKTOP, ports, connector, Runnable::run)) {
            AgentSession session = service.open("session", new AgentProfile("qa", "QA", "manual", toggles), toggles, toggles, Set.of("server"), Map.of());
            assertEquals(AgentSession.State.READY, session.snapshot().state());
            Async<JsonObject> first = session.prompt("Finish The Work");
            timer.advance(Duration.ofMinutes(11));
            assertFalse(first.isDone());
            assertEquals(AgentSession.TurnState.RUNNING, session.snapshot().turn().state());
            harness.channel.closed.accept(new IllegalStateException("Agent Process Exited"));
            assertEquals(AgentSession.State.DISCONNECTED, session.snapshot().state());
            timer.advance(Duration.ofSeconds(1));
            assertEquals(AgentSession.State.READY, session.snapshot().state());
            assertEquals(AgentSession.TurnState.RUNNING, session.snapshot().turn().state());
            assertEquals("provider-session", harness.channel.prompt.getAsJsonObject("params").get("sessionId").getAsString());
            String text = harness.channel.prompt.getAsJsonObject("params").getAsJsonArray("prompt").get(0).getAsJsonObject().get("text").getAsString();
            assertTrue(text.contains("original recovery receipts"));
            harness.channel.reply(harness.channel.prompt, "{\"stopReason\":\"end_turn\"}");
            assertEquals(AgentSession.TurnState.COMPLETED, session.snapshot().turn().state());
            harness.channel.closed.accept(new IllegalStateException("Agent Process Exited"));
            fence.begin();
            fence.end();
            timer.advance(Duration.ofSeconds(1));
            assertEquals(AgentSession.State.DISCONNECTED, session.snapshot().state());
        }
    }

    @Test
    void promptSurvivesCatalogRefreshButRequiresOriginalOwnerAndAuthority() {
        AtomicLong now = new AtomicLong(System.nanoTime());
        AuthorityFence fence = new AuthorityFence(now::get);
        AuthorityFence connection = new AuthorityFence(now::get);
        AtomicReference<AgentAccess.Identity> identity = new AtomicReference<>(new AgentAccess.Identity("user", "grants", "policy", Set.of(), now.get() + 60_000_000_000L));
        AgentAccess access = new AgentAccess() {
            @Override public AuthorityFence fence() { return fence; }
            @Override public AuthorityFence connectionFence() { return connection; }
            @Override public Connection connection() {
                long epoch = connection.epoch();
                return new Connection(connection, epoch, () -> new AuthorityFence.Stamp(connection, epoch, identity.get().deadlineNanos()));
            }
            @Override public Identity identity() { return identity.get(); }
            @Override public AgentAuthority.Decision authorize(AgentContext context, AgentCapability capability, AgentTarget target, AgentInvocation invocation) {
                if (invocation.arguments().has("needsApproval")) return new AgentAuthority.Decision(true, true, "Review This Read");
                return AgentAuthority.Decision.allow();
            }
        };
        Registry registry = new Registry();
        Transport transport = new Transport();
        AgentToggles toggles = AgentToggles.ready();
        AgentProfile profile = new AgentProfile("qa", "QA", "manual", toggles);
        AgentSession.Settings settings = new AgentSession.Settings("app", AgentContext.Runtime.DESKTOP, toggles, toggles, Set.of("server"), Map.of("server", toggles));
        try (AgentSession session = new AgentSession("session", profile, settings, new AgentTargets(registry), access, "definitions", List.of(echoTool(), statusTool()), Runnable::run)) {
            long generation = session.connecting();
            assertTrue(session.connected(generation, transport, new AgentSession.Protocol("acp", true)));
            JsonObject status = new SessionMcpBridge(session, TaskScheduler.unavailable()).call("actions.status", new JsonObject(), new JsonObject()).value().value();
            String statusText = status.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertEquals(JsonParser.parseString("{\"status\":\"SUCCEEDED\",\"data\":{\"state\":\"RUNNING\",\"ready\":true}}"), JsonParser.parseString(statusText));
            JsonObject malformed = new JsonObject();
            malformed.addProperty("includeTools", "true");
            JsonObject rejected = new SessionMcpBridge(session, TaskScheduler.unavailable()).call("capabilities.context", malformed, new JsonObject()).value().value();
            assertTrue(rejected.get("isError").getAsBoolean());
            assertTrue(rejected.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString().contains("INVALID"));
            JsonObject batch = JsonParser.parseString("""
                    {"calls":[
                      {"name":"capabilities.context","arguments":{"targetId":"server"}},
                      {"name":"capabilities.context","arguments":{"targetId":"missing"}},
                      {"name":"capabilities.search","arguments":{"query":"qa.echo","limit":3,"includeSchemas":true}},
                      {"name":"capabilities.search","arguments":{"query":"qa.echo","limit":1,"includeSchemas":true}}
                    ]}
                    """).getAsJsonObject();
            JsonObject reply = new SessionMcpBridge(session, TaskScheduler.unavailable()).call("capabilities.batch", batch, new JsonObject()).value().value();
            assertFalse(reply.get("isError").getAsBoolean());
            String content = reply.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            var results = JsonParser.parseString(content).getAsJsonObject().getAsJsonObject("data").getAsJsonArray("results");
            assertEquals(4, results.size());
            assertEquals("server", results.get(0).getAsJsonObject().getAsJsonObject("data").getAsJsonArray("targets").get(0).getAsJsonObject().get("targetId").getAsString());
            assertEquals("INVALID", results.get(1).getAsJsonObject().get("status").getAsString());
            assertEquals("Echo | qa.echo | ready", results.get(2).getAsJsonObject().get("text").getAsString());
            JsonObject exact = results.get(3).getAsJsonObject().getAsJsonObject("data").getAsJsonArray("capabilities").get(0).getAsJsonObject();
            assertTrue(exact.get("inputSchema").isJsonObject());
            JsonObject call = JsonParser.parseString("""
                    {"name":"qa.echo","arguments":{"path":"skyreach.json","name":"Skyreach"}}
                    """).getAsJsonObject();
            JsonObject echo = new SessionMcpBridge(session, TaskScheduler.unavailable()).call("capabilities.call", call, new JsonObject()).value().value();
            String projected = echo.getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString();
            assertEquals(JsonParser.parseString("{\"status\":\"SUCCEEDED\",\"data\":{\"revision\":\"2\"}}"), JsonParser.parseString(projected));
            var bridge = new SessionMcpBridge(session, TaskScheduler.unavailable());
            JsonObject gated = JsonParser.parseString("""
                    {"calls":[{"name":"qa.echo","arguments":{"needsApproval":true}},{"name":"qa.echo","arguments":{}}]}
                    """).getAsJsonObject();
            var mixed = bridge.call("capabilities.batch", gated, new JsonObject());
            assertTrue(mixed.isDone());
            var items = JsonParser.parseString(mixed.value().value().getAsJsonArray("content").get(0).getAsJsonObject().get("text").getAsString())
                    .getAsJsonObject().getAsJsonObject("data").getAsJsonArray("results");
            assertEquals("SUCCEEDED", items.get(1).getAsJsonObject().get("status").getAsString());
            assertEquals("APPROVAL_REQUIRED", items.get(0).getAsJsonObject().get("status").getAsString());
            var approval = items.get(0).getAsJsonObject().getAsJsonObject("data");
            assertEquals("Review This Read", approval.get("reason").getAsString());
            var resume = gated.getAsJsonArray("calls").get(0).getAsJsonObject().deepCopy();
            resume.add("approvalId", approval.get("approvalId"));
            session.answerApproval(approval.get("approvalId").getAsString(), true);
            var resumed = bridge.call("capabilities.call", resume, new JsonObject()).value().value();
            assertFalse(resumed.get("isError").getAsBoolean());
            Async<JsonObject> first = session.prompt("Save", "");
            assertFalse(first.isDone());
            assertTrue(transport.admissions.dispatch().current());
            AgentContext before = session.context();
            identity.set(new AgentAccess.Identity("user", "grants", "policy", Set.of(), identity.get().deadlineNanos() + 60_000_000_000L));
            now.addAndGet(61_000_000_000L);
            assertFalse(before.authority().current());
            AgentContext renewed = session.context();
            assertEquals(identity.get().deadlineNanos(), renewed.authority().deadlineNanos());
            assertNotEquals(before.authority().deadlineNanos(), renewed.authority().deadlineNanos());
            assertEquals(renewed, session.context());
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

    private static AgentContribution echoTool() {
        AgentSchema schema = new AgentSchema(JsonParser.parseString("{\"type\":\"object\",\"additionalProperties\":true}").getAsJsonObject());
        AgentCapability capability = new AgentCapability("qa.echo", "1", "qa", "Echo", "Echo Submitted Fields",
                Set.of(), Set.of(), AgentCapability.Effect.READ, AgentCapability.Risk.LOW, Set.of(), "", schema, schema,
                AgentCapability.Idempotency.READ_ONLY, AgentCapability.Revision.NONE, false, false, Set.of(AgentContext.Runtime.DESKTOP));
        AgentHandler handler = new AgentHandler() {
            @Override public AgentCapability capability() { return capability; }
            @Override public AgentAvailability availability(AgentContext context, AgentTarget target) { return AgentAvailability.ready(); }
            @Override public Async<AgentResult> invoke(AgentContext context, AgentTarget target, AgentInvocation invocation) {
                JsonObject data = invocation.arguments();
                data.addProperty("capabilityId", invocation.capabilityId());
                data.addProperty("revision", "2");
                return Async.completed(AgentResult.success(data));
            }
        };
        return new AgentContribution(List.of(new AgentPack("qa", "QA", "QA Tools", AgentPack.Policy.ENABLED)), List.of(handler));
    }

    private static AgentContribution statusTool() {
        AgentSchema schema = new AgentSchema(new JsonObject());
        AgentCapability capability = new AgentCapability("controller.server-execution.status.r" + "1".repeat(64), "1", "qa-status", "Status", "Read Status",
                Set.of(), Set.of("server"), AgentCapability.Effect.READ, AgentCapability.Risk.LOW, Set.of(), "", schema, schema,
                AgentCapability.Idempotency.READ_ONLY, AgentCapability.Revision.REQUIRED, false, false, Set.of(AgentContext.Runtime.DESKTOP));
        AgentHandler handler = new AgentHandler() {
            @Override public AgentCapability capability() { return capability; }
            @Override public AgentAvailability availability(AgentContext context, AgentTarget target) { return AgentAvailability.ready(); }
            @Override public Async<AgentResult> invoke(AgentContext context, AgentTarget target, AgentInvocation invocation) {
                assertEquals(target.id(), invocation.targetId());
                assertEquals(target.revision(), invocation.expectedRevision());
                return Async.completed(AgentResult.success(JsonParser.parseString("{\"state\":\"RUNNING\",\"ready\":true}")));
            }
        };
        return new AgentContribution(List.of(new AgentPack("qa-status", "Status", "QA Status", AgentPack.Policy.ENABLED)), List.of(handler));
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

    private static final class Harness implements AgentTransport.Host {
        private Channel channel;
        @Override public Async<AgentTransport.Duplex> open() { return Async.failed(new AssertionError("Admission Is Required")); }
        @Override public Async<AgentTransport.Duplex> open(AgentTransport.Admission admission) {
            admission.admit();
            channel = new Channel();
            return Async.completed(channel);
        }
        @Override public Async<AgentTransport.Relay> relay(AgentMcpEndpoint endpoint) { return Async.failed(new AssertionError("Native MCP Is Advertised")); }
    }

    private static final class Channel implements AgentTransport.Duplex {
        private Consumer<String> receive;
        private Consumer<Throwable> closed;
        private JsonObject prompt;
        @Override public void start(Consumer<String> receive, Consumer<Throwable> closed) { this.receive = receive; this.closed = closed; }
        @Override public Async<Void> send(String message) { return Async.failed(new AssertionError("Admission Is Required")); }
        @Override public Async<Void> send(String message, AgentTransport.Admission admission) {
            admission.admit();
            JsonObject frame = JsonParser.parseString(message).getAsJsonObject();
            switch (frame.get("method").getAsString()) {
                case "initialize" -> reply(frame, "{\"protocolVersion\":1,\"agentCapabilities\":{\"mcpCapabilities\":{\"acp\":true},\"sessionCapabilities\":{\"resume\":{}}}}");
                case "session/new" -> reply(frame, "{\"sessionId\":\"provider-session\"}");
                case "session/resume" -> reply(frame, "{}");
                case "session/prompt" -> prompt = frame;
                default -> throw new AssertionError("Unexpected ACP Request");
            }
            return Async.completed(null);
        }
        private void reply(JsonObject request, String result) {
            JsonObject frame = new JsonObject();
            frame.addProperty("jsonrpc", "2.0");
            frame.add("id", request.get("id"));
            frame.add("result", JsonParser.parseString(result));
            receive.accept(frame.toString());
        }
        @Override public void close() { }
    }

    private static final class Timer implements TaskScheduler {
        private final List<Alarm> alarms = new ArrayList<>();
        private long now;
        @Override public void execute(Runnable task) { task.run(); }
        @Override public ScheduledTask schedule(Runnable task, Duration delay) {
            Alarm alarm = new Alarm(now + delay.toMillis(), task);
            alarms.add(alarm);
            return alarm;
        }
        @Override public ScheduledTask scheduleAtFixedRate(Runnable task, Duration initialDelay, Duration period) { throw new AssertionError("Unexpected Periodic Task"); }
        private void advance(Duration elapsed) {
            now += elapsed.toMillis();
            for (Alarm alarm : List.copyOf(alarms)) if (alarm.at <= now && !alarm.cancelled) {
                alarm.cancelled = true;
                alarm.task.run();
            }
            alarms.removeIf(Alarm::isCancelled);
        }
    }

    private static final class Alarm implements TaskScheduler.ScheduledTask {
        private final long at;
        private final Runnable task;
        private boolean cancelled;
        private Alarm(long at, Runnable task) { this.at = at; this.task = task; }
        @Override public boolean cancel() { boolean previous = cancelled; cancelled = true; return !previous; }
        @Override public boolean isCancelled() { return cancelled; }
    }
}
