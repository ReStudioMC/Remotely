package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.collaboration.CollaborationReSyncTransport;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.FlowManagerUiAdapter;
import redxax.oxy.remotely.data.flow.ReSyncWorldMapDataProvider;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import restudio.rebase.ui.worldmap.WorldMapScreen;
import restudio.rescreen.config.Config;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.util.Objects;
import java.util.UUID;

public final class WorldHistoryNavigation {
    private static final UUID NO_PLAYER = UUID.fromString("00000000-0000-0000-0000-000000000000");
    record MapKey(Object server, String dimension, FlowManager manager) {}

    private WorldHistoryNavigation() {}

    public static WorldMapScreen openMap(Screen parent, Object server, String world, FlowManager manager, String serverId) {
        var runtime = FlowManagerUiAdapter.forHost(host(manager));
        return openMap(parent, server, world, manager, serverId, runtime::worldMapSource);
    }

    public static WorldMapScreen openMap(Screen parent, Object server, String world, FlowManager manager, String serverId,
                                         PlayerManagementScreen.WorldMapComposition composition) {
        return openMap(parent, server, world, manager, serverId, null, composition);
    }

    public static WorldMapScreen openMap(Screen parent, Object server, String world, FlowManager manager, String serverId,
                                         String dimensionId, PlayerManagementScreen.WorldMapComposition composition) {
        String dimension = world == null || world.isBlank() ? "world" : world;
        MapKey key = new MapKey(serverKey(server, serverId, manager), dimensionId == null ? dimension : dimensionId, manager);
        ApplicationHost application = host(manager);
        Object authority = FlowManagerUiAdapter.forHost(application).worldMapAuthority(server);
        ScreenManager screens = ScreenManager.getInstance();
        String liveServer = manager == null || serverId == null ? "" : serverId.trim();
        CollaborationGuestTarget pending = manager != null && liveServer.isBlank() && dimensionId != null
                && key.server() instanceof CollaborationGuestTarget guest && guest.capabilities().action("resync.open").available() ? guest : null;
        ServerMap replaced = null;
        ServerMap existing = null;
        for (Screen screen : screens.getOpenScreens()) {
            if (!(screen instanceof ServerMap map) || map.key == null || map.key.manager() != manager
                    || !Objects.equals(map.key.server(), key.server())) continue;
            if (existing == null || map.key.equals(key)) existing = map;
            if (map == parent) {
                existing = map;
                break;
            }
        }
        if (existing != null && (existing == parent && screens.isScreenActive(existing) || screens.focusScreen(existing))) {
            if (Objects.equals(authority, existing.authority) && liveServer.equals(existing.liveServer)) {
                existing.dimensionRequest++;
                if (!key.equals(existing.key)) {
                    existing.displayDimension(dimension, composition);
                    existing.key = key;
                }
                if (pending != null && existing instanceof HistoryMap history) connect(history, pending, manager);
                return existing;
            }
            replaced = existing;
        }
        Screen destination = replaced == null ? parent : replaced.closeDestinationPreview();
        ServerMap map = liveServer.isBlank() && pending == null
                ? new ServerMap(destination, composition.source(server, dimension, null), dimension, null)
                : new HistoryMap(destination, server, dimension, manager, liveServer, composition, null, new ReSyncWorldMapDataProvider(manager, liveServer));
        map.key = key;
        map.liveServer = liveServer;
        map.authority = authority;
        RemotelyClient client = manager == null ? RemotelyClient.INSTANCE : manager.getClient();
        if (application != null && client != null && !liveServer.isBlank()) map.bindPack(application.serverScreenHost(client), server, liveServer);
        if (replaced == null) show(application, parent, map);
        else screens.replaceScreen(replaced, map);
        if (pending != null && map instanceof HistoryMap history) connect(history, pending, manager);
        return map;
    }

    private static void connect(HistoryMap map, CollaborationGuestTarget guest, FlowManager manager) {
        RemotelyClient client = manager.getClient();
        CollaborationReSyncTransport.ensure(guest, manager, client.getComposition().scheduler()).thenRun(() -> client.getHost().execute(() -> {
            if (!map.liveServer.isBlank() || !guest.active() || !guest.worldMapAvailable() || guest(guest.view(), manager) != guest) return;
            var token = guest.reSyncConnection(manager);
            if (token != null && manager.isCurrentServerConnection(token)) map.connect(client.getHost().serverScreenHost(client), token.serverId());
        }));
    }

    static void openHistoryDimension(HistoryMap owner, Object server, String world, FlowManager manager, String serverId,
                                      PlayerManagementScreen.WorldMapComposition composition, UUID actor) {
        CollaborationGuestTarget guest = CollaborationComposition.isGuest(server) ? guest(server, manager) : null;
        if (CollaborationComposition.isGuest(server)) {
            if (guest == null || !guest.mapAccess().available()) {
                new Notification("World Map Access Unavailable", Notification.Type.WARN);
                return;
            }
            RemotelyClient client = manager.getClient();
            ScreenManager screens = ScreenManager.getInstance();
            long ticket = ++owner.dimensionRequest;
            CollaborationComposition.openWorldMap(owner, client, guest, world,
                    () -> screens.isScreenActive(owner) && ticket == owner.dimensionRequest)
                    .whenComplete((map, failure) -> client.getHost().execute(() -> {
                        if (map != owner && map instanceof HistoryMap history && screens.isScreenActive(map)) history.showHistory(actor);
                        else if (failure != null && screens.isScreenActive(owner) && ticket == owner.dimensionRequest) {
                            Notification.error("World Map Unavailable", failure);
                        }
                    }));
        } else if (openMap(owner, server, world, manager, serverId, composition) instanceof HistoryMap history && history != owner) {
            history.showHistory(actor);
        }
    }

    static boolean playerAccess(Object server) {
        if (!CollaborationComposition.isGuest(server)) return true;
        CollaborationGuestTarget guest = guest(server, null);
        return guest != null && guest.active() && guest.capabilities().action("players.list").available();
    }

    public static void openPlayer(Screen parent, Object server, UUID id, String name) {
        openPlayer(parent, server, id, name, null);
    }

    public static boolean openPlayer(Screen parent, Object server, UUID id, String name, String route) {
        if (server == null || id == null && !serverSummary(route)) return false;
        if (!playerAccess(server)) {
            new Notification("Player Data Unavailable", "This Session Does Not Have Player Access", Notification.Type.WARN);
            return false;
        }
        PlayerManagerController controller = PlayerManagerController.getOrCreate(server);
        UnifiedPlayer player = controller.getOnlinePlayers().stream().filter(value -> id == null || id.equals(value.getUuid())).findFirst()
                .orElseGet(() -> new UnifiedPlayer(id == null ? NO_PLAYER : id, name == null ? "" : name));
        return openPlayer(parent, controller, player, route);
    }

    public static void openPlayer(Screen parent, PlayerManagerController controller, UnifiedPlayer player) {
        openPlayer(parent, controller, player, null);
    }

    public static boolean openPlayer(Screen parent, PlayerManagerController controller, UnifiedPlayer player, String route) {
        if (focusPlayer(controller, player.getUuid(), route)) return true;
        if (!serverSummary(route)) {
            controller.requestPlayerDossier(player.getUuid());
        }
        ScreenManager screens = ScreenManager.getInstance();
        for (Screen open : screens.getOpenScreens()) {
            if (!(open instanceof PlayerManagementScreen management) || !management.accepts(controller)) continue;
            if (screens.focusScreen(management)) return management.navigateRoute(route == null ? player.getUuid() + ":overview" : route);
        }
        PlayerManagementScreen screen = new PlayerManagementScreen(player, controller, parent);
        if (route != null && !screen.navigateRoute(route)) return false;
        show(host(null), parent, screen);
        return true;
    }

    static boolean focusPlayer(PlayerManagerController controller, UUID player, String route) {
        ScreenManager screens = ScreenManager.getInstance();
        boolean summary = serverSummary(route);
        for (Screen screen : screens.getOpenScreens()) {
            if (!(screen instanceof PlayerManagementScreen management) || !management.matches(controller, player, summary)) continue;
            if (route != null && !management.navigateRoute(route)) continue;
            if (screens.focusScreen(management)) {
                if (route == null) management.revealPlayer();
                return true;
            }
        }
        return false;
    }

    private static Object serverKey(Object server, String id, FlowManager manager) {
        if (CollaborationComposition.isGuest(server)) {
            CollaborationGuestTarget guest = guest(server, manager);
            return guest == null ? server : guest;
        }
        return id == null || id.isBlank() ? server : id.trim();
    }

    private static boolean serverSummary(String route) {
        return route != null && (route.equals("server") || route.startsWith("server:"));
    }

    private static CollaborationGuestTarget guest(Object server, FlowManager manager) {
        RemotelyClient client = RemotelyClient.INSTANCE;
        ApplicationHost host = host(manager);
        return client == null || host == null ? null : host.serverScreenHost(client).collaborationGuest(server);
    }

    private static ApplicationHost host(FlowManager manager) {
        if (manager != null) return manager.getApplicationHost();
        RemotelyClient client = RemotelyClient.INSTANCE;
        return client == null ? ApplicationHostRegistry.current() : client.getHost();
    }

    private static void show(ApplicationHost host, Screen parent, Screen screen) {
        ScreenManager screens = ScreenManager.getInstance();
        if (!Config.desktopMode && screens.isScreenActive(parent) && parent.isNavigationEnabled()) screens.navigate(parent, screen);
        else if (host == null) screens.setScreen(screen);
        else host.setScreen(screen);
    }
}
