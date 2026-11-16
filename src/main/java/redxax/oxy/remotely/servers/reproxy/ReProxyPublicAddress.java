package redxax.oxy.remotely.servers.reproxy;

import restudio.rebase.reproxy.ReProxyModels.Connection;
import restudio.rebase.reproxy.ReProxyModels.Endpoint;

import java.util.List;

public final class ReProxyPublicAddress {
    private static final int JAVA_PORT = 25565;

    private ReProxyPublicAddress() {}

    public static String endpoint(Endpoint endpoint) {
        String host = endpoint.publicHost();
        int port = endpoint.publicPort();
        boolean hasHost = host != null && !host.isBlank();
        boolean javaHostname = "JAVA_HOSTNAME".equals(endpoint.routingMode());
        if (javaHostname && hasHost && port > 0) return port == JAVA_PORT ? host : host + ":" + port;
        String display = endpoint.displayAddress();
        if (display != null && !display.isBlank() && !display.endsWith(":0")) return display;
        if (hasHost && port > 0) return host + ":" + port;
        return javaHostname && hasHost ? host : "";
    }

    public static String primary(List<Endpoint> endpoints) {
        String fallback = "";
        for (Endpoint endpoint : endpoints) {
            if (!endpoint.enabled()) continue;
            String address = endpoint(endpoint);
            if (address.isBlank()) continue;
            if ("JAVA_HOSTNAME".equals(endpoint.routingMode())) return address;
            if (fallback.isBlank()) fallback = address;
        }
        return fallback;
    }

    public static String connection(Connection connection) {
        if (connection == null) return "";
        String address = primary(connection.endpoints());
        return address.isBlank() && connection.address() != null && connection.address().publicHost() != null ? connection.address().publicHost() : address;
    }
}
