package redxax.oxy.remotely.ui.collaboration;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.collaboration.CollaborationGuestTarget;
import redxax.oxy.remotely.host.ApplicationHost;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerScreenHost.StorageFiles;
import restudio.rebase.backend.CapabilityIds;
import restudio.rebase.backend.FileExplorerProviders;
import restudio.rebase.backend.FileSpace;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.screens.DesktopWindowsOverlay;
import restudio.rescreen.ui.widgets.ScreenWindowWidget;

import java.util.List;
import java.time.Duration;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

public final class CollaborationFollow {
    private final RemotelyClient client;
    private final CollaborationComposition composition;
    private final ApplicationHost host;
    private final Function<Screen, CollaborationCursors.View> views;
    private final CollaborationRoutes routes;

    public CollaborationFollow(RemotelyClient client, CollaborationComposition composition) {
        this(client, composition, screen -> null);
    }

    public CollaborationFollow(RemotelyClient client, CollaborationComposition composition, Function<Screen, CollaborationCursors.View> views) {
        this.client = Objects.requireNonNull(client);
        this.composition = Objects.requireNonNull(composition);
        host = Objects.requireNonNull(client.getHost());
        this.views = Objects.requireNonNull(views);
        routes = new CollaborationRoutes(client, composition);
    }

    public boolean navigate(Screen parent, List<Screen> open, CollaborationLocation location) {
        return navigate(parent, open, location, () -> true);
    }

    public boolean navigate(Screen parent, List<Screen> open, CollaborationLocation location, BooleanSupplier current) {
        Async<Void> result = navigateAsync(parent, open, location, current);
        return !result.isDone() || result.failure() == null;
    }

    public Async<Void> navigateAsync(Screen parent, List<Screen> open, CollaborationLocation location, BooleanSupplier current) {
        return navigateAsync(parent, open, location, location == null ? null : composition.cursorTarget(location.serverId()), current);
    }

    public Async<Void> navigateAsync(Screen parent, List<Screen> open, CollaborationLocation location, Object target, BooleanSupplier current) {
        try {
            if (location == null || current == null) return unavailable();
            if (!current.getAsBoolean()) {
                Async<Void> result = Async.pending();
                result.cancel();
                return result;
            }
            if (target == null) return unavailable();
            List<Screen> screens = open == null ? List.of() : List.copyOf(open);
            if (!location.routeId().isBlank()) {
                if ((location.routeId().equals("resource") || location.routeId().equals("resources")) && !sameTarget(target, null, location)) return unavailable();
                return routes.navigate(parent, screens, target, location.routeId(), location.routeState(), current);
            }
            if (!location.files()) return server(parent, screens, target, location, current);
            CollaborationGuestTarget guest = composition.guest(target);
            if (CollaborationComposition.isGuest(target) && (guest == null || !guest.active())) return unavailable();
            String action = "editor".equals(location.surface()) ? "file.read" : "file.list";
            if (guest != null && (!guest.capabilities().action(action).available()
                    || guest.authorization().scopes().stream().noneMatch(scope -> CollaborationWire.contains(scope, action, location.path())))) return unavailable();
            StorageFiles files = host.serverScreenHost(client).storageFiles(target);
            RemoteFileSystemProvider provider = files.provider();
            if (guest == null && ("COLLABORATION".equalsIgnoreCase(provider.getMetadata("type")) || !provider.capability(CapabilityIds.FILES).available())) return unavailable();
            RemotePath root = files.root().normalize();
            RemotePath path = guest != null ? RemotePath.of(location.path())
                    : "/".equals(location.path()) ? root : root.resolve(location.path().substring(1)).normalize();
            if (guest == null && !path.startsWith(root)) return unavailable();
            return "editor".equals(location.surface()) ? editor(parent, screens, target, location, provider, root, path, current)
                    : files(parent, screens, target, location, provider, root, path, current);
        } catch (RuntimeException failure) {
            return Async.failed(failure);
        }
    }

    private Async<Void> unavailable() {
        return Async.failed(new IllegalStateException("This Location Is Not Available In Your Session"));
    }

    private Async<Void> server(Screen parent, List<Screen> open, Object target, CollaborationLocation location, BooleanSupplier current) {
        if (location.view().startsWith("settings:")) {
            return routes.navigate(parent, open, target, "settings", location.view().substring(9), current);
        }
        String view = "terminal".equals(location.surface()) ? "Terminal" : location.view();
        for (Screen screen : open) {
            if (screen instanceof ServerDetailsScreen details && details.collaborationNavigate(target, view)) {
                reveal(details);
                return Async.completed(null);
            }
        }
        ServerDetailsScreen details = new ServerDetailsScreen(parent, client, target);
        Async<Void> opened = details.collaborationInitialRoute(view, current);
        Async<Void> result = Async.withTimeout(opened, client.getComposition().scheduler(), Duration.ofSeconds(30));
        result.onCancel(opened::cancel);
        result.whenComplete((ignored, failure) -> { if (failure != null) opened.cancel(); });
        host.setScreen(details);
        return result;
    }

    private Async<Void> files(Screen parent, List<Screen> open, Object target, CollaborationLocation location,
                              RemoteFileSystemProvider provider, RemotePath root, RemotePath path, BooleanSupplier current) {
        for (Screen screen : open) {
            if (!(screen instanceof FileExplorerScreen explorer)) continue;
            for (FileExplorerScreen.CollaborationTab tab : explorer.collaborationTabs()) {
                if (!sameTarget(tab.target(), tab.provider(), location) || !sameProvider(tab.provider(), provider)) continue;
                if (location.tabId().equals(tab.tab().getCanonicalId()) && explorer.activateCollaborationTab(location.tabId(), current)) {
                    return revealAfter(explorer, explorer.collaborationNavigate(path, provider, true, current), current);
                }
            }
        }
        for (Screen screen : open) {
            if (!(screen instanceof FileExplorerScreen explorer)) continue;
            for (FileExplorerScreen.CollaborationTab tab : explorer.collaborationTabs()) {
                if (!sameTarget(tab.target(), tab.provider(), location) || !sameProvider(tab.provider(), provider)
                        || tab.tab().getCanonicalId().isBlank() || !explorer.activateCollaborationTab(tab.tab().getCanonicalId(), current)) continue;
                return revealAfter(explorer, explorer.collaborationNavigate(path, provider, true, current), current);
            }
        }
        FileExplorerScreen explorer = new FileExplorerScreen(parent, target, path, root, false, provider);
        Async<Void> result = explorer.collaborationInitialDirectory(current);
        host.setScreen(explorer);
        return result;
    }

    private Async<Void> editor(Screen parent, List<Screen> open, Object target, CollaborationLocation location,
                           RemoteFileSystemProvider provider, RemotePath root, RemotePath path, BooleanSupplier current) {
        for (Screen screen : open) {
            if (!(screen instanceof FileEditorScreen editor)) continue;
            for (FileEditorScreen.CollaborationTab tab : editor.collaborationTabs()) {
                if (sameTarget(tab.target(), tab.provider(), location) && sameProvider(tab.provider(), provider)
                        && location.tabId().equals(tab.tab().getCanonicalId()) && editor.activateCollaborationTab(location.tabId())) {
                    return revealAfter(editor, editor.collaborationOpenFile(path, provider, current), current);
                }
            }
        }
        for (Screen screen : open) {
            if (!(screen instanceof FileEditorScreen editor)) continue;
            List<FileEditorScreen.CollaborationTab> tabs = editor.collaborationTabs();
            boolean same = tabs.stream().anyMatch(tab -> sameTarget(tab.target(), tab.provider(), location) && sameProvider(tab.provider(), provider));
            if (!same) continue;
            return revealAfter(editor, editor.collaborationOpenFile(path, provider, current), current);
        }
        FileExplorerProviders.EditorOpen opened = FileExplorerProviders.openEditor(parent, target, provider, root, path, root, current);
        return opened.opened() ? opened.completion() : opened.failed() ? Async.failed(opened.failure()) : unavailable();
    }

    private Async<Void> revealAfter(Screen screen, Async<Void> request, BooleanSupplier current) {
        Async<Void> result = Async.pending();
        result.onCancel(request::cancel);
        request.whenComplete((ignored, failure) -> host.execute(() -> {
            if (result.isCancelled()) return;
            try {
                if (!current.getAsBoolean()) result.cancel();
                else if (failure != null) result.fail(failure);
                else {
                    reveal(screen);
                    result.complete(null);
                }
            } catch (RuntimeException error) { result.fail(error); }
        }));
        return result;
    }

    private boolean sameTarget(Object target, RemoteFileSystemProvider provider, CollaborationLocation location) {
        return location.serverId().equals(composition.cursorResource(target)) || location.serverId().equals(host.serverScreenHost(client).collaborationServiceId(target)) || provider != null
                && "COLLABORATION".equalsIgnoreCase(provider.getMetadata("type"))
                && location.serverId().equals(provider.getMetadata("serverId"));
    }

    private boolean sameProvider(RemoteFileSystemProvider left, RemoteFileSystemProvider right) {
        if (left == right) return true;
        if (left == null || right == null) return false;
        FileSpace first = left.fileSpace();
        FileSpace second = right.fileSpace();
        return Objects.equals(first, second);
    }

    private void reveal(Screen screen) {
        DesktopWindowsOverlay desktop = ScreenManager.getInstance().getDesktopWindowsOverlay();
        ScreenWindowWidget window = desktop == null ? null : desktop.getWindowForScreen(screen);
        if (window != null) desktop.bringToFront(window);
        else if (host.getCurrentScreen() != screen) host.setScreen(screen);
    }
}
