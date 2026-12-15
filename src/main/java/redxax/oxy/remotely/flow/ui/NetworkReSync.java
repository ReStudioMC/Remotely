package redxax.oxy.remotely.flow.ui;

import restudio.rebase.resource.ResourceRequirements;
import restudio.rebase.resource.ResourceType;

import java.util.regex.Pattern;

public enum NetworkReSync {
    OFF("Off"),
    INSTALLED("Use Installed Only"),
    STABLE("Install Missing From Stable"),
    DEV("Install Missing From Dev");

    private static final Pattern FILE = Pattern.compile("(?i)resync(?:velocity)?(?:[-_. ]v?[0-9][a-z0-9.+_-]*)?\\.jar(?:\\.disabled)?");
    private final String label;

    NetworkReSync(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    public static NetworkReSync preferred() {
        return "dev".equals(ReSyncProvisioningService.releaseChannel()) ? DEV : STABLE;
    }

    public static boolean matches(ResourceType type, String name, ResourceRequirements requirements, String velocityId, String file) {
        if (type != ResourceType.PLUGIN) return false;
        return identifies(velocityId) || identifies(name) || requirements != null && identifies(requirements.name())
                || requirements == null && file != null && FILE.matcher(file).matches();
    }

    private static boolean identifies(String name) {
        return "ReSync".equalsIgnoreCase(name) || "ReSyncVelocity".equalsIgnoreCase(name);
    }
}
