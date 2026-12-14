package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.FlowManagerUiAdapter;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncWorldMapDataProvider;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import redxax.oxy.remotely.ui.widgets.management.LiveMapScene;
import redxax.oxy.remotely.ui.widgets.management.MapPlayerModel;
import redxax.restudio.Remodel.minecraft.MinecraftRenderPlatform;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.minecraft.player.PlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapFeatures;
import restudio.rebase.ui.worldmap.WorldMapPlayerProvider;
import restudio.rebase.ui.worldmap.WorldMapProvider;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rebase.ui.worldmap.WorldMapSource;
import restudio.rebase.ui.worldmap.WorldMapViewport;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.PlayerSceneView;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static restudio.rescreen.config.Config.deltaTime;

final class PlayerMapPreview extends AnimatedWidget implements WidgetCleanup, WidgetComposite {
    private final PlayerManagementScreen screen;
    private final WorldMapFeatures features = new WorldMapFeatures();
    private final IconButton frame = new IconButton.Builder().size(1, 30).active(false).build();
    private final IconButton terrain = new IconButton.Builder().label("3D").imagePath("block.png").size(18, 18)
            .autoWidthOnTextChange(true).onClick(this::toggleTerrain).build();
    private final IconButton layers = new IconButton.Builder().imagePath("settings.png").size(18, 18).hint("Layers").onClick(this::showLayers).build();
    private final IconButton expand = new IconButton.Builder().imagePath("map.png").size(18, 18).hint("Open Map").onClick(this::open).build();
    private final IconButton playerView = new IconButton.Builder().imagePath("video.png").size(18, 18).hint("Player View").onClick(this::playerView).build();
    private final MapCamera camera;
    private final List<IconButton> toolbar;
    private WorldMapViewport viewport;
    private WorldMapSession map, landscape;
    private ReSyncWorldMapDataProvider live, landscapeLive;
    private FlowManager liveManager;
    private String liveServerId;
    private Object server;
    private MapRoster roster;
    private MapContainerInspection containers;
    private PlayerLocation position;
    private UUID player;
    private String world = "";
    private String dimension = "";
    private boolean connected;
    private boolean activeMap;
    private boolean activeSurface;
    private boolean closed;
    private float terrainZoom = 12f, flatScale = 1f;
    private int flatWidth;
    private long labelX, labelZ;
    private String coordinates;

    PlayerMapPreview(PlayerManagementScreen screen) {
        super(0, 0, 400, 1, "");
        this.screen = screen;
        camera = new MapCamera(() -> viewport, true);
        var buttons = new ArrayList<>(List.of(frame, terrain, layers, playerView));
        buttons.addAll(camera.buttons);
        buttons.add(expand);
        toolbar = List.copyOf(buttons);
        features.terrain3d = true;
        animateElevation = false;
        entranceAnimationEnabled = false;
        enableHoverColors = false;
        setClickableSurface(false);
    }

    void update(PlayerManagementSnapshot snapshot) {
        if (closed) return;
        UUID target = screen.player.getUuid();
        boolean changed = !target.equals(player);
        if (changed) {
            camera.stop();
            dismissContainer();
            player = target;
            position = mappedPosition(target, null);
        }
        PlayerLocation next = snapshot == null || snapshot.playerData() == null ? null : snapshot.playerData().location();
        if (next == null && !changed) return;
        if (next == null && position == null && viewport != null) viewport.suspend();
        FlowManager flows = manager();
        String serverId = screen.controller.getReSyncServerId();
        ReSyncFlowClient flow = existingClient(flows, serverId);
        if (next != null) {
            String nextDimension = next.dimension() == null ? "" : next.dimension();
            PlayerDossier dossier = snapshot.dossier();
            String nextWorld = liveWorld(nextDimension, matchesLocation(next, dossier) ? dossier : null, name -> flow != null && flow.hasWorld(name));
            String key = dimensionKey(nextDimension);
            if (nextWorld.isBlank()) nextWorld = key.equals(dimension) && !world.isBlank() ? world : nextDimension;
            if (nextWorld.isBlank()) nextWorld = "world";
            if (!nextWorld.equals(world)) {
                release();
                world = nextWorld;
            }
            dimension = key;
            position = next;
        }
        syncSession(flows, serverId, flow);
    }

    private PlayerLocation mappedPosition(UUID id, PlayerLocation fallback) {
        if (viewport == null) return fallback;
        for (MinecraftPlayerLocation location : viewport.players()) {
            if (id.equals(location.uuid())) return new PlayerLocation(location.x(), location.y(), location.z(), location.yaw(), location.pitch(), world);
        }
        return fallback;
    }

    static String liveWorld(String dimension, PlayerDossier dossier, Predicate<String> known) {
        if (known.test(dimension)) return dimension;
        PlayerFacetState location = dossier == null ? null : dossier.getFacets().get("worldLocation");
        Object name = location == null ? null : location.getData().get("world");
        return name instanceof String value && !value.isBlank() ? value : "";
    }

    private static boolean matchesLocation(PlayerLocation position, PlayerDossier dossier) {
        PlayerFacetState location = dossier == null ? null : dossier.getFacets().get("worldLocation");
        if (location == null) return false;
        Map<String, Object> data = location.getData();
        String dimension = position.dimension();
        if (dimension != null && !dimension.isBlank()) {
            if (dimension.equals(data.get("world"))) return true;
            if (data.get("dimension") instanceof String name && !name.isBlank()) return dimensionKey(dimension).equals(dimensionKey(name));
        }
        return data.get("x") instanceof Number x && data.get("y") instanceof Number y && data.get("z") instanceof Number z
                && x.doubleValue() == position.x() && y.doubleValue() == position.y() && z.doubleValue() == position.z();
    }

    private static String dimensionKey(String dimension) {
        return dimension.startsWith("minecraft:") ? dimension.substring("minecraft:".length()) : dimension;
    }

    private static ReSyncFlowClient existingClient(FlowManager flows, String serverId) {
        return flows == null || serverId == null || serverId.isBlank() ? null : flows.existingFlowClient(serverId);
    }

    WorldMapSession surface(UUID id) {
        return activeSurface && position != null && id.equals(player) && liveManager == manager() && server == screen.controller.getInstance()
                && Objects.equals(liveServerId, screen.controller.getReSyncServerId()) ? landscape : null;
    }

    void suspend() {
        active(false, false);
        if (MinecraftRenderPlatform.terrainRange() < PlayerSceneView.LANDSCAPE_RANGE) release();
    }

    void active(boolean value, boolean surface) {
        if (closed || !value && !surface && !activeMap && !activeSurface) return;
        boolean resume = value && !activeMap;
        if (activeMap && !value) {
            dismissContainer();
            if (viewport != null) viewport.suspend();
        }
        if (activeSurface && !surface && landscape != null) landscape.renderer().requestSurface(world, List.of());
        activeMap = value;
        activeSurface = surface;
        FlowManager flows = manager();
        String serverId = screen.controller.getReSyncServerId();
        syncSession(flows, serverId, existingClient(flows, serverId));
        if (resume) {
            if (map != null) map.renderer().retryPendingTiles();
            FrameSchedule.request();
        }
    }

    private void syncSession(FlowManager flows, String serverId, ReSyncFlowClient flow) {
        Object target = screen.controller.getInstance();
        if (liveManager != flows || !Objects.equals(liveServerId, serverId) || server != target) {
            if (viewport != null || landscape != null) release();
            liveManager = flows;
            liveServerId = serverId;
            server = target;
        }
        boolean online = ReSyncWorldMapDataProvider.available(flow) || flow != null && flow.isPlayerTrackingConnected();
        boolean reconnected = online && !connected;
        connected = online;
        boolean assigned = flows != null && serverId != null && !serverId.isBlank();
        if (activeMap && position != null && viewport == null) {
            if (assigned) {
                live = provider();
                containers = new MapContainerInspection(screen, flows, serverId);
            }
            map = openSession(live);
            viewport = new WorldMapViewport(map, world, features);
            viewport.playerFactory(location -> new MapPlayerModel(location, () -> screen.controller));
            viewport.locations(this::locations, this::suspendPlayers);
            viewport.overlay(new LiveMapScene(() -> WorldHistoryNavigation.playerAccess(server) ? screen.controller : null, () -> player, screen::minecraftRenderScope));
            restoreZoom();
        }
        if (activeSurface && position != null && assigned && landscape == null) {
            landscapeLive = provider();
            landscape = openSession(landscapeLive);
        }
        if (live != null) live.setActive(activeMap && connected && position != null);
        if (landscapeLive != null) landscapeLive.setActive(activeSurface && connected && position != null);
        if (!activeMap || viewport == null || position == null) return;
        if (reconnected) map.renderer().retryPendingTiles();
        viewport.follow(location(position));
        if (containers != null) containers.update(flow);
    }

    private ReSyncWorldMapDataProvider provider() {
        var provider = new ReSyncWorldMapDataProvider(liveManager, liveServerId);
        provider.setActive(connected);
        return provider;
    }

    private WorldMapSession openSession(ReSyncWorldMapDataProvider provider) {
        WorldMapSource source = runtime(liveManager).worldMapSource(server, world, provider);
        WorldMapSession session = WorldMapProvider.current().open(source, world, null, null);
        session.renderer().setVisibleOnly(true);
        return session;
    }

    private Async<List<MinecraftPlayerLocation>> locations(WorldMapPlayerProvider source) {
        if (!WorldHistoryNavigation.playerAccess(server)) {
            suspendPlayers();
            return Async.completed(List.of());
        }
        if (source.suppliesSaved() || server == null) return source.locations();
        if (roster == null) roster = new MapRoster(screen.controller, true);
        return roster.locations(source);
    }

    private void suspendPlayers() {
        if (roster != null) roster.close();
        roster = null;
        if (live != null) live.suspendPlayers();
    }

    private MinecraftPlayerLocation location(PlayerLocation at) {
        return new MinecraftPlayerLocation(player, screen.player.getName(), at.x(), at.y(), at.z(), world, screen.player.isOnline(), at.yaw(), at.pitch());
    }

    private void playerView() {
        if (position == null || viewport == null || !screen.player.isOnline()) return;
        dismissContainer();
        camera.open(location(position), screen.controller, screen);
    }

    @Override public List<IconButton> getChildWidgets() { return toolbar; }

    @Override protected void prepareContent(int mouseX, int mouseY) {
        boolean available = position != null && screen.player.isOnline() && connected && WorldHistoryNavigation.playerAccess(server);
        if (!available) camera.stop();
        boolean viewing = camera.active();
        camera.update();
        terrain.setVisible(!viewing);
        layers.setVisible(!viewing);
        playerView.setVisible(!viewing && available);
        for (var button : camera.buttons) button.setVisible(viewing);
        terrain.setAccent(features.terrain3d ? ThemeManager.getAccent("calm") : ThemeManager.getDefaultAccent());
        terrain.setHint(terrainHint());
        expand.setActive(position != null && !world.isBlank());
        expand.setHint(viewing ? "Open Player View In World Map" : "Open Map");
        int inset = Math.min(10, Math.max(0, (getWidth() - terrain.getWidth() - 10) / 2));
        int right = getX() + getWidth() - inset - 5;
        int x = right, left = right, y = getY() + 16;
        for (int i = toolbar.size() - 1; i > 0; i--) {
            IconButton button = toolbar.get(i);
            if (!button.isVisible()) continue;
            if (x != right && x - button.getWidth() < getX() + inset + 5) {
                x = right;
                y += 23;
            }
            x -= button.getWidth();
            button.setPosition(x, y);
            left = Math.min(left, x);
            x -= 5;
        }
        frame.setPosition(left - 5, getY() + 10);
        frame.setWidth(right - left + 10);
        frame.setHeight(y - frame.getY() + 24);
    }

    @Override public void renderHintOverlay(IDrawContext context) {
        if (activeMap && !closed) for (IconButton button : toolbar) button.renderHintOverlay(context);
    }

    private void showLayers() {
        MapLayers.show(layers, features, true);
    }

    private void toggleTerrain() {
        if (viewport != null) {
            rememberZoom();
            viewport.cancelClick();
        }
        features.terrain3d = !features.terrain3d;
        if (viewport != null) restoreZoom();
        FrameSchedule.request();
    }

    private String terrainHint() {
        if (!features.terrain3d) return "View 3D Terrain";
        if (viewport == null) return "Waiting For Player Position";
        if (!viewport.displayed() && !viewport.hint().isBlank()) return viewport.hint();
        return "Switch To Flat Map";
    }

    private void rememberZoom() {
        if (features.terrain3d) terrainZoom = viewport.targetZoom();
        else flatScale = viewport.targetZoom() * 96f / flatWidth;
    }

    private void restoreZoom() {
        flatWidth = Math.max(1, Math.max(getWidth(), getHeight()));
        viewport.zoom(features.terrain3d ? terrainZoom : flatWidth / 96f * flatScale);
    }

    boolean dismissContainer() {
        return containers != null && containers.dismiss();
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        if (closed || !activeMap || !isMouseOver(event.x(), event.y())) return false;
        if (frame.isMouseOver(event.x(), event.y())) return event.finish(true);
        if (viewport == null || position == null) return false;
        if (camera.active()) return viewport.camera().mouseScrolled(event);
        double factor = event.isPinch() ? event.scaleFactor() : Math.pow(1.15, Math.clamp(event.verticalAmount(), -12, 12));
        if (!Double.isFinite(factor) || factor <= 0) return false;
        viewport.cancelClick();
        viewport.zoomTo((float) (viewport.targetZoom() * factor));
        return event.finish(true);
    }

    @Override protected boolean livePaint() { return true; }

    @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        if (!activeMap || closed) return;
        context.pushScissorState();
        try {
            context.enableScissor(getX(), getY(), getX() + getWidth(), getY() + getHeight());
            if (viewport == null || position == null) {
                context.drawText("Waiting For Player Position", getX() + 8, getY() + getHeight() - 16, 0xFFAAAAAA, false);
            } else drawMap(context, mouseX, mouseY);
            for (IconButton button : toolbar) button.render(context, mouseX, mouseY, deltaTime);
        } finally {
            context.popScissorState();
        }
    }

    private void drawMap(IDrawContext context, int mouseX, int mouseY) {
        if (!features.terrain3d && flatWidth != Math.max(getWidth(), getHeight())) {
            rememberZoom();
            restoreZoom();
        }
        viewport.render(context, getX(), getY(), getWidth(), getHeight(), mouseX, mouseY, deltaTime);
        if (camera.active()) return;
        if (getHeight() >= 24) {
            long x = Math.round(viewport.centerX()), z = Math.round(viewport.centerZ());
            if (coordinates == null || x != labelX || z != labelZ) {
                labelX = x;
                labelZ = z;
                coordinates = world + " · X " + x + " · Z " + z;
            }
            context.drawText(coordinates, getX() + 6, getY() + getHeight() - 14, 0xFFFFFFFF, true);
        }
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (closed || !activeMap || !isMouseOver(event.x(), event.y())) return false;
        if (frame.isMouseOver(event.x(), event.y())) {
            if (viewport != null) viewport.cancelClick();
            for (IconButton button : toolbar) if (dispatchMouseClicked(button, event)) return true;
            return event.finish(true);
        }
        if (viewport == null || position == null) return false;
        if (camera.active()) return viewport.camera().mouseClicked(event);
        if (event.button() != ReMouseButton.LEFT) return false;
        MinecraftPlayerLocation selected = viewport.playerAt(event.x(), event.y());
        if (selected != null && selected.uuid() != null) {
            viewport.cancelClick();
            if (!selected.uuid().equals(player)) screen.selectNearbyPlayer(selected);
        } else if (viewport.inspectClick(event.x(), event.y(), event.timestampNanos())) {
            var block = viewport.blockAt(event.x(), event.y());
            if (block != null && MapContainerInspection.supported(block.state())) {
                if (!block.exact()) MapContainerInspection.notice("Zoom In To Select A Single Block");
                else if (containers == null) MapContainerInspection.notice("Connect To ReSync To View Live Container Contents");
                else containers.inspect(world, block.x(), block.y(), block.z());
            }
        }
        return event.finish(true);
    }

    @Override public boolean mouseDragged(ReMouseEvent event) {
        return camera.active() && viewport.camera().mouseDragged(event);
    }

    @Override public boolean mouseReleased(ReMouseEvent event) {
        return camera.active() && viewport.camera().mouseReleased(event) || super.mouseReleased(event);
    }

    private void open() {
        if (closed || position == null || world.isBlank()) return;
        FlowManager manager = manager();
        Object server = screen.controller.getInstance();
        String serverId = screen.controller.getReSyncServerId();
        PlayerLocation at = mappedPosition(screen.player.getUuid(), position);
        RemotelyClient client = RemotelyClient.INSTANCE;
        var collaboration = client == null ? null : client.collaboration();
        var guest = collaboration == null ? null : collaboration.guest(server);
        if (guest != null && guest.worldMapAvailable()) {
            UUID selected = screen.player.getUuid();
            var host = client.getHost();
            ScreenManager screens = ScreenManager.getInstance();
            BooleanSupplier current = () -> !closed && screen.player.getUuid().equals(selected)
                    && screens.isScreenActive(screen) && collaboration.guest(server) == guest;
            CollaborationComposition.openWorldMap(screen, client, guest, world, current).whenComplete((map, failure) -> host.execute(() -> {
                if (failure == null && screens.isScreenActive(map)) map.centerOn(at.x(), at.z());
                else if (failure != null && current.getAsBoolean()) Notification.error("World Map Unavailable", failure);
            }));
        } else {
            var target = camera.active() ? location(at) : null;
            var opened = WorldHistoryNavigation.openMap(screen, server, world, manager, serverId);
            opened.centerOn(at.x(), at.z());
            if (target != null && opened instanceof ServerMap full) full.watchPlayer(target, screen.controller);
        }
    }

    private static FlowManagerUiAdapter runtime(FlowManager manager) {
        return FlowManagerUiAdapter.forHost(manager == null ? ApplicationHostRegistry.current() : manager.getApplicationHost());
    }

    private FlowManager manager() {
        return RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager();
    }

    private void release() {
        dismissContainer();
        containers = null;
        if (viewport != null) {
            rememberZoom();
            viewport.close();
        }
        viewport = null;
        coordinates = null;
        map = null;
        if (live != null) live.close();
        live = null;
        if (landscape != null) landscape.renderer().close();
        landscape = null;
        if (landscapeLive != null) landscapeLive.close();
        landscapeLive = null;
        connected = false;
        liveManager = null;
        liveServerId = null;
        server = null;
    }

    @Override public void cleanup() {
        if (closed) return;
        closed = true;
        release();
        for (IconButton button : toolbar) button.cleanup();
    }
}
