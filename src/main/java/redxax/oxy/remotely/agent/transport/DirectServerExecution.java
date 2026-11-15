package redxax.oxy.remotely.agent.transport;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.ServerExecutionRequests;
import restudio.rescreen.platform.Async;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

final class DirectServerExecution {
    private static final String SCOPE = "controller.server-execution.scope";
    private static final String SUBMIT = "controller.server-execution.submit";
    private static final String FIND = "controller.server-execution.find";
    private static final String STATUS = "controller.server-execution.status";
    private static final Duration WAIT = Duration.ofSeconds(15);
    private static final Duration INTERVAL = Duration.ofSeconds(1);
    private static final int POLLS = (int) WAIT.toSeconds();

    private DirectServerExecution() {
    }

    static Async<JsonObject> restart(String requestId, BiFunction<String, JsonObject, Async<JsonObject>> invoke) {
        requireRequestId(requestId);
        return invoke.apply(SCOPE, new JsonObject()).thenCompose(reply -> {
            if (!succeeded(reply)) return Async.completed(reply);
            JsonObject scope = data(reply);
            String epoch = AgentMcpEndpoint.string(scope, "epoch");
            ServerExecutionRequests.number(AgentMcpEndpoint.string(scope, "generation"));
            JsonObject submission = new JsonObject();
            submission.addProperty("id", requestId);
            submission.add("scope", scope);
            submission.addProperty("action", "RESTART");
            submission.add("command", JsonNull.INSTANCE);
            JsonObject uncertain = receipt("RECOVERY_REQUIRED", requestId, epoch, "Check The Original Restart Receipt Before Retrying");
            return Async.supply(() -> invoke.apply(SUBMIT, submission)).thenCompose(task -> task).handle((accepted, failure) -> {
                if (failure != null) return uncertain;
                if (succeeded(accepted)) return accepted;
                if ("FAILED".equals(state(accepted)) || "STALE".equals(state(accepted)) || "RECOVERY_REQUIRED".equals(state(accepted))) {
                    String message = AgentMcpEndpoint.optionalString(accepted, "message");
                    if (message != null && !message.isBlank()) uncertain.addProperty("message", message + ". Check The Original Restart Receipt Before Retrying");
                    return uncertain;
                }
                return accepted;
            }).thenCompose(accepted -> {
                if (!succeeded(accepted)) return Async.completed(accepted);
                if (!scope.equals(AgentMcpEndpoint.object(data(accepted), "scope", false))) return Async.completed(uncertain);
                return await(requestId, epoch, accepted, invoke);
            });
        });
    }

    static Async<JsonObject> restartStatus(String requestId, String epoch, BiFunction<String, JsonObject, Async<JsonObject>> invoke) {
        requireRequestId(requestId);
        if (epoch == null || epoch.isBlank() || epoch.length() > 128) throw new IllegalArgumentException("An Original Restart Epoch Is Required");
        return await(requestId, epoch, null, invoke);
    }

    static Async<JsonObject> status(BiFunction<String, JsonObject, Async<JsonObject>> invoke) {
        return invoke.apply(STATUS, new JsonObject());
    }

    private static Async<JsonObject> await(String requestId, String epoch, JsonObject initial, BiFunction<String, JsonObject, Async<JsonObject>> invoke) {
        AtomicReference<JsonObject> fallback = new AtomicReference<>(unverified(requestId, epoch));
        long deadline = System.nanoTime() + WAIT.toNanos();
        Async<JsonObject> observation = initial == null ? find(invoke, requestId, epoch) : Async.completed(initial);
        Async<JsonObject> polling = observation.thenCompose(value -> settle(invoke, requestId, epoch, value, deadline, POLLS, fallback));
        if (polling.isDone() && polling.failure() == null) return polling;
        return AsyncTools.withTimeout(polling, TaskSchedulers.current(), WAIT).exceptionally(failure -> {
            polling.cancel();
            return fallback.get();
        });
    }

    private static Async<JsonObject> settle(BiFunction<String, JsonObject, Async<JsonObject>> invoke, String requestId, String epoch,
                                            JsonObject reply, long deadline, int remaining, AtomicReference<JsonObject> fallback) {
        if (!succeeded(reply)) return Async.completed(unverified(requestId, epoch));
        JsonObject operation = data(reply);
        JsonObject scope = AgentMcpEndpoint.object(operation, "scope", true);
        String state = AgentMcpEndpoint.string(operation, "state");
        boolean same = requestId.equals(AgentMcpEndpoint.string(operation, "id")) && epoch.equals(AgentMcpEndpoint.string(scope, "epoch"));
        if (!same || !"RESTART".equals(AgentMcpEndpoint.optionalString(operation, "action"))) {
            return Async.completed(unverified(requestId, epoch));
        }
        return switch (state) {
            case "FAILED" -> Async.completed(receipt("FAILED", requestId, epoch, AgentMcpEndpoint.optionalString(operation, "detail")));
            case "ACCEPTED" -> {
                fallback.set(receipt("RUNNING", requestId, epoch, "Check The Original Restart Receipt For Completion"));
                yield later(deadline, remaining).thenCompose(retry -> retry ? find(invoke, requestId, epoch)
                        .thenCompose(next -> settle(invoke, requestId, epoch, next, deadline, remaining - 1, fallback)) : Async.completed(fallback.get()));
            }
            case "SUCCEEDED" -> {
                fallback.set(receipt("RUNNING", requestId, epoch, "Restart Succeeded. Readiness Is Not Confirmed Yet"));
                if (!(operation.get("appliedScope") instanceof JsonObject applied) || !epoch.equals(AgentMcpEndpoint.string(applied, "epoch"))) {
                    yield Async.completed(receipt("RECOVERY_REQUIRED", requestId, epoch, "Restart Succeeded. The Applied Process Scope Is Unavailable"));
                }
                long before = ServerExecutionRequests.number(AgentMcpEndpoint.string(scope, "generation"));
                long after = ServerExecutionRequests.number(AgentMcpEndpoint.string(applied, "generation"));
                if (after <= before) yield Async.completed(unverified(requestId, epoch));
                yield readiness(invoke, requestId, epoch, applied, deadline, remaining, fallback);
            }
            default -> Async.completed(unverified(requestId, epoch));
        };
    }

    private static Async<JsonObject> readiness(BiFunction<String, JsonObject, Async<JsonObject>> invoke, String requestId, String epoch,
                                               JsonObject applied, long deadline, int remaining, AtomicReference<JsonObject> fallback) {
        return status(invoke).thenCompose(reply -> {
            if (!succeeded(reply)) return Async.completed(receipt("RECOVERY_REQUIRED", requestId, epoch, "Restart Succeeded. Readiness Could Not Be Checked"));
            JsonObject value = data(reply);
            String state = AgentMcpEndpoint.string(value, "state");
            boolean ready = "RUNNING".equals(state) && value.has("ready") && value.get("ready").getAsBoolean();
            if (ready || "CRASHED".equals(state) || "STOPPED".equals(state)) {
                return invoke.apply(SCOPE, new JsonObject()).thenApply(scope -> {
                    if (!succeeded(scope) || !applied.equals(data(scope))) {
                        return receipt("RECOVERY_REQUIRED", requestId, epoch, "Restart Succeeded. The Current Process Could Not Be Matched To Its Receipt");
                    }
                    if (!ready) return receipt("FAILED", requestId, epoch, "Restarted Server Is " + state);
                    JsonObject result = new JsonObject();
                    result.addProperty("status", "SUCCEEDED");
                    JsonObject outcome = new JsonObject();
                    outcome.addProperty("ready", true);
                    result.add("data", outcome);
                    return result;
                });
            }
            return later(deadline, remaining).thenCompose(retry -> retry ? readiness(invoke, requestId, epoch, applied, deadline, remaining - 1, fallback)
                    : Async.completed(fallback.get()));
        });
    }

    private static Async<Boolean> later(long deadline, int remaining) {
        if (remaining <= 0 || deadline - System.nanoTime() <= INTERVAL.toNanos()) return Async.completed(false);
        return AsyncTools.delay(TaskSchedulers.current(), INTERVAL).thenApply(ignored -> deadline - System.nanoTime() > 0);
    }

    private static Async<JsonObject> find(BiFunction<String, JsonObject, Async<JsonObject>> invoke, String requestId, String epoch) {
        JsonObject query = new JsonObject();
        query.addProperty("id", requestId);
        query.addProperty("epoch", epoch);
        return invoke.apply(FIND, query);
    }

    private static JsonObject unverified(String requestId, String epoch) {
        return receipt("RECOVERY_REQUIRED", requestId, epoch, "The Original Restart Receipt Could Not Be Verified");
    }

    private static JsonObject receipt(String state, String requestId, String epoch, String message) {
        JsonObject result = new JsonObject();
        result.addProperty("status", state);
        if (message != null && !message.isBlank()) result.addProperty("message", message);
        JsonObject identity = new JsonObject();
        identity.addProperty("requestId", requestId);
        identity.addProperty("epoch", epoch);
        result.add("data", identity);
        return result;
    }

    private static JsonObject data(JsonObject reply) {
        return AgentMcpEndpoint.object(reply, "data", true);
    }

    private static boolean succeeded(JsonObject reply) {
        return "SUCCEEDED".equals(state(reply));
    }

    private static String state(JsonObject reply) {
        return AgentMcpEndpoint.string(reply, "status");
    }

    private static void requireRequestId(String requestId) {
        if (requestId == null || !UUID.fromString(requestId).toString().equals(requestId)) throw new IllegalArgumentException("An Exact Restart Request UUID Is Required");
    }

}
