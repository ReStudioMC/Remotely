package redxax.oxy.remotely.agent.resync;

import redxax.oxy.remotely.data.flow.FlowManager;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentToggles;
import restudio.rebase.agent.server.AgentServerRegistry;

import java.util.Map;
import java.util.Set;

public final class ReSyncAgentScope {
    private static final String PREFIX = "resync-live:";
    public static final AgentToggles PACKS = new AgentToggles(Map.of("resync", AgentToggles.Mode.ENABLED, "resync.qa", AgentToggles.Mode.ENABLED));

    private ReSyncAgentScope() {}

    public static String liveId(String serverId) { return PREFIX + serverId; }
    public static boolean restricted(String id) { return id != null && id.startsWith(PREFIX); }
    public static String source(String id) { return restricted(id) ? id.substring(PREFIX.length()) : id; }

    public static String target(FlowManager flows, String serverId, AgentServerRegistry.Snapshot targets) {
        var bridge = flows.liveBridge();
        if (bridge == null || !serverId.equals(bridge.serverId())) {
            String target = flows.reSyncTargetId(serverId);
            return !target.isBlank() && targets.server(target) == null ? liveId(serverId) : target;
        }
        String live = liveId(serverId);
        return bridge.targetId().isBlank() || targets.server(live) != null || targets.server(bridge.targetId()) == null ? live : bridge.targetId();
    }

    public static boolean matches(String server, AgentThread.Settings settings) {
        if (!restricted(server)) return settings.targets().stream().noneMatch(ReSyncAgentScope::restricted);
        return settings.targets().equals(Set.of(server)) && settings.session().defaultMode() == AgentToggles.Mode.DISABLED
            && PACKS.packs().keySet().containsAll(settings.session().packs().keySet());
    }
}
