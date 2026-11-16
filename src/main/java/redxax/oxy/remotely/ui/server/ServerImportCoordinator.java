package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyCapabilityException;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.ui.server.ServerScreenHost.ImportArchive;
import redxax.oxy.remotely.ui.server.ServerScreenHost.ImportSourceState;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.FileSpace;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemoteFileSystemProvider.TransferTask;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TransferSink;
import restudio.rebase.backend.TransferSource;
import restudio.rebase.resource.ResourcePoolClient;
import restudio.rebase.resource.ResourcePoolModels;
import restudio.rebase.resource.ServerImportModels;
import restudio.rebase.resource.ServerImportSource;
import restudio.rebase.resource.ServerImportSource.ArchiveUnavailable;
import restudio.rebase.resource.ServerImportSource.SourceSelection;
import restudio.rebase.restudio.api.ReStudioApiException;
import restudio.rebase.util.FileTransferProgress;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.util.Notification;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class ServerImportCoordinator implements AutoCloseable {
    public record Progress(UUID importId, UUID poolId, UUID draftId, String serverId, String state, String reason,
                           long copied, long total) {}

    private record Key(String account, UUID poolId, UUID id) {}
    private record Owner(ServerScreenHost host, RemotelyServerApi api, ResourcePoolClient pools, String account, String session) {}
    private record Selection(Owner owner, SourceSelection source, AutoCloseable lease, boolean confirmed) {}
    private record InspectedSource(SourceSelection source, ImportSourceState state) {}
    private record Packing(ImportArchive archive, TransferTask transfer) {}

    private final class Task {
        private Owner owner;
        private volatile SourceSelection source;
        private final List<ServerImportModels.File> inventory;
        private final ResourcePoolController.Creation creation;
        private final String name;
        private final ServerScreenHost.PoolResources limits;
        private final Map<String, String> settings;
        private final Map<String, String> files;
        private final String subdomain;
        private final ServerImportModels.Source identity;
        private final ServerImportModels.Finish finish;
        private volatile Progress progress;
        private volatile ResourcePoolModels.Draft draft;
        private volatile Async<ServerImportModels.Status> result;
        private Async<Void> admission;
        private volatile TransferTask copy;
        private volatile Async<Packing> packing;
        private Async<Void> settling = Async.completed(null);
        private Notification notice;
        private FileTransferProgress transfer;
        private Throwable failure;
        private volatile boolean running;
        private volatile boolean uploaded;
        private volatile boolean cancelling;
        private boolean updateQueued;
        private long phaseStarted;
        private long attemptStarted;
        private long archivePackingMs;
        private long destinationReadyMs;
        private final Map<String, Long> phaseNanos = new TreeMap<>();
        private boolean creationUncertain;
        private boolean rejected;
        private boolean abandoned;
        private volatile boolean discarded;
        private volatile boolean deleting;
        private int polls;
        private TaskScheduler.ScheduledTask poll;
        private TaskScheduler.ScheduledTask refresh;

        private Task(Owner owner, SourceSelection source, ResourcePoolController.Creation creation, String name,
                     ServerScreenHost.PoolResources limits, Map<String, String> settings, Map<String, String> files,
                     String subdomain, ResourcePoolModels.Draft draft) {
            this.owner = owner;
            this.source = source;
            inventory = source.files();
            this.creation = creation;
            this.name = name;
            this.limits = limits;
            this.settings = Map.copyOf(settings);
            this.files = Map.copyOf(files);
            this.subdomain = subdomain;
            this.draft = draft;
            identity = draft == null ? source.source() : draft.metadata().serverImport();
            Map<String, ServerImportModels.File> output = new TreeMap<>();
            inventory.forEach(file -> output.put(file.path(), file));
            ServerImportModels.File runtime = source.installedRuntimeFile();
            if (runtime != null) {
                if (output.putIfAbsent(runtime.path(), runtime) != null || this.files.containsKey(runtime.path())) {
                    throw new IllegalStateException("The Import Overwrites The Installed Server Jar");
                }
            }
            this.files.forEach((path, content) -> output.put(path, new ServerImportModels.File(path,
                    Integer.toString(content.getBytes(StandardCharsets.UTF_8).length))));
            ServerImportModels.Finish prepared;
            synchronized (ServerImportCoordinator.this) { prepared = manifests.get(key(owner, creation)); }
            if (prepared != null) {
                Map<String, ServerImportModels.File> expected = new TreeMap<>();
                prepared.files().forEach(file -> expected.put(file.path(), file));
                if (!expected.equals(output)) throw new IllegalStateException("Source Files Changed. Restore The Prepared Import Files Before Resuming");
            }
            finish = prepared == null ? new ServerImportModels.Finish(creation.draftId(), List.copyOf(output.values())) : prepared;
            synchronized (ServerImportCoordinator.this) {
                notice = notices.get(key(owner, creation));
                if (notice == null) notice = notices.get(key(owner, source));
            }
            progress = new Progress(identity.id(), creation.poolId(), creation.draftId(), draft == null ? "" : draft.serverId(),
                    "PENDING", "Ready To Import", 0, 0);
        }
    }

    private final RemotelyClient client;
    private final TaskScheduler scheduler;
    private final Map<Key, Selection> selections = new HashMap<>();
    private final Map<Key, Task> tasks = new HashMap<>();
    private final Map<Key, Notification> notices = new HashMap<>();
    private final Map<Key, ServerImportModels.Status> completed = new HashMap<>();
    private final Map<Key, ServerImportModels.Finish> manifests = new HashMap<>();
    private final Map<Key, Async<ServerImportModels.Status>> confirming = new HashMap<>();
    private final Map<String, ResourcePoolModels.Draft> terminalDrafts = new HashMap<>();
    private final Map<String, ServerTerminalPlatform.Operation> terminalOperations = new HashMap<>();
    private final Map<String, Long> terminalReads = new HashMap<>();
    private final Set<String> terminalResolved = new HashSet<>();
    private Owner terminalOwner;
    private Async<List<ResourcePoolModels.Draft>> terminalCatalog;
    private final Set<AutoCloseable> leases = new HashSet<>();
    private volatile boolean closed;
    private long revision;

    public ServerImportCoordinator(RemotelyClient client) {
        this.client = Objects.requireNonNull(client);
        scheduler = client.getComposition().scheduler();
    }

    private Owner owner() {
        ServerScreenHost host = client.getHost().serverScreenHost(client);
        RemotelyServerApi api = client.getApiClient();
        if (closed || api == null || !host.accountIdentity().authenticated() || host.hostedNetworkAccount().isBlank()) {
            throw new IllegalStateException("Sign In Before Importing A Server");
        }
        return new Owner(host, api, api.resourcePools(), host.hostedNetworkAccount(), host.authenticationSession());
    }

    private boolean current(Owner owner) {
        return !closed && owner.host() == client.getHost().serverScreenHost(client) && owner.api() == client.getApiClient()
                && owner.pools() == owner.api().resourcePools() && owner.pools() == owner.host().resourcePools()
                && owner.host().accountIdentity().authenticated() && owner.account().equals(owner.host().hostedNetworkAccount())
                && Objects.equals(owner.session(), owner.host().authenticationSession());
    }

    private void require(Owner owner) {
        if (!current(owner)) throw new IllegalStateException("Account Session Changed. Open Server Drafts From The Original Account To Resume This Import");
    }

    public synchronized boolean submitted(UUID importId) {
        try {
            String account = owner().account();
            return tasks.values().stream().anyMatch(task -> account.equals(task.owner.account()) && importId.equals(task.identity.id()))
                    || completed.entrySet().stream().anyMatch(entry -> account.equals(entry.getKey().account())
                    && importId.equals(entry.getValue().id()));
        }
        catch (RuntimeException failure) { return false; }
    }

    public synchronized boolean complete(ResourcePoolModels.Draft draft) {
        if (draft.metadata().serverImport() == null) return false;
        try {
            ServerImportModels.Status status = completed.get(key(owner(), draft));
            return status != null && status.id().equals(draft.metadata().serverImport().id())
                    && status.serverId().equals(draft.serverId());
        }
        catch (RuntimeException failure) { return false; }
    }

    public synchronized Progress progress(UUID importId) {
        String account = owner().account();
        Task task = tasks.values().stream().filter(value -> account.equals(value.owner.account())
                && importId.equals(value.identity.id())).findFirst().orElse(null);
        return task == null ? null : task.progress;
    }

    public synchronized ServerTerminalPlatform.Operation terminalOperation(String serverId) {
        return terminalOwner != null && current(terminalOwner) ? terminalOperations.get(serverId) : null;
    }

    private synchronized void terminalOwner(Owner owner) {
        if (owner.equals(terminalOwner)) return;
        terminalOwner = owner;
        terminalDrafts.clear();
        terminalOperations.clear();
        terminalReads.clear();
        terminalResolved.clear();
        terminalCatalog = null;
    }

    public void observe(ResourcePoolModels.Draft draft) {
        try {
            Owner owner = owner();
            synchronized (this) {
                terminalOwner(owner);
                if (draft.metadata().serverImport() == null || draft.state() == ResourcePoolModels.DraftState.ABANDONED) return;
                terminalDrafts.put(draft.serverId(), draft);
            }
            readTerminal(owner, draft);
        } catch (RuntimeException ignored) { }
    }

    public void observeServer(String serverId) {
        try {
            Owner owner = owner();
            ResourcePoolModels.Draft known;
            Async<List<ResourcePoolModels.Draft>> catalog;
            synchronized (this) {
                terminalOwner(owner);
                known = terminalDrafts.get(serverId);
                if (known != null) { readTerminal(owner, known); return; }
                if (terminalResolved.contains(serverId)) return;
                if (terminalCatalog == null) terminalCatalog = catalog(owner, 0, new ArrayList<>(), new int[1]);
                catalog = terminalCatalog;
            }
            catalog.thenAccept(drafts -> {
                require(owner);
                synchronized (this) {
                    if (!owner.equals(terminalOwner)) return;
                    for (ResourcePoolModels.Draft draft : drafts) terminalDrafts.putIfAbsent(draft.serverId(), draft);
                    terminalResolved.add(serverId);
                    ResourcePoolModels.Draft draft = terminalDrafts.get(serverId);
                    if (draft != null) readTerminal(owner, draft);
                }
            }).whenComplete((ignored, failure) -> {
                if (failure == null) return;
                synchronized (this) {
                    if (!current(owner) || !owner.equals(terminalOwner)) return;
                    terminalResolved.add(serverId);
                    terminalOperations.put(serverId, new ServerTerminalPlatform.Operation(serverId, "Import Status Unavailable",
                            ResourcePoolController.message(failure), "", -1,
                            new ServerTerminalPlatform.Action("Open Resources", owner.host()::openResources), null, false));
                }
            });
        } catch (RuntimeException ignored) { }
    }

    private Async<List<ResourcePoolModels.Draft>> catalog(Owner owner, int page, List<ResourcePoolModels.Draft> drafts, int[] reads) {
        if (++reads[0] > 256) return Async.failed(new IllegalStateException("Open Resources To Load More Server Drafts"));
        return call(owner, () -> owner.pools().listPools(page, 50)).thenCompose(pools -> {
            Async<Void> pending = Async.completed(null);
            for (ResourcePoolModels.Pool pool : pools.items()) pending = pending.thenCompose(ignored -> catalogDrafts(owner, pool.id(), 0, drafts, reads));
            return pending.thenCompose(ignored -> pools.hasMore() ? catalog(owner, page + 1, drafts, reads) : Async.completed(List.copyOf(drafts)));
        });
    }

    private Async<Void> catalogDrafts(Owner owner, UUID pool, int page, List<ResourcePoolModels.Draft> drafts, int[] reads) {
        if (++reads[0] > 256) return Async.failed(new IllegalStateException("Open Resources To Load More Server Drafts"));
        return call(owner, () -> owner.pools().listDrafts(pool, page, 50)).thenCompose(values -> {
            require(owner);
            for (ResourcePoolModels.Draft draft : values.items()) if (draft.metadata().serverImport() != null
                    && draft.state() != ResourcePoolModels.DraftState.ABANDONED) drafts.add(draft);
            return values.hasMore() ? catalogDrafts(owner, pool, page + 1, drafts, reads) : Async.completed(null);
        });
    }

    private synchronized void readTerminal(Owner owner, ResourcePoolModels.Draft draft) {
        Key key = key(owner, draft);
        if (completed.containsKey(key)) { terminalOperations.remove(draft.serverId()); return; }
        Task task = tasks.get(key);
        if (task != null && current(task.owner)) { publish(task); return; }
        if (confirming.containsKey(key)) return;
        long now = System.currentTimeMillis();
        if (now < terminalReads.getOrDefault(draft.serverId(), 0L)) return;
        terminalReads.put(draft.serverId(), Long.MAX_VALUE);
        call(owner, () -> owner.pools().getImport(draft.poolId(), draft.id())).whenComplete((status, failure) -> ui(() -> {
            synchronized (this) {
                if (!current(owner) || !owner.equals(terminalOwner)) return;
                terminalReads.put(draft.serverId(), System.currentTimeMillis() + 5_000);
                Task active = tasks.get(key);
                if (active != null && current(active.owner) || confirming.containsKey(key)) return;
                Throwable problem = failure;
                try {
                    if (problem == null) {
                        validate(status, draft.metadata().serverImport(), draft.serverId());
                        if ("COMPLETE".equals(status.state())) { recordComplete(owner, draft, status); return; }
                    }
                } catch (RuntimeException changed) { problem = changed; }
                String reason = problem == null ? status.reason() : ResourcePoolController.message(problem);
                terminalOperations.put(draft.serverId(), new ServerTerminalPlatform.Operation(draft.id().toString(),
                        problem == null ? "Import Pending" : "Import Needs Attention", reason, "", -1,
                        new ServerTerminalPlatform.Action("Resume Import", screen -> resume(screen, draft)), null, true));
            }
        }));
    }

    private synchronized void cancelUpload(Task task, TransferTask copy) {
        require(task);
        if (!task.running || task.uploaded || task.cancelling || "EXTRACTING".equals(task.progress.state())
                || task.copy != copy || copy.settled().isDone()) return;
        task.cancelling = true;
        update(task, "CANCELLING", "Stopping The Upload", task.progress.copied(), task.progress.total());
        copy.cancel().run();
    }

    private synchronized void cancelPacking(Task task, Async<Packing> packing) {
        require(task);
        if (!task.running || task.cancelling || task.packing != packing) return;
        task.cancelling = true;
        fail(task, new Async.Cancellation());
    }

    private synchronized void terminalFinalization(Owner owner, ResourcePoolModels.Draft draft, String title, String reason, boolean active) {
        if (!current(owner)) return;
        terminalOwner(owner);
        terminalDrafts.put(draft.serverId(), draft);
        terminalOperations.put(draft.serverId(), new ServerTerminalPlatform.Operation(draft.id().toString(), title, reason, "", -1,
                active ? null : new ServerTerminalPlatform.Action("Resume Import", screen -> resume(screen, draft)), null, true));
    }

    public synchronized boolean submitted(ResourcePoolController.Creation creation) {
        try {
            Key key = key(owner(), creation);
            return tasks.containsKey(key) || completed.containsKey(key);
        } catch (RuntimeException failure) { return false; }
    }

    public synchronized void abandon(SourceSelection source) {
        tasks.values().stream().filter(task -> task.source == source).forEach(task -> task.abandoned = true);
        List<Key> unused = selections.entrySet().stream().filter(entry -> entry.getValue().source() == source
                && !tasks.containsKey(entry.getKey())).map(Map.Entry::getKey).toList();
        for (Key key : unused) {
            release(selections.remove(key).lease());
            Notification notice = notices.remove(key);
            if (notice != null) ui(notice::dismiss);
        }
    }

    public synchronized void discarded(ResourcePoolModels.Draft draft) {
        if (draft.metadata().serverImport() == null || draft.state() != ResourcePoolModels.DraftState.ABANDONED) return;
        deleted(draft);
    }

    public synchronized void stopForDeletion(ResourcePoolModels.Draft draft) {
        Owner owner = owner();
        Key key = key(owner, draft);
        Async<ServerImportModels.Status> confirmation = confirming.remove(key);
        if (confirmation != null) confirmation.cancel();
        Task task = tasks.get(key);
        if (task == null) return;
        task.deleting = true;
        IllegalStateException stopped = new IllegalStateException("Import Stopped For Server Deletion. Follow Deletion In Resources");
        if (task.running) fail(task, stopped);
        else {
            synchronized (task) { task.failure = stopped; }
            update(task, "FAILED", stopped.getMessage(), task.progress.copied(), task.progress.total());
        }
    }

    public synchronized void deleted(ResourcePoolModels.Draft draft) {
        if (draft.metadata().serverImport() == null) return;
        Owner owner;
        try { owner = owner(); }
        catch (RuntimeException failure) { return; }
        Key key = key(owner, draft);
        Notification notice = notices.remove(key);
        Task task = tasks.remove(key);
        if (task != null) {
            task.discarded = true;
            fail(task, new IllegalStateException("Draft Discarded"));
            if (task.poll != null) task.poll.cancel();
            if (task.notice != null) task.notice.update().message("Import Discarded").description(draft.metadata().name())
                    .type(Notification.Type.INFO).loading(false).autoSlideOut(true).action((Runnable) null).commit();
        }
        if (task == null && notice != null) notice.update().message("Import Discarded").description(draft.metadata().name())
                .type(Notification.Type.INFO).loading(false).autoSlideOut(true).action((Runnable) null).commit();
        Selection selection = selections.remove(key);
        if (selection != null) release(selection.lease());
        boolean changed = manifests.remove(key) != null;
        terminalDrafts.remove(draft.serverId());
        terminalOperations.remove(draft.serverId());
        terminalResolved.add(draft.serverId());
        changed |= completed.remove(key) != null;
        Async<ServerImportModels.Status> confirmation = confirming.remove(key);
        if (confirmation != null) { confirmation.cancel(); changed = true; }
        if (task != null || selection != null || changed) revision++;
    }

    private static Key key(Owner owner, ResourcePoolController.Creation creation) {
        return new Key(owner.account(), creation.poolId(), creation.draftId());
    }

    private static Key key(Owner owner, ResourcePoolModels.Draft draft) {
        return new Key(owner.account(), draft.poolId(), draft.id());
    }

    private static Key key(Owner owner, SourceSelection source) {
        return new Key(owner.account(), null, source.source().id());
    }

    public synchronized long revision() { return revision; }

    private synchronized Notification notice(Key key, String message, String description, boolean loading) {
        Notification notice = notices.get(key);
        if (notice == null || !notice.isActive() || !notice.isVisible()) {
            notice = new Notification.Builder().message(message).description(description).key("server-import-" + key.id())
                    .type(Notification.Type.INFO).loading(loading).autoSlideOut(false).deduplicate(false).build();
            notices.put(key, notice);
        } else {
            Notification retained = notice;
            ui(() -> {
                retained.repurpose(message, description, Notification.Type.INFO, null);
                retained.update().loading(loading).autoSlideOut(false).progress(-1, 100).commit();
            });
        }
        Task task = tasks.get(key);
        if (task != null) task.notice = notice;
        return notice;
    }

    public synchronized void submissionFailed(SourceSelection source, Throwable failure) {
        Selection selected = selections.values().stream().filter(value -> value.source() == source).findFirst().orElse(null);
        if (selected == null) {
            Notification.error("Import Needs Attention", ResourcePoolController.message(failure), failure);
            return;
        }
        problem(key(selected.owner(), source), "Import Needs Attention", failure);
    }

    private void problem(Key key, String title, Throwable failure) {
        Notification notice = notice(key, title, ResourcePoolController.message(failure), false);
        notice.update().cause(failure).type(Notification.Type.ERROR).commit();
    }

    public synchronized Notification activating(ResourcePoolModels.Draft draft) {
        return notice(key(owner(), draft), "Submitting Activation", draft.metadata().name(), true);
    }

    public void open(Screen screen) {
        try {
            Owner owner = owner();
            select(screen, owner, null, source -> ResourcePoolScreen.openImport(screen, client, source));
        } catch (RuntimeException failure) {
            Notification.error("Import Unavailable", ResourcePoolController.message(failure), failure);
        }
    }

    private void select(Screen screen, Owner owner, ResourcePoolModels.Draft draft, Consumer<SourceSelection> next) {
        require(owner);
        owner.host().openServerImport(screen, (path, provider) -> {
            if (!current(owner) || path == null || provider == null) return;
            AutoCloseable lease = provider.retain();
            synchronized (this) { leases.add(lease); }
            Key noticeKey = draft == null ? new Key(owner.account(), null, UUID.randomUUID()) : key(owner, draft);
            Notification notice = notice(noticeKey, "Checking Source Server", path.parent().fileName(), true);
            InspectionNotice inspection = new InspectionNotice(owner, notice);
            long started = System.nanoTime();
            sourceState(owner, path.parent(), provider).thenCompose(state -> {
                requireStoppedSource(state, true);
                return inspectionFiles(owner, draft).thenCompose(retained -> ServerImportSource.inspect(path, provider, inspection, retained,
                                draft == null ? (software, version, build) -> call(owner, () -> owner.pools().importRuntime(software, version, build)) : null,
                                draft == null ? null : draft.metadata().serverImport().runtime(),
                                owner.host().serverImportDigest()))
                        .thenApply(source -> new InspectedSource(source, state));
            }).whenComplete((inspected, failure) -> ui(() -> {
                inspection.finish();
                notice.update().loading(false).commit();
                if (!current(owner) || !ScreenManager.getInstance().isScreenActive(screen)) {
                    release(lease);
                    synchronized (this) { notices.remove(noticeKey, notice); }
                    notice.dismiss();
                    return;
                }
                if (failure != null) {
                    release(lease);
                    if (draft == null) synchronized (this) { notices.remove(noticeKey, notice); }
                    notice.update().message("Source Needs Attention").description(ResourcePoolController.message(failure))
                            .cause(failure).type(Notification.Type.ERROR).autoSlideOut(true).commit();
                    return;
                }
                SourceSelection source = inspected.source();
                ReLog.logger(LogTypes.FILESYSTEM).component(ServerImportCoordinator.class).operation("Reactor Import")
                        .with("importId", draft == null ? source.source().id() : draft.metadata().serverImport().id())
                        .with("elapsedMs", (System.nanoTime() - started) / 1_000_000L)
                        .with("files", source.files().size()).with("bytes", source.bytes()).info("Reactor Import Source Inspected");
                if (draft != null && (!draft.metadata().serverImport().entrypoint().equals(source.source().entrypoint())
                        || !Objects.equals(draft.metadata().serverImport().runtime(), source.source().runtime()))) {
                    release(lease);
                    notice.update().message("Choose The Original Entrypoint").description(draft.metadata().serverImport().entrypoint())
                            .type(Notification.Type.WARN).commit();
                    return;
                }
                if (draft != null) {
                    synchronized (this) {
                        Task task = tasks.get(key(owner, draft));
                        if (task != null && !task.inventory.equals(source.files())) {
                            release(lease);
                            notice.update().message("Source Files Changed").description("Restore The Original File Inventory Before Resuming This Import")
                                    .type(Notification.Type.WARN).commit();
                            return;
                        }
                    }
                }
                if (draft == null) synchronized (this) {
                    notices.remove(noticeKey, notice);
                    notices.put(key(owner, source), notice);
                }
                if (inspected.state() == ImportSourceState.STOPPED) {
                    if (admitSource(owner, draft, source, lease, notice, false)) next.accept(source);
                    else release(lease);
                    return;
                }
                notice.update().message("Review Import Source").description(source.source().name()).commit();
                confirm(screen, owner, draft, source, lease, notice, next);
            }));
        });
    }

    private Async<List<ServerImportModels.File>> inspectionFiles(Owner owner, ResourcePoolModels.Draft draft) {
        if (draft == null) return Async.completed(null);
        Key key = key(owner, draft);
        synchronized (this) {
            Task task = tasks.get(key);
            if (task != null) return Async.completed(task.finish.files());
            ServerImportModels.Finish saved = manifests.get(key);
            if (saved != null) return Async.completed(saved.files());
        }
        Async<List<ServerImportModels.File>> result = Async.pending();
        call(owner, () -> owner.pools().importManifest(draft.poolId(), draft.id())).whenComplete((manifest, failure) -> {
            if (failure != null) {
                if (missingManifest(failure)) result.complete(null);
                else result.fail(failure);
                return;
            }
            try {
                require(owner);
                synchronized (this) { manifests.put(key, manifest); }
                result.complete(manifest.files());
            } catch (RuntimeException error) { result.fail(error); }
        });
        return result;
    }

    private static boolean missingManifest(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            int status = current instanceof RemotelyCapabilityException capability ? capability.status()
                    : current instanceof ReStudioApiException api ? api.getStatus() : 0;
            if (status == 409 && "The Import File Manifest Has Not Been Prepared".equals(current.getMessage())) return true;
        }
        return false;
    }

    private final class InspectionNotice implements Consumer<ServerImportSource.InspectionProgress> {
        private final Owner owner;
        private final Notification notice;
        private ServerImportSource.InspectionProgress latest;
        private boolean queued;
        private boolean finished;

        private InspectionNotice(Owner owner, Notification notice) {
            this.owner = owner;
            this.notice = notice;
        }

        @Override
        public void accept(ServerImportSource.InspectionProgress progress) {
            synchronized (this) {
                if (finished) return;
                latest = progress;
                if (queued) return;
                queued = true;
            }
            ui(() -> {
                ServerImportSource.InspectionProgress value;
                synchronized (this) {
                    queued = false;
                    if (finished || !current(owner)) return;
                    value = latest;
                }
                notice.update().message("Scanning Server Files").description(value.files() + " Files • " + value.folders() + " Folders • " + value.folder()).commit();
            });
        }

        private synchronized void finish() {
            finished = true;
            latest = null;
        }
    }

    private void confirm(Screen screen, Owner owner, ResourcePoolModels.Draft draft, SourceSelection source,
                         AutoCloseable lease, Notification notice, Consumer<SourceSelection> next) {
        PopupWidget[] popup = new PopupWidget[1];
        boolean[] accepted = {false};
        PopupWidget.Builder builder = new PopupWidget.Builder("Import Server").width(470)
                .addRow(new PopupWidget.PopupRow.Builder("", new MountableButtonWidget.Builder(source.source().name())
                        .description(source.files().size() + " Files • " + source.software() + " " + source.version()).build()).build())
                .addRow(new PopupWidget.PopupRow.Builder("", new MountableButtonWidget.Builder("Source Status Is Unknown")
                        .description("Stop The Source Server And Keep Its Files Unchanged Until The Copy Finishes").build()).build())
                .addTitleAction("Source Is Stopped", () -> {
                    if (!admitSource(owner, draft, source, lease, notice, true)) return;
                    accepted[0] = true;
                    popup[0].hide();
                    next.accept(source);
                }, PopupWidget.TitleActionRole.PRIMARY)
                .onClose(() -> {
                    if (accepted[0]) return;
                    release(lease);
                    if (draft == null) synchronized (this) { notices.remove(key(owner, source), notice); }
                    notice.update().message("Import Paused").description(source.source().name()).loading(false).autoSlideOut(true).commit();
                });
        popup[0] = builder.build();
        popup[0].setX((screen.getWidth() - popup[0].getWidth()) / 2);
        popup[0].setY((screen.getHeight() - popup[0].getHeight()) / 2);
        screen.addDrawableChild(popup[0]);
        popup[0].show();
    }

    private synchronized boolean admitSource(Owner owner, ResourcePoolModels.Draft draft, SourceSelection source,
                                             AutoCloseable lease, Notification notice, boolean confirmed) {
        if (!current(owner)) return false;
        Key key = draft == null ? key(owner, source) : key(owner, draft);
        Task task = tasks.get(key);
        if (task != null && task.running) {
            notice.update().message("Import In Progress").description("Wait For This Import Before Selecting The Source Again")
                    .type(Notification.Type.WARN).commit();
            return false;
        }
        Selection old = selections.put(key, new Selection(owner, source, lease, confirmed));
        if (old != null) release(old.lease());
        notice.update().message(draft == null ? "Configure Imported Server" : "Resuming Import")
                .description(source.source().name()).commit();
        return true;
    }

    private static void requireStoppedSource(ImportSourceState state, boolean allowUnmanaged) {
        if (state == ImportSourceState.STOPPED || state == ImportSourceState.UNMANAGED && allowUnmanaged) return;
        throw new IllegalStateException(state == ImportSourceState.ACTIVE ? "Stop The Source Server Before Importing"
                : state == ImportSourceState.UNMANAGED ? "Source Status Changed. Select The Source Again To Continue"
                : "Source Server State Is Unavailable. Restore Its Connection And Retry");
    }

    private Async<ImportSourceState> sourceState(Owner owner, RemotePath root, RemoteFileSystemProvider provider) {
        return call(owner, () -> {
            Runnable currentFiles = provider.captureFileView();
            currentFiles.run();
            return owner.host().serverImportSourceState(root, provider).thenApply(state -> {
                require(owner);
                currentFiles.run();
                return state;
            });
        });
    }

    public synchronized Async<Void> submit(ResourcePoolController.Creation creation, SourceSelection source,
                                            String name, ServerScreenHost.PoolResources limits,
                                            Map<String, String> settings, Map<String, String> files, String subdomain) {
        Owner owner = owner();
        Key key = key(owner, creation);
        if (completed.containsKey(key)) return Async.completed(null);
        Task existing = tasks.get(key);
        if (existing != null) {
            retry(existing, owner);
            return existing.admission;
        }
        Selection admitted = selections.get(key(owner, source));
        if (admitted == null || admitted.source() != source || !current(admitted.owner())) {
            throw new IllegalStateException("Select And Confirm The Source Again Before Importing");
        }
        Objects.requireNonNull(limits, "Import Resources Are Required");
        Task task = new Task(owner, source, creation, name, limits, settings, files, subdomain, null);
        retry(task, owner);
        return task.admission;
    }

    public void resume(Screen screen, ResourcePoolModels.Draft draft) {
        try {
            Owner owner = owner();
            ServerImportModels.Source identity = Objects.requireNonNull(draft.metadata().serverImport());
            call(owner, () -> owner.pools().getImport(draft.poolId(), draft.id())).whenComplete((status, failure) -> ui(() -> {
                if (!current(owner) || !ScreenManager.getInstance().isScreenActive(screen)) return;
                if (failure != null) {
                    problem(key(owner, draft), "Import Status Unavailable", failure);
                    return;
                }
                try {
                    validate(status, identity, draft.serverId());
                    if ("COMPLETE".equals(status.state())) {
                        Notification notice = notice(key(owner, draft), "Import Complete", draft.metadata().name(), false);
                        synchronized (this) {
                            recordComplete(owner, draft, status);
                        }
                        notice.update().type(Notification.Type.SUCCESS).autoSlideOut(true).commit();
                        return;
                    }
                    Task task;
                    synchronized (this) { task = tasks.get(key(owner, draft)); }
                    if (task != null) {
                        if (task.running) {
                            task.notice = notice(key(owner, draft), "Importing Server", task.progress.reason(), true);
                            publish(task);
                        } else review(screen, owner, draft, task);
                        return;
                    }
                    if ("FINISHING".equals(status.state())) {
                        resumeFinalization(owner, draft);
                        return;
                    }
                    select(screen, owner, draft, source -> {
                        Task restored = new Task(owner, source,
                                new ResourcePoolController.Creation(draft.poolId(), draft.id(), UUID.randomUUID(),
                                        draft.activationRequestId() == null ? UUID.randomUUID() : draft.activationRequestId()),
                                draft.metadata().name(), null, draft.metadata().settings(), draft.metadata().initialFiles(),
                                draft.metadata().subdomain(), draft);
                        synchronized (this) {
                            Key key = key(owner, draft);
                            Task existing = tasks.get(key);
                            if (existing == null) tasks.put(key, restored);
                            else restored = existing;
                        }
                        retry(restored, owner);
                    });
                } catch (RuntimeException error) {
                    problem(key(owner, draft), "Import Needs Attention", error);
                }
            }));
        } catch (RuntimeException failure) {
            Notification.error("Import Unavailable", ResourcePoolController.message(failure), failure);
        }
    }

    private void resumeFinalization(Owner owner, ResourcePoolModels.Draft draft) {
        require(owner);
        Key key = key(owner, draft);
        ServerImportModels.Finish saved;
        Async<ServerImportModels.Status> execution = Async.pending();
        synchronized (this) {
            if (confirming.putIfAbsent(key, execution) != null) return;
            saved = manifests.get(key);
        }
        Notification notice = notice(key, "Finishing Import", draft.metadata().name(), true);
        terminalFinalization(owner, draft, "Finishing Import", "Checking Imported Files", true);
        Async<ServerImportModels.Finish> original = saved == null
                ? call(owner, () -> owner.pools().importManifest(draft.poolId(), draft.id())) : Async.completed(saved);
        original.thenCompose(manifest -> {
            require(owner);
            synchronized (this) { manifests.put(key, manifest); }
            return finishRequest(owner, draft, manifest, () -> {
                require(owner);
                synchronized (this) {
                    if (confirming.get(key) != execution) throw new Async.Cancellation();
                }
            }, status -> ui(() -> {
                synchronized (this) { if (confirming.get(key) != execution) return; }
                notice.update().message("Finishing Import").description(status.reason()).loading(true).commit();
                terminalFinalization(owner, draft, "Finishing Import", status.reason(), true);
            }), 0);
        }).whenComplete((status, failure) -> {
            if (failure == null) execution.complete(status);
            else execution.fail(failure);
        });
        execution.whenComplete((status, failure) -> ui(() -> {
            synchronized (this) { if (!confirming.remove(key, execution)) return; }
            try {
                require(owner);
                if (failure != null) throw new IllegalStateException(ResourcePoolController.message(failure), failure);
                validate(status, draft.metadata().serverImport(), draft.serverId());
                if (!"COMPLETE".equals(status.state())) throw new IllegalStateException(status.reason());
                recordComplete(owner, draft, status);
                notice.update().message("Import Complete").description(draft.metadata().name()).type(Notification.Type.SUCCESS)
                        .loading(false).autoSlideOut(true).action((Runnable) null).commit();
            } catch (RuntimeException error) {
                terminalFinalization(owner, draft, "Import Needs Attention", ResourcePoolController.message(error), false);
                notice.update().message("Import Needs Attention").description(ResourcePoolController.message(error)).cause(error)
                        .type(Notification.Type.WARN).loading(false).action("Retry", () -> {
                            try {
                                Owner signedIn = owner();
                                if (!key.account().equals(signedIn.account())) throw new IllegalStateException("Open The Original Account To Resume");
                                resumeFinalization(signedIn, draft);
                            }
                            catch (RuntimeException retryFailure) {
                                problem(key, "Resume From The Original Account", retryFailure);
                            }
                        }).commit();
            }
        }));
    }

    private synchronized void recordComplete(Owner owner, ResourcePoolModels.Draft draft, ServerImportModels.Status status) {
        Key key = key(owner, draft);
        Task task = tasks.get(key);
        if (task != null && task.running) {
            task.draft = draft;
            completeTask(task, status);
            return;
        }
        rememberComplete(owner, draft, status);
    }

    private void rememberComplete(Owner owner, ResourcePoolModels.Draft draft, ServerImportModels.Status status) {
        Key key = key(owner, draft);
        completed.put(key, status);
        notices.remove(key);
        manifests.remove(key);
        if (owner.equals(terminalOwner)) terminalOperations.remove(draft.serverId());
        Selection selection = selections.remove(key);
        if (selection != null) release(selection.lease());
        tasks.remove(key);
        revision++;
    }

    private void review(Screen screen, Owner owner, ResourcePoolModels.Draft draft, Task task) {
        PopupWidget[] popup = new PopupWidget[1];
        PopupWidget.Builder builder = new PopupWidget.Builder("Resume Import").width(450)
                .addRow(new PopupWidget.PopupRow.Builder("", new MountableButtonWidget.Builder(task.name)
                        .description(task.progress.reason()).build()).build())
                .addTitleAction("Retry", () -> {
                    popup[0].hide();
                    try { retry(task, owner); }
                    catch (RuntimeException failure) { problem(key(owner, draft), "Import Needs Attention", failure); }
                }, "Continue With The Selected Source And Existing Server", PopupWidget.TitleActionRole.PRIMARY)
                .addTitleAction("Select Source Again", () -> {
                    popup[0].hide();
                    select(screen, owner, draft, source -> {
                        synchronized (this) {
                            if (task.running) return;
                            if (!task.inventory.equals(source.files())) {
                                problem(key(owner, draft), "Source Files Changed", new IllegalStateException("Restore The Original File Inventory Before Resuming This Import"));
                                return;
                            }
                            task.source = source;
                        }
                        retry(task, owner);
                    });
                }, "Keep The Original Entrypoint And File Inventory", PopupWidget.TitleActionRole.SECONDARY)
                .onClose(() -> popup[0].hide());
        popup[0] = builder.build();
        popup[0].setX((screen.getWidth() - popup[0].getWidth()) / 2);
        popup[0].setY((screen.getHeight() - popup[0].getHeight()) / 2);
        screen.addDrawableChild(popup[0]);
        popup[0].show();
    }

    private synchronized Async<ServerImportModels.Status> retry(Task task, Owner owner) {
        if (task.discarded) return Async.failed(new IllegalStateException("This Import Draft Was Discarded"));
        if (task.deleting) throw new IllegalStateException("Server Deletion Was Requested. Review Its Status In Resources");
        if (task.running) return task.result;
        require(owner);
        if (!owner.account().equals(task.owner.account())) throw new IllegalStateException("Open The Original Account To Resume");
        if (!task.settling.isDone()) return task.settling.thenCompose(ignored -> retry(task, owner));
        ResourcePoolController controller = new ResourcePoolController(owner.pools(), scheduler,
                () -> current(owner) ? owner.account() : "");
        Async<ResourcePoolModels.Draft> admission;
        try {
            admission = task.draft == null
                    ? controller.createDraft(task.creation, task.name, task.limits, task.settings,
                            task.files, null, task.subdomain, task.identity)
                    : call(owner, () -> owner.pools().getDraft(task.creation.poolId(), task.creation.draftId()));
        } catch (IllegalArgumentException failure) {
            controller.dispose();
            throw failure;
        } catch (RuntimeException failure) {
            admission = Async.failed(failure);
        }
        Key key = key(owner, task.creation);
        tasks.put(key, task);
        Selection selection = selections.remove(key(owner, task.source));
        if (selection != null) selections.put(key, selection);
        Notification sourceNotice = notices.remove(key(owner, task.source));
        if (sourceNotice != null) notices.put(key, sourceNotice);
        else if (!notices.containsKey(key) && task.notice != null) notices.put(key, task.notice);
        task.owner = owner;
        task.copy = null;
        task.running = true;
        task.polls = 0;
        task.result = Async.pending();
        task.admission = Async.pending();
        task.notice = notice(key, "Importing Server", task.name, true);
        Async<ServerImportModels.Status> execution = task.result;
        synchronized (task) {
            if (!task.uploaded) task.transfer = null;
            task.failure = null;
            task.cancelling = false;
            task.phaseNanos.clear();
            task.phaseStarted = 0;
            task.attemptStarted = System.nanoTime();
            task.archivePackingMs = -1;
            task.destinationReadyMs = -1;
        }
        if (task.uploaded) update(task, "FINISHING", "Checking Imported Files", task.progress.copied(), task.progress.total());
        else update(task, "PENDING", "Preparing Destination", 0, 0);
        task.refresh = scheduler.scheduleAtFixedRate(() -> {
            synchronized (task) {
                if (!task.running) return;
                if (task.transfer != null) task.transfer.update(task.progress.copied(), task.progress.total());
            }
            publish(task);
        }, Duration.ofSeconds(1), Duration.ofSeconds(1));
        admission.whenComplete((draft, failure) -> {
            if (!task.running || task.result != execution) {
                controller.dispose();
                return;
            }
            if (failure != null) {
                controller.dispose();
                synchronized (this) {
                    if (task.draft == null && !task.creationUncertain && rejectedCreate(failure)) {
                        task.rejected = true;
                        tasks.remove(key, task);
                        Selection retained = selections.remove(key);
                        Notification retainedNotice = notices.remove(key);
                        if (retained != null) {
                            if (task.abandoned) release(retained.lease());
                            else {
                                Key sourceKey = key(owner, retained.source());
                                selections.put(sourceKey, retained);
                                if (retainedNotice != null) notices.put(sourceKey, retainedNotice);
                            }
                        }
                    } else if (task.draft == null) task.creationUncertain = true;
                    fail(task, failure);
                }
                return;
            }
            if (draft == null || !task.identity.equals(draft.metadata().serverImport())) {
                controller.dispose();
                task.creationUncertain = true;
                fail(task, new IllegalStateException("Import Draft Identity Changed"));
                return;
            }
            task.draft = draft;
            task.admission.complete(null);
            if (draft.state() == ResourcePoolModels.DraftState.DRAFT && task.limits != null) {
                Async<ResourcePoolModels.Draft> activation = call(owner, () -> controller.activate(task.creation, draft, task.limits));
                startPacking(task, execution);
                activation.whenComplete((active, error) -> {
                    controller.dispose();
                    acceptDraft(task, execution, active, error);
                });
            } else { controller.dispose(); advance(task); }
        });
        return task.result;
    }

    private static boolean rejectedCreate(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            int status = current instanceof RemotelyCapabilityException capability ? capability.status()
                    : current instanceof ReStudioApiException api ? api.getStatus() : 0;
            if (status >= 400 && status < 500 && status != 408 && status != 409 && status != 429) return true;
        }
        return false;
    }

    private void advance(Task task) {
        if (task.discarded || task.deleting) return;
        Async<ServerImportModels.Status> execution = task.result;
        try {
            require(task);
            if (!task.identity.equals(task.draft.metadata().serverImport())) throw new IllegalStateException("Import Draft Identity Changed");
            if (task.draft.state() == ResourcePoolModels.DraftState.ACTIVATING) {
                startPacking(task, execution);
                waitFor(task, "Preparing Destination", () -> call(task.owner,
                        () -> task.owner.pools().getDraft(task.creation.poolId(), task.creation.draftId()))
                        .whenComplete((draft, failure) -> acceptDraft(task, execution, draft, failure)));
                return;
            }
            if (task.draft.state() != ResourcePoolModels.DraftState.ACTIVE) {
                throw new IllegalStateException("Review The Existing Draft In Server Drafts Before Resuming Import");
            }
            call(task.owner, () -> task.owner.pools().getImport(task.creation.poolId(), task.creation.draftId()))
                    .thenCompose(status -> {
                        require(task);
                        if (!task.running || task.result != execution) throw new Async.Cancellation();
                        validate(status, task.identity, task.draft.serverId());
                        if ("COMPLETE".equals(status.state())) return Async.completed(status);
                        if (task.uploaded || "FINISHING".equals(status.state())) return confirmFiles(task);
                        showDestinationProgress(task, "PENDING", "Preparing Destination");
                        startPacking(task, execution);
                        return ready(task, execution);
                    }).whenComplete((status, failure) -> settleAttempt(task, execution, status, failure));
        } catch (RuntimeException failure) { fail(task, failure); }
    }

    private synchronized void acceptDraft(Task task, Async<ServerImportModels.Status> execution, ResourcePoolModels.Draft draft, Throwable failure) {
        if (!task.running || task.result != execution) return;
        if (failure != null) fail(task, failure);
        else {
            task.draft = draft;
            advance(task);
        }
    }

    private Async<ServerImportModels.Status> ready(Task task, Async<ServerImportModels.Status> execution) {
        return call(task.owner, () -> task.owner.api().getServerStatus(task.draft.serverId())).thenCompose(state -> {
            require(task);
            if (!task.running || task.result != execution) throw new Async.Cancellation();
            if (state == null) return Async.failed(new IllegalStateException("Destination Status Is Unavailable"));
            if (state.suspended) return Async.failed(new IllegalStateException("Destination Is Suspended. Review Hosting Before Retrying"));
            if (state.installing || ServerScreenHost.ServerState.parse(state.currentState) == ServerScreenHost.ServerState.INSTALLING) {
                waitFor(task, "Preparing Java And Server Runtime", () -> ready(task, execution).whenComplete((status, failure) -> settleAttempt(task, execution, status, failure)));
                return Async.completed(null);
            }
            if (ServerScreenHost.ServerState.parse(state.currentState) != ServerScreenHost.ServerState.STOPPED) {
                return Async.failed(new IllegalStateException("Stop The Destination Server Before Retrying Import"));
            }
            return call(task.owner, () -> task.owner.pools().prepareImport(task.creation.poolId(), task.creation.draftId(), task.finish))
                    .thenCompose(prepared -> {
                        require(task);
                        if (!task.running || task.result != execution) throw new Async.Cancellation();
                        validate(prepared, task.identity, task.draft.serverId());
                        if ("COMPLETE".equals(prepared.state())) return Async.completed(prepared);
                        if ("FINISHING".equals(prepared.state())) return confirmFiles(task);
                        if (prepared.waiting()) {
                            waitFor(task, prepared.reason(), () -> advance(task));
                            return Async.completed(null);
                        }
                        return copy(task);
                    });
        });
    }

    private synchronized void settleAttempt(Task task, Async<ServerImportModels.Status> execution, ServerImportModels.Status status, Throwable failure) {
        if (!task.running || task.result != execution) return;
        if (failure != null) fail(task, failure);
        else if (status != null) finish(task, status);
    }

    private synchronized void startPacking(Task task, Async<ServerImportModels.Status> execution) {
        if (!task.running || task.result != execution || task.packing != null || task.uploaded || task.source.files().isEmpty()) return;
        Owner owner = task.owner;
        SourceSelection source = task.source;
        Async<Packing> pending = Async.pending();
        task.packing = pending;
        checkCopySource(task).thenApply(ignored -> {
            synchronized (ServerImportCoordinator.this) {
                requireAttempt(task, execution);
                ImportArchive archive = owner.host().serverImportArchive(source.bytes(), () -> checkCopySource(task),
                        () -> extracting(task, execution));
                if (archive == null) return null;
                AutoCloseable sourceLease = source.provider().retain();
                long started = System.nanoTime();
                update(task, "PACKING", "Packing Server Files", 0, source.bytes());
                TransferTask transfer;
                try {
                    transfer = ServerImportSource.prepareArchive(source, archive, progress -> copyProgress(task, execution, progress));
                } catch (RuntimeException failure) {
                    closePackingLease(sourceLease);
                    archive.close();
                    throw failure;
                }
                transfer.settled().whenComplete((unused, failure) -> {
                    closePackingLease(sourceLease);
                    boolean waiting;
                    synchronized (task) {
                        if (task.result == execution) task.archivePackingMs = (System.nanoTime() - started) / 1_000_000;
                        waiting = task.running && task.result == execution && task.destinationReadyMs < 0;
                    }
                    if (failure != null && !(failure instanceof ArchiveUnavailable)) settleAttempt(task, execution, null, failure);
                    else if (waiting) showDestinationProgress(task, "PREPARING", "Preparing Destination");
                });
                return new Packing(archive, transfer);
            }
        }).whenComplete((packing, failure) -> {
            if (failure == null) pending.complete(packing);
            else pending.fail(failure);
        });
        pending.whenComplete((packing, failure) -> {
            if (failure != null) settleAttempt(task, execution, null, failure);
        });
    }

    private synchronized void extracting(Task task, Async<ServerImportModels.Status> execution) {
        requireAttempt(task, execution);
        update(task, "EXTRACTING", "Extracting Server Files On Reactor", task.progress.copied(), task.progress.total());
    }

    private void closePackingLease(AutoCloseable lease) {
        try { lease.close(); }
        catch (Exception failure) {
            ReLog.logger(LogTypes.FILESYSTEM).component(ServerImportCoordinator.class).warn("Import Source Release Failed", failure);
        }
    }

    private void settleTransfers(Task task) {
        Async<Packing> packing = task.packing;
        task.packing = null;
        TransferTask copy = task.copy;
        if (packing == null && (copy == null || copy.settled().isDone())) return;
        Async<Void> settled = Async.pending();
        task.settling = settled;
        if (packing != null) {
            packing.whenComplete((prepared, failure) -> {
                if (prepared == null) settled.complete(null);
                else {
                    prepared.transfer().cancel().run();
                    prepared.transfer().settled().whenComplete((ignored, packingFailure) ->
                            Async.supply(prepared.archive()::close).thenCompose(cleanup -> cleanup).whenComplete((closed, cleanupFailure) -> {
                                if (cleanupFailure != null) ReLog.logger(LogTypes.FILESYSTEM).component(ServerImportCoordinator.class)
                                        .warn("Import Archive Cleanup Failed", cleanupFailure);
                                settled.complete(null);
                            }));
                }
            });
        } else {
            copy.cancel().run();
            copy.settled().whenComplete((ignored, failure) -> settled.complete(null));
        }
    }

    private Async<ServerImportModels.Status> copy(Task task) {
        Async<ServerImportModels.Status> execution = task.result;
        synchronized (task) { task.destinationReadyMs = (System.nanoTime() - task.attemptStarted) / 1_000_000; }
        Async<Packing> packing = task.packing;
        return call(task.owner, () -> task.owner.host().serverImportFiles(task.draft.serverId())).thenCompose(destination -> {
            GuardedFiles guarded = new GuardedFiles(task, destination);
            return (packing == null ? Async.<Packing>completed(null) : packing).thenCompose(prepared -> {
                if (prepared != null) return Async.completed(prepared);
                return checkCopySource(task).thenApply(ignored -> null);
            }).thenCompose(prepared -> beginCopy(task, execution, destination, guarded, prepared)).thenCompose(ignored -> {
                requireAttempt(task, execution);
                return checkCopySource(task).thenCompose(checked -> applyConfiguration(task, guarded));
            }).thenCompose(ignored -> {
                requireAttempt(task, execution);
                return confirmFiles(task);
            });
        });
    }

    private synchronized Async<Void> beginCopy(Task task, Async<ServerImportModels.Status> execution, RemoteFileSystemProvider destination,
                                               GuardedFiles guarded, Packing prepared) {
        requireAttempt(task, execution);
        if (prepared != null) prepared.archive().bind(destination);
        TransferTask copy = ServerImportSource.copyTask(task.source, guarded, progress -> copyProgress(task, execution, progress),
                prepared == null ? null : prepared.archive(), prepared == null ? null : prepared.transfer());
        task.copy = copy;
        task.packing = null;
        publish(task);
        return copy.settled();
    }

    private void copyProgress(Task task, Async<ServerImportModels.Status> execution, ServerImportSource.CopyProgress progress) {
        requireAttempt(task, execution);
        String reason = switch (progress.stage()) {
            case VALIDATING -> "Checking Source Files";
            case PREPARING -> "Preparing Destination Folder";
            case READING -> "Reading Source File";
            case PACKING -> "Packing Server Files";
            case COPYING -> "Uploading Server Files";
            case UPLOADING_ARCHIVE -> "Uploading Server Archive";
            case VERIFYING -> "Checking Destination Files";
        };
        String state = progress.copied() > 0 && (progress.stage() == ServerImportSource.CopyStage.PREPARING
                || progress.stage() == ServerImportSource.CopyStage.READING) ? "COPYING" : progress.stage().name();
        update(task, state, reason + " • " + progress.files() + " / " + progress.totalFiles()
                + " Files • " + progress.path(), progress.copied(), progress.total());
    }

    private void requireAttempt(Task task, Async<ServerImportModels.Status> execution) {
        require(task);
        if (!task.running || task.result != execution || task.cancelling) throw new Async.Cancellation();
    }

    private Async<Void> checkCopySource(Task task) {
        require(task);
        SourceSelection source = task.source;
        boolean confirmed;
        synchronized (this) {
            Selection selection = selections.get(key(task.owner, task.creation));
            confirmed = selection != null && selection.source() == source && selection.confirmed();
        }
        return sourceState(task.owner, source.root(), source.provider()).thenAccept(state -> {
            require(task);
            if (task.cancelling || task.source != source) throw new Async.Cancellation();
            requireStoppedSource(state, confirmed);
        });
    }

    private Async<ServerImportModels.Status> confirmFiles(Task task) {
        require(task);
        task.uploaded = true;
        update(task, "FINISHING", "Checking Imported Files", task.progress.copied(), task.progress.total());
        Async<ServerImportModels.Status> execution = task.result;
        return finishRequest(task.owner, task.draft, task.finish, () -> {
            require(task);
            if (!task.running || task.result != execution) throw new Async.Cancellation();
        }, status -> update(task, "FINISHING", status.reason(), task.progress.copied(), task.progress.total()), 0);
    }

    private Async<ServerImportModels.Status> finishRequest(Owner owner, ResourcePoolModels.Draft draft, ServerImportModels.Finish manifest,
                                                           Runnable current, Consumer<ServerImportModels.Status> progress, int polls) {
        return finishRequest(owner, draft, manifest, current, progress, polls, true);
    }

    private Async<ServerImportModels.Status> finishRequest(Owner owner, ResourcePoolModels.Draft draft, ServerImportModels.Finish manifest,
                                                           Runnable current, Consumer<ServerImportModels.Status> progress, int polls, boolean submit) {
        current.run();
        Async<ServerImportModels.Status> request = submit
                ? call(owner, () -> owner.pools().finishImport(draft.poolId(), draft.id(), manifest))
                : call(owner, () -> owner.pools().getImport(draft.poolId(), draft.id()));
        return request.exceptionallyCompose(failure -> {
            current.run();
            if (!retryableFinishRequest(failure)) return Async.failed(failure);
            return call(owner, () -> owner.pools().getImport(draft.poolId(), draft.id())).thenCompose(status -> {
                current.run();
                validate(status, draft.metadata().serverImport(), draft.serverId());
                return "COMPLETE".equals(status.state()) || "FINISHING".equals(status.state())
                        ? Async.completed(status) : Async.failed(failure);
            });
        }).thenCompose(status -> {
            current.run();
            validate(status, draft.metadata().serverImport(), draft.serverId());
            if ("COMPLETE".equals(status.state())) return Async.completed(status);
            if (!status.waiting()) return Async.failed(new IllegalStateException(status.reason()));
            if (polls >= 900) return Async.failed(new IllegalStateException("Import Confirmation Is Still Pending. Resume This Import In Resources"));
            progress.accept(status);
            Async<ServerImportModels.Status> result = Async.pending();
            TaskScheduler.ScheduledTask next = scheduler.schedule(() -> {
                try {
                    current.run();
                    finishRequest(owner, draft, manifest, current, progress, polls + 1, !status.checking()).whenComplete((completed, failure) -> {
                        if (failure == null) result.complete(completed);
                        else result.fail(failure);
                    });
                } catch (RuntimeException failure) { result.fail(failure); }
            }, Duration.ofSeconds(2));
            result.onCancel(next::cancel);
            return result;
        });
    }

    private static boolean retryableFinishRequest(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof Async.Cancellation) return false;
            int status = cause instanceof RemotelyCapabilityException capability ? capability.status()
                    : cause instanceof ReStudioApiException api ? api.getStatus() : 0;
            if (status != 0) return status == 408 || status == 429 || status >= 500;
        }
        return true;
    }

    private Async<Void> applyConfiguration(Task task, RemoteFileSystemProvider destination) {
        update(task, "FINISHING", "Applying Server Settings", task.progress.copied(), task.progress.total());
        Async<Void> result = Async.completed(null);
        for (Map.Entry<String, String> file : new TreeMap<>(task.files).entrySet()) {
            RemotePath path = RemotePath.root().resolve(file.getKey());
            for (int depth = 1; depth < path.nameCount(); depth++) {
                RemotePath directory = RemotePath.root().resolve(path.subpath(0, depth));
                result = result.thenCompose(ignored -> destination.exists(directory).thenCompose(exists -> exists
                        ? Async.completed(null) : destination.createDirectory(directory)));
            }
            result = result.thenCompose(ignored -> destination.write(path, file.getValue()));
        }
        return result;
    }

    private void waitFor(Task task, String reason, Runnable next) {
        Async<ServerImportModels.Status> execution = task.result;
        requireAttempt(task, execution);
        if (++task.polls > 900) throw new IllegalStateException("Destination Setup Is Still Pending. Resume This Import From Server Drafts");
        showDestinationProgress(task, "PREPARING", reason);
        task.poll = scheduler.schedule(() -> {
            try { requireAttempt(task, execution); next.run(); }
            catch (RuntimeException failure) { settleAttempt(task, execution, null, failure); }
        }, Duration.ofSeconds(2));
    }

    private void showDestinationProgress(Task task, String state, String reason) {
        Async<Packing> pending = task.packing;
        if (pending != null && !pending.isDone()) return;
        Packing packing = pending == null ? null : pending.getNow(null);
        if (packing != null && !packing.transfer().settled().isDone()) return;
        update(task, state, reason, 0, 0);
    }

    private <T> Async<T> call(Owner owner, Supplier<Async<T>> effect) {
        try { require(owner); return Async.withTimeout(effect.get(), scheduler, Duration.ofSeconds(30)); }
        catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private void require(Task task) {
        require(task.owner);
        if (task.discarded || task.deleting) throw new IllegalStateException("Import Stopped For Server Deletion");
    }

    private static void validate(ServerImportModels.Status status, ServerImportModels.Source source, String serverId) {
        if (status == null || !source.id().equals(status.id()) || !serverId.equals(status.serverId())) {
            throw new IllegalStateException("Import Server Identity Changed. Review The Existing Draft Before Retrying");
        }
    }

    private synchronized void finish(Task task, ServerImportModels.Status status) {
        try {
            require(task);
            validate(status, task.identity, task.draft.serverId());
            if (!"COMPLETE".equals(status.state())) throw new IllegalStateException(status.reason());
            completeTask(task, status);
        } catch (RuntimeException failure) { fail(task, failure); }
    }

    private void completeTask(Task task, ServerImportModels.Status status) {
        task.running = false;
        settleTransfers(task);
        rememberComplete(task.owner, task.draft, status);
        if (task.refresh != null) task.refresh.cancel();
        if (task.poll != null) task.poll.cancel();
        update(task, "COMPLETE", "Import Complete", task.progress.copied(), task.progress.total());
        task.admission.complete(null);
        task.result.complete(status);
    }

    private synchronized void fail(Task task, Throwable failure) {
        if (!task.running) return;
        task.running = false;
        settleTransfers(task);
        if (task.refresh != null) task.refresh.cancel();
        if (task.poll != null) task.poll.cancel();
        synchronized (task) { task.failure = task.cancelling ? null : failure; }
        update(task, task.cancelling ? "PAUSED" : "FAILED", task.cancelling ? "Import Paused. Resume Import To Continue"
                : ResourcePoolController.message(failure), task.progress.copied(), task.progress.total());
        task.result.fail(failure);
        task.admission.fail(failure);
    }

    private void update(Task task, String state, String reason, long copied, long total) {
        synchronized (task) {
            if (!task.running && !"FAILED".equals(state) && !"PAUSED".equals(state) && !"COMPLETE".equals(state)) return;
            if (task.phaseStarted == 0 || !task.progress.state().equals(state)) {
                long now = System.nanoTime();
                if (task.phaseStarted != 0) task.phaseNanos.merge(task.progress.state(), now - task.phaseStarted, Long::sum);
                if ("FAILED".equals(state) || "PAUSED".equals(state) || "COMPLETE".equals(state)) {
                    Map<String, Long> elapsed = new TreeMap<>();
                    task.phaseNanos.forEach((phase, nanos) -> elapsed.put(phase, nanos / 1_000_000L));
                    ReLog.logger(LogTypes.FILESYSTEM).component(ServerImportCoordinator.class).operation("Reactor Import")
                            .with("importId", task.identity.id()).with("state", state).with("phaseMs", elapsed)
                            .with("archivePackingMs", task.archivePackingMs).with("destinationReadyMs", task.destinationReadyMs).info("Reactor Import Timings");
                }
                task.phaseStarted = now;
            }
            if (uploading(state) && total > 0 && (task.progress.total() != total || copied < task.progress.copied())) task.transfer = null;
            task.progress = new Progress(task.identity.id(), task.creation.poolId(), task.creation.draftId(),
                    task.draft == null ? "" : task.draft.serverId(), state, reason, copied, total);
            if (total > 0 && task.transfer == null) task.transfer = new FileTransferProgress(total);
            if (task.transfer != null) task.transfer.update(copied, total);
        }
        publish(task);
    }

    private void publish(Task task) {
        synchronized (task) {
            if (task.updateQueued) return;
            task.updateQueued = true;
        }
        ui(() -> {
            Progress progress;
            String transfer;
            int percentage;
            Throwable cause;
            synchronized (task) {
                progress = task.progress;
                transfer = task.transfer == null || progress.total() == 0 || "PACKING".equals(progress.state()) ? "" : uploading(progress.state())
                        ? task.transfer.formatProgress() + " • " + task.transfer.formatRemaining()
                        : task.transfer.formatBytes(progress.copied()) + " / " + task.transfer.formatBytes(progress.total());
                percentage = transfer.isEmpty() ? -1 : task.transfer.getPercentage();
                cause = task.failure;
                task.updateQueued = false;
            }
            if (task.discarded) return;
            boolean failed = "FAILED".equals(progress.state());
            boolean done = "COMPLETE".equals(progress.state());
            boolean paused = "PAUSED".equals(progress.state());
            String title = failed ? "Import Needs Attention" : paused ? "Import Paused" : done ? "Import Complete"
                    : "CANCELLING".equals(progress.state()) ? "Cancelling Upload" : "Importing Server";
            synchronized (ServerImportCoordinator.this) {
                if (current(task.owner) && task.draft != null) {
                    terminalOwner(task.owner);
                    terminalDrafts.put(task.draft.serverId(), task.draft);
                    if (done || task.discarded) terminalOperations.remove(task.draft.serverId());
                    else {
                        Owner owner = task.owner;
                        TransferTask copy = task.copy;
                        Async<Packing> packing = task.packing;
                        ServerTerminalPlatform.Action resume = !task.running && !task.rejected && !task.deleting
                                ? new ServerTerminalPlatform.Action("Resume Import", screen -> {
                                    try { require(owner); retry(task, owner); }
                                    catch (RuntimeException failure) { problem(key(owner, task.draft), "Import Needs Attention", failure); }
                                }) : null;
                        ServerTerminalPlatform.Action cancel = task.running && !task.cancelling && !task.uploaded
                                && !"EXTRACTING".equals(progress.state()) && copy != null && !copy.settled().isDone()
                                ? new ServerTerminalPlatform.Action("Cancel Upload", screen -> {
                                    try { require(owner); cancelUpload(task, copy); }
                                    catch (RuntimeException failure) { problem(key(owner, task.draft), "Import Needs Attention", failure); }
                                }) : null;
                        if (cancel == null && task.running && !task.cancelling && packing != null) {
                            cancel = new ServerTerminalPlatform.Action("Pause Import", screen -> {
                                try { require(owner); cancelPacking(task, packing); }
                                catch (RuntimeException failure) { problem(key(owner, task.draft), "Import Needs Attention", failure); }
                            });
                        }
                        if (cancel == null && resume != null) cancel = new ServerTerminalPlatform.Action("Review Source", screen -> {
                            try { require(owner); review(screen, owner, task.draft, task); }
                            catch (RuntimeException failure) { problem(key(owner, task.draft), "Import Needs Attention", failure); }
                        });
                        terminalOperations.put(task.draft.serverId(), new ServerTerminalPlatform.Operation(task.identity.id().toString(), title,
                                progress.reason(), transfer, percentage, resume, cancel, true));
                    }
                }
            }
            Notification.Updater update = task.notice.update().message(title)
                    .description((transfer.isEmpty() ? progress.total() > 0 ? new FileTransferProgress(progress.total()).formatBytes(progress.total()) + " Total • " : ""
                            : transfer + " • ") + progress.reason())
                    .type(failed ? Notification.Type.ERROR : done ? Notification.Type.SUCCESS : Notification.Type.INFO)
                    .cause(cause).loading(!failed && !done && !paused).autoSlideOut(done);
            update.progress(!failed && !done && uploading(progress.state()) ? percentage : -1, 100);
            if ((failed || paused) && !task.rejected && !task.deleting) update.action("Resume Import", () -> {
                try { retry(task, owner()); }
                catch (RuntimeException failure) { problem(key(task.owner, task.creation), "Resume From The Original Account", failure); }
            });
            else update.action((Runnable) null);
            update.commit();
        });
    }

    private static void ui(Runnable action) { ScreenManager.getInstance().execute(action); }

    private static boolean uploading(String state) { return "COPYING".equals(state) || "UPLOADING_ARCHIVE".equals(state); }

    private synchronized void release(AutoCloseable lease) {
        if (!leases.remove(lease)) return;
        try { lease.close(); } catch (Exception ignored) {}
    }

    @Override
    public synchronized void close() {
        closed = true;
        for (Task task : tasks.values()) fail(task, new IllegalStateException("Application Closed. Resume From Server Drafts After Signing In"));
        List.copyOf(leases).forEach(this::release);
        selections.clear();
        tasks.clear();
        notices.clear();
        completed.clear();
        manifests.clear();
        List.copyOf(confirming.values()).forEach(Async::cancel);
        confirming.clear();
        terminalDrafts.clear();
        terminalOperations.clear();
        terminalReads.clear();
        terminalResolved.clear();
        terminalCatalog = null;
        terminalOwner = null;
    }

    private final class GuardedFiles implements RemoteFileSystemProvider {
        private final Task task;
        private final Owner owner;
        private final RemoteFileSystemProvider files;

        private GuardedFiles(Task task, RemoteFileSystemProvider files) {
            this.task = task;
            this.owner = task.owner;
            this.files = Objects.requireNonNull(files);
        }

        private void check() {
            require(task);
            require(owner);
            if (task.cancelling) throw new Async.Cancellation();
        }

        private <T> Async<T> effect(Supplier<Async<T>> action) {
            try { check(); return action.get(); }
            catch (RuntimeException failure) { return Async.failed(failure); }
        }

        private TransferTask transfer(Supplier<TransferTask> action) {
            try { check(); return action.get(); }
            catch (RuntimeException failure) { return new TransferTask(Async.failed(failure), () -> {}); }
        }

        private List<TransferSource> guardedSources(List<TransferSource> sources) {
            return sources.stream().map(source -> (TransferSource) new TransferSource() {
                @Override public String name() { return source.name(); }
                @Override public long size() { return source.size(); }
                @Override public Async<Chunk> next() { return effect(source::next).thenApply(chunk -> { check(); return chunk; }); }
                @Override public Async<Void> close() { return source.close(); }
                @Override public Async<Void> abort() { return source.abort(); }
            }).toList();
        }

        @Override public Async<List<FileEntry>> ls(RemotePath path) { return effect(() -> files.ls(path)); }
        @Override public Async<Boolean> exists(RemotePath path) { return effect(() -> files.exists(path)); }
        @Override public Async<String> read(RemotePath path) { return effect(() -> files.read(path)); }
        @Override public Async<Void> write(RemotePath path, String value) { return effect(() -> files.write(path, value)); }
        @Override public Async<Void> createFile(RemotePath path) { return effect(() -> files.createFile(path)); }
        @Override public Async<Void> createDirectory(RemotePath path) { return effect(() -> files.createDirectory(path)); }
        @Override public Async<Void> copy(List<RemotePath> paths, RemotePath target) { return effect(() -> files.copy(paths, target)); }
        @Override public Async<Void> move(List<RemotePath> paths, RemotePath target) { return Async.failed(new UnsupportedOperationException("Import Preserves Source Files")); }
        @Override public Async<Void> delete(List<RemotePath> paths) { return Async.failed(new UnsupportedOperationException("Import Preserves Source Files")); }
        @Override public Async<Void> rename(RemotePath from, RemotePath to) { return Async.failed(new UnsupportedOperationException("Import Preserves Source Files")); }
        @Override public Async<Void> download(List<RemotePath> paths, TransferSink sink) { return effect(() -> files.download(paths, sink)); }
        @Override public TransferTask downloadTask(List<RemotePath> paths, TransferSink sink) {
            return transfer(() -> files.downloadTask(paths, sink));
        }
        @Override public Async<Void> upload(List<TransferSource> sources, RemotePath target) { return upload(sources, target, (copied, total) -> {}); }
        @Override public Async<Void> upload(List<TransferSource> sources, RemotePath target, BiConsumer<Long, Long> progress) {
            return transfer(() -> files.uploadTask(guardedSources(sources), target,
                    (copied, total) -> { check(); progress.accept(copied, total); }, () -> check())).observe();
        }
        @Override public TransferTask uploadTask(List<TransferSource> sources, RemotePath target) {
            return transfer(() -> files.uploadTask(guardedSources(sources), target, () -> check()));
        }
        @Override public TransferTask uploadTask(List<TransferSource> sources, RemotePath target, BiConsumer<Long, Long> progress, Runnable current) {
            return transfer(() -> files.uploadTask(guardedSources(sources), target, (copied, total) -> {
                check();
                current.run();
                if (progress != null) progress.accept(copied, total);
            }, () -> { check(); current.run(); }));
        }
        @Override public String getMetadata(String key) { return files.getMetadata(key); }
        @Override public void invalidateCache(RemotePath path) { check(); files.invalidateCache(path); }
        @Override public FileSpace fileSpace() { check(); return files.fileSpace(); }
        @Override public Map<String, CapabilityDescriptor> capabilities() { check(); return files.capabilities(); }
        @Override public CapabilityDescriptor operationCapability(String operation, List<RemotePath> sources, RemotePath destination) {
            check();
            if (CapabilityIds.MOVE.equals(operation) || CapabilityIds.RENAME.equals(operation) || CapabilityIds.DELETE.equals(operation)) {
                return CapabilityDescriptor.unavailable(operation, "Import Preserves Source Files");
            }
            return files.operationCapability(operation, sources, destination);
        }
        @Override public RemotePath canonicalPath(RemotePath path) { check(); return files.canonicalPath(path); }
    }
}
