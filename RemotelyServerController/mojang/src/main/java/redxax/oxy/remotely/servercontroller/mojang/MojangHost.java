package redxax.oxy.remotely.servercontroller.mojang;

import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.data.EntityDataAccessor;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import org.slf4j.Logger;
import redxax.oxy.remotely.servercontroller.MinecraftHost;
import redxax.oxy.remotely.servercontroller.ServerController;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class MojangHost implements MinecraftHost, AutoCloseable {
    private static final AtomicReference<MojangHost> ACTIVE = new AtomicReference<>();

    private final DedicatedServer server;
    private final Path root;
    private final Path state;
    private final String loader;
    private final ServerController controller;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean started;

    private MojangHost(DedicatedServer server, String loader, String filename, Logger logger) {
        this.server = server;
        this.root = server.getServerDirectory().toAbsolutePath().normalize();
        this.state = MinecraftHost.selectStateDirectory(root.resolve(".remotely-link"), root.resolve(".remotely"));
        this.loader = loader;
        this.controller = new ServerController(this, filename, logger::info);
    }

    public static MojangHost start(DedicatedServer server, String loader, String filename, Logger logger) {
        MojangHost host = null;
        try {
            host = new MojangHost(server, loader, filename, logger);
            if (!ACTIVE.compareAndSet(null, host)) {
                throw new IllegalStateException("RemotelyLink Is Already Active");
            }
            host.controller.start();
            host.started = true;
            return host;
        } catch (RuntimeException error) {
            if (host != null) {
                host.close();
            }
            logger.error("Could Not Start RemotelyLink", error);
            return null;
        }
    }

    public static void stop(MinecraftServer server) {
        MojangHost host = ACTIVE.get();
        if (host != null && host.server == server) host.close();
    }

    public static boolean handleLocalInput(DedicatedServer server, String command) {
        String input = Commands.trimOptionalPrefix(command.strip());
        String[] parts = input.split("\\s+");
        boolean settings = parts.length >= 2 && parts[0].equalsIgnoreCase("remotely") && parts[1].equalsIgnoreCase("settings");
        if (!settings && !input.equals("remotely pair")) return false;
        MojangHost host = ACTIVE.get();
        if (host == null || host.server != server || !host.started || !host.running()) {
            Bootstrap.realStdoutPrintln("RemotelyLink Is Unavailable");
            return true;
        }
        if (settings) {
            host.controller.settings(parts, message -> {
                if (host.running()) Bootstrap.realStdoutPrintln("[RemotelyLink] " + message);
            });
            return true;
        }
        host.controller.pair().whenComplete((code, failure) -> {
            if (!host.running()) {
                return;
            }
            if (failure != null) {
                Bootstrap.realStdoutPrintln("[RemotelyLink] " + failure.getMessage());
                return;
            }
            Bootstrap.realStdoutPrintln("[RemotelyLink] Pairing Code: " + code);
        });
        return true;
    }

    @Override
    public Path root() {
        return root;
    }

    @Override public Connection connection() {
        return MinecraftHost.connection(server.getLocalIp(), server.getPort());
    }

    @Override
    public Path stateDirectory() {
        return state;
    }

    @Override
    public String name() {
        Path name = root.getFileName();
        return name != null ? name.toString() : "Minecraft Server";
    }

    @Override
    public String minecraftVersion() {
        return SharedConstants.getCurrentVersion().id();
    }

    @Override
    public String loader() {
        return loader;
    }

    @Override
    public void execute(Runnable task) {
        if (!running()) {
            throw new RejectedExecutionException("Minecraft Server Is Stopping");
        }
        server.executeIfPossible(() -> {
            if (server.isSameThread() && running()) {
                task.run();
            }
        });
    }

    @Override
    public boolean command(String command) {
        String input = command.strip();
        if (input.isEmpty()) {
            return false;
        }
        CommandFeedback feedback = new CommandFeedback(server);
        CommandSourceStack source = server.createCommandSourceStack().withSource(feedback).withCallback(feedback);
        server.getCommands().performPrefixedCommand(source, input);
        return feedback.succeeded || !feedback.failed;
    }

    @Override public void stop() {
        if (!server.isSameThread()) throw new IllegalStateException("Minecraft Stop Requires The Server Thread");
        server.halt(false);
    }

    @Override
    public List<Player> players() {
        return server.getPlayerList().getPlayers().stream()
                .map(player -> new Player(player.getUUID(), player.getGameProfile().name(), MojangDimension.id(player.level().dimension())))
                .toList();
    }

    @Override public String playerData(UUID id, String name) {
        ServerPlayer player = server.getPlayerList().getPlayer(id);
        return player == null || !name.equals(player.getGameProfile().name()) ? null : new EntityDataAccessor(player).getData().toString();
    }

    @Override
    public List<World> worlds() {
        List<World> worlds = new ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            var dimension = level.dimension();
            String name = Level.OVERWORLD.equals(dimension) ? server.getWorldData().getLevelName() : MojangDimension.path(dimension);
            worlds.add(new World(MojangDimension.id(dimension), name));
        }
        return List.copyOf(worlds);
    }

    @Override
    public AutoCloseable console(Consumer<String> output) {
        return ConsoleAppender.attach(output);
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            ACTIVE.compareAndSet(this, null);
            controller.close();
        }
    }

    private boolean running() {
        return !closed.get() && server.isRunning();
    }

    private static final class CommandFeedback implements CommandSource, CommandResultCallback {
        private final DedicatedServer server;
        private boolean succeeded;
        private boolean failed;

        private CommandFeedback(DedicatedServer server) {
            this.server = server;
        }

        @Override
        public void sendSystemMessage(Component message) {
            server.sendSystemMessage(message);
        }

        @Override
        public boolean acceptsSuccess() {
            return server.acceptsSuccess();
        }

        @Override
        public boolean acceptsFailure() {
            failed = true;
            return server.acceptsFailure();
        }

        @Override
        public boolean shouldInformAdmins() {
            return server.shouldInformAdmins();
        }

        @Override
        public void onResult(boolean success, int result) {
            succeeded |= success;
            failed |= !success;
        }
    }
}
