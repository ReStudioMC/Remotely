package redxax.oxy.remotely.servercontroller;

import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ServerConnectionInfo;
import restudio.rebase.backend.ServerExecutionRequests;
import restudio.rebase.backend.impl.ControllerOwnerFiles;
import restudio.rebase.backend.impl.LocalHostFileSystem;
import restudio.rebase.health.ServerHealth;
import restudio.rebase.instance.InstanceProfile;
import restudio.rebase.instance.JvmInstancePaths;
import restudio.rebase.localcontrol.RootedServerFiles;
import restudio.rebase.localcontrol.ServerExecutionFeature;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.process.ManagedControllerFeature;
import restudio.rebase.process.ManagedProcessController.ResourceSample;
import restudio.rebase.process.ManagedProcessMetrics;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.function.BooleanSupplier;

final class PluginMetrics implements ManagedControllerFeature {
    private static final long DISK_INTERVAL = Duration.ofSeconds(60).toNanos();
    private static final long DISK_BUDGET = Duration.ofSeconds(2).toNanos();
    private static final int MAX_DISK_ENTRIES = 250_000;
    private final Path root;
    private final ServerFiles visibility;
    private final Context context;
    private final MinecraftHost host;
    private final InstanceProfile profile;
    private final RootedServerFiles appearance;
    private final List<Route<?, ?>> routes;
    private final String serverId;
    private final Executor worker;
    private final ScheduledExecutorService timers;
    private final BooleanSupplier active;
    private final ProcessHandle process = ProcessHandle.current();
    private final long processStart = process.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
    private volatile long diskBytes = -1;
    private volatile ProcessSample processSample = new ProcessSample(-1, -1);
    private volatile boolean closed;
    private boolean diskPending;
    private long diskAt = System.nanoTime();
    private ScheduledFuture<?> sampling;
    private ResourceSample previous;

    private record ProcessSample(long memory, double cpu) { }

    PluginMetrics(Context context, MinecraftHost host, MinecraftExecution minecraft, ServerFiles visibility,
                  LocalHostFileSystem.ControllerOwner nativeFiles, ScheduledExecutorService timers, Executor worker) throws IOException {
        this.context = context;
        this.host = host;
        this.visibility = visibility;
        active = context.current();
        root = context.root();
        profile = InstanceProfile.from(context.workspace().binding(), context.profile(), root.toString(), JvmInstancePaths.INSTANCE);
        appearance = visibility.supportsAdmission() ? new RootedServerFiles(new ControllerOwnerFiles(nativeFiles, root,
                context.workspace().binding().toString(), context.authority(), this::requireCurrent), root, context.workspace().scope().requestNamespace()) : null;
        serverId = context.workspace().binding().authorityResourceId();
        this.worker = worker;
        this.timers = timers;
        routes = ServerExecutionFeature.hostedObservations(this::resources,
                () -> health(JvmAsyncBridge.toFuture(minecraft.worldsReady()).get(5, TimeUnit.SECONDS)),
                this::appearance, this::information);
    }

    @Override public String id() { return ServerExecutionFeature.ID; }
    @Override public List<Route<?, ?>> routes() { return routes; }
    @Override public synchronized void start() {
        requireCurrent();
        if (sampling == null) sampling = timers.scheduleWithFixedDelay(this::sampleProcess, 0, 1, TimeUnit.SECONDS);
        refreshDisk();
    }
    @Override public void drain(Instant deadline) { close(); }

    ServerExecutionRequests.Appearance appearance() throws IOException {
        requireCurrent();
        if (appearance == null) return new ServerExecutionRequests.Appearance(profile.binding().revision(), profile.getServerSoftwareType(),
                profile.getModLoader().name(), "", profile.getVersionId());
        visibility.requireResourceRoot(root);
        return appearance.ownerAppearance(profile, context.authority());
    }

    ServerExecutionRequests.Appearance sharedAppearance() throws IOException {
        var value = appearance();
        return new ServerExecutionRequests.Appearance(value.revision(), value.software(), value.loader(), value.icon(), value.version(), profile.getName());
    }

    ServerExecutionRequests.Resources resources() {
        requireCurrent();
        refreshDisk();
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        ProcessSample current = processSample;
        long disk = diskBytes;
        boolean resident = current.memory() >= 0;
        String detail = resident ? "" : "Process Resident Memory Is Unavailable. Showing JVM Heap Usage";
        var capabilities = List.of(metric("resources.memory", resident, detail), metric("resources.cpu", current.cpu() >= 0, "Process CPU Sampling Is Unavailable"),
                metric("resources.disk", disk >= 0, "Server Directory Size Is Unavailable"), CapabilityDescriptor.supported("resources.heap"),
                CapabilityDescriptor.unavailable("resources.network", "Per-Process Network Usage Is Unavailable"));
        return new ServerExecutionRequests.Resources(Long.toString(resident ? current.memory() : heap.getUsed()), Math.max(0, current.cpu()),
                Long.toString(Math.max(0, heap.getMax())), Long.toString(ManagementFactory.getRuntimeMXBean().getUptime()),
                Long.toString(Math.max(0, disk)), "0", "0", capabilities, resident, detail);
    }

    ServerHealth health(boolean worldsReady) {
        requireCurrent();
        return new ServerHealth(serverId, ServerHealth.MINECRAFT_JAVA, ServerHealth.LaunchAvailability.AVAILABLE,
                List.of(new ServerHealth.LaunchCheck("minecraft:worlds", "Minecraft Worlds", worldsReady ? ServerHealth.CheckState.VERIFIED : ServerHealth.CheckState.FAILED)), worldsReady);
    }

    private ServerConnectionInfo information() {
        requireCurrent();
        MinecraftHost.Connection value = host.connection();
        return new ServerConnectionInfo(value.hostIp(), Integer.toString(value.port()));
    }

    private synchronized void refreshDisk() {
        if (closed || !active.getAsBoolean()) return;
        long now = System.nanoTime();
        if (!diskPending && now - diskAt >= 0) {
            diskPending = true;
            diskAt = now + DISK_INTERVAL;
            try { worker.execute(this::sampleDisk); }
            catch (RuntimeException stopped) { diskPending = false; }
        }
    }

    private void sampleProcess() {
        if (closed || !active.getAsBoolean()) return;
        try {
            ResourceSample next = ManagedProcessMetrics.sampleWithOptionalMemory("plugin", 0, process, processStart, 0);
            processSample = new ProcessSample(next.memoryBytes(), next.cpuPercentSince(previous));
            previous = next;
        } catch (IOException | RuntimeException unavailable) {
            previous = null;
            processSample = new ProcessSample(-1, -1);
        }
    }

    private void sampleDisk() {
        try {
            if (closed || !active.getAsBoolean()) return;
            long deadline = System.nanoTime() + DISK_BUDGET;
            class DirectorySize extends SimpleFileVisitor<Path> {
                private long bytes;
                private int entries;

                private FileVisitResult count() throws IOException {
                    if (closed || !active.getAsBoolean() || ++entries > MAX_DISK_ENTRIES || System.nanoTime() - deadline >= 0) {
                        throw new IOException("Server Directory Size Scan Reached Its Limit");
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                    return visibility.resourcePathVisible(root, directory) ? count() : FileVisitResult.SKIP_SUBTREE;
                }
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    count();
                    if (attributes.isRegularFile() && visibility.resourcePathVisible(root, file)) bytes = Math.addExact(bytes, attributes.size());
                    return FileVisitResult.CONTINUE;
                }
                @Override public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                    if (failure instanceof NoSuchFileException && !root.equals(file)) return count();
                    throw failure;
                }
            }
            DirectorySize size = new DirectorySize();
            Files.walkFileTree(root, size);
            if (!closed && active.getAsBoolean()) diskBytes = size.bytes;
        } catch (IOException | RuntimeException unavailable) {
            diskBytes = -1;
        } finally {
            synchronized (this) { diskPending = false; }
        }
    }

    private static CapabilityDescriptor metric(String id, boolean supported, String reason) {
        return supported ? CapabilityDescriptor.supported(id) : CapabilityDescriptor.unavailable(id, reason);
    }

    private void requireCurrent() {
        if (closed || !active.getAsBoolean()) throw new SecurityException("RemotelyLink Hosting Has Ended");
    }

    @Override public synchronized void close() {
        closed = true;
        if (sampling != null) sampling.cancel(false);
    }
}
