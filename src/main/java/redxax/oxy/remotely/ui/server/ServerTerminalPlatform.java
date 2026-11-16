package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.session.TerminalSessionManager.ViewLease;
import restudio.rebase.backend.TerminalSession;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.backend.TerminalSize;
import restudio.rebase.backend.TerminalTransport;
import restudio.rebase.backend.TerminalCapability;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.ui.core.Screen;

import java.io.IOException;
import java.util.function.Consumer;

public interface ServerTerminalPlatform {
    static TerminalSessionProvider guard(TerminalSessionProvider provider, ViewLease lease) {
        if (provider == null) throw new UnsupportedOperationException("Terminal Attach Is Unavailable");
        return new TerminalSessionProvider() {
            @Override public TerminalSession open(TerminalSize size) throws Exception { return open(size, false); }
            @Override public TerminalSession open(TerminalSize size, boolean serverProcess) throws Exception {
                if (!lease.current()) throw new SecurityException("Terminal View Is No Longer Current");
                TerminalSession opened = provider.open(size, serverProcess);
                if (opened == null) throw new IllegalStateException("Terminal Session Is Unavailable");
                if (!lease.current()) {
                    opened.close();
                    throw new SecurityException("Terminal View Is No Longer Current");
                }
                return new TerminalSession(opened.id(), new ViewTransport(opened, lease), opened.size());
            }
        };
    }

    final class ViewTransport implements TerminalTransport {
        private final TerminalSession session;
        private final TerminalTransport transport;
        private final ViewLease lease;
        private final long generation;
        private volatile boolean closed;

        private ViewTransport(TerminalSession session, ViewLease lease) {
            this.session = session;
            this.transport = session.transport();
            this.lease = lease;
            generation = lease.observation().generation();
        }

        private boolean current() { return !closed && lease.current() && generation == lease.observation().generation(); }
        @Override public int read(char[] buffer, int offset, int length) throws IOException {
            if (!current()) return -1;
            int count = transport.read(buffer, offset, length);
            return current() ? count : -1;
        }
        @Override public void write(byte[] bytes) throws IOException {
            if (!current()) throw new IOException("Terminal View Is No Longer Current");
            transport.write(bytes);
        }
        @Override public boolean isConnected() { return current() && transport.isConnected(); }
        @Override public TerminalCapability capability() { return transport.capability(); }
        @Override public void resize(TerminalSize size) { if (current()) transport.resize(size); }
        @Override public int waitFor() throws InterruptedException { return transport.waitFor(); }
        @Override public boolean ready() throws IOException { return current() && transport.ready(); }
        @Override public boolean pushBased() { return transport.pushBased(); }
        @Override public boolean backpressuredOutput() { return transport.backpressuredOutput(); }
        @Override public void start(Consumer<String> output, Consumer<String> disconnect) {
            if (current()) transport.start(text -> { if (current() && output != null) output.accept(text); },
                    reason -> { if (current() && disconnect != null) disconnect.accept(reason); });
        }
        @Override public void onOutput(Consumer<String> listener) { transport.onOutput(text -> { if (current() && listener != null) listener.accept(text); }); }
        @Override public void onDisconnect(Consumer<String> listener) { transport.onDisconnect(reason -> { if (current() && listener != null) listener.accept(reason); }); }
        @Override public String name() { return transport.name(); }
        @Override public void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            session.close();
        }
    }

    record Access(String message, Identifier icon, String action, Runnable request) { }

    record Action(String label, Consumer<Screen> run) { }

    record Operation(String id, String title, String detail, String transfer, int progress, Action resume, Action cancel, boolean blocking) { }

    default Access access() { return null; }

    static ServerTerminalPlatform collaboration(ServerScreenHost host, ServerModels.ClientServerView server) {
        return new ServerTerminalPlatform() {
            private boolean blocked;
            private final Access unavailable = new Access("Host Unavailable", Identifier.icon("ReCollab.png"), "", null);
            @Override public Access access() {
                return host.collaboration() == null ? unavailable
                        : host.collaboration().connection(server);
            }
            @Override public boolean canAttachTerminal(ServerTerminal terminal) {
                CollaborationGuestTarget guest = host.collaborationGuest(server);
                return guest != null && guest.capabilities().action("terminal.view").available();
            }
            @Override public void tick(ServerTerminal terminal, long now) {
                boolean unavailable = !canAttachTerminal(terminal);
                if (unavailable && !blocked) terminal.platformStopAndShowStopped();
                if (!unavailable && blocked) {
                    CollaborationGuestTarget guest = host.collaborationGuest(server);
                    if (guest != null) terminal.acceptPlatformState(guest.state().name());
                }
                blocked = unavailable;
            }
            @Override public boolean connectionLost(ServerTerminal terminal, String reason) {
                if (canAttachTerminal(terminal)) return false;
                terminal.platformStopAndShowStopped();
                return true;
            }
        };
    }

    ServerTerminalPlatform NONE = new ServerTerminalPlatform() {
    };

    ServerTerminalPlatform OUTPUT = new ServerTerminalPlatform() {
        @Override
        public boolean followsServerState() {
            return false;
        }

        @Override
        public boolean replacesStatusPolling() {
            return true;
        }

        @Override
        public boolean connectionLost(ServerTerminal terminal, String reason) {
            return true;
        }
    };

    default void configure(ServerTerminal terminal) {
    }

    default void attach(ServerTerminal terminal) {
    }

    default void detach(ServerTerminal terminal) {
    }

    default void tick(ServerTerminal terminal, long now) {
    }

    default boolean connectionLost(ServerTerminal terminal, String reason) {
        return false;
    }

    default boolean canUseConsoleFallback(ServerTerminal terminal) {
        return false;
    }

    default boolean useConsoleFallback(ServerTerminal terminal) {
        return false;
    }

    default void startRequested(ServerTerminal terminal) {
    }

    default void stopRequested(ServerTerminal terminal) {
    }

    default boolean canAttachTerminal(ServerTerminal terminal) {
        return true;
    }

    default boolean followsServerState() {
        return true;
    }

    default boolean beforeStartServerProcess(ServerTerminal terminal) {
        return true;
    }

    default boolean replacesStatusPolling() {
        return false;
    }

    default void stopProcessAsync(ServerTerminal terminal) {
        terminal.stopProcess();
    }

    default boolean isStaleLocalControllerStatus(Object status) {
        return false;
    }
}
