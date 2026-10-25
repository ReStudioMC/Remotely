package redxax.oxy.remotely.ui.collaboration;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.collaboration.CollaborationComposition;
import redxax.oxy.remotely.ui.server.ServerDetailsScreen;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.collaboration.CollaborationService;
import restudio.rebase.collaboration.CollaborationWire;
import restudio.rebase.collaboration.CollaborationService.Presence;
import restudio.rebase.collaboration.CollaborationService.Target;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.JsonTreeParser;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import java.util.function.Consumer;

public final class CollaborationCursors implements ScreenManager.ScreenLayer, AutoCloseable {
    public record View(String serverId, String type, String path, String view) { }
    private final RemotelyClient client;
    private final CollaborationComposition collaboration;
    private final Map<Screen, Supplier<View>> bindings = new WeakHashMap<>();
    private final Map<Screen, State> states = new WeakHashMap<>();
    private final Runnable unregister;
    private State publishing;
    private boolean closed;

    public CollaborationCursors(RemotelyClient client, CollaborationComposition collaboration) {
        this.client = client;
        this.collaboration = collaboration;
        unregister = ScreenManager.getInstance().addScreenLayer(this);
    }

    public void bind(Screen screen, Supplier<View> view) { if (!closed) bindings.put(screen, view); }

    private View view(Screen screen) {
        Supplier<View> bound = bindings.get(screen);
        if (bound != null) return bound.get();
        if (screen instanceof ServerDetailsScreen details) {
            String resource = collaboration.cursorResource(details.collaborationTarget());
            String name = details.collaborationView();
            return resource.isBlank() ? null : new View(resource, "Terminal".equalsIgnoreCase(name) ? "terminal" : "screen", "/", "details:" + name);
        }
        if (screen instanceof FileExplorerScreen explorer) {
            FileExplorerScreen.CollaborationView files = explorer.collaborationView();
            if (files.provider() == null || files.path() == null) return null;
            String resource = collaboration.cursorResource(files.target());
            if (resource.isBlank()) resource = Objects.requireNonNullElse(files.provider().getMetadata("serverId"), "");
            if (resource.isBlank()) return null;
            RemotePath path = files.path();
            String type = Objects.requireNonNullElse(files.provider().getMetadata("type"), "");
            if (!"COLLABORATION".equalsIgnoreCase(type) && !"RESTUDIO".equalsIgnoreCase(type) && files.target() != null) {
                ServerScreenHost host = client.getHost().serverScreenHost(client);
                String rootPath = host.identity(files.target()).path();
                if (rootPath == null || rootPath.isBlank()) return null;
                RemotePath root = RemotePath.of(rootPath);
                if (!path.startsWith(root)) return null;
                path = RemotePath.root().resolve(root.relativize(path));
            }
            return new View(resource, "file", path.asString(), "files");
        }
        return null;
    }

    @Override public void render(Screen screen, IDrawContext context, int mouseX, int mouseY, float delta) {
        if (closed) return;
        ScreenManager manager = ScreenManager.getInstance();
        boolean active = manager.isScreenActive(screen);
        var desktop = manager.getDesktopWindowsOverlay();
        if (desktop != null && desktop.getActiveWindow() != null) active = desktop.getActiveWindow().getScreen() == screen;
        View view = view(screen);
        CollaborationService service = view == null ? null : collaboration.cursorService(view.serverId(), active);
        State state = states.get(screen);
        if (view == null || service == null || !service.channel().available()) {
            if (state != null) clear(screen, state);
            if (active) stopPublishing();
            return;
        }
        if (state == null || state.service != service || !state.view.equals(view)) {
            if (state != null) clear(screen, state);
            state = new State(service, view);
            states.put(screen, state);
        }
        if (active) {
            if (publishing != state) { stopPublishing(); publishing = state; }
            if (manager.isRenderingPointerAvailable() && mouseX >= 0 && mouseY >= 0 && mouseX < screen.width && mouseY < screen.height) publish(screen, state, mouseX, mouseY);
            else stopPublishing();
            if (publishing == state) FrameSchedule.deadline(Math.max(state.capturedAt + 35, state.publishedAt + 750));
        }
        state.overlay.tick();
        long now = System.currentTimeMillis();
        Set<String> visible = new HashSet<>();
        var accents = new ArrayList<DesignerCollaborationAuthority.RemoteFocus>();
        for (Presence presence : service.snapshot()) {
            if (service.isSelf(presence) || !presence.active() || presence.identity() == null || now - presence.updatedAt() > 5000
                    || !presence.resourceType().equals(view.type()) || !presence.resourceId().equals(view.type().equals("file") ? view.path() : view.serverId())
                    || !presence.viewId().equals(view.view())) continue;
            FrameSchedule.deadline(presence.updatedAt() + 5001);
            Remote remote = state.remotes.computeIfAbsent(presence.sessionId(), ignored -> new Remote());
            visible.add(presence.sessionId());
            remote.accept(presence.awareness());
            if (remote.pointer == null || !remote.scope.equals(screen.collaborationScope())) continue;
            DesignerCollaborationAuthority.Pointer pointer;
            try { pointer = DesignerCollaborationAuthority.resolvePointer(screen, remote.pointer); }
            catch (RuntimeException invalid) { continue; }
            if (pointer == null) continue;
            remote.position.target(pointer.x(), pointer.y());
            remote.position.update(delta);
            if (!remote.position.settled()) FrameSchedule.animate();
            if (remote.hover != null) {
                try {
                    if (DesignerCollaborationAuthority.resolve(screen, remote.hover, true) != null) accents.add(new DesignerCollaborationAuthority.RemoteFocus(remote.hover, state.overlay.color(presence), true));
                } catch (RuntimeException invalid) { }
            }
            state.overlay.renderCursor(context, presence, (int) Math.round(remote.position.x), (int) Math.round(remote.position.y), screen.width, screen.height);
        }
        state.remotes.keySet().retainAll(visible);
        state.overlay.retainCursors(visible);
        DesignerCollaborationAuthority.applyFocusAccents(screen, accents);
    }

    private void publish(Screen screen, State state, int x, int y) {
        long now = System.currentTimeMillis();
        if (now - state.capturedAt < 35) { FrameSchedule.deadline(state.capturedAt + 35); return; }
        state.capturedAt = now;
        JsonObject pointer = DesignerCollaborationAuthority.pointer(screen, x, y, null);
        pointer.addProperty("strict", true);
        JsonObject awareness = new JsonObject();
        awareness.add("pointer", pointer);
        awareness.addProperty("scope", screen.collaborationScope());
        if (pointer.has("path")) awareness.add("hover", pointer.get("path"));
        if (awareness.equals(state.publication) && now - state.publishedAt < 750) return;
        state.publication = awareness;
        state.publishedAt = now;
        String encoded = JsonTreeParser.write(awareness);
        if (encoded.getBytes(StandardCharsets.UTF_8).length > 16384) {
            state.service.publishPresence(state.service.localPresence().target(), 0, 0, false, false);
            return;
        }
        state.service.publishPresence(new Target(state.view.type(), state.view.type().equals("file") ? state.view.path() : state.view.serverId(), state.view.view()),
                (double) x / Math.max(1, screen.width), (double) y / Math.max(1, screen.height), true, false, encoded);
    }

    private void stopPublishing() {
        if (publishing == null) return;
        State previous = publishing;
        publishing = null;
        previous.service.publishPresence(previous.service.localPresence().target(), 0, 0, false, false);
        previous.publication = null;
        previous.publishedAt = 0;
    }

    private void clear(Screen screen, State state) {
        if (publishing == state) stopPublishing();
        states.remove(screen);
        state.service.removePresenceListener(state.presenceListener);
        state.overlay.close();
        DesignerCollaborationAuthority.clearFocusAccents(screen);
    }

    @Override public void removed(Screen screen) {
        bindings.remove(screen);
        State state = states.get(screen);
        if (state != null) clear(screen, state);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        unregister.run();
        stopPublishing();
        for (Screen screen : Set.copyOf(states.keySet())) removed(screen);
        bindings.clear();
    }

    private static final class State {
        private final CollaborationService service;
        private final View view;
        private final CollaborationOverlay overlay = new CollaborationOverlay(null, ScreenManager.getInstance()::execute);
        private final Map<String, Remote> remotes = new HashMap<>();
        private final Consumer<List<Presence>> presenceListener = ignored -> changed();
        private JsonObject publication;
        private long capturedAt;
        private long publishedAt;
        private State(CollaborationService service, View view) {
            this.service = service;
            this.view = view;
            overlay.bind(service, null);
            service.addPresenceListener(presenceListener);
        }
        private void changed() { FrameSchedule.request(); }
    }

    private static final class Remote {
        private String encoded;
        private String scope = "";
        private JsonObject pointer;
        private JsonArray hover;
        private final CollaborationPoint position = new CollaborationPoint();
        private void accept(String value) {
            if (Objects.equals(encoded, value)) return;
            encoded = value;
            pointer = null;
            hover = null;
            try {
                if (value == null || value.isBlank() || value.length() > 16384) return;
                CollaborationWire.boundedJson(value, 16384);
                JsonObject state = JsonTreeParser.parseStrict(value).getAsJsonObject();
                if (!state.has("pointer") || !state.get("pointer").isJsonObject()) return;
                pointer = state.getAsJsonObject("pointer");
                scope = state.has("scope") ? state.get("scope").getAsString() : "";
                hover = state.has("hover") && state.get("hover").isJsonArray() ? state.getAsJsonArray("hover") : null;
            } catch (RuntimeException ignored) { pointer = null; }
        }
    }
}
