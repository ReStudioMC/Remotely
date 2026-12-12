package redxax.oxy.remotely.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import restudio.rebase.util.Executors;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

public class NetworkJobRepository implements NetworkJobStore, NetworkJobHistory.Store<NetworkJob> {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private final NetworkJobFiles<NetworkJob> files;

    public NetworkJobRepository(Path applicationDirectory) {
        files = new NetworkJobFiles<>(applicationDirectory, "jobs", "network job", this::read);
    }

    @Override
    public synchronized List<NetworkJob> loadAll() {
        return files.loadMatching(job -> true);
    }

    public synchronized List<NetworkJob> loadNetwork(String networkId) {
        return files.loadMatching(job -> job.networkId().equals(networkId));
    }

    public synchronized Optional<NetworkJob> load(Path path) {
        return files.load(path);
    }

    static <T> List<T> readDirectory(List<Path> paths, Function<Path, T> reader) {
        if (paths.size() <= 4) {
            return paths.stream().map(reader).toList();
        }
        List<CompletableFuture<T>> futures = new ArrayList<>(paths.size());
        for (Path path : paths) {
            futures.add(CompletableFuture.supplyAsync(() -> reader.apply(path), Executors.IO));
        }
        List<T> items = new ArrayList<>(paths.size());
        for (CompletableFuture<T> future : futures) {
            try {
                items.add(future.join());
            } catch (CompletionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw exception;
            }
        }
        return List.copyOf(items);
    }

    @Override
    public synchronized void save(NetworkJob job) {
        validate(job);
        files.save(job.jobId(), GSON.toJson(job));
    }

    public Path getDirectory() {
        return files.directory();
    }

    private NetworkJob read(Path file) {
        try {
            JsonObject root = NetworkJobFiles.readJson(file);
            int schemaVersion = root.has("schemaVersion") ? root.get("schemaVersion").getAsInt() : 1;
            if (schemaVersion > NetworkJob.CURRENT_SCHEMA_VERSION) {
                throw new NetworkPersistenceException("Unsupported network job schema " + schemaVersion + " in " + file);
            }
            NetworkJob job = GSON.fromJson(root, NetworkJob.class);
            validate(job);
            if (!file.getFileName().toString().equals(job.jobId() + ".json")) {
                throw new NetworkPersistenceException("Network job file name must match its ID: " + file);
            }
            return job;
        } catch (NetworkPersistenceException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new NetworkPersistenceException("Failed to read network job " + file, exception);
        }
    }

    private void validate(NetworkJob job) {
        if (job == null || !NetworkJob.isUuid(job.jobId())) {
            throw new NetworkPersistenceException("Network job ID must be a UUID");
        }
        if (!NetworkJob.isUuid(job.networkId())) {
            throw new NetworkPersistenceException("Network job network ID must be a UUID");
        }
        if (job.schemaVersion() > NetworkJob.CURRENT_SCHEMA_VERSION) {
            throw new NetworkPersistenceException("Unsupported network job schema " + job.schemaVersion());
        }
    }
}
