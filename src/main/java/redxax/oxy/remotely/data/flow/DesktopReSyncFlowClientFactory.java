package redxax.oxy.remotely.data.flow;

import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.data.flow.ReSyncConnectionManager.ReSyncConnectionProfile;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rebase.platform.jvm.JvmClock;
import restudio.rebase.platform.jvm.JvmTaskScheduler;
import restudio.rebase.platform.jvm.JvmWebSocketTransport;

public final class DesktopReSyncFlowClientFactory {
    private DesktopReSyncFlowClientFactory() {
    }

    public static ReSyncFlowClientFactory create() {
        return new ReSyncFlowClientFactory() {
            @Override public ReSyncFlowClient create(String serverId, RemotelyServerApi apiClient, String endpoint, String key,
                                                     ReSyncFrameTransport transport, Object state) {
                return client(serverId, apiClient, endpoint, key, transport, null, state);
            }

            @Override public ReSyncFlowClient createProfile(String serverId, RemotelyServerApi apiClient, ReSyncConnectionProfile profile, Object state) {
                if (profile == null || profile.transport() == null) return ReSyncFlowClientFactory.super.createProfile(serverId, apiClient, profile, state);
                return client(serverId, apiClient, profile.wsUrl(), profile.apiKey(), null, profile.transport(), state);
            }
        };
    }

    private static ReSyncFlowClient client(String serverId, RemotelyServerApi apiClient, String endpoint, String key,
                                           ReSyncFrameTransport suppliedTransport, ReSyncFrameTransportFactory route, Object state) {
        TaskScheduler scheduler = new JvmTaskScheduler();
        Clock clock = new JvmClock();
        ReSyncIdentityProvider identityProvider = new ReSyncDesktopIdentityProvider();
        ReSyncFlowClientContext context = state instanceof ReSyncFlowClientContext resolved ? resolved : ReSyncFlowClientContext.defaults();
        if (suppliedTransport != null) {
            return new ReSyncFlowClient(serverId, suppliedTransport, key == null || key.isBlank() ? "bridge" : key, context, scheduler, clock,
                identityProvider, ReSyncCredentialProvider.apiKey(), true);
        }
        ReSyncFrameTransportFactory transportFactory = route != null ? route : url ->
            new ReSyncWebSocketFrameTransport(url, new JvmWebSocketTransport(ReSyncProtocolContract.MAX_ENCODED_FRAME_BYTES));
        return new ReSyncFlowClient(serverId, apiClient, endpoint, key, context, scheduler, clock,
            transportFactory, identityProvider, ReSyncCredentialProvider.apiKey(), true);
    }
}
