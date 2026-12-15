package redxax.oxy.remotely.servercontroller.bukkit;

import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.event.server.ServiceUnregisterEvent;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import redxax.oxy.remotely.servercontroller.MinecraftHost;
import redxax.oxy.remotely.servercontroller.ServerController;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.logging.Level;

public final class RemotelyPlugin extends JavaPlugin implements Listener {
    private static final PrintStream LOCAL_CONSOLE = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
    private static final String SUNSCREEN = "Sunscreen";

    private static final String MENU_REQUIRED = "The Remotely Menu Requires A Compatible Sunscreen Installation";

    private Path state;
    private volatile ServerController controller;
    private volatile BukkitOwnerMenu menu;
    private boolean configured;
    private volatile String menuFailure = MENU_REQUIRED;
    private BukkitOwnerMenu.Factory attached;

    @Override
    public void onLoad() {
        Path current = getDataFolder().toPath().toAbsolutePath().normalize();
        state = MinecraftHost.selectStateDirectory(current, current.resolveSibling("RemotelyServerController"));
        Plugin sunscreen = getServer().getPluginManager().getPlugin(SUNSCREEN);
        try {
            SunscreenAddonInstall.install(this, sunscreen, state);
        } catch (IOException failure) {
            getLogger().log(Level.WARNING, "The RemotelyLink Sunscreen Addon Could Not Be Installed", failure);
        }
    }

    @Override
    public void onEnable() {
        PluginCommand command = Objects.requireNonNull(getCommand("remotely"));
        command.setExecutor((sender, ignored, label, args) -> remotely(sender, args));
        command.setTabCompleter((sender, ignored, label, args) -> menu != null && sender instanceof Player
                && sender.hasPermission(BukkitOwnerMenu.PERMISSION) && args.length == 1 && "open".startsWith(args[0].toLowerCase(Locale.ROOT))
                ? List.of("open") : List.of());
        getServer().getPluginManager().registerEvents(this, this);

        ServerController next = new ServerController(new BukkitHost(this, state), getFile().getName(), getLogger()::info);
        try {
            next.start();
        } catch (RuntimeException e) {
            try {
                next.close();
            } catch (RuntimeException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
        controller = next;
        next.whenConfigured(() -> {
            if (controller != next) return;
            configured = true;
            Plugin sunscreen = getServer().getPluginManager().getPlugin(SUNSCREEN);
            if (sunscreen != null && sunscreen.isEnabled()) enableMenu(sunscreen);
        });
    }

    @Override
    public void onDisable() {
        ServerController current = controller;
        controller = null;
        configured = false;
        disableMenu();
        if (current != null) current.close();
    }

    private boolean remotely(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player) || (args.length > 0 && (args[0].equalsIgnoreCase("pair") || args[0].equalsIgnoreCase("settings")))) {
            sender.sendMessage("Run remotely pair Or remotely settings In The Minecraft Server Terminal");
            return true;
        }
        if (args.length > 1 || (args.length == 1 && !args[0].equalsIgnoreCase("open"))) {
            player.sendMessage("Run /remotely open To Open The Remotely Menu");
            return true;
        }
        if (!player.hasPermission(BukkitOwnerMenu.PERMISSION)) {
            player.sendMessage("You Do Not Have Access To The Remotely Menu");
            return true;
        }
        BukkitOwnerMenu current = menu;
        if (current == null) player.sendMessage(menuFailure);
        else current.open(player);
        return true;
    }

    @EventHandler
    public void onServiceRegister(ServiceRegisterEvent event) {
        var registered = event.getProvider();
        if (registered.getService() == BukkitOwnerMenu.Factory.class && SUNSCREEN.equals(registered.getPlugin().getName())) enableMenu(registered.getPlugin());
    }

    @EventHandler
    public void onServiceUnregister(ServiceUnregisterEvent event) {
        if (event.getProvider().getProvider() == attached) disableMenu();
    }

    @EventHandler
    public void onPluginDisable(PluginDisableEvent event) {
        if (SUNSCREEN.equals(event.getPlugin().getName())) disableMenu();
    }

    private void enableMenu(Plugin sunscreen) {
        ServerController current = controller;
        if (!configured || current == null || menu != null) return;
        try {
            var registration = getServer().getServicesManager().getRegistrations(BukkitOwnerMenu.Factory.class).stream()
                    .filter(entry -> entry.getPlugin() == sunscreen).findFirst().orElse(null);
            if (registration == null) return;
            var factory = registration.getProvider();
            attached = factory;
            menu = factory.attach(this, sunscreen, current);
            getLogger().info("Sunscreen Client Menu Available Through /remotely");
        } catch (BukkitOwnerMenu.Incompatible incompatible) {
            menuFailure = incompatible.getMessage();
            getLogger().warning(menuFailure);
        } catch (RuntimeException | LinkageError failure) {
            getLogger().log(Level.WARNING, "The Remotely Menu Could Not Connect To Sunscreen", failure);
        }
    }

    private void disableMenu() {
        BukkitOwnerMenu current = menu;
        menu = null;
        menuFailure = MENU_REQUIRED;
        attached = null;
        if (current == null) return;
        try {
            current.close();
        } catch (RuntimeException | LinkageError failure) {
            getLogger().log(Level.WARNING, "The Remotely Menu Could Not Close Cleanly", failure);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLocalCommand(ServerCommandEvent event) {
        ServerController current = controller;
        if (current == null || event.getSender() != getServer().getConsoleSender()) return;
        String input = event.getCommand().strip();
        if (input.startsWith("/")) input = input.substring(1).stripLeading();
        String[] parts = input.split("\\s+");
        boolean settings = parts.length >= 2 && parts[1].equalsIgnoreCase("settings");
        if (!settings && (parts.length != 2 || !parts[1].equalsIgnoreCase("pair"))) return;
        if (!parts[0].equalsIgnoreCase("remotely") && !parts[0].equalsIgnoreCase("remotelylink:remotely")
                && !parts[0].equalsIgnoreCase("remotelyservercontroller:remotely")) return;

        event.setCancelled(true);
        if (settings) {
            current.settings(parts, message -> {
                if (controller == current) LOCAL_CONSOLE.println("[RemotelyLink] " + message);
            });
            return;
        }
        current.pair().whenComplete((code, failure) -> {
            if (controller != current) return;
            if (failure != null) LOCAL_CONSOLE.println("[RemotelyLink] " + failure.getMessage());
            else LOCAL_CONSOLE.println("[RemotelyLink] Pairing Code: " + code);
        });
    }
}
