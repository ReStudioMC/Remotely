package redxax.oxy.remotely.data.flow;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient.CoreGraphListSubscription;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient.CoreGraphResourceSubscription;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlowManagerLifecycleGuardTest {
    @Test
    void retiringAnOlderManagerCannotClearThePublishedOwner(@TempDir Path stateRoot) throws Exception {
        FlowManager older = new FlowManager(null, null, null, DesktopReSyncStorage.fromKey(stateRoot.resolve("older")));
        older.install();
        FlowManager newer = new FlowManager(null, null, null, DesktopReSyncStorage.fromKey(stateRoot.resolve("newer")));
        newer.install();

        assertSame(newer, FlowManager.getInstance());
        assertDoesNotThrow(older::shutdown);
        assertSame(newer, FlowManager.getInstance());
        assertDoesNotThrow(newer::shutdown);
        assertNull(FlowManager.getInstance());

    }

    @Test
    void shutdownFromActiveUiEffectFailsBeforeLifecycleMutation() {
        assertThrows(IllegalStateException.class, () -> FlowManager.requireExternalShutdown(1));
        assertDoesNotThrow(() -> FlowManager.requireExternalShutdown(0));
    }

    @Test
    void shutdownLeavesUnchangedCreationRecoveryDataInReadOnlyStorage() throws Exception {
        ReSyncStorage storage = new ReSyncStorage() {
            @Override
            public String read(String key) {
                return "{\"schemaVersion\":4,\"generation\":7,\"entries\":[]}";
            }

            @Override
            public void write(String key, String value) {
                throw new IllegalStateException("Read-only creation journal");
            }

            @Override
            public void remove(String key) {
                throw new IllegalStateException("Read-only creation journal");
            }
        };
        FlowManager unloaded = new FlowManager(null, null, null, storage);
        assertDoesNotThrow(unloaded::shutdown);

        FlowManager loaded = new FlowManager(null, null, null, storage);
        Method load = FlowManager.class.getDeclaredMethod("loadCreationJournalFromDisk");
        load.setAccessible(true);
        load.invoke(loaded);
        assertDoesNotThrow(loaded::shutdown);
    }

    @Test
    void shutdownAttemptsAllSubscriptionsAndRetriesFailedCleanup() throws Exception {
        FlowManager manager = new FlowManager(null, null);
        AtomicInteger failingCloseCount = new AtomicInteger();
        AtomicInteger successfulCloseCount = new AtomicInteger();
        addSubscription(manager, "a", () -> {
            if (failingCloseCount.getAndIncrement() == 0) {
                throw new IllegalStateException("first close failed");
            }
        });
        addSubscription(manager, "b", successfulCloseCount::incrementAndGet);

        RuntimeException failure = assertThrows(RuntimeException.class, manager::shutdown);

        assertNotNull(failure);
        assertTrue(failure.getSuppressed().length >= 1);
        assertEquals(1, failingCloseCount.get());
        assertEquals(1, successfulCloseCount.get());
        assertDoesNotThrow(manager::shutdown);
        assertEquals(2, failingCloseCount.get());
        assertEquals(1, successfulCloseCount.get());
    }

    private static void addSubscription(FlowManager manager, String serverId,
                                        CoreGraphResourceSubscription subscription) throws Exception {
        Field field = FlowManager.class.getDeclaredField("coreGraphListenerSubscriptions");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> subscriptions = (Map<String, Object>) field.get(manager);
        Class<?> subscriptionType = Class.forName(
            "redxax.oxy.remotely.data.flow.FlowManager$CoreGraphListenerSubscription");
        Constructor<?> constructor = subscriptionType.getDeclaredConstructor(
            ReSyncFlowClient.class, long.class, long.class, CoreGraphResourceSubscription.class, CoreGraphListSubscription.class);
        constructor.setAccessible(true);
        CoreGraphListSubscription listSubscription = () -> {};
        subscriptions.put(serverId, constructor.newInstance(null, 1L, 0L, subscription, listSubscription));
    }
}
