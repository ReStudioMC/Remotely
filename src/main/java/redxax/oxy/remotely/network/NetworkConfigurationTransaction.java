package redxax.oxy.remotely.network;

import redxax.oxy.remotely.network.config.NetworkConfigurationAdapters;
import redxax.oxy.remotely.network.config.DesktopStructuredDocumentParser;
import restudio.rebase.backend.FileSpace;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.RootedFileSystem.Unchanged;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.LimboSoftware;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public class NetworkConfigurationTransaction {
    private static final int BACKUP_WORKERS = 4;
    private final NetworkConfigurationAdapters adapters;
    private final NetworkExecutionPlan executionPlan;

    public NetworkConfigurationTransaction() {
        this.adapters = new NetworkConfigurationAdapters(new DesktopStructuredDocumentParser());
        this.executionPlan = new NetworkExecutionPlan(new NetworkMutationEngine(adapters));
    }

    public Async<Void> observeServerProperties(NetworkDefinition network, Collection<Instance> instances) {
        Map<String, Instance> instancesById = indexInstances(instances);
        Map<Instance, Properties> observed = Collections.synchronizedMap(new LinkedHashMap<>());
        List<Async<Void>> reads = new ArrayList<>();
        for (NetworkMember member : network.members()) {
            if (!member.isManaged() || member.isProxy()) continue;
            Instance instance = instancesById.get(member.instanceId());
            if (instance == null || !DesktopNetworkPlanInput.usesServerProperties(instance)) continue;
            FileSystemProvider fileSystem = requireFileSystem(instance);
            Path target = resolve(instance, "server.properties");
            reads.add(readOptional(fileSystem, target).thenAccept(content -> observed.put(instance, properties(content.orElse(""), instance))));
        }
        Async<Void> ready = JvmAsyncBridge.fromFuture(JvmAsyncBridge.toFuture(Async.allOf(reads.toArray(Async[]::new)))
                .orTimeout(30, TimeUnit.SECONDS));
        return ready.thenRun(() -> observed.forEach((instance, properties) -> replaceProperties(instance, properties)));
    }

    private Properties properties(String content, Instance instance) {
        Properties properties = new Properties();
        try {
            properties.load(new StringReader(content));
        } catch (IOException | IllegalArgumentException exception) {
            throw new IllegalStateException("Could Not Read Server Settings For " + instance.getName(), exception);
        }
        return properties;
    }

    private void replaceProperties(Instance instance, Properties properties) {
        Properties resident = instance.getServerProperties();
        synchronized (resident) {
            resident.clear();
            resident.putAll(properties);
        }
    }

    public Async<NetworkPreparedPlan> prepare(NetworkReconciliationPlan plan, Collection<Instance> instances) {
        Objects.requireNonNull(plan, "Plan is required");
        Map<String, Instance> instancesById = indexInstances(instances);
        Map<NetworkConfigDocumentKey, NetworkDocumentSnapshot> snapshots = Collections.synchronizedMap(new LinkedHashMap<>());
        List<Async<Void>> reads = new ArrayList<>();
        for (NetworkConfigDocumentKey key : executionPlan.documents(plan)) {
            Instance instance = requireInstance(instancesById, key.instanceId());
            FileSystemProvider fileSystem = requireFileSystem(instance);
            Path target = resolve(instance, key.path());
            reads.add(readOptional(fileSystem, target).thenAccept(observed -> {
                String content = observed.orElse("");
                if (key.path().equals("velocity.toml")) {
                    if (observed.isEmpty()) {
                        throw new IllegalStateException("Start Velocity Once To Generate velocity.toml Before Applying Network Configuration");
                    }
                    if (!adapters.get(ConfigurationFormat.TOML).contains(content, "config-version")) {
                        throw new IllegalStateException("Start Velocity Once To Migrate velocity.toml Before Applying Network Configuration");
                    }
                }
                if (key.path().equals("settings.yml") && instance.getLimboSoftware() == LimboSoftware.NANOLIMBO && content.isBlank()) {
                    throw new IllegalStateException("Start NanoLimbo Once To Generate settings.yml Before Applying Network Configuration");
                }
                snapshots.put(key, new NetworkDocumentSnapshot(key, content, observed.isPresent()));
            }));
        }
        return Async.allOf(reads.toArray(Async[]::new)).thenApply(unused -> executionPlan.prepare(plan, snapshots));
    }

    public Async<Map<NetworkConfigDocumentKey, NetworkDocumentSnapshot>> readOriginalDocuments(String planId, Collection<NetworkJobDocument> documents, Collection<Instance> instances) {
        if (planId == null || planId.isBlank()) return Async.failed(new IllegalArgumentException("Plan ID is required"));
        Map<String, Instance> instancesById = indexInstances(instances);
        Map<NetworkConfigDocumentKey, NetworkDocumentSnapshot> originals = Collections.synchronizedMap(new LinkedHashMap<>());
        List<Async<Void>> reads = new ArrayList<>();
        for (NetworkJobDocument document : documents == null ? List.<NetworkJobDocument>of() : documents) {
            Instance instance = requireInstance(instancesById, document.key().instanceId());
            if (!document.originalExists()) {
                originals.put(document.key(), new NetworkDocumentSnapshot(document.key(), "", false));
                continue;
            }
            FileSystemProvider fileSystem = requireFileSystem(instance);
            Path backup = backupPath(instance, planId, document.key().path());
            reads.add(readOptional(fileSystem, backup).thenCompose(content -> content.isPresent()
                    ? Async.completed(content) : readOptional(fileSystem, resolve(instance, document.key().path()))).thenAccept(observed -> {
                String content = observed.orElseThrow(() -> new IllegalStateException("Original configuration backup is missing for " + document.key().path()));
                if (!NetworkExecutionPlan.fingerprint(content).equals(document.originalHash())) throw new IllegalStateException("Original configuration backup changed for " + document.key().path());
                originals.put(document.key(), new NetworkDocumentSnapshot(document.key(), content, true));
            }));
        }
        return Async.allOf(reads.toArray(Async[]::new)).thenApply(unused -> Map.copyOf(originals));
    }

    public Async<NetworkApplyResult> apply(NetworkPreparedPlan prepared, NetworkDefinition currentNetwork, Collection<Instance> instances) {
        return apply(prepared, currentNetwork, instances, NetworkTransactionListener.NONE, List.of());
    }

    public Async<NetworkApplyResult> apply(NetworkPreparedPlan prepared, NetworkDefinition currentNetwork, Collection<Instance> instances, NetworkTransactionListener listener, Collection<NetworkJobDocument> recoveryDocuments) {
        Objects.requireNonNull(prepared, "Prepared plan is required");
        Objects.requireNonNull(currentNetwork, "Current network is required");
        NetworkTransactionListener resolvedListener = listener == null ? NetworkTransactionListener.NONE : listener;
        NetworkReconciliationPlan plan = prepared.plan();
        if (!plan.canApply()) {
            return Async.failed(new IllegalStateException("Network plan has blocking issues"));
        }
        if (!plan.networkId().equals(currentNetwork.networkId()) || plan.networkRevision() != currentNetwork.revision()) {
            return Async.failed(new IllegalStateException("Network changed after this plan was created"));
        }
        Map<String, Instance> instancesById = indexInstances(instances);
        List<NetworkJobDocument> checkpoints = executionPlan.describe(prepared, currentNetwork);
        List<DocumentOperation> operations = executionPlan.compile(prepared, currentNetwork).stream()
                .map(change -> operation(change, checkpoints.get(change.applyOrder()), instancesById)).toList();
        Map<NetworkConfigDocumentKey, NetworkJobDocument> recoveryByKey = indexRecoveryDocuments(recoveryDocuments);
        List<DocumentOperation> applied = Collections.synchronizedList(new ArrayList<>());
        List<DocumentOperation> attempted = Collections.synchronizedList(new ArrayList<>());
        List<List<DocumentOperation>> backups = recoveryByKey.isEmpty() ? independentBackups(operations) : List.of();
        boolean preparedBackups = !backups.isEmpty();
        Async<Void> execution = preparedBackups ? prepareBackups(plan.planId(), backups) : Async.completed(null);
        for (DocumentOperation operation : operations) {
            NetworkJobDocument recovery = recoveryByKey.get(operation.change().key());
            if (!operation.change().changed() || recovery != null && (recovery.state() == NetworkJobDocumentState.APPLIED
                    || recovery.state() == NetworkJobDocumentState.UNCHANGED)) {
                String path = operation.change().key().path();
                if (path.equals("server.properties") || path.equals("server.toml") || path.equals("settings.yml")) {
                    execution = execution.thenCompose(unused -> verifyOperation(operation));
                }
                continue;
            }
            execution = execution.thenCompose(unused -> applyOperation(plan.planId(), operation, recovery, attempted, preparedBackups)
                .thenRun(() -> {
                    applied.add(operation);
                    notifyListener(() -> resolvedListener.onDocumentApplied(operation.change().key()));
                }));
        }
        return execution.handle((unused, throwable) -> {
            if (throwable == null) {
                synchronizeInstanceState(operations);
                return Async.completed(new NetworkApplyResult(plan.planId(), true, false,
                        applied.stream().map(operation -> operation.change().key()).toList(), "Network configuration applied"));
            }
            notifyListener(resolvedListener::onRollbackStarted);
            return rollback(plan.planId(), attempted.stream().map(DocumentOperation::checkpoint).toList(), instances, resolvedListener).handle((rollbackUnused, rollbackError) -> {
                String message = rootMessage(throwable);
                if (rollbackError != null) {
                    message += "; rollback failed: " + rootMessage(rollbackError);
                }
                return new NetworkApplyResult(plan.planId(), false, rollbackError == null,
                        applied.stream().map(operation -> operation.change().key()).toList(), message);
            });
        }).thenCompose(result -> result);
    }

    public List<NetworkJobDocument> describe(NetworkPreparedPlan prepared, NetworkDefinition currentNetwork, Collection<Instance> instances) {
        Objects.requireNonNull(prepared, "Prepared plan is required");
        Objects.requireNonNull(currentNetwork, "Current network is required");
        Map<String, Instance> instancesById = indexInstances(instances);
        List<NetworkJobDocument> documents = executionPlan.describe(prepared, currentNetwork);
        documents.forEach(document -> requireInstance(instancesById, document.key().instanceId()));
        return documents;
    }

    public Async<Void> rollback(String planId, Collection<NetworkJobDocument> documents, Collection<Instance> instances, NetworkTransactionListener listener) {
        if (planId == null || planId.isBlank()) {
            return Async.failed(new IllegalArgumentException("Plan ID is required"));
        }
        Map<String, Instance> instancesById = indexInstances(instances);
        NetworkTransactionListener resolvedListener = listener == null ? NetworkTransactionListener.NONE : listener;
        List<NetworkJobDocument> ordered = documents == null ? List.of() : documents.stream().filter(NetworkJobDocument::changed).sorted(Comparator.comparingInt(NetworkJobDocument::applyOrder).reversed()).toList();
        Async<Void> rollback = Async.completed(null);
        for (NetworkJobDocument document : ordered) {
            rollback = rollback.thenCompose(unused -> rollbackDocument(planId, document, instancesById).thenRun(() -> notifyListener(() -> resolvedListener.onDocumentRolledBack(document.key()))));
        }
        return rollback.thenCompose(unused -> refreshServerProperties(ordered, instancesById));
    }

    private void synchronizeInstanceState(List<DocumentOperation> operations) {
        for (DocumentOperation operation : operations) {
            if (!operation.change().key().path().equals("server.properties")) {
                continue;
            }
            replaceProperties(operation.instance(), properties(operation.change().desired(), operation.instance()));
        }
    }

    private List<List<DocumentOperation>> independentBackups(List<DocumentOperation> operations) {
        Map<FileSpace, List<DocumentOperation>> byRoot = new LinkedHashMap<>();
        String controller = null;
        List<RemotePath> roots = new ArrayList<>();
        Set<String> workspaces = new HashSet<>();
        for (DocumentOperation operation : operations) {
            if (!operation.change().changed() || !operation.checkpoint().originalExists()) continue;
            FileSpace space = operation.fileSystem().fileSpace();
            if (space == null || !"CONTROLLER".equals(space.type()) || space.authority().isBlank() || space.resource().isBlank()
                    || space.root().isBlank() || !operation.fileSystem().supportsConditionalWrites()) return List.of();
            if (controller == null) controller = space.authority();
            if (!controller.equals(space.authority())) return List.of();
            List<DocumentOperation> group = byRoot.get(space);
            if (group == null) {
                RemotePath root = RemotePath.of(space.root());
                if (!workspaces.add(space.resource()) || roots.stream().anyMatch(other -> other.startsWith(root) || root.startsWith(other))) return List.of();
                roots.add(root);
                group = new ArrayList<>();
                byRoot.put(space, group);
            }
            group.add(operation);
        }
        return byRoot.size() > 1 ? List.copyOf(byRoot.values()) : List.of();
    }

    private Async<Void> prepareBackups(String planId, List<List<DocumentOperation>> groups) {
        Async<Void> preparation = Async.completed(null);
        for (int index = 0; index < groups.size(); index += BACKUP_WORKERS) {
            List<List<DocumentOperation>> batch = groups.subList(index, Math.min(index + BACKUP_WORKERS, groups.size()));
            preparation = preparation.thenCompose(unused -> {
                List<Async<Throwable>> workers = batch.stream().map(group -> {
                    Async<Void> backups = Async.completed(null);
                    for (DocumentOperation operation : group) {
                        backups = backups.thenCompose(ignored -> writeBackup(operation, backupPath(operation.instance(), planId, operation.change().key().path())));
                    }
                    return backups.handle((ignored, failure) -> failure);
                }).toList();
                return Async.allOf(workers.toArray(Async[]::new)).thenCompose(ignored -> {
                    Throwable failure = workers.stream().map(Async::value).filter(Objects::nonNull).findFirst().orElse(null);
                    return failure == null ? Async.completed(null) : Async.failed(failure);
                });
            });
        }
        return preparation;
    }

    private Async<Void> applyOperation(String planId, DocumentOperation operation, NetworkJobDocument recovery, List<DocumentOperation> attempted,
                                       boolean preparedBackups) {
        Async<Void> backupWrite = Async.completed(null);
        if (!preparedBackups) {
            Path backup = backupPath(operation.instance(), planId, operation.change().key().path());
            backupWrite = recovery == null ? writeBackup(operation, backup) : writeRecoveryBackup(operation, backup, recovery);
        }
        FileSystemProvider files = operation.fileSystem();
        NetworkDocumentSnapshot original = operation.change().original();
        return backupWrite.thenCompose(unused -> {
            if (files.supportsConditionalWrites()) {
                attempted.add(operation);
                return Async.supply(() -> writeConditional(files, operation.target(), original.exists(), original.content(), operation.change().desired()))
                        .thenCompose(write -> write)
                        .whenComplete((value, failure) -> {
                            if (causedBy(failure, Unchanged.class)) attempted.remove(operation);
                        });
            }
            return createParent(files, operation.target()).thenCompose(ignored -> verifyOperation(operation)).thenCompose(ignored -> {
                attempted.add(operation);
                return writeAtomic(files, operation.target(), operation.change().desired());
            });
        });
    }

    private Async<Void> verifyOperation(DocumentOperation operation) {
        return readOptional(operation.fileSystem(), operation.target()).thenAccept(current -> {
            NetworkDocumentSnapshot original = operation.change().original();
            if (current.isPresent() != original.exists() || !current.orElse("").equals(original.content())) {
                throw new IllegalStateException("Configuration changed after plan review: " + operation.change().key().path());
            }
        });
    }

    private Async<Void> writeBackup(DocumentOperation operation, Path backup) {
        if (!operation.change().original().exists()) return Async.completed(null);
        FileSystemProvider files = operation.fileSystem();
        String original = operation.change().original().content();
        return files.supportsConditionalWrites() ? writeConditional(files, backup, false, "", original)
                : createParent(files, backup).thenCompose(unused -> writeAtomic(files, backup, original));
    }

    private Async<Void> writeRecoveryBackup(DocumentOperation operation, Path backup, NetworkJobDocument recovery) {
        if (!operation.checkpoint().desiredHash().equals(recovery.desiredHash())) {
            return Async.failed(new IllegalStateException("Desired configuration changed while recovering " + operation.change().key().path()));
        }
        if (operation.change().original().exists() != recovery.originalExists()
                || !operation.checkpoint().originalHash().equals(recovery.originalHash())) {
            return Async.failed(new IllegalStateException("Configuration drift prevents recovery of " + operation.change().key().path()));
        }
        if (!recovery.originalExists()) {
            return Async.completed(null);
        }
        return readOptional(operation.fileSystem(), backup).thenCompose(original -> {
            if (original.isEmpty()) return writeBackup(operation, backup);
            return NetworkExecutionPlan.fingerprint(original.get()).equals(recovery.originalHash())
                    ? Async.completed(null) : Async.failed(new IllegalStateException("Recovery backup changed for " + operation.change().key().path()));
        });
    }

    private Async<Void> rollbackDocument(String planId, NetworkJobDocument document, Map<String, Instance> instances) {
        Instance instance = requireInstance(instances, document.key().instanceId());
        FileSystemProvider fileSystem = requireFileSystem(instance);
        Path target = resolve(instance, document.key().path());
        Path backup = backupPath(instance, planId, document.key().path());
        return readOptional(fileSystem, target).thenCompose(current -> {
            if (current.isEmpty()) return document.originalExists() ? rollbackDrift(document) : Async.completed(null);
            String content = current.get();
            String currentHash = NetworkExecutionPlan.fingerprint(content);
            if (document.originalExists() && currentHash.equals(document.originalHash())) return Async.completed(null);
            if (!currentHash.equals(document.desiredHash())) return rollbackDrift(document);
            if (!document.originalExists()) return restore(fileSystem, target, content, null, document);
            return readOptional(fileSystem, backup).thenCompose(backedUp -> {
                String original = backedUp.orElseThrow(() -> new IllegalStateException("Recovery backup is missing for " + document.key().path()));
                if (!NetworkExecutionPlan.fingerprint(original).equals(document.originalHash())) {
                    return Async.failed(new IllegalStateException("Recovery backup changed for " + document.key().path()));
                }
                return restore(fileSystem, target, content, original, document);
            });
        });
    }

    private Async<Void> restore(FileSystemProvider files, Path target, String expected, String replacement, NetworkJobDocument document) {
        if (files.supportsConditionalWrites()) return writeConditional(files, target, true, expected, replacement);
        return readOptional(files, target).thenCompose(current -> {
            if (current.isEmpty() || !expected.equals(current.get())) return rollbackDrift(document);
            return replacement == null ? delete(files, List.of(target)) : writeAtomic(files, target, replacement);
        });
    }

    private static Async<Void> rollbackDrift(NetworkJobDocument document) {
        return Async.failed(new IllegalStateException("Configuration drift prevents rollback of " + document.key().path()));
    }

    private DocumentOperation operation(NetworkDocumentChange change, NetworkJobDocument checkpoint, Map<String, Instance> instances) {
        Instance instance = requireInstance(instances, change.key().instanceId());
        return new DocumentOperation(change, checkpoint, instance, requireFileSystem(instance), resolve(instance, change.key().path()));
    }

    private Map<NetworkConfigDocumentKey, NetworkJobDocument> indexRecoveryDocuments(Collection<NetworkJobDocument> documents) {
        Map<NetworkConfigDocumentKey, NetworkJobDocument> indexed = new LinkedHashMap<>();
        if (documents != null) {
            documents.forEach(document -> indexed.put(document.key(), document));
        }
        return indexed;
    }

    private Map<String, Instance> indexInstances(Collection<Instance> instances) {
        Map<String, Instance> indexed = new LinkedHashMap<>();
        if (instances != null) {
            instances.stream().filter(Objects::nonNull).forEach(instance -> indexed.put(instance.getInstanceId(), instance));
        }
        return indexed;
    }

    private Async<Void> refreshServerProperties(Collection<NetworkJobDocument> documents, Map<String, Instance> instances) {
        List<Async<Void>> refreshes = documents.stream().filter(document -> document.key().path().equals("server.properties")).map(document -> instances.get(document.key().instanceId())).filter(Objects::nonNull).distinct().map(instance -> {
            if (instance.getBackend() != null) {
                return JvmAsyncBridge.fromFuture(instance.loadRemoteServerProperties(true));
            }
            instance.loadServerProperties();
            return Async.<Void>completedFuture(null);
        }).toList();
        return Async.allOf(refreshes.toArray(Async[]::new));
    }

    private Instance requireInstance(Map<String, Instance> instances, String instanceId) {
        Instance instance = instances.get(instanceId);
        if (instance == null) {
            throw new IllegalArgumentException("Instance is unavailable: " + instanceId);
        }
        return instance;
    }

    private FileSystemProvider requireFileSystem(Instance instance) {
        ServerBackend backend = instance.getBackend();
        if (backend == null || backend.getFileSystem() == null) {
            throw new IllegalStateException("File access is unavailable for " + instance.getName());
        }
        return backend.getFileSystem();
    }

    private Path resolve(Instance instance, String relativePath) {
        Path root = Path.of(instance.getPath()).toAbsolutePath().normalize();
        Path target = root.resolve(relativePath).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("Configuration path escapes the instance: " + relativePath);
        }
        return target;
    }

    private Path backupPath(Instance instance, String planId, String relativePath) {
        return resolve(instance, ".remotely/network-backups/" + planId + "/" + relativePath);
    }

    private Async<Void> createParent(FileSystemProvider fileSystem, Path path) {
        Path parent = path.getParent();
        return parent == null ? Async.completed(null) : JvmAsyncBridge.fromFuture(fileSystem.createDirectory(parent));
    }

    private Async<Boolean> exists(FileSystemProvider fileSystem, Path path) {
        return JvmAsyncBridge.fromFuture(fileSystem.exists(path));
    }

    private Async<String> read(FileSystemProvider fileSystem, Path path) {
        return JvmAsyncBridge.fromFuture(fileSystem.read(path));
    }

    private Async<Optional<String>> readOptional(FileSystemProvider fileSystem, Path path) {
        if (!fileSystem.supportsConditionalWrites()) {
            return exists(fileSystem, path).thenCompose(present -> present ? read(fileSystem, path).thenApply(Optional::of) : Async.completed(Optional.empty()));
        }
        return read(fileSystem, path).handle((content, failure) -> {
            if (failure == null) return Async.completed(Optional.of(content));
            if (causedBy(failure, NoSuchFileException.class)) return Async.completed(Optional.<String>empty());
            return exists(fileSystem, path).thenCompose(present -> present ? Async.failed(failure) : Async.completed(Optional.<String>empty()));
        }).thenCompose(result -> result);
    }

    private static boolean causedBy(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) return true;
        }
        return false;
    }

    private Async<Void> writeAtomic(FileSystemProvider fileSystem, Path path, String content) {
        return JvmAsyncBridge.fromFuture(fileSystem.writeAtomic(path, content));
    }

    private Async<Void> writeConditional(FileSystemProvider fileSystem, Path path, boolean exists, String expected, String replacement) {
        return JvmAsyncBridge.fromFuture(fileSystem.writeConditional(path, exists, expected, replacement));
    }

    private Async<Void> delete(FileSystemProvider fileSystem, List<Path> paths) {
        return JvmAsyncBridge.fromFuture(fileSystem.delete(paths));
    }

    private String rootMessage(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current.getMessage() == null ? current.getClass().getSimpleName() : current.getMessage();
    }

    private void notifyListener(Runnable notification) {
        try {
            notification.run();
        } catch (RuntimeException ignored) {
        }
    }

    private record DocumentOperation(NetworkDocumentChange change, NetworkJobDocument checkpoint, Instance instance, FileSystemProvider fileSystem, Path target) {
    }
}
