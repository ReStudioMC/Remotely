package redxax.oxy.remotely.servercontroller.bukkit;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import redxax.oxy.remotely.servercontroller.ServerController;

public interface BukkitOwnerMenu extends AutoCloseable {
    String PERMISSION = "remotely.sunscreen.open";

    void open(Player player);

    @Override
    void close();

    final class Incompatible extends IllegalStateException {
        public Incompatible(String message, Throwable cause) {
            super(message, cause);
        }
    }

    interface Factory {
        BukkitOwnerMenu attach(JavaPlugin plugin, Plugin sunscreen, ServerController controller);
    }
}
