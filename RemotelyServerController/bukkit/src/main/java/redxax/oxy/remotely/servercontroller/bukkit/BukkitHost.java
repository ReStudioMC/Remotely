package redxax.oxy.remotely.servercontroller.bukkit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.bukkit.Server;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import redxax.oxy.remotely.servercontroller.MinecraftHost;

import java.nio.file.Path;
import java.util.List;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

final class BukkitHost implements MinecraftHost {
    private final JavaPlugin plugin;
    private final Server server;
    private final Path root = Path.of("").toAbsolutePath().normalize();
    private final Path state;
    private final String name;
    private final String version;
    private final String loader;

    BukkitHost(JavaPlugin plugin, Path state) {
        this.plugin = plugin;
        server = plugin.getServer();
        this.state = state;
        name = root.getFileName() == null ? server.getName() : root.getFileName().toString();
        version = minecraftVersion(server);
        loader = MinecraftHost.bukkitLoader(server.getName());
    }

    private static String minecraftVersion(Server server) {
        String version = server.getBukkitVersion().split("\\.build\\.|-R[0-9]", 2)[0];
        if (version.matches("[0-9]+\\.[0-9]+(?:\\.[0-9]+)?(?:-(?:snapshot|pre|rc)-?[0-9]+)?")) return version;
        try {
            if (server.getClass().getMethod("getMinecraftVersion").invoke(server) instanceof String actual && !actual.isBlank()) return actual;
        } catch (ReflectiveOperationException unavailable) { }
        return version;
    }

    @Override
    public Path root() {
        return root;
    }

    @Override
    public Path stateDirectory() {
        return state;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String minecraftVersion() {
        return version;
    }

    @Override
    public String loader() {
        return loader;
    }

    @Override public Connection connection() {
        return MinecraftHost.connection(server.getIp(), server.getPort());
    }

    @Override
    public void execute(Runnable task) {
        try {
            server.getScheduler().runTask(plugin, () -> {
                if (plugin.isEnabled()) task.run();
            });
        } catch (IllegalPluginAccessException e) {
            throw new RejectedExecutionException("RemotelyLink Is Disabled", e);
        }
    }

    @Override
    public boolean command(String command) {
        String input = command.strip();
        if (input.startsWith("/")) input = input.substring(1).stripLeading();
        return !input.isEmpty() && server.dispatchCommand(server.getConsoleSender(), input);
    }

    @Override public void stop() { server.shutdown(); }

    @Override
    public List<MinecraftHost.Player> players() {
        return server.getOnlinePlayers().stream()
            .map(player -> new MinecraftHost.Player(player.getUniqueId(), player.getName(), player.getWorld().getKey().toString()))
            .toList();
    }

    @Override public String playerData(UUID id, String name) {
        var player = server.getPlayer(id);
        if (player == null || !name.equals(player.getName())) return null;
        String nativeData = player.getAsString();
        if (nativeData != null && !nativeData.isBlank()) return nativeData;
        var position = player.getLocation();
        var inventory = player.getInventory();
        StringJoiner items = new StringJoiner(",", "[", "]");
        appendItems(items, inventory.getStorageContents(), 0);
        appendItems(items, inventory.getArmorContents(), 100);
        appendItems(items, new ItemStack[] { inventory.getItemInOffHand() }, -106);
        StringJoiner enderChest = new StringJoiner(",", "[", "]");
        appendItems(enderChest, player.getEnderChest().getContents(), 0);
        StringJoiner effects = new StringJoiner(",", "[", "]");
        for (var effect : player.getActivePotionEffects()) {
            effects.add("{id:\"" + effect.getType().getKey() + "\",amplifier:" + effect.getAmplifier() + ",duration:" + effect.getDuration()
                    + ",ambient:" + (effect.isAmbient() ? 1 : 0) + "b,show_particles:" + (effect.hasParticles() ? 1 : 0) + "b,show_icon:" + (effect.hasIcon() ? 1 : 0) + "b}");
        }
        return "{Health:" + player.getHealth() + "d,AbsorptionAmount:" + player.getAbsorptionAmount() + "d,foodLevel:" + player.getFoodLevel()
                + ",foodSaturationLevel:" + player.getSaturation() + "f,XpLevel:" + player.getLevel() + ",XpP:" + player.getExp() + "f,XpTotal:" + player.getTotalExperience()
                + ",SelectedItemSlot:" + inventory.getHeldItemSlot() + ",playerGameType:" + player.getGameMode().getValue()
                + ",Pos:[" + position.getX() + "d," + position.getY() + "d," + position.getZ() + "d],Rotation:[" + position.getYaw() + "f," + position.getPitch() + "f]"
                + ",Dimension:\"" + player.getWorld().getKey() + "\",flying:" + (player.isFlying() ? 1 : 0) + "b,FallFlying:" + (player.isGliding() ? 1 : 0)
                + "b,Inventory:" + items + ",EnderItems:" + enderChest + ",active_effects:" + effects + "}";
    }

    private static void appendItems(StringJoiner values, ItemStack[] items, int firstSlot) {
        for (int index = 0; index < items.length; index++) {
            ItemStack item = items[index];
            if (item == null || item.getType().isAir()) continue;
            values.add("{id:\"" + item.getType().getKey() + "\",count:" + item.getAmount() + ",Slot:" + (firstSlot + index) + "b}");
        }
    }

    @Override
    public List<World> worlds() {
        return server.getWorlds().stream()
            .map(world -> new World(world.getKey().toString(), world.getName()))
            .toList();
    }

    @Override
    public AutoCloseable console(Consumer<String> output) {
        Logger logger = (Logger) LogManager.getRootLogger();
        ConsoleAppender appender = new ConsoleAppender(output);
        appender.start();
        logger.addAppender(appender);
        return () -> {
            logger.removeAppender(appender);
            appender.stop();
        };
    }

    private static final class ConsoleAppender extends AbstractAppender {
        private final PatternLayout layout;
        private final Consumer<String> output;

        ConsoleAppender(Consumer<String> output) {
            this(PatternLayout.newBuilder()
                .withPattern("%maxLen{[%d{HH:mm:ss} %level]: %msg%n%throwable}{8192}")
                .withAlwaysWriteExceptions(false)
                .build(), output);
        }

        private ConsoleAppender(PatternLayout layout, Consumer<String> output) {
            super("RemotelyLink", null, layout, true, Property.EMPTY_ARRAY);
            this.layout = layout;
            this.output = output;
        }

        @Override
        public void append(LogEvent event) {
            layout.toSerializable(event).lines().limit(64).forEach(output);
        }
    }
}
