package redxax.oxy.remotely.web.platform;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.Async;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrowserHostedCheckoutSerializationTest {
    @Test
    void recoversProtectedPreparationAfterResponseLossAndReload() {
        DraftServer server = new DraftServer();
        JsonObject payload = JsonParser.parseString("{\"serverName\":\"Server\",\"plan\":\"starter\",\"fileConfigs\":{\"server.properties\":\"motd=Hello\"},\"pendingModpackInstall\":{\"id\":\"prepared-once\",\"createdAt\":123,\"existingServerIds\":[\"existing\"]}}").getAsJsonObject();
        String selection = ServerModels.CheckoutDraft.selection(payload);
        ServerModels.CheckoutDraft owner = new ServerModels.CheckoutDraft();
        Async<ServerModels.CheckoutResponse> first = server.submit(owner, selection, () -> Async.completed(payload));
        assertEquals(1, server.markers.size());
        assertEquals(0, server.posts);
        payload.addProperty("serverName", "Changed After Preparation");
        String exact = server.document.get("body").getAsString();
        String id = server.document.get("requestId").getAsString();
        server.ack.complete(server.document.deepCopy());
        assertThrows(RuntimeException.class, first::join);
        assertEquals(1, server.posts);
        ServerModels.CheckoutDraft restoredOwner = new ServerModels.CheckoutDraft();
        ServerModels.CheckoutResponse recovered = server.submit(restoredOwner, selection,
                () -> { throw new AssertionError("Preparation Must Be Recovered"); }).join();
        assertEquals(id, recovered.requestId());
        assertEquals(exact, recovered.prepared().toString());
        assertEquals("prepared-once", recovered.prepared().getAsJsonObject("pendingModpackInstall").get("id").getAsString());
        ServerModels.CheckoutResponse followup = restoredOwner.recover(UUID.fromString(id), server.context.get(), server.context::get, server, server).join();
        List<String> exclusions = ServerModels.CheckoutDraft.existingServerIds(followup.prepared().getAsJsonObject("pendingModpackInstall"));
        ServerModels.ClientServerView existing = new ServerModels.ClientServerView();
        existing.identifier = "existing";
        existing.name = "Server";
        ServerModels.ClientServerView purchased = new ServerModels.ClientServerView();
        purchased.identifier = "purchased";
        purchased.name = "Server";
        assertEquals("purchased", ServerModels.CheckoutDraft.provisionedServer("Server", List.of(existing, purchased), Set.copyOf(exclusions)).identifier);
        assertEquals(null, ServerModels.CheckoutDraft.provisionedServer("Server", List.of(existing), Set.copyOf(exclusions)));
        assertEquals(server.document.get("bodyId").getAsString(), followup.bodyId());
        assertThrows(IllegalStateException.class, () -> ServerModels.CheckoutDraft.existingServerIds(new JsonObject()));
        assertTrue(followup.current());
        assertEquals(1, server.posts);
        server.context.set(new ServerModels.CheckoutContext("https://production.test/api", "account", "renewed-session"));
        assertFalse(followup.current());
        server.document.addProperty("state", "CLOSED");
        server.document.addProperty("status", "COMPLETE");
        server.document.remove("url");
        assertEquals(null, server.submit(new ServerModels.CheckoutDraft(), selection,
                () -> { throw new AssertionError("Closed Purchase Must Not Be Recreated"); }).join().url);
        String marker = server.markers.values().iterator().next();
        server.document = new JsonObject();
        server.document.addProperty("state", "UNKNOWN");
        assertThrows(RuntimeException.class, () -> server.submit(new ServerModels.CheckoutDraft(), selection,
                () -> { throw new AssertionError("Unknown Outcome Must Keep Identity"); }).join());
        assertEquals(marker, server.markers.values().iterator().next());
        assertEquals(1, server.posts);
    }

    @Test
    void changesPreparedPurchaseOnlyAfterConfirmedCommittedAbandonment() {
        DraftServer server = new DraftServer();
        JsonObject original = JsonParser.parseString("{\"serverName\":\"Original\",\"plan\":\"starter\"}").getAsJsonObject();
        String selection = ServerModels.CheckoutDraft.selection(original);
        Async<ServerModels.CheckoutResponse> preparing = server.submit(new ServerModels.CheckoutDraft(), selection, () -> Async.completed(original));
        server.ack.fail(new IllegalStateException("Preparation Response Lost"));
        assertThrows(RuntimeException.class, preparing::join);
        String old = server.document.get("requestId").getAsString();
        JsonObject changed = original.deepCopy();
        changed.addProperty("serverName", "Corrected");
        RuntimeException failure = assertThrows(RuntimeException.class, () -> server.submit(new ServerModels.CheckoutDraft(),
                ServerModels.CheckoutDraft.selection(changed), () -> Async.completed(changed)).join());
        ServerModels.CheckoutChange confirmation = ServerModels.CheckoutChange.find(failure);
        assertNotEquals(null, confirmation);
        assertEquals(0, server.abandons);
        assertEquals(old, JsonParser.parseString(server.markers.values().iterator().next()).getAsJsonObject().get("requestId").getAsString());
        server.commitAbandon = false;
        assertThrows(RuntimeException.class, () -> confirmation.confirm().join());
        assertEquals(old, JsonParser.parseString(server.markers.values().iterator().next()).getAsJsonObject().get("requestId").getAsString());
        server.commitAbandon = true;
        Async<ServerModels.CheckoutResponse> replacement = confirmation.confirm();
        assertEquals(2, server.abandons);
        assertNotEquals(old, server.document.get("requestId").getAsString());
        assertEquals(0, server.posts);
        server.ack.complete(server.document.deepCopy());
        assertThrows(RuntimeException.class, replacement::join);
        assertEquals(1, server.posts);
        DraftServer rejected = new DraftServer();
        Async<ServerModels.CheckoutResponse> invalid = rejected.submit(new ServerModels.CheckoutDraft(),
                ServerModels.CheckoutDraft.selection(changed), () -> Async.completed(changed));
        rejected.document.addProperty("state", "REJECTED");
        rejected.document.addProperty("rejectionCode", "checkout_not_admitted");
        rejected.document.remove("body");
        rejected.ack.complete(rejected.document.deepCopy());
        assertThrows(RuntimeException.class, invalid::join);
        Async<ServerModels.CheckoutResponse> correction = rejected.submit(new ServerModels.CheckoutDraft(), selection, () -> Async.completed(original));
        assertEquals("Original", JsonParser.parseString(rejected.document.get("body").getAsString()).getAsJsonObject().get("serverName").getAsString());
        assertEquals(0, rejected.posts);
        rejected.ack.fail(new IllegalStateException("Leave Prepared"));
        assertThrows(RuntimeException.class, correction::join);
    }

    @Test
    void losingAtomicMarkerClaimCannotReplaceTheRecoverablePurchase() {
        DraftServer server = new DraftServer();
        JsonObject payload = JsonParser.parseString("{\"serverName\":\"Server\",\"plan\":\"starter\"}").getAsJsonObject();
        String selection = ServerModels.CheckoutDraft.selection(payload);
        Async<JsonObject> prepareA = Async.pending();
        Async<JsonObject> prepareB = Async.pending();
        Async<ServerModels.CheckoutResponse> a = server.submit(new ServerModels.CheckoutDraft(), selection, () -> prepareA);
        Async<ServerModels.CheckoutResponse> b = server.submit(new ServerModels.CheckoutDraft(), selection, () -> prepareB);
        prepareA.complete(payload);
        String marker = server.markers.values().iterator().next();
        String request = server.document.get("requestId").getAsString();
        prepareB.complete(payload);
        assertThrows(RuntimeException.class, b::join);
        assertEquals(marker, server.markers.values().iterator().next());
        assertEquals(request, server.document.get("requestId").getAsString());
        assertEquals(1, server.puts);
        assertEquals(0, server.posts);
        server.ack.complete(server.document.deepCopy());
        assertThrows(RuntimeException.class, a::join);
        assertEquals(request, server.submit(new ServerModels.CheckoutDraft(), selection,
                () -> { throw new AssertionError("Winning Purchase Must Be Recovered"); }).join().requestId());
        assertEquals(1, server.puts);
        assertEquals(1, server.posts);
    }

    private static final class DraftServer implements ServerModels.CheckoutMarkers, ServerModels.CheckoutDraftTransport {
        private final Map<String, String> markers = new HashMap<>();
        private final AtomicReference<ServerModels.CheckoutContext> context = new AtomicReference<>(
                new ServerModels.CheckoutContext("https://production.test/api", "account", "session"));
        private JsonObject document;
        private Async<JsonObject> ack;
        private int posts;
        private int puts;
        private int abandons;
        private boolean commitAbandon = true;

        private Async<ServerModels.CheckoutResponse> submit(ServerModels.CheckoutDraft owner, String selection, Supplier<Async<JsonObject>> factory) {
            return owner.submit(selection, factory, context.get(), context::get, this, this, (body, current) -> {
                assertEquals(document.get("body").getAsString(), body);
                posts++;
                document.addProperty("state", "ADMITTED");
                document.addProperty("status", "PENDING");
                document.addProperty("intentId", "same-intent");
                document.addProperty("url", "https://whop.com/checkout/saved");
                return Async.failed(new IllegalStateException("Response Lost After Admission"));
            });
        }

        @Override public Async<String> read(String scope) { return Async.completed(markers.get(scope)); }
        @Override public Async<Void> write(String scope, String expected, String replacement) {
            if (!Objects.equals(expected, markers.get(scope))) return Async.failed(new IllegalStateException("Marker Already Claimed"));
            markers.put(scope, replacement);
            return Async.completed(null);
        }
        @Override public Async<JsonObject> request(String method, UUID requestId, String body, BooleanSupplier current) {
            if ("GET".equals(method)) return Async.completed(document.deepCopy());
            JsonObject input = JsonParser.parseString(body).getAsJsonObject();
            if ("POST".equals(method)) {
                assertEquals(requestId.toString(), input.get("requestId").getAsString());
                assertEquals(document.get("bodyId"), input.get("bodyId"));
                assertEquals(true, input.get("confirmed").getAsBoolean());
                abandons++;
                if (!commitAbandon) return Async.failed(new IllegalStateException("Abandonment Not Committed"));
                document.addProperty("state", "REJECTED");
                document.addProperty("rejectionCode", "CHECKOUT_ABANDONED");
                document.remove("body");
                return Async.completed(document.deepCopy());
            }
            assertFalse(markers.isEmpty());
            assertEquals(requestId.toString(), JsonParser.parseString(markers.values().iterator().next()).getAsJsonObject().get("requestId").getAsString());
            puts++;
            document = new JsonObject();
            document.addProperty("requestId", requestId.toString());
            document.addProperty("bodyId", UUID.randomUUID().toString());
            document.add("body", input.get("body"));
            document.addProperty("state", "PREPARED");
            ack = Async.pending();
            return ack;
        }
    }

    @Test
    void preservesCanonicalCreationAndModpackIntentFields() {
        Map<String, Object> pending = Map.of("provider", "modrinth", "projectId", "project", "versionId", "version");
        BrowserRemotelyServerApi.HostedCheckoutRequest request = new BrowserRemotelyServerApi.HostedCheckoutRequest(
                "Server", "starter", 12, Map.of("MAXIMUM_RAM", "95"), Map.of("server.properties", "motd=Hello"),
                pending, "ghcr.io/mcjars/pterodactyl-yolks:java_21", "FABRIC", "1.21.1", "latest",
                "server-name", null);

        Map<String, Object> body = BrowserRemotelyServerApi.hostedCheckoutBody(request);

        assertEquals(12, body.get("eggId"));
        assertEquals("ghcr.io/mcjars/pterodactyl-yolks:java_21", body.get("javaDockerImage"));
        assertEquals("FABRIC", body.get("software"));
        assertEquals("1.21.1", body.get("version"));
        assertEquals("latest", body.get("build"));
        assertEquals(pending, body.get("pendingModpackInstall"));
    }
}
