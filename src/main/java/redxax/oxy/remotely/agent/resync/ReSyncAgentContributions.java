package redxax.oxy.remotely.agent.resync;

import redxax.oxy.remotely.data.flow.ReSyncAccess;
import restudio.rebase.agent.AgentContribution;
import restudio.rebase.agent.AgentSession;

import java.util.List;
import java.util.function.Function;

public final class ReSyncAgentContributions {
    private ReSyncAgentContributions() {}

    public static Function<AgentSession, List<AgentContribution>> from(ReSyncAccess access) {
        return session -> List.of(session.own(new ReSyncAgentTools(access)).contribution(),
                session.own(new ReSyncQaAgentTools(access)).contribution());
    }
}
