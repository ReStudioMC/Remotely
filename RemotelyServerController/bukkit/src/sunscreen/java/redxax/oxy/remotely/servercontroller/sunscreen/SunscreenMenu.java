package redxax.oxy.remotely.servercontroller.sunscreen;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import me.combimagnetron.sunscreen.SunscreenLibrary;
import me.combimagnetron.shaded.packetevents.api.PacketEvents;
import me.combimagnetron.shaded.packetevents.api.manager.server.ServerVersion;
import me.combimagnetron.shaded.packetevents.api.protocol.player.ClientVersion;
import me.combimagnetron.sunscreen.neo.ActiveMenu;
import me.combimagnetron.sunscreen.neo.ClientActiveMenu;
import me.combimagnetron.sunscreen.user.SunscreenUser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.EventPriority;
import org.bukkit.permissions.Permissible;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import redxax.oxy.remotely.servercontroller.PlayerControllerSession;
import redxax.oxy.remotely.servercontroller.PlayerControllerSession.Scope;
import redxax.oxy.remotely.servercontroller.ServerController;
import redxax.oxy.remotely.servercontroller.bukkit.BukkitOwnerMenu;
import restudio.rebase.capability.WorldMapCapabilities;
import restudio.rebase.settings.MinecraftPropertySettings;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.stream.Collectors;

public final class SunscreenMenu implements BukkitOwnerMenu, Listener {
    private static final String RUNTIME_PERMISSION = "sunscreen.runtime";
    private static final String PREFIX = "remotely.sunscreen.";
    private static final List<Grant> GRANTS = List.of(
        new Grant(PREFIX + "server.state", List.of("server.state")),
        new Grant(PREFIX + "settings.read", List.of(MinecraftPropertySettings.READ)),
        new Grant(PREFIX + "settings.save", List.of(MinecraftPropertySettings.SAVE)),
        new Grant(PREFIX + "players.list", List.of("players.list")),
        new Grant(PREFIX + "terminal.view", List.of("terminal.view")),
        new Grant(PREFIX + "terminal.command", List.of("terminal.sendCommand")),
        new Grant(PREFIX + "file.list", List.of("file.list")),
        new Grant(PREFIX + "file.read", List.of("file.read")),
        new Grant(PREFIX + "file.write", List.of("file.write")),
        new Grant(PREFIX + "file.create", List.of("file.create")),
        new Grant(PREFIX + "file.delete", List.of("file.delete")),
        new Grant(PREFIX + "file.move", List.of("file.move")),
        new Grant(PREFIX + "worldmap.read", List.of(WorldMapCapabilities.CATALOG_ID, WorldMapCapabilities.SURFACE_BATCH_ID, WorldMapCapabilities.SECTION_RANGE_ID)),
        new Grant(PREFIX + "resources.read", PlayerControllerSession.RESOURCE_READ),
        new Grant(PREFIX + "resources.install", PlayerControllerSession.RESOURCE_INSTALL)
    );

    private final JavaPlugin plugin;
    private final ServerController controller;
    private final SunscreenLibrary<?, ?, ?> library;
    private final PresentationLoader presentations;
    private final CompanionPack packs;
    private final VanillaAssets assets;
    private final List<AutoCloseable> resources = new ArrayList<>();
    private final Map<UUID, Connection> connections = new ConcurrentHashMap<>();
    private volatile boolean closed;

    private record Grant(String permission, List<String> actions) { }

    private record Access(Set<Grant> granted) {
        Access(Permissible player) {
            this(GRANTS.stream().filter(grant -> player.hasPermission(grant.permission())).collect(Collectors.toUnmodifiableSet()));
        }

        List<Scope> scopes() {
            return List.of(new Scope("/", true, granted.stream().flatMap(grant -> grant.actions().stream()).toList()));
        }

        boolean current(Permissible player) {
            for (Grant grant : GRANTS) if (granted.contains(grant) != player.hasPermission(grant.permission())) return false;
            return true;
        }
    }

    private SunscreenMenu(JavaPlugin plugin, ServerController controller, SunscreenLibrary<?, ?, ?> library) throws IOException {
        this.plugin = plugin;
        this.controller = controller;
        this.library = library;
        try {
            presentations = new PresentationLoader(controller.stateDirectory().resolve("presentation"));
            own(() -> Thread.ofVirtual().name("Remotely Presentation Cleanup").start(() -> release(presentations)));
            assets = own(new VanillaAssets(plugin, controller.stateDirectory()));
            packs = own(CompanionPack.attach(plugin, controller.origin()));
            own(new MenuPackets(id -> {
                Connection session = connections.get(id);
                return session != null && session.connected.get() ? session.input : null;
            }));
        } catch (RuntimeException | IOException | LinkageError failure) {
            resources.reversed().forEach(this::release);
            throw failure;
        }
    }

    private <T extends AutoCloseable> T own(T resource) {
        resources.add(resource);
        return resource;
    }

    private void release(AutoCloseable resource) {
        if (resource == null) return;
        try {
            resource.close();
        } catch (Exception | LinkageError failure) {
            plugin.getLogger().log(Level.WARNING, "The Remotely Menu Could Not Close Cleanly", failure);
        }
    }

    @Override
    public void open(Player player) {
        if (closed) return;
        if (!plugin.getServer().getOnlineMode()) {
            player.sendMessage("The Remotely Menu Requires An Online Mode Server");
            return;
        }
        if (!permitted(player)) {
            player.sendMessage("You Need RemotelyLink And Sunscreen Runtime Access To Open This Menu");
            return;
        }
        if (PacketEvents.getAPI().getServerManager().getVersion().isOlderThan(ServerVersion.V_26_3)
                || PacketEvents.getAPI().getPlayerManager().getClientVersion(player).isOlderThan(ClientVersion.V_26_3)) {
            player.sendMessage("The Remotely Menu Requires Minecraft 26.3 Or Later");
            return;
        }
        if (player.getGameMode() == GameMode.SPECTATOR) {
            player.sendMessage("Leave Spectator Mode To Open Remotely");
            return;
        }
        UUID id = player.getUniqueId();
        if (!player.isOnline() || plugin.getServer().getPlayer(id) != player) return;
        SunscreenUser<?> user = library.users().user(id).orElse(null);
        if (user == null || user.platformSpecificPlayer() != player) {
            player.sendMessage("Sunscreen Has Not Finished Loading Your Player Session");
            return;
        }
        Access permissions = new Access(player);
        if (permissions.granted().isEmpty()) {
            player.sendMessage("You Have No RemotelyLink Permissions");
            return;
        }
        Connection previous = connections.get(id);
        boolean packReady = packs.ready(player);
        if (!packReady && previous != null && previous.connected.get() && previous.tick == null && previous.player == player
                && previous.user == user && previous.permissions.equals(permissions)) return;
        if (previous != null) previous.close();

        Connection current = new Connection(id, player, user, permissions);
        connections.put(id, current);
        try {
            current.prepare();
            if (packReady) current.activate();
            else packs.open(player, current::activate, current::close);
        } catch (RuntimeException | LinkageError failure) {
            current.close();
            if (failure instanceof SecurityException) {
                player.sendMessage("Pair RemotelyLink And Enable Sharing In ReStudio To Open The Remotely Menu");
            } else {
                player.sendMessage("The Remotely Menu Could Not Open");
                plugin.getLogger().log(Level.WARNING, "The Remotely Menu Could Not Open", failure);
            }
        }
    }

    private static boolean permitted(Player player) {
        return player.hasPermission(PERMISSION) && player.hasPermission(RUNTIME_PERMISSION);
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Connection current = connections.get(event.getPlayer().getUniqueId());
        if (current != null && current.player == event.getPlayer()) current.close();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        Connection current = connections.get(event.getPlayer().getUniqueId());
        if (current != null && current.player == event.getPlayer()) current.close();
    }

    @Override
    public void close() {
        closed = true;
        HandlerList.unregisterAll(this);
        connections.values().forEach(Connection::close);
        resources.reversed().forEach(this::release);
    }

    private final class Connection implements AutoCloseable {
        private final UUID id;
        private final UUID world;
        private final Player player;
        private final SunscreenUser<?> user;
        private final Access permissions;
        private final AtomicBoolean connected = new AtomicBoolean(true);
        private final ActiveMenu previous;
        private volatile ClientActiveMenu menu;
        private volatile MenuInput input;
        private PlayerControllerSession access;
        private PlayerPresentation app;
        private MenuPointer pointer;
        private ReScreenTransport transport;
        private ScheduledTask tick;

        private Connection(UUID id, Player player, SunscreenUser<?> user, Access permissions) {
            this.id = id;
            this.world = player.getWorld().getUID();
            this.player = player;
            this.user = user;
            this.permissions = permissions;
            previous = user.session() == null ? null : user.session().menu();
        }

        private boolean authorized() {
            if (closed || !connected.get() || !player.isOnline() || plugin.getServer().getPlayer(id) != player || !permitted(player)
                    || !world.equals(player.getWorld().getUID()) || !packs.ready(player) || player.getGameMode() == GameMode.SPECTATOR) return false;
            return permissions.current(player) && access.active();
        }

        private boolean ownsMenu() {
            if (!connected.get() || menu == null) return false;
            var session = user.session();
            return session != null && session.menu() == menu;
        }

        private void prepare() {
            access = controller.openPlayer(id, connected::get, permissions.scopes());
            app = new PlayerPresentation(presentations, new PlayerSessionBridge(access, controller.name(), controller.minecraftVersion(), controller.loader(), assets, this::openBrowser));
        }

        private boolean openBrowser(String url) {
            if (!connected.get() || !plugin.isEnabled()) return false;
            try {
                return player.getScheduler().execute(plugin, () -> {
                    if (authorized() && ownsMenu()) player.sendMessage(Component.text(url, NamedTextColor.AQUA).clickEvent(ClickEvent.openUrl(url)));
                }, null, 1);
            } catch (IllegalPluginAccessException disabled) {
                return false;
            }
        }

        private void activate() {
            if (!authorized()) {
                close();
                return;
            }
            try {
                tick = player.getScheduler().runAtFixedRate(plugin, task -> update(), () -> finish(false), 1, 1);
                if (tick == null) close();
            } catch (RuntimeException | LinkageError failure) {
                close();
                player.sendMessage("The Remotely Menu Could Not Open");
                plugin.getLogger().log(Level.WARNING, "The Remotely Menu Could Not Open", failure);
            }
        }

        private void update() {
            try {
                var session = user.session();
                ActiveMenu showing = session == null ? null : session.menu();
                if (!authorized() || showing != (menu == null ? previous : menu)) {
                    close();
                    return;
                }
                if (input != null) {
                    input.openEditor();
                    pointer.update(input.typing());
                }
                if (app.ready()) {
                    PlayerPresentation.Frame frame = app.take();
                    if (frame == null) {
                        close();
                        return;
                    }
                    if (menu == null) {
                        menu = ClientActiveMenu.menu(user, () -> finish(true)).effect("remotely_rescreen");
                        menu.open();
                        input = new MenuInput(menu, frame.app(), player.getInventory().getHeldItemSlot());
                        MenuHotbar.show(user);
                        library.intermediate().outline().style(user, "hidden");
                        pointer = new MenuPointer(menu);
                        transport = new ReScreenTransport(player);
                    }
                    app.request(input, transport);
                }
            } catch (RuntimeException | LinkageError failure) {
                close();
                player.sendMessage("The Remotely Menu Could Not Update");
                plugin.getLogger().log(Level.WARNING, "The Remotely Menu Could Not Update", failure);
            }
        }

        private void finish(boolean restore) {
            if (!connected.compareAndSet(true, false)) return;
            connections.remove(id, this);
            if (tick != null) tick.cancel();
            if (access != null) Thread.ofVirtual().name("Remotely Player Access Cleanup").start(() -> release(access));
            MenuInput currentInput = input;
            if (currentInput != null) release(() -> onPlayer(currentInput::closeEditor, false));
            release(app);
            release(transport);
            release(pointer);
            if (restore && menu != null) release(() -> onPlayer(this::restoreEffect, true));
        }

        private void restoreEffect() {
            if (user.session() == null && player.isOnline() && !player.postEffects().values().isEmpty()) player.postEffects().update();
        }

        private void onPlayer(Runnable action, boolean defer) {
            if (!defer && Bukkit.isOwnedByCurrentRegion(player)) {
                action.run();
                return;
            }
            Plugin owner = plugin.isEnabled() ? plugin : (Plugin) library.plugin();
            try {
                if (owner.isEnabled()) player.getScheduler().execute(owner, action, null, 1);
            } catch (IllegalPluginAccessException disabled) {
                if (owner.isEnabled()) throw disabled;
            }
        }

        @Override
        public void close() {
            boolean owned = ownsMenu();
            finish(false);
            if (owned) release(() -> onPlayer(() -> {
                var active = user.session();
                if (active == null || active.menu() != menu) return;
                try {
                    menu.close();
                } finally {
                    restoreEffect();
                }
            }, false));
        }
    }

    public static final class Factory implements BukkitOwnerMenu.Factory {
        @Override
        public BukkitOwnerMenu attach(JavaPlugin plugin, Plugin sunscreen, ServerController controller) {
            ClientMenuApi.require(sunscreen.getClass().getClassLoader());
            SunscreenLibrary<?, ?, ?> library = SunscreenLibrary.library();
            if (library == null || library.plugin() != sunscreen) throw new IllegalStateException("The Sunscreen client runtime is unavailable");
            try {
                SunscreenMenu menu = new SunscreenMenu(plugin, controller, library);
                try {
                    plugin.getServer().getPluginManager().registerEvents(menu, plugin);
                    return menu;
                } catch (RuntimeException | LinkageError failure) {
                    menu.close();
                    throw failure;
                }
            } catch (IOException failure) {
                throw new IllegalStateException("The Sunscreen presentation is unavailable", failure);
            }
        }
    }
}
