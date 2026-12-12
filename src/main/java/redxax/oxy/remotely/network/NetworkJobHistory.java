package redxax.oxy.remotely.network;

import restudio.rescreen.platform.Async;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

abstract class NetworkJobHistory<T> {
    interface Store<T> {
        List<T> loadAll();
        List<T> loadNetwork(String networkId);
        Optional<T> load(Path path);
        void save(T job);
        Path getDirectory();
    }

    final Map<String, T> jobs = new LinkedHashMap<>();
    private final Store<T> repository;
    private final NetworkJobOwnership ownership;
    private final boolean standalone;
    private final Set<String> waiting = new HashSet<>();
    private final Function<T, String> jobId;
    private final Function<T, String> owner;

    NetworkJobHistory(Path directory, NetworkJobOwnership shared, Store<T> repository, Function<T, String> jobId, Function<T, String> owner) {
        this.repository = repository;
        this.standalone = shared == null;
        this.ownership = standalone ? new NetworkJobOwnership(directory) : shared;
        this.jobId = jobId;
        this.owner = owner;
    }

    abstract boolean unfinished(T job);
    abstract boolean pendingMetadata(T job);
    abstract T interrupted(T job);
    abstract void invalidateReceipt(String id);
    abstract boolean refreshOwned(String networkId);

    public final Path getDirectory() {
        return repository.getDirectory();
    }

    final void loadHistory() {
        List<T> snapshot = repository.loadAll();
        jobs.clear();
        waiting.clear();
        for (T job : snapshot) {
            String id = jobId.apply(job);
            if (jobs.putIfAbsent(id, job) != null) throw new NetworkPersistenceException("Duplicate Network Job ID " + id);
        }
        Map<String, List<T>> candidates = jobs.values().stream().filter(this::needsOwnerCheck).collect(Collectors.groupingBy(owner));
        candidates.forEach((networkId, records) -> {
            if (ownership.owns(networkId)) return;
            try (NetworkJobOwnership.Lease lease = ownership.tryAcquire(networkId)) {
                if (lease == null) {
                    if (standalone) waiting.add(networkId);
                    return;
                }
                for (T record : records) {
                    String id = jobId.apply(record);
                    T latest = repository.load(getDirectory().resolve(id + ".json")).orElse(null);
                    reconcile(networkId, id, latest);
                }
            }
        });
    }

    private boolean needsOwnerCheck(T job) {
        return unfinished(job) || pendingMetadata(job);
    }

    final void refreshWaiting(String networkId) {
        if (waiting.isEmpty()) return;
        for (String id : Set.copyOf(waiting)) {
            if (networkId != null && !networkId.equals(id) || ownership.owns(id)) continue;
            try (NetworkJobOwnership.Lease lease = ownership.tryAcquire(id)) {
                if (lease != null) refreshOwned(id);
            }
        }
    }

    final boolean refreshHistory(String networkId) {
        if (!ownership.owns(networkId)) throw new IllegalStateException("Network Job Ownership Is Required");
        boolean changed = merge(networkId, repository.loadNetwork(networkId));
        waiting.remove(networkId);
        return changed;
    }

    final boolean observeHistory(Path path, boolean rescan) {
        Path file = path.isAbsolute() ? path.normalize() : getDirectory().resolve(path).normalize();
        if (rescan || file.equals(getDirectory())) return merge(null, repository.loadAll()) || rescan;
        if (!getDirectory().equals(file.getParent())) return false;
        String name = file.getFileName().toString();
        if (!name.endsWith(".json")) return false;
        String id = name.substring(0, name.length() - 5);
        if (!NetworkJob.isUuid(id)) return false;
        T previous = jobs.get(id);
        if (previous != null && ownership.owns(owner.apply(previous))) return false;
        return replace(id, repository.load(file).orElse(null), true);
    }

    private boolean merge(String networkId, List<T> snapshot) {
        boolean external = networkId == null;
        Set<String> seen = new HashSet<>();
        boolean changed = false;
        for (T job : snapshot) {
            String id = jobId.apply(job);
            if (!seen.add(id)) throw new NetworkPersistenceException("Duplicate Network Job ID " + id);
            changed |= external ? replace(id, job, true) : reconcile(networkId, id, job);
        }
        List<String> missing = jobs.values().stream().filter(job -> external || networkId.equals(owner.apply(job)))
                .map(jobId).filter(id -> !seen.contains(id)).toList();
        for (String id : missing) changed |= replace(id, null, external);
        return changed;
    }

    private boolean reconcile(String networkId, String id, T job) {
        T previous = jobs.get(id);
        if (previous != null && !networkId.equals(owner.apply(previous)) || job != null && !networkId.equals(owner.apply(job))) {
            throw new NetworkPersistenceException("Network Job Owner Changed");
        }
        if (job != null && unfinished(job)) {
            job = interrupted(job);
            repository.save(job);
        }
        return replace(id, job, false);
    }

    private boolean replace(String id, T job, boolean external) {
        T previous = jobs.get(id);
        if (Objects.equals(previous, job)) return false;
        String networkId = owner.apply(job == null ? previous : job);
        if (previous != null && !owner.apply(previous).equals(networkId)) throw new NetworkPersistenceException("Network Job Owner Changed");
        if (external && ownership.owns(networkId)) return false;
        if (job == null) jobs.remove(id);
        else jobs.put(id, job);
        invalidateReceipt(id);
        if (job != null && (external && unfinished(job) || pendingMetadata(job))) {
            if (!standalone) ownership.follow(networkId);
            else if (external) waiting.add(networkId);
        }
        return true;
    }

    final Async<T> runOwned(String networkId, Supplier<Async<T>> operation) {
        if (!standalone) {
            if (!ownership.owns(networkId)) return Async.failed(new IllegalStateException("Network Job Ownership Is Required"));
            return operation.get();
        }
        return ownership.run(networkId, false, () -> {
            refreshOwned(networkId);
            return operation.get();
        });
    }

    final void save(T job) {
        String networkId = owner.apply(job);
        String id = jobId.apply(job);
        if (ownership.owns(networkId)) {
            repository.save(job);
        } else {
            if (!standalone) throw new IllegalStateException("Network Job Ownership Is Required");
            try (NetworkJobOwnership.Lease lease = ownership.tryAcquire(networkId)) {
                if (lease == null) throw new IllegalStateException("Another Remotely Session Is Managing This Network");
                T previous = repository.load(getDirectory().resolve(id + ".json")).orElse(null);
                if (!Objects.equals(jobs.get(id), previous)) throw new IllegalStateException("Network Job Changed. Refresh The Network");
                repository.save(job);
            }
        }
        jobs.put(id, job);
    }
}
