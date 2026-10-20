package redxax.oxy.remotely.agent.catalog.registry;

import redxax.oxy.remotely.agent.catalog.AgentDirectory.Distribution;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.DistributionKind;

import java.util.List;
import java.util.Map;
import java.util.Set;

public record RegistryEntry(String id, String name, String version, String description, String repository, String website,
                            List<String> authors, String license, String licenseUrl, String iconUrl, List<Plan> plans) {
    public static final Set<String> PLATFORMS = Set.of("darwin-aarch64", "darwin-x86_64", "linux-aarch64", "linux-x86_64", "windows-aarch64", "windows-x86_64");

    public RegistryEntry {
        authors = List.copyOf(authors);
        plans = List.copyOf(plans);
    }

    public sealed interface Plan permits Binary, Npm, Uvx, Unsupported {
        String id();
        List<String> arguments();
        Map<String, String> environment();
        String unavailable(String platform);
        Distribution distribution();
    }

    public record Binary(String id, String platform, String archive, String sha256, String command, List<String> arguments,
                         Map<String, String> environment) implements Plan {
        public Binary {
            arguments = List.copyOf(arguments);
            environment = Map.copyOf(environment);
        }
        @Override public String unavailable(String hostPlatform) {
            if (!platform.equals(hostPlatform)) return "Archive Targets " + platform + ". This Host Uses " + hostPlatform;
            return "";
        }
        @Override public Distribution distribution() {
            return new Distribution(id, DistributionKind.ARCHIVE, platform, command, arguments, archive, sha256, environment);
        }
    }

    public record Npm(String id, String packageSpec, String packageVersion, List<String> arguments, Map<String, String> environment) implements Plan {
        public Npm {
            arguments = List.copyOf(arguments);
            environment = Map.copyOf(environment);
        }
        @Override public String unavailable(String platform) {
            return PLATFORMS.contains(platform) ? "" : "A Supported Host With Node.js And npm Is Required";
        }
        @Override public Distribution distribution() {
            return new Distribution(id, DistributionKind.NPX, "any", packageSpec, arguments, "", "", environment);
        }
    }

    public record Uvx(String id, String packageSpec, String packageVersion, List<String> arguments, Map<String, String> environment) implements Plan {
        public Uvx {
            arguments = List.copyOf(arguments);
            environment = Map.copyOf(environment);
        }
        @Override public String unavailable(String platform) {
            return PLATFORMS.contains(platform) ? "" : "A Supported Host With uv Is Required";
        }
        @Override public Distribution distribution() {
            return new Distribution(id, DistributionKind.UVX, "any", packageSpec, arguments, "", "", environment);
        }
    }

    public record Unsupported(String id, String recipe, String reason) implements Plan {
        @Override public List<String> arguments() { return List.of(); }
        @Override public Map<String, String> environment() { return Map.of(); }
        @Override public String unavailable(String platform) { return reason; }
        @Override public Distribution distribution() { throw new IllegalStateException(reason); }
    }
}
