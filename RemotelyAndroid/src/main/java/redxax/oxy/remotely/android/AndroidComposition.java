package redxax.oxy.remotely.android;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyComposition;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.NativeCollaborationAccount;
import redxax.oxy.remotely.data.flow.DesktopReSyncClock;
import redxax.oxy.remotely.data.flow.OptionCatalogCache;
import redxax.oxy.remotely.data.flow.ReSyncCredentialProvider;
import redxax.oxy.remotely.data.flow.ReSyncDesktopIdentityProvider;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.data.flow.ReSyncFlowClientContext;
import redxax.oxy.remotely.data.flow.ReSyncFlowClientFactory;
import redxax.oxy.remotely.data.flow.ReSyncFrameTransportFactory;
import redxax.oxy.remotely.data.flow.ReSyncStorage;
import redxax.oxy.remotely.data.flow.ReSyncWebSocketFrameTransport;
import redxax.oxy.remotely.data.integrations.luckperms.DesktopReSyncLuckPermsCodec;
import redxax.oxy.remotely.data.integrations.luckperms.ReSyncLuckPermsClient;
import redxax.oxy.remotely.data.integrations.luckperms.ReSyncLuckPermsNetworkEnvironment;
import redxax.oxy.remotely.settings.server.ServerSettingsRegistryStorage;
import redxax.oxy.remotely.ui.server.ServerManagerScreen;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import redxax.oxy.remotely.util.DesktopTaskIdentities;
import restudio.rebase.collaboration.ServerCollaborationClient;
import restudio.rebase.minecraft.assets.MinecraftAssetsManager;
import restudio.rebase.minecraft.assets.PanoramaPlatform;
import restudio.rebase.platform.android.AndroidPanoramaImages;
import restudio.rebase.settings.controllers.PanoramaLibrary;
import restudio.rescreen.platform.android.AndroidDiagnostics;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rebase.restudio.AuthStateListener;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.SessionState;
import restudio.rebase.restudio.community.ReStudioCommunityProviders;
import restudio.rebase.ui.screens.editor.completion.CodeCompletionRegistry;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.config.AppStoragePaths;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.android.AndroidReScreenView;
import restudio.rescreen.platform.android.AndroidImages;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.settings.SettingsScreen;

import java.io.IOException;
import java.nio.file.Path;

public final class AndroidComposition {
    private final RemotelyApplication application;
    private final AndroidReScreenView view;
    private final Path directory;
    private AndroidConfig config;
    private AndroidHost host;
    private AndroidSessionNotice notice;
    private AndroidHostedAccess hosted;
    private AndroidCollaborationRecovery recovery;
    private RemotelyClient client;
    private AndroidStorage.Registry storage;
    private AndroidFiles files;
    private OptionCatalogCache previousCatalog;
    private Async<Void> closeAttempt;
    private volatile String closeStage = "Active";
    private Async<MinecraftAssetsManager> assetPreparation;
    private boolean catalogRestored;

    public AndroidComposition(RemotelyApplication application, AndroidReScreenView view) {
        this.application = application;
        this.view = view;
        directory = application.getFilesDir().toPath();
    }

    public Screen start() {
        ((AndroidImages) view.imageAssets()).transport(application.http());
        PanoramaPlatform panoramas = new PanoramaPlatform(AppStoragePaths.data(directory).resolve("panoramas"), AndroidPanoramaImages.INSTANCE,
                () -> new PanoramaLibrary.Availability(true, "Saved In Remotely On This Device"), () -> application.pickPanorama(view));
        AndroidConfig config = new AndroidConfig(directory, panoramas);
        this.config = config;
        Config.setConfigManagerWithoutThemeReload(config);
        if (Config.wallpaper && Config.backgroundSource.isPanorama()) config.panoramaManager().refresh();
        ReStudio studio = ReStudio.getInstance();
        studio.setUseStagingApi(config.isStagingApiActive());
        studio.init(directory, "remotely-app", view::execute);
        CodeCompletionRegistry.installDefaults();
        DesktopTaskIdentities.install();
        Config.globalScaleFactor = Config.targetScaleFactor = Config.animScaleFactor = config.getGuiScale();
        view.manager().setGuiScale(config.getGuiScale(), false);
        storage = AndroidStorage.provider(directory.resolve("resync"));
        ReSyncStorage.installDesktop(storage);
        previousCatalog = OptionCatalogCache.install(storage.create("option-catalogs"), new DesktopReSyncClock());
        ReSyncDesktopIdentityProvider identity = new ReSyncDesktopIdentityProvider(directory.resolve("resync-client-id"), "remotely-app");
        NativeCollaborationAccount account = new NativeCollaborationAccount();
        hosted = new AndroidHostedAccess(application.drain(), account, studio);
        AndroidHostedResources api = new AndroidHostedResources(studio, account, hosted, application::execute);
        AndroidSshHosts ssh = new AndroidSshHosts(application, application.drain(), view.hostActions().persistentStore("ssh-hosts"),
                studio::getEnvironment, application.scheduler(), view::execute);
        host = new AndroidHost(view, application.http(), application.sockets(), application.scheduler(), config, hosted::catalog, api, ssh, () -> application.pickSshKey(view));
        host.noticeAccount(account);
        api.bindResources(host, config, application.scheduler(), application.http());
        ReSyncFrameTransportFactory transports = endpoint -> new ReSyncWebSocketFrameTransport(endpoint, application.sockets());
        ReSyncFlowClientFactory flows = (serverId, serverApi, endpoint, apiKey, supplied, state) -> {
            ReSyncFlowClientContext context = state instanceof ReSyncFlowClientContext suppliedContext ? suppliedContext : ReSyncFlowClientContext.defaults();
            context = context.withLuckPermsProvider(flow -> new ReSyncLuckPermsClient(flow,
                    ReSyncLuckPermsNetworkEnvironment.unavailable(), new DesktopReSyncLuckPermsCodec()));
            if (supplied != null) return new ReSyncFlowClient(serverId, supplied, apiKey == null || apiKey.isBlank() ? "bridge" : apiKey,
                    context, application.scheduler(), new DesktopReSyncClock(), identity, ReSyncCredentialProvider.apiKey(), false);
            return new ReSyncFlowClient(serverId, serverApi, endpoint, apiKey, context, application.scheduler(), new DesktopReSyncClock(),
                    transports, identity, ReSyncCredentialProvider.apiKey(), false);
        };
        RemotelyComposition composition = RemotelyComposition.builder(host)
                .environment(RemotelyComposition.Environment.ANDROID)
                .platformName("android")
                .applicationDirectory(directory)
                .capabilities(RemotelyComposition.Capabilities.browser().with(RemotelyComposition.Capability.NATIVE_RENDERING, RemotelyComposition.Capability.PRIMARY_SCREEN))
                .configManager(config)
                .apiClient(api)
                .scheduler(application.scheduler())
                .clock(Clock.system())
                .reSyncIdentityProvider(identity)
                .reSyncFrameTransportFactory(transports)
                .reSyncFlowClientFactory(flows)
                .serverSettingsRegistryStorage(ignored -> ServerSettingsRegistryStorage.unavailable())
                .storageBreakdownStore(view.hostActions().persistentStore("storage-breakdown"), 1_500_000)
                .serverUiCapabilityProvider(ServerUiCapabilityProvider.api(api))
                .preparationHook(host::attach)
                .collaboration(ignored -> collaboration(account))
                .initializationHook(value -> value.collaboration().attach(value))
                .build();
        client = new RemotelyClient(composition);
        files = new AndroidFiles(application.getContentResolver(), () -> application.pickUpload(view), view::execute);
        client.initialize();
        ServerManagerScreen screen = view.manager().getDesktopSuperScreen() instanceof ServerManagerScreen existing
                ? existing : new ServerManagerScreen(null, client);
        screen.enableNavigation();
        notice = new AndroidSessionNotice(application, host, client, config, application.scheduler(), application::execute,
                value -> application.connections(this, value), AndroidDiagnostics.enabled(application));
        host.notice(notice);
        notice.start();
        config.connectUi(studio, application.http());
        assetPreparation = Async.supplyAsync(() -> MinecraftAssetsManager.prepare(config, directory));
        assetPreparation.thenAccept(assets -> view.execute(() -> {
            if (closeAttempt != null) return;
            view.gameAssets().source(assets.getAssetSource());
            Screen current = view.manager().getCurrentScreen();
            assets.requestStartupProvision(current instanceof ReScreen active ? active : screen);
        }));
        return screen;
    }

    public void connectionSettings() {
        view.execute(() -> {
            if (closeAttempt != null || host == null) return;
            Screen current = view.manager().getCurrentScreen();
            if (current instanceof SettingsScreen settings && "global-settings".equals(settings.getDesktopAppId())
                    && settings.navigateRoute("Connections")) return;
            if (current instanceof ReScreen) host.openSettings(current, "Connections");
        });
    }

    private CollaborationComposition collaboration(NativeCollaborationAccount account) {
        try { recovery = new AndroidCollaborationRecovery(directory.resolve("collaboration"), account::recoveryAccount); }
        catch (IOException failure) { throw new IllegalStateException("Collaboration Recovery Could Not Be Opened", failure); }
        ServerCollaborationClient.Transport requests = new ServerCollaborationClient.Transport() {
            @Override public Async<String> request(String method, String path, String body) { return ReStudioCommunityProviders.current().collaborationRequest(method, path, body); }
            @Override public Async<String> requestDrain(String path, String body, String proof) { return ReStudioCommunityProviders.current().collaborationDrainRequest(path, body, proof); }
        };
        CollaborationComposition composition = new CollaborationComposition(new ServerCollaborationClient(requests), application.sockets(), Clock.system(),
                application.scheduler(), account, account::subject, recovery);
        composition.runtime().diagnostics(AndroidCrashes::collaboration);
        ReStudio studio = ReStudio.getInstance();
        AuthStateListener listener = new AuthStateListener() {
            @Override public void onLogin(String email) { composition.accountChanged(); }
            @Override public void onLogout() { composition.accountChanged(); }
            @Override public void onSessionExpired() { composition.accountChanged(); }
            @Override public void onSessionStateChanged(SessionState state) { composition.accountChanged(); }
        };
        studio.addListener(listener);
        composition.onClose(() -> studio.removeListener(listener));
        Runnable changed = composition::accountChanged;
        var community = ReStudioCommunityProviders.current();
        community.addAccountChangeListener(changed);
        composition.onClose(() -> community.removeAccountChangeListener(changed));
        return composition;
    }

    public synchronized Async<Void> close() {
        if (closeAttempt != null && (!closeAttempt.isDone() || closeAttempt.failure() == null)) return closeAttempt;
        Async<Void> attempt = Async.pending();
        closeAttempt = attempt;
        try {
            closeStage = "Asset Preparation";
            if (assetPreparation != null) assetPreparation.cancel();
            if (config != null) {
                config.disconnectUi();
                config.closePanorama();
            }
            closeStage = "Session Notice";
            if (notice != null) notice.close();
            closeStage = "Client Drain";
            Async<Void> closed = client == null ? Async.completed(null) : client.drainedClose();
            closed.thenCompose(ignored -> {
                Async<Void> detached = Async.pending();
                application.execute(() -> {
                    try {
                        closeStage = "Android Host";
                        if (host != null) host.close();
                        closeStage = "File Editors";
                        if (files != null) files.close();
                        closeStage = "Hosted Requests";
                        if (hosted != null) hosted.close();
                        detached.complete(null);
                    } catch (Throwable failure) { detached.fail(failure); }
                });
                return detached;
            }).thenCompose(ignored -> Async.supplyAsync(() -> {
                closeStage = "Collaboration Storage";
                if (recovery != null) recovery.close();
                closeStage = "Option Catalog";
                if (!catalogRestored) {
                    OptionCatalogCache.restore(previousCatalog);
                    catalogRestored = true;
                }
                closeStage = "Resource Storage";
                if (storage != null) storage.close();
                closeStage = "Complete";
                return null;
            })).whenComplete((ignored, failure) -> {
                if (failure == null) attempt.complete(null);
                else attempt.fail(failure);
            });
        } catch (Throwable failure) { attempt.fail(failure); }
        return attempt;
    }

    String closeStage() { return closeStage.equals("Client Drain") && client != null ? "Client Drain: " + client.closeStage() : closeStage; }
}
