package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.flow.ui.NetworkReSync;
import redxax.oxy.remotely.flow.ui.ReSyncProvisioningService;
import restudio.rebase.instance.Instance;

import java.util.Collection;

final class NetworkReSyncSetup {
    private NetworkReSyncSetup() {
    }

    static void ensure(Collection<Instance> targets, NetworkReSync mode) {
        ReSyncProvisioningService provisioning = new ReSyncProvisioningService();
        for (Instance instance : targets) {
            ReSyncProvisioningService.OperationResult result = provisioning.ensureNetworkPlugin(instance, mode);
            if (!result.success()) {
                String reason = result.failureMessage().isBlank() ? "ReSync Setup Failed" : result.failureMessage();
                throw new IllegalStateException(instance.getName() + ": " + reason);
            }
        }
    }
}
