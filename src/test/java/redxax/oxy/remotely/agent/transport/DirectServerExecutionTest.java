package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DirectServerExecutionTest {
    @Test
    void submitsOnceAndChecksOnlyOriginalReceiptOnContinuation() {
        String id = "321b4d81-3e37-4a05-b193-1c3991ea231c";
        List<String> calls = new ArrayList<>();
        JsonObject before = json("{\"epoch\":\"epoch\",\"generation\":\"1\"}");
        JsonObject after = json("{\"epoch\":\"epoch\",\"generation\":\"2\"}");
        JsonObject receipt = json("{\"action\":\"RESTART\",\"state\":\"SUCCEEDED\"}");
        receipt.addProperty("id", id);
        receipt.add("scope", before);
        receipt.add("appliedScope", after);
        BiFunction<String, JsonObject, Async<JsonObject>> invoke = (key, args) -> {
            String action = key.substring(key.lastIndexOf('.') + 1);
            calls.add(action);
            JsonObject data = switch (action) {
                case "scope" -> calls.size() == 1 ? before : after;
                case "submit" -> {
                    assertEquals(id, args.get("id").getAsString());
                    assertEquals(before, args.get("scope"));
                    assertEquals("RESTART", args.get("action").getAsString());
                    assertTrue(args.get("command").isJsonNull());
                    yield receipt;
                }
                case "find" -> {
                    assertEquals(id, args.get("id").getAsString());
                    assertEquals("epoch", args.get("epoch").getAsString());
                    yield receipt;
                }
                case "status" -> json("{\"state\":\"RUNNING\",\"ready\":true}");
                default -> throw new AssertionError(key);
            };
            JsonObject body = new JsonObject();
            body.addProperty("status", "SUCCEEDED");
            body.add("data", data);
            return Async.completed(body);
        };
        assertEquals(json("{\"status\":\"SUCCEEDED\",\"data\":{\"ready\":true}}"), DirectServerExecution.restart(id, invoke).value());
        assertEquals(List.of("scope", "submit", "status", "scope"), calls);
        assertEquals(json("{\"status\":\"SUCCEEDED\",\"data\":{\"ready\":true}}"), DirectServerExecution.restartStatus(id, "epoch", invoke).value());
        assertEquals(List.of("scope", "submit", "status", "scope", "find", "status", "scope"), calls);
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
