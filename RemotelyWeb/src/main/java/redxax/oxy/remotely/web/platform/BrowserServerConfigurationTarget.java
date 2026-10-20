package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.ui.server.RemoteServerConfigurationTarget;
import restudio.rebase.restudio.api.models.ServerModels;

public final class BrowserServerConfigurationTarget extends RemoteServerConfigurationTarget {
    public BrowserServerConfigurationTarget(ServerModels.ClientServerView server) {
        super(server);
    }

    private BrowserServerConfigurationTarget(BrowserServerConfigurationTarget source, String name) {
        super(source, name);
    }

    @Override
    public BrowserServerConfigurationTarget copy(String name) {
        return new BrowserServerConfigurationTarget(this, name);
    }

    public static BrowserServerConfigurationTarget create() {
        return new BrowserServerConfigurationTarget(null);
    }
}
