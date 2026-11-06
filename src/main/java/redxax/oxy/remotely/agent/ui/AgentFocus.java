package redxax.oxy.remotely.agent.ui;

import com.google.gson.JsonObject;
import restudio.rebase.backend.RemotePath;
import restudio.rescreen.ui.desktop.StartEntry;
import restudio.rescreen.util.Identifier;
import redxax.oxy.remotely.data.flow.ReSyncResourceType;
import redxax.oxy.remotely.data.flow.FlowManager;
import restudio.resync.flow.resource.ResourceNames;
import restudio.resync.flow.identity.ContractRef;
import restudio.resync.flow.identity.OwnerId;
import restudio.resync.flow.identity.ResourceKey;
import restudio.resync.flow.identity.ResourceTypeId;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public record AgentFocus(String kind, String serverId, String path, String resourceType, String resourceId, String label,
                         String id, Map<String, String> facts, Identifier icon) {
    public AgentFocus(String kind, String serverId, String path, String resourceType, String resourceId, String label) {
        this(kind, serverId, path, resourceType, resourceId, label, identity(serverId, path, resourceId), Map.of(), null);
    }

    private static String identity(String server, String path, String resource) {
        if (resource != null && !resource.isEmpty()) return resource;
        return path != null && !path.isEmpty() ? path : Objects.requireNonNullElse(server, "");
    }

    public static AgentFocus from(StartEntry entry) {
        StartEntry.Selection selected = Objects.requireNonNull(entry.selection());
        Map<String, String> facts = selected.facts();
        return new AgentFocus(selected.kind(), facts.getOrDefault("serverId", ""), facts.getOrDefault("path", ""),
                facts.getOrDefault("resourceType", ""), facts.getOrDefault("resourceId", ""), entry.title(), selected.id(), facts, entry.icon());
    }

    public static AgentFocus file(String serverId, String path, String label, String root) {
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("serverId", Objects.requireNonNullElse(serverId, ""));
        facts.put("path", Objects.requireNonNullElse(path, ""));
        if (root != null && !root.isBlank() && path != null && !path.isBlank()) {
            RemotePath folder = RemotePath.of(root);
            RemotePath file = RemotePath.of(path);
            if (file.startsWith(folder)) {
                facts.put("root", folder.value());
                facts.put("relativePath", folder.relativize(file).value());
            }
        }
        return new AgentFocus("file", serverId, path, "", "", label, path, facts, Identifier.icon("file.png"));
    }

    public AgentFocus {
        kind = bounded(kind, 32);
        serverId = bounded(serverId, 256);
        path = bounded(path, 4096);
        resourceType = bounded(resourceType, 128);
        resourceId = bounded(resourceId, 256);
        label = bounded(label, 256);
        id = bounded(id, 4096);
        facts = facts == null ? Map.of() : Map.copyOf(facts);
        if (facts.size() > 24 || facts.entrySet().stream().anyMatch(entry -> entry.getKey().length() > 64 || entry.getValue().length() > 4096)
                || facts.entrySet().stream().mapToInt(entry -> entry.getKey().length() + entry.getValue().length()).sum() > 6144) throw new IllegalArgumentException("Context Reference Is Too Large");
    }

    public static AgentFocus empty() { return new AgentFocus("", "", "", "", "", "Your Workspace"); }

    private static String bounded(String value, int limit) {
        String next = Objects.requireNonNullElse(value, "");
        return next.length() <= limit ? next : "";
    }

    public String key() {
        return kind + "\n" + serverId + "\n" + (kind.equals("resync") ? resourceType + "\n" + resourceId : path.isBlank() ? id : path);
    }

    public String detail() {
        if (kind.equals("resync")) {
            if (resourceType.isBlank() || resourceId.isBlank()) return label.isBlank() ? "ReSync Studio" : label;
            ReSyncResourceType type = ReSyncResourceType.byTypeId(resourceType);
            FlowManager manager = FlowManager.getInstance();
            String owner = facts.getOrDefault("reSyncServerId", serverId);
            String name = manager == null ? ResourceNames.empty().label(resourceType, resourceId)
                : manager.resourceName(owner, resourceType, resourceId);
            return (type == null ? resourceType : type.displayName()) + " · " + name;
        }
        return path;
    }

    public JsonObject reference() {
        JsonObject reference = new JsonObject();
        reference.addProperty("kind", kind);
        reference.addProperty("id", id);
        reference.addProperty("label", label);
        JsonObject details = new JsonObject();
        facts.forEach((key, value) -> {
            if (!key.equals("serverId") && !key.equals("path") && !key.equals("resourceType") && !key.equals("resourceId")) details.addProperty(key, value);
        });
        if (kind.equals("resync") && ReSyncResourceType.byTypeId(resourceType) != null && !resourceId.isBlank()) {
            ResourceKey resource = new ResourceKey(ContractRef.of(OwnerId.of("restudio.resync"), ResourceTypeId.of(resourceType)), resourceId);
            details.addProperty("resourceKey", resource.canonicalText());
        }
        reference.add("facts", details);
        reference.addProperty("serverId", serverId);
        if (!path.isBlank()) reference.addProperty("path", path);
        if (!resourceType.isBlank()) reference.addProperty("resourceType", resourceType);
        if (!resourceId.isBlank()) reference.addProperty("resourceId", resourceId);
        return reference;
    }
}
