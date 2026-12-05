package redxax.oxy.remotely.sunscreen;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.CollaborationSettings;
import restudio.rebase.backend.feature.ServerSettingsFeature;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.session.TerminalObservation;
import redxax.oxy.remotely.session.TerminalSessionManager.TargetStamp;
import redxax.oxy.remotely.session.TerminalSessionManager.TerminalPartition;
import redxax.oxy.remotely.sunscreen.api.PlayerBridge;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.MenuClose;
import redxax.oxy.remotely.ui.server.NewTerminalTargetProvider;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.ServerTerminal;
import redxax.oxy.remotely.ui.server.ServerTerminalPlatform;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.RemoteFileSystemProvider.FileEntry;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.backend.TerminalSessionProvider;
import restudio.rebase.collaboration.CollaborationAccess;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.GuestConnection;
import restudio.rebase.collaboration.ServerCollaborationModels.Authorization;
import restudio.rebase.collaboration.ServerCollaborationModels.Scope;
import restudio.rebase.collaboration.ServerCollaborationModels.Server;
import restudio.rebase.content.ContentResourceUi;
import restudio.rebase.restudio.api.models.ServerModels.ClientServerView;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import restudio.rebase.resource.marketplace.ResourceBrowserContext;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProvider;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter;
import restudio.rebase.resource.marketplace.ResourceMarketplaceProviderAdapter.VersionContext;
import restudio.rebase.resource.provider.AsyncCurseForgeProvider;
import restudio.rebase.resource.provider.ResourceProviderCatalog;
import restudio.rebase.resource.provider.ResourceProviderTransport;
import restudio.rebase.resource.provider.jvm.CurseForgeCredentials;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.screens.resources.ResourceContainerItem;
import restudio.rebase.ui.screens.resources.ResourceContainerProvider;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.util.JsonTreeParser;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

public final class PlayerTarget implements GuestConnection, AutoCloseable {
    private final PlayerBridge bridge;
    private final Authorization authorization;
    private final CollaborationAccess.Grant grant;
    private final Server server;
    private final CollaborationGuestTarget guest;
    private final TerminalObservation.Admission admission;
    private ResourceMarketplaceProviderAdapter marketplace;
    private AutoCloseable console;
    private InitialListing initialListing;
    private boolean initialListingStarted;
    private long consoleGeneration;
    private volatile boolean closed;

    private record InitialListing(RemotePath root, long startedAt, Async<List<FileEntry>> request) { }

    public PlayerTarget(PlayerBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge);
        PlayerBridge.Access access = bridge.access();
        var stamp = new CollaborationAccess.Stamp(new CollaborationAccess.Issuer(CollaborationAccess.Kind.LOCAL, access.issuer(), access.epoch()),
                new CollaborationAccess.Principal(access.player()), new CollaborationAccess.Target(access.server(), access.generation()), access.session(), access.revision());
        grant = new CollaborationAccess.Grant(stamp, access.permissions(), access.scopes().stream().map(scope ->
                new CollaborationAccess.Scope(scope.root(), scope.recursive(), Set.copyOf(scope.actions()))).toList(), false, false, access.leaseExpiresAt(), access.expiresAt());
        authorization = new Authorization(access.session(), access.player(), access.server(), access.generation(), access.revision(), List.copyOf(access.permissions()),
                access.scopes().stream().map(scope -> new Scope(scope.root(), scope.recursive(), scope.actions())).toList(), false, access.leaseExpiresAt().toString(), access.expiresAt().toString());
        server = new Server(access.server(), access.ownerId(), access.sourceId(), "PLUGIN", access.name(), access.revision(), true, null);
        Map<String, CapabilityDescriptor> actions = new LinkedHashMap<>();
        access.actions().forEach(action -> actions.put(action, CapabilityDescriptor.supported(action)));
        guest = new CollaborationGuestTarget(access.player(), server, authorization, actions, this, CollaborationWire.MAX_PAYLOAD_BYTES, this::active,
                (action, input) -> response(bridge.world(action, JsonTreeParser.write(input)), JsonTreeParser::parseStrict));
        guest.view().version = bridge.serverVersion();
        guest.view().loader = bridge.serverLoader();
        admission = new TerminalObservation.Admission(new TargetStamp(TerminalPartition.guest(grant), server.id(), access.session()), guest::active, changed -> {
            guest.capabilities().addCapabilityListener(changed);
            return () -> guest.capabilities().removeCapabilityListener(changed);
        }, "");
    }

    public CollaborationGuestTarget guest() { return guest; }
    @Override public boolean active() { return !closed && bridge.active(); }
    @Override public String userId() { return authorization.participantId(); }
    @Override public Server server() { return server; }
    @Override public Authorization authorization() { return authorization; }
    @Override public CollaborationAccess.Grant admittedGrant() { return grant; }
    @Override public boolean requiresVersionedSaves() { return true; }
    @Override public String metadataStamp() { return authorization.sessionId(); }

    @Override public Async<JsonObject> request(String action, String path, JsonObject arguments) {
        if (!active()) return Async.failed(new SecurityException("Player Controller Access Ended"));
        if (!bridge.access().actions().contains(action)) return Async.failed(new UnsupportedOperationException("Player Controller Action Is Unavailable"));
        if ("terminal.view".equals(action)) connectConsole();
        return response(bridge.request(action, path, JsonTreeParser.write(arguments)), text -> JsonTreeParser.parseStrict(text).getAsJsonObject());
    }

    private synchronized void connectConsole() {
        if (closed) throw new IllegalStateException("Player Controller Access Ended");
        if (console != null) return;
        long generation = ++consoleGeneration;
        AutoCloseable stream = bridge.observeConsole(guest.terminal()::output, failure -> consoleEnded(generation));
        if (generation == consoleGeneration) console = stream;
        else closeStream(stream);
    }

    private synchronized void consoleEnded(long generation) {
        if (closed || generation != consoleGeneration) return;
        consoleGeneration++;
        closeStream(console);
        console = null;
        guest.terminal().failed("Player Console Stream Ended");
    }

    private static void closeStream(AutoCloseable stream) {
        if (stream == null) return;
        try { stream.close(); }
        catch (Exception ignored) { }
    }

    private <T> Async<T> response(CompletableFuture<String> call, Function<String, T> decode) {
        return JvmAsyncBridge.fromFuture(call).thenApply(text -> {
            if (!active()) throw new SecurityException("Player Controller Access Ended");
            return decode.apply(text);
        });
    }

    public ServerDetailsScreen root(RemotelyClient client) {
        guest.refreshMetadata();
        if (guest.capabilities().action("server.state").available()) guest.capabilities().status(guest.view());
        ServerDetailsScreen screen = new ServerDetailsScreen(null, client, guest.view());
        screen.enableNavigation();
        return screen;
    }

    void preflightFiles() {
        if (initialListingStarted || !hasSingleFileRoot()) return;
        List<RemotePath> roots = guest.files().roots();
        initialListingStarted = true;
        RemotePath root = roots.getFirst();
        initialListing = new InitialListing(root, System.nanoTime(), guest.files().ls(root));
    }

    boolean hasSingleFileRoot() {
        return active() && guest.capabilities().action("file.list").available() && guest.files().roots().size() == 1;
    }

    int filesView(FileExplorerScreen explorer) {
        var view = explorer.collaborationView();
        if (!active() || view.provider() != guest.files() || view.target() != guest.view()) return 0;
        List<RemotePath> roots = guest.files().roots();
        return roots.size() == 1 && roots.getFirst().equals(view.path()) ? MenuClose.FILES : MenuClose.FOLDER;
    }

    private Async<List<FileEntry>> takeInitialListing(RemotePath root) {
        InitialListing listing = initialListing;
        initialListing = null;
        initialListingStarted = true;
        if (listing == null) return null;
        if (active() && listing.root().equals(root) && System.nanoTime() - listing.startedAt() <= TimeUnit.SECONDS.toNanos(5)
                && (!listing.request().isDone() || listing.request().failure() == null)) return listing.request();
        listing.request().cancel();
        return null;
    }

    private ResourceMarketplaceProviderAdapter marketplace() {
        if (marketplace == null) {
            var transport = new ResourceProviderTransport(new JvmHttpTransport(), TaskSchedulers.current());
            Clock clock = Clock.system();
            marketplace = new ResourceMarketplaceProviderAdapter(ResourceProviderCatalog.instantiate(false, definition ->
                    definition.credentialPolicy() == ResourceProviderCatalog.CredentialPolicy.API_KEY
                            ? new AsyncCurseForgeProvider(transport, clock, CurseForgeCredentials.bundled())
                            : ResourceProviderCatalog.createAsync(definition, transport, clock)), VersionContext.empty(), true);
        }
        return marketplace;
    }

    public ServerScreenHost serverHost(ApplicationHost app) {
        return new ServerScreenHost() {
            @Override public ApplicationHost application() { return app; }
            @Override public CollaborationGuestTarget collaborationGuest(Object target) {
                return (target == guest || target == guest.view()) && guest.active() ? guest : null;
            }
            @Override public boolean supports(Action action) {
                return action == Action.FILE_EXPLORER && guest.capabilities().action("file.list").available()
                        || action == Action.WORLD && guest.worldMapAvailable()
                        || action == Action.SERVER_CONFIGURATION && guest.configurationAccess() != ServerSettingsFeature.Access.NONE;
            }
            private ContentResourceUi resources(Object target) {
                if (collaborationGuest(target) == null || !guest.controllerAvailable() || !guest.capabilities().action("content.inventory").available()) return null;
                return guest.resources(marketplace());
            }
            @Override public ResourceContainerProvider resourceSearchProvider(Object target) {
                ContentResourceUi ui = resources(target);
                return ui == null ? null : ui.provider();
            }
            @Override public ResourceMarketplaceProvider resourceSearchMarketplace(Object target) {
                ContentResourceUi ui = resources(target);
                return ui == null ? null : ui.marketplace();
            }
            @Override public ResourceBrowserContext resourceSearchContext(Object target, ResourceMarketplaceProvider marketplace) {
                return resources(target);
            }
            @Override public Async<List<ResourceContainerItem>> serverResources(Object target) {
                ContentResourceUi ui = resources(target);
                return ui == null ? Async.completed(List.of()) : ui.provider().load(false);
            }
            @Override public NewTerminalTargetProvider newTerminalTargetProvider() { return targets -> Async.completed(guest.view()); }
            @Override public TerminalSessionProvider localTerminalProvider(String id) { throw new UnsupportedOperationException("Local Terminals Are Unavailable"); }
            @Override public Async<TerminalObservation.Admission> terminalAdmission(Object target) {
                return Async.completed(collaborationGuest(target) == null ? TerminalObservation.Admission.unavailable("Player Controller Access Ended") : admission);
            }
            @Override public ServerTerminalPlatform terminalPlatform(RemotelyServerApi api, ClientServerView server) {
                return new ServerTerminalPlatform() {
                    private final Access unavailable = new Access("Console Output Is Unavailable", Identifier.icon("terminal.png"), "", null);
                    @Override public boolean followsServerState() { return false; }
                    @Override public boolean replacesStatusPolling() { return true; }
                    @Override public boolean canAttachTerminal(ServerTerminal terminal) { return guest.capabilities().action("terminal.view").available(); }
                    @Override public boolean connectionLost(ServerTerminal terminal, String reason) { return true; }
                    @Override public Access access() {
                        return guest.capabilities().action("terminal.view").available() || guest.capabilities().action("terminal.sendCommand").available() ? null : unavailable;
                    }
                };
            }
            @Override public void configureTerminalInput(RemotelyServerApi api, ClientServerView server, TerminalWidget terminal) {
                if (!(terminal instanceof ServerTerminal view) || collaborationGuest(server) == null || !guest.capabilities().action("terminal.sendCommand").available()) {
                    terminal.disableFakeInput();
                    return;
                }
                terminal.enableFakeInput("> ", command -> {
                    if (view.current() && guest.active()) guest.terminal().sendCommand(command).whenComplete((ignored, failure) -> {
                        if (failure != null) app.execute(() -> { if (view.current()) Notification.error("Command Failed", failure); });
                    });
                });
            }
            @Override public void openFileExplorer(Screen current, ClientServerView server) { openFileExplorer(current, (Object) server); }
            @Override public void openFileExplorer(Screen current, Object target) {
                CollaborationComposition.openFiles(current, collaborationGuest(target), app, () -> collaborationGuest(target) == guest,
                        (screen, root) -> {
                            Async<List<FileEntry>> request = takeInitialListing(root);
                            if (request != null) screen.initialListing(root, guest.files(), request);
                        });
            }
            @Override public ServerSettingsFeature.Access configurationAccess(Object target) {
                return collaborationGuest(target) == null ? ServerSettingsFeature.Access.NONE : guest.configurationAccess();
            }
            @Override public void openServerConfiguration(Screen current, ClientServerView server) { openServerConfiguration(current, (Object) server); }
            @Override public void openServerConfiguration(Screen current, Object target) {
                if (collaborationGuest(target) != null) CollaborationSettings.open(current, RemotelyClient.INSTANCE, this, guest);
            }
            @Override public void openWorld(Screen current, ClientServerView server) {
                CollaborationComposition.openWorldMap(current, RemotelyClient.INSTANCE, collaborationGuest(server), () -> collaborationGuest(server) == guest);
            }
        };
    }

    @Override public void close() {
        AutoCloseable stream;
        synchronized (this) {
            if (closed) return;
            closed = true;
            stream = console;
            console = null;
        }
        if (initialListing != null) initialListing.request().cancel();
        initialListing = null;
        closeStream(stream);
        guest.close();
        if (marketplace != null) marketplace.clearCatalogCache();
    }
}
