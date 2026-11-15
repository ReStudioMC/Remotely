package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DirectResourceInstallTest {
    @Test
    void aFailedMarketplaceLookupNeverSubmitsAnInstall() {
        JsonObject failure = parse("{\"status\":\"FAILED\",\"message\":\"Marketplace Unavailable\"}");
        JsonObject result = DirectResourceInstall.install(parse("{\"name\":\"Chunky\",\"provider\":\"modrinth\"}"),
                (tool, args) -> Async.completed(tool.equals("resources.search") ? failure
                        : parse("{\"status\":\"SUCCEEDED\",\"data\":{\"revision\":\"inventory-2\"}}")),
                (tool, args) -> { throw new AssertionError("Preflight Failure Submitted An Install"); }).join();
        assertEquals(parse("{\"status\":\"FAILED\",\"message\":\"Marketplace Unavailable\",\"phase\":\"preflight\"}"), result);
        assertFalse(failure.has("phase"));
    }

    @Test
    void checksOnlyTheOriginalInstallReceipt() {
        String id = "132dd1a6-6319-4765-9b74-e2f4325c6c98";
        String namespace = "d2b35595-bbce-4df0-ae2c-b4af914f263d";
        for (String state : List.of("NOT_FOUND", "RECOVERY", "SUCCEEDED")) {
            List<String> reads = new ArrayList<>();
            JsonObject result = DirectResourceInstall.status(id, namespace, (tool, args) -> {
                reads.add(tool);
                assertEquals(id, args.get("id").getAsString());
                assertEquals(namespace, args.get("namespace").getAsString());
                return Async.completed(parse("{\"status\":\"SUCCEEDED\",\"data\":{\"state\":\"" + state + "\"}}"));
            }).join();
            assertEquals(List.of("controller.jobs.find-install"), reads);
            assertEquals(state, result.getAsJsonObject("data").get("state").getAsString());
            assertEquals(state.equals("NOT_FOUND"), result.has("message"));
        }
    }

    @Test
    void installsOnlyTheExactReleaseAtTheReadyInventoryRevision() {
        JsonObject input = parse("{\"name\":\"Chunky\"}");
        List<JsonObject> writes = new ArrayList<>();
        BiFunction<String, JsonObject, Async<JsonObject>> write = (tool, args) -> {
            assertEquals("controller.content-v1.install", tool);
            writes.add(args);
            return Async.completed(parse("{\"status\":\"SUCCEEDED\"}"));
        };
        for (boolean pending : List.of(true, false)) {
            Async<JsonObject> search = Async.pending();
            Async<JsonObject> inventory = Async.pending();
            Async<JsonObject> result = DirectResourceInstall.install(input, (tool, args) -> switch (tool) {
                case "resources.search" -> {
                    assertEquals("Hangar", args.get("provider").getAsString());
                    assertTrue(args.get("resolveVersion").getAsBoolean());
                    yield search;
                }
                case "controller.content-v1.inventory" -> {
                    assertFalse(args.get("refresh").getAsBoolean());
                    assertTrue(args.get("revisionOnly").getAsBoolean());
                    yield inventory;
                }
                default -> throw new AssertionError(tool);
            }, write);
            search.complete(parse("""
                    {"status":"SUCCEEDED","data":{"resources":[
                      {"id":"7","title":"Chunky Border","versionId":"555"},
                      {"id":"4","title":"Chunky","versionId":"33344"}]}}
                    """));
            assertTrue(writes.isEmpty());
            inventory.complete(parse("{\"status\":\"SUCCEEDED\",\"data\":{\"revision\":\"inventory-2\",\"pending\":" + pending + "}}"));
            assertEquals(pending ? "UNAVAILABLE" : "SUCCEEDED", result.join().get("status").getAsString());
            assertEquals(pending ? 0 : 1, writes.size());
        }
        assertEquals(parse("""
                {"inventoryRevision":"inventory-2","selection":{
                  "provider":"Hangar","projectId":"4","versionId":"33344","type":"PLUGIN"},"allowIncompatible":false}
                """), writes.getFirst());
    }

    private static JsonObject parse(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }
}
