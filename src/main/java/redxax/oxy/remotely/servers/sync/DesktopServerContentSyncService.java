package redxax.oxy.remotely.servers.sync;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import redxax.oxy.remotely.DesktopRemotelyPaths;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.LinkConfig;
import restudio.rebase.IRebaseManager;
import restudio.rebase.Rebase;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.BackendUnavailable;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.ExecutionProvider;
import restudio.rebase.backend.ExecutionStatus;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.PathSelection;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.impl.ControllerTrashFileSystem;
import restudio.rebase.backend.impl.LocalBackend;
import restudio.rebase.backend.impl.ReStudioBackend;
import restudio.rebase.backend.impl.SshBackend;
import restudio.rebase.content.jvm.BackendSyncTarget;
import restudio.rebase.content.jvm.ContentFiles;
import restudio.rebase.content.jvm.DesiredServerState;
import restudio.rebase.content.jvm.LocalInstanceSyncSource;
import restudio.rebase.content.jvm.PackPaths;
import restudio.rebase.content.jvm.ResourceSideClassifier;
import restudio.rebase.content.jvm.ServerContentSync;
import restudio.rebase.content.jvm.SyncLinkConfig;
import restudio.rebase.content.jvm.SyncSource;
import restudio.rebase.content.jvm.TrackedPackSyncSource;
import restudio.rebase.content.jvm.VerifiedTransfer;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.resource.InstalledResource;
import restudio.rebase.resource.ResourceMetadata;
import restudio.rebase.resource.ResourceMetadataManager;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.provider.AsyncContentProvider;
import restudio.rebase.resource.provider.AsyncCurseForgeProvider;
import restudio.rebase.resource.provider.AsyncResourceProvider;
import restudio.rebase.resource.provider.ContentProvider;
import restudio.rebase.resource.provider.CurseForgeContent;
import restudio.rebase.resource.provider.IResourceProvider;
import restudio.rebase.resource.provider.JvmAsyncResourceProviderAdapter;
import restudio.rebase.resource.provider.OnlineResourceVersion;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import restudio.rebase.resource.provider.ResourceProviderTransport;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rebase.resource.provider.TrackedModpackProvider;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.modpack.TrackedModpackManifest;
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
import java.io.InputStream;
import java.io.Reader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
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
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class DesktopServerContentSyncService implements AutoCloseable, ServerContentSyncProvider.InstanceSource {
    private static final long WATCH_POLL_SECONDS = 2L;
    private static final long WATCH_DEBOUNCE_NANOS = TimeUnit.MILLISECONDS.toNanos(1500L);
    private static final Set<String> WATCH_FOLDERS = Set.of("mods", "config");
    private static final Set<String> DEFAULT_INCLUDED_FOLDERS = Set.copyOf(SyncLinkConfig.DEFAULT_SYNC_FOLDERS);
    private static final int MAX_FINGERPRINT_DEPTH = 16;
    private static final int MAX_FINGERPRINT_FILES = 50_000;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Type HASH_CACHE_TYPE = new TypeToken<Map<String, CachedHashEntry>>() { }.getType();

    private static volatile DesktopServerContentSyncService instance;

    private final Path linksFile;
    private final Path tempRoot;
    private final DesktopRelaunchedInstanceDiscovery discovery;
    private final ServerContentSync syncEngine;
    private final Object storeLock = new Object();
    private final Object watcherLock = new Object();
    private final Object providerCacheLock = new Object();
    private final Object externalMetadataLock = new Object();
    private final Map<String, SyncLinkConfig> persistedLinks = new LinkedHashMap<>();
    private final ConcurrentHashMap<String, ServerSyncState> states = new ConcurrentHashMap<>();
    private ScheduledExecutorService watcher;
    private volatile boolean closed;
    private Map<String, ContentProvider> cachedContentProviders;
    private long relaunchedMetadataMtime = Long.MIN_VALUE;
    private Map<String, ExternalMetadataEntry> relaunchedMetadata = Map.of();

    private DesktopServerContentSyncService() {
        this(
                AppStoragePaths.meta(DesktopRemotelyPaths.appDir()).resolve("content-sync-links.json"),
                DesktopRemotelyPaths.appDir().resolve("tmp").resolve("content-sync"),
                new DesktopRelaunchedInstanceDiscovery()
        );
    }

    public DesktopServerContentSyncService(Path linksFile, Path tempRoot, DesktopRelaunchedInstanceDiscovery discovery) {
        this.linksFile = Objects.requireNonNull(linksFile, "linksFile").toAbsolutePath().normalize();
        this.tempRoot = Objects.requireNonNull(tempRoot, "tempRoot").toAbsolutePath().normalize();
        this.discovery = Objects.requireNonNull(discovery, "discovery");
        this.syncEngine = new ServerContentSync();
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
                created.link = persistedLinks.get(id);
            }
            if (created.link != null) {
                created.statusMessage = "Linked";
            }
            return created;
        });
    }

    private void loadLinks() {
        boolean hasLiveLink = false;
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
                        persistedLinks.put(serverId.trim(), parsed);
                        ServerSyncState state = stateFor(serverId.trim());
                        state.link = parsed;
                        state.statusMessage = "Linked";
                        if (parsed.syncMode() == SyncLinkConfig.SyncMode.LIVE) {
                            hasLiveLink = true;
                        }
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
        if (hasLiveLink) {
            ensureWatcherStarted();
        }
    }

    private void saveLinks() throws IOException {
        synchronized (storeLock) {
            Path parent = linksFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            JsonObject root = new JsonObject();
            for (Map.Entry<String, SyncLinkConfig> entry : persistedLinks.entrySet()) {
                root.add(entry.getKey(), JsonParser.parseString(entry.getValue().toJson()));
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
                if (isServerStoppedQuickly(managed)) {
                    triggerWatcherApply(state, managed);
                }
                continue;
            }
            if (config.sourceKind() != SyncLinkConfig.SourceKind.LOCAL_INSTANCE) {
                continue;
            }
            Path sourceRoot = watcherRoot(state, config);
            if (sourceRoot == null) {
                continue;
            }
            String fingerprint = computeMetadataFingerprint(sourceRoot, config.effectiveFiles());
            if (fingerprint == null) {
                continue;
            }
            if (state.lastFingerprint == null) {
                state.lastFingerprint = fingerprint;
                state.pendingFingerprint = null;
                continue;
            }
            if (fingerprint.equals(state.lastFingerprint)) {
                state.pendingFingerprint = null;
                continue;
            }
            long now = System.nanoTime();
            if (!fingerprint.equals(state.pendingFingerprint)) {
                state.pendingFingerprint = fingerprint;
                state.fingerprintChangedAtNanos = now;
                continue;
            }
            if (now - state.fingerprintChangedAtNanos < WATCH_DEBOUNCE_NANOS) {
                continue;
            }
            if (state.link != config) continue;
            String previousFingerprint = state.lastFingerprint;
            state.lastFingerprint = fingerprint;
            state.pendingFingerprint = null;
            CompletableFuture<?> work = config.applyPolicy() == SyncLinkConfig.ApplyPolicy.MANUAL
                    ? triggerWatcherCheck(state, managed) : triggerWatcherApply(state, managed);
            work.exceptionally(failure -> {
                if (isAlreadyRunningFailure(failure) && state.link == config && fingerprint.equals(state.lastFingerprint)) {
                    state.lastFingerprint = previousFingerprint;
                }
                return null;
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
        SyncLinkConfig config = state.link;
        if (config == null || !config.isConfigured()) {
            return CompletableFuture.failedFuture(new IllegalStateException("No Content Source Is Linked"));
        }
        if (!state.inFlight.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new AlreadyRunningException(silentInFlight
                    ? "Sync Already Running" : "A Sync Operation Is Already Running For This Server"));
        }

        state.syncing = true;
        state.lastError = null;
        state.statusMessage = "Checking For Changes";
        state.notifyListeners();

        return CompletableFuture.supplyAsync(() -> {
            Instance managed = requireInstance(state);
            BackendSyncTarget target = buildTarget(managed);
            BiConsumer<String, Integer> progress = (message, percent) -> {
                if (message != null && !message.isBlank()) {
                    state.statusMessage = message;
                    state.notifyListeners();
                }
            };
            SyncSource source = buildSource(config, progress);
            return syncEngine.plan(source, target, tempRoot, progress).join();
        }, Executors.IO).handle((plan, failure) -> {
            try {
                if (failure != null) {
                    logSyncFailure(state, "Check Server Content Sync", failure);
                    String message = cleanErrorMessage(failure);
                    state.lastError = message;
                    state.statusMessage = "Check Failed";
                    state.syncing = false;
                    state.notifyListeners();
                    throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
                }
                if (closed || !Objects.equals(state.link, config)) {
                    plan.close();
                    state.syncing = false;
                    state.notifyListeners();
                    throw new CompletionException(new IllegalStateException("Sync Link Changed While Checking"));
                }
                state.replacePlan(plan);
                state.lastCheckedAt = System.currentTimeMillis();
                state.lastError = null;
                state.statusMessage = plan.hasChanges() ? plan.summary() : "Up To Date";
                state.syncing = false;
                state.notifyListeners();
                return state.pendingPreview;
            } finally {
                state.inFlight.set(false);
            }
        });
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
        SyncLinkConfig config = state.link;
        if (config == null || !config.isConfigured()) {
            return CompletableFuture.failedFuture(new IllegalStateException("No Content Source Is Linked"));
        }
        if (!state.inFlight.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(new AlreadyRunningException("A Sync Operation Is Already Running For This Server"));
        }

        state.syncing = true;
        state.lastError = null;
        state.statusMessage = "Preparing Server Sync";
        state.notifyListeners();
        if (externalProgress != null) {
            externalProgress.accept("Preparing Server Sync", 10);
        }

        return CompletableFuture.supplyAsync(() -> {
            ServerContentSync.SyncPlan activePlan = null;
            try {
                Instance managed = requireInstance(state);
                BackendSyncTarget target = buildTarget(managed);
                BiConsumer<String, Integer> progress = (message, percent) -> forwardProgress(state, externalProgress, message, percent, 10, 65);
                if (explicitUserAction) {
                    activePlan = state.takeReusablePlan(config);
                } else {
                    state.clearPlan(false);
                }
                if (activePlan == null) {
                    SyncSource source = buildSource(config, progress);
                    activePlan = syncEngine.plan(source, target, tempRoot, progress).join();
                }
                ServerContentSyncProvider.PlanPreview preview = toPreview(activePlan);
                state.pendingPreview = preview;
                state.lastCheckedAt = System.currentTimeMillis();
                String applyStep = activePlan.hasChanges() ? "Copying Server Files" : "Up To Date";
                state.statusMessage = activePlan.hasChanges() ? "Applying Server Changes" : "Up To Date";
                state.notifyListeners();
                if (externalProgress != null) {
                    externalProgress.accept(applyStep, activePlan.hasChanges() ? 80 : 100);
                }

                ServerContentSync.SyncResult result = syncEngine.apply(
                        activePlan,
                        target,
                        config.applyPolicy(),
                        explicitUserAction,
                        tempRoot,
                        (message, percent) -> forwardProgress(state, externalProgress, message, percent, 80, 19)
                ).join();
                if (externalProgress != null) {
                    boolean ready = result.status() == ServerContentSync.Status.APPLIED || result.status() == ServerContentSync.Status.NO_CHANGES;
                    externalProgress.accept(ready ? "Server Content Ready" : toOutcome(result).message(), ready ? 100 : -1);
                }
                return new ApplyRecord(result, preview);
            } finally {
                if (activePlan != null) {
                    activePlan.close();
                }
            }
        }, Executors.IO).handle((record, failure) -> {
            try {
                if (failure != null) {
                    logSyncFailure(state, "Apply Server Content Sync", failure);
                    String message = cleanErrorMessage(failure);
                    state.clearPlan(false);
                    state.lastError = message;
                    state.statusMessage = "Sync Failed";
                    state.syncing = false;
                    state.notifyListeners();
                    throw failure instanceof CompletionException completion ? completion : new CompletionException(failure);
                }
                ServerContentSync.SyncResult result = record.result();
                ServerContentSyncProvider.ApplyOutcome outcome = toOutcome(result);
                state.lastApplyStatus = result.status();
                state.lastError = null;
                state.statusMessage = outcome.message();
                if (result.status() == ServerContentSync.Status.APPLIED || result.status() == ServerContentSync.Status.NO_CHANGES) {
                    state.clearPlan(true);
                    if (result.appliedRevision() != null && !result.appliedRevision().isBlank()) {
                        updateLastSyncedRevision(state, config, result.appliedRevision());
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
        });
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

    private void updateLastSyncedRevision(ServerSyncState state, SyncLinkConfig previous, String revision) {
        if (!Objects.equals(state.link, previous)) {
            return;
        }
        SyncLinkConfig updated = previous.withLastSyncedRevision(revision);
        state.link = updated;
        synchronized (storeLock) {
            if (persistedLinks.containsKey(state.serverId)) {
                persistedLinks.put(state.serverId, updated);
            }
        }
        try {
            saveLinks();
        } catch (IOException failure) {
            ReLog.logger(LogTypes.FILESYSTEM)
                    .source(LogSource.application("Remotely"))
                    .component(DesktopServerContentSyncService.class)
                    .operation("Save Sync Revision")
                    .warn("Could Not Persist Last Synced Revision", failure);
        }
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
        if (!supportsFileSync(backend)) {
            throw new UnsupportedOperationException("This Server Backend Does Not Support File Sync");
        }
        FileSystemProvider fileSystem = backend.getFileSystem();
        boolean needsServerRoot = (backend instanceof LocalBackend
                || (backend instanceof SshBackend && !(backend instanceof ReStudioBackend)))
                && !(fileSystem instanceof ControllerTrashFileSystem);
        if (needsServerRoot && managed.getPath() != null && !managed.getPath().isBlank()) {
            return new BackendSyncTarget(managed.getInstanceId(), backend, Path.of(managed.getPath()));
        }
        return new BackendSyncTarget(managed.getInstanceId(), backend);
    }

    private SyncSource buildSource(SyncLinkConfig config, BiConsumer<String, Integer> progress) {
        if (config.sourceKind() == SyncLinkConfig.SourceKind.TRACKED_PACK) {
            return buildTrackedPackSource(config, progress);
        }
        Path sourceRoot = resolveLocalInstanceRoot(config.sourceId());
        if (sourceRoot == null || !Files.isDirectory(sourceRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sourceRoot)) {
            throw new IllegalStateException("Linked Relaunched Instance Folder Is Unavailable: " + config.sourceId());
        }
        String displayName = config.sourceName().isBlank()
                ? (sourceRoot.getFileName() == null ? sourceRoot.toString() : sourceRoot.getFileName().toString())
                : config.sourceName();
        return new LocalInstanceSyncSource(
                sourceRoot,
                config.sourceId(),
                displayName,
                () -> CompletableFuture.supplyAsync(() -> readLocalInstanceInventory(sourceRoot), Executors.IO),
                this::contentProvider,
                config.effectiveFiles(),
                Executors.IO
        );
    }

    private SyncSource buildTrackedPackSource(SyncLinkConfig config, BiConsumer<String, Integer> progress) {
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
        TrackedModpackProvider trackedProvider = resolveTrackedModpackProvider();
        Optional<OnlineResourceVersion> latest = trackedProvider.getLatestCompatibleVersion(slug, null, ResourceType.MODPACK).join();
        if (latest == null || latest.isEmpty() || latest.get().trackedManifest == null) {
            throw new IllegalStateException("Tracked Pack Not Found Or Has No Published Version: " + slug);
        }
        OnlineResourceVersion version = latest.get();
        TrackedModpackManifest manifest = version.trackedManifest;
        Map<String, Path> localSources = materializeTrackedPackFiles(trackedProvider, version, manifest, progress);
        return new TrackedPackSyncSource(manifest, localSources, Executors.IO);
    }

    private Map<String, Path> materializeTrackedPackFiles(
            TrackedModpackProvider trackedProvider,
            OnlineResourceVersion version,
            TrackedModpackManifest manifest,
            BiConsumer<String, Integer> progress) {
        try {
            Path cacheRoot = tempRoot.resolve("tracked-cache");
            Path blobsDir = cacheRoot.resolve("blobs");
            Files.createDirectories(blobsDir);
            Map<String, Path> localSources = new LinkedHashMap<>();

            List<TrackedModpackManifest.TrackedResource> resources = manifest.resources == null ? List.of() : manifest.resources;
            int totalResources = Math.max(1, resources.size());
            for (int index = 0; index < resources.size(); index++) {
                TrackedModpackManifest.TrackedResource resource = resources.get(index);
                if (resource == null || resource.fileName == null || resource.fileName.isBlank()) {
                    continue;
                }
                String relativePath = trackedResourceRelativePath(resource);
                if (isClientOnlyTrackedResource(relativePath, resource)) {
                    continue;
                }
                Path cached = findVerifiedBlob(blobsDir, resource.sha256);
                if (cached == null) {
                    ContentProvider provider = contentProvider(resource.providerName);
                    if (provider == null) {
                        if (resource.optional) {
                            continue;
                        }
                        throw new IOException("Resource Provider Is Unavailable: " + resource.providerName);
                    }
                    if (progress != null) {
                        int percent = 15 + (int) (((index + 1L) * 45L) / totalResources);
                        progress.accept("Downloading " + resource.fileName, Math.min(60, percent));
                    }
                    cached = downloadTrackedResource(provider, resource, blobsDir);
                }
                if (cached != null) {
                    localSources.put(relativePath, cached);
                }
            }

            if (manifest.bundledFiles != null && !manifest.bundledFiles.isEmpty()) {
                materializeBundledFiles(trackedProvider, version, manifest, blobsDir, localSources, progress);
            } else if (manifest.overrides != null && manifest.overrides.files != null && !manifest.overrides.files.isEmpty()) {
                materializeOverrideFiles(trackedProvider, version, manifest, cacheRoot, localSources, progress);
            }
            return localSources;
        } catch (IOException failure) {
            throw new CompletionException(failure);
        }
    }

    private Path downloadTrackedResource(
            ContentProvider provider,
            TrackedModpackManifest.TrackedResource resource,
            Path blobsDir) throws IOException {
        OnlineResourceVersion version = resource.projectId != null && !resource.projectId.isBlank()
                ? provider.getResourceVersion(resource.projectId, resource.versionId, List.of()).join()
                : provider.getResourceVersion(resource.versionId).join();
        if (version == null || version.files == null || version.files.isEmpty()) {
            if (resource.optional) {
                return null;
            }
            throw new IOException("Tracked Pack Resource Has No Downloadable File: " + resource.fileName);
        }
        OnlineResourceVersion.VersionFile selected = version.files.stream()
                .filter(file -> file != null && resource.fileName.equals(file.filename))
                .findFirst()
                .orElseGet(() -> version.files.stream()
                        .filter(file -> file != null && file.primary)
                        .findFirst()
                        .orElse(version.files.getFirst()));
        Path tempFile = Files.createTempFile(blobsDir, ".dl-", ".part");
        try {
            provider.download(selected, tempFile, null).join();
            return commitBlob(tempFile, blobsDir, resource.sha256, resource.fileName);
        } catch (RuntimeException | IOException failure) {
            Files.deleteIfExists(tempFile);
            if (resource.optional) {
                return null;
            }
            throw failure instanceof IOException io ? io : new IOException("Could Not Download " + resource.fileName, failure);
        }
    }

    private void materializeBundledFiles(
            TrackedModpackProvider trackedProvider,
            OnlineResourceVersion version,
            TrackedModpackManifest manifest,
            Path blobsDir,
            Map<String, Path> localSources,
            BiConsumer<String, Integer> progress) throws IOException {
        List<TrackedModpackManifest.BundledFile> needed = new ArrayList<>();
        Set<String> missingHashes = new LinkedHashSet<>();
        for (TrackedModpackManifest.BundledFile bundled : manifest.bundledFiles) {
            if (bundled == null || bundled.path() == null || bundled.path().isBlank()) {
                continue;
            }
            if (ResourceSideClassifier.isClientOnlyPath(bundled.path())) {
                continue;
            }
            Path existing = findVerifiedBlob(blobsDir, bundled.sha256());
            if (existing != null) {
                localSources.put(bundled.path().replace('\\', '/'), existing);
            } else {
                needed.add(bundled);
                if (bundled.sha256() != null && !bundled.sha256().isBlank()) {
                    missingHashes.add(bundled.sha256().trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        if (needed.isEmpty()) {
            return;
        }
        if (progress != null) {
            progress.accept("Downloading Bundled Pack Files", 70);
        }
        ContentProvider contentProvider = wrapContentProvider(trackedProvider);
        Map<String, String> links = contentProvider.getPackFileLinks(manifest.slug, version.id, List.copyOf(missingHashes)).join();
        for (TrackedModpackManifest.BundledFile bundled : needed) {
            String hash = bundled.sha256() == null ? "" : bundled.sha256().trim().toLowerCase(Locale.ROOT);
            Path cached = findVerifiedBlob(blobsDir, hash);
            if (cached == null) {
                String url = links == null ? null : links.get(hash);
                if (url == null || url.isBlank()) {
                    throw new IOException("Bundled Pack File Link Is Unavailable: " + bundled.path());
                }
                Path tempFile = Files.createTempFile(blobsDir, ".bundle-", ".part");
                try {
                    contentProvider.download(url, tempFile, null).join();
                    cached = commitBlob(tempFile, blobsDir, hash, bundled.path());
                } catch (RuntimeException | IOException failure) {
                    Files.deleteIfExists(tempFile);
                    throw failure instanceof IOException io ? io : new IOException("Could Not Download Bundled File: " + bundled.path(), failure);
                }
            }
            localSources.put(bundled.path().replace('\\', '/'), cached);
        }
    }

    private void materializeOverrideFiles(
            TrackedModpackProvider trackedProvider,
            OnlineResourceVersion version,
            TrackedModpackManifest manifest,
            Path cacheRoot,
            Map<String, Path> localSources,
            BiConsumer<String, Integer> progress) throws IOException {
        if (progress != null) {
            progress.accept("Downloading Pack Overrides", 70);
        }
        String safeSlug = manifest.slug.replaceAll("[^a-zA-Z0-9._-]", "_");
        String safeVersion = (version.id == null ? "latest" : version.id).replaceAll("[^a-zA-Z0-9._-]", "_");
        Path extractDir = cacheRoot.resolve("overrides").resolve(safeSlug + "-" + safeVersion);
        Path marker = extractDir.resolve(".complete");
        if (!Files.isRegularFile(marker)) {
            ContentFiles.deleteDirectory(extractDir);
            Files.createDirectories(extractDir);
            Path archive = Files.createTempFile(cacheRoot, ".overrides-", ".zip");
            try {
                trackedProvider.download(version, archive, null).join();
                try (ZipFile zip = new ZipFile(archive.toFile())) {
                    Enumeration<? extends ZipEntry> entries = zip.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry entry = entries.nextElement();
                        if (entry.isDirectory()) {
                            continue;
                        }
                        String entryName = entry.getName().replace('\\', '/');
                        if (entryName.startsWith("overrides/")) {
                            entryName = entryName.substring("overrides/".length());
                        }
                        if (entryName.isBlank()) {
                            continue;
                        }
                        Path destination = PackPaths.contained(extractDir, entryName);
                        if (destination.getParent() != null) {
                            Files.createDirectories(destination.getParent());
                        }
                        try (InputStream input = zip.getInputStream(entry)) {
                            Files.copy(input, destination, StandardCopyOption.REPLACE_EXISTING);
                        }
                    }
                }
                Files.writeString(marker, "ok", StandardCharsets.UTF_8);
            } finally {
                Files.deleteIfExists(archive);
            }
        }
        for (TrackedModpackManifest.OverrideFile override : manifest.overrides.files) {
            if (override == null || override.path == null || override.path.isBlank()) {
                continue;
            }
            if (ResourceSideClassifier.isClientOnlyPath(override.path)) {
                continue;
            }
            Path extracted = PackPaths.contained(extractDir, override.path);
            if (Files.isRegularFile(extracted, LinkOption.NOFOLLOW_LINKS)) {
                localSources.put(override.path.replace('\\', '/'), extracted);
            }
        }
    }

    private static Path findVerifiedBlob(Path blobsDir, String expectedSha256) throws IOException {
        if (expectedSha256 == null || !expectedSha256.trim().matches("(?i)[0-9a-f]{64}")) {
            return null;
        }
        String normalized = expectedSha256.trim().toLowerCase(Locale.ROOT);
        Path candidate = blobsDir.resolve(normalized);
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        String actual = VerifiedTransfer.read(candidate, "sha256").bytes().digest("sha256");
        if (normalized.equalsIgnoreCase(actual)) {
            return candidate;
        }
        Files.deleteIfExists(candidate);
        return null;
    }

    private static Path commitBlob(Path tempFile, Path blobsDir, String expectedSha256, String label) throws IOException {
        String actual = VerifiedTransfer.read(tempFile, "sha256").bytes().digest("sha256");
        if (expectedSha256 != null && !expectedSha256.isBlank() && !expectedSha256.trim().equalsIgnoreCase(actual)) {
            Files.deleteIfExists(tempFile);
            throw new IOException("Downloaded File Digest Does Not Match Manifest: " + label);
        }
        Path destination = blobsDir.resolve(actual.toLowerCase(Locale.ROOT));
        try {
            Files.move(tempFile, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tempFile, destination, StandardCopyOption.REPLACE_EXISTING);
        }
        return destination;
    }

    private static String trackedResourceRelativePath(TrackedModpackManifest.TrackedResource resource) {
        String rawName = resource.fileName.trim().replace('\\', '/');
        if (rawName.contains("/")) {
            return rawName;
        }
        ResourceType type = resource.type == null ? null : ResourceType.getTypeFromString(resource.type.trim());
        String dir = type != null && type.getDirectoryName() != null && !type.getDirectoryName().isBlank()
                ? type.getDirectoryName() : "mods";
        return dir + "/" + rawName;
    }

    private static boolean isClientOnlyTrackedResource(String relativePath, TrackedModpackManifest.TrackedResource resource) {
        if (ResourceSideClassifier.isClientOnlyPath(relativePath)) {
            return true;
        }
        String side = resource.side == null ? "" : resource.side.trim().toUpperCase(Locale.ROOT);
        return "CLIENT".equals(side) || "CLIENT_ONLY".equals(side);
    }

    private TrackedModpackProvider resolveTrackedModpackProvider() {
        try {
            IRebaseManager manager = Rebase.get();
            if (manager != null && manager.getResourceProviders() != null) {
                for (IResourceProvider provider : manager.getResourceProviders()) {
                    if (provider instanceof TrackedModpackProvider tracked) {
                        return tracked;
                    }
                }
            }
        } catch (IllegalStateException ignored) {
        }
        return new TrackedModpackProvider();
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
            if (cachedContentProviders != null) {
                return cachedContentProviders;
            }
            Map<String, ContentProvider> mapped = new LinkedHashMap<>();
            try {
                IRebaseManager manager = Rebase.get();
                if (manager != null && manager.getResourceProviders() != null) {
                    for (IResourceProvider provider : manager.getResourceProviders()) {
                        ContentProvider adapted = wrapContentProvider(provider);
                        if (adapted != null && adapted.getName() != null) {
                            mapped.putIfAbsent(adapted.getName().trim().toLowerCase(Locale.ROOT), adapted);
                        }
                    }
                }
            } catch (IllegalStateException ignored) {
            }
            cachedContentProviders = Map.copyOf(mapped);
            return cachedContentProviders;
        }
    }

    private static ContentProvider wrapContentProvider(IResourceProvider provider) {
        if (provider instanceof JvmAsyncResourceProviderAdapter adapter) {
            ResourceProviderTransport transport = new ResourceProviderTransport(
                    new JvmHttpTransport(),
                    TaskScheduler.direct()
            );
            AsyncResourceProvider source = adapter.source();
            if (source instanceof AsyncCurseForgeProvider curseForge) {
                return new CurseForgeContent(curseForge, transport);
            }
            return new AsyncContentProvider(source, transport);
        }
        return null;
    }

    private List<InstalledResource> readLocalInstanceInventory(Path instanceRoot) {
        Path hashesFile = instanceRoot.resolve(".meta").resolve("hashes.json");
        if (!Files.isRegularFile(hashesFile, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        Map<String, CachedHashEntry> hashes;
        try (Reader reader = Files.newBufferedReader(hashesFile, StandardCharsets.UTF_8)) {
            hashes = GSON.fromJson(reader, HASH_CACHE_TYPE);
        } catch (IOException | RuntimeException failure) {
            return List.of();
        }
        if (hashes == null || hashes.isEmpty()) {
            return List.of();
        }

        ResourceMetadataManager localMetadata = null;
        try {
            IRebaseManager manager = Rebase.get();
            if (manager != null) {
                localMetadata = manager.getResourceMetadataManager();
            }
        } catch (IllegalStateException ignored) {
        }
        Map<String, ExternalMetadataEntry> relaunchedMeta = loadRelaunchedMetadata();

        List<InstalledResource> results = new ArrayList<>();
        for (Map.Entry<String, CachedHashEntry> entry : hashes.entrySet()) {
            String key = entry.getKey();
            CachedHashEntry hashEntry = entry.getValue();
            if (key == null || key.isBlank() || hashEntry == null || hashEntry.hash == null || hashEntry.hash.isBlank()) {
                continue;
            }
            String sha1 = hashEntry.hash.trim();
            String providerName = null;
            String projectId = null;
            String versionId = null;

            ExternalMetadataEntry external = relaunchedMeta.get(sha1);
            if (external != null && external.providerName != null && external.projectId != null) {
                providerName = external.providerName;
                projectId = external.projectId;
                versionId = external.versionId;
            } else if (localMetadata != null) {
                ResourceMetadata found = localMetadata.get(sha1);
                if (found != null && found.providerName != null && found.projectId != null) {
                    providerName = found.providerName;
                    projectId = found.projectId;
                    versionId = found.versionId;
                }
            }
            if (providerName == null || projectId == null) {
                continue;
            }
            Path resolvedPath = resolveHashCachePath(instanceRoot, key);
            if (resolvedPath == null) {
                continue;
            }
            String fileName = resolvedPath.getFileName() == null ? key : resolvedPath.getFileName().toString();
            boolean enabled = !fileName.toLowerCase(Locale.ROOT).endsWith(".disabled");
            InstalledResource installed = new InstalledResource(resolvedPath, resourceTypeForPath(key), fileName, enabled);
            installed.setFileHash(sha1);
            installed.setProviderName(providerName);
            installed.setProjectId(projectId);
            installed.setVersionId(versionId);
            results.add(installed);
        }
        return results;
    }

    private Map<String, ExternalMetadataEntry> loadRelaunchedMetadata() {
        Path metadataFile = AppStoragePaths.state(UserDataPaths.appDir("relaunched")).resolve("resource-metadata.json");
        synchronized (externalMetadataLock) {
            if (!Files.isRegularFile(metadataFile, LinkOption.NOFOLLOW_LINKS)) {
                relaunchedMetadataMtime = Long.MIN_VALUE;
                relaunchedMetadata = Map.of();
                return relaunchedMetadata;
            }
            try {
                long mtime = Files.getLastModifiedTime(metadataFile, LinkOption.NOFOLLOW_LINKS).toMillis();
                if (mtime == relaunchedMetadataMtime) {
                    return relaunchedMetadata;
                }
                if (Files.size(metadataFile) > 64L * 1024L * 1024L) {
                    return relaunchedMetadata;
                }
                JsonObject root = JsonParser.parseString(Files.readString(metadataFile, StandardCharsets.UTF_8)).getAsJsonObject();
                JsonObject mapObject = root.has("metadata") && root.get("metadata").isJsonObject()
                        ? root.getAsJsonObject("metadata") : root;
                Map<String, ExternalMetadataEntry> parsed = new HashMap<>();
                for (Map.Entry<String, JsonElement> entry : mapObject.entrySet()) {
                    if (!entry.getValue().isJsonObject()) {
                        continue;
                    }
                    ExternalMetadataEntry value = GSON.fromJson(entry.getValue(), ExternalMetadataEntry.class);
                    if (value != null && value.providerName != null && value.projectId != null) {
                        parsed.put(entry.getKey(), value);
                    }
                }
                relaunchedMetadataMtime = mtime;
                relaunchedMetadata = Map.copyOf(parsed);
                return relaunchedMetadata;
            } catch (IOException | RuntimeException ignored) {
                return relaunchedMetadata;
            }
        }
    }

    private static Path resolveHashCachePath(Path instanceRoot, String key) {
        try {
            String normalized = key.replace('\\', '/').trim();
            while (normalized.startsWith("./")) {
                normalized = normalized.substring(2);
            }
            Path candidate = Path.of(normalized);
            Path resolved = candidate.isAbsolute()
                    ? candidate.toAbsolutePath().normalize()
                    : instanceRoot.resolve(candidate).toAbsolutePath().normalize();
            return resolved.startsWith(instanceRoot) ? resolved : null;
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    private static ResourceType resourceTypeForPath(String key) {
        String normalized = key.replace('\\', '/').toLowerCase(Locale.ROOT);
        if (normalized.startsWith("plugins/") || normalized.contains("/plugins/")) {
            return ResourceType.PLUGIN;
        }
        if (normalized.startsWith("datapacks/") || normalized.contains("/datapacks/")) {
            return ResourceType.DATA_PACK;
        }
        if (normalized.startsWith("resourcepacks/") || normalized.contains("/resourcepacks/")) {
            return ResourceType.RESOURCE_PACK;
        }
        if (normalized.startsWith("shaderpacks/") || normalized.contains("/shaderpacks/")) {
            return ResourceType.SHADER_PACK;
        }
        return ResourceType.MOD;
    }

    private Path resolveLocalInstanceRoot(String sourceId) {
        if (sourceId == null || sourceId.isBlank()) {
            return null;
        }
        try {
            Path direct = Path.of(sourceId.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(direct, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(direct)) {
                return direct;
            }
        } catch (InvalidPathException ignored) {
        }
        return discovery.find(sourceId)
                .map(option -> {
                    try {
                        return Path.of(option.path()).toAbsolutePath().normalize();
                    } catch (InvalidPathException ignored) {
                        return null;
                    }
                })
                .orElse(null);
    }

    private Path watcherRoot(ServerSyncState state, SyncLinkConfig config) {
        WatchSource source = state.watchSource;
        Path root = source != null && config.sourceId().equals(source.id()) ? source.root() : null;
        if (root != null && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return root;
        root = resolveLocalInstanceRoot(config.sourceId());
        if (root == null || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return null;
        state.watchSource = new WatchSource(config.sourceId(), root);
        return root;
    }

    private record WatchSource(String id, Path root) { }

    private static String computeMetadataFingerprint(Path instanceRoot, PathSelection selection) {
        Set<String> roots = WATCH_FOLDERS;
        if (!selection.included().isEmpty() && !selection.included().equals(DEFAULT_INCLUDED_FOLDERS)) {
            roots = new LinkedHashSet<>();
            for (String included : selection.included()) {
                if (".".equals(included)) {
                    roots.addAll(WATCH_FOLDERS);
                } else {
                    roots.add(included);
                }
            }
        }
        List<String> sortedRoots = new ArrayList<>(roots);
        Collections.sort(sortedRoots);

        List<String> entries = new ArrayList<>();
        int[] fileCount = {0};
        for (String relativeRoot : sortedRoots) {
            Path target;
            try {
                target = instanceRoot.resolve(relativeRoot).toAbsolutePath().normalize();
            } catch (InvalidPathException ignored) {
                continue;
            }
            if (!target.startsWith(instanceRoot) || !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                Files.walkFileTree(target, Set.of(), MAX_FINGERPRINT_DEPTH, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (attrs.isSymbolicLink() || isTemporarySyncPath(dir)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (!dir.equals(instanceRoot) && selection != null && !selection.includes(instanceRoot.relativize(dir), true)) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        if (!attrs.isRegularFile() || isTemporarySyncPath(file)) {
                            return FileVisitResult.CONTINUE;
                        }
                        Path relative = instanceRoot.relativize(file);
                        if (selection != null && !selection.includes(relative, true)) {
                            return FileVisitResult.CONTINUE;
                        }
                        if (++fileCount[0] > MAX_FINGERPRINT_FILES) {
                            return FileVisitResult.TERMINATE;
                        }
                        entries.add(relative.toString().replace('\\', '/')
                                + "|" + attrs.size()
                                + "|" + attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS)
                                + "|" + Objects.hashCode(attrs.fileKey()));
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException ignored) {
                return null;
            }
        }
        Collections.sort(entries);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String entry : entries) {
                digest.update(entry.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return entries.size() + ":" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static boolean isTemporarySyncPath(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.contains(".incoming-") || name.endsWith(".tmp") || name.endsWith(".temp")
                || name.endsWith(".part") || name.endsWith(".partial") || name.endsWith(".crdownload")
                || name.endsWith(".download") || name.endsWith(".lock") || name.endsWith(".lck");
    }

    private static boolean isServerStoppedQuickly(Instance managed) {
        if (managed.getState() == InstanceState.RUNNING
                || managed.getState() == InstanceState.STARTING
                || managed.getState() == InstanceState.STOPPING) {
            return false;
        }
        ServerBackend backend = managed.currentBackend();
        if (backend == null || !backend.isConnected()) {
            return managed.getState() == InstanceState.STOPPED;
        }
        ExecutionProvider execution = backend.getExecution();
        if (execution == null) {
            return true;
        }
        try {
            ExecutionStatus status = execution.getStatus().orTimeout(5, TimeUnit.SECONDS).join();
            return status == null || status.state() == InstanceState.STOPPED;
        } catch (RuntimeException ignored) {
            return false;
        }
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
        BackendConfig backendConfig = managed.getBackendConfig();
        if (backendConfig != null && "CRAFTY".equalsIgnoreCase(backendConfig.type)) {
            return false;
        }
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
                plan.uploadBytes()
        );
    }

    private static ServerContentSyncProvider.ApplyOutcome toOutcome(ServerContentSync.SyncResult result) {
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
        return new ServerContentSyncProvider.ApplyOutcome(
                status,
                result.installed(),
                result.removed(),
                result.preserved(),
                result.conflicts(),
                result.skippedClientOnly().size(),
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
                if (closed) {
                    throw new IllegalStateException("Content Sync Service Is Closed");
                }
                SyncLinkConfig converted = toInternal(config, state.link);
                Path watchedRoot = converted.syncMode() == SyncLinkConfig.SyncMode.LIVE
                        && converted.sourceKind() == SyncLinkConfig.SourceKind.LOCAL_INSTANCE
                        ? resolveLocalInstanceRoot(converted.sourceId()) : null;
                String initialFingerprint = watchedRoot == null ? null : computeMetadataFingerprint(watchedRoot, converted.effectiveFiles());
                state.clearPlan(true);
                state.lastError = null;
                state.lastApplyStatus = null;
                state.watchSource = watchedRoot == null ? null : new WatchSource(converted.sourceId(), watchedRoot);
                state.lastFingerprint = initialFingerprint;
                state.pendingFingerprint = null;
                state.link = converted;
                state.statusMessage = "Linked";
                synchronized (storeLock) {
                    persistedLinks.put(state.serverId, converted);
                }
                try {
                    saveLinks();
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                }
                if (converted.syncMode() == SyncLinkConfig.SyncMode.LIVE) {
                    ensureWatcherStarted();
                }
                state.notifyListeners();
                return toPublic(converted);
            }, Executors.IO));
        }

        @Override
        public Async<Void> unlink() {
            return JvmAsyncBridge.fromFuture(CompletableFuture.runAsync(() -> {
                state.clearPlan(true);
                state.link = null;
                state.lastError = null;
                state.lastApplyStatus = null;
                state.watchSource = null;
                state.lastFingerprint = null;
                state.pendingFingerprint = null;
                state.lastCheckedAt = 0L;
                state.statusMessage = "Not Linked";
                synchronized (storeLock) {
                    persistedLinks.remove(state.serverId);
                }
                try {
                    saveLinks();
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                }
                state.notifyListeners();
            }, Executors.IO));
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
        private final CopyOnWriteArrayList<Consumer<ServerContentSyncProvider.StateSnapshot>> listeners = new CopyOnWriteArrayList<>();
        private final Object planLock = new Object();
        private volatile Instance managed;
        private volatile SyncLinkConfig link;
        private volatile boolean syncing;
        private volatile String statusMessage = "Not Linked";
        private ServerContentSync.SyncPlan pendingPlan;
        private volatile ServerContentSyncProvider.PlanPreview pendingPreview;
        private volatile String lastError;
        private volatile long lastCheckedAt;
        private volatile ServerContentSync.Status lastApplyStatus;
        private volatile WatchSource watchSource;
        private volatile String lastFingerprint;
        private volatile String pendingFingerprint;
        private volatile long fingerprintChangedAtNanos;

        private ServerSyncState(String serverId) {
            this.serverId = serverId;
        }

        private void replacePlan(ServerContentSync.SyncPlan next) {
            ServerContentSync.SyncPlan previous;
            synchronized (planLock) {
                previous = pendingPlan;
                pendingPlan = next;
                pendingPreview = next == null ? null : toPreview(next);
            }
            if (previous != null && previous != next) {
                previous.close();
            }
        }

        private void clearPlan(boolean clearPreview) {
            ServerContentSync.SyncPlan previous;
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

        private ServerContentSync.SyncPlan takeReusablePlan(SyncLinkConfig config) {
            ServerContentSync.SyncPlan candidate;
            synchronized (planLock) {
                candidate = pendingPlan;
                pendingPlan = null;
            }
            if (candidate == null) {
                return null;
            }
            Path stage = candidate.stageDir();
            boolean validStage = stage != null && Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS);
            boolean sameSource = config.sourceId().equals(candidate.desired().sourceId())
                    || (config.sourceKind() == SyncLinkConfig.SourceKind.LOCAL_INSTANCE
                    && DesktopRelaunchedInstanceDiscovery.sameInstance(config.sourceId(), candidate.desired().sourceId()));
            if (validStage && sameSource) {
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

    private record ApplyRecord(ServerContentSync.SyncResult result, ServerContentSyncProvider.PlanPreview preview) { }

    private static final class AlreadyRunningException extends IllegalStateException {
        private AlreadyRunningException(String message) {
            super(message);
        }
    }

    private static final class CachedHashEntry {
        String hash;
    }

    private static final class ExternalMetadataEntry {
        String providerName;
        String projectId;
        String versionId;
    }
}
