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
        if (closed) return;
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
        boolean navigationOnly = supplied != null && supplied.stream().noneMatch(Channel::presentation);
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
        if (active) {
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
            publish(screen, state, mouseX, mouseY, pointer && !navigationOnly, navigationOnly);
            if (publishing == state) FrameSchedule.deadline(Math.max(state.capturedAt + 35, Math.min(state.capturedAt + 500, state.publishedAt + 750)));
        }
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
            if (!locations.presents(source) || locations.isSelf(source, presence) || !presence.active() || presence.identity() == null || now - presence.updatedAt() > 5000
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
            frames.add(new CollaborationPresentation.RemoteFrame(participant, color, presence.updatedAt(), frame, remote.name(presence),
                    participants && "file".equals(view.type()) && source.writes(presence, view.path())));
            if (screen instanceof ServerDetailsScreen && presence.typing() && typists.size() < 32) {
                typists.add(new TerminalWidget.CollaborationTypist(remote.name(presence), color));
            }
            if (remote.pointer == null || !remote.scope.equals(screen.collaborationScope()) || !remote.scopeKey.equals(screen.collaborationScopeKey())) {
                remote.resetProjection();
                continue;
            }
            cursors.add(new Cursor(remote, locations.display(source, presence), participant));
        }
        state.remotes.keySet().retainAll(visible);
        state.overlay.retainCursors(visible);
        CollaborationPresentation.follow(screen, "remotely", followed);
        CollaborationPresentation.submit(screen, "remotely", frames, null);
        for (Cursor cursor : cursors) {
            Remote remote = cursor.remote();
            CollaborationPresentation.Pointer pointer;
            CollaborationPresentation.PointerState shown = remote.pointer;
            try {
                pointer = CollaborationPresentation.resolvePointer(screen, shown, "remotely", cursor.participant());
                if (pointer == null && remote.presented && remote.projectedPointer != null) {
                    shown = remote.projectedPointer;
                    pointer = CollaborationPresentation.resolvePointer(screen, shown, "remotely", cursor.participant());
                }
            }
            catch (RuntimeException invalid) { remote.resetProjection(); continue; }
            if (pointer == null) { remote.resetProjection(); continue; }
            if (remote.presented && remote.projectedPointer != null && remote.projectedPosition != null) {
                CollaborationPresentation.Pointer previous;
                try {
                    previous = shown == remote.projectedPointer ? pointer
                            : CollaborationPresentation.resolvePointer(screen, remote.projectedPointer, "remotely", cursor.participant());
                } catch (RuntimeException invalid) { previous = null; }
                if (previous == null) remote.position.start(pointer.x(), pointer.y());
                else {
                    CollaborationPresentation.Pointer translated = shown.sameInputPosition(remote.projectedPointer) ? pointer : previous;
                    double dx = (double) translated.x() - remote.projectedPosition.x();
                    double dy = (double) translated.y() - remote.projectedPosition.y();
                    if (CollaborationPresentation.isPointerPublic(screen, (int) Math.round(remote.position.x + dx), (int) Math.round(remote.position.y + dy))) {
                        remote.position.translate(dx, dy);
                    } else remote.position.start(pointer.x(), pointer.y());
                }
                remote.position.target(pointer.x(), pointer.y(), cursor.presence().updatedAt());
            } else remote.position.start(pointer.x(), pointer.y());
            remote.presented = true;
            remote.projectedPointer = shown;
            remote.projectedPosition = pointer;
            remote.position.update(delta);
            if (!CollaborationPresentation.isPointerPublic(screen, (int) Math.round(remote.position.x), (int) Math.round(remote.position.y))) {
                remote.position.start(pointer.x(), pointer.y());
            }
            if (!remote.position.settled()) FrameSchedule.animate();
            state.overlay.renderCursor(context, cursor.participant(), cursor.presence(), (int) Math.round(remote.position.x), (int) Math.round(remote.position.y), screen.width, screen.height);
        }
        if (screen instanceof ServerDetailsScreen details) details.collaborationTypists(typists);
    }

    private void publish(Screen screen, State state, int x, int y, boolean available, boolean navigationOnly) {
        long now = System.currentTimeMillis();
        if (now - state.capturedAt < 35) { FrameSchedule.deadline(state.capturedAt + 35); return; }
        int pointerX = available ? x : -1;
        int pointerY = available ? y : -1;
        long interaction = ScreenManager.getInstance().interactionRevision();
        long focus = screen.getFocusRevision();
        Object participant = !navigationOnly && screen instanceof CollaborationParticipantState owner ? owner.collaborationParticipantState() : null;
        String scope = screen.collaborationScope();
        String scopeKey = screen.collaborationScopeKey();
        long structure = navigationOnly ? 0 : CollaborationPresentation.structureStamp(screen);
        boolean capture = !scope.equals(state.scope) || !scopeKey.equals(state.scopeKey) || structure != state.structure || state.capture == null || interaction != state.interaction || focus != state.focus || participant != state.participant || now - state.fullCapturedAt >= 500;
        JsonArray viewports = navigationOnly ? new JsonArray() : CollaborationPresentation.scrollViewports(screen);
        JsonObject pointer = available ? CollaborationPresentation.pointer(screen, pointerX, pointerY, null) : null;
        if (!capture && Objects.equals(viewports, state.viewports) && Objects.equals(pointer, state.pointerCapture) && now - state.publishedAt < 750) return;
        state.capturedAt = now;
        state.pointerX = pointerX;
        state.pointerY = pointerY;
        state.interaction = interaction;
        state.focus = focus;
        state.participant = participant;
        state.scope = scope;
        state.scopeKey = scopeKey;
        state.structure = structure;
        state.viewports = viewports;
        state.pointerCapture = pointer;
        JsonObject awareness;
        if (capture) {
            awareness = navigationOnly ? new JsonObject() : CollaborationPresentation.capture(screen, pointerX, pointerY, null);
            state.capture = awareness;
            state.fullCapturedAt = now;
        } else {
            awareness = new JsonObject();
            state.capture.entrySet().forEach(entry -> awareness.add(entry.getKey(), entry.getValue()));
            CollaborationPresentation.capturePointer(awareness, pointer);
        }
        awareness.add("scrollViewports", viewports);
        if (!available) { awareness.remove("pointer"); awareness.remove("hover"); }
        awareness.addProperty("scope", scope);
        awareness.addProperty("scopeKey", scopeKey);
        awareness.add("location", state.location);
        ScreenRoute route = screen.screenRoute();
        if (navigationOnly && route != null && route.target() instanceof ReSyncFlowClient source) awareness.addProperty("resyncSession", source.collaboration().sessionId());
        awareness.remove("typing");
        awareness.remove("following");
        boolean typing = screen instanceof ServerDetailsScreen details && details.collaborationTyping();
        if (typing) awareness.addProperty("typing", true);
        if (!locations.following().isBlank()) awareness.addProperty("following", locations.following());
        if (awareness.equals(state.publication) && now - state.publishedAt < 750) return;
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
        private int pointerX = Integer.MIN_VALUE;
        private int pointerY = Integer.MIN_VALUE;
        private long interaction = -1;
        private long focus = -1;
        private long structure = -1;
        private Object participant;
        private String scope = "";
        private String scopeKey = "";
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

    private record Cursor(Remote remote, Presence presence, String participant) { }

    private static final class Remote {
        private String encoded;
        private String scope = "";
        private String scopeKey = "";
        private CollaborationPresentation.PointerState pointer;
        private JsonObject pointerValue;
        private CollaborationPresentation.PointerState projectedPointer;
        private CollaborationPresentation.Pointer projectedPosition;
        private boolean presented;
        private String displayName;
        private String name;
        private final CollaborationPoint position = new CollaborationPoint();

        private void resetProjection() {
            presented = false;
            projectedPointer = null;
            projectedPosition = null;
        }

        private void resetPointer() {
            pointer = null;
            pointerValue = null;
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
                }
            } catch (RuntimeException ignored) { resetPointer(); }
        }
    }
}
