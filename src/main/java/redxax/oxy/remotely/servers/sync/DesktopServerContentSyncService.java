package redxax.oxy.remotely.servers.sync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.DesktopRemotelyPaths;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.LinkConfig;
import restudio.rebase.IRebaseManager;
import restudio.rebase.Rebase;
import restudio.rebase.backend.BackendUnavailable;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.ExecutionProvider;
import restudio.rebase.backend.FileSpace;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.PathSelection;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.TreeEntry;
import restudio.rebase.backend.TreeEvidence;
import restudio.rebase.backend.TreeSelection;
import restudio.rebase.backend.TreeSnapshot;
import restudio.rebase.cache.ResourceCache;
import restudio.rebase.content.TreeCommit;
import restudio.rebase.content.app.DesktopPackEnvironment;
import restudio.rebase.content.jvm.BackendSyncTarget;
import restudio.rebase.content.jvm.ContentSyncScratch;
import restudio.rebase.content.jvm.DesiredServerState;
import restudio.rebase.content.jvm.InstallerProcesses;
import restudio.rebase.content.jvm.JvmPackResolver;
import restudio.rebase.content.jvm.JvmTreeIndex;
import restudio.rebase.content.jvm.LocalInstanceSyncSource;
import restudio.rebase.content.jvm.PackEngine;
import restudio.rebase.content.jvm.ServerContentSync;
import restudio.rebase.content.jvm.SyncLinkConfig;
import restudio.rebase.content.jvm.SyncTreeApply;
import restudio.rebase.content.jvm.VerifiedTransfer;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceEdit;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.instance.InstanceProfile;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.instance.JvmInstancePaths;
import restudio.rebase.localcontrol.LifecycleManager;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.resource.InstalledResource;
import restudio.rebase.resource.PackOriginRef;
import restudio.rebase.resource.PackProfiles;
import restudio.rebase.resource.ResourceMetadata;
import restudio.rebase.resource.ResourceMetadataManager;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.provider.ClientContentEnvironment;
import restudio.rebase.resource.provider.ContentProvider;
import restudio.rebase.resource.provider.IResourceProvider;
import restudio.rebase.resource.provider.JvmAsyncResourceProviderAdapter;
import restudio.rebase.resource.provider.OnlineResourceVersion;
import restudio.rebase.resource.provider.TrackedModpackProvider;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.ui.widgets.PathSelectionPopup;
import restudio.rebase.util.Executors;
import restudio.rebase.util.UserDataPaths;
import restudio.rescreen.config.AppStoragePaths;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.util.Notification;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class DesktopServerContentSyncService implements AutoCloseable, ServerContentSyncProvider.InstanceSource {
    private static final long WATCH_POLL_SECONDS = 2L;
    private static final long WATCH_DEBOUNCE_NANOS = TimeUnit.MILLISECONDS.toNanos(1500L);
    private static final long COMMIT_RETRY_NANOS = TimeUnit.SECONDS.toNanos(10L);
    private static final long COMMIT_STATUS_TIMEOUT_SECONDS = 15L;
    private static final long RESTART_TIMEOUT_SECONDS = 60L;
    private static final int PENDING_COMMIT_VERSION = 1;
    private static final Set<String> WATCH_FOLDERS = Set.of("mods", "config");
    private static final Set<String> DEFAULT_INCLUDED_FOLDERS = Set.copyOf(SyncLinkConfig.DEFAULT_SYNC_FOLDERS);
    private static final Executor SYNC_WORKER = task -> Thread.ofVirtual().name("Remotely Content Sync").start(task);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private static volatile DesktopServerContentSyncService instance;

    private final Path linksFile;
    private final Path tempRoot;
    private final DesktopRelaunchedInstanceDiscovery discovery;
    private final ServerContentSync syncEngine;
    private final Object storeLock = new Object();
    private final Object watcherLock = new Object();
    private final Object providerCacheLock = new Object();
    private final Object externalMetadataLock = new Object();
    private final Map<String, StoredLink> persistedLinks = new LinkedHashMap<>();
    private final ConcurrentHashMap<String, ServerSyncState> states = new ConcurrentHashMap<>();
    private final Map<Path, WatchedRoot> watchedRoots = new HashMap<>();
    private ScheduledExecutorService watcher;
    private volatile boolean closed;
    private Map<String, ContentProvider> cachedContentProviders;
    private VerifiedTransfer.Stamp relaunchedMetadataStamp;
    private ResourceMetadataManager relaunchedMetadata;

    private DesktopServerContentSyncService() {
        this(
                AppStoragePaths.meta(DesktopRemotelyPaths.appDir()).resolve("content-sync-links.json"),
                scratchRoot(DesktopRemotelyPaths.appDir()),
                new DesktopRelaunchedInstanceDiscovery()
        );
    }

    public DesktopServerContentSyncService(Path linksFile, Path tempRoot, DesktopRelaunchedInstanceDiscovery discovery) {
        this.linksFile = Objects.requireNonNull(linksFile, "linksFile").toAbsolutePath().normalize();
        this.tempRoot = Objects.requireNonNull(tempRoot, "tempRoot").toAbsolutePath().normalize();
        this.discovery = Objects.requireNonNull(discovery, "discovery");
        this.syncEngine = new ServerContentSync(SYNC_WORKER, Duration.ofSeconds(60), Duration.ofMillis(500));
        loadLinks();
    }

    public static DesktopServerContentSyncService getInstance() {
        DesktopServerContentSyncService current = instance;
        if (current != null && !current.closed) {
            return current;
        }
        synchronized (DesktopServerContentSyncService.class) {
            if (instance == null || instance.closed) {
                instance = new DesktopServerContentSyncService();
            }
            return instance;
        }
    }

    public static void closeIfInitialized() {
        DesktopServerContentSyncService current;
        synchronized (DesktopServerContentSyncService.class) {
            current = instance;
            instance = null;
        }
        if (current != null) {
            current.close();
        }
    }

    public static void reclaimScratch(Path applicationDir) {
        SYNC_WORKER.execute(() -> ContentSyncScratch.reclaim(scratchRoot(applicationDir)));
    }

    private static Path scratchRoot(Path applicationDir) {
        return AppStoragePaths.temp(applicationDir).resolve("content-sync");
    }

    public ServerContentSyncProvider providerFor(Instance managed) {
        if (closed) {
            return ServerContentSyncProvider.unavailable("Content Sync Service Is Closed");
        }
        if (managed == null || managed.getInstanceId() == null || managed.getInstanceId().isBlank()) {
            return ServerContentSyncProvider.unavailable("Save This Server Before Linking Content Sync");
        }
        if (!backendPotentiallySupportsSync(managed)) {
            return ServerContentSyncProvider.unavailable("This Server Backend Does Not Support File Sync");
        }
        ServerSyncState state = stateFor(managed.getInstanceId());
        state.managed = managed;
        return new DesktopContentSyncProvider(state);
    }

    @Override
    public Async<List<ServerContentSyncProvider.InstanceOption>> listRelaunchedInstances(boolean refresh) {
        return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> refresh ? discovery.refresh() : discovery.discover(), Executors.IO));
    }

    public Optional<DesktopRelaunchedInstanceDiscovery.DiscoveredInstance> findRelaunchedInstanceDetails(String id) {
        return discovery.findCachedDetails(id);
    }

    public Async<ServerContentSyncProvider.ApplyOutcome> linkAndSyncNewServer(
            Instance created,
            LinkConfig config,
            BiConsumer<String, Integer> progress) {
        if (created == null || config == null || config.sourceId().isBlank()) {
            return Async.failed(new IllegalArgumentException("Server And Content Sync Source Are Required"));
        }
        ServerContentSyncProvider provider = providerFor(created);
        if (!provider.available()) return Async.failed(new IllegalStateException(provider.unavailableReason()));
        ServerSyncState state = stateFor(created.getInstanceId());
        if (progress != null) progress.accept("Linking Relaunched Instance", 5);
        return provider.saveLink(config).thenCompose(saved -> JvmAsyncBridge.fromFuture(runApplyFuture(state, true, progress)));
    }

    @Override
    public boolean supportsFileSelection() {
        return !closed;
    }

    @Override
    public Async<Supplier<PopupWidget>> prepareFilePicker(Screen owner, PopupWidget parent, LinkConfig current,
                                                           BiConsumer<List<String>, List<String>> selected) {
        if (!(owner instanceof ReScreen reScreen) || !isLocalInstanceKind(current.sourceKind())) return Async.completed(null);
        return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> {
            Path root = resolveLocalInstanceRoot(current.sourceId());
            if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Relaunched Instance Folder Is Unavailable");
            }
            PathSelection selection = toPathSelection(current.includedFiles(), current.excludedFiles());
            return () -> PathSelectionPopup.show(reScreen, parent, "Sync Files", root, selection,
                    SyncLinkConfig.defaultFileSelection(), picked ->
                            selected.accept(picked.included().stream().sorted().toList(), picked.excluded().stream().sorted().toList()));
        }, Executors.IO));
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        synchronized (watcherLock) {
            if (watcher != null) {
                watcher.shutdownNow();
                watcher = null;
            }
            watchedRoots.values().forEach(WatchedRoot::stopWatching);
            watchedRoots.clear();
        }
        for (ServerSyncState state : states.values()) {
            state.clearPlan(true);
            state.listeners.clear();
        }
        states.clear();
        discovery.close();
    }

    private ServerSyncState stateFor(String serverId) {
        return states.computeIfAbsent(serverId, id -> {
            ServerSyncState created = new ServerSyncState(id);
            synchronized (storeLock) {
                StoredLink stored = persistedLinks.get(id);
                if (stored != null) {
                    created.link = stored.config();
                    created.pendingCommit = stored.pendingCommit();
                    created.statusMessage = created.pendingCommit == null ? "Linked" : "Sync Commit Awaiting Settlement";
                }
            }
            return created;
        });
    }

    private void loadLinks() {
        boolean needsWatcher = false;
        synchronized (storeLock) {
            persistedLinks.clear();
            if (!Files.isRegularFile(linksFile)) {
                return;
            }
            try {
                String raw = Files.readString(linksFile, StandardCharsets.UTF_8);
                if (raw.isBlank()) {
                    return;
                }
                JsonElement rootElement = JsonParser.parseString(raw);
                if (!rootElement.isJsonObject()) {
                    ReLog.logger(LogTypes.FILESYSTEM)
                            .source(LogSource.application("Remotely"))
                            .component(DesktopServerContentSyncService.class)
                            .operation("Load Sync Links")
                            .warn("Content Sync Links File Root Is Not A JSON Object");
                    return;
                }
                JsonObject root = rootElement.getAsJsonObject();
                for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
                    String serverId = entry.getKey();
                    JsonElement value = entry.getValue();
                    if (serverId == null || serverId.isBlank() || value == null || !value.isJsonObject()) {
                        ReLog.logger(LogTypes.FILESYSTEM)
                                .source(LogSource.application("Remotely"))
                                .component(DesktopServerContentSyncService.class)
                                .operation("Load Sync Links")
                                .warn("Skipping Malformed Content Sync Link Entry");
                        continue;
                    }
                    try {
                        SyncLinkConfig parsed = SyncLinkConfig.fromJson(value.toString());
                        if (!parsed.isConfigured()) {
                            continue;
                        }
                        PendingCommit pending = GSON.fromJson(value.getAsJsonObject().get("pendingCommit"), PendingCommit.class);
                        persistedLinks.put(serverId.trim(), new StoredLink(parsed, pending));
                        stateFor(serverId.trim());
                        needsWatcher |= pending != null || parsed.syncMode() == SyncLinkConfig.SyncMode.LIVE;
                    } catch (RuntimeException failure) {
                        ReLog.logger(LogTypes.FILESYSTEM)
                                .source(LogSource.application("Remotely"))
                                .component(DesktopServerContentSyncService.class)
                                .operation("Load Sync Links")
                                .with("serverId", serverId)
                                .warn("Skipping Invalid Content Sync Link", failure);
                    }
                }
            } catch (IOException | RuntimeException failure) {
                ReLog.logger(LogTypes.FILESYSTEM)
                        .source(LogSource.application("Remotely"))
                        .component(DesktopServerContentSyncService.class)
                        .operation("Load Sync Links")
                        .warn("Could Not Load Content Sync Links", failure);
            }
        }
        if (needsWatcher) {
            ensureWatcherStarted();
        }
    }

    private void saveLinkState(ServerSyncState state, SyncLinkConfig config, PendingCommit pending) throws IOException {
        synchronized (storeLock) {
            Map<String, StoredLink> links = new LinkedHashMap<>(persistedLinks);
            if (config == null) links.remove(state.serverId);
            else links.put(state.serverId, new StoredLink(config, pending));
            Path parent = linksFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            JsonObject root = new JsonObject();
            for (Map.Entry<String, StoredLink> entry : links.entrySet()) {
                StoredLink link = entry.getValue();
                JsonObject value = JsonParser.parseString(link.config().toJson()).getAsJsonObject();
                if (link.pendingCommit() != null) value.add("pendingCommit", GSON.toJsonTree(link.pendingCommit()));
                root.add(entry.getKey(), value);
            }
            String content = GSON.toJson(root);
            Path temporary = Files.createTempFile(parent, ".content-sync-links-", ".pending");
            try {
                Files.writeString(temporary, content, StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, linksFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, linksFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            persistedLinks.clear();
            persistedLinks.putAll(links);
            state.link = config;
            state.pendingCommit = pending;
        }
    }

    private void ensureWatcherStarted() {
        synchronized (watcherLock) {
            if (closed || watcher != null) {
                return;
            }
            ScheduledThreadPoolExecutor scheduled = new ScheduledThreadPoolExecutor(1, task -> {
                Thread thread = new Thread(task, "Remotely-Content-Sync-Watcher");
                thread.setDaemon(true);
                return thread;
            });
            scheduled.setRemoveOnCancelPolicy(true);
            watcher = scheduled;
            watcher.scheduleWithFixedDelay(this::watcherTick, WATCH_POLL_SECONDS, WATCH_POLL_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void watcherTick() {
        if (closed) {
            return;
        }
        for (ServerSyncState state : states.values()) {
            if (closed) {
                return;
            }
            if (state.pendingCommit != null) {
                retryPendingCommit(state);
                continue;
            }
            SyncLinkConfig config = state.link;
            if (config == null || !config.isConfigured() || config.syncMode() != SyncLinkConfig.SyncMode.LIVE) {
                continue;
            }
            if (state.inFlight.get()) {
                continue;
            }
            Instance managed = resolveInstance(state);
            if (managed == null) {
                continue;
            }
            if (state.lastApplyStatus == ServerContentSync.Status.DEFERRED_SERVER_RUNNING
                    && config.applyPolicy() == SyncLinkConfig.ApplyPolicy.AUTO_WHEN_STOPPED) {
                checkForStoppedServer(state, config, managed);
                continue;
            }
            if (config.sourceKind() != SyncLinkConfig.SourceKind.LOCAL_INSTANCE) {
                continue;
            }
            WatchSource source = watchSource(state, config);
            if (source == null) continue;
            TreeSnapshot tree = captureWatched(source);
            if (tree == null || state.link != config) continue;
            List<WatchFile> files = source.observe(tree);
            if (source.baseline == null || files.equals(source.baseline)) {
                source.baseline = files;
                source.pending = null;
                continue;
            }
            long now = System.nanoTime();
            if (!files.equals(source.pending)) {
                source.pending = files;
                source.changedAt = now;
                continue;
            }
            if (now - source.changedAt < WATCH_DEBOUNCE_NANOS || state.link != config) continue;
            List<WatchFile> previous = source.baseline;
            source.baseline = files;
            source.pending = null;
            CompletableFuture<?> work = config.applyPolicy() == SyncLinkConfig.ApplyPolicy.MANUAL
                    ? triggerWatcherCheck(state, managed) : triggerWatcherApply(state, managed);
            work.exceptionally(failure -> {
                if (isAlreadyRunningFailure(failure) && state.link == config && source.baseline == files) source.baseline = previous;
                return null;
            });
        }
        pruneSourceRoots();
    }

    private void pruneSourceRoots() {
        synchronized (watcherLock) {
            Set<WatchedRoot> active = new HashSet<>();
            Map<WatchedRoot, Set<TreeSelection>> live = new HashMap<>();
            for (ServerSyncState state : states.values()) {
                WatchSource source = state.watchSource;
                SyncLinkConfig config = state.link;
                if (source == null || config == null) continue;
                active.add(source.root);
                if (config.syncMode() == SyncLinkConfig.SyncMode.LIVE) {
                    live.computeIfAbsent(source.root, ignored -> new HashSet<>()).add(source.treeSelection);
                }
            }
            watchedRoots.values().removeIf(root -> {
                Set<TreeSelection> selections = live.get(root);
                if (selections == null) root.stopWatching();
                else root.retainSelections(selections);
                return !active.contains(root);
            });
        }
    }

    private CompletableFuture<ServerContentSyncProvider.PlanPreview> triggerWatcherCheck(ServerSyncState state, Instance managed) {
        return runCheckFuture(state, true).whenComplete((preview, failure) -> {
            if (closed) {
                return;
            }
            if (failure != null) {
                if (!isAlreadyRunningFailure(failure)) {
                    notifyUi("Content Sync Check Failed", managed.getName() + ": " + cleanErrorMessage(failure), Notification.Type.WARN);
                }
                return;
            }
            if (preview != null && preview.hasChanges()) {
                notifyUi("Content Changes Ready", managed.getName() + ": " + preview.summary(), Notification.Type.INFO);
            }
        });
    }

    private CompletableFuture<ServerContentSyncProvider.ApplyOutcome> triggerWatcherApply(ServerSyncState state, Instance managed) {
        return runApplyFuture(state, false).whenComplete((outcome, failure) -> {
            if (closed) {
                return;
            }
            if (failure != null) {
                if (!isAlreadyRunningFailure(failure)) {
                    notifyUi("Content Sync Failed", managed.getName() + ": " + cleanErrorMessage(failure), Notification.Type.WARN);
                }
                return;
            }
            if (outcome == null) {
                return;
            }
            if ("APPLIED".equals(outcome.status())) {
                notifyUi("Content Synced", managed.getName() + ": " + outcome.message(), Notification.Type.SUCCESS);
            } else if ("DEFERRED".equals(outcome.status())) {
                notifyUi("Sync Waiting For Server", managed.getName() + " Is Running. Changes Will Apply When Stopped", Notification.Type.INFO);
            }
        });
    }

    private CompletableFuture<ServerContentSyncProvider.PlanPreview> runCheckFuture(ServerSyncState state, boolean silentInFlight) {
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("Content Sync Service Is Closed"));
        }
        if (!state.inFlight.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new AlreadyRunningException(silentInFlight
                    ? "Sync Already Running" : "A Sync Operation Is Already Running For This Server"));
        }
        if (state.link == null) {
            state.inFlight.set(false);
            return CompletableFuture.failedFuture(new IllegalStateException("No Content Source Is Linked"));
        }

        state.syncing = true;
        state.lastError = null;
        state.statusMessage = "Checking For Changes";
        state.notifyListeners();

        BiConsumer<String, Integer> progress = (message, percent) -> {
            if (message != null && !message.isBlank()) {
                state.statusMessage = message;
                state.notifyListeners();
            }
        };
        return CompletableFuture.supplyAsync(() -> requireInstance(state), SYNC_WORKER)
                .thenComposeAsync(managed -> prepareTarget(state, managed).thenComposeAsync(target ->
                        preparePlan(state, state.link, target, LifecycleManager.isLocal(managed), progress), SYNC_WORKER), SYNC_WORKER)
                .handleAsync((prepared, failure) -> {
            try {
                if (failure != null) {
                    logSyncFailure(state, "Check Server Content Sync", failure);
                    String message = cleanErrorMessage(failure);
                    state.lastError = message;
                    state.statusMessage = state.pendingCommit == null ? "Check Failed" : "Sync Commit Awaiting Settlement";
                    state.syncing = false;
                    state.notifyListeners();
                    throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
                }
                if (closed) {
                    prepared.close();
                    state.syncing = false;
                    state.notifyListeners();
                    throw new CompletionException(new IllegalStateException("Content Sync Service Is Closed"));
                }
                state.replacePlan(prepared);
                ServerContentSync.SyncPlan plan = prepared.plan();
                state.lastCheckedAt = System.currentTimeMillis();
                state.lastError = null;
                state.statusMessage = plan.hasChanges() || !plan.unavailable().isEmpty() ? plan.summary() : "Up To Date";
                state.syncing = false;
                state.notifyListeners();
                return state.pendingPreview;
            } finally {
                state.inFlight.set(false);
            }
        }, SYNC_WORKER);
    }

    private CompletableFuture<ServerContentSyncProvider.ApplyOutcome> runApplyFuture(ServerSyncState state, boolean explicitUserAction) {
        return runApplyFuture(state, explicitUserAction, null);
    }

    private CompletableFuture<ServerContentSyncProvider.ApplyOutcome> runApplyFuture(
            ServerSyncState state,
            boolean explicitUserAction,
            BiConsumer<String, Integer> externalProgress) {
        if (closed) {
            return CompletableFuture.failedFuture(new IllegalStateException("Content Sync Service Is Closed"));
        }
        if (!state.inFlight.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new AlreadyRunningException("A Sync Operation Is Already Running For This Server"));
        }
        if (state.link == null) {
            state.inFlight.set(false);
            return CompletableFuture.failedFuture(new IllegalStateException("No Content Source Is Linked"));
        }

        state.syncing = true;
        state.lastError = null;
        state.statusMessage = "Preparing Server Sync";
        state.notifyListeners();
        if (externalProgress != null) {
            externalProgress.accept("Preparing Server Sync", 10);
        }

        return CompletableFuture.supplyAsync(() -> requireInstance(state), SYNC_WORKER)
                .thenComposeAsync(managed -> prepareTarget(state, managed).thenComposeAsync(target -> {
                    SyncLinkConfig config = state.link;
                    PreparedPlan reusable = explicitUserAction ? state.takeReusablePlan(config, target) : null;
                    if (!explicitUserAction) state.clearPlan(false);
                    BiConsumer<String, Integer> progress = (message, percent) -> forwardProgress(state, externalProgress, message, percent, 10, 65);
                    CompletableFuture<PreparedPlan> plan = reusable == null ? preparePlan(state, config, target, LifecycleManager.isLocal(managed), progress)
                            : CompletableFuture.completedFuture(reusable);
                    return plan.thenComposeAsync(prepared -> applyPrepared(state, managed, target, config, prepared, explicitUserAction, externalProgress),
                            SYNC_WORKER);
                }, SYNC_WORKER), SYNC_WORKER).handleAsync((record, failure) -> {
            try {
                if (failure != null) {
                    logSyncFailure(state, "Apply Server Content Sync", failure);
                    TreeCommit.Rejected rejected = TreeCommit.Rejected.find(failure);
                    PendingCommit pending = state.pendingCommit;
                    if (rejected != null && pending != null && pending.operationId().equals(rejected.operationId())) {
                        try {
                            finishPendingCommit(state, false);
                        } catch (RuntimeException settlementFailure) {
                            failure.addSuppressed(settlementFailure);
                        }
                    }
                    String message = cleanErrorMessage(failure);
                    state.clearPlan(false);
                    state.lastError = message;
                    state.statusMessage = state.pendingCommit == null ? "Sync Failed" : "Sync Commit Awaiting Settlement";
                    state.syncing = false;
                    state.notifyListeners();
                    throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
                }
                ServerContentSync.SyncResult result = record.result();
                ServerContentSyncProvider.ApplyOutcome outcome = toOutcome(result, record.preview().unavailable().size());
                state.lastApplyStatus = result.status();
                state.lastError = null;
                state.statusMessage = outcome.message();
                if (result.status() == ServerContentSync.Status.APPLIED || result.status() == ServerContentSync.Status.NO_CHANGES) {
                    state.clearPlan(true);
                    if (!record.preview().unavailable().isEmpty()) {
                        var preview = record.preview();
                        state.pendingPreview = new ServerContentSyncProvider.PlanPreview(preview.sourceId(), preview.sourceName(), preview.revision(), false,
                                outcome.message(), List.of(), List.of(), List.of(), List.of(), List.of(), 0, preview.unavailable(), false);
                    }
                    if (result.appliedRevision() != null && !result.appliedRevision().isBlank()) {
                        updateLastSyncedRevision(state, result.appliedRevision());
                    }
                } else {
                    state.clearPlan(false);
                    state.pendingPreview = record.preview();
                }
                state.syncing = false;
                state.notifyListeners();
                return outcome;
            } finally {
                state.inFlight.set(false);
            }
        }, SYNC_WORKER);
    }

    private CompletableFuture<ApplyRecord> applyPrepared(ServerSyncState state, Instance managed, BackendSyncTarget target, SyncLinkConfig config,
                                                         PreparedPlan prepared, boolean explicitUserAction, BiConsumer<String, Integer> progress) {
        return CompletableFuture.completedFuture(prepared.plan()).thenCompose(plan -> {
            if (closed) throw new IllegalStateException("Content Sync Service Is Closed");
            ServerContentSyncProvider.PlanPreview preview = toPreview(plan);
            state.pendingPreview = preview;
            state.lastCheckedAt = System.currentTimeMillis();
            state.statusMessage = plan.hasChanges() ? "Applying Server Changes" : "Up To Date";
            state.notifyListeners();
            if (progress != null) progress.accept(plan.hasChanges() ? "Preparing Server Changes" : "Up To Date", plan.hasChanges() ? 80 : 100);

            return syncEngine.apply(plan, target, config.applyPolicy(), explicitUserAction, tempRoot,
                    (message, percent) -> forwardProgress(state, progress, message, percent, 80, 19),
                    (operationId, restart) -> rememberCommit(state, target, operationId, restart, plan.appliedRevision())
            ).thenApplyAsync(result -> {
                if (result.status() == ServerContentSync.Status.APPLIED) {
                    invalidateCommittedRoot(managed);
                    if (state.pendingCommit != null) finishPendingCommit(state, true);
                }
                if (progress != null) {
                    boolean ready = result.status() == ServerContentSync.Status.APPLIED || result.status() == ServerContentSync.Status.NO_CHANGES;
                    progress.accept(ready && plan.unavailable().isEmpty() ? "Server Content Ready" : toOutcome(result, plan.unavailable().size()).message(),
                            ready ? 100 : -1);
                }
                return new ApplyRecord(result, preview);
            }, SYNC_WORKER);
        }).whenCompleteAsync((result, failure) -> prepared.close(), SYNC_WORKER);
    }

    private static void forwardProgress(ServerSyncState state, BiConsumer<String, Integer> progress,
                                        String message, Integer percent, int start, int span) {
        String status = message == null || message.isBlank() ? "Syncing Content" : message;
        if (!status.equals(state.statusMessage)) {
            state.statusMessage = status;
            state.notifyListeners();
        }
        if (progress != null) {
            int scaled = percent == null || percent < 0 ? -1 : start + Math.min(100, percent) * span / 100;
            progress.accept(status, scaled);
        }
    }

    private void updateLastSyncedRevision(ServerSyncState state, String revision) {
        if (Objects.equals(state.link.lastSyncedRevision(), revision)) return;
        try {
            saveLinkState(state, state.link.withLastSyncedRevision(revision), null);
        } catch (IOException failure) {
            ReLog.logger(LogTypes.FILESYSTEM)
                    .source(LogSource.application("Remotely"))
                    .component(DesktopServerContentSyncService.class)
                    .operation("Save Sync Revision")
                    .warn("Could Not Persist Last Synced Revision", failure);
        }
    }

    private CompletableFuture<BackendSyncTarget> prepareTarget(ServerSyncState state, Instance managed) {
        BackendSyncTarget target = buildTarget(managed);
        if (state.pendingCommit == null) return CompletableFuture.completedFuture(target);
        state.statusMessage = "Settling Previous Sync Commit";
        state.notifyListeners();
        return settlePendingCommit(state, managed, target).thenApply(receipt -> target);
    }

    private void rememberCommit(ServerSyncState state, BackendSyncTarget target, String operationId, boolean restartAfterCommit, String revision) {
        if (state.pendingCommit != null) throw new IllegalStateException("Previous Sync Commit Still Needs Settlement");
        PendingCommit pending = new PendingCommit(PENDING_COMMIT_VERSION, operationId, target.root().asString(),
                target.fileSystem().fileSpace(), restartAfterCommit, revision);
        ensureWatcherStarted();
        try {
            saveLinkState(state, state.link, pending);
        } catch (IOException failure) {
            throw new IllegalStateException("Could Not Save Sync Commit Before Submitting It", failure);
        }
        state.lastCommitCheck = 0L;
    }

    private CompletableFuture<TreeCommit.CommitReceipt> settlePendingCommit(ServerSyncState state, Instance managed, BackendSyncTarget target) {
        PendingCommit pending = state.pendingCommit;
        if (target.root() == null || !pending.root().equals(target.root().asString())
                || !Objects.equals(pending.fileSpace(), target.fileSystem().fileSpace())) {
            throw new IllegalStateException("The Original Sync Target Changed");
        }
        String reference = " (" + pending.operationId() + ")";
        return JvmAsyncBridge.toFuture(SyncTreeApply.status(target, pending.operationId()))
                .orTimeout(COMMIT_STATUS_TIMEOUT_SECONDS, TimeUnit.SECONDS).exceptionally(failure -> {
                    throw new IllegalStateException("Could Not Read Sync Commit " + pending.operationId(), failure);
                }).thenComposeAsync(receipt -> {
                    switch (receipt.state()) {
                        case PENDING -> throw new IllegalStateException("Previous Sync Commit Is Still Pending" + reference);
                        case MISSING -> throw new IllegalStateException("Previous Sync Commit Could Not Be Confirmed" + reference);
                        case RECOVERY -> throw new IllegalStateException("Server Sync Requires Recovery" + reference + receiptDetail(receipt));
                        case COMMITTED -> invalidateCommittedRoot(managed);
                        case CONFLICT, FAILED -> { }
                    }
                    CompletableFuture<Void> restart = pending.restartAfterCommit() ? restartAfterSettlement(target)
                            : CompletableFuture.completedFuture(null);
                    return restart.thenApplyAsync(ignored -> {
                        finishPendingCommit(state, receipt.state() == TreeCommit.State.COMMITTED);
                        state.clearPlan(true);
                        return receipt;
                    }, SYNC_WORKER);
                }, SYNC_WORKER);
    }

    private static String receiptDetail(TreeCommit.CommitReceipt receipt) {
        return receipt.detail() == null || receipt.detail().isBlank() ? "" : ": " + receipt.detail();
    }

    private static CompletableFuture<Void> restartAfterSettlement(BackendSyncTarget target) {
        return CompletableFuture.completedFuture(target).thenCompose(current -> {
            current.requireConnected();
            if (!current.supportsLifecycleControl()) throw new IllegalStateException("Server Execution Control Is Unavailable");
            return current.backend().getExecution().getStatus().orTimeout(COMMIT_STATUS_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }).<Void>thenComposeAsync(status -> {
            if (status == null) throw new IllegalStateException("Server State Is Unavailable");
            return switch (status.state()) {
                case STOPPED -> target.startServer().orTimeout(RESTART_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                case RUNNING, STARTING, SAVING -> CompletableFuture.completedFuture(null);
                default -> throw new IllegalStateException("Server State Is " + status.state());
            };
        }, SYNC_WORKER).exceptionally(failure -> {
            throw new IllegalStateException("Sync Commit Settled But Server Restart Is Unconfirmed: " + cleanErrorMessage(failure), failure);
        });
    }

    private void finishPendingCommit(ServerSyncState state, boolean committed) {
        String revision = state.pendingCommit.appliedRevision();
        SyncLinkConfig config = committed && revision != null ? state.link.withLastSyncedRevision(revision) : state.link;
        try {
            saveLinkState(state, config, null);
        } catch (IOException failure) {
            throw new IllegalStateException("Could Not Save Sync Commit Settlement", failure);
        }
    }

    private void retryPendingCommit(ServerSyncState state) {
        long lastCheck = state.lastCommitCheck;
        long now = System.nanoTime();
        if (state.inFlight.get() || lastCheck != 0L && now - lastCheck < COMMIT_RETRY_NANOS) return;
        Instance managed = resolveInstance(state);
        ServerBackend backend = managed == null ? null : managed.currentBackend();
        if (backend == null || !backend.isConnected() || !state.inFlight.compareAndSet(false, true)) return;
        state.lastCommitCheck = now;
        CompletableFuture.completedFuture(backend).thenComposeAsync(current -> {
            if (closed || state.pendingCommit == null || managed.currentBackend() != current || !current.isConnected()) {
                return CompletableFuture.<TreeCommit.CommitReceipt>completedFuture(null);
            }
            return settlePendingCommit(state, managed, syncTarget(managed, current));
        }, SYNC_WORKER).whenComplete((receipt, failure) -> {
            try {
                if (closed) return;
                if (failure != null) {
                    String message = cleanErrorMessage(failure);
                    if (!Objects.equals(state.lastError, message)) {
                        state.lastError = message;
                        state.statusMessage = "Sync Commit Awaiting Settlement";
                        state.notifyListeners();
                    }
                } else if (receipt != null) {
                    boolean committed = receipt.state() == TreeCommit.State.COMMITTED;
                    state.lastApplyStatus = committed ? ServerContentSync.Status.APPLIED : null;
                    state.lastError = committed ? null : "Previous Sync Commit Failed" + receiptDetail(receipt);
                    state.statusMessage = committed ? "Server Content Synced" : "Sync Ready To Retry";
                    state.notifyListeners();
                }
            } finally {
                state.inFlight.set(false);
            }
        });
    }

    private BackendSyncTarget buildTarget(Instance managed) {
        ServerBackend backend = managed.getBackend();
        if (backend == null) {
            throw new IllegalStateException("Server Backend Is Unavailable");
        }
        if (!backend.isConnected()) {
            backend.connect();
        }
        if (!backend.isConnected()) {
            throw new IllegalStateException("Server Backend Could Not Connect");
        }
        return syncTarget(managed, backend);
    }

    private BackendSyncTarget syncTarget(Instance managed, ServerBackend backend) {
        if (!supportsFileSync(backend)) {
            throw new UnsupportedOperationException("This Server Backend Does Not Support File Sync");
        }
        Path root = managed.getPath() == null || managed.getPath().isBlank() ? null : Path.of(managed.getPath());
        return new BackendSyncTarget(managed.getInstanceId(), backend, root);
    }

    private void invalidateCommittedRoot(Instance managed) {
        if (!LifecycleManager.isLocal(managed) || managed.getPath() == null || managed.getPath().isBlank()) return;
        try {
            Path root = Path.of(managed.getPath()).toRealPath();
            WatchedRoot watched;
            synchronized (watcherLock) {
                watched = watchedRoots.get(root);
            }
            if (watched != null) watched.committedMutation();
        } catch (IOException | InvalidPathException ignored) {
        }
    }

    private CompletableFuture<PreparedPlan> preparePlan(ServerSyncState state, SyncLinkConfig config, BackendSyncTarget target, boolean local,
                                                         BiConsumer<String, Integer> progress) {
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Content Sync Service Is Closed"));
        if (config.sourceKind() == SyncLinkConfig.SourceKind.LOCAL_INSTANCE) {
            LocalInstanceSyncSource source = buildLocalInstanceSource(state, config, progress);
            return syncEngine.planRelaunched(source, target, local, tempRoot, progress).thenApply(plan -> new PreparedPlan(plan, null));
        }

        return trackedRelease(config, progress).thenComposeAsync(release -> stageTrackedRelease(release, progress)
                .thenComposeAsync(stage -> CompletableFuture.completedFuture(stage).thenCompose(open ->
                        syncEngine.plan(open.source(release.trackedManifest), target, tempRoot, progress))
                        .thenApply(plan -> new PreparedPlan(plan, stage))
                        .whenCompleteAsync((plan, failure) -> {
                            if (failure != null) stage.close();
                        }, SYNC_WORKER), SYNC_WORKER), SYNC_WORKER);
    }

    private LocalInstanceSyncSource buildLocalInstanceSource(ServerSyncState state, SyncLinkConfig config, BiConsumer<String, Integer> progress) {
        WatchSource source = watchSource(state, config);
        if (source == null) throw new IllegalStateException("Linked Relaunched Instance Folder Is Unavailable: " + config.sourceId());
        Path root = source.root.path;
        String displayName = config.sourceName().isBlank()
                ? (root.getFileName() == null ? root.toString() : root.getFileName().toString())
                : config.sourceName();
        if (progress != null) progress.accept("Scanning Instance Files", 10);
        TreeSnapshot snapshot;
        try {
            Files.createDirectories(tempRoot);
            snapshot = source.root.capture(source.treeSelection, config.syncMode() == SyncLinkConfig.SyncMode.LIVE);
        } catch (IOException failure) {
            throw new CompletionException(failure);
        }
        ResourceCache cache = Rebase.get().getCacheManager();
        PackOriginRef origin = externalPackOrigin(config.sourceId(), root);
        return new LocalInstanceSyncSource(root, config.sourceId(), displayName,
                () -> CompletableFuture.completedFuture(readLocalInstanceInventory(root, snapshot)),
                this::contentProvider, config.effectiveFiles(), SYNC_WORKER, tempRoot, cache, source.root.tree,
                () -> CompletableFuture.completedFuture(snapshot), origin, source.root.resolver(cache));
    }

    private PackOriginRef externalPackOrigin(String sourceId, Path root) {
        if (!Files.notExists(root.resolve("instance.properties"), LinkOption.NOFOLLOW_LINKS)
                || !Files.notExists(PackProfiles.profilePath(root), LinkOption.NOFOLLOW_LINKS)) return null;
        return discovery.findDetails(sourceId)
                .filter(details -> DesktopRelaunchedInstanceDiscovery.sameInstance(details.option().path(), root.toString()))
                .map(DesktopRelaunchedInstanceDiscovery.DiscoveredInstance::externalPackOrigin).orElse(null);
    }

    private CompletableFuture<OnlineResourceVersion> trackedRelease(SyncLinkConfig config, BiConsumer<String, Integer> progress) {
        ReStudio reStudio;
        try {
            reStudio = ReStudio.getInstance();
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Sign In To ReStudio To Sync A Tracked Pack", failure);
        }
        if (reStudio == null || !reStudio.isAuthenticated()) {
            throw new IllegalStateException("Sign In To ReStudio To Sync A Tracked Pack");
        }
        String slug = config.sourceId();
        if (slug.isBlank()) {
            throw new IllegalStateException("Tracked Pack Slug Is Required");
        }
        if (progress != null) {
            progress.accept("Fetching Tracked Pack Release", 10);
        }
        ContentProvider trackedProvider = contentProvider("ReStudio");
        if (trackedProvider == null) throw new IllegalStateException("Tracked Pack Provider Is Unavailable");
        return trackedProvider.getLatestCompatibleVersion(slug, null, ResourceType.MODPACK).thenApply(latest -> {
            if (latest == null || latest.isEmpty() || latest.get().trackedManifest == null) {
                throw new IllegalStateException("Tracked Pack Not Found Or Has No Published Version: " + slug);
            }
            return latest.get();
        });
    }

    private CompletableFuture<PackEngine.TrackedSyncStage> stageTrackedRelease(OnlineResourceVersion version, BiConsumer<String, Integer> progress) {
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Content Sync Service Is Closed"));
        try {
            Path work = Files.createDirectories(ContentSyncScratch.work(tempRoot).resolve("tracked-work")).toRealPath();
            List<ContentProvider> providers = List.copyOf(resolveContentProviders().values());
            IRebaseManager manager = Rebase.get();
            PackEngine.TrackedSyncCache cache = new PackEngine.TrackedSyncCache(tempRoot.resolve("tracked-cache").resolve("blobs"), manager.getCacheManager());
            DesktopPackEnvironment environment = new DesktopPackEnvironment(work, work, true,
                    ClientContentEnvironment.network(Executors.IO), SYNC_WORKER, providers,
                    manager.getResourceMetadataManager(), SyncPackRegistry.INSTALLERS, JvmInstancePaths.INSTANCE, new SyncPackRegistry());
            return CompletableFuture.completedFuture(environment).thenCompose(open ->
                    new PackEngine(open).stageTrackedModpack(contentProvider("ReStudio"), version, true, cache, progress))
                    .whenCompleteAsync((stage, failure) -> {
                        try {
                            environment.close();
                        } catch (IOException | RuntimeException cleanup) {
                            if (stage != null) stage.close();
                            if (failure != null) failure.addSuppressed(cleanup);
                            else throw new CompletionException(cleanup);
                        }
                    }, SYNC_WORKER);
        } catch (IOException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private final class SyncPackRegistry implements DesktopPackEnvironment.Registry {
        private static final InstallerProcesses INSTALLERS = new InstallerProcesses() {
            @Override public int run(Kind kind, List<String> command, Path directory, Consumer<String> output) { throw unavailable(); }
            @Override public boolean unresolved() { return false; }
        };

        @Override public void requireCurrent() throws IOException {
            if (closed) throw new IOException("Content Sync Service Is Closed");
        }
        @Override public void requireProfileClient() { throw unavailable(); }
        @Override public void requireClient(InstanceProfile profile) { throw unavailable(); }
        @Override public InstanceEdit edit(Instance instance) { throw unavailable(); }
        @Override public Instance resolve(InstanceProfile profile) { throw unavailable(); }
        @Override public FileSystemProvider files(InstanceEdit instance) { throw unavailable(); }
        @Override public CompletableFuture<Void> save(InstanceEdit instance) { throw unavailable(); }
        @Override public void publish(InstanceEdit instance, Path stage, String leaf) { throw unavailable(); }
        @Override public boolean publicationSettled() { return true; }
        @Override public void close() { }

        private static UnsupportedOperationException unavailable() {
            return new UnsupportedOperationException("Tracked Sync Only Stages Pack Files");
        }
    }

    private ContentProvider contentProvider(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        Map<String, ContentProvider> providers = resolveContentProviders();
        return providers.get(name.trim().toLowerCase(Locale.ROOT));
    }

    private Map<String, ContentProvider> resolveContentProviders() {
        synchronized (providerCacheLock) {
            if (cachedContentProviders != null) return cachedContentProviders;
            IRebaseManager manager = Rebase.get();
            if (manager == null || manager.getResourceProviders() == null) return Map.of();
            List<IResourceProvider> adapters = new ArrayList<>();
            adapters.add(manager.getResourceProviders().stream().filter(TrackedModpackProvider.class::isInstance)
                    .map(TrackedModpackProvider.class::cast).findFirst().orElseGet(TrackedModpackProvider::new));
            manager.getResourceProviders().stream().filter(JvmAsyncResourceProviderAdapter.class::isInstance)
                    .filter(provider -> !(provider instanceof TrackedModpackProvider)).forEach(adapters::add);
            Map<String, ContentProvider> mapped = new LinkedHashMap<>();
            for (ContentProvider provider : ClientContentEnvironment.providers(adapters)) {
                mapped.putIfAbsent(provider.getName().toLowerCase(Locale.ROOT), provider);
            }
            cachedContentProviders = Map.copyOf(mapped);
            return cachedContentProviders;
        }
    }

    private List<InstalledResource> readLocalInstanceInventory(Path root, TreeSnapshot snapshot) {
        ResourceMetadataManager external = relaunchedMetadata();
        IRebaseManager manager = Rebase.get();
        ResourceMetadataManager local = manager == null ? null : manager.getResourceMetadataManager();
        List<InstalledResource> resources = new ArrayList<>();
        for (TreeEntry entry : snapshot.entries()) {
            String hash = entry.sha1();
            if (hash == null) continue;
            ResourceMetadata found = external == null ? null : external.get(hash);
            if ((found == null || found.providerName == null || found.projectId == null) && local != null) found = local.get(hash);
            if (found == null || found.providerName == null || found.projectId == null) continue;
            Path relative = Path.of(entry.path());
            String directory = relative.getName(0).toString();
            ResourceType type = ResourceType.MOD;
            for (ResourceType candidate : ResourceType.values()) {
                if (directory.equalsIgnoreCase(candidate.getDirectoryName())) {
                    type = candidate;
                    break;
                }
            }
            String name = relative.getFileName().toString();
            InstalledResource resource = new InstalledResource(root.resolve(relative), type, name, !name.toLowerCase(Locale.ROOT).endsWith(".disabled"));
            resource.setFileHash(hash);
            resource.setProviderName(found.providerName);
            resource.setProjectId(found.projectId);
            resource.setVersionId(found.versionId);
            resources.add(resource);
        }
        return resources;
    }

    private ResourceMetadataManager relaunchedMetadata() {
        Path root = UserDataPaths.appDir("relaunched");
        Path file = AppStoragePaths.state(root).resolve("resource-metadata.json");
        synchronized (externalMetadataLock) {
            try {
                VerifiedTransfer.Stamp stamp = VerifiedTransfer.witness(file);
                if (!stamp.equals(relaunchedMetadataStamp)) {
                    ResourceMetadataManager fresh = new ResourceMetadataManager(root);
                    if (stamp.equals(VerifiedTransfer.witness(file))) {
                        relaunchedMetadata = fresh;
                        relaunchedMetadataStamp = stamp;
                    }
                }
            } catch (IOException | RuntimeException ignored) {
                relaunchedMetadata = null;
                relaunchedMetadataStamp = null;
            }
            return relaunchedMetadata;
        }
    }

    private Path resolveLocalInstanceRoot(String sourceId) {
        if (sourceId == null || sourceId.isBlank()) {
            return null;
        }
        try {
            Path direct = Path.of(sourceId.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(direct, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(direct)) {
                return direct.toRealPath();
            }
        } catch (IOException | InvalidPathException ignored) {
        }
        return discovery.find(sourceId).map(option -> {
            try {
                return Path.of(option.path()).toRealPath();
            } catch (IOException | InvalidPathException ignored) {
                return null;
            }
        }).orElse(null);
    }

    private WatchSource watchSource(ServerSyncState state, SyncLinkConfig config) {
        WatchSource source = state.watchSource;
        if (source != null && config.sourceId().equals(source.id) && config.effectiveFiles().equals(source.selection)
                && Files.isDirectory(source.root.path, LinkOption.NOFOLLOW_LINKS)) return source;
        return watchSource(state, config, resolveLocalInstanceRoot(config.sourceId()));
    }

    private WatchSource watchSource(ServerSyncState state, SyncLinkConfig config, Path path) {
        if (path == null || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return null;
        synchronized (watcherLock) {
            if (closed) return null;
            try {
                WatchedRoot root = watchedRoots.get(path);
                if (root == null) {
                    root = new WatchedRoot(path);
                    watchedRoots.put(path, root);
                }
                WatchSource source = new WatchSource(config.sourceId(), root, config.effectiveFiles());
                state.watchSource = source;
                return source;
            } catch (RuntimeException failure) {
                logSyncFailure(state, "Watch Relaunched Instance", failure);
                return null;
            }
        }
    }

    private static TreeSnapshot captureWatched(WatchSource source) {
        try {
            return source.capture();
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private record WatchFile(String witness, String sha256) { }

    private static final class WatchSource {
        private final String id;
        private final WatchedRoot root;
        private final PathSelection selection;
        private final TreeSelection treeSelection;
        private final TreeSelection triggers;
        private TreeSnapshot observed;
        private List<WatchFile> files;
        private volatile List<WatchFile> baseline;
        private List<WatchFile> pending;
        private long changedAt;

        private WatchSource(String id, WatchedRoot root, PathSelection selection) {
            this.id = id;
            this.root = root;
            this.selection = selection;
            this.treeSelection = LocalInstanceSyncSource.treeSelection(selection);
            Set<String> includes = new HashSet<>(selection.included());
            if (includes.isEmpty() || includes.equals(DEFAULT_INCLUDED_FOLDERS)) includes = WATCH_FOLDERS;
            else if (includes.remove(".")) includes.addAll(WATCH_FOLDERS);
            this.triggers = new TreeSelection(includes, Set.of(), treeSelection.maxEntries(), treeSelection.maxDepth());
        }

        private TreeSnapshot capture() throws IOException {
            return root.capture(treeSelection, true);
        }

        private List<WatchFile> observe(TreeSnapshot snapshot) {
            if (observed != snapshot) {
                files = snapshot.entries().stream().filter(entry -> entry.kind() == TreeEntry.Kind.FILE && triggers.includes(entry.path()))
                        .filter(entry -> {
                            Path path = Path.of(entry.path());
                            return selection.includes(entry.path(), true) && !LocalInstanceSyncSource.isTemporaryOrPartialFile(path);
                        }).map(entry -> new WatchFile(entry.witness(), entry.sha256())).toList();
                observed = snapshot;
            }
            return files;
        }
    }

    private final class WatchedRoot {
        private record DirectoryIdentity(Object key, FileTime created) { }

        private final Path path;
        private final JvmTreeIndex tree;
        private final Map<Path, WatchKey> directories = new HashMap<>();
        private final Set<TreeSelection> registered = new HashSet<>();
        private final Set<Path> pendingDirectories = new LinkedHashSet<>();
        private WatchService events;
        private JvmPackResolver resolver;
        private DirectoryIdentity identity;

        private WatchedRoot(Path path) {
            this.path = path;
            this.tree = new JvmTreeIndex("relaunched:" + path, path, Runnable::run);
        }

        private synchronized JvmPackResolver resolver(ResourceCache cache) {
            if (resolver == null) {
                resolver = new JvmPackResolver(tree, path, tempRoot, null, false, JvmInstancePaths.INSTANCE,
                        DesktopServerContentSyncService.this::contentProvider, cache, SYNC_WORKER);
            }
            return resolver;
        }

        private synchronized TreeSnapshot capture(TreeSelection selection, boolean live) throws IOException {
            if (closed) throw new IOException("Relaunched Instance Watch Is Closed");
            if (events == null && live) events = path.getFileSystem().newWatchService();
            if (events == null) return completedSnapshot(tree.refresh(selection, TreeEvidence.DIGESTS));
            BasicFileAttributes attributes = tree.rootAttributes();
            DirectoryIdentity current = new DirectoryIdentity(attributes.fileKey(), attributes.creationTime());
            if (!current.equals(identity)) {
                resetRegistration();
                tree.watcherEvent();
                identity = current;
            }
            drain();
            if (!registered.contains(selection)) {
                register(path, selection);
                registered.add(selection);
            }
            TreeSnapshot snapshot = completedSnapshot(tree.capture(selection, TreeEvidence.DIGESTS));
            if (drain()) throw new IOException("Relaunched Instance Changed During Capture");
            return snapshot;
        }

        private static TreeSnapshot completedSnapshot(Async<TreeSnapshot> capture) throws IOException {
            TreeSnapshot snapshot = JvmAsyncBridge.toFuture(capture).getNow(null);
            if (snapshot == null) throw new IOException("Relaunched Instance Capture Did Not Complete");
            return snapshot;
        }

        private boolean drain() throws IOException {
            boolean changed = false;
            Set<Path> removed = new HashSet<>();
            for (WatchKey key; (key = events.poll()) != null; ) {
                Path directory = (Path) key.watchable();
                if (directories.get(directory) != key) continue;
                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                        resetRegistration();
                        tree.watcherEvent();
                        return true;
                    }
                    if (!(event.context() instanceof Path child) || LocalInstanceSyncSource.isTemporaryOrPartialFile(child)) continue;
                    Path target = directory.resolve(child);
                    if (registered.stream().noneMatch(selection -> selection.traverses(relative(target)))) continue;
                    changed = true;
                    if (event.kind() != StandardWatchEventKinds.ENTRY_MODIFY) {
                        if (directories.containsKey(target)) removed.add(target);
                        if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) pendingDirectories.add(target);
                    }
                }
                if (!key.reset()) {
                    removed.add(directory);
                    pendingDirectories.add(directory);
                    changed = true;
                }
            }
            if (changed) tree.watcherEvent();
            if (!removed.isEmpty()) {
                directories.entrySet().removeIf(entry -> {
                    for (Path folder = entry.getKey(); folder != null; folder = folder.getParent()) {
                        if (removed.contains(folder)) {
                            entry.getValue().cancel();
                            return true;
                        }
                    }
                    return false;
                });
            }
            for (var iterator = pendingDirectories.iterator(); iterator.hasNext(); ) {
                Path directory = iterator.next();
                if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                    for (TreeSelection selection : registered) register(directory, selection);
                }
                iterator.remove();
            }
            return changed;
        }

        private void resetRegistration() {
            directories.values().forEach(WatchKey::cancel);
            directories.clear();
            registered.clear();
            pendingDirectories.clear();
        }

        private void register(Path start, TreeSelection selection) throws IOException {
            int depth = start.equals(path) ? 0 : path.relativize(start).getNameCount();
            if (depth > selection.maxDepth() || depth != 0 && !selection.traverses(relative(start))) return;
            Files.walkFileTree(start, Set.of(), selection.maxDepth() - depth + 1, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path folder, BasicFileAttributes attributes) throws IOException {
                    if (!folder.equals(path) && (!selection.traverses(relative(folder))
                            || LocalInstanceSyncSource.isTemporaryOrPartialFile(folder))) return FileVisitResult.SKIP_SUBTREE;
                    WatchKey key = directories.get(folder);
                    if (key == null || !key.isValid()) {
                        key = folder.register(events, StandardWatchEventKinds.ENTRY_CREATE,
                                StandardWatchEventKinds.ENTRY_DELETE, StandardWatchEventKinds.ENTRY_MODIFY);
                        if (!folder.equals(key.watchable())) throw new IOException("Relaunched Instance Watch Path Changed: " + folder);
                        directories.put(folder, key);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        }

        private String relative(Path child) {
            return path.relativize(child).toString().replace('\\', '/');
        }

        private synchronized void committedMutation() {
            tree.committedMutation();
        }

        private synchronized void retainSelections(Set<TreeSelection> selections) {
            if (!registered.retainAll(selections)) return;
            directories.entrySet().removeIf(entry -> {
                Path folder = entry.getKey();
                if (folder.equals(path) || registered.stream().anyMatch(selection -> selection.traverses(relative(folder)))) return false;
                entry.getValue().cancel();
                return true;
            });
            tree.watcherEvent();
        }

        private synchronized void stopWatching() {
            if (events == null) return;
            resetRegistration();
            try {
                events.close();
            } catch (IOException ignored) {
            }
            events = null;
            identity = null;
            committedMutation();
        }
    }

    private void checkForStoppedServer(ServerSyncState state, SyncLinkConfig config, Instance managed) {
        if (!state.stopCheckPending.compareAndSet(false, true)) return;
        CompletableFuture.completedFuture(managed).thenComposeAsync(DesktopServerContentSyncService::isServerStoppedQuickly, SYNC_WORKER)
                .whenComplete((stopped, failure) -> {
                    try {
                        if (Boolean.TRUE.equals(stopped) && !closed && state.link == config
                                && state.lastApplyStatus == ServerContentSync.Status.DEFERRED_SERVER_RUNNING) {
                            triggerWatcherApply(state, managed);
                        }
                    } finally {
                        state.stopCheckPending.set(false);
                    }
                });
    }

    private static CompletableFuture<Boolean> isServerStoppedQuickly(Instance managed) {
        InstanceState state = managed.getState();
        if (state == InstanceState.RUNNING || state == InstanceState.STARTING || state == InstanceState.STOPPING) {
            return CompletableFuture.completedFuture(false);
        }
        ServerBackend backend = managed.currentBackend();
        if (backend == null || !backend.isConnected()) return CompletableFuture.completedFuture(state == InstanceState.STOPPED);
        ExecutionProvider execution = backend.getExecution();
        if (execution == null) return CompletableFuture.completedFuture(true);
        return execution.getStatus().orTimeout(5, TimeUnit.SECONDS).thenApply(status -> status == null || status.state() == InstanceState.STOPPED);
    }

    private static Instance resolveInstance(ServerSyncState state) {
        Instance direct = state.managed;
        if (direct != null) {
            return direct;
        }
        try {
            InstanceManager manager = InstanceManager.getInstance();
            if (manager != null) {
                Instance found = manager.getInstanceById(state.serverId);
                if (found != null) {
                    state.managed = found;
                    return found;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    private static Instance requireInstance(ServerSyncState state) {
        Instance managed = resolveInstance(state);
        if (managed == null) {
            throw new IllegalStateException("Server Instance Is Unavailable");
        }
        return managed;
    }

    private static boolean backendPotentiallySupportsSync(Instance managed) {
        try {
            ServerBackend backend = managed.getBackend();
            if (backend != null) {
                return supportsFileSync(backend);
            }
        } catch (BackendUnavailable ignored) {
            return true;
        } catch (RuntimeException ignored) {
            return true;
        }
        return true;
    }

    private static boolean supportsFileSync(ServerBackend backend) {
        if (backend.getFileSystem() == null) {
            return false;
        }
        CapabilityDescriptor files = backend.capability(CapabilityIds.FILES);
        if (files != null && !files.available()) {
            return false;
        }
        CapabilityDescriptor transfer = backend.capability(CapabilityIds.TRANSFER);
        return transfer == null || transfer.available();
    }

    private static void notifyUi(String title, String description, Notification.Type type) {
        try {
            ScreenManager.getInstance().execute(() -> new Notification(title, description, type));
        } catch (RuntimeException ignored) {
        }
    }

    private static boolean isAlreadyRunningFailure(Throwable failure) {
        Throwable cursor = failure;
        while (cursor != null) {
            if (cursor instanceof AlreadyRunningException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static void logSyncFailure(ServerSyncState state, String operation, Throwable failure) {
        ReLog.logger(LogTypes.FILESYSTEM)
                .source(LogSource.application("Remotely"))
                .component(DesktopServerContentSyncService.class)
                .operation(operation)
                .with("serverId", state.serverId)
                .warn("Server Content Sync Failed", failure);
    }

    private static String cleanErrorMessage(Throwable failure) {
        Throwable cause = unwrapCompletion(failure);
        if (cause == null || cause.getMessage() == null || cause.getMessage().isBlank()) {
            return "Unexpected Sync Error";
        }
        String top = cause.getMessage().trim();
        Throwable inner = unwrapCompletion(cause.getCause());
        if ("Pack Update Was Rolled Back".equals(top) && inner != null && inner.getMessage() != null && !inner.getMessage().isBlank()) {
            return top + ": " + inner.getMessage().trim();
        }
        return top;
    }

    private static Throwable unwrapCompletion(Throwable failure) {
        Throwable cause = failure;
        while (cause instanceof CompletionException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static ServerContentSyncProvider.LinkConfig toPublic(SyncLinkConfig config) {
        if (config == null) {
            return null;
        }
        PathSelection selection = config.effectiveFiles();
        return new ServerContentSyncProvider.LinkConfig(
                config.sourceKind() == SyncLinkConfig.SourceKind.TRACKED_PACK
                        ? ServerContentSyncProvider.SOURCE_TRACKED_PACK
                        : ServerContentSyncProvider.SOURCE_LOCAL_INSTANCE,
                config.sourceId(),
                config.sourceName(),
                config.syncMode() == SyncLinkConfig.SyncMode.PUBLISHER_FIRST
                        ? ServerContentSyncProvider.MODE_PUBLISHER_FIRST
                        : ServerContentSyncProvider.MODE_LIVE,
                switch (config.applyPolicy()) {
                    case MANUAL -> ServerContentSyncProvider.POLICY_MANUAL;
                    case AUTO_WHEN_STOPPED -> ServerContentSyncProvider.POLICY_AUTO_WHEN_STOPPED;
                    case AUTO_WITH_RESTART -> ServerContentSyncProvider.POLICY_AUTO_WITH_RESTART;
                },
                selection.included().stream().sorted().toList(),
                selection.excluded().stream().sorted().toList(),
                config.lastSyncedRevision()
        );
    }

    private SyncLinkConfig toInternal(ServerContentSyncProvider.LinkConfig config, SyncLinkConfig previous) {
        Objects.requireNonNull(config, "config");
        SyncLinkConfig.SourceKind kind = isTrackedPackKind(config.sourceKind())
                ? SyncLinkConfig.SourceKind.TRACKED_PACK
                : SyncLinkConfig.SourceKind.LOCAL_INSTANCE;
        String sourceId = config.sourceId() == null ? "" : config.sourceId().trim();
        if (sourceId.isBlank()) {
            throw new IllegalArgumentException("Content Source Is Required");
        }
        String sourceName = config.sourceName() == null ? "" : config.sourceName().trim();
        if (sourceName.isBlank() && kind == SyncLinkConfig.SourceKind.LOCAL_INSTANCE) {
            sourceName = discovery.find(sourceId)
                    .map(ServerContentSyncProvider.InstanceOption::name)
                    .orElse(sourceId);
        }
        SyncLinkConfig.SyncMode mode = isPublisherFirstMode(config.syncMode())
                ? SyncLinkConfig.SyncMode.PUBLISHER_FIRST
                : SyncLinkConfig.SyncMode.LIVE;
        SyncLinkConfig.ApplyPolicy policy = parseApplyPolicy(config.applyPolicy());
        PathSelection selection = toPathSelection(config.includedFiles(), config.excludedFiles());

        String lastRevision = config.lastSyncedRevision();
        if ((lastRevision == null || lastRevision.isBlank())
                && previous != null
                && previous.sourceKind() == kind
                && previous.sourceId().equals(sourceId)) {
            lastRevision = previous.lastSyncedRevision();
        }
        return new SyncLinkConfig(kind, sourceId, sourceName, mode, policy, selection, lastRevision);
    }

    private static PathSelection toPathSelection(List<String> included, List<String> excluded) {
        boolean noIncluded = included == null || included.isEmpty();
        boolean noExcluded = excluded == null || excluded.isEmpty();
        if (noIncluded && noExcluded) {
            return SyncLinkConfig.defaultFileSelection();
        }
        Set<String> includeSet = noIncluded ? Set.of() : new LinkedHashSet<>(included);
        Set<String> excludeSet = noExcluded ? Set.of() : new LinkedHashSet<>(excluded);
        return new PathSelection(includeSet, excludeSet);
    }

    private static boolean isTrackedPackKind(String sourceKind) {
        if (sourceKind == null) {
            return false;
        }
        return ServerContentSyncProvider.SOURCE_TRACKED_PACK.equalsIgnoreCase(sourceKind.trim())
                || SyncLinkConfig.SourceKind.TRACKED_PACK.name().equalsIgnoreCase(sourceKind.trim());
    }

    private static boolean isLocalInstanceKind(String sourceKind) {
        if (sourceKind == null || sourceKind.isBlank()) {
            return true;
        }
        return ServerContentSyncProvider.SOURCE_LOCAL_INSTANCE.equalsIgnoreCase(sourceKind.trim())
                || SyncLinkConfig.SourceKind.LOCAL_INSTANCE.name().equalsIgnoreCase(sourceKind.trim());
    }

    private static boolean isPublisherFirstMode(String syncMode) {
        if (syncMode == null) {
            return false;
        }
        return ServerContentSyncProvider.MODE_PUBLISHER_FIRST.equalsIgnoreCase(syncMode.trim())
                || SyncLinkConfig.SyncMode.PUBLISHER_FIRST.name().equalsIgnoreCase(syncMode.trim());
    }

    private static SyncLinkConfig.ApplyPolicy parseApplyPolicy(String applyPolicy) {
        if (applyPolicy == null || applyPolicy.isBlank()) {
            return SyncLinkConfig.ApplyPolicy.MANUAL;
        }
        String trimmed = applyPolicy.trim();
        if (ServerContentSyncProvider.POLICY_AUTO_WITH_RESTART.equalsIgnoreCase(trimmed)
                || SyncLinkConfig.ApplyPolicy.AUTO_WITH_RESTART.name().equalsIgnoreCase(trimmed)) {
            return SyncLinkConfig.ApplyPolicy.AUTO_WITH_RESTART;
        }
        if (ServerContentSyncProvider.POLICY_AUTO_WHEN_STOPPED.equalsIgnoreCase(trimmed)
                || SyncLinkConfig.ApplyPolicy.AUTO_WHEN_STOPPED.name().equalsIgnoreCase(trimmed)) {
            return SyncLinkConfig.ApplyPolicy.AUTO_WHEN_STOPPED;
        }
        return SyncLinkConfig.ApplyPolicy.MANUAL;
    }

    private static ServerContentSyncProvider.PlanPreview toPreview(ServerContentSync.SyncPlan plan) {
        List<String> skippedPaths = plan.skippedClientOnly().stream()
                .map(DesiredServerState.SkippedFile::relativePath)
                .toList();
        return new ServerContentSyncProvider.PlanPreview(
                plan.desired().sourceId(),
                plan.desired().sourceName(),
                plan.desired().revision(),
                plan.hasChanges(),
                plan.summary(),
                plan.addedPaths(),
                plan.updatedPaths(),
                plan.removedPaths(),
                plan.preservedConflicts(),
                skippedPaths,
                plan.uploadBytes(),
                plan.unavailable().stream().map(ServerContentSync.UnavailableFile::path).sorted().toList(),
                plan.blocked()
        );
    }

    private static ServerContentSyncProvider.ApplyOutcome toOutcome(ServerContentSync.SyncResult result, int unavailable) {
        String status = switch (result.status()) {
            case APPLIED -> "APPLIED";
            case NO_CHANGES -> "NO_CHANGES";
            case DEFERRED_SERVER_RUNNING -> "DEFERRED";
            case REQUIRES_MANUAL_APPROVAL -> "PENDING";
        };
        String message = switch (result.status()) {
            case APPLIED -> formatAppliedMessage(result);
            case NO_CHANGES -> "Server Is Already Up To Date";
            case DEFERRED_SERVER_RUNNING -> "Waiting For Server To Stop Before Applying Changes";
            case REQUIRES_MANUAL_APPROVAL -> "Changes Are Ready For Manual Apply";
        };
        if (unavailable > 0 && (result.status() == ServerContentSync.Status.APPLIED || result.status() == ServerContentSync.Status.NO_CHANGES)) {
            message = unavailable + " Files Unavailable On Remote Host";
        }
        return new ServerContentSyncProvider.ApplyOutcome(
                status,
                result.installed(),
                result.removed(),
                result.preserved(),
                result.conflicts(),
                result.skippedClientOnly().size(),
                unavailable,
                result.appliedRevision(),
                message
        );
    }

    private static String formatAppliedMessage(ServerContentSync.SyncResult result) {
        List<String> parts = new ArrayList<>();
        if (result.installed() > 0) {
            parts.add(result.installed() + " Installed");
        }
        if (result.removed() > 0) {
            parts.add(result.removed() + " Removed");
        }
        if (result.preserved() > 0) {
            parts.add(result.preserved() + " Preserved");
        }
        if (parts.isEmpty()) {
            return "Server Content Synced";
        }
        return "Synced " + String.join(", ", parts);
    }

    private final class DesktopContentSyncProvider implements ServerContentSyncProvider {
        private final ServerSyncState state;

        private DesktopContentSyncProvider(ServerSyncState state) {
            this.state = state;
        }

        @Override
        public boolean available() {
            return !closed;
        }

        @Override
        public String unavailableReason() {
            return closed ? "Content Sync Service Is Closed" : "";
        }

        @Override
        public StateSnapshot snapshot() {
            return state.snapshot();
        }

        @Override
        public void addListener(Consumer<StateSnapshot> listener) {
            if (listener != null && !state.listeners.contains(listener)) {
                state.listeners.add(listener);
            }
        }

        @Override
        public void removeListener(Consumer<StateSnapshot> listener) {
            if (listener != null) {
                state.listeners.remove(listener);
            }
        }

        @Override
        public InstanceSource instanceSource() {
            return DesktopServerContentSyncService.this;
        }

        @Override
        public Async<LinkConfig> saveLink(LinkConfig config) {
            return JvmAsyncBridge.fromFuture(CompletableFuture.supplyAsync(() -> {
                state.beginLinkChange();
                try {
                    SyncLinkConfig converted = toInternal(config, state.link);
                    Path watchedRoot = converted.syncMode() == SyncLinkConfig.SyncMode.LIVE
                            && converted.sourceKind() == SyncLinkConfig.SourceKind.LOCAL_INSTANCE
                            ? resolveLocalInstanceRoot(converted.sourceId()) : null;
                    saveLinkState(state, converted, null);
                    state.clearPlan(true);
                    state.lastError = null;
                    state.lastApplyStatus = null;
                    state.watchSource = null;
                    WatchSource source = watchSource(state, converted, watchedRoot);
                    if (source != null) {
                        TreeSnapshot initial = captureWatched(source);
                        if (initial != null) source.baseline = source.observe(initial);
                    }
                    state.statusMessage = "Linked";
                    if (converted.syncMode() == SyncLinkConfig.SyncMode.LIVE) ensureWatcherStarted();
                    pruneSourceRoots();
                    state.notifyListeners();
                    return toPublic(converted);
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                } finally {
                    state.inFlight.set(false);
                }
            }, SYNC_WORKER));
        }

        @Override
        public Async<Void> unlink() {
            return JvmAsyncBridge.fromFuture(CompletableFuture.runAsync(() -> {
                state.beginLinkChange();
                try {
                    saveLinkState(state, null, null);
                    state.clearPlan(true);
                    state.lastError = null;
                    state.lastApplyStatus = null;
                    state.watchSource = null;
                    state.lastCheckedAt = 0L;
                    state.statusMessage = "Not Linked";
                    pruneSourceRoots();
                    state.notifyListeners();
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                } finally {
                    state.inFlight.set(false);
                }
            }, SYNC_WORKER));
        }

        @Override
        public Async<PlanPreview> checkNow() {
            return JvmAsyncBridge.fromFuture(runCheckFuture(state, false));
        }

        @Override
        public Async<ApplyOutcome> applyNow(boolean explicitUserAction) {
            return JvmAsyncBridge.fromFuture(runApplyFuture(state, explicitUserAction));
        }

    }

    private final class ServerSyncState {
        private final String serverId;
        private final AtomicBoolean inFlight = new AtomicBoolean(false);
        private final AtomicBoolean stopCheckPending = new AtomicBoolean();
        private final CopyOnWriteArrayList<Consumer<ServerContentSyncProvider.StateSnapshot>> listeners = new CopyOnWriteArrayList<>();
        private final Object planLock = new Object();
        private volatile Instance managed;
        private volatile SyncLinkConfig link;
        private volatile PendingCommit pendingCommit;
        private volatile long lastCommitCheck;
        private volatile boolean syncing;
        private volatile String statusMessage = "Not Linked";
        private PreparedPlan pendingPlan;
        private volatile ServerContentSyncProvider.PlanPreview pendingPreview;
        private volatile String lastError;
        private volatile long lastCheckedAt;
        private volatile ServerContentSync.Status lastApplyStatus;
        private volatile WatchSource watchSource;

        private ServerSyncState(String serverId) {
            this.serverId = serverId;
        }

        private void beginLinkChange() {
            if (closed) throw new IllegalStateException("Content Sync Service Is Closed");
            if (!inFlight.compareAndSet(false, true)) throw new AlreadyRunningException("A Sync Operation Is Already Running For This Server");
            if (pendingCommit != null) {
                inFlight.set(false);
                throw new IllegalStateException("Previous Sync Commit Must Settle Before Changing The Link");
            }
        }

        private void replacePlan(PreparedPlan next) {
            PreparedPlan previous;
            synchronized (planLock) {
                previous = pendingPlan;
                pendingPlan = next;
                pendingPreview = next == null ? null : toPreview(next.plan());
            }
            if (previous != null && previous != next) {
                previous.close();
            }
        }

        private void clearPlan(boolean clearPreview) {
            PreparedPlan previous;
            synchronized (planLock) {
                previous = pendingPlan;
                pendingPlan = null;
                if (clearPreview) {
                    pendingPreview = null;
                }
            }
            if (previous != null) {
                previous.close();
            }
        }

        private PreparedPlan takeReusablePlan(SyncLinkConfig config, BackendSyncTarget target) {
            PreparedPlan candidate;
            synchronized (planLock) {
                candidate = pendingPlan;
                pendingPlan = null;
            }
            if (candidate == null) {
                return null;
            }
            Path stage = candidate.plan().stageDir();
            boolean validStage = stage != null && Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS);
            boolean sameSource = config.sourceId().equals(candidate.plan().desired().sourceId())
                    || (config.sourceKind() == SyncLinkConfig.SourceKind.LOCAL_INSTANCE
                    && DesktopRelaunchedInstanceDiscovery.sameInstance(config.sourceId(), candidate.plan().desired().sourceId()));
            if (validStage && sameSource && candidate.plan().reusableFor(target)) {
                return candidate;
            }
            candidate.close();
            return null;
        }

        private ServerContentSyncProvider.StateSnapshot snapshot() {
            return new ServerContentSyncProvider.StateSnapshot(
                    !closed,
                    closed ? "Content Sync Service Is Closed" : "",
                    toPublic(link),
                    syncing,
                    statusMessage,
                    pendingPreview,
                    lastError,
                    lastCheckedAt
            );
        }

        private void notifyListeners() {
            if (listeners.isEmpty()) {
                return;
            }
            ServerContentSyncProvider.StateSnapshot current = snapshot();
            for (Consumer<ServerContentSyncProvider.StateSnapshot> listener : listeners) {
                try {
                    listener.accept(current);
                } catch (RuntimeException failure) {
                    ReLog.logger(LogTypes.APPLICATION)
                            .source(LogSource.application("Remotely"))
                            .component(DesktopServerContentSyncService.class)
                            .warn("Content Sync Listener Failed", failure);
                }
            }
        }
    }

    private record PreparedPlan(ServerContentSync.SyncPlan plan, PackEngine.TrackedSyncStage tracked) implements AutoCloseable {
        @Override public void close() {
            try {
                plan.close();
            } finally {
                if (tracked != null) tracked.close();
            }
        }
    }

    private record ApplyRecord(ServerContentSync.SyncResult result, ServerContentSyncProvider.PlanPreview preview) { }

    private record StoredLink(SyncLinkConfig config, PendingCommit pendingCommit) { }

    private record PendingCommit(int version, String operationId, String root, FileSpace fileSpace,
                                 boolean restartAfterCommit, String appliedRevision) {
        private PendingCommit {
            if (version != PENDING_COMMIT_VERSION || operationId == null || root == null || root.isBlank()
                    || appliedRevision != null && appliedRevision.isBlank()) {
                throw new IllegalArgumentException("Invalid Pending Sync Commit");
            }
        }
    }

    private static final class AlreadyRunningException extends IllegalStateException {
        private AlreadyRunningException(String message) {
            super(message);
        }
    }

}
