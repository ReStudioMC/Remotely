package redxax.oxy.remotely.web.platform;

import com.google.gson.JsonElement;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.FlowManagerUiAdapter;
import redxax.oxy.remotely.data.flow.ReSyncServerIdentity;
import redxax.oxy.remotely.data.flow.ReSyncNotificationLevel;
import redxax.oxy.remotely.ui.server.PlayerManagementScreen;
import redxax.oxy.remotely.data.flow.world.WorldOperationResult;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.flow.ui.FlowEditorScreen;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.host.ApplicationHostRegistry;
import restudio.rebase.capability.CapabilityPrincipal;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.ui.worldmap.CapabilityTerrain;
import restudio.rebase.ui.worldmap.WorldMapDataProvider;
import restudio.rebase.ui.worldmap.WorldMapSource;
import restudio.rebase.worldmap.ControllerWorldMapSource;
import restudio.rebase.worldmap.HostedWorldMapSource;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpHeaders;
import restudio.rebase.ui.worldmap.WorldMapScreen;
import restudio.rescreen.ui.core.Screen;

import java.net.URI;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class BrowserFlowManagerUiAdapter implements FlowManagerUiAdapter {
    private final BrowserHttpTransport http = new BrowserHttpTransport();
    private final Function<ClientServerView, BrowserRemoteHosts.Workspace> directWorkspace;
    private Async<?> worldMapDiscovery;

    BrowserFlowManagerUiAdapter(Function<ClientServerView, BrowserRemoteHosts.Workspace> directWorkspace) {
        this.directWorkspace = directWorkspace;
    }

    @Override
    public boolean openWorldMap(FlowManager manager, ApplicationHost host, String serverId, ClientServerView server,
                                String worldName, Object parent) {
        if (worldMapDiscovery != null) {
            worldMapDiscovery.cancel();
            worldMapDiscovery = null;
        }
        String actualServerId = ReSyncServerIdentity.from(serverId, server).serverId();
        if (actualServerId.isBlank() || ApplicationHostRegistry.current() != host) return false;
        Screen current = host.getCurrentScreen();
        Screen parentScreen = parent instanceof Screen screen ? screen : current;
        ClientServerView target = server == null && manager.getApiClient() instanceof BrowserRemotelyServerApi api
                ? api.cachedServers().stream().filter(view -> actualServerId.equals(ReSyncServerIdentity.from("", view).serverId()))
                        .findFirst().orElse(null)
                : server;
        var direct = directWorkspace.apply(target);
        if (direct != null) {
            if (direct.currentTarget()) openMap(manager, host, actualServerId, target, worldName, parentScreen, direct.worldMap());
            return true;
        }
        HostedMap hosted = hostedMap(actualServerId, target);
        if (hosted == null) {
            openMap(manager, host, actualServerId, target, worldName, parentScreen, null);
            return true;
        }

        discover(HostedWorldMapSource.discover(http, hosted.origin(), hosted.authorization(), hosted.principal(), actualServerId),
                host, current, hosted.authority(), source -> openMap(manager, host, actualServerId, target, worldName, parentScreen,
                        source == null ? null : source.orElse(null)));
        return true;
    }

    private <T> void discover(Async<T> discovery, ApplicationHost host, Screen current, String authority, Consumer<T> open) {
        worldMapDiscovery = discovery;
        discovery.whenComplete((source, failure) -> host.execute(() -> {
            if (worldMapDiscovery != discovery || discovery.isCancelled() || ApplicationHostRegistry.current() != host
                    || host.getCurrentScreen() != current || !authority.equals(BrowserLaunchSession.authorityKey())) return;
            worldMapDiscovery = null;
            open.accept(failure == null ? source : null);
        }));
    }

    @Override
    public WorldMapSource worldMapSource(Object server, String worldName, WorldMapDataProvider live) {
        if (CollaborationComposition.isGuest(server)) return new WorldMapSource(server, live);
        ClientServerView view = BrowserServerScreenHost.asServerView(server);
        var direct = directWorkspace.apply(view);
        if (direct != null) return worldMapSource(server, worldName, live, direct.worldMap());
        String id = ReSyncServerIdentity.from(server instanceof String text ? text : "", view).serverId();
        HostedMap hosted = hostedMap(id, view);
        if (hosted == null) return new WorldMapSource(server, live);
        var source = new HostedWorldMapSource(http, hosted.origin(), hosted.authorization(), hosted.principal(), id);
        return worldMapSource(server, worldName, live, source);
    }

    private record HostedMap(URI origin, String authority, CapabilityPrincipal principal, Supplier<HttpHeaders> authorization) { }

    private static HostedMap hostedMap(String serverId, ClientServerView server) {
        String type = server == null ? null : server.backendType;
        if (serverId.isBlank() || !BrowserLaunchSession.authenticated()
                || type != null && !type.isBlank() && !"RESTUDIO".equalsIgnoreCase(type) && !"REACTOR".equalsIgnoreCase(type)) return null;
        URI origin = URI.create(BrowserLaunchSession.capabilityBaseUrl());
        String authority = BrowserLaunchSession.authorityKey();
        var session = BrowserLaunchSession.metadata();
        String principal = session.subjectId() == null || session.subjectId().isBlank() ? session.grantId() : session.subjectId();
        Supplier<HttpHeaders> authorization = () -> {
            String ticket = BrowserLaunchSession.ticket();
            if (!authority.equals(BrowserLaunchSession.authorityKey()) || ticket.isBlank()) throw new SecurityException("Browser Session Changed");
            return HttpHeaders.empty().with("X-Remotely-Web-Ticket", ticket);
        };
        return new HostedMap(origin, authority, new CapabilityPrincipal(principal), authorization);
    }

    private static WorldMapSource worldMapSource(Object server, String worldName, WorldMapDataProvider live,
                                                  ControllerWorldMapSource.Transport source) {
        if (source == null) return new WorldMapSource(server, live);
        return new WorldMapSource(server, live, () -> 0, new CapabilityTerrain(source, worldName));
    }

    private void openMap(FlowManager manager, ApplicationHost host, String serverId, ClientServerView server, String worldName,
                         Screen parent, ControllerWorldMapSource.Transport source) {
        if (source == null && !manager.isFlowClientReady(serverId)) {
            host.notify("World Map Unavailable", "World Terrain Is Unavailable", ReSyncNotificationLevel.WARN);
            return;
        }
        Object target = server == null ? manager.findInstanceByServerId(serverId, null) : server;
        if (target == null) target = serverId;
        WorldMapScreen map = PlayerManagementScreen.worldMap(parent, target, worldName, manager, serverId,
                (selected, world, live) -> worldMapSource(selected, world, live, source));
        host.setScreen(map);
    }

    @Override
    public void onWorldAuditSnapshot(ApplicationHost host, String serverId, Object data) {
        if (!(data instanceof JsonElement element)) {
            return;
        }
        host.execute(() -> FlowEditorScreen.handleWorldAuditSnapshotForServer(serverId, element));
    }

    @Override
    public void onWorldOperationResult(ApplicationHost host, String serverId, WorldOperationResult result) {
        host.execute(() -> FlowEditorScreen.handleWorldOperationResultForServer(serverId, result));
    }

    @Override
    public void onWorldSaveStarted(ApplicationHost host, String serverId, String targetName, String title, long sequence) {
        host.execute(() -> {
            if (sequence > 0) {
                FlowEditorScreen studioScreen = FlowEditorScreen.getStudioScreen(serverId);
                if (studioScreen != null) {
                    studioScreen.markStudioDocumentSaving(ReSyncResourceDragPayload.WORLD, targetName, sequence);
                }
            }
            host.notify(title, targetName, ReSyncNotificationLevel.INFO);
        });
    }

    @Override
    public void onWorldSaveFinished(ApplicationHost host, String serverId, String targetName, String title, String message,
                                    ReSyncNotificationLevel level, long sequence) {
        host.execute(() -> {
            if (sequence > 0 && level == ReSyncNotificationLevel.SUCCESS) {
                FlowEditorScreen studioScreen = FlowEditorScreen.getStudioScreen(serverId);
                if (studioScreen != null) {
                    studioScreen.markStudioDocumentSaved(ReSyncResourceDragPayload.WORLD, targetName, sequence);
                }
            }
            host.notify(title, message, level == null ? ReSyncNotificationLevel.INFO : level);
        });
    }
}
