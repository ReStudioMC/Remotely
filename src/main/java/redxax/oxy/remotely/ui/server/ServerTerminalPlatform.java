package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.util.Identifier;

public interface ServerTerminalPlatform {
    record Access(String message, Identifier icon, String action, Runnable request) { }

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
