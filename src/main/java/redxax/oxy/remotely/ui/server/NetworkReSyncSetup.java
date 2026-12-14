package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.flow.ui.ReSyncProvisioningService;
import restudio.rebase.instance.Instance;

import java.util.Collection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class NetworkReSyncSetup {
    private NetworkReSyncSetup() {
    }

    static boolean isInstalled(Instance instance) {
        return new ReSyncProvisioningService().isInstalled(instance);
    }

    static SetupResult installLatest(Collection<Instance> instances) {
        ReSyncProvisioningService provisioning = new ReSyncProvisioningService();
        Map<String, Instance> unique = new LinkedHashMap<>();
        if (instances != null) {
            for (Instance instance : instances) {
                if (instance != null && instance.getLimboSoftware() == null) {
                    unique.putIfAbsent(provisioning.instanceId(instance), instance);
                }
            }
        }
        List<Instance> targets = new ArrayList<>(unique.values());
        Map<String, String> failures = new LinkedHashMap<>();
        for (Instance instance : targets) {
            ReSyncProvisioningService.OperationResult result = provisioning.installLatest(instance);
            if (!result.success()) {
                failures.put(provisioning.instanceName(instance), result.failureMessage().isBlank() ? "Installation Failed" : result.failureMessage());
            }
        }
        return new SetupResult(targets.size() - failures.size(), targets.size(), failures);
    }

    record SetupResult(int installed, int total, Map<String, String> failures) {
        SetupResult {
            failures = failures == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(failures));
        }

        boolean successful() {
            return failures.isEmpty();
        }

        String failureMessage() {
            return failures.entrySet().stream().map(entry -> entry.getKey() + ": " + entry.getValue()).findFirst().orElse("Installation Failed");
        }
    }
}
