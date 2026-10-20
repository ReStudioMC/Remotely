package redxax.oxy.remotely.agent.catalog;

import java.net.URI;
import java.util.List;
import java.util.Objects;

public record AgentIntegration(String id, String title, Transport transport, String endpoint, List<String> arguments, boolean enabled) {
    public enum Transport { STDIO, HTTP, SSE }

    public AgentIntegration {
        AgentDirectory.requireId(id, "Integration ID");
        AgentDirectory.requireText(title, "Integration Title", 128);
        Objects.requireNonNull(transport, "transport");
        AgentDirectory.requireText(endpoint, "Integration Endpoint", 4096);
        arguments = List.copyOf(arguments);
        if (arguments.size() > 64 || arguments.stream().anyMatch(value -> value.length() > 4096 || value.indexOf('\0') >= 0)
                || AgentLaunch.argumentsJson(arguments).length() > 16384) throw new IllegalArgumentException("Integration Arguments Exceed Their Limits");
        if (transport == Transport.STDIO) new AgentLaunch(endpoint, arguments, "", false);
        else {
            URI address = URI.create(endpoint);
            String host = address.getHost();
            boolean loopback = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host);
            if (!arguments.isEmpty() || host == null || address.getRawUserInfo() != null || address.getRawQuery() != null || address.getRawFragment() != null
                    || !("https".equalsIgnoreCase(address.getScheme()) || "http".equalsIgnoreCase(address.getScheme()) && loopback)) {
                throw new IllegalArgumentException("Use HTTPS Or Loopback HTTP Without Credentials, Query Or Fragment");
            }
        }
    }
}
