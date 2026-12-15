package redxax.oxy.remotely.servercontroller;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class ServerController implements AutoCloseable {
    private final MinecraftHost host;
    private final String filename;
    private final CompletableFuture<LinkSettings> configured = new CompletableFuture<>();
    private CompletableFuture<?> pending = configured;
    private final Consumer<String> diagnostics;
    private final CompletableFuture<LinkService> ready = new CompletableFuture<>();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final AtomicBoolean started = new AtomicBoolean();
    private final Thread worker = Thread.ofVirtual().name("RemotelyLink Bootstrap").unstarted(this::run);
    private volatile LinkService active;

    public ServerController(MinecraftHost host, String filename, Consumer<String> diagnostics) {
        this.host = Objects.requireNonNull(host);
        this.filename = filename;
        this.diagnostics = Objects.requireNonNull(diagnostics);
    }

    public void start() {
        if (!closed() && started.compareAndSet(false, true)) worker.start();
    }

    public String name() {
        LinkService service = active;
        return service == null ? host.name() : service.name();
    }

    public String minecraftVersion() { return host.minecraftVersion(); }
    public String loader() { return host.loader(); }
    public URI origin() { return configured.resultNow().origin(); }
    public Path stateDirectory() { return host.stateDirectory(); }

    public void whenConfigured(Runnable action) {
        configured.thenRunAsync(action, host::execute);
    }

    public synchronized void settings(String[] parts, Consumer<String> output) {
        pending = pending.handleAsync((ignored, failure) -> {
            if (closed()) return null;
            try {
                LinkSettings startup = configured.isCompletedExceptionally() ? null : configured.resultNow();
                output.accept(LinkSettings.command(stateDirectory(), filename, parts, startup));
            } catch (IOException | RuntimeException error) {
                output.accept("Could Not Read Or Save config.properties (" + error.getMessage() + ")");
            }
            return null;
        });
    }

    public CompletableFuture<String> pair() {
        if (!started.get() || closed()) return CompletableFuture.failedFuture(new IllegalStateException("RemotelyLink Is Stopped"));
        return ready.thenCompose(LinkService::pair);
    }

    public PlayerControllerSession openPlayer(UUID player, BooleanSupplier connected, List<PlayerControllerSession.Scope> scopes) {
        LinkService service = active;
        if (closed() || service == null) throw new IllegalStateException("RemotelyLink Is Unavailable");
        return service.openPlayer(player, connected, scopes);
    }

    private void run() {
        try {
            if (closed()) return;
            diagnostics.accept("Use remotely pair Or remotely settings In The Minecraft Server Terminal");
            LinkSettings settings = LinkSettings.load(stateDirectory(), filename);
            if (!configured.complete(settings) || closed()) return;
            LinkUpdates updates = new LinkUpdates(stateDirectory(), origin(), diagnostics);
            for (var candidate : updates.candidates(settings.autoUpdate())) {
                if (closed() || activate(updates, candidate)) return;
            }
        } catch (Exception | LinkageError error) {
            configured.completeExceptionally(error);
            if (!closed()) report("RemotelyLink Could Not Start", error);
        } finally {
            ready.completeExceptionally(new IllegalStateException("RemotelyLink Is Unavailable"));
        }
    }

    private boolean activate(LinkUpdates updates, LinkUpdates.Candidate candidate) throws Exception {
        ClassLoader previous = worker.getContextClassLoader();
        try (RuntimeLoader loader = new RuntimeLoader(candidate.path())) {
            worker.setContextClassLoader(loader);
            LinkService service;
            try {
                service = loader.create(host, origin(), diagnostics);
                service.start().get(30, TimeUnit.SECONDS);
            } catch (Exception | LinkageError failure) {
                if (!closed()) report("RemotelyLink Could Not Start Runtime " + candidate.version(), failure);
                return false;
            }
            if (closed()) return true;
            active = service;
            ready.complete(service);
            try {
                updates.accepted(candidate);
            } catch (IOException | RuntimeException error) {
                if (!closed()) report("RemotelyLink Could Not Save The Active Runtime", error);
            }
            diagnostics.accept("RemotelyLink Runtime " + candidate.version() + " Started (" + candidate.sha256().substring(0, 12) + ")");
            stopped.await();
            return true;
        } finally {
            active = null;
            worker.setContextClassLoader(previous);
        }
    }

    private void report(String message, Throwable failure) {
        while ((failure instanceof ExecutionException || failure instanceof InvocationTargetException) && failure.getCause() != null) {
            failure = failure.getCause();
        }
        diagnostics.accept(message + " (" + failure + ")");
    }

    private boolean closed() { return stopped.getCount() == 0; }

    @Override public void close() {
        if (closed()) return;
        stopped.countDown();
        configured.completeExceptionally(new IllegalStateException("RemotelyLink Is Stopped"));
        ready.completeExceptionally(new IllegalStateException("RemotelyLink Is Stopped"));
        if (active == null) worker.interrupt();
    }
}
