package redxax.oxy.remotely.host;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.ReStudioServerApi;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.ui.server.HostedNetworkOverviewProvider;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.NetworkOverviewProvider;
import redxax.oxy.remotely.network.NetworkJob;
import redxax.oxy.remotely.network.NetworkLifecycleOperation;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.BiConsumer;

public final class ReStudioNetworkOverviewProvider extends HostedNetworkOverviewProvider {
    public ReStudioNetworkOverviewProvider(ReStudioServerApi api, RemotelyClient client, BiConsumer<Screen, String> openServer) {
        super(new Transport() {
            @Override
            public Async<JsonObject> request(String method, String path, Object body) {
                return api.hostedNetworkViewRequest(method, path, body);
            }

            @Override
            public Async<List<ServerScreenHost.NetworkView>> networks() {
                return api.hostedNetworkViews();
            }

            @Override
            public boolean authenticated() {
                ReStudio studio = ReStudio.getInstance();
                return studio != null && studio.isAuthenticated() && studio.getApi() == api.studioApi();
            }

            @Override
            public void openServer(Screen current, String serverId) {
                openServer.accept(current, serverId);
            }
        }, client);
        Objects.requireNonNull(api, "api");
        Objects.requireNonNull(openServer, "openServer");
    }

    @Override
    public BooleanSupplier connectionKeyAdmission() {
        BooleanSupplier admitted = super.connectionKeyAdmission();
        ReStudio studio = ReStudio.getInstance();
        UUID session = studio == null ? null : studio.getSessionId();
        ReStudioEnvironment environment = studio == null ? null : studio.getEnvironment();
        return () -> admitted.getAsBoolean() && studio != null && session != null && ReStudio.getInstance() == studio
                && studio.isAuthenticated() && session.equals(studio.getSessionId()) && environment == studio.getEnvironment();
    }

    public Async<Void> memberAction(String networkId, String serverId, String action, boolean installReSync) {
        if (networkId == null || networkId.isBlank() || serverId == null || serverId.isBlank()) {
            return Async.failed(new IllegalArgumentException("Network Member Is Unavailable"));
        }
        String normalized = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "attach", "add", "attach-resync", "install-resync" -> attach(networkId,
                    new NetworkOverviewProvider.AttachRequest(serverId, "", installReSync || normalized.endsWith("-resync"))).thenApply(ignored -> null);
            case "detach", "remove" -> detach(networkId, serverId).thenApply(ignored -> null);
            default -> Async.failed(new UnsupportedOperationException("Network Membership Action Is Unavailable"));
        };
    }

    public Async<Void> action(String networkId, String action) {
        if (networkId == null || networkId.isBlank()) return Async.failed(new IllegalArgumentException("Hosted Network Is Unavailable"));
        String raw = action == null ? "" : action.trim();
        String normalized = raw.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "start" -> lifecycle(networkId, NetworkLifecycleOperation.START).thenApply(ignored -> null);
            case "stop" -> lifecycle(networkId, NetworkLifecycleOperation.STOP).thenApply(ignored -> null);
            case "restart" -> lifecycle(networkId, NetworkLifecycleOperation.RESTART).thenApply(ignored -> null);
            case "rolling-restart" -> lifecycle(networkId, NetworkLifecycleOperation.ROLLING_RESTART).thenApply(ignored -> null);
            case "sync", "reconcile", "repair" -> reconcile(networkId).thenApply(ignored -> null);
            case "dissolve", "delete" -> dissolve(networkId).thenApply(ignored -> null);
            case "preflight" -> preflight(networkId).thenApply(ignored -> null);
            case "resume", "recover", "rollback" -> load(networkId).thenCompose(state -> {
                NetworkJob job = state.jobs().stream().filter(candidate -> normalized.equals("rollback")
                        ? candidate.canRollback() : candidate.canResume()).findFirst().orElse(null);
                if (job == null) return Async.failed(new IllegalStateException("Hosted Network Has No Recoverable Job"));
                return (normalized.equals("rollback") ? rollbackJob(networkId, job.jobId()) : resumeJob(networkId, job.jobId())).thenApply(ignored -> null);
            });
            default -> normalized.startsWith("rename:")
                    ? load(networkId).thenCompose(state -> save(networkId, new NetworkOverviewProvider.SaveRequest(state.network().revision(), raw.substring("rename:".length()),
                            state.network().routingGroups(), state.network().syncRealms(), state.network().features(), state.network().sharedDataPolicy()))).thenApply(ignored -> null)
                    : Async.failed(new UnsupportedOperationException("Hosted Network Action Is Unavailable"));
        };
    }
}
