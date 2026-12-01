package redxax.oxy.remotely.web.platform;

import restudio.rebase.backend.TerminalCapability;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.TerminalTransport;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.NotificationDetails;

import java.io.IOException;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

final class BrowserDirectConsole implements TerminalTransport {
    private final String name;
    private final BooleanSupplier current;
    private final Function<Consumer<String>, Async<Void>> stream;
    private Async<Void> pending;
    private boolean closed;

    BrowserDirectConsole(String name, BooleanSupplier current, Function<Consumer<String>, Async<Void>> stream) {
        this.name = name;
        this.current = current;
        this.stream = stream;
    }

    @Override public void start(Consumer<String> output, Consumer<String> disconnect) {
        if (pending != null || closed) return;
        pending = Async.supply(() -> stream.apply(text -> {
            if (!closed && current.getAsBoolean()) output.accept(text);
        })).thenCompose(request -> request);
        pending.whenComplete((ignored, failure) -> {
            if (closed) return;
            closed = true;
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
        if (closed) return;
        closed = true;
        if (pending != null) pending.cancel();
    }
}
