package redxax.oxy.remotely.data.flow;

import com.google.gson.JsonElement;
import redxax.oxy.remotely.RemotelyManager;
import redxax.oxy.remotely.data.flow.world.WorldOperationResult;
import redxax.oxy.remotely.flow.ui.DesktopGraphServerAction;
import redxax.oxy.remotely.flow.ui.FlowEditorScreen;
import redxax.oxy.remotely.flow.data.ReSyncResourceDragPayload;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.ui.server.WorldHistoryNavigation;
import restudio.rebase.Rebase;
import restudio.rebase.capability.CapabilityPrincipal;
import restudio.rebase.capability.WorldMapCapabilities;
import restudio.rebase.instance.Instance;
import restudio.rebase.localcontrol.LifecycleManager;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.ui.worldmap.CapabilityTerrain;
import restudio.rebase.ui.worldmap.WorldMapDataProvider;
import restudio.rebase.ui.worldmap.WorldMapSource;
import restudio.rebase.worldmap.HostedWorldMapSource;
import restudio.rescreen.config.Config;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.screens.DesktopWindowsOverlay;
import restudio.rescreen.ui.widgets.ScreenWindowWidget;
import restudio.rescreen.util.Notification;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

public final class DesktopFlowManagerUiAdapter implements FlowManagerUiAdapter {
    private static final JvmHttpTransport WORLD_MAP_HTTP = new JvmHttpTransport(HttpClient.Redirect.NEVER, Duration.ofSeconds(10), Integer.MAX_VALUE);

    private final Map<String, ArrayDeque<Notification>> pendingWorldSaveNotifications = new HashMap<>();

    @Override
    public boolean activate(ApplicationHost host, Screen studioScreen, boolean fullEditor) {
        ScreenManager screenManager = ScreenManager.getInstance();
        if (!(studioScreen instanceof FlowEditorScreen flowScreen)) return false;
        if (Config.desktopMode && fullEditor) {
            DesktopWindowsOverlay overlay = screenManager.getDesktopWindowsOverlay();
            ScreenWindowWidget window = overlay == null ? null : overlay.getWindowForScreen(flowScreen);
            if (window != null) overlay.closeWindow(window);
            host.setScreen(flowScreen);
            return true;
        }
        if (Config.desktopMode) {
            DesktopWindowsOverlay overlay = screenManager.getDesktopWindowsOverlay();
            ScreenWindowWidget window = overlay == null ? null : overlay.getWindowForScreen(flowScreen);
            if (window != null) {
                overlay.restoreWindow(window);
                revealStudioHost(host, flowScreen);
                return true;
            }
            if (screenManager.getDesktopSuperScreen() == flowScreen) {
                if (overlay != null) {
                    for (ScreenWindowWidget openWindow : overlay.getWindows()) overlay.minimizeWindow(openWindow);
                }
                revealStudioHost(host, flowScreen);
                return true;
            }
        }
        if (host.getCurrentScreen() != flowScreen) host.setScreen(flowScreen);
        else revealStudioHost(host, flowScreen);
        return true;
    }

    @Override
    public Object resolveDesignerParent(ApplicationHost host, Object parent) {
        if (parent != null) return parent;
        ScreenManager screenManager = ScreenManager.getInstance();
        Screen current = screenManager.getCurrentScreen();
        Screen desktopSuperScreen = screenManager.getDesktopSuperScreen();
        if (current != null && current.isDesktopWindow() && desktopSuperScreen != null) return desktopSuperScreen;
        return current != null ? current : host.getCurrentScreen();
    }

    @Override
    public Object captureCurrentParent(ApplicationHost host) {
        return resolveDesignerParent(host, null);
    }

    @Override
    public boolean closeStudio(ApplicationHost host, Screen studioScreen, Object parent, boolean saved) {
        ScreenManager screenManager = ScreenManager.getInstance();
        Screen current = screenManager.getCurrentScreen();
        Screen desktopSuperScreen = screenManager.getDesktopSuperScreen();
        if (studioScreen == null || (current != studioScreen && desktopSuperScreen != studioScreen && host.getCurrentScreen() != studioScreen)) {
            return true;
        }
        if (desktopSuperScreen == studioScreen) screenManager.setDesktopSuperScreen(null);
        if (!saved && parent != null && parent != studioScreen) host.openParentScreen(studioScreen, parent);
        else host.openParentScreen(studioScreen, null);
        return true;
    }

    @Override
    public boolean openWorldMap(FlowManager manager, ApplicationHost host, String serverId, ClientServerView server,
                               String worldName, Object parent) {
        var identity = ReSyncServerIdentity.from(serverId, server);
        String id = identity.serverId();
        String type = identity.backendType();
        if ((server == null || server.identifier == null || server.identifier.isBlank())
                && id.startsWith("RESTUDIO_") && (type.isEmpty() || DesktopReSyncLocalInstances.hostedType(type))) {
            id = id.substring("RESTUDIO_".length());
            type = "RESTUDIO";
        }
        if (id.isBlank()) return false;
        Instance instance = DesktopReSyncLocalInstances.findWorldMap(id, type);
        boolean hosted = DesktopReSyncLocalInstances.hostedType(type)
                || instance != null && !DesktopReSyncLocalInstances.hostedId(instance).isBlank()
                || instance == null && type.isEmpty();
        if (instance == null && !hosted) {
            host.notify("World Map Unavailable", "Instance Unavailable", ReSyncNotificationLevel.ERROR);
            return true;
        }
        Object target = instance != null ? instance : server != null ? server : id;
        String hostedId = hosted ? id : "";
        Screen parentScreen = parent instanceof Screen screen ? screen : host.getCurrentScreen();
        WorldHistoryNavigation.openMap(parentScreen, target, worldName, manager, id,
                (selected, world, live) -> worldMapSource(selected, world, live, hostedId));
        return true;
    }

    @Override
    public WorldMapSource worldMapSource(Object server, String worldName, WorldMapDataProvider live) {
        String hostedId = "";
        if (server instanceof Instance instance) {
            hostedId = DesktopReSyncLocalInstances.hostedId(instance);
        } else if (server instanceof ClientServerView view && DesktopReSyncLocalInstances.hostedType(view.backendType)) {
            hostedId = ReSyncServerIdentity.from("", view).serverId();
        }
        return worldMapSource(server, worldName, live, hostedId);
    }

    @Override public Object worldMapAuthority(Object server) {
        boolean hosted = server instanceof Instance instance && !DesktopReSyncLocalInstances.hostedId(instance).isBlank()
                || server instanceof ClientServerView view && DesktopReSyncLocalInstances.hostedType(view.backendType)
                || server instanceof String;
        ReStudio studio = hosted ? ReStudio.getInstance() : null;
        return studio == null ? null : studio.apiSession();
    }

    private WorldMapSource worldMapSource(Object target, String worldName, WorldMapDataProvider live, String hostedId) {
        if (hostedId.isBlank()) {
            if (target instanceof Instance instance && instance.isServer() && LifecycleManager.isLocal(instance)
                    && Rebase.get() instanceof RemotelyManager manager
                    && manager.localOptionalFeatureAbsent(WorldMapCapabilities.FEATURE_ID)) {
                new Notification("Saved World Map Unavailable", "Update The Local Controller To Read Saved Terrain", Notification.Type.WARN);
            }
            return new WorldMapSource(target, live);
        }
        ReStudio studio = ReStudio.getInstance();
        ReStudio.ApiSession session = studio.apiSession();
        if (session == null) return new WorldMapSource(target, live);
        var hosted = new HostedWorldMapSource(WORLD_MAP_HTTP, URI.create(session.endpoint()), () -> studio.apiAuthorization(session),
                new CapabilityPrincipal(session.userId()), hostedId, () -> session.equals(studio.apiSession()));
        return new WorldMapSource(target, live, () -> 0, new CapabilityTerrain(hosted, worldName));
    }

    @Override
    public void onWorldAuditSnapshot(ApplicationHost host, String serverId, Object data) {
        if (!(data instanceof JsonElement element)) {
            return;
        }
        ScreenManager.getInstance().execute(() -> FlowEditorScreen.handleWorldAuditSnapshotForServer(serverId, element));
    }

    @Override
    public void onWorldOperationResult(ApplicationHost host, String serverId, WorldOperationResult result) {
        ScreenManager.getInstance().execute(() -> FlowEditorScreen.handleWorldOperationResultForServer(serverId, result));
    }

    @Override
    public void onWorldSaveStarted(ApplicationHost host, String serverId, String targetName, String title, long sequence) {
        ScreenManager.getInstance().execute(() -> {
            if (sequence > 0) {
                FlowEditorScreen studioScreen = FlowEditorScreen.getStudioScreen(serverId);
                if (studioScreen != null) {
                    studioScreen.markStudioDocumentSaving(ReSyncResourceDragPayload.WORLD, targetName, sequence);
                }
            }
            Notification notification = new Notification.Builder()
                .message(title)
                .description(targetName)
                .type(Notification.Type.INFO)
                .loading(true)
                .autoSlideOut(false)
                .build();
            pendingWorldSaveNotifications.computeIfAbsent(saveKey(serverId, targetName, sequence), ignored -> new ArrayDeque<>()).add(notification);
        });
    }

    @Override
    public void onWorldSaveFinished(ApplicationHost host, String serverId, String targetName, String title, String message,
                                    ReSyncNotificationLevel level, long sequence) {
        ScreenManager.getInstance().execute(() -> {
            if (sequence > 0 && level == ReSyncNotificationLevel.SUCCESS) {
                FlowEditorScreen studioScreen = FlowEditorScreen.getStudioScreen(serverId);
                if (studioScreen != null) {
                    studioScreen.markStudioDocumentSaved(ReSyncResourceDragPayload.WORLD, targetName, sequence);
                }
            }
            String key = saveKey(serverId, targetName, sequence);
            ArrayDeque<Notification> notifications = pendingWorldSaveNotifications.get(key);
            Notification notification = notifications == null || notifications.isEmpty() ? null : notifications.poll();
            if (notifications != null && notifications.isEmpty()) {
                pendingWorldSaveNotifications.remove(key);
            }
            if (notification == null) {
                new Notification.Builder().message(title).description(message).type(notificationType(level)).build();
            } else {
                notification.change(title, message, notificationType(level), null);
            }
        });
    }

    @Override
    public void openServerScreen(FlowManager manager, ApplicationHost host, Screen parent, String serverId,
                                 ClientServerView server) {
        DesktopGraphServerAction.open(parent, manager, serverId, server);
    }

    private void revealStudioHost(ApplicationHost host, Screen studioScreen) {
        if (host.getCurrentScreen() == null) host.setScreen(studioScreen);
    }

    private String saveKey(String serverId, String targetName, long sequence) {
        return String.valueOf(serverId) + ":" + sequence + ":" + String.valueOf(targetName);
    }

    private Notification.Type notificationType(ReSyncNotificationLevel level) {
        return switch (level == null ? ReSyncNotificationLevel.INFO : level) {
            case WARN -> Notification.Type.WARN;
            case ERROR -> Notification.Type.ERROR;
            case SUCCESS -> Notification.Type.SUCCESS;
            case INFO -> Notification.Type.INFO;
        };
    }
}
