package redxax.oxy.remotely.data.flow;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.collaboration.CollaborationService;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rescreen.util.JsonTreeParser;

import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public final class ReSyncCollaborationClient extends CollaborationService {
    private String presenceSessionId = "";
    private long presenceRevision;
    private final CollaborationService navigation;
    private final Map<String, Route> routes = new LinkedHashMap<>();
    private final Map<Resource, String> routeIds = new LinkedHashMap<>();
    private String server = "";
    private int generation = -1;
    private Object studioOwner;
    private String homeAwareness = "";

    public record Resource(String type, String id) {
        public Resource {
            Objects.requireNonNull(type);
            Objects.requireNonNull(id);
            if (ReSyncResourceType.byTypeId(type) == null || id.isBlank() || id.length() > 256) throw new IllegalArgumentException("ReSync Resource Is Invalid");
        }
    }

    private record Route(Resource resource, String awareness) { }

    public ReSyncCollaborationClient(Gson gson, String clientId) {
        super(clientId);
        navigation = new CollaborationService(clientId);
    }

    public CollaborationService navigation() { return navigation; }
    public synchronized String sessionId() { return presenceSessionId; }

    public synchronized boolean current(String server, int generation) { return this.server.equals(server) && this.generation == generation; }

    public synchronized void select(String server, int generation) {
        if (this.server.equals(server) && this.generation == generation) return;
        this.server = Objects.requireNonNull(server);
        this.generation = generation;
        routes.clear();
        routeIds.clear();
        studioOwner = null;
        homeAwareness = awareness("home");
        navigation.connectionLost();
    }

    public synchronized boolean publishStudioPresence(Object owner, boolean active, String type, String id, String view, double x, double y, boolean typing) {
        Objects.requireNonNull(owner);
        if (!active) {
            if (studioOwner != owner) return false;
            studioOwner = null;
            PresenceUpdate previous = localPresence();
            return publishPresence(previous.target(), previous.x(), previous.y(), false, false);
        }
        studioOwner = owner;
        return publishPresence(type, id, view, x, y, true, typing);
    }

    private String awareness(String route) {
        JsonObject location = new JsonObject();
        location.addProperty("server", server);
        location.addProperty("surface", "screen");
        location.addProperty("path", "/");
        location.addProperty("view", "route:resync:" + route);
        JsonObject awareness = new JsonObject();
        awareness.add("location", location);
        return JsonTreeParser.write(awareness);
    }

    public synchronized String route(String type, String id) {
        if (server.isBlank() || generation < 0) throw new IllegalStateException("ReSync Connection Is Unavailable");
        Resource resource = new Resource(type, id);
        String resident = routeIds.get(resource);
        if (resident != null) return resident;
        String stamp = type + ':' + id;
        Route previous = routes.get(stamp);
        if (previous != null && !previous.resource().equals(resource)) throw new IllegalArgumentException("ReSync Route Identity Is Ambiguous");
        if (routes.size() >= 256) {
            String oldest = routes.keySet().iterator().next();
            routeIds.remove(routes.remove(oldest).resource());
        }
        routes.put(stamp, new Route(resource, awareness(stamp)));
        routeIds.put(resource, stamp);
        return stamp;
    }

    public synchronized Resource resource(String route) {
        Route resident = routes.get(route);
        if (resident != null) return resident.resource();
        if (route == null) return null;
        int split = route.indexOf(':');
        if (split < 1) return null;
        try {
            Resource resource = new Resource(route.substring(0, split), route.substring(split + 1));
            route(resource.type(), resource.id());
            return resource;
        } catch (IllegalArgumentException | IllegalStateException invalid) { return null; }
    }

    public synchronized boolean applySnapshot(String json) {
        JsonObject root;
        try {
            JsonElement parsed = JsonTreeParser.parse(json);
            root = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException exception) {
            return false;
        }
        if (root == null) {
            return false;
        }
        String selfSessionId = FlowJson.string(root, "selfSessionId", "");
        long revision = FlowJson.longValue(root, "revision", 0L);
        if (revision > 0L && selfSessionId.equals(presenceSessionId) && revision <= presenceRevision) {
            return false;
        }
        if (revision == 0L && presenceRevision > 0L && selfSessionId.equals(presenceSessionId)) {
            return false;
        }
        List<String> selfSessionIds = FlowJson.stringList(root, "selfSessionIds");
        List<Presence> collaborators = new ArrayList<>();
        FlowJson.array(root, "collaborators").forEach(value -> {
            if (value.isJsonObject()) {
                collaborators.add(presence(value.getAsJsonObject()));
            }
        });
        presenceSessionId = selfSessionId;
        presenceRevision = revision;
        Identity self = identity(FlowJson.object(root, "selfIdentity"));
        if (self != null) { identify(self); navigation.identify(self); }
        boolean changed = acceptSnapshot(selfSessionId, self, selfSessionIds, collaborators);
        List<Presence> locations = new ArrayList<>();
        if (!server.isBlank() && generation >= 0) for (Presence presence : collaborators) {
            try {
                boolean home = presence.resourceType().isBlank() && presence.resourceId().isBlank() && "studio-home".equals(presence.viewId());
                String route = home ? "home" : route(presence.resourceType(), presence.resourceId());
                String view = "route:resync:" + route;
                locations.add(new Presence(presence.sessionId(), presence.clientId(), presence.identity(), "screen", server, view,
                    presence.x(), presence.y(), presence.active(), presence.typing(), presence.color(), presence.customColor(), presence.updatedAt(), home ? homeAwareness : routes.get(route).awareness()));
            } catch (IllegalArgumentException invalid) { }
        }
        navigation.acceptSnapshot(selfSessionId, self, selfSessionIds, locations);
        return changed;
    }

    @Override
    public synchronized void connectionLost() {
        presenceSessionId = "";
        presenceRevision = 0L;
        routes.clear();
        routeIds.clear();
        server = "";
        generation = -1;
        studioOwner = null;
        homeAwareness = "";
        navigation.connectionLost();
        super.connectionLost();
    }

    public void applyResourceChange(ResourceChange change) {
        acceptResourceChange(change);
    }

    public boolean applyMessage(String json) {
        JsonObject root;
        try {
            JsonElement parsed = JsonTreeParser.parse(json);
            root = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (RuntimeException exception) {
            return false;
        }
        if (root == null) {
            return false;
        }
        return acceptMessage(new Message(FlowJson.string(root, "id", ""),
            FlowJson.string(root, "authorSessionId", ""), identity(FlowJson.object(root, "author")),
            FlowJson.string(root, "resourceType", ""), FlowJson.string(root, "resourceId", ""),
            FlowJson.integer(root, "color", 0), FlowJson.string(root, "message", ""),
            FlowJson.longValue(root, "sentAt", 0L)));
    }

    private Presence presence(JsonObject root) {
        return new Presence(FlowJson.string(root, "sessionId", ""), FlowJson.string(root, "clientId", ""),
            identity(FlowJson.object(root, "identity")), FlowJson.string(root, "resourceType", ""),
            FlowJson.string(root, "resourceId", ""), FlowJson.string(root, "viewId", ""),
            FlowJson.decimal(root, "x", 0.0), FlowJson.decimal(root, "y", 0.0),
            FlowJson.bool(root, "active", false), FlowJson.bool(root, "typing", false),
            FlowJson.integer(root, "color", 0), FlowJson.bool(root, "customColor", false),
            FlowJson.longValue(root, "updatedAt", 0L));
    }

    private Identity identity(JsonObject root) {
        return root == null ? null : new Identity(FlowJson.string(root, "subjectId", ""),
            FlowJson.string(root, "displayName", "Collaborator"), FlowJson.string(root, "avatar", ""),
            FlowJson.string(root, "source", ""));
    }
}
