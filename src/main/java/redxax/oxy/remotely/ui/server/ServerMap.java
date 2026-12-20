package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.packcontent.ServerPackContent;
import redxax.oxy.remotely.ui.widgets.management.LiveMapScene;
import redxax.oxy.remotely.ui.widgets.management.MapPlayerModel;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.ui.widgets.management.PlayerMapDetails;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapPlayer;
import restudio.rebase.ui.worldmap.WorldMapPlayerProvider;
import restudio.rebase.ui.worldmap.WorldMapScreen;
import restudio.rebase.ui.worldmap.WorldMapSource;
import restudio.rebase.ui.worldmap.WorldMapViewport;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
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
    private PlayerMapDetails details;
    private MapCard playerCard;
    private boolean online;
    private long pressedAt;
    private double pressedX, pressedY;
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
        clearPlayer();
        setMinecraftRenderScope(null);
        if (pack != null) pack.close();
        pack = null;
        super.removed();
    }

    void displayDimension(String name, PlayerManagementScreen.WorldMapComposition next) {
        switchMap(next.source(server, name, null), name);
    }

    @Override public void onSuspended() {
        clearPlayer();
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
        clearPlayer();
        dismissMapContainer();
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
        if (viewport().trackedPlayer() != null) updatePlayer();
        else if (playerCard != null) clearPlayer();
    }

    @Override protected WorldMapPlayer createPlayer(MinecraftPlayerLocation player) {
        return mapRoster == null ? super.createPlayer(player) : new MapPlayerModel(player, mapRoster::controller);
    }

    @Override protected void suspendPlayers() {
        clearPlayer();
        if (mapRoster != null) mapRoster.close();
        mapRoster = null;
    }

    void watchPlayer(MinecraftPlayerLocation location, PlayerManagerController controller) {
        if (!mapOverlayEnabled()) return;
        clearPlayer();
        dismissMapContainer();
        camera.open(location, controller, this);
    }

    int cardTop() { return mapTop(); }

    void dismissMapContainer() {}

    boolean clearPlayer() {
        boolean selected = viewport().trackedPlayer() != null || playerCard != null;
        pressedAt = 0;
        viewport().track(null);
        if (details != null) details.close();
        if (playerCard != null) playerCard.close();
        details = null;
        playerCard = null;
        if (selected) {
            targetPanX = panX;
            targetPanY = panY;
            FrameSchedule.request();
        }
        return selected;
    }

    private void updatePlayer() {
        if (!hasPlayers() || !features().players || !WorldHistoryNavigation.playerAccess(server)) {
            clearPlayer();
            return;
        }
        var controller = mapRoster == null ? null : mapRoster.controller();
        if (controller == null) return;
        var target = viewport().trackedPlayer();
        if (details == null || online != target.online()) {
            if (details != null) details.close();
            if (playerCard != null) playerCard.close();
            online = target.online();
            String title = target.name() + (online ? "" : " • Offline");
            var panel = MapCard.panel(title, 206, this::clearPlayer);
            details = new PlayerMapDetails(panel, target, controller, () -> {
                var player = viewport().trackedPlayer();
                if (player != null) watchPlayer(player, controller);
            }, this::managePlayer);
            playerCard = new MapCard(this, details.panel());
        }
        details.sync(online && mapOverlayEnabled() && controller.isReSyncPlayerManagementAvailable());
        playerCard.place(viewport().playerScreen(target), viewport().displayed() ? Math.max(16, Math.round(zoomLevel) + 8) : 16);
    }

    @Override protected void updateTransforms(float delta) {
        var player = viewport().trackedPlayer();
        if (player != null && !isPanning && !mapAreaDragging()) {
            var point = viewport().renderedWorldPosition(player);
            isZoomingToMouse = false;
            targetPanX = width * .5f - (float) point[0] + (getTotalLeftSidePanelWidth() - getTotalRightSidePanelWidth()) * .5f / zoomLevel;
            targetPanY = height * .5f - (float) point[1] + (mapTop() - getTotalBottomSidePanelHeight()) * .5f / verticalScale();
        }
        super.updateTransforms(delta);
    }

    @Override public void centerOn(double x, double z) {
        clearPlayer();
        super.centerOn(x, z);
    }

    private void managePlayer() {
        var location = viewport().trackedPlayer();
        if (location != null && WorldHistoryNavigation.playerAccess(server))
            WorldHistoryNavigation.openPlayer(this, server, location.uuid(), location.name());
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        long elapsed = event.timestampNanos() - pressedAt;
        boolean twice = pressedAt != 0 && elapsed >= 0 && elapsed <= 500_000_000L;
        pressedAt = 0;
        if (twice && event.button() == ReMouseButton.LEFT && !event.modifiers().shift() && viewport().trackedPlayer() != null
            && Math.hypot(event.x() - pressedX, event.y() - pressedY) <= 4 && !overMapControl(event.x(), event.y())) {
            managePlayer();
            return true;
        }
        boolean handled = super.mouseClicked(event);
        if (mapAreaDragging()) clearPlayer();
        return handled;
    }

    @Override public boolean mouseDragged(ReMouseEvent event) {
        float previousX = panX, previousY = panY;
        boolean handled = super.mouseDragged(event);
        if (isPanning && (panX != previousX || panY != previousY)) clearPlayer();
        return handled;
    }

    @Override public boolean keyPressed(ReKeyEvent event) {
        if (event.key() == ReKey.ESCAPE && clearPlayer()) return true;
        return super.keyPressed(event);
    }

    @Override protected boolean selectPlayer(MinecraftPlayerLocation location, ReMouseEvent event) {
        if (server == null) return super.selectPlayer(location, event);
        if (!WorldHistoryNavigation.playerAccess(server)) return false;
        dismissMapContainer();
        var controller = mapRoster == null ? null : mapRoster.controller();
        if (event.button() == ReMouseButton.RIGHT && location.online() && controller != null && controller.isReSyncPlayerManagementAvailable() && mapOverlayEnabled()) {
            watchPlayer(location, controller);
            return true;
        }
        var last = viewport().trackedPlayer();
        if (last == null || !location.uuid().equals(last.uuid())) {
            clearPlayer();
            viewport().track(location.uuid());
        }
        if (event.button() == ReMouseButton.RIGHT) managePlayer();
        else {
            pressedAt = event.timestampNanos();
            pressedX = event.x();
            pressedY = event.y();
            FrameSchedule.request();
        }
        return true;
    }
}
