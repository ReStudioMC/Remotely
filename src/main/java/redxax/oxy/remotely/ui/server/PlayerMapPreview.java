package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncWorldMapDataProvider;
import redxax.oxy.remotely.data.flow.player.PlayerDossier;
import redxax.oxy.remotely.data.flow.player.PlayerFacetState;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.model.PlayerHead;
import redxax.restudio.Remodel.minecraft.MinecraftRenderPlatform;
import restudio.rebase.minecraft.MinecraftPlayerLocation;
import restudio.rebase.minecraft.player.PlayerLocation;
import restudio.rebase.ui.worldmap.WorldMapProvider;
import restudio.rebase.ui.worldmap.WorldMapMarker;
import restudio.rebase.ui.worldmap.WorldMapScreen;
import restudio.rebase.ui.worldmap.WorldMapSource;
import redxax.oxy.remotely.data.flow.FlowManagerUiAdapter;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.util.Identifier;
import restudio.resync.protocol.PlayerSceneView;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import static restudio.rescreen.config.Config.deltaTime;
import static restudio.rescreen.config.Config.animationsEnabled;

final class PlayerMapPreview extends AnimatedWidget implements WidgetCleanup {
    private final PlayerManagementScreen screen;
    private WorldMapSession session;
    private ReSyncWorldMapDataProvider live;
    private FlowManager liveManager;
    private String liveServerId;
    private PlayerLocation position;
    private UUID player;
    private String world = "";
    private String dimension = "";
    private boolean connected;
    private boolean reading;
    private boolean activeMap;
    private boolean activeSurface;
    private boolean closed;
    private long generation;
    private long refreshAt;
    private double centerX;
    private double centerZ;
    private float zoomScale = 1;
    private float targetZoom = 1;
    private List<MinecraftPlayerLocation> players = List.of();
    private final Map<UUID, WorldMapMarker> markers = new HashMap<>();
    private final Map<UUID, PlayerHead> faces = new HashMap<>();
    private final Set<UUID> visibleFaces = new HashSet<>();

    PlayerMapPreview(PlayerManagementScreen screen) {
        super(0, 0, 400, 1, "");
        this.screen = screen;
        animateElevation = false;
        entranceAnimationEnabled = false;
        enableHoverColors = false;
        setClickableSurface(false);
    }

    void update(PlayerManagementSnapshot snapshot) {
        if (closed) return;
        UUID target = screen.player.getUuid();
        if (!target.equals(player)) {
            player = target;
            position = players.stream().filter(location -> target.equals(location.uuid()) && Objects.equals(world, location.dimension()))
                    .map(location -> new PlayerLocation(location.x(), location.y(), location.z(), 0, 0, world)).findFirst().orElse(null);
        }
        PlayerLocation next = snapshot == null || snapshot.playerData() == null ? null : snapshot.playerData().location();
        if (next == null) return;
        String nextDimension = next.dimension() == null ? "" : next.dimension();
        FlowManager flows = manager();
        String serverId = screen.controller.getReSyncServerId();
        ReSyncFlowClient flow = existingClient(flows, serverId);
        PlayerDossier dossier = snapshot.dossier();
        String nextWorld = liveWorld(nextDimension, matchesLocation(next, dossier) ? dossier : null, name -> flow != null && flow.hasWorld(name));
        String dimensionKey = dimensionKey(nextDimension);
        if (nextWorld.isBlank()) nextWorld = dimensionKey.equals(dimension) ? world : nextDimension;
        if (nextWorld.isBlank()) return;
        if (!nextWorld.equals(world)) {
            release();
            world = nextWorld;
            centerX = next.x();
            centerZ = next.z();
        }
        dimension = dimensionKey;
        position = next;
        target(player, next.x(), next.z());
        syncSession(flows, serverId, flow);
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
        return activeSurface && liveManager != null && id.equals(player) && liveManager == manager()
                && Objects.equals(liveServerId, screen.controller.getReSyncServerId()) ? session : null;
    }

    void suspend() {
        active(false, false);
        if (session != null && MinecraftRenderPlatform.terrainRange() < PlayerSceneView.LANDSCAPE_RANGE) release();
    }

    void active(boolean value, boolean surface) {
        if (closed) return;
        if (activeMap == value && activeSurface == surface) {
            if (surface && !value) syncSession();
            return;
        }
        if (session != null) {
            if (activeMap && !value) session.renderer().suspendView();
            if (activeSurface && !surface) session.renderer().requestSurface(world, List.of());
        }
        activeMap = value;
        activeSurface = surface;
        syncSession();
        if (value && session != null) session.renderer().retryPendingTiles();
        if (!value) onViewportExit();
    }

    private void syncSession() {
        FlowManager flows = manager();
        String serverId = screen.controller.getReSyncServerId();
        syncSession(flows, serverId, existingClient(flows, serverId));
    }

    private void syncSession(FlowManager flows, String serverId, ReSyncFlowClient flow) {
        boolean active = activeMap || activeSurface;
        boolean assigned = flows != null && serverId != null && !serverId.isBlank();
        if (active && position != null && session != null && assigned && (liveManager != flows || !serverId.equals(liveServerId))) {
            release();
            target(player, position.x(), position.z());
        }
        boolean online = ReSyncWorldMapDataProvider.available(flow);
        boolean reconnected = online && !connected;
        connected = online;
        if (session == null && active && position != null) {
            if (assigned) {
                live = new ReSyncWorldMapDataProvider(flows, serverId);
                live.setActive(connected);
                liveManager = flows;
                liveServerId = serverId;
            }
            WorldMapSource source = runtime(flows).worldMapSource(screen.controller.getInstance(), world, live);
            session = WorldMapProvider.current().open(source, world, null, null);
            session.renderer().setVisibleOnly(true);
        }
        if (live != null) live.setActive(active && connected);
        if (reconnected && active && session != null) session.renderer().retryPendingTiles();
    }

    @Override public void tick() {
        super.tick();
        if (!activeMap || closed || position == null) return;
        long now = System.currentTimeMillis();
        if (session == null || now >= refreshAt) syncSession();
        if (session == null) return;
        zoomScale = animationsEnabled ? zoomScale + (targetZoom - zoomScale) * (float) (1 - Math.exp(-10 * Math.max(0, deltaTime))) : targetZoom;
        if (Math.abs(targetZoom - zoomScale) < 0.001f) zoomScale = targetZoom;
        else FrameSchedule.animate();
        if (reading) return;
        if (now < refreshAt) {
            FrameSchedule.deadline(refreshAt);
            return;
        }
        refreshAt = now + (connected ? 250 : 2000);
        reading = true;
        long ticket = generation;
        session.players().locations().whenComplete((locations, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || ticket != generation) return;
            reading = false;
            if (failure == null && locations != players) {
                players = locations == null ? List.of() : List.copyOf(locations);
                Set<UUID> retained = new HashSet<>();
                retained.add(player);
                for (MinecraftPlayerLocation nearby : players) {
                    if (!matches(nearby)) continue;
                    retained.add(nearby.uuid());
                    target(nearby.uuid(), nearby.x(), nearby.z());
                }
                markers.keySet().retainAll(retained);
            }
        }));
    }

    private void target(UUID id, double x, double z) {
        WorldMapMarker marker = markers.get(id);
        if (marker == null) markers.put(id, new WorldMapMarker(x, z, world));
        else marker.target(x, z, world);
    }

    private float zoom() { return Math.max(1, Math.max(getWidth(), getHeight())) / 96f * zoomScale; }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        if (closed || !activeMap || session == null || !isMouseOver(event.x(), event.y())) return false;
        double factor = event.isPinch() ? event.scaleFactor() : Math.pow(1.15, Math.clamp(event.verticalAmount(), -12, 12));
        if (!Double.isFinite(factor) || factor <= 0) return false;
        targetZoom = (float) Math.clamp(targetZoom * factor, 0.6, 8);
        return event.finish(true);
    }

    @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        if (session == null || position == null) {
            if (getHeight() >= 24) context.drawText("Waiting For Player Position", getX() + 8, getY() + 8, 0xFFAAAAAA, false);
            return;
        }
        if (activeMap) {
            boolean moving = false;
            for (WorldMapMarker marker : markers.values()) moving |= marker.advance(deltaTime);
            if (moving) FrameSchedule.animate();
            WorldMapMarker selected = markers.get(player);
            if (selected != null) {
                centerX = selected.x();
                centerZ = selected.z();
            }
        }
        float zoom = zoom();
        float panX = getWidth() / 2f - (float) centerX;
        float panY = getHeight() / 2f - (float) centerZ;
        context.pushScissorState();
        context.enableScissor(getX(), getY(), getX() + getWidth(), getY() + getHeight());
        context.getMatrices().push();
        context.getMatrices().translate(getX() + getWidth() / 2f, getY() + getHeight() / 2f, 0);
        context.getMatrices().scale(zoom, zoom, 1);
        context.getMatrices().translate(-getWidth() / 2f + panX, -getHeight() / 2f + panY, 0);
        session.renderer().render(context, panX, panY, zoom, getWidth(), getHeight());
        context.getMatrices().pop();
        visibleFaces.clear();
        for (MinecraftPlayerLocation nearby : players) {
            if (!matches(nearby)) continue;
            marker(context, nearby.uuid(), nearby.name());
        }
        marker(context, player, screen.player.getName());
        faces.entrySet().removeIf(entry -> {
            if (visibleFaces.contains(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        if (getHeight() >= 24) context.drawText(world + " · X " + Math.round(position.x()) + " · Z " + Math.round(position.z()), getX() + 6, getY() + getHeight() - 14, 0xFFFFFFFF, true);
        context.popScissorState();
    }

    private boolean matches(MinecraftPlayerLocation location) {
        return location.uuid() != null && !location.uuid().equals(player) && Objects.equals(location.dimension(), world);
    }

    private void marker(IDrawContext context, UUID id, String name) {
        WorldMapMarker marker = markers.get(id);
        if (marker == null) return;
        float left = getX() + getWidth() / 2f + (float) (marker.x() - centerX) * zoom() - 6;
        float top = getY() + getHeight() / 2f + (float) (marker.z() - centerZ) * zoom() - 6;
        if (left + 13 < getX() || left > getX() + getWidth() || top + 13 < getY() || top > getY() + getHeight()) return;
        context.getMatrices().push();
        context.getMatrices().translate(left, top, 0);
        context.fill(-1, -1, 13, 13, 0xAA000000);
        Identifier icon = Identifier.icon("steve.png");
        if (activeMap) {
            visibleFaces.add(id);
            PlayerHead head = faces.computeIfAbsent(id, ignored -> new PlayerHead());
            head.update(name, id);
            icon = head.image();
        }
        context.drawPixelArt(icon, 0, 0, 12, 12);
        context.getMatrices().pop();
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (closed || !activeMap || !isMouseOver(event.x(), event.y()) || event.button() != ReMouseButton.LEFT) return false;
        for (MinecraftPlayerLocation nearby : players) {
            if (!matches(nearby)) continue;
            WorldMapMarker marker = markers.get(nearby.uuid());
            if (marker == null) continue;
            double x = getX() + getWidth() / 2d + (marker.x() - centerX) * zoom();
            double y = getY() + getHeight() / 2d + (marker.z() - centerZ) * zoom();
            if (Math.abs(x - event.x()) <= 8 && Math.abs(y - event.y()) <= 8) {
                screen.selectNearbyPlayer(nearby.uuid());
                return event.finish(true);
            }
        }
        return event.finish(true);
    }

    void open() {
        if (closed || position == null || world.isBlank()) return;
        FlowManager manager = manager();
        var runtime = runtime(manager);
        WorldMapScreen map = PlayerManagementScreen.worldMap(screen, screen.controller.getInstance(), world, manager,
                screen.controller.getReSyncServerId(), runtime::worldMapSource, location -> {
                    if (ScreenManager.getInstance().getCurrentScreen() instanceof WorldMapScreen current) current.close();
                    screen.selectPlayer(location.uuid());
                });
        double x = position.x();
        double z = position.z();
        ScreenManager.getInstance().setScreen(map);
        map.centerOn(x, z);
    }

    private static FlowManagerUiAdapter runtime(FlowManager manager) {
        return FlowManagerUiAdapter.forHost(manager == null ? ApplicationHostRegistry.current() : manager.getApplicationHost());
    }

    private FlowManager manager() {
        return RemotelyClient.INSTANCE == null ? null : RemotelyClient.INSTANCE.getFlowManager();
    }

    @Override public void onViewportExit() {
        faces.values().forEach(PlayerHead::close);
        faces.clear();
        visibleFaces.clear();
    }

    private void release() {
        onViewportExit();
        generation++;
        reading = false;
        players = List.of();
        markers.clear();
        refreshAt = 0;
        if (session != null) session.renderer().close();
        session = null;
        if (live != null) live.close();
        live = null;
        liveManager = null;
        liveServerId = null;
    }

    @Override public void cleanup() { closed = true; release(); }
}
