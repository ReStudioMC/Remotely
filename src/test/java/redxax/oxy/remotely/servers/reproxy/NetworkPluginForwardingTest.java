package redxax.oxy.remotely.servers.reproxy;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import redxax.oxy.remotely.servers.ReProxyTarget;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.util.JsonTreeParser;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkPluginForwardingTest {
    private TaskScheduler previous;

    @BeforeEach
    void prepareScheduler() {
        previous = TaskSchedulers.current();
        TaskSchedulers.configure(TaskScheduler.direct());
    }

    @AfterEach
    void restoreScheduler() {
        TaskSchedulers.configure(previous);
    }

    @Test
    @Timeout(10)
    void resumesSharedVoiceSetupAfterMemberConnectionsWereSaved() throws Exception {
        verifyCatalog();
        ReProxyIntegrations.Integration integration = ReProxyIntegrations.catalog().stream().filter(value -> value.id().equals("plasmovoice")).findFirst().orElseThrow();
        assertFalse(ReProxyIntegrations.supportsReload(integration, true));
        assertTrue(ReProxyIntegrations.supportsReload(integration, false));
        String settings = "[host]\nip = \"127.0.0.1\"\nport = 0\n\n[host.public]\nip = \"old.example\"\nport = 0\n";
        String proxySettings = settings + "\n[servers]\nlegacy = \"old.example:24454\"\n";
        String proxyPath = ReProxyIntegrations.paths(integration, true).getFirst();
        String backendPath = "config/plasmovoice/server/config.toml";
        String proxySecretPath = ReProxyIntegrations.forwardingSecretPath(proxyPath);
        String backendSecretPath = ReProxyIntegrations.forwardingSecretPath(backendPath);
        String proxySecret = "00000000-0000-0000-0000-000000000001";
        String originalProxySecret = proxySecret + "\n";
        Memory proxy = new Memory("proxy", 25565, Map.of(proxyPath, proxySettings, proxySecretPath, originalProxySecret));
        Memory backend = new Memory("backend", 25566, Map.of(backendSecretPath, proxySecret));
        PluginForwarding firstProxy = new PluginForwarding(proxy);
        PluginForwarding firstBackend = new PluginForwarding(backend);
        try {
            firstProxy.admitIntegration(integration, true);
            firstBackend.admitIntegration(integration, false);
            firstProxy.connect(integration, true, null, "network:1").join();
            Async<Void> missing = firstBackend.connect(integration, false, null, "network:1");
            assertTrue(missing.isDone());
            assertTrue(assertInstanceOf(IllegalStateException.class, missing.failure()).getMessage().contains(backendPath));
            backend.mutate(backendPath, backend.document(backendPath), settings, "create-config").join();
            firstBackend.connect(integration, false, null, "network:1").join();
            assertFalse(firstProxy.state(integration).connected());
            assertFalse(firstBackend.state(integration).connected());
            assertEquals(0, proxy.reloads);
            assertEquals(0, backend.reloads);
        } finally {
            firstProxy.close();
            firstBackend.close();
        }

        PluginForwarding reopenedProxy = new PluginForwarding(proxy);
        PluginForwarding reopenedBackend = new PluginForwarding(backend);
        NetworkPluginForwarding.Network network = new NetworkPluginForwarding.Network("network", 1, "proxy", List.of(
                new NetworkPluginForwarding.Member("proxy", "proxy", "reactor", "proxy.example", 25565, true, reopenedProxy),
                new NetworkPluginForwarding.Member("backend", "lobby", "reactor", "backend.example", 25566, false, reopenedBackend)), true);
        NetworkPluginForwarding forwarding = new NetworkPluginForwarding(reopenedProxy, () -> Async.completed(network), new NetworkPluginForwarding.Coordinator());
        ResourceContainerItem resource = new ResourceContainerItem("plugins/plasmovoice.jar", ResourceType.PLUGIN, "plasmovoice.jar", true);
        try {
            forwarding.admit(List.of(resource));
            assertFalse(forwarding.state(resource).connected());
            backend.onReload = () -> {
                assertTrue(reopenedProxy.state(integration).connected());
                assertTrue(reopenedBackend.state(integration).connected());
                assertEquals(proxySecret, proxy.document(proxySecretPath).content());
            };
            forwarding.toggle(resource).join();
            assertTrue(forwarding.state(resource).connected());
            assertEquals(0, proxy.reloads);
            assertEquals(1, backend.reloads);
            assertTrue(forwarding.state(resource).notice().contains("Reload Command Sent"));
            assertTrue(forwarding.state(resource).notice().contains("Restart The Server To Apply Changes"));
            assertEquals(proxySecret, backend.document(backendSecretPath).content());
            assertEquals(proxySecret, proxy.document(proxySecretPath).content());
            assertEquals("\"backend.example:25566\"", ReProxyIntegrations.read(integration, proxy.document(proxyPath).content(), "servers.lobby"));
            assertEquals("\"0.0.0.0\"", ReProxyIntegrations.read(integration, backend.document(backendPath).content(), "host.ip"));

            backend.onReload = () -> { };
            forwarding.toggle(resource).join();
            assertFalse(forwarding.state(resource).connected());
            assertEquals(proxySettings, proxy.document(proxyPath).content());
            assertEquals(settings, backend.document(backendPath).content());
            assertEquals(originalProxySecret, proxy.document(proxySecretPath).content());
            assertEquals(proxySecret, backend.document(backendSecretPath).content());
            assertTrue(proxy.ports.isEmpty());
            assertTrue(backend.ports.isEmpty());
        } finally {
            forwarding.close();
            reopenedProxy.close();
            reopenedBackend.close();
        }
    }

    private void verifyCatalog() throws Exception {
        String defaults = catalog("integrations.json");
        String legacy = catalog("integrations-v1.json");
        String previous = catalog("integrations-v2.json");
        Map<String, String> reloads = Map.of("voicechat", "[]", "dynmap", "[]", "geyser", "[\"geyser reload\"]",
                "squaremap", "[\"map reload\"]", "bluemap", "[\"bluemap reload\"]", "plasmovoice", "[\"vreload\"]");
        JsonObject saved = JsonTreeParser.parse(legacy).getAsJsonObject();
        for (JsonElement value : saved.getAsJsonArray("integrations")) {
            JsonObject definition = value.getAsJsonObject();
            definition.add("reloadCommands", JsonTreeParser.parse(reloads.get(definition.get("id").getAsString())));
        }
        assertEquals(new JvmIntegrationCatalog.Update(defaults, true), JvmIntegrationCatalog.update(JsonTreeParser.write(saved), defaults, legacy, previous));
        assertEquals(defaults, JvmIntegrationCatalog.update(previous, defaults, legacy, previous).catalog());
        saved.getAsJsonArray("integrations").get(1).getAsJsonObject().addProperty("name", "Custom Geyser");
        JvmIntegrationCatalog.Update mixed = JvmIntegrationCatalog.update(JsonTreeParser.write(saved), defaults, legacy, previous);
        assertFalse(mixed.replaceFile());
        ReProxyIntegrations.load(mixed.catalog());
        assertEquals("Custom Geyser", ReProxyIntegrations.catalog().stream().filter(value -> value.id().equals("geyser")).findFirst().orElseThrow().name());
        verifyLayout("voicechat", "voicechat-velocity-2.6.4.jar", "plugins/voicechat/voicechat-proxy.properties", true, ResourceType.PLUGIN);
        verifyLayout("plasmovoice", "plasmovoice-fabric-2.2.0-beta.4.jar", "config/plasmovoice/server/config.toml", false, ResourceType.MOD);

        ReProxyIntegrations.load(defaults);
        verifyLayout("voicechat", "voicechat-bukkit-2.6.4.jar", "plugins/voicechat/voicechat-server.properties", false, ResourceType.PLUGIN);
        String geyserPath = "plugins/Geyser-Spigot/config.yml";
        ReProxyIntegrations.Integration geyser = verifyLayout("geyser", "Geyser-Spigot.jar", geyserPath, false, ResourceType.PLUGIN);
        verifyLayout("geyser", "Geyser-Velocity.jar", "plugins/Geyser-Velocity/config.yml", true, ResourceType.PLUGIN);
        verifyLayout("plasmovoice", "plasmovoice-paper-2.2.0-beta.4.jar", "plugins/PlasmoVoice/config.toml", false, ResourceType.PLUGIN);
        verifyLayout("dynmap", "Dynmap-3.7-beta-8-spigot.jar", "plugins/dynmap/configuration.txt", false, ResourceType.PLUGIN);
        verifyLayout("squaremap", "squaremap-paper-mc26.1.2-1.3.13.6.jar", "plugins/squaremap/config.yml", false, ResourceType.PLUGIN);
        verifyLayout("squaremap", "squaremap-neoforge-mc26.1.2-1.3.13.6.jar", "config/squaremap/config.yml", false, ResourceType.MOD);
        verifyLayout("bluemap", "bluemap-5.23-spigot.jar", "plugins/BlueMap/webserver.conf", false, ResourceType.PLUGIN);

        String netherNet = "bedrock:\n  port: 19132\n  transport: nethernet\n  signaling:\n    mode: builtin\n";
        Memory server = new Memory("geyser", 25565, Map.of(geyserPath, netherNet));
        PluginForwarding forwarding = new PluginForwarding(server);
        try {
            forwarding.admitIntegration(geyser, false);
            Async<Void> setup = forwarding.connect(geyser, false, null, "");
            assertTrue(setup.isDone());
            assertTrue(assertInstanceOf(IllegalArgumentException.class, setup.failure()).getMessage().contains("Geyser NetherNet"));
            assertEquals(netherNet, server.document(geyserPath).content());
            assertTrue(server.ports.isEmpty());
            assertEquals(19132, ReProxyIntegrations.prepare(geyser, geyserPath, netherNet, 25565).targetPort());
            String rakNet = "bedrock:\n  port: 19132\n  transport: raknet\n";
            ReProxyIntegrations.requireSupportedConnection(geyser, rakNet);
            assertThrows(IllegalArgumentException.class, () -> ReProxyIntegrations.requireSupportedConnection(geyser, "config-version: 12\n" + rakNet));
        } finally {
            forwarding.close();
        }
    }

    private String catalog(String file) throws Exception {
        try (InputStream input = getClass().getResourceAsStream("/assets/remotely/reproxy/" + file)) {
            return new String(Objects.requireNonNull(input).readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static ReProxyIntegrations.Integration verifyLayout(String id, String jar, String path, boolean proxy, ResourceType type) {
        String directory = type == ResourceType.MOD ? "mods/" : "plugins/";
        ReProxyIntegrations.Integration integration = ReProxyIntegrations.find(new ResourceContainerItem(directory + jar, type, jar, true));
        assertEquals(id, Objects.requireNonNull(integration, jar).id());
        assertTrue(ReProxyIntegrations.paths(integration, proxy).contains(path), jar);
        return integration;
    }

    private static final class Memory implements PluginForwarding.Access {
        private final String id;
        private final int gamePort;
        private final Map<String, PluginForwarding.Document> files = new HashMap<>();
        private final Map<String, PluginForwarding.Port> ports = new HashMap<>();
        private long revision;
        private int reloads;
        private Runnable onReload = () -> { };

        private Memory(String id, int gamePort, Map<String, String> originals) {
            this.id = id;
            this.gamePort = gamePort;
            originals.forEach((path, content) -> files.put(path, new PluginForwarding.Document(true, content, Long.toString(++revision))));
        }

        private PluginForwarding.Document document(String path) {
            return files.getOrDefault(path, new PluginForwarding.Document(false, "", ""));
        }

        @Override public String serverKey() { return id; }
        @Override public String name() { return id; }
        @Override public int serverPort() { return gamePort; }
        @Override public boolean local() { return false; }
        @Override public Ports ports() { return Ports.ALLOCATED; }
        @Override public Async<Void> secretFiles() { return Async.completed(null); }
        @Override public Async<Boolean> running() { return Async.completed(true); }
        @Override public Async<PluginForwarding.Document> observe(String path) { return Async.completed(document(path)); }
        @Override public ReProxyTarget localTarget() { return null; }

        @Override public Async<Void> reload(ReProxyIntegrations.Integration integration, String path, PluginForwarding.Document expected) {
            onReload.run();
            reloads++;
            return Async.completed(null);
        }

        @Override
        public Async<PluginForwarding.Document> mutate(String path, PluginForwarding.Document expected, String content, String operationId) {
            if (!document(path).equals(expected)) return Async.failed(new IllegalStateException("File Changed"));
            PluginForwarding.Document changed = new PluginForwarding.Document(content != null, content, Long.toString(++revision));
            files.put(path, changed);
            return Async.completed(changed);
        }

        @Override
        public Async<PluginForwarding.Port> reserve(ReProxyIntegrations.Integration integration, int desiredPort, String operationId) {
            String portId = id + ":" + integration.id();
            PluginForwarding.Port port = ports.computeIfAbsent(portId, key -> new PluginForwarding.Port(id + ".example", desiredPort, key, true, operationId));
            return Async.completed(port);
        }

        @Override
        public Async<Void> release(ReProxyIntegrations.Integration integration, PluginForwarding.Port port) {
            if (!ports.remove(port.id(), port)) return Async.failed(new IllegalStateException("Port Changed"));
            return Async.completed(null);
        }
    }
}
