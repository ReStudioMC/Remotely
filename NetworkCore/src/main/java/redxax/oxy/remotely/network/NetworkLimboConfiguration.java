package redxax.oxy.remotely.network;

import redxax.oxy.remotely.network.config.NetworkConfigurationAdapters;

import java.util.List;

final class NetworkLimboConfiguration {
    private static final String PICO_CONFIG = "server.toml";
    private static final String NANO_CONFIG = "settings.yml";
    private static final String LOOHP_CONFIG = "server.properties";

    private NetworkLimboConfiguration() {
    }

    static String path(NetworkBackendForwardingAdapter adapter) {
        return switch (adapter) {
            case PICOLIMBO -> PICO_CONFIG;
            case NANOLIMBO -> NANO_CONFIG;
            case LOOHP_LIMBO -> LOOHP_CONFIG;
            default -> "";
        };
    }

    static int port(NetworkBackendForwardingAdapter adapter, NetworkConfigurationAdapters adapters, String content) {
        String port = switch (adapter) {
            case PICOLIMBO -> {
                String address = unquoteAddress(adapters.get(ConfigurationFormat.TOML).read(content, "bind"));
                int separator = address.lastIndexOf(':');
                yield separator > 0 ? address.substring(separator + 1) : "";
            }
            case NANOLIMBO -> adapters.get(ConfigurationFormat.YAML).read(content, "bind.port");
            case LOOHP_LIMBO -> adapters.get(ConfigurationFormat.PROPERTIES).read(content, "server-port");
            default -> "";
        };
        try {
            int parsed = Integer.parseInt(port);
            return parsed > 0 && parsed <= 65535 ? parsed : 0;
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    static void plan(NetworkServerDescriptor server, NetworkMember member, NetworkMember proxy, ForwardingMode mode,
                     String secret, List<NetworkConfigMutation> mutations, List<NetworkValidationIssue> issues) {
        boolean local = NetworkRuntimePolicy.sharesLoopback(proxy, member);
        String oldHost = server.property("server-ip", "");
        String host = NetworkDesiredStatePlanner.backendBind(proxy, member, oldHost);
        String wildcard = member.address().contains(":") ? "::" : "0.0.0.0";
        String desiredHost = host.isBlank() ? wildcard : host;
        String port = Integer.toString(member.port());
        NetworkMutationAction bindAction = local ? NetworkMutationAction.SET : NetworkMutationAction.SET_REACHABLE_BIND;
        switch (server.forwardingAdapter()) {
            case PICOLIMBO -> {
                String address = quoteToml(NetworkDesiredStatePlanner.socketAddress(desiredHost, member.port()));
                mutations.add(new NetworkConfigMutation(server.serverId(), PICO_CONFIG, ConfigurationFormat.TOML,
                        "bind", "", address, false, true, "Set Limbo Address", bindAction));
            }
            case NANOLIMBO -> {
                set(mutations, server, NANO_CONFIG, ConfigurationFormat.YAML, "bind.port", port, false, "Set Limbo Port");
                mutations.add(new NetworkConfigMutation(server.serverId(), NANO_CONFIG, ConfigurationFormat.YAML,
                        "bind.ip", "", desiredHost, false, true, "Set Limbo Bind Address", bindAction));
            }
            case LOOHP_LIMBO -> {
                set(mutations, server, LOOHP_CONFIG, ConfigurationFormat.PROPERTIES, "server-port", port, false, "Set Limbo Port");
                if (local || !host.equals(oldHost)) {
                    set(mutations, server, LOOHP_CONFIG, ConfigurationFormat.PROPERTIES, "server-ip", desiredHost, false, "Set Limbo Bind Address");
                }
            }
            case OTHER_LIMBO -> {
                issues.add(new NetworkValidationIssue(NetworkValidationIssue.Severity.WARNING, "backend.limbo.configuration.manual",
                        server.serverId(), "Verify This Limbo's Port And Forwarding In Its Configuration"));
                return;
            }
            default -> throw new IllegalArgumentException("Expected a Limbo backend");
        }
        if (mode == ForwardingMode.MODERN || mode == ForwardingMode.NONE) {
            if (mode == ForwardingMode.MODERN && !supportsSecret(server.forwardingAdapter(), secret)) {
                issues.add(new NetworkValidationIssue(NetworkValidationIssue.Severity.ERROR, "backend.limbo.secret.unsupported",
                        server.serverId(), "The Forwarding Secret Cannot Be Used By This Limbo. Rotate The Network Secret."));
                return;
            }
            planForwarding(server, mode, secret, false, mutations);
        }
    }

    static void disable(NetworkServerDescriptor server, List<NetworkConfigMutation> mutations) {
        planForwarding(server, ForwardingMode.NONE, "", true, mutations);
    }

    private static void planForwarding(NetworkServerDescriptor server, ForwardingMode mode, String secret, boolean clearSecrets,
                                       List<NetworkConfigMutation> mutations) {
        boolean modern = mode == ForwardingMode.MODERN;
        String name = mode.name();
        switch (server.forwardingAdapter()) {
            case PICOLIMBO -> {
                set(mutations, server, PICO_CONFIG, ConfigurationFormat.TOML, "forwarding.method", quoteToml(name), false, "Set Forwarding Mode");
                if (modern) {
                    set(mutations, server, PICO_CONFIG, ConfigurationFormat.TOML, "forwarding.secret", quoteToml(secret), true, "Set Forwarding Secret");
                } else if (clearSecrets) {
                    mutations.add(new NetworkConfigMutation(server.serverId(), PICO_CONFIG, ConfigurationFormat.TOML,
                            "forwarding.secret", "", "", true, true, "Clear Forwarding Secret", NetworkMutationAction.REMOVE));
                }
            }
            case NANOLIMBO -> {
                set(mutations, server, NANO_CONFIG, ConfigurationFormat.YAML, "infoForwarding.type", name, false, "Set Forwarding Mode");
                if (modern || clearSecrets) {
                    set(mutations, server, NANO_CONFIG, ConfigurationFormat.YAML_LITERAL, "infoForwarding.secret", quoteToml(secret), true, "Set Forwarding Secret");
                }
            }
            case LOOHP_LIMBO -> {
                set(mutations, server, LOOHP_CONFIG, ConfigurationFormat.PROPERTIES, "bungeecord", "false", false, "Disable Legacy Forwarding");
                set(mutations, server, LOOHP_CONFIG, ConfigurationFormat.PROPERTIES, "bungee-guard", "false", false, "Disable BungeeGuard");
                set(mutations, server, LOOHP_CONFIG, ConfigurationFormat.PROPERTIES, "velocity-modern", Boolean.toString(modern), false, "Set Modern Forwarding");
                if (modern || clearSecrets) {
                    set(mutations, server, LOOHP_CONFIG, ConfigurationFormat.PROPERTIES, "forwarding-secrets", propertyValue(secret), true, "Set Forwarding Secret");
                }
            }
            case OTHER_LIMBO -> {
            }
            default -> throw new IllegalArgumentException("Expected a Limbo backend");
        }
    }

    private static boolean supportsSecret(NetworkBackendForwardingAdapter adapter, String secret) {
        return switch (adapter) {
            case NANOLIMBO -> !secret.startsWith("@");
            case LOOHP_LIMBO -> !secret.contains(";");
            default -> true;
        };
    }

    static String reachableBind(ConfigurationFormat format, String current, String desired, boolean currentPresent) {
        if (format != ConfigurationFormat.TOML) {
            return currentPresent && !isLoopback(unbracketHost(current)) ? current : desired;
        }
        String address = unquoteAddress(current);
        int separator = address.lastIndexOf(':');
        if (separator <= 0 || separator == address.length() - 1) {
            return desired;
        }
        String host = unbracketHost(address.substring(0, separator));
        if (isLoopback(host)) {
            return desired;
        }
        return current.substring(0, separator + 2) + desired.substring(desired.lastIndexOf(':') + 1, desired.length() - 1) + current.charAt(0);
    }

    private static boolean isLoopback(String host) {
        return host.equals("127.0.0.1") || host.equals("::1") || host.equalsIgnoreCase("localhost");
    }

    private static String unquoteAddress(String address) {
        if (address.length() < 2) return "";
        char quote = address.charAt(0);
        return (quote == '\'' || quote == '"') && address.charAt(address.length() - 1) == quote
                ? address.substring(1, address.length() - 1) : "";
    }

    private static String unbracketHost(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }

    private static String quoteToml(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("${", "\\u0024{")
                .replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t") + "\"";
    }

    private static String propertyValue(String value) {
        return value.replace("\\", "\\\\").replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t").replace("\f", "\\f");
    }

    private static void set(List<NetworkConfigMutation> mutations, NetworkServerDescriptor server, String path, ConfigurationFormat format,
                            String key, String value, boolean sensitive, String description) {
        mutations.add(new NetworkConfigMutation(server.serverId(), path, format, key, "", value, sensitive, true, description));
    }
}
