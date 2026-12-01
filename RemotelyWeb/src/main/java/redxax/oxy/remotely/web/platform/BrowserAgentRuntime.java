package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.agent.RemotelyAgentStore;
import redxax.oxy.remotely.agent.resync.ReSyncAgentContributions;
import restudio.rebase.agent.AgentService;
import restudio.rebase.agent.AgentClient;
import restudio.rebase.agent.AgentPackStore;
import restudio.rebase.agent.InProcessAgentClient;
import restudio.rebase.agent.AgentThreadStore;
import redxax.oxy.remotely.data.flow.ReSyncAccess;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import restudio.rescreen.platform.Async;
import java.util.function.BooleanSupplier;
import restudio.rebase.agent.catalog.AgentDirectory;
import restudio.rebase.agent.catalog.registry.AcpRegistry;
import restudio.rebase.agent.catalog.registry.AcpRegistryClient;
import restudio.rebase.agent.AgentLaunchSettings;
import restudio.rebase.agent.runtime.AgentConsent;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.files.AgentFileRegistry;
import restudio.rebase.agent.server.AgentServerRegistry;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

public final class BrowserAgentRuntime {
    public static final String HOST_UNAVAILABLE = "A Hosted ACP Agent Host Has Not Been Configured. This Browser Cannot Start A Local Agent Process";
    private static final MissingHost TARGETS = new MissingHost();
    private static Admission principalAdmission;
    private static AgentConsent.Principal admittedPrincipal;
    private static String principalExpiry;
    private record Admission(String authority, String subject, String ticket) {}

    private BrowserAgentRuntime() {
    }

    public static AgentClient create(RemotelyClient client) {
        Objects.requireNonNull(client, "client");
        RemotelyAgentStore store = new RemotelyAgentStore(client.getComposition().configManager());
        AgentConsent access = new AgentConsent(BrowserAgentRuntime::principal, id -> false);
        AgentService.Ports ports = new AgentService.Ports(TARGETS, TARGETS, client.getComposition().scheduler(), id -> null, ReSyncAgentContributions.from(new ReSyncAccess() {
            @Override public ReSyncFlowClient current(String id) { return null; }
            @Override public String unavailableReason(String id) { return HOST_UNAVAILABLE; }
            @Override public Async<ReSyncFlowClient> acquire(String id, BooleanSupplier admission) {
                return Async.failed(new UnsupportedOperationException(HOST_UNAVAILABLE));
            }
        }), access);
        BrowserAcpRegistryTransport transport = new BrowserAcpRegistryTransport();
        AcpRegistry registry = new AcpRegistry(new AcpRegistryClient(transport, client.getComposition().scheduler(),
                transport.availability(), AcpRegistryClient.TransportPolicy.BOUNDED_CANCELLABLE_NO_REDIRECT), client.getComposition().scheduler(), "browser");
        AgentLaunchSettings profiles = new AgentLaunchSettings(store, client.getComposition().scheduler());
        AgentDirectory directory = new AgentDirectory(profiles, List.of(AgentDirectory.unavailableProvider("desktop-installed", HOST_UNAVAILABLE), registry), AgentDirectory.unavailableHost(HOST_UNAVAILABLE), client.getHost()::execute);
        profiles.bind(directory);
        AgentService service = AgentService.unavailable("remotely", "acp-platform-v1", AgentContext.Runtime.BROWSER, ports,
                HOST_UNAVAILABLE, client.getHost()::execute, directory,
                new AgentThreadStore(store, client.getComposition().scheduler()::execute), () -> {
                    AgentConsent.Principal current = principal();
                    return current == null ? null : new AgentThreadStore.Owner(current.userId(), BrowserLaunchSession.backendOrigin() + "/api");
                });
        service.own(transport);
        return InProcessAgentClient.owning(service, new AgentPackStore(store));
    }

    private static AgentConsent.Principal principal() {
        if (!BrowserLaunchSession.authenticated()) return admit(false, "", "", "", "", 0, 0);
        BrowserLaunchSession.Metadata metadata = BrowserLaunchSession.metadata();
        return admit(BrowserLaunchSession.authenticated(), BrowserLaunchSession.authorityKey(), metadata.subjectId(), metadata.ticket(), metadata.expiresAt(),
                System.currentTimeMillis(), System.nanoTime());
    }

    static synchronized AgentConsent.Principal admit(boolean authenticated, String authority, String subject, String ticket,
                                                      String expiresAt, long wallMillis, long nowNanos) {
        if (!authenticated || subject == null || subject.isBlank() || authority == null || authority.isBlank() || ticket == null || ticket.isBlank()) {
            principalAdmission = null;
            principalExpiry = null;
            admittedPrincipal = null;
            return null;
        }
        Admission next = new Admission(authority, subject, ticket);
        if (next.equals(principalAdmission)) {
            if (admittedPrincipal == null || AuthorityFence.remainingNanos(admittedPrincipal.deadlineNanos(), nowNanos) <= 0) {
                admittedPrincipal = null;
                return null;
            }
            if (!Objects.equals(principalExpiry, expiresAt)) {
                principalExpiry = expiresAt;
                long changed = deadline(expiresAt, wallMillis, nowNanos);
                long remaining = AuthorityFence.remainingNanos(changed, nowNanos);
                if (remaining <= 0) admittedPrincipal = null;
                else if (remaining < AuthorityFence.remainingNanos(admittedPrincipal.deadlineNanos(), nowNanos)) {
                    admittedPrincipal = new AgentConsent.Principal(subject, authority, changed);
                }
            }
            return admittedPrincipal;
        }
        principalAdmission = next;
        principalExpiry = expiresAt;
        admittedPrincipal = null;
        long deadline = deadline(expiresAt, wallMillis, nowNanos);
        if (deadline == AuthorityFence.NO_DEADLINE_NANOS) return null;
        admittedPrincipal = new AgentConsent.Principal(subject, authority, deadline);
        return admittedPrincipal;
    }

    static long deadline(String expiresAt, long wallMillis, long nowNanos) {
        try {
            long remainingMillis = Math.subtractExact(Instant.parse(expiresAt).toEpochMilli(), wallMillis);
            if (remainingMillis <= 0) return AuthorityFence.NO_DEADLINE_NANOS;
            long remainingNanos = Math.multiplyExact(Math.min(remainingMillis, AuthorityFence.MAX_LIFETIME_NANOS / 1000000), 1000000);
            long deadline = nowNanos + remainingNanos;
            return deadline == AuthorityFence.NO_DEADLINE_NANOS ? AuthorityFence.NO_DEADLINE_NANOS : deadline;
        } catch (RuntimeException invalid) { return AuthorityFence.NO_DEADLINE_NANOS; }
    }

    private static final class MissingHost implements AgentServerRegistry, AgentFileRegistry {
        private final Snapshot snapshot = new Snapshot("hosted-agent-owner-unavailable-v1", List.of());

        @Override
        public Snapshot snapshot() {
            return snapshot;
        }

        @Override
        public Target resolve(String serverId) {
            return null;
        }

        @Override
        public List<Root> roots(String targetId) {
            return List.of();
        }

        @Override
        public Root resolve(String targetId, String rootId) {
            return null;
        }
    }
}
