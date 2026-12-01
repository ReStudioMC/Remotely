package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.util.BrowserSafeState;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.flow.data.FlowGraph;
import redxax.oxy.remotely.flow.ui.FlowGraphDesignerScreen;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class FlowDebugController {
    private final FlowManager flowManager;
    private final Gson gson = new Gson();
    private final Map<String, ServerDebugState> servers = BrowserSafeState.map();

    public FlowDebugController(FlowManager flowManager) {
        this.flowManager = flowManager;
    }

    public boolean isEnabled(String serverId) {
        return state(serverId).enabled;
    }

    public void setEnabled(String serverId, boolean enabled) {
        state(serverId).enabled = enabled;
        send(serverId, enabled ? "enable" : "disable", Map.of());
    }

    public void pause(String serverId) {
        send(serverId, "pause", Map.of());
    }

    public void resume(String serverId, String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            send(serverId, "resume", Map.of("sessionId", sessionId));
        }
    }

    public void stepInto(String serverId, String sessionId) {
        send(serverId, "stepInto", Map.of("sessionId", safe(sessionId)));
    }

    public void stepOver(String serverId, String sessionId) {
        send(serverId, "stepOver", Map.of("sessionId", safe(sessionId)));
    }

    public void stepOut(String serverId, String sessionId) {
        send(serverId, "stepOut", Map.of("sessionId", safe(sessionId)));
    }

    public void stop(String serverId, String sessionId) {
        send(serverId, "stop", Map.of("sessionId", safe(sessionId)));
    }

    public void clear(String serverId) {
        ServerDebugState state = state(serverId);
        synchronized (state) {
            state.records.clear();
        }
        send(serverId, "clear", Map.of());
        notifyEditor(serverId);
    }

    public void startTestRun(String serverId, FlowGraph graph, String nodeId) {
        if (graph == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("graphId", graph.getId());
        payload.put("resourceType", graph.getResourceType());
        payload.put("revision", Long.toString(graph.getResourceRevision()));
        payload.put("checksum", graph.getResourceHash());
        payload.put("nodeId", safe(nodeId));
        payload.put("invocationId", UUID.randomUUID().toString());
        payload.put("timeoutMillis", 30000L);
        send(serverId, "testRun", payload);
    }

    public boolean toggleBreakpoint(String serverId, FlowGraph graph, String nodeId) {
        if (graph == null || graph.getId() == null || nodeId == null || nodeId.isBlank()) {
            return false;
        }
        ServerDebugState state = state(serverId);
        Set<String> graphBreakpoints = state.breakpoints.computeIfAbsent(graphKey(graph), ignored -> BrowserSafeState.set());
        boolean enabledBreakpoint;
        if (graphBreakpoints.contains(nodeId)) {
            graphBreakpoints.remove(nodeId);
            enabledBreakpoint = false;
        } else {
            graphBreakpoints.add(nodeId);
            enabledBreakpoint = true;
        }
        send(serverId, "breakpoints", Map.of("graphId", graph.getId(), "resourceType", graph.getResourceType(),
            "nodeIds", List.copyOf(graphBreakpoints)));
        notifyEditor(serverId);
        return enabledBreakpoint;
    }

    public boolean hasBreakpoint(String serverId, FlowGraph graph, String nodeId) {
        return graph != null && graph.getId() != null
            && state(serverId).breakpoints.getOrDefault(graphKey(graph), Set.of()).contains(nodeId);
    }

    public List<DebugRecord> getRecentRecords(String serverId, FlowGraph graph) {
        ServerDebugState state = state(serverId);
        synchronized (state) {
            return state.records.stream().filter(record -> matches(graph, record.resourceType(), record.graphId(), record.revision())).toList();
        }
    }

    public DebugSession getPausedSession(String serverId, FlowGraph graph) {
        List<DebugSession> paused = state(serverId).sessions.values().stream()
            .filter(session -> "paused".equals(session.status()))
            .filter(session -> matches(graph, session.resourceType(), session.graphId(), session.revision()))
            .limit(2).toList();
        return paused.size() == 1 ? paused.getFirst() : null;
    }

    public boolean isPausedAt(String serverId, FlowGraph graph, String nodeId) {
        return state(serverId).sessions.values().stream()
            .anyMatch(session -> "paused".equals(session.status())
                && matches(graph, session.resourceType(), session.graphId(), session.revision())
                && safe(nodeId).equals(session.currentNodeId()));
    }

    public DebugRecord getLatestConnection(String serverId, FlowGraph graph) {
        ServerDebugState state = state(serverId);
        synchronized (state) {
            for (int i = state.records.size() - 1; i >= 0; i--) {
                DebugRecord record = state.records.get(i);
                if ("connection".equals(record.eventType()) && matches(graph, record.resourceType(), record.graphId(), record.revision())) {
                    return record;
                }
            }
        }
        return null;
    }

    public void applyTraceSnapshot(String serverId, String json) {
        ServerDebugState state = state(serverId);
        synchronized (state) {
            state.records.clear();
            JsonArray array = gson.fromJson(json, JsonArray.class);
            if (array != null) {
                for (JsonElement element : array) {
                    DebugRecord record = parseRecord(element);
                    if (record != null) {
                        addRecord(state, record);
                    }
                }
            }
        }
        notifyEditor(serverId);
    }

    public void applyTraceEvent(String serverId, String json) {
        DebugRecord record = parseRecord(gson.fromJson(json, JsonElement.class));
        if (record == null) {
            return;
        }
        ServerDebugState state = state(serverId);
        synchronized (state) {
            addRecord(state, record);
        }
        notifyEditor(serverId);
    }

    public void applyDebugSnapshot(String serverId, String json) {
        JsonObject root = gson.fromJson(json, JsonObject.class);
        if (root == null) {
            return;
        }
        ServerDebugState state = state(serverId);
        state.enabled = bool(root, "enabled");
        String error = string(root, "testError");
        if (!error.isBlank()) {
            ScreenManager.getInstance().execute(() -> new Notification("Run Failed", error, Notification.Type.ERROR));
        }
        JsonObject breakpointRoot = object(root, "breakpoints");
        if (breakpointRoot != null) {
            state.breakpoints.clear();
            for (Map.Entry<String, JsonElement> entry : breakpointRoot.entrySet()) {
                state.breakpoints.put(entry.getKey(), nodeSet(entry.getValue()));
            }
        }
        state.sessions.clear();
        JsonArray sessionArray = array(root, "sessions");
        if (sessionArray != null) {
            for (JsonElement element : sessionArray) {
                JsonObject item = element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
                if (item != null) {
                    DebugSession session = new DebugSession(
                        string(item, "sessionId"),
                        string(item, "graphId"),
                        string(item, "resourceType"),
                        revision(item),
                        string(item, "currentGraphId"),
                        string(item, "currentNodeId"),
                        string(item, "currentNodeType"),
                        string(item, "status"),
                        string(item, "reason"),
                        integer(item, "depth")
                    );
                    state.sessions.put(session.sessionId(), session);
                }
            }
        }
        notifyEditor(serverId);
    }

    private ServerDebugState state(String serverId) {
        return servers.computeIfAbsent(safe(serverId), ignored -> new ServerDebugState());
    }

    private static String graphKey(FlowGraph graph) {
        return graph.getResourceType() + "/" + graph.getId();
    }

    private static boolean matches(FlowGraph graph, String type, String id, long revision) {
        return graph != null && id.equals(graph.getId()) && (type.isBlank() || type.equals(graph.getResourceType()))
            && (revision < 0 || revision == graph.getResourceRevision());
    }

    private void send(String serverId, String action, Map<String, Object> payload) {
        if (flowManager == null || serverId == null || serverId.isBlank()) {
            return;
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("action", action);
        if (payload != null) {
            root.putAll(payload);
        }
        ReSyncFlowClient client = flowManager.ensureFlowClient(serverId);
        if (client != null) {
            client.sendDebugCommand(root);
        }
    }

    private void addRecord(ServerDebugState state, DebugRecord record) {
        state.records.add(record);
        if (state.records.size() > 300) {
            state.records.removeFirst();
        }
        if (record.debugSessionId().isBlank()) {
            return;
        }
        if ("runFinished".equals(record.eventType())) {
            state.sessions.remove(record.debugSessionId());
            return;
        }
        if (!Set.of("paused", "nodeEntered", "resumed", "autoResumed", "stopped", "cancelled").contains(record.eventType())) {
            return;
        }
        state.sessions.put(record.debugSessionId(), new DebugSession(
            record.debugSessionId(),
            record.graphId(),
            record.resourceType(),
            record.revision(),
            record.graphId(),
            record.nodeId(),
            record.nodeType(),
            record.status(),
            record.reason(),
            record.executionDepth()
        ));
    }

    private DebugRecord parseRecord(JsonElement element) {
        JsonObject root = element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
        if (root == null) {
            return null;
        }
        return new DebugRecord(
            longValue(root, "sequence"),
            longValue(root, "timestamp"),
            string(root, "debugSessionId"),
            string(root, "eventType"),
            string(root, "graphId"),
            string(root, "resourceType"),
            revision(root),
            string(root, "nodeId"),
            string(root, "nodeType"),
            string(root, "status"),
            string(root, "reason"),
            string(root, "sourceNodeId"),
            string(root, "sourcePin"),
            string(root, "targetNodeId"),
            string(root, "targetPin"),
            string(root, "inputSummary"),
            string(root, "outputSummary"),
            string(root, "errorText"),
            integer(root, "executionDepth")
        );
    }

    private void notifyEditor(String serverId) {
        ScreenManager.getInstance().execute(() -> {
            Screen current = ScreenManager.getInstance().getCurrentScreen();
            if (current instanceof FlowGraphDesignerScreen editor && safe(serverId).equals(editor.getServerId())) {
                editor.refreshDebugState();
            }
        });
    }

    private Set<String> nodeSet(JsonElement element) {
        Set<String> values = new HashSet<>();
        if (element != null && element.isJsonArray()) {
            for (JsonElement item : element.getAsJsonArray()) {
                if (item != null && !item.isJsonNull()) {
                    values.add(item.getAsString());
                }
            }
        }
        return values;
    }

    private JsonObject object(JsonObject root, String key) {
        return root != null && root.has(key) && root.get(key).isJsonObject() ? root.getAsJsonObject(key) : null;
    }

    private JsonArray array(JsonObject root, String key) {
        return root != null && root.has(key) && root.get(key).isJsonArray() ? root.getAsJsonArray(key) : null;
    }

    private String string(JsonObject root, String key) {
        return root != null && root.has(key) && !root.get(key).isJsonNull() ? root.get(key).getAsString() : "";
    }

    private boolean bool(JsonObject root, String key) {
        return root != null && root.has(key) && !root.get(key).isJsonNull() && root.get(key).getAsBoolean();
    }

    private int integer(JsonObject root, String key) {
        return root != null && root.has(key) && !root.get(key).isJsonNull() ? root.get(key).getAsInt() : 0;
    }

    private long longValue(JsonObject root, String key) {
        return root != null && root.has(key) && !root.get(key).isJsonNull() ? root.get(key).getAsLong() : 0L;
    }

    private long revision(JsonObject root) {
        return root != null && root.has("graphRevision") && !root.get("graphRevision").isJsonNull()
            ? root.get("graphRevision").getAsLong() : -1L;
    }

    private String safe(String value) {
        return value != null ? value : "";
    }

    private static final class ServerDebugState {
        private final Map<String, Set<String>> breakpoints = BrowserSafeState.map();
        private final Map<String, DebugSession> sessions = BrowserSafeState.map();
        private final List<DebugRecord> records = new ArrayList<>();
        private volatile boolean enabled;
    }

    public record DebugSession(String sessionId, String graphId, String resourceType, long revision, String currentGraphId,
                               String currentNodeId, String currentNodeType, String status, String reason, int depth) {
    }

    public record DebugRecord(long sequence, long timestamp, String debugSessionId, String eventType, String graphId,
                              String resourceType, long revision, String nodeId,
                              String nodeType, String status, String reason, String sourceNodeId, String sourcePin,
                              String targetNodeId, String targetPin, String inputSummary, String outputSummary,
                              String errorText, int executionDepth) {
    }
}
