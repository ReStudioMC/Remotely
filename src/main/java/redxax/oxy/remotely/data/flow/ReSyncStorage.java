package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rescreen.platform.KeyValueStore;
import restudio.rescreen.platform.Async;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

public interface ReSyncStorage extends KeyValueStore {
    String MUTATION_RECOVERY_KEY = "mutation-recovery.v1";
    String MUTATION_BODY_PREFIX = "mutation-body.v1.";

    default byte[] readBytes(String key) {
        String value = read(key);
        return value == null ? null : value.getBytes(StandardCharsets.ISO_8859_1);
    }

    default void writeBytes(String key, byte[] value) {
        write(key, value == null ? null : new String(value, StandardCharsets.ISO_8859_1));
    }

    default Async<Void> ready() {
        return Async.completed(null);
    }

    default void retainReadResidency() {
    }

    default void releaseReadResidency() {
    }

    default Object transactionLock() {
        return ProviderState.transactionLock;
    }

    default <T> Async<T> transactionAsync(Supplier<T> work) {
        return Async.supply(() -> {
            synchronized (transactionLock()) {
                requireAccess();
                return work.get();
            }
        });
    }

    default void afterCommit(Runnable action) {
        action.run();
    }

    default void compactMutationBodies(Set<String> retained) {
    }

    default Object mutationStamp(Set<String> bodies) {
        synchronized (transactionLock()) {
            requireAccess();
            long generation = generation();
            String source = mutationValue(read(MUTATION_RECOVERY_KEY), 16777216);
            String legacy = mutationValue(readLegacyMutationJournal(), 16777216);
            List<ProviderState.MutationBody> values = new ArrayList<>();
            long size = source == null ? 0 : source.length();
            for (String key : mutationBodyKeys(bodies)) {
                String value = mutationValue(read(key), 1048576);
                size += value == null ? 0 : value.length();
                if (size > 16777216) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
                values.add(new ProviderState.MutationBody(key, value));
            }
            requireAccess();
            if (generation != generation()) throw new IllegalStateException("Resource Storage Ownership Changed");
            return new ProviderState.MutationStamp(generation, source, legacy, List.copyOf(values));
        }
    }

    private static List<String> mutationBodyKeys(Set<String> bodies) {
        if (bodies.size() > 256) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
        for (String key : bodies) {
            if (key == null || !key.startsWith(MUTATION_BODY_PREFIX) || key.length() > MUTATION_BODY_PREFIX.length() + 36) {
                throw new IllegalStateException("Resource Recovery Storage Body Is Invalid");
            }
        }
        return bodies.stream().sorted().toList();
    }

    private static String mutationValue(String value, int limit) {
        if (value != null && value.length() > limit) throw new IllegalStateException("Resource Recovery Storage Is Too Large");
        return value;
    }

    default void requireMutationStamp(Object expected, Set<String> bodies) {
        if (!Objects.equals(expected, mutationStamp(bodies))) throw new IllegalStateException("Resource Recovery Storage Changed");
    }

    default Object replaceMutationJournal(String value, Object expected, Set<String> observed, Set<String> retained) {
        synchronized (transactionLock()) {
            if (!observed.containsAll(retained)) throw new IllegalStateException("Resource Recovery Storage Evidence Is Invalid");
            requireMutationStamp(expected, observed);
            write(MUTATION_RECOVERY_KEY, value);
            if (expected instanceof ProviderState.MutationStamp before) {
                Object actual = mutationStamp(observed);
                if (!(actual instanceof ProviderState.MutationStamp after) || before.generation() != after.generation()
                        || !Objects.equals(before.legacy(), after.legacy()) || !before.bodies().equals(after.bodies())
                        || !Objects.equals(value, after.source())) throw new IllegalStateException("Resource Recovery Storage Changed");
            }
            return mutationStamp(retained);
        }
    }

    default void compactMutationBodies(Set<String> retained, Object expected, Set<String> observed) {
        synchronized (transactionLock()) {
            requireMutationStamp(expected, observed);
            compactMutationBodies(retained);
        }
    }

    default String readLegacyMutationJournal() {
        return null;
    }

    default void retireLegacyMutationJournal(String original) {
    }

    default void retireLegacyMutationJournal(String original, Object expected, Set<String> bodies) {
        synchronized (transactionLock()) {
            requireMutationStamp(expected, bodies);
            retireLegacyMutationJournal(original);
        }
    }

    default void requireAccess() {
    }

    default long generation() {
        return 0L;
    }

    default <T> T readObject(String key, Class<T> type) {
        return null;
    }

    default void writeObject(String key, Object value) {
    }

    @FunctionalInterface
    interface Provider {
        ReSyncStorage create(Object key);
    }

    class ProviderState {
        private static final Object transactionLock = new Object();
        private static ReSyncStorage catalogStorage;
        private static volatile Provider value = key ->
            ReSyncStorage.memory("legacy:" + FlowJson.text(key));

        private record MutationBody(String key, String value) { }

        private record MutationStamp(long generation, String source, String legacy, List<MutationBody> bodies) { }

        private ProviderState() {
        }
    }

    static ReSyncStorage memory() {
        return memory("");
    }

    static ReSyncStorage memory(String namespace) {
        return Memory.open(namespace == null ? "" : namespace);
    }

    static void installDesktop(Provider provider) {
        synchronized (ProviderState.class) {
            ProviderState.value = Objects.requireNonNull(provider, "provider");
            ProviderState.catalogStorage = null;
        }
    }

    static ReSyncStorage legacy(Object key) {
        if (key instanceof ReSyncStorage storage) {
            return storage;
        }
        if ("remotely.catalog-publication".equals(key)) {
            synchronized (ProviderState.class) {
                if (ProviderState.catalogStorage == null) ProviderState.catalogStorage = ProviderState.value.create(key);
                return ProviderState.catalogStorage;
            }
        }
        return ProviderState.value.create(key);
    }

    final class Memory implements ReSyncStorage {
        private static final Map<String, Namespace> VALUES = BrowserSafeState.map();
        private final Namespace namespace;

        private Memory(Namespace namespace) {
            this.namespace = namespace;
        }

        private static Memory open(String name) {
            return VALUES.computeIfAbsent(name, Namespace::new).storage;
        }

        @Override
        public Object transactionLock() {
            return namespace;
        }

        @Override
        public Object mutationStamp(Set<String> bodies) {
            synchronized (namespace) {
                if (namespace.stamp != null && namespace.stampRevision == namespace.revision && namespace.stampBodies.equals(bodies)) {
                    return namespace.stamp;
                }
                Map<String, Long> revisions = new LinkedHashMap<>();
                for (String key : mutationBodyKeys(bodies)) revisions.put(key, namespace.bodies.getOrDefault(key, 0L));
                MutationStamp stamp = new MutationStamp(namespace.name, namespace.journalRevision, Map.copyOf(revisions));
                if (!stamp.equals(namespace.stamp)) namespace.stamp = stamp;
                namespace.stampBodies = Set.copyOf(bodies);
                namespace.stampRevision = namespace.revision;
                return namespace.stamp;
            }
        }

        @Override
        public String read(String key) {
            synchronized (namespace) {
                Object value = key == null ? null : namespace.values.get(key);
                return value instanceof String text ? text : null;
            }
        }

        @Override
        public void write(String key, String value) {
            synchronized (namespace) {
                writeValue(key, value);
            }
        }

        @Override
        public void remove(String key) {
            write(key, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T readObject(String key, Class<T> type) {
            synchronized (namespace) {
                Object value = key == null ? null : namespace.values.get(key);
                return type == null || value == null ? null : (T) value;
            }
        }

        @Override
        public void writeObject(String key, Object value) {
            synchronized (namespace) {
                writeValue(key, value);
            }
        }

        private void writeValue(String key, Object value) {
            if (key == null || Objects.equals(namespace.values.get(key), value)) return;
            long revision = Math.incrementExact(namespace.revision);
            if (value == null) namespace.values.remove(key);
            else namespace.values.put(key, value);
            namespace.revision = revision;
            if (MUTATION_RECOVERY_KEY.equals(key)) namespace.journalRevision = revision;
            if (key.startsWith(MUTATION_BODY_PREFIX)) {
                if (value == null) namespace.bodies.remove(key);
                else namespace.bodies.put(key, revision);
            }
        }

        @Override
        public void compactMutationBodies(Set<String> retained) {
            synchronized (namespace) {
                List<String> removed = new ArrayList<>();
                int scanned = 0;
                for (String key : namespace.bodies.keySet()) {
                    if (scanned++ >= 512) break;
                    if (!retained.contains(key)) removed.add(key);
                }
                for (String key : removed) writeValue(key, null);
            }
        }

        private record MutationStamp(String namespace, long journal, Map<String, Long> bodies) { }

        private static final class Namespace {
            private final String name;
            private final Memory storage;
            private final Map<String, Object> values = new HashMap<>();
            private final Map<String, Long> bodies = new LinkedHashMap<>();
            private long revision;
            private long journalRevision;
            private long stampRevision = -1;
            private Set<String> stampBodies = Set.of();
            private MutationStamp stamp;

            private Namespace(String name) {
                this.name = name;
                storage = new Memory(this);
            }
        }
    }
}
