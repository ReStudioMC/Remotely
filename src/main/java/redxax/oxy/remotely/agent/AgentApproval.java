package redxax.oxy.remotely.agent;

import restudio.rebase.agent.PreparedInvocation;

import java.util.Objects;

public record AgentApproval(String id, PreparedInvocation invocation, State state) {
    public enum State {
        PENDING,
        APPROVED,
        DENIED
    }

    public AgentApproval {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Approval ID Is Required");
        Objects.requireNonNull(invocation, "invocation");
        Objects.requireNonNull(state, "state");
    }
}
