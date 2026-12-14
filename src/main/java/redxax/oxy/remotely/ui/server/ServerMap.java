package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.packcontent.ServerPackContent;
import redxax.oxy.remotely.ui.widgets.management.LiveMapScene;
import redxax.oxy.remotely.ui.widgets.management.MapPlayerModel;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapPlayer;
import restudio.rebase.ui.worldmap.WorldMapPlayerProvider;
import restudio.rebase.ui.worldmap.WorldMapScreen;
import restudio.rebase.ui.worldmap.WorldMapSource;
import restudio.rebase.ui.worldmap.WorldMapViewport;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.IconButton;

import java.util.List;
import java.util.function.Consumer;

class ServerMap extends WorldMapScreen {
    WorldHistoryNavigation.MapKey key;
    String liveServer;
    Object authority;
    long dimensionRequest;
    private final Object server;
    private MapRoster mapRoster;
    private IconButton layers;
    private final MapCamera camera = new MapCamera(this::viewport, false);
    private ServerPackContent.Lease pack;

    ServerMap(Screen parent, WorldMapSource source, String world, Consumer<MinecraftPlayerLocation> selected) {
        super(parent, source, world, selected);
        server = source.instance();
        enableNavigation();
    }

    void bindPack(ServerScreenHost host, Object target, String serverId) {
        pack = ServerPackContent.acquire(host, target, serverId);
        setMinecraftRenderScope(pack.scope());
    }

    @Override public void removed() {
        setMinecraftRenderScope(null);
        if (pack != null) pack.close();
        pack = null;
        super.removed();
    }

    void displayDimension(String name, PlayerManagementScreen.WorldMapComposition next) {
        switchMap(next.source(server, name, null), name);
    }

    @Override public void onSuspended() {
        dimensionRequest++;
        super.onSuspended();
    }

    @Override protected boolean hasPlayers() { return server != null || super.hasPlayers(); }

    @Override protected boolean canInspectBlocks() { return true; }

    @Override protected void inspectBlock(int x, int y, int z, String state, boolean exact) {
        if (MapContainerInspection.supported(state)) {
            MapContainerInspection.notice(exact ? "Connect To ReSync To View Live Container Contents" : "Zoom In To Select A Single Block");
        }
    }

    @Override protected Async<List<MinecraftPlayerLocation>> locations(WorldMapPlayerProvider provider) {
        if (server == null) return super.locations(provider);
        if (!WorldHistoryNavigation.playerAccess(server)) {
            suspendPlayers();
            return Async.completed(List.of());
        }
        if (mapRoster == null) mapRoster = new MapRoster(server, !provider.suppliesSaved());
        return mapRoster.locations(provider);
    }

    @Override protected boolean mapOverlayEnabled() {
        return server != null && WorldHistoryNavigation.playerAccess(server);
    }

    @Override protected WorldMapViewport.Overlay createMapOverlay() {
        return new LiveMapScene(() -> mapRoster == null ? null : mapRoster.controller(), () -> null, this::minecraftRenderScope);
    }

    @Override public void init() {
        super.init();
        if (layers == null) {
            layers = new IconButton.Builder().imagePath("settings.png").size(18, 18).hint("3D Layers")
                    .onClick(() -> MapLayers.show(layers, features())).build();
        }
        addMapAction(layers);
        cameraActions(camera.buttons);
    }

    @Override public void render(IDrawContext context, int mouseX, int mouseY, float delta) {
        if (camera.active()) {
            if (!mapOverlayEnabled()) camera.stop();
            else camera.update();
        }
        super.render(context, mouseX, mouseY, delta);
    }

    @Override protected WorldMapPlayer createPlayer(MinecraftPlayerLocation player) {
        return mapRoster == null ? super.createPlayer(player) : new MapPlayerModel(player, mapRoster::controller);
    }

    @Override protected void suspendPlayers() {
        if (mapRoster != null) mapRoster.close();
        mapRoster = null;
    }

    void watchPlayer(MinecraftPlayerLocation location, PlayerManagerController controller) {
        if (mapOverlayEnabled()) camera.open(location, controller, this);
    }

    @Override protected boolean selectPlayer(MinecraftPlayerLocation location) {
        if (server == null) return super.selectPlayer(location);
        Runnable manage = () -> WorldHistoryNavigation.openPlayer(this, server, location.uuid(), location.name());
        var controller = mapRoster == null ? null : mapRoster.controller();
        if (!location.online() || controller == null || !controller.isReSyncPlayerManagementAvailable() || !mapOverlayEnabled()) {
            manage.run();
            return true;
        }
        var target = viewport();
        ContextMenuWidget[] menu = new ContextMenuWidget[1];
        menu[0] = new ContextMenuWidget.Builder(this)
                .onClose(() -> remove(menu[0]))
                .addIconItem("Player View", "video.png", () -> {
                    if (target == viewport()) watchPlayer(location, controller);
                }, "Watch " + location.name() + " In Their World")
                .addIconItem("Manage Player", "person.png", manage, "Open " + location.name() + " In Player Management")
                .build();
        addDrawableChild(menu[0]);
        menu[0].show(mouseX, mouseY);
        return true;
    }
}
