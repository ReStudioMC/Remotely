package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import restudio.rescreen.platform.Async;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

class DirectServerReadsTest {
    @Test
    void consoleReadStartsAtTheRequestedSequenceAndCannotContinueAcrossGenerations() {
        JsonObject scope = json("""
                {"status":"SUCCEEDED","data":{"epoch":"original","generation":"5"}}
                """);
        JsonObject input = json("""
                {"from":"42","to":"50","limit":2}
                """);
        JsonObject result = DirectServerReads.console(input, (tool, args) -> {
            if ("controller.server-execution.scope".equals(tool)) return Async.completed(scope);
            assertEquals("controller.server-execution.output", tool);
            assertEquals("41", args.get("afterSequence").getAsString());
            assertEquals(2, args.get("maxEvents").getAsInt());
            assertEquals(scope.get("data"), args.get("scope"));
            return Async.completed(json("""
                    {"status":"SUCCEEDED","data":{"scope":{"epoch":"original","generation":"5"},
                     "oldestSequence":"41","resumeAfter":"43","hasMore":true,"truncated":false,"textTruncated":false,
                     "events":[{"sequence":"42","generation":"5","text":"ready"},{"sequence":"43","generation":"5","text":"online"}]}}
                    """));
        }).value().getAsJsonObject("data");
        assertEquals("42", result.getAsJsonArray("events").get(0).getAsJsonObject().get("sequence").getAsString());
        assertEquals("44", result.get("nextFrom").getAsString());
        assertEquals("5", result.get("generation").getAsString());
        assertFalse(result.has("truncated"));

        JsonObject continued = json("""
                {"from":"44","to":"50","epoch":"original","generation":"5"}
                """);
        JsonObject blocked = DirectServerReads.console(continued, (tool, args) -> {
            if (!"controller.server-execution.scope".equals(tool)) fail("Output must not be read from a different generation");
            return Async.completed(json("""
                    {"status":"SUCCEEDED","data":{"epoch":"original","generation":"6"}}
                    """));
        }).value();
        assertEquals("CONFLICT", blocked.get("status").getAsString());
    }

    private static JsonObject json(String text) {
        return JsonParser.parseString(text).getAsJsonObject();
    }
}
