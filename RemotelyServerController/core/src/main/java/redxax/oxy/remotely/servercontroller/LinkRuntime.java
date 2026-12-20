package redxax.oxy.remotely.servercontroller;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.servercontroller.PlayerControllerSession.Scope;
import restudio.rebase.collaboration.ControllerCollaborationTransport.Device;
import restudio.rebase.collaboration.ServerCollaborationRuntime.Failure;
import restudio.rebase.controller.jvm.ControllerDeviceAccess;
import restudio.rebase.platform.jvm.JvmHttpClients;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rebase.process.ManagedControllerJournal;
import restudio.rebase.util.HostCredentialStore;
import restudio.rescreen.logging.LogSettings;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Clock;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class LinkRuntime implements LinkService {
    private final MinecraftHost host;
    private final URI origin;
    private final Consumer<String> diagnostics;
    private final Clock clock = Clock.system();
    private final ScheduledExecutorService lifecycle = Executors.newSingleThreadScheduledExecutor(runnable -> Thread.ofPlatform().daemon().name("RemotelyLink").unstarted(runnable));
    private final ExecutorService deviceWorker = Executors.newSingleThreadExecutor(runnable -> Thread.ofPlatform().daemon().name("RemotelyLink Device").unstarted(runnable));
    private final ExecutorService worker = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("RemotelyLink-", 0).factory());
    private final JvmTaskScheduler scheduler = new JvmTaskScheduler();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CompletableFuture<Void> initialized = new CompletableFuture<>();
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();
    private Path root;
    private Path directory;
    private FileChannel lockFile;
    private FileLock lock;
    private ControllerDeviceAccess devices;
    private PluginEnrollment enrollment;
    private PluginEnrollment.Attempt attempt;
    private CompletableFuture<String> pairing;
    private CompletableFuture<?> enrollmentRequest;
    private volatile HostingSession hosting;
    private boolean ownsLog;
    private boolean polling;
    private String previousDiagnostic = "";

    public LinkRuntime(MinecraftHost host, URI api, Consumer<String> diagnostics) {
        this.host = Objects.requireNonNull(host);
        origin = Objects.requireNonNull(api).resolve("/");
        if (!"https".equalsIgnoreCase(api.getScheme()) || api.getHost() == null || api.getRawUserInfo() != null
                || api.getRawQuery() != null || api.getRawFragment() != null) throw new IllegalArgumentException("A Secure ReStudio API Origin Is Required");
        this.diagnostics = Objects.requireNonNull(diagnostics);
    }

    @Override public String name() {
        HostingSession current = hosting;
        return current == null ? host.name() : current.name();
    }

    @Override public CompletableFuture<Void> start() {
        if (!closed.get() && started.compareAndSet(false, true)) post(this::initialize);
        return initialized.copy();
    }

    @Override public PlayerControllerSession openPlayer(UUID player, BooleanSupplier connected, List<Scope> scopes) {
        HostingSession current = hosting;
        if (closed.get() || current == null) throw new SecurityException("Pair RemotelyLink Before Opening Player Access");
        return current.openPlayer(player, connected, scopes);
    }

    @Override public CompletableFuture<String> pair() {
        if (!started.get() || closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("The RemotelyLink Is Stopped"));
        CompletableFuture<String> result = new CompletableFuture<>();
        initialized.whenComplete((ignored, failure) -> {
            if (failure != null || !post(() -> pair(result))) result.completeExceptionally(new IllegalStateException("The RemotelyLink Is Unavailable"));
        });
        return result;
    }

    private void initialize() {
        if (closed.get()) return;
        try {
            Path requested = host.root().toAbsolutePath().normalize();
            root = requested.toRealPath();
            directory = host.stateDirectory().toAbsolutePath().normalize();
            if (directory.startsWith(requested)) directory = root.resolve(requested.relativize(directory));
            if (directory.equals(root) || root.startsWith(directory)) throw new IOException("RemotelyLink State Directory Is Invalid");
            Files.createDirectories(directory);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !directory.equals(directory.toRealPath())) throw new IOException("RemotelyLink Storage Path Changed");
            ManagedControllerJournal.privatePath(directory, true);
            lockFile = FileChannel.open(directory.resolve("controller.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            lock = lockFile.tryLock();
            if (lock == null) throw new IOException("RemotelyLink Storage Is Already In Use");
            if (!ReLog.isInitialized()) {
                ReLog.initializeEmbedded(LogSettings.standard("RemotelyLink", directory.resolve("logs")));
                ownsLog = true;
            }
            String installation = UUID.nameUUIDFromBytes((origin + "\n" + root + "\n" + directory).getBytes(StandardCharsets.UTF_8)).toString();
            String name = metadata(host.name(), 255, "Minecraft Server");
            String loader = metadata(host.loader(), 24, "");
            String version = metadata(host.minecraftVersion(), 128, "");
            HttpClient http = JvmHttpClients.shared(HttpClient.Redirect.NEVER, true, null, Duration.ofSeconds(10));
            HostCredentialStore.install();
            devices = new ControllerDeviceAccess(origin, installation, http, deviceWorker);
            enrollment = new PluginEnrollment(installation, origin, http, name, loader, version);
            devices.initialize(directory).whenComplete((ignored, failure) -> post(() -> {
                if (closed.get()) return;
                if (failure != null) { initializationFailed(failure); return; }
                try { attempt = enrollment.restore(); }
                catch (RuntimeException | LinkageError invalid) { initializationFailed(invalid); return; }
                initialized.complete(null);
                if (attempt != null) pollEnrollment(attempt);
                refresh();
            }));
        } catch (IOException | RuntimeException | LinkageError failure) {
            initializationFailed(failure);
        }
    }

    private static String metadata(String value, int limit, String fallback) {
        String cleaned = Objects.requireNonNullElse(value, "").replaceAll("\\p{Cntrl}", "").strip();
        if (cleaned.isEmpty()) return fallback;
        if (cleaned.length() <= limit) return cleaned;
        int end = Character.isHighSurrogate(cleaned.charAt(limit - 1)) ? limit - 1 : limit;
        return cleaned.substring(0, end);
    }

    private void initializationFailed(Throwable failure) {
        initialized.completeExceptionally(new IllegalStateException("RemotelyLink Storage Could Not Be Initialized", cause(failure)));
        shutdown();
    }

    private void pair(CompletableFuture<String> result) {
        if (closed.get()) { result.completeExceptionally(new IllegalStateException("The RemotelyLink Is Stopped")); return; }
        if (pairing != null) { pairing.whenComplete((code, failure) -> complete(result, code, failure)); return; }
        if (attempt != null && attempt.expiresAt().isAfter(clock.instant())) { result.complete(attempt.code()); return; }
        if (attempt != null) {
            pollEnrollment(attempt);
            result.completeExceptionally(new IllegalStateException("The Previous RemotelyLink Pairing Code Is Still Settling"));
            return;
        }
        pairing = result;
        devices.canPairPlugin().thenCompose(allowed -> {
            if (closed.get()) return CompletableFuture.failedFuture(new IllegalStateException("The RemotelyLink Is Stopped"));
            if (!allowed) return CompletableFuture.failedFuture(new AlreadyEnrolled());
            return enrollment.create();
        }).whenComplete((created, failure) -> post(() -> {
            CompletableFuture<String> waiting = pairing;
            pairing = null;
            if (waiting == null || closed.get()) return;
            if (failure != null) {
                waiting.completeExceptionally(cause(failure) instanceof AlreadyEnrolled enrolled ? enrolled : new IllegalStateException("ReStudio Could Not Create A Pairing Code"));
                return;
            }
            try {
                Instant now = clock.instant();
                if (!created.expiresAt().isAfter(now) || created.expiresAt().isAfter(now.plusSeconds(600))) throw new IllegalStateException("RemotelyLink Pairing Code Lifetime Is Invalid");
                enrollment.save(created);
                attempt = created;
                waiting.complete(created.code());
                pollEnrollment(created);
            } catch (RuntimeException storage) {
                waiting.completeExceptionally(new IllegalStateException("The RemotelyLink Pairing Code Could Not Be Stored"));
            }
        }));
    }

    private static final class AlreadyEnrolled extends IllegalStateException {
        private AlreadyEnrolled() {
            super("This Server Is Already Paired With RemotelyLink. Sign In With The ReStudio Account That Paired It");
        }
    }

    private void pollEnrollment(PluginEnrollment.Attempt expected) {
        if (closed.get() || attempt != expected || polling) return;
        polling = true;
        CompletableFuture<JsonObject> request = enrollment.poll(expected);
        enrollmentRequest = request;
        request.thenCompose(reply -> switch (PluginEnrollment.field(reply, "status")) {
            case "PENDING" -> CompletableFuture.completedFuture(null);
            case "CLAIMED" -> devices.adoptPlugin(reply);
            default -> CompletableFuture.failedFuture(new IllegalStateException("Unexpected RemotelyLink Enrollment Status"));
        }).whenComplete((claimed, failure) -> post(() -> {
            polling = false;
            enrollmentRequest = null;
            if (closed.get() || attempt != expected) return;
            if (claimed != null || cause(failure) instanceof PluginEnrollment.Expired) {
                try { enrollment.clear(); }
                catch (RuntimeException storage) { report("RemotelyLink Could Not Retire Its Pairing Request"); }
                attempt = null;
                if (claimed != null) report("RemotelyLink Paired With ReStudio");
                return;
            }
            if (failure != null) report("RemotelyLink Is Retrying ReStudio Pairing");
            schedule(() -> pollEnrollment(expected), failure == null ? 3 : 8);
        }));
    }

    private void refresh() {
        if (closed.get()) return;
        devices.pluginHosting().whenComplete((device, failure) -> post(() -> reconcile(device, failure)));
    }

    private void reconcile(Device device, Throwable failure) {
        if (closed.get()) return;
        if (failure != null) {
            report("RemotelyLink Is Reconnecting To ReStudio");
            schedule(this::refresh, 5);
            return;
        }
        if (hosting != null && !hosting.device().equals(device)) {
            HostingSession previous = hosting;
            previous.retire().whenComplete((ignored, problem) -> post(() -> {
                if (closed.get()) return;
                if (problem == null && hosting == previous) {
                    hosting = null;
                    if (device == null) report("RemotelyLink Needs A New Pairing Code");
                }
                else report("RemotelyLink Is Recovering Its Previous Hosting Session");
                schedule(this::refresh, problem == null ? 0 : 5);
            }));
            return;
        }
        if (device == null) { schedule(this::refresh, 5); return; }
        try {
            if (hosting == null) hosting = new HostingSession(host, root, directory, device, devices, clock, scheduler, worker, () -> !closed.get(), diagnostics);
            hosting.refresh().whenComplete((active, problem) -> post(() -> {
                if (closed.get()) return;
                Throwable detailCause = cause(problem);
                if (detailCause instanceof Failure detail && "RELAY_UNAVAILABLE".equals(detail.code())) report("RemotelyLink Is Paired. The ReCollab Relay Is Unavailable");
                else if (problem != null) report(detailCause != null && detailCause.getMessage() != null && !detailCause.getMessage().isBlank()
                        ? "RemotelyLink Is Reconnecting To ReStudio: " + detailCause.getMessage()
                        : "RemotelyLink Is Reconnecting To ReStudio");
                else if (active) report("RemotelyLink Is Hosting Through ReStudio");
                else report("RemotelyLink Sharing Is Paused In ReStudio");
                schedule(this::refresh, 5);
            }));
        } catch (IOException | RuntimeException | LinkageError problem) {
            Throwable detailCause = cause(problem);
            report(detailCause != null && detailCause.getMessage() != null && !detailCause.getMessage().isBlank()
                    ? "RemotelyLink Could Not Open The Server Workspace: " + detailCause.getMessage()
                    : "RemotelyLink Could Not Open The Server Workspace");
            schedule(this::refresh, 5);
        }
    }

    private boolean post(Runnable action) {
        try { lifecycle.execute(action); return true; }
        catch (RejectedExecutionException stopped) { return false; }
    }

    private void schedule(Runnable action, long seconds) {
        if (!closed.get()) lifecycle.schedule(action, seconds, TimeUnit.SECONDS);
    }

    private void report(String diagnostic) {
        if (diagnostic.equals(previousDiagnostic)) return;
        previousDiagnostic = diagnostic;
        try { diagnostics.accept(diagnostic); }
        catch (RuntimeException ignored) { }
    }

    private static Throwable cause(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        return failure;
    }

    private static void complete(CompletableFuture<String> target, String value, Throwable failure) {
        if (failure == null) target.complete(value);
        else target.completeExceptionally(failure);
    }

    @Override public CompletableFuture<Void> shutdown() {
        if (closed.compareAndSet(false, true)) {
            IllegalStateException stopping = new IllegalStateException("The RemotelyLink Is Stopped");
            initialized.completeExceptionally(stopping);
            post(() -> {
                if (pairing != null) pairing.completeExceptionally(stopping);
                if (enrollmentRequest != null) enrollmentRequest.cancel(false);
                try {
                    CompletableFuture<Void> retiring = hosting == null ? CompletableFuture.completedFuture(null) : hosting.retire().copy();
                    retiring.orTimeout(30, TimeUnit.SECONDS).whenComplete((ignored, failure) -> post(() -> drain(failure)));
                } catch (RuntimeException | LinkageError failure) {
                    drain(failure);
                }
            });
        }
        return stopped.copy();
    }

    private void drain(Throwable failure) {
        if (devices == null) {
            release(failure);
            return;
        }
        try {
            devices.close();
            devices.drain().copy().orTimeout(5, TimeUnit.SECONDS)
                    .whenComplete((ignored, error) -> post(() -> release(failure == null ? error : failure)));
        } catch (RuntimeException | LinkageError error) {
            release(failure == null ? error : failure);
        }
    }

    private void release(Throwable failure) {
        try (FileChannel channel = lockFile; FileLock held = lock) {
            scheduler.close();
            worker.shutdownNow();
            deviceWorker.shutdownNow();
            if (ownsLog) ReLog.shutdown();
        } catch (IOException | RuntimeException | LinkageError error) {
            if (failure == null) failure = error;
            else failure.addSuppressed(error);
        }
        lifecycle.shutdownNow();
        if (failure == null) stopped.complete(null);
        else {
            report("RemotelyLink Hosting Cleanup Requires Recovery");
            stopped.completeExceptionally(failure);
        }
    }
}
