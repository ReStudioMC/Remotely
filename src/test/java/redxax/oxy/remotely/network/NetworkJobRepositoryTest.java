package redxax.oxy.remotely.network;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redxax.oxy.remotely.DesktopRemotelyPaths;
import restudio.rebase.instance.Instance;
import restudio.rescreen.platform.TaskScheduler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NetworkJobRepositoryTest {
    @TempDir
    Path directory;

    @Test
    void roundTripsJobWithoutConfigurationContents() throws Exception {
        NetworkDefinition network = NetworkValidatorTest.validNetwork();
        NetworkReconciliationPlan plan = new NetworkReconciliationPlan("", network.networkId(), network.revision(), 0, List.of(), List.of());
        NetworkJobDocument document = new NetworkJobDocument(new NetworkConfigDocumentKey(network.proxyInstanceId(), "velocity.toml"), 0, true, "original-hash", "desired-hash", NetworkJobDocumentState.APPLIED);
        NetworkJob job = NetworkJob.create(plan, NetworkJobType.RECONCILE, "Test").prepared(List.of(document)).startingAttempt();
        NetworkJobRepository repository = new NetworkJobRepository(directory);

        repository.save(job);
        NetworkJob loaded = repository.loadAll().getFirst();

        assertEquals(job, loaded);
        String persisted = Files.readString(repository.getDirectory().resolve(job.jobId() + ".json"));
        assertFalse(persisted.contains("forwarding-secret"));
        assertTrue(persisted.contains("desired-hash"));
    }

    @Test
    void interruptsAbandonedJobsOnlyAfterTheOwnerExits() {
        NetworkDefinition network = NetworkValidatorTest.validNetwork();
        NetworkReconciliationPlan plan = new NetworkReconciliationPlan("", network.networkId(), network.revision(), 0, List.of(), List.of());
        NetworkJob job = NetworkJob.create(plan, NetworkJobType.RECONCILE, "Test").prepared(List.of()).startingAttempt();
        NetworkLifecycleJob start = NetworkLifecycleJob.create(network, NetworkLifecycleOperation.START, "Test", List.of()).startingAttempt();
        NetworkJobManager manager;
        NetworkLifecycleJobManager lifecycle;
        try (var lease = new NetworkJobOwnership(directory).tryAcquire(network.networkId())) {
            new NetworkJobRepository(directory).save(job);
            new NetworkLifecycleJobRepository(directory).save(start);
            manager = new NetworkJobManager(directory, new NetworkConfigurationTransaction());
            lifecycle = new NetworkLifecycleJobManager(directory);
            assertEquals(job, manager.getJob(job.jobId()).orElseThrow());
            assertEquals(start, lifecycle.getJob(start.jobId()).orElseThrow());
        }

        assertEquals(NetworkJobStatus.INTERRUPTED, manager.getJob(job.jobId()).orElseThrow().status());
        assertEquals(NetworkLifecycleStatus.INTERRUPTED, lifecycle.getJob(start.jobId()).orElseThrow().status());
    }

    @Test
    void persistsSecretRotationRecoveryReferencesWithoutSecretValue() throws Exception {
        NetworkDefinition network = NetworkValidatorTest.validNetwork();
        NetworkReconciliationPlan plan = new NetworkReconciliationPlan("", network.networkId(), network.revision() + 1, 0, List.of(), List.of());
        NetworkJob job = NetworkJob.create(plan, NetworkJobType.ROTATE_SECRET, "Security", Map.of("network", "candidate", "oldSecretReference", "old-reference", "newSecretReference", "new-reference"));
        NetworkJobRepository repository = new NetworkJobRepository(directory);

        repository.save(job);
        NetworkJob loaded = repository.loadAll().getFirst();

        assertEquals(NetworkJobType.ROTATE_SECRET, loaded.type());
        assertEquals("new-reference", loaded.context().get("newSecretReference"));
        assertFalse(Files.readString(repository.getDirectory().resolve(job.jobId() + ".json")).contains("generated-secret-value"));
    }

    @Test
    void persistsExactSshFinalizationIdentityWithUnsetCredentials() {
        NetworkDefinition network = NetworkValidatorTest.validNetwork();
        NetworkReconciliationPlan plan = new NetworkReconciliationPlan("", network.networkId(), network.revision(), 0, List.of(), List.of());
        NetworkJob job = NetworkJob.create(plan, NetworkJobType.DELETE, "Test", Map.of("operation", "dissolve"))
                .withStatus(NetworkJobStatus.SUCCEEDED, "Completed");
        new NetworkJobRepository(directory).save(job);
        NetworkJobManager manager = new NetworkJobManager(directory, new NetworkConfigurationTransaction());

        Map<String, String> credentials = new LinkedHashMap<>(Map.of("host", "example.invalid"));
        credentials.put("password", null);
        var member = new NetworkJobManager.FinalizationMember("server", "/server", "REMOTE", "SSH", credentials, "", "", 0, false, true);
        var state = new NetworkJobManager.FinalizationState(null, List.of(member));
        manager.completeFinalization(manager.prepareFinalization(job, state));
        credentials.remove("password");

        NetworkJobManager reopened = new NetworkJobManager(directory, new NetworkConfigurationTransaction());
        var changed = new NetworkJobManager.FinalizationMember("server", "/server", "REMOTE", "SSH", credentials, "", "", 0, false, true);
        assertTrue(member.credentials().containsKey("password"));
        assertTrue(reopened.prepareFinalization(job, state).completed());
        assertFalse(reopened.prepareFinalization(job, new NetworkJobManager.FinalizationState(null, List.of(changed))).completed());
    }

    @Test
    void recoversOldDissolvesWithoutClearingNewOwnersOrBlockingIndependentJobs() throws Exception {
        Instance moved = new Instance("Proxy", "1.21.8", directory.resolve("proxy").toString());
        Instance stale = new Instance("Lobby", "1.21.8", directory.resolve("lobby").toString());
        Instance unknown = new Instance("Unknown", "1.21.8", directory.resolve("unknown").toString());
        Properties copied = new Properties();
        copied.setProperty("name", "Unknown Copy");
        copied.setProperty("version", unknown.getVersionId());
        copied.setProperty("path", directory.resolve("unknown-copy").toString());
        copied.setProperty("instanceId", unknown.getInstanceId());
        Instance copy = Instance.load(copied);
        NetworkMember proxy = NetworkMember.proxy(moved.getInstanceId(), 25565);
        NetworkMember lobby = new NetworkMember(stale.getInstanceId(), UUID.randomUUID().toString(), "lobby", NetworkMemberRole.LOBBY, "local", "127.0.0.1", 25566, 0, false);
        NetworkDefinition base = NetworkDefinition.create("Current", moved.getInstanceId(), NetworkForwardingPolicy.secureDefault("current-secret"),
                List.of(NetworkEntryPoint.primary(25565)), List.of(proxy, lobby));
        RoutingGroup fallback = new RoutingGroup("fallback", "Fallback", RoutingStrategy.ORDERED, List.of(lobby.nodeId()), Map.of(), "", Set.of(), "");
        NetworkDefinition current = new NetworkDefinition(base.schemaVersion(), base.networkId(), base.name(), base.revision(), base.proxyInstanceId(),
                base.desiredState(), base.forwarding(), base.entryPoints(), base.members(), List.of(fallback), base.syncRealms(),
                NetworkRuntimePolicy.disabled(), base.features(), base.createdAt(), base.updatedAt());
        Path data = DesktopRemotelyPaths.dataDir(directory);
        new NetworkRepository(data).save(current);
        String oldNetworkId = UUID.randomUUID().toString();
        moved.bindNetwork(current.networkId(), proxy.nodeId(), current.revision());
        stale.bindNetwork(oldNetworkId, UUID.randomUUID().toString(), 1);
        unknown.bindNetwork(UUID.randomUUID().toString(), UUID.randomUUID().toString(), 1);
        NetworkJob completed = NetworkJob.create(new NetworkReconciliationPlan("", oldNetworkId, 1, 0, List.of(), List.of()), NetworkJobType.DELETE, "Test",
                Map.of("operation", "dissolve", "memberIds", moved.getInstanceId() + "," + stale.getInstanceId())).withStatus(NetworkJobStatus.SUCCEEDED, "Completed");
        NetworkJob conflict = NetworkJob.create(new NetworkReconciliationPlan("", UUID.randomUUID().toString(), 1, 0, List.of(), List.of()), NetworkJobType.DELETE, "Test",
                Map.of("operation", "dissolve", "memberIds", unknown.getInstanceId())).withStatus(NetworkJobStatus.SUCCEEDED, "Completed", () -> completed.updatedAt() + 1);
        NetworkJobRepository jobs = new NetworkJobRepository(data);
        jobs.save(completed);
        jobs.save(conflict);
        DesktopNetworkManager manager = new DesktopNetworkManager(directory, TaskScheduler.direct());
        List<String> cleaned = new ArrayList<>();
        var secrets = DesktopNetworkManager.class.getDeclaredField("secretStore");
        secrets.setAccessible(true);
        secrets.set(manager, new NetworkSecretStore() {
            @Override public void deleteEnrollmentToken(String networkId, String nodeId) { cleaned.add(networkId); }
            @Override public void deleteRuntimeCredential(String networkId, String nodeId) { cleaned.add(networkId); }
        });
        try {
            List<Instance> instances = List.of(moved, stale, unknown, copy);
            assertThrows(IllegalStateException.class, () -> manager.recoverCompletedJobs(instances).join());
            assertEquals(current.networkId(), moved.getNetworkId());
            assertEquals(proxy.nodeId(), moved.getNetworkNodeId());
            assertEquals(oldNetworkId, stale.getNetworkId());
            assertEquals(current, manager.getNetworkForInstance(stale.getInstanceId()).orElseThrow());
            assertEquals(List.of(oldNetworkId, oldNetworkId), cleaned);
            NetworkJob saved = jobs.loadAll().stream().filter(job -> job.jobId().equals(completed.jobId())).findFirst().orElseThrow();
            assertTrue(saved.context().containsKey("metadataFinalizationV1"));
            assertThrows(IllegalStateException.class, () -> manager.recoverCompletedJobs(instances).join());
            assertEquals(List.of(oldNetworkId, oldNetworkId), cleaned);
            assertEquals(conflict, jobs.loadAll().stream().filter(job -> job.jobId().equals(conflict.jobId())).findFirst().orElseThrow());
            List<NetworkValidationIssue> issues = manager.reconcileInstanceBindings(List.of(unknown, copy));
            assertTrue(issues.stream().anyMatch(issue -> issue.code().equals("binding.identity.ambiguous") && issue.subject().equals(unknown.getInstanceId())));
            assertTrue(unknown.isNetworkMember());
            assertFalse(copy.isNetworkMember());
        } finally {
            manager.close();
        }

        Files.delete(jobs.getDirectory().resolve(conflict.jobId() + ".json"));
        List<Instance> inventory = List.of(moved, stale, unknown);
        AtomicInteger inventoryReads = new AtomicInteger();
        var observedInventory = new AbstractCollection<Instance>() {
            @Override public Iterator<Instance> iterator() {
                inventoryReads.incrementAndGet();
                return inventory.iterator();
            }
            @Override public int size() { return inventory.size(); }
        };
        DesktopNetworkManager reopened = new DesktopNetworkManager(directory, TaskScheduler.direct());
        try {
            reopened.recoverCompletedJobs(observedInventory).join();
            assertEquals(0, inventoryReads.get());
        } finally {
            reopened.close();
        }
    }
}
