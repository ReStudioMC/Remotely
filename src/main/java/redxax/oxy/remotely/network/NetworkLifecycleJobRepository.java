package redxax.oxy.remotely.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

public class NetworkLifecycleJobRepository implements NetworkJobHistory.Store<NetworkLifecycleJob> {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private final NetworkJobFiles<NetworkLifecycleJob> files;

    public NetworkLifecycleJobRepository(Path applicationDirectory) {
        files = new NetworkJobFiles<>(applicationDirectory, "lifecycle-jobs", "network lifecycle job", this::read);
    }

    public synchronized List<NetworkLifecycleJob> loadAll() {
        return files.loadMatching(job -> true);
    }

    public synchronized List<NetworkLifecycleJob> loadNetwork(String networkId) {
        return files.loadMatching(job -> job.networkId().equals(networkId));
    }

    public synchronized Optional<NetworkLifecycleJob> load(Path path) {
        return files.load(path);
    }

    public synchronized void save(NetworkLifecycleJob job) {
        validate(job);
        files.save(job.jobId(), GSON.toJson(job));
    }

    public Path getDirectory() {
        return files.directory();
    }

    private NetworkLifecycleJob read(Path file) {
        try {
            JsonObject root = NetworkJobFiles.readJson(file);
            int schemaVersion = root.has("schemaVersion") ? root.get("schemaVersion").getAsInt() : 1;
            if (schemaVersion > NetworkLifecycleJob.CURRENT_SCHEMA_VERSION) {
                throw new NetworkPersistenceException("Unsupported network lifecycle job schema " + schemaVersion + " in " + file);
            }
            NetworkLifecycleJob job = GSON.fromJson(root, NetworkLifecycleJob.class);
            validate(job);
            if (!file.getFileName().toString().equals(job.jobId() + ".json")) {
                throw new NetworkPersistenceException("Network lifecycle job file name must match its ID: " + file);
            }
            return job;
        } catch (NetworkPersistenceException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new NetworkPersistenceException("Failed to read network lifecycle job " + file, exception);
        }
    }

    private void validate(NetworkLifecycleJob job) {
        if (job == null || !NetworkJob.isUuid(job.jobId())) {
            throw new NetworkPersistenceException("Network lifecycle job ID must be a UUID");
        }
        if (!NetworkJob.isUuid(job.networkId())) {
            throw new NetworkPersistenceException("Network lifecycle job network ID must be a UUID");
        }
        if (job.schemaVersion() > NetworkLifecycleJob.CURRENT_SCHEMA_VERSION) {
            throw new NetworkPersistenceException("Unsupported network lifecycle job schema " + job.schemaVersion());
        }
    }
}
