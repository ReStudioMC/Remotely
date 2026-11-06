package redxax.oxy.remotely.session;

import redxax.oxy.remotely.util.BrowserSafeState;
import restudio.rebase.collaboration.CollaborationAccess.Grant;
import restudio.rebase.collaboration.CollaborationAccess.Scope;
import restudio.rebase.collaboration.CollaborationAccess.Stamp;

import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Predicate;

public class TerminalSessionManager {
    public record ViewId(String value) {
        public ViewId {
            if (value == null || value.isBlank()) throw new IllegalArgumentException("Terminal View Is Missing");
        }

        public static ViewId create() { return new ViewId(UUID.randomUUID().toString()); }
    }

    public record TerminalPartition(String composition, List<String> source, Stamp grant, Set<String> permissions,
                                    List<Scope> scopes, boolean owner, boolean review) {
        public TerminalPartition {
            Objects.requireNonNull(composition);
            source = List.copyOf(source);
            permissions = Set.copyOf(permissions);
            scopes = List.copyOf(scopes);
        }

        public static TerminalPartition selected(String composition, List<String> source) {
            return new TerminalPartition(composition, source, null, Set.of(), List.of(), false, false);
        }

        public boolean matches(Grant value) {
            return value != null && Objects.equals(grant, value.stamp()) && permissions.equals(value.permissions())
                    && scopes.equals(value.scopes()) && owner == value.owner() && review == value.reviewRequired();
        }

        public Predicate<Grant> matcher() {
            return new Predicate<>() {
                private volatile Match result;

                @Override
                public boolean test(Grant value) {
                    Match cached = result;
                    if (cached != null && cached.grant() == value) return cached.matches();
                    boolean matched = TerminalPartition.this.matches(value);
                    result = new Match(value, matched);
                    return matched;
                }
            };
        }

        private record Match(Grant grant, boolean matches) { }

        public static TerminalPartition guest(Grant grant) {
            Objects.requireNonNull(grant);
            return new TerminalPartition("guest", List.of(), grant.stamp(), grant.permissions(), grant.scopes(), grant.owner(), grant.reviewRequired());
        }
    }

    public record TargetStamp(TerminalPartition securityPartition, String target, String associationGeneration) {
        public TargetStamp {
            Objects.requireNonNull(securityPartition, "Admitted Terminal Partition Is Missing");
            if (target == null || target.isBlank() || associationGeneration == null || associationGeneration.isBlank()) {
                throw new IllegalArgumentException("Admitted Terminal Target Is Missing");
            }
        }
    }

    private static final int MAX_VIEWS = 128;
    private final Map<ViewId, ViewLease> views = BrowserSafeState.map();
    private final Map<TargetStamp, TerminalObservation> observations = BrowserSafeState.map();
    private final TerminalSessionLifecycle lifecycle;

    public TerminalSessionManager() { this(TerminalSessionLifecycle.browser()); }

    public TerminalSessionManager(TerminalSessionLifecycle lifecycle) {
        this.lifecycle = lifecycle == null ? TerminalSessionLifecycle.browser() : lifecycle;
    }

    public synchronized List<TerminalSession> sessions() {
        return views.values().stream().map(view -> view.session).toList();
    }

    public ViewLease acquire(ViewId id, TargetStamp stamp, Object instance, String localId) {
        TerminalObservation previous;
        synchronized (this) { previous = observations.get(stamp); }
        if (previous != null && previous.bound() && !previous.current()) retire(stamp, previous);
        return acquireCurrent(id, stamp, instance, localId);
    }

    private synchronized ViewLease acquireCurrent(ViewId id, TargetStamp stamp, Object instance, String localId) {
        Objects.requireNonNull(id);
        Objects.requireNonNull(stamp);
        ViewLease existing = views.get(id);
        if (existing != null) {
            if (!existing.stamp.equals(stamp)) throw new IllegalStateException("Terminal View Target Changed");
            existing.session.setInstance(instance);
            return existing;
        }
        if (views.size() >= MAX_VIEWS) throw new IllegalStateException("Too Many Terminal Views");
        TerminalObservation observation = observations.computeIfAbsent(stamp, key -> new TerminalObservation(key, instance, retired -> retire(key, retired)));
        TerminalSession session = new TerminalSession(id, instance, localId);
        ViewLease lease = new ViewLease(id, stamp, session, observation);
        session.setLease(lease);
        observation.retain(session);
        views.put(id, lease);
        return lease;
    }

    public void retire(TargetStamp stamp) {
        ArrayList<ViewLease> retired;
        synchronized (this) {
            retired = new ArrayList<>(views.values().stream().filter(view -> view.stamp.equals(stamp)).toList());
        }
        retired.forEach(ViewLease::close);
    }

    private void retire(TargetStamp stamp, TerminalObservation observation) {
        ArrayList<ViewLease> retired;
        synchronized (this) {
            if (observations.get(stamp) != observation) return;
            retired = new ArrayList<>(views.values().stream().filter(view -> view.observation == observation).toList());
        }
        retired.forEach(ViewLease::close);
    }

    public void shutdown(Object instance) {
        ArrayList<TargetStamp> retired;
        synchronized (this) {
            retired = new ArrayList<>(views.values().stream().filter(view -> view.session.getInstance() == instance).map(view -> view.stamp).distinct().toList());
        }
        retired.forEach(this::retire);
    }

    public void shutdownAll() {
        ArrayList<ViewLease> retired;
        synchronized (this) { retired = new ArrayList<>(views.values()); }
        retired.forEach(ViewLease::close);
    }

    public final class ViewLease implements AutoCloseable {
        private final ViewId id;
        private final TargetStamp stamp;
        private final TerminalSession session;
        private final TerminalObservation observation;
        private volatile boolean closed;

        private ViewLease(ViewId id, TargetStamp stamp, TerminalSession session, TerminalObservation observation) {
            this.id = id;
            this.stamp = stamp;
            this.session = session;
            this.observation = observation;
        }

        public TerminalSession session() { return session; }
        public TerminalObservation observation() { return observation; }
        public boolean current() { return !closed && observation.current(); }

        @Override
        public void close() {
            boolean last;
            synchronized (TerminalSessionManager.this) {
                if (closed) return;
                closed = true;
                views.remove(id, this);
                last = observation.release(session);
                if (last) observations.remove(stamp, observation);
            }
            try {
                if (last) observation.close();
                else observation.refreshOutput();
            } finally {
                try { session.cleanup(); }
                finally {
                    try { if (session.getTerminalWidget() != null) session.getTerminalWidget().shutdown(); }
                    finally { lifecycle.cleanup(session); }
                }
            }
        }
    }
}
