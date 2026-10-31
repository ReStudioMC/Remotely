package redxax.oxy.remotely.data.player;

import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.data.player.management.PlayerOperation;
import redxax.oxy.remotely.data.player.model.BanInfo;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;

import java.io.IOException;
import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

public final class PlayerFiles {
    private static final int MAX_CONTENT_LENGTH = 4 * 1024 * 1024;
    private static final DateTimeFormatter BAN_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss Z").withZone(ZoneOffset.UTC);
    private Map<String, Document> documents = Map.of();
    private Snapshot snapshot = Snapshot.empty();

    public static final class Value {
        private final Map<String, Document> documents;
        private final Snapshot snapshot;

        private Value(Map<String, Document> documents, Snapshot snapshot) {
            this.documents = documents;
            this.snapshot = snapshot;
        }
    }

    private Value value = new Value(documents, snapshot);

    public synchronized Value value() {
        return value;
    }

    public static PlayerFiles copy(Value value) {
        PlayerFiles files = new PlayerFiles();
        files.apply(value);
        return files;
    }

    public synchronized void apply(Value value) {
        documents = value.documents;
        snapshot = value.snapshot;
        this.value = value;
    }

    private void changed() {
        value = new Value(documents, snapshot);
    }

    public synchronized Snapshot snapshot() {
        return snapshot;
    }

    public synchronized void clear() {
        snapshot = Snapshot.empty();
        documents = Map.of();
        changed();
    }

    public synchronized void clearWhitelist() {
        snapshot = Snapshot.empty();
        Map<String, Document> next = new LinkedHashMap<>(documents);
        next.remove("whitelist.json");
        documents = Map.copyOf(next);
        changed();
    }

    public synchronized void properties(String content) {
        requireContent(content);
        if (content.equals(snapshot.properties())) return;
        Properties values = new Properties();
        try {
            values.load(new StringReader(content));
        } catch (IOException | IllegalArgumentException failure) {
            throw new IllegalArgumentException("Server Properties Could Not Be Read", failure);
        }
        boolean enabled = Boolean.parseBoolean(values.getProperty("white-list", "false").trim());
        boolean changed = enabled != snapshot.enabled();
        snapshot = new Snapshot(content, changed ? null : snapshot.content(), enabled, changed ? Map.of() : snapshot.players());
        changed();
    }

    public synchronized void members(String content) {
        requireContent(content);
        if (content.equals(snapshot.content())) return;
        accept("whitelist.json", true, content);
        JsonArray value = documents.get("whitelist.json").values();
        Map<UUID, String> players = new LinkedHashMap<>();
        for (JsonElement element : value) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("Whitelist Entry Is Invalid");
            var entry = element.getAsJsonObject();
            if (!entry.has("uuid") || !entry.has("name")) throw new IllegalArgumentException("Whitelist Entry Is Invalid");
            players.put(UUID.fromString(entry.get("uuid").getAsString()), entry.get("name").getAsString());
        }
        snapshot = new Snapshot(snapshot.properties(), content, snapshot.enabled(), Map.copyOf(players));
        changed();
    }

    public synchronized void whitelist(Value value) {
        Map<String, Document> next = new LinkedHashMap<>(documents);
        Document members = value.documents.get("whitelist.json");
        if (members == null) next.remove("whitelist.json");
        else next.put("whitelist.json", members);
        documents = Map.copyOf(next);
        snapshot = value.snapshot;
        changed();
    }

    public static boolean editable(PlayerOperation.Type type) {
        return type == PlayerOperation.Type.BAN || type == PlayerOperation.Type.UNBAN || type == PlayerOperation.Type.OP
                || type == PlayerOperation.Type.DEOP || type == PlayerOperation.Type.WHITELIST || type == PlayerOperation.Type.UNWHITELIST;
    }

    public static String path(PlayerOperation operation) {
        return switch (operation.type()) {
            case BAN, UNBAN -> operation.flag() ? "banned-ips.json" : "banned-players.json";
            case OP, DEOP -> "ops.json";
            case WHITELIST, UNWHITELIST -> "whitelist.json";
            default -> throw new IllegalArgumentException("Player Action Needs A Running Server");
        };
    }

    public synchronized boolean contains(PlayerOperation operation, UnifiedPlayer player) {
        Document document = documents.get(path(operation));
        if (document == null) return false;
        return "banned-ips.json".equals(path(operation)) ? document.addresses().containsKey(address(player.getIp().getValue()).toLowerCase(Locale.ROOT))
                : document.identities().containsKey(player.getUuid());
    }

    public synchronized void accept(String path, boolean exists, String content) {
        requireContent(content);
        Document previous = documents.get(path);
        if (previous != null && previous.exists() == exists && previous.content().equals(content)) return;
        JsonElement parsed = JsonParser.parseString(content);
        if (!parsed.isJsonArray()) throw new IllegalArgumentException("Player File Must Contain An Array");
        JsonArray values = parsed.getAsJsonArray();
        Map<UUID, JsonObject> identities = new LinkedHashMap<>();
        Map<String, JsonObject> addresses = new LinkedHashMap<>();
        for (JsonElement value : values) {
            if (!value.isJsonObject()) throw new IllegalArgumentException("Player File Entry Is Invalid");
            JsonObject entry = value.getAsJsonObject();
            String id = text(entry, "uuid");
            if (!id.isBlank()) identities.put(UUID.fromString(id), entry);
            String ip = text(entry, "ip");
            if (!ip.isBlank()) addresses.put(ip.toLowerCase(Locale.ROOT), entry);
        }
        Map<String, Document> next = new LinkedHashMap<>(documents);
        next.put(path, new Document(exists, content, values, Map.copyOf(identities), Map.copyOf(addresses)));
        documents = Map.copyOf(next);
        changed();
    }

    public synchronized Edit edit(PlayerOperation operation, UnifiedPlayer player, boolean exists, String content) {
        String path = path(operation);
        accept(path, exists, content);
        JsonArray values = documents.get(path).values().deepCopy();
        boolean ip = "banned-ips.json".equals(path);
        String key = ip ? "ip" : "uuid";
        String identity = ip ? address(player.getIp().getValue()) : player.getUuid().toString();
        if (identity.isBlank()) throw new IllegalArgumentException("Player IP Is Unavailable");
        boolean add = operation.type() == PlayerOperation.Type.BAN || operation.type() == PlayerOperation.Type.OP
                || operation.type() == PlayerOperation.Type.WHITELIST;
        boolean present = false;
        for (int index = values.size() - 1; index >= 0; index--) {
            if (!identity.equalsIgnoreCase(text(values.get(index).getAsJsonObject(), key))) continue;
            present = true;
            if (!add) values.remove(index);
        }
        if (add && !present) {
            JsonObject entry = new JsonObject();
            entry.addProperty(key, identity);
            if (!ip) entry.addProperty("name", player.getName());
            if (operation.type() == PlayerOperation.Type.OP) {
                entry.addProperty("level", 4);
                entry.addProperty("bypassesPlayerLimit", false);
            } else if (operation.type() == PlayerOperation.Type.BAN) {
                entry.addProperty("created", BAN_DATE.format(Instant.now()));
                entry.addProperty("source", "Remotely");
                entry.addProperty("expires", "forever");
                entry.addProperty("reason", operation.text().isBlank() ? "Banned By Operator" : operation.text());
            }
            values.add(entry);
        }
        return new Edit(path, exists, content, add == present ? content : values.toString());
    }

    public synchronized List<PlayerUpdateBatch> projection(List<UnifiedPlayer> players) {
        Map<UUID, JsonObject> ops = identities("ops.json");
        Map<UUID, JsonObject> bans = identities("banned-players.json");
        Map<UUID, UnifiedPlayer> known = new LinkedHashMap<>();
        Map<UUID, String> names = new LinkedHashMap<>(snapshot.players());
        ops.forEach((id, entry) -> names.put(id, text(entry, "name")));
        bans.forEach((id, entry) -> names.put(id, text(entry, "name")));
        for (UnifiedPlayer player : players) {
            known.put(player.getUuid(), player);
            names.putIfAbsent(player.getUuid(), player.getName());
        }
        List<PlayerUpdateBatch> batches = new ArrayList<>();
        PlayerUpdateBatch batch = new PlayerUpdateBatch("player-files", 1_000);
        for (var entry : names.entrySet()) {
            UUID id = entry.getKey();
            String name = entry.getValue();
            UnifiedPlayer player = known.get(id);
            PlayerUpdateBatch.PlayerUpdate update = new PlayerUpdateBatch.PlayerUpdate(id, name);
            Boolean op = documents.containsKey("ops.json") ? ops.containsKey(id) : null;
            if (op != null && (player == null || player.isOp() != op || !"player-files".equals(player.getOp().getSource()))) update.setOp(op);
            JsonObject ban = bans.get(id);
            BanInfo info = null;
            if (ban != null) {
                info = new BanInfo(id.toString(), name, text(ban, "created"), text(ban, "source"), text(ban, "expires"), text(ban, "reason"));
            } else {
                JsonObject ipBan = player == null ? null : ipBan(player.getIp().getValue());
                if (ipBan != null) info = new BanInfo(id.toString(), name, text(ipBan, "created"), "IP Ban", text(ipBan, "expires"), text(ipBan, "reason"));
            }
            if (info != null && (player == null || !info.equals(player.getBan().getValue()) || !"player-files".equals(player.getBan().getSource()))) update.setBan(info);
            else if (info == null && (player == null || player.getBan().getValue() != null || !"player-files".equals(player.getBan().getSource()))
                    && documents.containsKey("banned-players.json") && documents.containsKey("banned-ips.json")) update.clearBan();
            if (player != null && update.getOp() == null && update.getBan() == null && !update.shouldClearBan()
                    && (name == null || name.isEmpty() || name.equals(player.getName()))) continue;
            batch.add(update);
            if (batch.getUpdates().size() == 64) {
                batches.add(batch);
                batch = new PlayerUpdateBatch("player-files", 1_000);
            }
        }
        if (!batch.getUpdates().isEmpty()) batches.add(batch);
        return List.copyOf(batches);
    }

    public void project(PlayerService service) {
        for (PlayerUpdateBatch batch : projection(service.getRegistry().getAll())) service.submitUpdate(batch);
    }

    private Map<UUID, JsonObject> identities(String path) {
        Document document = documents.get(path);
        return document == null ? Map.of() : document.identities();
    }

    private JsonObject ipBan(String ip) {
        Document document = documents.get("banned-ips.json");
        if (document == null || ip == null) return null;
        return document.addresses().get(address(ip).toLowerCase(Locale.ROOT));
    }

    public static String address(String ip) {
        if (ip == null) return "";
        String value = ip.trim().replaceFirst("^/", "");
        if (value.startsWith("[") && value.contains("]")) value = value.substring(1, value.indexOf(']'));
        else if (value.matches("[0-9.]+:[0-9]+")) value = value.substring(0, value.indexOf(':'));
        return value.matches("[0-9a-fA-F:.]+") ? value : "";
    }

    private static String text(JsonObject entry, String key) {
        JsonElement value = entry.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private record Document(boolean exists, String content, JsonArray values, Map<UUID, JsonObject> identities, Map<String, JsonObject> addresses) {
    }

    public record Edit(String path, boolean existed, String before, String after) {
    }

    private static void requireContent(String content) {
        if (content == null || content.length() > MAX_CONTENT_LENGTH) throw new IllegalArgumentException("Whitelist Data Is Unavailable");
    }

    public record Snapshot(String properties, String content, boolean enabled, Map<UUID, String> players) {
        private static Snapshot empty() {
            return new Snapshot(null, null, false, Map.of());
        }

        public boolean ready() {
            return properties != null && content != null;
        }
    }
}
