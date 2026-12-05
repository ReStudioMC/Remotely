package redxax.oxy.remotely.servercontroller;

import restudio.rebase.resource.provider.ResourceCompatibilityTokens;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

public interface MinecraftHost {
    static Path selectStateDirectory(Path current, Path legacy) {
        if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS) && Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)) {
            for (String entry : List.of("controller.lock", "controller-state", "controller.db", "hosted", "enrollment", "sunscreen-addon.sha256")) {
                if (!Files.notExists(legacy.resolve(entry), LinkOption.NOFOLLOW_LINKS)) return legacy;
            }
        }
        return current;
    }

    static String bukkitLoader(String serverName) {
        String brand = ResourceCompatibilityTokens.normalize(serverName);
        return ResourceCompatibilityTokens.isPlugin(brand) ? brand : "bukkit";
    }

    static Connection connection(String bindAddress, int port) {
        String address = bindAddress == null ? "" : bindAddress.strip();
        if (address.isEmpty() || address.equals("0.0.0.0") || address.equals("::") || address.equals("[::]")
                || address.startsWith("127.") || address.equals("::1") || address.equals("[::1]")) address = "localhost";
        return new Connection(address, port);
    }

    Path root();
    Path stateDirectory();
    String name();
    String minecraftVersion();
    String loader();
    Connection connection();
    void execute(Runnable task);
    boolean command(String command);
    void stop();
    List<Player> players();
    String playerData(UUID id, String name);
    List<World> worlds();
    AutoCloseable console(Consumer<String> output);

    record Connection(String hostIp, int port) { }
    record Player(UUID id, String name, String world) { }
    record World(String id, String name) { }
}
