package redxax.oxy.remotely.data.flow;

import restudio.rebase.collaboration.CollaborationService;

public interface ReSyncIdentityProvider {
    String clientId(String serverId);

    CollaborationService.Identity collaborationIdentity(String fallbackClientId);

    default String clientVersion() {
        return ReSyncClientVersion.CURRENT;
    }
}
