package redxax.oxy.remotely.agent;

import restudio.rebase.agent.AgentAuthority;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.AuthorityFence;

import java.util.Collection;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

public interface AgentAccess {
    AuthorityFence fence();

    default AuthorityFence connectionFence() { return fence(); }

    default Connection connection() {
        AuthorityFence transport = connectionFence();
        Identity identity = identity();
        AuthorityFence.Stamp captured = transport.capture(transport.epoch(), identity.deadlineNanos());
        return new Connection(transport, captured.epoch(), () -> captured);
    }

    Identity identity();

    default void capabilities(Collection<AgentCapability> capabilities) {
    }

    default void capabilities(Collection<AgentCapability> capabilities, Set<String> grants) { capabilities(capabilities); }

    default Set<String> grants(AgentContext context, AgentTarget target) { return context.grants(); }

    AgentAuthority.Decision authorize(AgentContext context, AgentCapability capability, AgentTarget target, AgentInvocation invocation);

    default AgentAuthority.Decision inspectTask(AgentContext context, AgentCapability capability, AgentTarget target, AgentInvocation invocation) {
        return authorize(context, capability, target, invocation);
    }

    record Connection(AuthorityFence fence, long epoch, Supplier<AuthorityFence.Stamp> authority) {
        public Connection {
            Objects.requireNonNull(fence, "fence");
            Objects.requireNonNull(authority, "authority");
            if (epoch < 0) throw new IllegalArgumentException("Invalid Connection Epoch");
        }

        public AuthorityFence.Stamp stamp() {
            AuthorityFence.Stamp current = authority.get();
            return current != null && current.fence() == fence && current.epoch() == epoch && current.current() ? current : null;
        }

        public AuthorityFence.Stamp capture() {
            AuthorityFence.Stamp current = stamp();
            if (current == null) throw new IllegalStateException("Agent Connection Authority Changed Or Expired");
            return current;
        }

        public boolean current() { return stamp() != null; }
    }

    record Identity(String userId, String grantRevision, String policyRevision, Set<String> grants, long deadlineNanos) {
        public Identity(String userId, String grantRevision, String policyRevision, Set<String> grants) {
            this(userId, grantRevision, policyRevision, grants, AuthorityFence.NO_DEADLINE_NANOS);
        }

        public Identity {
            if (userId == null || userId.isBlank()) throw new IllegalArgumentException("Authenticated User Is Required");
            if (grantRevision == null || grantRevision.isBlank()) throw new IllegalArgumentException("Grant Revision Is Required");
            if (policyRevision == null || policyRevision.isBlank()) throw new IllegalArgumentException("Policy Revision Is Required");
            grants = Set.copyOf(grants);
        }
    }
}
