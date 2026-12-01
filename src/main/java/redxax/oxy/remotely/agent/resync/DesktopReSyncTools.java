package redxax.oxy.remotely.agent.resync;

import redxax.oxy.remotely.data.flow.ReSyncAccess;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AgentClientTools;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentHandler;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentResult;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.ControllerAgentClient;
import restudio.rescreen.platform.Async;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

public final class DesktopReSyncTools implements ControllerAgentClient.ClientTools {
    private final ReSyncAccess access;
    private final BooleanSupplier ready;
    private final List<AgentCapability> definitions;
    private final Map<String, Tools> sessions = new LinkedHashMap<>();
    private boolean closed;

    public DesktopReSyncTools(ReSyncAccess access, BooleanSupplier ready) {
        this.access = access;
        this.ready = ready;
        try (Tools tools = new Tools(access)) {
            definitions = tools.handlers().values().stream().map(AgentHandler::capability).toList();
        }
    }

    @Override public List<AgentCapability> definitions() { return definitions; }
    @Override public String revision() { return ready.getAsBoolean() ? "resync-ready" : "resync-unavailable"; }
    @Override public synchronized boolean available(String target) { return !closed && access.unavailableReason(target).isEmpty(); }

    @Override public Async<AgentResult> invoke(String thread, AgentContext context, AgentTarget target, AgentInvocation invocation) {
        AgentHandler handler;
        synchronized (this) {
            if (!available(target.id())) return Async.completed(AgentResult.failure(AgentResult.Status.UNAVAILABLE, "ReSync Is Unavailable For This Server"));
            handler = sessions.computeIfAbsent(thread, ignored -> new Tools(access)).handlers().get(invocation.capabilityId());
        }
        if (handler == null) return Async.completed(AgentResult.failure(AgentResult.Status.UNAVAILABLE, "ReSync Tool Is Unavailable"));
        return handler.invoke(context, target, invocation);
    }

    @Override public synchronized void retire(String thread) {
        Tools tools = sessions.remove(thread);
        if (tools != null) tools.close();
    }

    @Override public synchronized void close() {
        closed = true;
        sessions.values().forEach(Tools::close);
        sessions.clear();
    }

    private record Tools(ReSyncAgentTools resources, ReSyncQaAgentTools qa, Map<String, AgentHandler> handlers) implements AutoCloseable {
        private Tools(ReSyncAccess access) { this(new ReSyncAgentTools(access), new ReSyncQaAgentTools(access)); }

        private Tools(ReSyncAgentTools resources, ReSyncQaAgentTools qa) {
            this(resources, qa, handlers(resources, qa));
        }

        private static Map<String, AgentHandler> handlers(ReSyncAgentTools resources, ReSyncQaAgentTools qa) {
            Map<String, AgentHandler> result = new LinkedHashMap<>();
            Stream.concat(resources.contribution().handlers().stream(), qa.contribution().handlers().stream())
                    .filter(handler -> AgentClientTools.accepts(handler.capability())).forEach(handler -> result.put(handler.capability().id(), handler));
            return Map.copyOf(result);
        }

        @Override public void close() { resources.close(); qa.close(); }
    }
}
