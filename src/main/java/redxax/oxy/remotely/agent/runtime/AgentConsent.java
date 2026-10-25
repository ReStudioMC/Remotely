package redxax.oxy.remotely.agent.runtime;

import redxax.oxy.remotely.agent.AgentAccess;
import restudio.rebase.agent.AgentAuthority;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentInvocation;
import restudio.rebase.agent.AgentException;
import restudio.rebase.agent.AgentResult;
import restudio.rebase.agent.AgentTarget;
import restudio.rebase.agent.AuthorityFence;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class AgentConsent implements AgentAccess {
    public record Principal(String userId, String sessionId, long deadlineNanos) {
        public Principal(String userId, String sessionId) {
            this(userId, sessionId, AuthorityFence.NO_DEADLINE_NANOS);
        }

        public Principal {
            if (userId == null || userId.isBlank() || sessionId == null || sessionId.isBlank()) {
                throw new IllegalArgumentException("An Authenticated Session Is Required");
            }
        }
    }

    public record Grant(String id, List<String> actions, boolean global) {
        public Grant {
            actions = List.copyOf(actions);
        }
    }

    private final Supplier<Principal> principals;
    private final Predicate<String> owned;
    private final Predicate<String> taskOwned;
    private final AuthorityFence fence;
    private final AuthorityFence connectionFence;
    private Principal principal;
    private final Map<String, Set<String>> revoked = new LinkedHashMap<>();
    private final Map<String, Set<String>> granted = new LinkedHashMap<>();
    private Map<String, Grant> supported = Map.of();
    private List<Grant> choices = List.of();
    private long revision;
    private Identity resident;
    private Connection residentConnection;

    public AgentConsent(Supplier<Principal> principals, Predicate<String> owned) {
        this(principals, owned, new AuthorityFence());
    }

    public AgentConsent(Supplier<Principal> principals, Predicate<String> owned, AuthorityFence fence) {
        this(principals, owned, fence, fence);
    }

    public AgentConsent(Supplier<Principal> principals, Predicate<String> owned, AuthorityFence fence, AuthorityFence connectionFence) {
        this(principals, owned, owned, fence, connectionFence);
    }

    public AgentConsent(Supplier<Principal> principals, Predicate<String> owned, Predicate<String> taskOwned, AuthorityFence fence, AuthorityFence connectionFence) {
        this.connectionFence = Objects.requireNonNull(connectionFence, "connectionFence");
        this.principals = Objects.requireNonNull(principals, "principals");
        this.owned = Objects.requireNonNull(owned, "owned");
        this.taskOwned = Objects.requireNonNull(taskOwned, "taskOwned");
        this.fence = Objects.requireNonNull(fence, "fence");
    }

    @Override
    public AuthorityFence fence() {
        return fence;
    }

    @Override
    public AuthorityFence connectionFence() { return connectionFence; }

    @Override
    public synchronized Connection connection() {
        refresh();
        if (principal == null) throw new IllegalStateException("Sign In To Use Agents");
        long epoch = connectionFence.epoch();
        if (residentConnection == null || residentConnection.epoch() != epoch) {
            Principal admitted = principal;
            residentConnection = new Connection(connectionFence, epoch, () -> {
                Principal live = principals.get();
                return live != null && admitted.userId().equals(live.userId()) && admitted.sessionId().equals(live.sessionId())
                        && admitted.deadlineNanos() != AuthorityFence.NO_DEADLINE_NANOS && live.deadlineNanos() - admitted.deadlineNanos() >= 0
                        ? new AuthorityFence.Stamp(connectionFence, epoch, live.deadlineNanos()) : null;
            });
        }
        residentConnection.capture();
        return residentConnection;
    }

    @Override
    public synchronized void capabilities(Collection<AgentCapability> capabilities) { capabilities(capabilities, Set.of()); }

    @Override
    public synchronized void capabilities(Collection<AgentCapability> capabilities, Set<String> additional) {
        Map<String, Set<String>> actions = new LinkedHashMap<>();
        Set<String> global = new LinkedHashSet<>();
        for (AgentCapability capability : capabilities) {
            for (String grant : capability.requiredGrants()) {
                actions.computeIfAbsent(grant, ignored -> new LinkedHashSet<>()).add(capability.title());
                if (capability.targetKinds().isEmpty()) global.add(grant);
            }
        }
        for (String grant : additional) actions.computeIfAbsent(grant, ignored -> new LinkedHashSet<>()).add("Controller Actions");
        Map<String, Grant> next = new LinkedHashMap<>();
        actions.forEach((id, titles) -> next.put(id, new Grant(id, titles.stream().sorted().toList(), global.contains(id))));
        List<Grant> visible = next.values().stream().sorted((left, right) -> left.id().compareTo(right.id())).toList();
        boolean scopeChanged = next.values().stream().anyMatch(grant -> supported.containsKey(grant.id()) && supported.get(grant.id()).global() != grant.global());
        supported.forEach(next::putIfAbsent);
        if (next.size() > 1024) throw new IllegalArgumentException("Too Many Agent Grants");
        choices = visible;
        if (next.equals(supported)) return;
        if (scopeChanged) fence.begin();
        try {
            supported = Map.copyOf(next);
            if (scopeChanged) changed();
            else { resident = null; granted.clear(); }
        } finally {
            if (scopeChanged) fence.end();
        }
    }

    public synchronized List<Grant> choices() {
        return choices;
    }

    public synchronized Principal principal() {
        refresh();
        return principal;
    }

    public synchronized Set<String> grants(String targetId) {
        refresh();
        if (principal == null || targetId == null || !targetId.isEmpty() && !owned.test(targetId)) return Set.of();
        return granted.computeIfAbsent(targetId, target -> supported.values().stream()
                .filter(grant -> grant.global() == target.isEmpty() && !revoked.getOrDefault(target, Set.of()).contains(grant.id()))
                .map(Grant::id).collect(Collectors.toUnmodifiableSet()));
    }

    public synchronized boolean owns(String targetId) {
        refresh();
        return principal != null && targetId != null && !targetId.isEmpty() && owned.test(targetId);
    }

    public synchronized void grant(Principal expected, String targetId, String grantId, boolean enabled) {
        refresh();
        if (principal == null || !principal.equals(expected)) throw new IllegalStateException("The Authenticated Session Changed");
        Grant grant = supported.get(grantId);
        if (grant == null) throw new IllegalArgumentException("This Grant Is Not Contributed By An Agent Capability");
        if (targetId == null || grant.global() != targetId.isEmpty() || !targetId.isEmpty() && !owned.test(targetId)) {
            throw new IllegalArgumentException("Select A Registered Server For This Grant");
        }
        if (!enabled && !revoked.containsKey(targetId) && revoked.size() >= 4097) throw new IllegalStateException("Agent Consent Has Reached Its Target Limit");
        Set<String> next = new LinkedHashSet<>(revoked.getOrDefault(targetId, Set.of()));
        if (enabled ? !next.remove(grantId) : !next.add(grantId)) return;
        fence.begin();
        try {
            if (next.isEmpty()) revoked.remove(targetId);
            else revoked.put(targetId, Set.copyOf(next));
            changed();
        } finally {
            fence.end();
        }
    }

    @Override
    public synchronized Identity identity() {
        refresh();
        if (principal == null) throw new IllegalStateException("Sign In To Use Agents");
        if (principal.deadlineNanos() == AuthorityFence.NO_DEADLINE_NANOS) {
            throw new IllegalStateException("The Agent Host Does Not Provide A Monotonic Authentication Deadline");
        }
        if (resident == null) {
            resident = new Identity(principal.userId(), principal.sessionId() + ":" + revision, "local-consent-v2:" + revision, supported.keySet(), principal.deadlineNanos());
        }
        return resident;
    }

    @Override
    public Set<String> grants(AgentContext context, AgentTarget target) {
        context.authority().requireCurrent();
        String targetId = target == null ? "" : target.id();
        if (target != null && !target.equals(context.target(targetId))) throw new AgentException(AgentResult.Status.STALE, "Agent Target Changed");
        Set<String> result;
        synchronized (this) {
            if (resident == null || principal == null || !principal.userId().equals(context.userId())
                    || !resident.grantRevision().equals(context.stamp().grantRevision()) || !resident.policyRevision().equals(context.stamp().policyRevision())) {
                throw new AgentException(AgentResult.Status.STALE, "Agent Consent Changed");
            }
            result = granted.computeIfAbsent(targetId, id -> supported.values().stream()
                    .filter(grant -> grant.global() == id.isEmpty() && !revoked.getOrDefault(id, Set.of()).contains(grant.id()))
                    .map(Grant::id).collect(Collectors.toUnmodifiableSet()));
        }
        context.authority().requireCurrent();
        return result;
    }

    @Override
    public synchronized AgentAuthority.Decision authorize(AgentContext context, AgentCapability capability, AgentTarget target, AgentInvocation invocation) {
        refresh();
        if (principal == null || !principal.userId().equals(context.userId())) return AgentAuthority.Decision.deny("Sign In To Use Agents");
        Identity live = identity();
        if (!live.grantRevision().equals(context.stamp().grantRevision()) || !live.policyRevision().equals(context.stamp().policyRevision())) {
            return AgentAuthority.Decision.deny("Agent Consent Changed");
        }
        String targetId = target == null ? "" : target.id();
        if (target != null && (!target.equals(context.target(targetId)) || !owned.test(targetId))) {
            return AgentAuthority.Decision.deny("This Selected Server Has No Owner Binding");
        }
        if (!grants(targetId).containsAll(capability.requiredGrants())) {
            return AgentAuthority.Decision.deny("Allow The Exact Action For This Target In Agents");
        }
        return AgentAuthority.Decision.allow();
    }

    @Override
    public synchronized AgentAuthority.Decision inspectTask(AgentContext context, AgentCapability capability, AgentTarget target, AgentInvocation invocation) {
        refresh();
        if (!context.authority().current()) return AgentAuthority.Decision.deny("Agent Authority Changed");
        if (principal == null || !principal.userId().equals(context.userId())) return AgentAuthority.Decision.deny("Sign In To Use Agents");
        Identity live = identity();
        if (!live.grantRevision().equals(context.stamp().grantRevision()) || !live.policyRevision().equals(context.stamp().policyRevision())) {
            return AgentAuthority.Decision.deny("Agent Consent Changed");
        }
        String targetId = target == null ? "" : target.id();
        if (target != null && (!target.equals(context.target(targetId)) || !taskOwned.test(targetId))) {
            return AgentAuthority.Decision.deny("This Selected Server Has No Owner Binding");
        }
        if (!grants(context, target).containsAll(capability.requiredGrants())) {
            return AgentAuthority.Decision.deny("Allow The Exact Action For This Target In Agents");
        }
        return context.authority().current() ? AgentAuthority.Decision.allow() : AgentAuthority.Decision.deny("Agent Authority Changed");
    }

    private void refresh() {
        Principal next = principals.get();
        if (Objects.equals(next, principal)) return;
        if (next != null && principal != null && next.userId().equals(principal.userId()) && next.sessionId().equals(principal.sessionId())
                && principal.deadlineNanos() != AuthorityFence.NO_DEADLINE_NANOS && next.deadlineNanos() != AuthorityFence.NO_DEADLINE_NANOS
                && next.deadlineNanos() - principal.deadlineNanos() >= 0) {
            principal = next;
            resident = null;
            return;
        }
        fence.begin();
        if (connectionFence != fence) connectionFence.begin();
        try {
            if (next == null || principal == null || !next.userId().equals(principal.userId()) || !next.sessionId().equals(principal.sessionId())) revoked.clear();
            principal = next;
            residentConnection = null;
            changed();
        } finally {
            try { if (connectionFence != fence) connectionFence.end(); }
            finally { fence.end(); }
        }
    }

    private void changed() {
        revision++;
        resident = null;
        granted.clear();
    }
}
