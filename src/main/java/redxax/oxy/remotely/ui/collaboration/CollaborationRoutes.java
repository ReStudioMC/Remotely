package redxax.oxy.remotely.ui.collaboration;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.collaboration.CollaborationReSyncTransport;
import redxax.oxy.remotely.collaboration.CollaborationSettings;
import redxax.oxy.remotely.ui.integrations.luckperms.LuckPermsDashboardScreen;
import redxax.oxy.remotely.data.integrations.luckperms.ReSyncLuckPermsClient;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncCollaborationClient;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.flow.ui.FlowEditorScreen;
import redxax.oxy.remotely.ui.server.ServerConfigurationScreen;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.ui.server.WorldHistoryNavigation;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerRewindScreen;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.backend.feature.RewindFeature;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import restudio.rebase.resource.ResourceType;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.ui.screens.resources.ResourceBrowserScreen;
import restudio.rebase.ui.screens.resources.ResourceRoute;
import restudio.rebase.resource.marketplace.ResourceOverviewProvider;
import restudio.rebase.resource.provider.ResourceCompatibilityTokens;
import restudio.rebase.ui.screens.resources.ResourceOverviewScreen;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenRoute;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.screens.DesktopWindowsOverlay;
import restudio.rescreen.ui.widgets.ScreenWindowWidget;
import restudio.rescreen.ui.rescreen.ReScreen;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayList;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

public final class CollaborationRoutes {
    private final RemotelyClient client;
    private final CollaborationComposition composition;
    private final Map<String, Factory> factories;

    @FunctionalInterface
    private interface Factory {
        Async<Void> open(Screen parent, Object target, String state, BooleanSupplier current);
    }

    public CollaborationRoutes(RemotelyClient client, CollaborationComposition composition) {
        this.client = client;
        this.composition = composition;
        factories = Map.of("settings", this::settings, "resources", this::resources, "resource", this::resource, "details", this::details, "resync", this::resync,
                "rewind", this::rewind, "player", this::player, "map", this::map, "permissions", this::permissions);
    }

    public Async<Void> navigate(Screen parent, List<Screen> open, Object target, String id, String state, BooleanSupplier current) {
        try {
            Factory factory = factories.get(id);
            if (factory == null || target == null || !current.getAsBoolean()) return unavailable();
            if (target instanceof ReSyncFlowClient source && List.of("resync", "permissions").contains(id)) {
                int generation = source.collaborationGeneration();
                BooleanSupplier admitted = () -> current.getAsBoolean() && client.getFlowManager().existingFlowClient(source.getServerId()) == source
                        && source.isConnectedState() && source.handshakeObservation().authenticated() && source.collaborationGeneration() == generation;
                if (!admitted.getAsBoolean()) return unavailable();
                if (id.equals("resync")) return resync(parent, target, state, admitted);
                for (Screen screen : open) {
                    ScreenRoute route = screen.screenRoute();
                    if (route != null && route.target() == source && route.id().equals(id) && screen.navigateRoute(state)) {
                        reveal(screen);
                        return Async.completed(null);
                    }
                }
                return factory.open(parent, target, state, admitted);
            }
            String resource = composition.cursorResource(target);
            boolean owned = !resource.isBlank() && composition.cursorTarget(resource) == target;
            String service = host().collaborationServiceId(target);
            if (!owned && service.isBlank()) return unavailable();
            CollaborationGuestTarget guest = composition.guest(target);
            if (CollaborationComposition.isGuest(target) && (guest == null || !guest.active())) return unavailable();
            BooleanSupplier admitted = () -> current.getAsBoolean() && (owned ? composition.cursorTarget(resource) == target : service.equals(host().collaborationServiceId(target)))
                    && (!"settings".equals(id) || host().configurationAccess(target) != ServerSettingsFeature.Access.NONE)
                    && (guest == null ? !CollaborationComposition.isGuest(target) : guest.active() && composition.guest(target) == guest
                    && (!(id.equals("resources") || id.equals("resource")) || guest.capabilities().action("content.inventory").available()));
            if (guest != null && (id.equals("resources") || id.equals("resource")) && !guest.capabilities().action("content.inventory").available()) return unavailable();
            if ("settings".equals(id) && host().configurationAccess(target) == ServerSettingsFeature.Access.NONE) return unavailable();
            if (guest != null && "player".equals(id) && !guest.capabilities().action("players.list").available()) return unavailable();
            if (id.equals("player") || id.equals("map")) return factory.open(parent, target, state, admitted);
            for (Screen screen : open) {
                ScreenRoute route = screen.screenRoute();
                if (route != null && (route.target() == target || (id.equals("resources") || id.equals("resource")) && sameTarget(route.target(), target))
                        && route.id().equals(id) && admitted.getAsBoolean() && screen.navigateRoute(state)) {
                    reveal(screen);
                    return Async.completed(null);
                }
            }
            return factory.open(parent, target, state, admitted);
        } catch (RuntimeException failure) { return Async.failed(failure); }
    }

    private Async<Void> resync(Screen parent, Object target, String state, BooleanSupplier current) {
        FlowManager manager = client.getFlowManager();
        if (manager == null) return unavailable();
        if (!(target instanceof ReSyncFlowClient)) {
            CollaborationGuestTarget guest = composition.guest(target);
            Async<ReSyncFlowClient> connection;
            if (guest != null) {
                connection = CollaborationReSyncTransport.ensure(guest, manager, client.getComposition().scheduler())
                        .thenApply(ignored -> manager.existingFlowClient(guest.reSyncServerId()));
            } else {
                var server = host().serverView(target);
                if (server == null || !current.getAsBoolean()) return unavailable();
                connection = manager.resolveReSyncProfile(host().identity(target).id(), server).thenCompose(resolution -> {
                    if (!current.getAsBoolean() || resolution == null || !resolution.available()) return Async.failed(new IllegalStateException("ReSync Is Unavailable"));
                    Async<ReSyncFlowClient> ready = Async.pending();
                    client.getHost().execute(() -> {
                        if (!current.getAsBoolean()) { ready.cancel(); return; }
                        host().openReSyncStudio(parent, server);
                        awaitReSyncConnection(resolution.serverId(), current, ready, System.nanoTime() + Duration.ofSeconds(30).toNanos());
                    });
                    return ready;
                });
            }
            return connection.thenCompose(source -> {
                if (source == null || !current.getAsBoolean()) return unavailable();
                composition.bindReSyncTarget(source, target);
                return resync(parent, source, state, current);
            });
        }
        ReSyncFlowClient source = (ReSyncFlowClient) target;
        int generation = source.collaborationGeneration();
        boolean home = "home".equals(state);
        ReSyncCollaborationClient.Resource resource = source.collaboration().resource(state);
        BooleanSupplier admitted = () -> current.getAsBoolean() && manager.existingFlowClient(source.getServerId()) == source
            && source.isConnectedState() && source.handshakeObservation().authenticated() && generation == source.collaborationGeneration()
            && source.collaboration().current(source.getServerId(), generation) && (home || resource != null && resource.equals(source.collaboration().resource(state)));
        if (!admitted.getAsBoolean()) return unavailable();
        Async<Void> result = Async.pending();
        Async<Void> loaded = home ? Async.completed(null) : source.readCollaborationResource(state, admitted);
        result.onCancel(loaded::cancel);
        loaded.whenComplete((ignored, failure) -> client.getHost().execute(() -> {
            if (result.isDone()) return;
            if (failure != null) { result.fail(failure); return; }
            if (!admitted.getAsBoolean()) { result.cancel(); return; }
            String key = home ? "home" : resource.type() + ':' + resource.id();
            manager.openStudioDocument(source.getServerId(), key, screen -> {
                if (!result.isDone() && admitted.getAsBoolean()) {
                    if (home) screen.openStudioHome();
                    else screen.openWorkspaceResource(resource.type(), resource.id());
                }
            });
            awaitReSync(source, state, admitted, result, System.nanoTime() + Duration.ofSeconds(30).toNanos());
        }));
        return result;
    }

    private void awaitReSyncConnection(String server, BooleanSupplier current, Async<ReSyncFlowClient> result, long deadline) {
        if (result.isDone()) return;
        if (!current.getAsBoolean()) { result.cancel(); return; }
        ReSyncFlowClient source = client.getFlowManager().existingFlowClient(server);
        if (source != null && source.isConnectedState() && source.handshakeObservation().authenticated()) result.complete(source);
        else if (System.nanoTime() >= deadline) result.fail(new IllegalStateException("The ReSync Connection Could Not Open"));
        else client.getComposition().scheduler().schedule(() -> client.getHost().execute(() -> awaitReSyncConnection(server, current, result, deadline)), Duration.ofMillis(100));
    }

    private void awaitReSync(ReSyncFlowClient source, String state, BooleanSupplier current, Async<Void> result, long deadline) {
        if (result.isDone()) return;
        if (!current.getAsBoolean()) { result.cancel(); return; }
        FlowEditorScreen screen = FlowEditorScreen.getStudioScreen(source.getServerId());
        ScreenRoute route = screen == null ? null : screen.screenRoute();
        if (route != null && route.target() == source && route.id().equals("resync") && route.state().equals(state)) {
            reveal(screen);
            result.complete(null);
        } else if (System.nanoTime() >= deadline) result.fail(new IllegalStateException("The ReSync View Could Not Open"));
        else client.getComposition().scheduler().schedule(() -> client.getHost().execute(() -> awaitReSync(source, state, current, result, deadline)), Duration.ofMillis(100));
    }

    private Async<Void> details(Screen parent, Object target, String state, BooleanSupplier current) {
        ServerDetailsScreen screen = new ServerDetailsScreen(parent, client, target);
        Async<Void> opened = screen.collaborationInitialRoute(state, current);
        Async<Void> result = Async.withTimeout(opened, client.getComposition().scheduler(), Duration.ofSeconds(30));
        result.onCancel(opened::cancel);
        result.whenComplete((ignored, failure) -> { if (failure != null) opened.cancel(); });
        client.getHost().setScreen(screen);
        return result;
    }

    private Async<Void> settings(Screen parent, Object target, String state, BooleanSupplier current) {
        if (host().configurationAccess(target) == ServerSettingsFeature.Access.NONE) return unavailable();
        CollaborationGuestTarget guest = composition.guest(target);
        Async<ServerConfigurationScreen> preparation = guest == null
                ? Async.completed(ServerConfigurationScreen.shared(parent, target, client, host(), state))
                : CollaborationSettings.prepare(parent, client, host(), guest, state, null, current);
        Async<Void> opened = Async.pending();
        opened.onCancel(preparation::cancel);
        preparation.whenComplete((screen, failure) -> client.getHost().execute(() -> {
            if (opened.isDone()) return;
            try {
                if (failure != null) { opened.fail(failure); return; }
                if (!current.getAsBoolean()) { opened.cancel(); return; }
                Async<Void> admission = screen.routeAdmission(current);
                opened.onCancel(admission::cancel);
                admission.whenComplete((ignored, error) -> {
                    if (error == null) opened.complete(null);
                    else opened.fail(error);
                });
                opened.whenComplete((ignored, error) -> {
                    if (error != null) client.getHost().execute(() -> {
                        Screen shown = screen.settingsOwner();
                        DesktopWindowsOverlay desktop = ScreenManager.getInstance().getDesktopWindowsOverlay();
                        if (desktop != null && desktop.getWindowForScreen(shown) != null) desktop.requestCloseWindowForScreen(shown);
                        else if (client.getHost().getCurrentScreen() == shown) shown.close();
                    });
                });
                client.getHost().setScreen(screen);
            } catch (RuntimeException error) { opened.fail(error); }
        }));
        Async<Void> result = Async.withTimeout(opened, client.getComposition().scheduler(), Duration.ofSeconds(30));
        result.onCancel(opened::cancel);
        result.whenComplete((ignored, failure) -> { if (failure != null) opened.cancel(); });
        return result;
    }

    private Async<Void> rewind(Screen parent, Object target, String state, BooleanSupplier current) {
        CollaborationGuestTarget guest = composition.guest(target);
        return (guest == null ? Async.completed(null) : guest.controller().ready().thenApply(ignored -> (Void) null)).thenCompose(ignored -> {
            String server = host().identity(target).id();
            RewindFeature feature = host().rewindFeature(target);
            if (server == null || server.isBlank() || !feature.capability().available() || !current.getAsBoolean()) return unavailable();
            ServerRewindScreen screen = new ServerRewindScreen(parent, client, server, feature);
            screen.screenRoute(new ScreenRoute(target, "rewind", ""));
            if (!screen.navigateRoute(state)) return unavailable();
            client.getHost().setScreen(screen);
            return Async.completed(null);
        });
    }

    private Async<Void> player(Screen parent, Object target, String state, BooleanSupplier current) {
        UUID id;
        String person = state.split(":", -1)[0];
        try { id = UUID.fromString(person.equals("server") ? "00000000-0000-0000-0000-000000000000" : person); }
        catch (IllegalArgumentException invalid) { return unavailable(); }
        PlayerManagerController controller = PlayerManagerController.getOrCreate(target);
        if (!current.getAsBoolean()) return unavailable();
        UnifiedPlayer player = controller.getOnlinePlayers().stream().filter(value -> id.equals(value.getUuid())).findFirst().orElseGet(() -> new UnifiedPlayer(id, ""));
        return WorldHistoryNavigation.openPlayer(parent, controller, player, state) ? Async.completed(null) : unavailable();
    }

    private Async<Void> reSync(Object target) {
        CollaborationGuestTarget guest = composition.guest(target);
        return guest == null ? Async.completed(null) : CollaborationReSyncTransport.open(guest, client.getFlowManager(), client.getComposition().scheduler()).thenApply(ignored -> null);
    }

    private Async<Void> map(Screen parent, Object target, String state, BooleanSupplier current) {
        if (state.isBlank() || state.length() > 192 || state.indexOf('/') >= 0 || state.indexOf('\\') >= 0 || state.equals("..")) return unavailable();
        CollaborationGuestTarget guest = composition.guest(target);
        if (guest != null && guest.worldMapAvailable()) {
            return CollaborationComposition.openWorldMap(parent, client, guest, state, current).thenApply(ignored -> null);
        }
        Async<Void> ready = guest == null ? Async.completed(null)
                : CollaborationReSyncTransport.ensure(guest, client.getFlowManager(), client.getComposition().scheduler());
        return ready.thenCompose(ignored -> {
            if (!current.getAsBoolean()) return unavailable();
            String server = PlayerManagerController.getOrCreate(target).getReSyncServerId();
            WorldHistoryNavigation.openMap(parent, target, state, client.getFlowManager(), server);
            return Async.completed(null);
        });
    }

    private Async<Void> permissions(Screen parent, Object target, String state, BooleanSupplier current) {
        return reSync(target).thenCompose(ignored -> {
            if (!current.getAsBoolean()) return unavailable();
            ReSyncLuckPermsClient permissions = target instanceof ReSyncFlowClient source ? source.luckPerms() : PlayerManagerController.getOrCreate(target).getLuckPermsClient();
            if (permissions == null || !permissions.isAvailable()) return unavailable();
            LuckPermsDashboardScreen screen = new LuckPermsDashboardScreen(parent, permissions);
            screen.screenRoute(new ScreenRoute(target, "permissions", state));
            if (!screen.navigateRoute(state)) return unavailable();
            client.getHost().setScreen(screen);
            return Async.completed(null);
        });
    }

    private ResourceBrowserScreen browser(Screen parent, Object target, ResourceType type, boolean replacement) {
        ResourceMarketplaceProvider marketplace = host().resourceSearchMarketplace(target);
        ResourceBrowserContext context = marketplace == null ? null : host().resourceSearchContext(target, marketplace);
        if (context == null || !context.hasInstance() || !sameTarget(context.resourceTarget(), target)) throw new IllegalStateException("Resources Are Unavailable");
        ResourceBrowserScreen screen = replacement ? ResourceBrowserScreen.forModpackReplacement(parent, marketplace, context, null)
                : ResourceBrowserScreen.createCached(parent, marketplace, context, type, context.isServer(), context.remoteHost(), false, null);
        if (!screen.navigateRoute(type.name() + (replacement ? ":replacement" : ""))) throw new IllegalArgumentException("Resource View Is Unavailable");
        return screen;
    }

    private Async<Void> resources(Screen parent, Object target, String state, BooleanSupplier current) {
        return resourceReady(target, current, admitted -> openResources(parent, target, state, admitted));
    }

    private Async<Void> openResources(Screen parent, Object target, String state, BooleanSupplier current) {
        ResourceType type = ResourceBrowserScreen.routeType(state);
        if (type == null) return unavailable();
        ResourceBrowserScreen screen = browser(parent, target, type, state.endsWith(":replacement"));
        if (!current.getAsBoolean()) return unavailable();
        client.getHost().setScreen(screen);
        return Async.completed(null);
    }

    private Async<Void> resource(Screen parent, Object target, String state, BooleanSupplier current) {
        return resourceReady(target, current, admitted -> openResource(parent, target, state, admitted));
    }

    private Async<Void> resourceReady(Object target, BooleanSupplier current, Function<BooleanSupplier, Async<Void>> open) {
        CollaborationGuestTarget guest = composition.guest(target);
        if (guest == null) return open.apply(current);
        Async<Void> result = Async.pending();
        BooleanSupplier admitted = () -> !result.isDone() && current.getAsBoolean() && guest.active() && composition.guest(target) == guest;
        guest.controller().ready().whenComplete((ignored, failure) -> client.getHost().execute(() -> {
            if (result.isDone()) return;
            try {
                if (!admitted.getAsBoolean()) result.cancel();
                else if (failure != null) result.fail(failure);
                else {
                    Async<Void> request = open.apply(admitted);
                    result.onCancel(request::cancel);
                    request.whenComplete((opened, error) -> {
                        if (error == null) result.complete(null);
                        else result.fail(error);
                    });
                }
            } catch (RuntimeException error) { result.fail(error); }
        }));
        Async<Void> bounded = Async.withTimeout(result, client.getComposition().scheduler(), Duration.ofSeconds(30));
        bounded.onCancel(result::cancel);
        bounded.whenComplete((ignored, failure) -> { if (failure != null) result.cancel(); });
        return bounded;
    }

    private Async<Void> openResource(Screen parent, Object target, String state, BooleanSupplier current) {
        ResourceRoute route = ResourceRoute.parse(state);
        ResourceMarketplaceProvider marketplace = host().resourceSearchMarketplace(target);
        ResourceBrowserContext context = marketplace == null ? null : host().resourceSearchContext(target, marketplace);
        if (context == null || !context.hasInstance() || !sameTarget(context.resourceTarget(), target)
                || route.mode() == ResourceOverviewProvider.Mode.INSTALL) return unavailable();
        String provider = marketplace.providers().stream().filter(value -> value.equalsIgnoreCase(route.provider())).findFirst().orElse(null);
        if (provider == null || !marketplace.supportsType(provider, route.type())) return unavailable();
        ReScreen owner = parent instanceof ReScreen screen && screen.screenRoute() != null && sameTarget(screen.screenRoute().target(), target)
                ? screen : new ServerDetailsScreen(parent, client, target);
        Object operation = context.captureOperation();
        BooleanSupplier admitted = () -> current.getAsBoolean() && context.hasInstance() && sameTarget(context.resourceTarget(), target)
                && context.isOperationCurrent(operation, null);
        if (!admitted.getAsBoolean()) return unavailable();
        Async<ResourceMarketplaceProvider.Details> source = marketplace.details(provider, route.project());
        Async<ResourceMarketplaceProvider.Details> request = Async.withTimeout(source, client.getComposition().scheduler(), Duration.ofSeconds(30));
        request.onCancel(source::cancel);
        Async<Void> result = Async.pending();
        List<Async<?>> pending = new ArrayList<>();
        pending.add(request);
        result.onCancel(() -> client.getHost().execute(() -> pending.forEach(Async::cancel)));
        request.whenComplete((details, failure) -> client.getHost().execute(() -> {
            if (result.isDone()) return;
            try {
                if (!admitted.getAsBoolean()) result.cancel();
                else if (failure != null) result.fail(failure);
                else if (details == null || details.card() == null || !route.project().equals(details.card().id()) || !provider.equalsIgnoreCase(details.card().provider())
                        || !resourceType(details, route.type())) result.fail(new IllegalStateException("Resource Is Unavailable"));
                else {
                    Async<ResourceOverviewScreen> preparation = context.prepareOverview(owner, marketplace, details.card().withType(route.type()), route.mode(), admitted);
                    Async<ResourceOverviewScreen> prepared = Async.withTimeout(preparation, client.getComposition().scheduler(), Duration.ofSeconds(30));
                    prepared.onCancel(preparation::cancel);
                    prepared.whenComplete((shown, error) -> { if (error != null) preparation.cancel(); });
                    pending.add(prepared);
                    if (result.isDone()) { prepared.cancel(); return; }
                    prepared.whenComplete((shown, error) -> client.getHost().execute(() -> {
                        if (result.isDone()) { if (shown != null) shown.removed(); return; }
                        try {
                            if (!admitted.getAsBoolean()) { if (shown != null) shown.removed(); result.cancel(); }
                            else if (error != null) result.fail(error);
                            else {
                                ScreenRoute shownRoute = shown == null ? null : shown.screenRoute();
                                if (shownRoute == null || !sameTarget(shownRoute.target(), target) || !shownRoute.id().equals("resource")
                                        || !route.sameResource(ResourceRoute.parse(shownRoute.state())) || !shown.navigateRoute(state)) {
                                    if (shown != null) shown.removed();
                                    result.fail(new IllegalStateException("Resource Details Changed"));
                                } else {
                                    reveal(shown);
                                    result.complete(null);
                                }
                            }
                        } catch (RuntimeException errorOpening) {
                            if (shown != null) shown.removed();
                            result.fail(errorOpening);
                        }
                    }));
                }
            } catch (RuntimeException error) { result.fail(error); }
        }));
        return result;
    }

    private boolean resourceType(ResourceMarketplaceProvider.Details details, ResourceType requested) {
        ResourceType declared = ResourceType.getTypeFromString(details.card().type());
        return declared == requested || requested == ResourceType.PLUGIN && declared == ResourceType.MOD
                && details.loaders() != null && details.loaders().stream().anyMatch(ResourceCompatibilityTokens::isPlugin);
    }

    private boolean sameTarget(Object left, Object right) {
        if (left == null || right == null) return false;
        if (left == right) return true;
        String resource = composition.cursorResource(left);
        if (!resource.isBlank() && resource.equals(composition.cursorResource(right))) return true;
        String service = host().collaborationServiceId(left);
        return !service.isBlank() && service.equals(host().collaborationServiceId(right));
    }

    private ServerScreenHost host() { return client.getHost().serverScreenHost(client); }

    private Async<Void> unavailable() { return Async.failed(new IllegalStateException("This View Is Not Available In Your Session")); }

    private void reveal(Screen screen) {
        DesktopWindowsOverlay desktop = ScreenManager.getInstance().getDesktopWindowsOverlay();
        ScreenWindowWidget window = desktop == null ? null : desktop.getWindowForScreen(screen);
        if (window != null) desktop.bringToFront(window);
        else if (client.getHost().getCurrentScreen() != screen) client.getHost().setScreen(screen);
    }
}
