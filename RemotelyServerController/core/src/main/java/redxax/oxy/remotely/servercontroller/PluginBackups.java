package redxax.oxy.remotely.servercontroller;

import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.RootedFileSystem;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.backend.feature.BackupFeature;
import restudio.rebase.backup.BackupAccess;
import restudio.rebase.backup.BackupArchiveAccess;
import restudio.rebase.backup.BackupArchiveTransactions;
import restudio.rebase.backup.BackupInfo;
import restudio.rebase.backup.BackupPaths;
import restudio.rebase.backup.BackupTarget;
import restudio.rebase.backup.BackupTransferModels;
import restudio.rebase.backup.ControllerBackupModels;
import restudio.rebase.backup.ControllerBackupTransfers;
import restudio.rebase.backup.PrivateBackupArchiveAccess;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.instance.InstanceProfile;
import restudio.rebase.instance.InstanceState;
import restudio.rebase.instance.JvmInstancePaths;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.localcontrol.ControllerBackupAccess;
import restudio.rebase.process.ControllerAccountPlatform;
import restudio.rebase.process.ControllerBinaryFiles;
import restudio.rebase.process.ControllerFileSource;
import restudio.rebase.process.ControllerFileSystem;
import restudio.rebase.process.ControllerStorage;
import restudio.rebase.process.ManagedControllerAuthority;
import restudio.rebase.process.ManagedControllerEffects;
import restudio.rebase.process.ManagedControllerJobs;
import restudio.rebase.process.ManagedControllerJournal;
import restudio.rebase.process.ManagedControllerWorkspaces;
import restudio.rebase.process.ManagedServerBackups;
import restudio.rebase.resource.ResourceUpdateEnvironment;
import restudio.rebase.util.DurableFiles;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

final class PluginBackups extends PluginFeature {
    static final String RESTORE_UNAVAILABLE = "Restoring Backups Requires Access To The Server While Minecraft Is Stopped";
    private static final Set<String> EXCLUDED_FILES = Set.of("session.lock", "level.dat_new", "forwarding.secret");
    private static final Set<String> ROUTES = Set.of("snapshot", "create", "delete", "extend", "policy", "cleanup", "export", "export-result",
            "export-ready", BackupTransferModels.RANGE_ROUTE, "export-read-batch", "export-control");
    private final ControllerBackupTransfers transfers;
    private final List<Route<?, ?>> routes;

    PluginBackups(Context context, Path storage, ManagedControllerWorkspaces workspaces, MinecraftHost host, ServerFiles files, RootedFileSystem nativeFiles,
                  ControllerBackupTransfers transfers, ScheduledExecutorService scheduler, Executor worker, Consumer<String> diagnostics) throws Exception {
        this(atStorage(context, storage), workspaces, host, files, nativeFiles, transfers, scheduler, worker, diagnostics);
    }

    private PluginBackups(Context context, ManagedControllerWorkspaces workspaces, MinecraftHost host, ServerFiles files, RootedFileSystem nativeFiles,
                          ControllerBackupTransfers transfers, ScheduledExecutorService scheduler, Executor worker, Consumer<String> diagnostics) throws Exception {
        super(new ManagedServerBackups.Factory(new Ports(context, host, files, nativeFiles, transfers, diagnostics), workspaces, scheduler, worker).create(context));
        this.transfers = transfers;
        routes = select(ROUTES).stream().<Route<?, ?>>map(PluginBackups::guard).toList();
    }

    @Override public List<Route<?, ?>> routes() { return routes; }

    static List<String> options(Context context) { return BackupPaths.getServerOptions(target(context)); }

    BackupFeature provider(ManagedControllerAuthority authority, ManagedControllerJobs.Context job) {
        return ((ManagedServerBackups) feature).provider(authority, job);
    }

    ResourceUpdateEnvironment.Backups contentBackups(ManagedControllerAuthority authority, ManagedControllerJobs.Context job, ManagedControllerEffects.Permit mutation) {
        return ((ManagedServerBackups) feature).content(authority, job, mutation);
    }

    boolean recoverContent(ManagedControllerAuthority authority, ManagedControllerJobs.Context job, ManagedControllerEffects.Permit mutation) throws IOException {
        return ((ManagedServerBackups) feature).recoverContent(authority, job, mutation);
    }

    private static Context atStorage(Context context, Path storage) {
        return new Context(context.workspace(), context.featureId(), context.featureRevision(), context.root(), storage,
                context.profile(), context.recovered(), context.current(), context.effects(), context.mutations(), context.authority(), context.events(), context.jobs(), context.origin());
    }

    ControllerBackupTransfers.Transfer export(ControllerOperation operation, ManagedControllerAuthority authority) throws IOException {
        return transfers.find(operation, authority);
    }

    private static <Q, R> Route<Q, R> guard(Route<Q, R> route) {
        if (!route.path().equals("create")) return route;
        return new RouteGuard<>(route) {
            @Override public R handle(ControllerCall<Q> call, ManagedControllerAuthority authority) throws Exception {
                var input = (ControllerBackupModels.Create) call.input();
                if (!input.location().isBlank()) throw new IOException("Use The Server Backup Storage");
                return route.handle(call, authority);
            }
        };
    }

    private static Target target(Context context) {
        return new Target(InstanceProfile.from(context.workspace().binding(), context.profile(), context.root().toString(), JvmInstancePaths.INSTANCE));
    }

    private record Target(InstanceProfile profile) implements BackupTarget {
        @Override public String getInstanceId() { return profile.getInstanceId(); }
        @Override public String getName() { return profile.getName(); }
        @Override public String getPath() { return profile.getPath(); }
        @Override public InstanceState getState() { return InstanceState.RUNNING; }
        @Override public boolean isTemporary() { return false; }
        @Override public boolean isServer() { return true; }
        @Override public boolean isProxyServer() { return profile.isProxyServer(); }
        @Override public boolean supportsPlugins() { return profile.supportsPlugins(); }
        @Override public boolean supportsMods() { return profile.supportsMods(); }
        @Override public ModLoader getModLoader() { return profile.getModLoader(); }
        @Override public boolean isAutoBackupEnabled() { return profile.isAutoBackupEnabled(); }
        @Override public boolean isAutoBackupWhileRunningEnabled() { return profile.isAutoBackupWhileRunningEnabled(); }
        @Override public int getAutoBackupIntervalMinutes() { return profile.getAutoBackupIntervalMinutes(); }
        @Override public int getAutoBackupRetentionDays() { return profile.getAutoBackupRetentionDays(); }
        @Override public boolean remote() { return false; }
        @Override public boolean managedBackups() { return false; }
        @Override public ServerBackend getBackend() { return null; }
    }

    private static final class Ports implements ManagedServerBackups.Ports {
        private final ServerFiles files;
        private final MinecraftHost host;
        private final RootedFileSystem nativeFiles;
        private final Path root;
        private final Path stage;
        private final Target target;
        private final PrivateBackupArchiveAccess archives;
        private final ControllerBackupTransfers transfers;
        private final Consumer<String> diagnostics;

        private Ports(Context context, MinecraftHost host, ServerFiles files, RootedFileSystem nativeFiles,
                      ControllerBackupTransfers transfers, Consumer<String> diagnostics) throws IOException {
            root = host.root().toAbsolutePath().normalize();
            requireRoot(context, files, root);
            Path state = context.stateDirectory().toAbsolutePath().normalize();
            this.files = files;
            this.host = host;
            this.nativeFiles = nativeFiles;
            this.transfers = transfers;
            this.diagnostics = diagnostics;
            target = PluginBackups.target(context);
            stage = privateDirectory(state, "capture");
            archives = new PrivateBackupArchiveAccess(privateDirectory(state, "archives"));
        }

        @Override public BackupTarget target(Context context) { return target; }
        @Override public void changed(Context context) throws IOException { context.requireCurrent(); }
        @Override public ControllerBackupTransfers transfers(Context context) { return transfers; }
        @Override public void log(Context context, String message) { diagnostics.accept(message); }

        @Override public BackupAccess access(Context context, ManagedControllerAuthority authority) throws IOException {
            return access(context, authority, null);
        }

        @Override public BackupAccess access(Context context, ManagedControllerAuthority authority, ManagedControllerJobs.Context job) throws IOException {
            ControllerBackupAccess.Check current = () -> {
                context.requireCurrent();
                authority.check();
                if (job != null) job.requireCurrent();
            };
            current.check();
            return new ControllerBackupAccess(source(context, job), root, stage, current, job, (selected, live) -> {
                if (live) flushWorlds(selected, current);
                return source(context, job);
            });
        }

        private CaptureFiles source(Context context, ManagedControllerJobs.Context job) throws IOException {
            requireRoot(context, files, root);
            ControllerStorage storage = new ControllerStorage(nativeFiles, RemotePath.of(root.toString()), context.authority());
            if (job != null) storage = storage.withDeadline(job.deadlineMillis());
            return new CaptureFiles(files, root, ControllerFileSystem.forBackupRestore(storage, stage));
        }

        private void flushWorlds(List<Path> selected, ControllerBackupAccess.Check current) throws IOException {
            CompletableFuture<Void> saved = new CompletableFuture<>();
            try {
                host.execute(() -> {
                    if (saved.isDone()) return;
                    try {
                        current.check();
                        boolean includesWorld = host.worlds().stream().map(world -> root.resolve(world.name()).normalize())
                                .filter(world -> world.startsWith(root) && !world.equals(root))
                                .anyMatch(world -> selected.stream().map(path -> root.resolve(path).normalize())
                                        .anyMatch(path -> path.startsWith(world) || world.startsWith(path)));
                        if (includesWorld && !host.command("minecraft:save-all flush")) throw new IOException("Minecraft Could Not Flush Its Worlds");
                        saved.complete(null);
                    } catch (IOException | RuntimeException failure) { saved.completeExceptionally(failure); }
                });
                saved.get(15, TimeUnit.SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new IOException("Minecraft World Flush Was Interrupted", stopped);
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof IOException cause) throw cause;
                throw new IOException("Minecraft World Flush Failed", failed.getCause());
            } catch (TimeoutException failed) {
                throw new IOException("Minecraft World Flush Timed Out", failed);
            } finally { saved.cancel(false); }
        }

        @Override public BackupAccess access(Context context, ManagedControllerAuthority authority, ManagedControllerJobs.Context job,
                                             ManagedControllerEffects.Permit mutation) throws IOException {
            throw restoreUnavailable();
        }

        @Override public BackupArchiveAccess archives(Context context, ManagedControllerAuthority authority) throws IOException {
            return archives(context, authority, null);
        }

        @Override public BackupArchiveAccess archives(Context context, ManagedControllerAuthority authority, ManagedControllerJobs.Context job) throws IOException {
            return archives(context, authority, job, null);
        }

        @Override public BackupArchiveAccess archives(Context context, ManagedControllerAuthority authority, ManagedControllerJobs.Context job,
                                                      ManagedControllerEffects.Permit mutation) throws IOException {
            var access = new Archives(archives, root, files, () -> {
                context.requireCurrent();
                authority.check();
                if (job != null) job.requireCurrent();
                if (mutation != null) mutation.requireCurrent();
            }, 0);
            access.requireCurrent();
            return access;
        }

        private Path privateDirectory(Path storage, String name) throws IOException {
            Path path = storage.resolve(name);
            if (storage.startsWith(root)) {
                if (files.resourcePathVisible(root, path)) throw new IOException("Backup Storage Is Visible From The Server");
                ControllerAccountPlatform.createPrivateStateDirectory(storage, path);
            } else {
                DurableFiles.directories(path, directory -> ManagedControllerJournal.privatePath(directory, true));
                ManagedControllerJournal.privatePath(path, true);
            }
            return path;
        }
    }

    private record CaptureFiles(ServerFiles policy, Path root, ControllerFileSystem source) implements ControllerBinaryFiles {
        private boolean visible(String relative) {
            Path path = root.resolve(relative).normalize();
            if (!policy.resourcePathVisible(root, path)) return false;
            if (path.equals(root)) return true;
            String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
            return !root.relativize(path).getName(0).toString().equalsIgnoreCase("logs")
                    && !EXCLUDED_FILES.contains(name)
                    && !name.endsWith(".log") && !name.endsWith(".tmp") && !name.endsWith(".part");
        }

        private void requireVisible(String path) throws IOException {
            if (!visible(path)) throw new IOException("This Server Path Is Private");
        }

        @Override public Metadata stat(String relative) throws IOException {
            if (!visible(relative)) return new Metadata(false, false, false, 0, 0, Execution.NOT_APPLICABLE, "");
            return source.stat(relative);
        }

        @Override public List<String> children(String relative) throws IOException {
            requireVisible(relative);
            return source.backupChildren(relative, child -> visible(relative.isEmpty() ? child : relative + "/" + child));
        }

        @Override public void verify(String relative, Metadata expected) throws IOException {
            requireVisible(relative);
            if (!expected.directory()) source.verify(relative, expected);
            else if (!source.stat(relative).revision().equals(expected.revision())) throw new IOException("Backup Directory Changed: " + relative);
        }
        @Override public byte[] read(String relative, Metadata expected, int maximum) throws IOException { requireVisible(relative); return source.read(relative, expected, maximum); }
        @Override public InputStream open(String relative, Metadata expected, long maximum) throws IOException { requireVisible(relative); return source.open(relative, expected, maximum); }
        @Override public Snapshot snapshot() throws IOException { return source.snapshot(); }
        @Override public void expect(Snapshot original) throws IOException { source.expect(original); }
        @Override public FileSystemProvider files() { throw new UnsupportedOperationException("Backup Capture Uses Guarded Files"); }
        @Override public ControllerBinaryFiles withAuthority(ManagedControllerAuthority authority) throws IOException {
            return new CaptureFiles(policy, root, source.withAuthority(authority));
        }
        @Override public ControllerBinaryFiles withMutation(ManagedControllerEffects.Permit permit) throws IOException { throw restoreUnavailable(); }
        @Override public Metadata directory(String relative, Metadata expected) throws IOException { throw restoreUnavailable(); }
        @Override public void delete(String relative, Metadata expected) throws IOException { throw restoreUnavailable(); }
        @Override public Metadata replace(String relative, Metadata expected, ControllerFileSource source) throws IOException { throw restoreUnavailable(); }
        @Override public Metadata writeScript(String relative, Metadata expected, ControllerFileSource source, ScriptMode mode) throws IOException { throw restoreUnavailable(); }
    }

    private record Archives(PrivateBackupArchiveAccess base, Path root, ServerFiles files, BackupAccess.Check current, long deadline) implements BackupArchiveTransactions {
        private void requireCurrent() throws IOException {
            current.run();
            if (deadline > 0 && System.currentTimeMillis() >= deadline) throw new IOException("Backup Job Deadline Ended");
        }

        @Override public BackupArchiveAccess withDeadline(long until) throws IOException {
            if (until <= System.currentTimeMillis()) throw new IOException("Backup Job Deadline Ended");
            var bounded = new Archives(base, root, files, current, deadline == 0 ? until : Math.min(deadline, until));
            bounded.requireCurrent();
            return bounded;
        }

        @Override public void requireStaging(Path instanceRoot, Path directory) throws IOException {
            if (!instanceRoot.equals(root)) throw new IOException("Backup Target Changed");
            if (!directory.startsWith(root)) return;
            files.requireResourceRoot(root);
            if (files.resourcePathVisible(root, directory)) throw new IOException("Backup Storage Is Visible From The Server");
            base.requireDirectory(directory);
        }

        @Override public InputStream open(BackupInfo archive) throws IOException { requireCurrent(); return base.open(archive); }
        @Override public PreparedSource snapshot(BackupInfo archive) throws IOException { requireCurrent(); return base.snapshot(archive); }
        @Override public void delete(BackupInfo archive) throws IOException { requireCurrent(); base.delete(archive); }
        @Override public BackupInfo publish(BackupInfo archive, String destination) throws IOException { requireCurrent(); return base.publish(archive, destination); }
        @Override public BackupInfo recoverPublication(String backupId) throws IOException { requireCurrent(); return null; }
        @Override public boolean unpublished(String backupId) throws IOException { requireCurrent(); return true; }
        @Override public void catalogued(BackupInfo archive) { }
        @Override public void catalogRemoved(BackupInfo archive) throws IOException { requireCurrent(); base.deleted(archive); }
    }

    private static IOException restoreUnavailable() { return new IOException(RESTORE_UNAVAILABLE); }
}
