package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import redxax.oxy.remotely.hosted.HostedResourceHost;
import redxax.oxy.remotely.hosted.HostedResources;
import redxax.oxy.remotely.hosted.HostedResources.ModpackSelection;
import redxax.oxy.remotely.ui.server.ServerScreenHost.Action;
import redxax.oxy.remotely.ui.server.ServerScreenHost.ActionAvailability;
import redxax.oxy.remotely.ui.server.ServerScreenHost.HostView;
import restudio.rebase.content.ContentModels;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.marketplace.HostedModpackSelection;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.ui.screens.resources.ResourceBrowserScreen;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.NotificationDetails;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

public final class ServerCreationFlow {
    private ServerCreationFlow() { }

    public static ActionAvailability reactorAction(Action action, Object target, boolean authenticated) {
        String verb = action == Action.CREATE_SERVER ? "Create A Server" : "Browse Modpacks";
        if (!authenticated) return ActionAvailability.disabled("Sign In To " + verb);
        return "RESTUDIO_MARKER".equals(target) ? ActionAvailability.enabled() : ActionAvailability.disabled("Choose ReStudio To " + verb);
    }

    public static void openModpacks(Screen parent, HostView remote, RemotelyClient client, ResourceMarketplaceProviderAdapter marketplace,
                                    HostedResourceHost resources, RemotelyConfigStore config, Consumer<Screen> open, Consumer<ModpackSelection> install) {
        Consumer<ModpackSelection> select = remote != null ? install : selection -> open.accept(new ResourcePoolScreen(parent, client,
                new HostedModpackSelection(selection.name(), selection.provider(), selection.projectId(), selection.versionId(),
                        selection.versionNumber(), selection.downloadUrl(), selection.minecraftVersion(), selection.loader())));
        HostedResources context = new HostedResources(marketplace, resources.api(), "", "", "", resources, config, null, null, select);
        open.accept(ResourceBrowserScreen.createCached(parent, marketplace, context, ResourceType.MODPACK, true, remote, remote == null, null));
    }

    public static ContentModels.ServerCreation serverInput(RemoteServerConfigurationTarget target, Map<String, String> files) {
        Map<String, String> profile = new LinkedHashMap<>();
        profile.put("instanceId", UUID.randomUUID().toString());
        profile.put("name", target.name());
        profile.put("version", target.version());
        profile.put("modLoader", target.modLoader().name());
        profile.put("modLoaderVersion", target.modLoaderVersion());
        profile.put("serverSoftware", target.software());
        profile.put("serverBuildNumber", target.build());
        profile.put("serverSoftwareCategories", String.join(",", target.serverSoftwareCategories()));
        profile.put("serverSoftwareCompatibility", String.join(",", target.serverSoftwareCompatibility()));
        return new ContentModels.ServerCreation(profile, files, "");
    }

    public static ContentModels.PackInstall packInput(ModpackSelection selection) {
        var source = new ContentModels.Selection(selection.provider(), selection.projectId(), selection.versionId(), ResourceType.MODPACK);
        return new ContentModels.PackInstall(ContentModels.Namespace.SERVER, source, null);
    }

    public static void runDirectSetup(Screen parent, RemotelyClient client, String title, String detail, BooleanSupplier current, Runnable updated,
                                      Function<Consumer<ControllerOperation>, Async<ClientServerView>> submit) {
        var notice = new Notification.Builder().message(title).description(detail).loading(true).autoSlideOut(false).type(Notification.Type.INFO).build();
        Consumer<ControllerOperation> progress = receipt -> client.getHost().execute(() -> {
            if (current.getAsBoolean()) notice.update().description(receipt.detail()).progress(Math.max(0, receipt.progress()), 100).commit();
        });
        Async.completed(progress).thenCompose(submit).whenComplete((created, failure) -> client.getHost().execute(() -> {
            if (!current.getAsBoolean() || failure instanceof Async.Cancellation) { notice.dismiss(); return; }
            if (failure != null) {
                notice.update().message("Controller Server Setup Failed").description(NotificationDetails.describe(failure))
                        .cause(failure).type(Notification.Type.ERROR).loading(false).autoSlideOut(true).commit();
                return;
            }
            updated.run();
            notice.update().message("Server Added").description(created.name).type(Notification.Type.SUCCESS).loading(false).autoSlideOut(true).commit();
            if (ScreenManager.getInstance().isScreenActive(parent)) client.openInstanceInTerminal(parent, created);
        }));
    }
}
