package redxax.oxy.remotely.ui.collaboration;

import com.google.gson.JsonObject;
import restudio.rebase.collaboration.CollaborationService.Presence;
import restudio.rebase.collaboration.CollaborationWire;

import java.util.Locale;
import java.util.Objects;

public record CollaborationLocation(String serverId, String surface, String path, String view) {
    public CollaborationLocation {
        serverId = Objects.requireNonNull(serverId);
        surface = Objects.requireNonNull(surface);
        if (serverId.isBlank() || !switch (surface) { case "file", "editor", "terminal", "screen" -> true; default -> false; }) {
            throw new IllegalArgumentException("Collaboration Location Is Invalid");
        }
        path = files(surface) ? CollaborationWire.normalizePath(path) : "/";
        view = Objects.requireNonNullElse(view, "");
        if (view.startsWith("route:")) {
            int state = view.indexOf(':', 6);
            if (state < 0) throw new IllegalArgumentException("Collaboration Route Is Invalid");
            String id = view.substring(6, state).toLowerCase(Locale.ROOT);
            if (!id.matches("[a-z][a-z0-9-]{0,31}")) throw new IllegalArgumentException("Collaboration Route Is Invalid");
            view = "route:" + id + view.substring(state);
        } else view = view.toLowerCase(Locale.ROOT);
        if (view.length() > 4096) throw new IllegalArgumentException("Collaboration View Is Invalid");
    }

    public boolean files() { return files(surface); }

    private static boolean files(String surface) { return "file".equals(surface) || "editor".equals(surface); }

    public String routeId() {
        return view.startsWith("route:") ? view.substring(6, view.indexOf(':', 6)) : "";
    }

    public String routeState() {
        return view.startsWith("route:") ? view.substring(view.indexOf(':', 6) + 1) : "";
    }

    public String wireSurface() { return files() ? "file" : surface; }

    public String tabId() { return files() ? surface + ":" + serverId + ":" + path : "server:" + serverId; }

    public CollaborationLocation wholeScreen() {
        if (("screen".equals(surface) || "terminal".equals(surface)) && view.startsWith("details:")) {
            return new CollaborationLocation(serverId, "screen", "/", "route:details:" + view.substring(8));
        }
        if ("screen".equals(surface) && "details".equals(routeId())) {
            return new CollaborationLocation(serverId, "screen", "/", "route:details:" + routeState().toLowerCase(Locale.ROOT));
        }
        return this;
    }

    public String label() {
        return switch (surface) {
            case "file" -> "Files " + path;
            case "editor" -> "Editor " + path;
            case "terminal" -> "Terminal";
            default -> !routeId().isBlank() ? switch (routeId()) {
                case "resource" -> "Resource Details";
                case "resources" -> "Resources";
                case "settings" -> "Settings" + (routeState().isBlank() ? "" : " · " + routeState());
                case "rewind" -> "Rewind";
                case "player" -> "Player Management";
                default -> title(routeId());
            }
                    : view.startsWith("settings:") ? "Settings · " + title(view.substring(9)) : title(view.startsWith("details:") ? view.substring(8) : view);
        };
    }

    private static String title(String value) {
        StringBuilder result = new StringBuilder(value.length());
        boolean first = true;
        for (char character : value.toCharArray()) {
            result.append(first ? Character.toTitleCase(character) : character);
            first = Character.isWhitespace(character);
        }
        return result.toString();
    }

    public JsonObject json() {
        JsonObject value = new JsonObject();
        value.addProperty("server", serverId);
        value.addProperty("surface", surface);
        value.addProperty("path", path);
        value.addProperty("view", view);
        return value;
    }

    public static CollaborationLocation from(Presence presence, String serverId, JsonObject awareness) {
        if (awareness != null && awareness.has("location")) {
            JsonObject value = awareness.getAsJsonObject("location");
            CollaborationLocation location = new CollaborationLocation(CollaborationWire.string(value, "server"),
                    CollaborationWire.string(value, "surface"), CollaborationWire.string(value, "path"), CollaborationWire.string(value, "view"));
            if (!location.serverId().equals(serverId) || !location.wireSurface().equals(presence.resourceType())
                    || !(location.view().startsWith("route:") ? location.view().equals(presence.viewId()) : location.view().equalsIgnoreCase(presence.viewId())) || location.files() && !location.path().equals(presence.resourceId())) {
                throw new IllegalArgumentException("Collaboration Location Does Not Match Its Session");
            }
            return location;
        }
        String surface = "file".equals(presence.resourceType()) && "editor".equals(presence.viewId()) ? "editor" : presence.resourceType();
        return new CollaborationLocation(serverId, surface, presence.resourceId(), presence.viewId());
    }
}
