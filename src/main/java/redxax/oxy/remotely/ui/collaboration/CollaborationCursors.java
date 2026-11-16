package redxax.oxy.remotely.ui.collaboration;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import restudio.rebase.backend.RemotePath;
import restudio.rescreen.util.Notification;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.collaboration.CollaborationService;
import restudio.rebase.collaboration.CollaborationPublication;
import restudio.rescreen.ui.collaboration.CollaborationParticipantState;
import restudio.rescreen.ui.collaboration.CollaborationPresentation;
import restudio.rebase.collaboration.CollaborationService.Presence;
import restudio.rebase.collaboration.CollaborationService.Target;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.Async;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.ScreenRoute;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Supplier;

public final class CollaborationCursors implements ScreenManager.ScreenLayer, AutoCloseable {
    public record View(String serverId, String type, String path, String view) { }
    public record Channel(String id, String issuer, String roomId, Object target, CollaborationService service, boolean presentation) {
        public Channel(String id, String issuer, String roomId, Object target, CollaborationService service) {
            this(id, issuer, roomId, target, service, true);
        }
    }
    private static final long SAMPLE_MS = 35;
    private static final long RECAPTURE_MS = 500;
    private static final long LIVENESS_MS = 2_250;
    private final CollaborationComposition collaboration;
    private final CollaborationPresence locations;
    private final Map<Screen, Supplier<View>> bindings = new WeakHashMap<>();
    private final Map<Screen, Supplier<List<Channel>>> channels = new WeakHashMap<>();
    private final Map<Screen, State> states = new WeakHashMap<>();
    private final Runnable unregister;
    private State publishing;
    private boolean closed;

    public CollaborationCursors(RemotelyClient client, CollaborationComposition collaboration) {
        this.collaboration = collaboration;
        locations = new CollaborationPresence(client, collaboration);
        unregister = ScreenManager.getInstance().addScreenLayer(this);
    }

    public void bind(Screen screen, Supplier<View> view) { if (!closed) bindings.put(screen, view); }
    public String reSyncSession(ReSyncFlowClient source) { return closed ? "" : locations.reSyncSession(source); }
    public boolean overridesReSyncCursor(ReSyncFlowClient source, String session) { return !closed && locations.overridesReSyncCursor(source, session); }
    public boolean overridesReSyncGraphCursor(ReSyncFlowClient source, String session, Screen graph) {
        return !closed && locations.overridesReSyncCursor(source, session, graph);
    }

    public void bind(Screen screen, Supplier<View> view, Supplier<List<Channel>> sources) {
        bind(screen, view);
        if (!closed) channels.put(screen, sources);
    }

    private Object target(Screen screen) {
        if (screen instanceof ServerDetailsScreen details) return details.collaborationTarget();
        if (screen instanceof FileExplorerScreen explorer) return explorer.collaborationView().target();
        if (screen instanceof FileEditorScreen editor) return editor.focus().context();
        ScreenRoute route = screen.screenRoute();
        return route == null ? null : route.target() instanceof ReSyncFlowClient source ? collaboration.reSyncTarget(source) : route.target();
    }

    private View view(Screen screen) {
        Supplier<View> bound = bindings.get(screen);
        if (bound != null) {
            View view = bound.get();
            ScreenRoute route = screen.screenRoute();
            if (view != null && route != null && route.target() instanceof ReSyncFlowClient source && collaboration.reSyncTarget(source) != source) {
                String resource = locations.resource(collaboration.reSyncTarget(source));
                if (!resource.isBlank()) return new View(resource, view.type(), view.path(), view.view());
            }
            return view;
        }
        if (screen instanceof ServerDetailsScreen details) {
            String resource = locations.resource(details.collaborationTarget());
            String name = details.collaborationView();
            return resource.isBlank() ? null : new View(resource, "Terminal".equalsIgnoreCase(name) ? "terminal" : "screen", "/", "details:" + name);
        }
        if (screen instanceof FileExplorerScreen explorer) {
            FileExplorerScreen.CollaborationView files = explorer.collaborationView();
            return fileView(files.target(), files.provider(), files.path(), false);
        }
        if (screen instanceof FileEditorScreen editor) {
            FileEditorScreen.FileTarget file = editor.activeFile();
            return file == null ? null : fileView(editor.focus().context(), file.provider(), file.path(), true);
        }
        ScreenRoute route = screen.screenRoute();
        if (route == null) return null;
        String resource = locations.resource(route.target());
        return resource.isBlank() ? null : new View(resource, "screen", "/", "route:" + route.id() + ":" + route.state());
    }

    private View fileView(Object target, RemoteFileSystemProvider provider, RemotePath path, boolean editor) {
        CollaborationLocation location = locations.fileLocation(target, provider, path, editor);
        return location == null ? null : new View(location.serverId(), location.wireSurface(), location.path(), location.view());
    }

    @Override public void render(Screen screen, IDrawContext context, int mouseX, int mouseY, float delta) {
        if (closed || screen.isOverlayPassDeferred()) return;
        ScreenManager manager = ScreenManager.getInstance();
        boolean active = manager.isScreenActive(screen);
        var desktop = manager.getDesktopWindowsOverlay();
        if (desktop != null && desktop.getActiveWindow() != null) active = desktop.getActiveWindow().getScreen() == screen;
        Supplier<List<Channel>> provided = channels.get(screen);
        List<Channel> supplied = provided == null ? null : provided.get();
        if (supplied != null) locations.observe(screen, supplied);
        Object target = target(screen);
        locations.observe(target);
        View view = view(screen);
        CollaborationService service = view == null ? null : locations.service(target, view.serverId(), active);
        locations.render(screen, view, service, active);
        State state = states.get(screen);
        ScreenRoute route = screen.screenRoute();
        boolean cursorOnly = route != null && route.target() instanceof ReSyncFlowClient
            || supplied != null && supplied.stream().noneMatch(Channel::presentation);
        CollaborationPointer.Surface surface = cursorOnly && screen instanceof CollaborationPointer.Surface owner ? owner : null;
        Screen pointerScreen = surface == null ? screen : surface.collaborationPointerScreen();
        if (view == null || service == null || !service.channel().available()) {
            if (state != null) clear(screen, state);
            if (active) stopPublishing();
            return;
        }
        if (state == null || state.service != service || state.serviceGeneration != service.generation() || !state.view.equals(view)) {
            State previous = state;
            boolean continuous = previous != null && previous.service == service && previous.serviceGeneration == service.generation();
            state = new State(service, view, continuous ? previous.overlay : null);
            if (previous != null) {
                state.remotes.putAll(previous.remotes);
                boolean handOff = publishing == previous && previous.service == service;
                if (handOff) {
                    publishing = state;
                    previous.publishers.values().forEach(CollaborationPublication::handOff);
                    previous.publishers.clear();
                }
                clear(screen, previous, false, continuous);
            }
            states.put(screen, state);
        }
        boolean navigationOnly = locations.services(view.serverId()).stream().noneMatch(locations::presents);
        if (active && !navigationOnly) {
            if (publishing != state) {
                if (publishing != null && publishing.service == state.service) {
                    publishing.publishers.values().forEach(CollaborationPublication::handOff);
                    publishing.publishers.clear();
                    publishing.publication = null;
                    publishing.capture = null;
                } else stopPublishing();
                publishing = state;
            }
            var popup = manager.peekPopupOverlay();
            boolean ownedPopup = popup != null && popup.getActivePopup() != null && popup.getActivePopup().getOwnerScreen() == screen
                    && popup.isCapturingPointer(manager.getMouseX(), manager.getMouseY());
            if (ownedPopup) {
                Screen.Point point = screen.pointFrom(null, manager.getMouseX(), manager.getMouseY());
                mouseX = point.x();
                mouseY = point.y();
            }
            boolean pointer = ownedPopup ? manager.cursorHandler().pointerAvailable()
                    : manager.isRenderingPointerAvailable() && mouseX >= 0 && mouseY >= 0 && mouseX < screen.width && mouseY < screen.height;
            publish(screen, pointerScreen, state, mouseX, mouseY, pointer, cursorOnly);
            if (publishing == state) {
                long refresh = state.publishedAt + LIVENESS_MS;
                FrameSchedule.deadline(Math.max(state.capturedAt + SAMPLE_MS, state.recapture ? Math.min(state.fullCapturedAt + RECAPTURE_MS, refresh) : refresh));
            }
        } else if (active) stopPublishing();
        if (navigationOnly) {
            CollaborationPresentation.clear(screen, "remotely");
            return;
        }
        state.overlay.tick();
        long now = System.currentTimeMillis();
        Set<String> visible = new HashSet<>();
        var frames = new ArrayList<CollaborationPresentation.RemoteFrame>();
        var typists = new ArrayList<TerminalWidget.CollaborationTypist>();
        var cursors = new ArrayList<Cursor>();
        boolean participants = screen instanceof CollaborationParticipantState;
        String followed = "";
        for (CollaborationService source : locations.services(view.serverId())) for (Presence presence : locations.snapshot(source)) {
            if (!locations.presents(source) || !source.channel().available() || locations.isSelf(source, presence) || !presence.active() || presence.identity() == null || now - presence.updatedAt() > 5000
                    || !presence.resourceType().equals(view.type()) || !presence.resourceId().equals(view.type().equals("file") ? view.path() : locations.roomId(source))
                    || !(state.place.view().startsWith("route:") ? state.place.view().equals(presence.viewId()) : state.place.view().equalsIgnoreCase(presence.viewId()))) continue;
            FrameSchedule.deadline(presence.updatedAt() + 5001);
            String participant = locations.participant(source, presence);
            Remote remote = state.remotes.computeIfAbsent(participant, ignored -> new Remote());
            visible.add(participant);
            if (followed.isBlank() && locations.follows(source, presence)) followed = participant;
            JsonObject awareness = locations.awareness(source, presence);
            remote.accept(presence.awareness(), awareness, presence, locations.roomId(source));
            CollaborationPresentation.Frame frame = locations.frame(source, presence);
            int color = state.overlay.color(presence);
            if (!cursorOnly) frames.add(new CollaborationPresentation.RemoteFrame(participant, color, presence.updatedAt(), frame, remote.name(presence),
                participants && "file".equals(view.type()) && source.writes(presence, view.path())));
            if (screen instanceof ServerDetailsScreen && presence.typing() && typists.size() < 32) {
                typists.add(new TerminalWidget.CollaborationTypist(remote.name(presence), color));
            }
            if (remote.pointer == null || !remote.scope.equals(pointerScreen.collaborationScope()) || !remote.scopeKey.equals(pointerScreen.collaborationScopeKey())) {
                remote.resetProjection();
                continue;
            }
            cursors.add(new Cursor(remote, locations.display(source, presence), participant, locations.reSyncSession(source, presence)));
        }
        state.remotes.keySet().retainAll(visible);
        boolean watched = !visible.isEmpty();
        if (watched && !state.watched) {
            state.capture = null;
            FrameSchedule.request();
        }
        state.watched = watched;
        state.overlay.retainCursors(visible);
        CollaborationPresentation.follow(screen, "remotely", followed);
        CollaborationPresentation.submit(screen, "remotely", frames, null);
        for (Cursor cursor : cursors) {
            Remote remote = cursor.remote();
            boolean graphCursor = remote.graphAnchor && route != null && route.target() instanceof ReSyncFlowClient source
                && overridesReSyncGraphCursor(source, cursor.reSyncSession(), pointerScreen);
            if (!graphCursor && surface != null && !cursor.reSyncSession().isBlank() && surface.rendersWorkspaceCursor(cursor.reSyncSession())) {
                remote.resetProjection();
                continue;
            }
            String channel = surface == null ? null : surface.collaborationPointerChannel();
            boolean workspace = channel != null && !cursor.reSyncSession().isBlank();
            if (!remote.position.resolve(pointerScreen, remote.pointer, workspace ? channel : "remotely",
                workspace ? cursor.reSyncSession() : cursor.participant(), cursor.presence().updatedAt(), delta)) continue;
            Screen.Point point = screen.pointFrom(pointerScreen, (int) Math.round(remote.position.x), (int) Math.round(remote.position.y));
            if (remote.graphAnchor && surface != null && !surface.graphCursorArea(point.x(), point.y())) continue;
            if (screen != pointerScreen && !CollaborationPresentation.isPointerPublic(screen, point.x(), point.y())) continue;
            state.overlay.renderCursor(context, cursor.participant(), cursor.presence(), point.x(), point.y(), screen.width, screen.height);
        }
        if (screen instanceof ServerDetailsScreen details) details.collaborationTypists(typists);
    }

    private void publish(Screen screen, Screen pointerScreen, State state, int x, int y, boolean available, boolean cursorOnly) {
        long now = System.currentTimeMillis();
        if (now - state.capturedAt < SAMPLE_MS) { FrameSchedule.deadline(state.capturedAt + SAMPLE_MS); return; }
        String scope = pointerScreen.collaborationScope();
        String scopeKey = pointerScreen.collaborationScopeKey();
        ScreenRoute route = screen.screenRoute();
        String reSyncSession = route != null && route.target() instanceof ReSyncFlowClient source ? source.collaboration().sessionId() : "";
        JsonObject awareness;
        JsonObject pointer;
        if (cursorOnly || state.watched) {
            Screen.Point point = available ? pointerScreen.pointFrom(screen, x, y) : new Screen.Point(-1, -1);
            long interaction = ScreenManager.getInstance().interactionRevision();
            long focus = screen.getFocusRevision();
            Object participant = !cursorOnly && screen instanceof CollaborationParticipantState owner ? owner.collaborationParticipantState() : null;
            long structure = cursorOnly ? 0 : CollaborationPresentation.structureStamp(screen);
            boolean capture = !scope.equals(state.scope) || !scopeKey.equals(state.scopeKey) || structure != state.structure || state.capture == null || interaction != state.interaction || focus != state.focus || participant != state.participant || now - state.fullCapturedAt >= RECAPTURE_MS;
            JsonObject fresh = capture && !cursorOnly ? CollaborationPresentation.capture(screen, point.x(), point.y(), null) : null;
            JsonArray viewports = fresh != null ? fresh.getAsJsonArray("scrollViewports") : CollaborationPresentation.scrollViewports(pointerScreen);
            pointer = !available ? null : fresh != null ? fresh.getAsJsonObject("pointer")
                : CollaborationPresentation.pointer(pointerScreen, point.x(), point.y(), null);
            if (screen instanceof CollaborationPointer.Surface surface && CollaborationPointer.graphAnchor(pointer)
                && (!surface.graphCursorArea(x, y) || !CollaborationPresentation.isPointerPublic(screen, x, y))) pointer = null;
            state.recapture = !capture && !cursorOnly;
            if (!capture && Objects.equals(viewports, state.viewports) && Objects.equals(pointer, state.pointerCapture)
                && reSyncSession.equals(state.reSyncSession) && now - state.publishedAt < LIVENESS_MS) return;
            state.capturedAt = now;
            state.interaction = interaction;
            state.focus = focus;
            state.participant = participant;
            state.scope = scope;
            state.scopeKey = scopeKey;
            state.structure = structure;
            state.viewports = viewports;
            state.pointerCapture = pointer;
            state.reSyncSession = reSyncSession;
            if (capture) {
                awareness = fresh == null ? new JsonObject() : fresh;
                state.capture = awareness;
                state.fullCapturedAt = now;
            } else {
                JsonObject resident = new JsonObject();
                state.capture.entrySet().forEach(entry -> resident.add(entry.getKey(), entry.getValue()));
                awareness = resident;
            }
            CollaborationPresentation.capturePointer(awareness, pointer);
            awareness.add("scrollViewports", viewports);
            if (!available) { awareness.remove("pointer"); awareness.remove("hover"); }
        } else {
            pointer = null;
            state.recapture = false;
            state.capture = null;
            state.viewports = null;
            state.pointerCapture = null;
            state.structure = -1;
            state.capturedAt = now;
            state.scope = scope;
            state.scopeKey = scopeKey;
            state.reSyncSession = reSyncSession;
            awareness = new JsonObject();
        }
        awareness.addProperty("scope", scope);
        awareness.addProperty("scopeKey", scopeKey);
        awareness.add("location", state.location);
        if (!reSyncSession.isBlank()) awareness.addProperty("resyncSession", reSyncSession);
        else awareness.remove("resyncSession");
        awareness.remove("typing");
        awareness.remove("following");
        boolean typing = screen instanceof ServerDetailsScreen details && details.collaborationTyping();
        if (typing) awareness.addProperty("typing", true);
        if (!locations.following().isBlank()) awareness.addProperty("following", locations.following());
        if (awareness.equals(state.publication) && now - state.publishedAt < LIVENESS_MS) return;
        state.publication = awareness;
        state.publishedAt = now;
        for (CollaborationService source : locations.services(state.view.serverId())) {
            if (!locations.presents(source) || !source.channel().available()) continue;
            long generation = source.generation();
            String room = locations.roomId(source);
            Target target = new Target(state.view.type(), state.view.type().equals("file") ? state.view.path() : room, state.view.view());
            CollaborationPublication publication = state.publishers.computeIfAbsent(source, ignored -> new CollaborationPublication(source, target,
                    collaboration.scheduler(), ScreenManager.getInstance()::execute));
            JsonObject routed = new JsonObject();
            awareness.entrySet().forEach(entry -> routed.add(entry.getKey(), entry.getValue()));
            routed.add("location", new CollaborationLocation(room, "file".equals(state.view.type()) && "editor".equals(state.view.view())
                    ? "editor" : state.view.type(), state.view.path(), state.view.view()).json());
            publication.publish(routed, pointer != null ? Math.clamp((double) x / Math.max(1, screen.width), 0, 1) : 0,
                    pointer != null ? Math.clamp((double) y / Math.max(1, screen.height), 0, 1) : 0, typing).whenComplete((ignored, failure) -> {
                if (failure != null) ScreenManager.getInstance().execute(() -> {
                    if (closed || publishing != state || state.warned || failure instanceof Async.Cancellation
                            || !source.channel().available() || source.generation() != generation || state.publishers.get(source) != publication) return;
                    state.warned = true;
                    ReLog.logger(LogTypes.NETWORK).source(LogSource.resource(state.view.serverId(), "Shared View"))
                            .component(CollaborationCursors.class).operation("Publish Shared Interaction")
                            .error("Shared interaction publication failed", failure);
                    new Notification.Builder().message("Collaboration Paused").description("Shared Interaction Could Not Be Published").type(Notification.Type.WARN).cause(failure).build();
                });
            });
        }
    }

    private void stopPublishing() {
        if (publishing == null) return;
        State previous = publishing;
        publishing = null;
        previous.publishers.forEach((service, publication) -> { publication.close(); service.publishPresence(service.localPresence().target(), 0, 0, false, false); });
        previous.publishers.clear();
        previous.publication = null;
        previous.publishedAt = 0;
    }

    private void clear(Screen screen, State state) {
        clear(screen, state, true, false);
    }

    private void clear(Screen screen, State state, boolean presentation, boolean keepOverlay) {
        if (publishing == state) stopPublishing();
        if (states.get(screen) == state) states.remove(screen);
        if (!keepOverlay) state.overlay.close();
        state.publishers.values().forEach(CollaborationPublication::close);
        state.publishers.clear();
        state.remotes.values().forEach(Remote::resetProjection);
        if (!presentation) return;
        CollaborationPresentation.clear(screen, "remotely");
        if (screen instanceof ServerDetailsScreen details) details.collaborationTypists(List.of());
    }

    @Override public void removed(Screen screen) {
        locations.removed(screen);
        bindings.remove(screen);
        channels.remove(screen);
        State state = states.get(screen);
        if (state != null) clear(screen, state);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        unregister.run();
        stopPublishing();
        locations.close();
        for (Screen screen : Set.copyOf(states.keySet())) removed(screen);
        bindings.clear();
        channels.clear();
    }

    private static final class State {
        private final CollaborationService service;
        private final long serviceGeneration;
        private final View view;
        private final CollaborationLocation place;
        private final JsonObject location;
        private final CollaborationOverlay overlay;
        private final Map<String, Remote> remotes = new HashMap<>();
        private final Map<CollaborationService, CollaborationPublication> publishers = new HashMap<>();
        private boolean warned;
        private JsonObject publication;
        private JsonObject capture;
        private JsonArray viewports;
        private JsonObject pointerCapture;
        private long fullCapturedAt;
        private long capturedAt;
        private long publishedAt;
        private boolean watched;
        private boolean recapture;
        private long interaction = -1;
        private long focus = -1;
        private long structure = -1;
        private Object participant;
        private String scope = "";
        private String scopeKey = "";
        private String reSyncSession = "";
        private State(CollaborationService service, View view, CollaborationOverlay overlay) {
            this.service = service;
            serviceGeneration = service.generation();
            this.view = view;
            this.overlay = overlay == null ? new CollaborationOverlay(null, ScreenManager.getInstance()::execute) : overlay;
            place = new CollaborationLocation(view.serverId(), "file".equals(view.type()) && "editor".equals(view.view())
                    ? "editor" : view.type(), view.path(), view.view());
            location = place.json();
            this.overlay.bind(service, null);
        }
    }

    private record Cursor(Remote remote, Presence presence, String participant, String reSyncSession) { }

    private static final class Remote {
        private String encoded;
        private String scope = "";
        private String scopeKey = "";
        private CollaborationPresentation.PointerState pointer;
        private JsonObject pointerValue;
        private boolean graphAnchor;
        private String displayName;
        private String name;
        private final CollaborationPointer position = new CollaborationPointer();

        private void resetProjection() {
            position.reset();
        }

        private void resetPointer() {
            pointer = null;
            pointerValue = null;
            graphAnchor = false;
            resetProjection();
        }

        private String name(Presence presence) {
            String current = presence.identity().displayName();
            if (name == null || !Objects.equals(displayName, current)) {
                displayName = current;
                name = current == null || current.isBlank() ? "Collaborator" : current.substring(0, Math.min(40, current.length())).replaceAll("[\\p{Cntrl}]", "");
                if (name.isBlank()) name = "Collaborator";
            }
            return name;
        }

        private void accept(String value, JsonObject decoded, Presence presence, String server) {
            if (decoded == null) { encoded = null; resetPointer(); return; }
            if (Objects.equals(encoded, value)) return;
            encoded = value;
            try {
                if (value == null || value.isBlank() || value.length() > 16384) { resetPointer(); return; }
                CollaborationLocation.from(presence, server, decoded);
                String nextScope = decoded.has("scope") ? decoded.get("scope").getAsString() : "";
                String nextScopeKey = decoded.has("scopeKey") ? decoded.get("scopeKey").getAsString() : "";
                if (!scope.equals(nextScope) || !scopeKey.equals(nextScopeKey)) resetProjection();
                scope = nextScope;
                scopeKey = nextScopeKey;
                if (!decoded.has("pointer") || !decoded.get("pointer").isJsonObject()) { resetPointer(); return; }
                JsonObject next = decoded.getAsJsonObject("pointer");
                if (pointer == null || !next.equals(pointerValue)) {
                    pointer = new CollaborationPresentation.PointerState(next);
                    pointerValue = next.deepCopy();
                    graphAnchor = CollaborationPointer.graphAnchor(next);
                }
            } catch (RuntimeException ignored) { resetPointer(); }
        }
    }
}
