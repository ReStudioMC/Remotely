package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.transport.AgentTransport.Login;
import restudio.rebase.backend.TerminalSession;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.TerminalTransport;
import restudio.rebase.ui.widgets.TerminalWidget;

import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class AgentLoginTerminal implements TerminalTransport {
    private final Login login;
    private final BooleanSupplier current;
    private AutoCloseable listener;
    private volatile boolean closed;
    private volatile Consumer<String> disconnected = ignored -> {};

    private AgentLoginTerminal(Login login, BooleanSupplier current) {
        this.login = login;
        this.current = current;
    }

    static TerminalWidget create(Login login, BooleanSupplier current) {
        TerminalSession session = new TerminalSession("agent-login:" + login.id(), new AgentLoginTerminal(login, current), new TerminalSize(80, 24));
        TerminalWidget terminal = TerminalWidget.createRetained(0, 0, 320, 280, session);
        terminal.setSendExitOnShutdown(false);
        terminal.start();
        return terminal;
    }

    @Override public int read(char[] buffer, int offset, int length) { return isConnected() ? 0 : -1; }
    @Override public boolean pushBased() { return true; }
    @Override public boolean ready() { return isConnected(); }
    @Override public String name() { return "Agent Login"; }
    @Override public boolean isConnected() { return !closed && current.getAsBoolean() && !login.completion().isDone(); }

    @Override
    public void start(Consumer<String> output, Consumer<String> disconnect) {
        if (!isConnected()) { disconnect.accept("Agent Login Is Unavailable"); return; }
        AutoCloseable next = login.listen(text -> { if (isConnected()) output.accept(text); });
        synchronized (this) {
            if (closed) { close(next); return; }
            close(listener);
            listener = next;
            disconnected = disconnect;
        }
        login.completion().whenComplete((code, failure) -> {
            if (!closed) disconnected.accept(failure == null ? "Agent Login Finished" : "Agent Login Failed");
        });
    }

    @Override
    public void write(byte[] bytes) {
        if (!isConnected()) throw new IllegalStateException("Agent Login Is Unavailable");
        login.write(new String(bytes, StandardCharsets.UTF_8)).whenComplete((ignored, failure) -> {
            if (failure != null && !closed) disconnected.accept("Agent Login Input Was Rejected");
        });
    }

    @Override
    public void resize(TerminalSize size) {
        if (!isConnected()) return;
        login.resize(size.columns(), size.rows()).whenComplete((ignored, failure) -> {
            if (failure != null && !closed) disconnected.accept("Agent Login Resize Was Rejected");
        });
    }

    @Override
    public int waitFor() {
        if (!login.completion().isDone()) throw new IllegalStateException("Agent Login Completion Is Asynchronous");
        return login.completion().getNow(-1);
    }

    @Override
    public void close() {
        AutoCloseable previous;
        synchronized (this) {
            closed = true;
            previous = listener;
            listener = null;
        }
        close(previous);
    }

    private static void close(AutoCloseable value) {
        if (value == null) return;
        try { value.close(); } catch (Exception ignored) { }
    }
}
