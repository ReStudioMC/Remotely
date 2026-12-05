package redxax.oxy.remotely.ssh;

import redxax.oxy.remotely.session.TerminalSessionManager.TerminalPartition;
import restudio.rebase.backend.ServerExecutionRequests;
import restudio.rebase.backend.TerminalCapability;
import restudio.rebase.backend.TerminalSession;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.TerminalTransport;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerScope;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.NotificationDetails;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

public final class SshHostConsole implements TerminalTransport {
    public static final String OUTPUT = "controller.server-execution.output";

    private final String name;
    private final BooleanSupplier current;
    private final Function<Consumer<String>, Async<Void>> stream;
    private Async<Void> pending;
    private volatile boolean closed;

    private SshHostConsole(String name, BooleanSupplier current, Function<Consumer<String>, Async<Void>> stream) {
        this.name = name;
        this.current = current;
        this.stream = stream;
    }

    @FunctionalInterface
    public interface Stream {
        Async<Void> open(ServerExecutionRequests.Output request, Consumer<String> output);
    }

    public static boolean supported(ControllerCatalogue catalogue, String scope) {
        return SshHostServers.operation(catalogue, scope) != null && SshHostServers.operation(catalogue, OUTPUT) != null;
    }

    public static TerminalPartition partition(String authority, String target, ControllerBinding binding) {
        ControllerScope scope = binding.scope();
        return TerminalPartition.selected("direct-controller", List.of(authority, target,
                scope.serviceId(), scope.epoch(), scope.workspaceId(), scope.requestNamespace(), binding.profileId(), binding.instanceId(), binding.authorityResourceId()));
    }

    public static TerminalSessionProvider provider(String name, BooleanSupplier current, SshHostServers.Read read, String scope, Stream stream) {
        return size -> {
            if (!current.getAsBoolean()) throw new IllegalStateException("Controller Console Stream Is Unavailable");
            return TerminalSession.of(new SshHostConsole(name, current, output -> read.read(scope, new ServerExecutionRequests.Empty(),
                    ServerExecutionRequests.Empty.class, ServerExecutionRequests.Scope.class).thenCompose(expected -> {
                if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
                return stream.open(new ServerExecutionRequests.Output(expected, "0", 0), output);
            })), size);
        };
    }

    public static Async<Void> readPages(SshHostServers.Read read, TaskScheduler scheduler, BooleanSupplier current,
                                        ServerExecutionRequests.Output initial, Consumer<String> output) {
        return new Pages(read, scheduler, current, initial, output).open();
    }

    private static final class Pages {
        private static final long FOREGROUND_POLL_MS = 250L;
        private static final long HIDDEN_POLL_MS = 60_000L;
        private final SshHostServers.Read read;
        private final TaskScheduler scheduler;
        private final BooleanSupplier current;
        private final ServerExecutionRequests.Scope scope;
        private final Consumer<String> output;
        private long cursor;
        private boolean backlog = true;

        private Pages(SshHostServers.Read read, TaskScheduler scheduler, BooleanSupplier current,
                      ServerExecutionRequests.Output initial, Consumer<String> output) {
            this.read = read;
            this.scheduler = scheduler;
            this.current = current;
            scope = initial.scope();
            cursor = ServerExecutionRequests.number(initial.afterSequence());
            this.output = output;
        }

        private Async<Void> open() { return Async.repeat(this::next, () -> null); }

        private Async<Boolean> next() {
            if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
            var input = new ServerExecutionRequests.Output(scope, Long.toString(cursor), backlog ? 0 : 1000, 131072, 128);
            return read.read(OUTPUT, input, ServerExecutionRequests.Output.class, ServerExecutionRequests.Console.class).thenCompose(page -> {
                if (!current.getAsBoolean()) return Async.failed(new Async.Cancellation());
                accept(page);
                if (!page.events().isEmpty()) return Async.completed(false);
                return Presentation.active()
                        ? waitForNext(FOREGROUND_POLL_MS, false)
                        : waitForNext(HIDDEN_POLL_MS, true);
            });
        }

        private Async<Boolean> waitForNext(long delayMillis, boolean wakeOnPresentation) {
            Async<Boolean> wait = Async.pending();
            TaskScheduler.ScheduledTask task = scheduler.schedule(() -> wait.complete(false), Duration.ofMillis(delayMillis));
            Runnable listener;
            if (wakeOnPresentation) {
                listener = () -> { if (Presentation.active()) wait.complete(false); };
                ScreenManager.getInstance().addPresentationListener(listener);
                if (Presentation.active()) wait.complete(false);
            } else {
                listener = null;
            }
            wait.whenComplete((ignored, failure) -> {
                task.cancel();
                if (listener != null) ScreenManager.getInstance().removePresentationListener(listener);
            });
            return wait;
        }

        private void accept(ServerExecutionRequests.Console page) {
            if (!scope.equals(page.scope())) throw changed();
            StringBuilder visible = new StringBuilder();
            long last = cursor;
            for (ServerExecutionRequests.Event event : page.events()) {
                long sequence = ServerExecutionRequests.number(event.sequence());
                if (!scope.generation().equals(event.generation()) || sequence <= last) throw changed();
                last = sequence;
                visible.append(event.text());
            }
            if (!Long.toString(last).equals(page.resumeAfter()) || page.events().isEmpty() && page.hasMore()) throw changed();
            if (!visible.isEmpty()) output.accept(visible.toString());
            cursor = last;
            backlog = page.hasMore();
        }

        private static IllegalStateException changed() { return new IllegalStateException("The Controller Console Position Changed"); }
    }

    @Override public synchronized void start(Consumer<String> output, Consumer<String> disconnect) {
        if (pending != null || closed) return;
        pending = Async.supply(() -> stream.apply(text -> {
            if (!closed && current.getAsBoolean()) output.accept(text);
        })).thenCompose(request -> request);
        pending.whenComplete((ignored, failure) -> {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            if (!(failure instanceof Async.Cancellation)) {
                disconnect.accept(failure == null ? "Controller Console Disconnected" : NotificationDetails.describe(failure));
            }
        });
    }

    @Override public int read(char[] buffer, int offset, int length) {
        Objects.checkFromIndexSize(offset, length, buffer.length);
        return closed ? -1 : 0;
    }

    @Override public void write(byte[] bytes) throws IOException { throw new IOException("Use Send Command For Controller Server Commands"); }
    @Override public boolean isConnected() { return !closed && current.getAsBoolean(); }
    @Override public TerminalCapability capability() { return TerminalCapability.outputOnly(); }
    @Override public void resize(TerminalSize size) { }
    @Override public int waitFor() { return 0; }
    @Override public boolean ready() { return isConnected(); }
    @Override public boolean pushBased() { return true; }
    @Override public boolean backpressuredOutput() { return true; }
    @Override public String name() { return name; }

    @Override public void close() {
        Async<Void> active;
        synchronized (this) {
            if (closed) return;
            closed = true;
            active = pending;
        }
        if (active != null) active.cancel();
    }
}
