package redxax.oxy.remotely.servers.sync;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.rebase.backend.BackendFeature;
import restudio.rebase.backend.ExecutionProvider;
import restudio.rebase.backend.ExecutionStatus;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.impl.LocalHostFileSystem;
import restudio.rebase.content.TreeCommit;
import restudio.rebase.content.jvm.BackendSyncTarget;
import restudio.rebase.content.jvm.SyncLinkConfig;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceState;
import restudio.rescreen.platform.Async;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DesktopServerContentSyncTest {
    @Test
    void settlesPersistedOriginalOperationAfterReconnectAndRestartsServer(@TempDir Path root) throws Exception {
        Path target = Files.createDirectory(root.resolve("server"));
        Path links = root.resolve("links.json");
        String operation = UUID.randomUUID().toString();
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger restarts = new AtomicInteger();
        var execution = new ExecutionProvider() {
            @Override public CompletableFuture<String> startServer() {
                restarts.incrementAndGet();
                return CompletableFuture.completedFuture("started");
            }
            @Override public CompletableFuture<Void> stopServer() { throw new AssertionError("The Server Is Already Stopped"); }
            @Override public CompletableFuture<Void> killServer() { throw new AssertionError("Unexpected Kill"); }
            @Override public CompletableFuture<Void> sendCommand(String command) { throw new AssertionError("Unexpected Command"); }
            @Override public CompletableFuture<ExecutionStatus> getStatus() {
                return CompletableFuture.completedFuture(new ExecutionStatus(InstanceState.STOPPED, false, ""));
            }
        };
        var commit = new TreeCommit() {
            @Override public Async<CommitReceipt> commit(CommitRequest request) { throw new AssertionError("The Original Commit Must Not Be Resubmitted"); }
            @Override public Async<CommitReceipt> status(String id) {
                assertEquals(operation, id);
                reads.incrementAndGet();
                return Async.completed(new CommitReceipt(id, Guarantee.TARGET_JOURNALED, State.COMMITTED, ""));
            }
        };
        try (var backend = new ServerBackend() {
            private volatile boolean connected;

            @Override public void connect() { connected = true; }
            @Override public void disconnect() { connected = false; }
            @Override public boolean isConnected() { return connected; }
            @Override public FileSystemProvider getFileSystem() { return LocalHostFileSystem.device(); }
            @Override public ExecutionProvider getExecution() { return execution; }
            @Override public <T extends BackendFeature> Optional<T> getFeature(Class<T> feature) {
                return feature.isInstance(commit) ? Optional.of(feature.cast(commit)) : Optional.empty();
            }
            @Override public <T extends BackendFeature> void registerFeature(Class<T> feature, T implementation) {
                throw new UnsupportedOperationException();
            }
        }) {
            var managed = new Instance("Fixture", "1.21.4", target.toString()) {
                @Override public ServerBackend getBackend() { return backend; }
                @Override public ServerBackend currentBackend() { return backend; }
            };
            String server = managed.getInstanceId();
            var config = SyncLinkConfig.trackedPack("fixture", "Fixture Pack");
            JsonObject initial = new JsonObject();
            initial.add(server, JsonParser.parseString(config.toJson()));
            Files.writeString(links, initial.toString());
            try (var service = new DesktopServerContentSyncService(links, root, new DesktopRelaunchedInstanceDiscovery(List.of()))) {
                assertTrue(service.providerFor(managed).available());
                var find = DesktopServerContentSyncService.class.getDeclaredMethod("stateFor", String.class);
                find.setAccessible(true);
                var state = find.invoke(service, server);
                var remember = DesktopServerContentSyncService.class.getDeclaredMethod("rememberCommit", state.getClass(),
                        BackendSyncTarget.class, String.class, boolean.class, String.class);
                remember.setAccessible(true);
                remember.invoke(service, state, new BackendSyncTarget(server, backend, target), operation, true, "applied-revision");
                assertEquals(operation, storedLink(links, server).getAsJsonObject("pendingCommit").get("operationId").getAsString());
                assertEquals(0, reads.get());
            }
            try (var service = new DesktopServerContentSyncService(links, root, new DesktopRelaunchedInstanceDiscovery(List.of()))) {
                var provider = service.providerFor(managed);
                var settled = new CompletableFuture<Void>();
                provider.addListener(snapshot -> {
                    if (restarts.get() == 1) settled.complete(null);
                });
                backend.connect();
                settled.get(15, TimeUnit.SECONDS);
                var stored = storedLink(links, server);
                assertFalse(stored.has("pendingCommit"));
                assertEquals("applied-revision", stored.get("lastSyncedRevision").getAsString());
                assertEquals(1, reads.get());
                assertEquals(1, restarts.get());
            }
        }
    }

    private static JsonObject storedLink(Path file, String server) throws Exception {
        return JsonParser.parseString(Files.readString(file)).getAsJsonObject().getAsJsonObject(server);
    }
}
