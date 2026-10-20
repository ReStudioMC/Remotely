package redxax.oxy.remotely.collaboration;

import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.ExecutionAdmission;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rebase.collaboration.CapabilityCollaborationExecution;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rescreen.platform.Async;

import java.util.Objects;

public final class CollaborationServerSources {
    private CollaborationServerSources() { }

    public static CapabilityCollaborationExecution.Source from(ServerUiCapabilityProvider capabilities, Object target) {
        Objects.requireNonNull(capabilities);
        Objects.requireNonNull(target);
        return new CapabilityCollaborationExecution.Source() {
            @Override public CapabilityDescriptor availability(String action) {
                String providerAction = switch (action) {
                    case "terminal.view" -> "console.terminal";
                    case "terminal.sendCommand" -> "console.command";
                    case "server.state" -> "resources.read";
                    case "server.start", "server.stop", "server.restart" -> "server.lifecycle";
                    default -> action;
                };
                ServerUiCapabilityProvider.Availability value = target instanceof ServerModels.ClientServerView view
                        ? capabilities.availability(view, providerAction)
                        : capabilities.availability(target, action.startsWith("terminal.")
                        ? ServerUiCapabilityProvider.Capability.CONSOLE : "server.state".equals(action)
                        ? ServerUiCapabilityProvider.Capability.RESOURCES : "players.list".equals(action)
                        ? ServerUiCapabilityProvider.Capability.PLAYERS : ServerUiCapabilityProvider.Capability.LOCAL_LIFECYCLE);
                return new CapabilityDescriptor(action, value.available(), value.reason());
            }
            @Override public Async<PlayerSnapshot> players(ExecutionAdmission admission) { return capabilities.playerSnapshot(target); }
            @Override public Async<CapabilityCollaborationExecution.State> state(ExecutionAdmission admission) {
                return capabilities.status(target).thenApply(value -> new CapabilityCollaborationExecution.State(value.currentState, value.installing));
            }
        };
    }
}
