package redxax.oxy.remotely.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.agent.transport.AgentTransport;
import redxax.oxy.remotely.config.RemotelyConfigStore;
import restudio.rebase.agent.AgentContext;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

public final class AgentThreadStore {
    private static final String KEY = "remotely.agent.threads.v1";
    private static final int MAX_BODY = 16 * 1024 * 1024;
    private static final Set<String> THREAD_FIELDS = Set.of("user", "realm", "id", "profile", "title", "name", "agent", "packs", "application", "product", "session", "targets", "targetPacks", "updates", "started", "conversation");
    private static final Set<String> CONVERSATION_FIELDS = Set.of("sessionId", "scope");
    private static final Set<String> UPDATE_FIELDS = Set.of("sequence", "generation", "turnId", "elapsedMillis", "type", "text", "toolCallId", "status", "truncated", "payload");
    private static final Set<String> PAYLOAD_FIELDS = Set.of("size", "title", "kind", "name", "messageId", "content", "locations", "rawInput", "rawOutput", "structured");
    private static final Set<String> BLOCK_FIELDS = Set.of("type", "text", "mimeType", "uri", "path", "oldText", "newText", "value");
    private static final Set<String> LOCATION_FIELDS = Set.of("path", "line");
    private final RemotelyConfigStore config;
    private final Consumer<Runnable> worker;
    private String encoded;
    private List<Thread> resident;
    private Map<Key, Stored> serialized = Map.of();
    private Set<Key> initial = Set.of();
    private boolean pruning;
    private String documentStart = "{\"version\":2,\"threads\":[";
    private String documentEnd = "]}";
    private record Key(Owner owner, String id) {}
    private record Stored(Thread thread, String body) {}

    public record Owner(String userId, String realm) {
        public Owner {
            if (userId == null || userId.isBlank() || userId.length() > 256 || userId.chars().anyMatch(Character::isISOControl) || realm == null || realm.isBlank() || realm.length() > 1024 || realm.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("Conversation Owner Is Invalid");
            }
        }
    }

    public record Thread(Owner owner, String id, String profileId, String title, String agentId, AgentToggles toggles,
                         AgentSession.Settings settings, List<AgentUpdate> updates, AgentTransport.Conversation conversation, String name) {
        public Thread(Owner owner, String id, String profileId, String title, String agentId, AgentToggles toggles,
                      AgentSession.Settings settings, List<AgentUpdate> updates) {
            this(owner, id, profileId, title, agentId, toggles, settings, updates, null, "");
        }

        public Thread(Owner owner, String id, String profileId, String title, String agentId, AgentToggles toggles,
                      AgentSession.Settings settings, List<AgentUpdate> updates, AgentTransport.Conversation conversation) {
            this(owner, id, profileId, title, agentId, toggles, settings, updates, conversation, "");
        }

        public Thread {
            Objects.requireNonNull(owner, "owner");
            if (id == null || id.isBlank() || id.length() > 256 || id.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Conversation ID Is Invalid");
            new AgentProfile(profileId, title, agentId, toggles);
            Objects.requireNonNull(settings, "settings");
            name = threadName(name);
            updates = List.copyOf(updates);
            if (updates.size() > 256 || updates.stream().mapToInt(AgentUpdate::weight).sum() > 262144) throw new IllegalArgumentException("Conversation Exceeds Its Limit");
        }
    }

    static String threadName(String value) {
        if (value == null || value.length() > 96 || value.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("Thread Title Must Be A Single Line Of Up To 96 Characters");
        return value.strip();
    }

    public AgentThreadStore(RemotelyConfigStore config, Consumer<Runnable> worker) {
        this.config = Objects.requireNonNull(config, "config");
        this.worker = Objects.requireNonNull(worker, "worker");
    }

    void execute(Runnable task) { worker.accept(task); }

    public synchronized boolean initiallyStored(Owner owner, String id) {
        load();
        return initial.contains(new Key(owner, id));
    }

    public synchronized List<Thread> load() {
        if (resident != null) return resident;
        encoded = config.get(KEY, null);
        if (encoded == null || encoded.isBlank()) return resident = List.of();
        if (!AgentUpdate.jsonShape(encoded, MAX_BODY, 32, MAX_BODY)) throw new IllegalStateException("Saved Conversations Exceed Their Structure Limits");
        JsonObject document = JsonParser.parseString(encoded).getAsJsonObject();
        JsonElement format = document.get("version");
        if (format == null || !format.isJsonPrimitive() || !format.getAsJsonPrimitive().isNumber()
                || !Set.of("1", "2").contains(format.getAsString())) throw new IllegalStateException("Saved Conversation Format Is Unsupported");
        int version = format.getAsInt();
        JsonArray entries = document.getAsJsonArray("threads");
        if (entries.size() > 256) throw new IllegalStateException("Too Many Saved Conversations");
        if (document.has("rejected") && !document.get("rejected").isJsonArray()) throw new IllegalStateException("Saved Conversation Recovery Is Invalid");
        List<Thread> next = new ArrayList<>();
        List<JsonElement> recovery = new ArrayList<>();
        boolean pruned = version == 1;
        Set<Key> identities = new HashSet<>();
        for (JsonElement entry : entries) {
            try {
                JsonObject value = entry.getAsJsonObject();
                shape(value);
                AgentTransport.Conversation conversation = null;
                boolean invalidConversation = false;
                try { conversation = conversation(value.get("conversation"), version); }
                catch (RuntimeException invalid) { invalidConversation = true; }
                Thread thread = read(value, conversation);
                if (!identities.add(new Key(thread.owner(), thread.id()))) throw new IllegalArgumentException("Conversation Identity Is Duplicated");
                JsonElement started = value.get("started");
                if (started != null && (!started.isJsonPrimitive() || !started.getAsJsonPrimitive().isBoolean())) throw new IllegalArgumentException("Conversation Start Marker Is Invalid");
                if (invalidConversation) {
                    recovery.add(entry);
                    pruned = true;
                }
                if (!invalidConversation && (started == null || !started.getAsBoolean()) && empty(thread)) {
                    pruned = true;
                } else next.add(thread);
            } catch (RuntimeException invalid) { recovery.add(entry); }
        }
        if (document.has("rejected") && document.get("rejected").isJsonArray()) {
            for (JsonElement entry : document.getAsJsonArray("rejected")) recovery.add(entry);
        }
        document.remove("version");
        document.remove("threads");
        document.remove("rejected");
        String extra = document.toString();
        documentStart = extra.substring(0, extra.length() - 1) + (document.size() == 0 ? "" : ",") + "\"version\":2,\"threads\":[";
        if (!recovery.isEmpty()) {
            JsonArray rejected = new JsonArray();
            recovery.forEach(rejected::add);
            documentEnd = "],\"rejected\":" + rejected + "}";
        }
        pruning = pruned;
        resident = List.copyOf(next);
        Set<Key> identitiesAtLoad = new HashSet<>();
        for (Thread thread : resident) identitiesAtLoad.add(new Key(thread.owner(), thread.id()));
        initial = Set.copyOf(identitiesAtLoad);
        return resident;
    }

    private static AgentTransport.Conversation conversation(JsonElement value, int version) {
        if (value == null || value.isJsonNull()) return null;
        if (version != 2) throw new IllegalArgumentException("Saved Conversation Cursor Format Is Unsupported");
        JsonObject cursor = value.getAsJsonObject();
        fields(cursor, CONVERSATION_FIELDS, "sessionId", "scope");
        return new AgentTransport.Conversation(text(cursor, "sessionId"), text(cursor, "scope"));
    }

    private static void shape(JsonObject value) {
        fields(value, THREAD_FIELDS, "user", "realm", "id", "profile", "title", "name", "agent", "application");
        for (String name : List.of("packs", "product", "session")) packShape(value.getAsJsonObject(name));
        for (Map.Entry<String, JsonElement> packs : value.getAsJsonObject("targetPacks").entrySet()) packShape(packs.getValue().getAsJsonObject());
        for (JsonElement target : value.getAsJsonArray("targets")) requireString(target);
        for (JsonElement raw : value.getAsJsonArray("updates")) {
            JsonObject update = raw.getAsJsonObject();
            fields(update, UPDATE_FIELDS, "sequence", "generation", "type", "text", "toolCallId", "status");
            JsonElement truncated = update.get("truncated");
            if (truncated == null || !truncated.isJsonPrimitive() || !truncated.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Saved Agent Truncation Is Invalid");
            JsonObject payload = update.getAsJsonObject("payload");
            fields(payload, PAYLOAD_FIELDS, "title", "kind", "name", "messageId");
            requireInteger(payload.get("size"));
            for (JsonElement block : payload.getAsJsonArray("content")) {
                fields(block.getAsJsonObject(), BLOCK_FIELDS, "type", "text", "mimeType", "uri", "path", "oldText", "newText");
            }
            for (JsonElement location : payload.getAsJsonArray("locations")) {
                JsonObject item = location.getAsJsonObject();
                fields(item, LOCATION_FIELDS, "path");
                requireInteger(item.get("line"));
            }
        }
    }

    private static void packShape(JsonObject value) {
        for (Map.Entry<String, JsonElement> mode : value.entrySet()) requireString(mode.getValue());
    }

    private static void fields(JsonObject value, Set<String> allowed, String... strings) {
        if (!allowed.containsAll(value.keySet())) throw new IllegalArgumentException("Saved Conversation Has Unknown Fields");
        for (String name : strings) if (value.has(name)) requireString(value.get(name));
    }

    private static void requireString(JsonElement value) {
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Saved Conversation Text Is Invalid");
    }

    private static void requireInteger(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || value.getAsDouble() != value.getAsInt() || value.getAsInt() < 0) throw new IllegalArgumentException("Saved Conversation Number Is Invalid");
    }

    synchronized boolean pruning() { return pruning; }

    static List<AgentUpdate> retained(List<AgentUpdate> updates) {
        int start = updates.size();
        int weight = 0;
        while (start > 0) {
            AgentUpdate update = updates.get(start - 1);
            boolean whole = start == 1;
            if (updates.size() - start + (whole ? 1 : 2) > 256 || weight + update.weight() + (whole ? 0 : 64) > 262144) break;
            weight += update.weight();
            start--;
        }
        if (start == 0) return updates;
        AgentUpdate first = updates.get(start);
        List<AgentUpdate> result = new ArrayList<>(updates.size() - start + 1);
        result.add(new AgentUpdate(Math.max(0, first.sequence() - 1), first.generation(), "truncation", "Earlier Conversation Content Was Not Saved", "", "", true));
        result.addAll(updates.subList(start, updates.size()));
        return result;
    }

    static boolean hasMessage(AgentUpdate update) {
        return ("user_message_chunk".equals(update.type()) || "agent_message_chunk".equals(update.type()))
                && (!update.text().isBlank() || !update.payload().content().isEmpty());
    }

    private static boolean empty(Thread thread) {
        for (AgentUpdate update : thread.updates()) {
            if (hasMessage(update) || update.truncated()) return false;
            if (!Set.of("user_message_chunk", "agent_message_chunk", "prompt_result", "prompt_error").contains(update.type())) return false;
            AgentUpdate.Payload payload = update.payload();
            if (!payload.content().isEmpty() || !payload.locations().isEmpty() || !(payload.input() instanceof AgentUpdate.NullValue)
                    || !(payload.output() instanceof AgentUpdate.NullValue)) return false;
            if (payload.structured() instanceof AgentUpdate.ObjectValue object) {
                if (!Set.of("stopReason", "sessionUpdate", "title", "status").containsAll(object.fields().keySet())) return false;
                if (object.fields().values().stream().anyMatch(value -> !(value instanceof AgentUpdate.ScalarValue))) return false;
            } else if (!(payload.structured() instanceof AgentUpdate.NullValue)) return false;
        }
        return true;
    }

    public synchronized void save(List<Thread> threads) {
        load();
        List<Thread> next = List.copyOf(threads);
        if (resident.equals(next) && !pruning) return;
        if (next.size() > 256) throw new IllegalStateException("Too Many Saved Conversations. Delete A Conversation First");
        Map<Key, Stored> prepared = new LinkedHashMap<>();
        StringBuilder document = new StringBuilder(documentStart);
        for (Thread thread : next) {
            Key key = new Key(thread.owner(), thread.id());
            Stored entry = serialized.get(key);
            if (entry == null || entry.thread() != thread) {
                String body = write(thread).toString();
                if (!AgentUpdate.jsonShape(body, MAX_BODY, 31, MAX_BODY)) throw new IllegalStateException("Conversation Exceeds Its Structure Limits");
                entry = new Stored(thread, body);
            }
            if (prepared.putIfAbsent(key, entry) != null) throw new IllegalArgumentException("Conversation Identity Is Duplicated");
            if (prepared.size() > 1) document.append(',');
            document.append(entry.body());
            if (document.length() + documentEnd.length() > MAX_BODY) throw new IllegalStateException("Saved Conversations Exceed Their Limit. Delete A Conversation First");
        }
        String body = document.append(documentEnd).toString();
        if (body.length() > MAX_BODY) throw new IllegalStateException("Saved Conversations Exceed Their Limit. Delete A Conversation First");
        config.commit(KEY, encoded, body);
        encoded = body;
        resident = next;
        serialized = Map.copyOf(prepared);
        pruning = false;
    }

    private static JsonObject write(Thread thread) {
        JsonObject value = new JsonObject();
        value.addProperty("user", thread.owner().userId());
        value.addProperty("realm", thread.owner().realm());
        value.addProperty("id", thread.id());
        value.addProperty("started", true);
        value.addProperty("profile", thread.profileId());
        value.addProperty("title", thread.title());
        if (!thread.name().isEmpty()) value.addProperty("name", thread.name());
        value.addProperty("agent", thread.agentId());
        if (thread.conversation() != null) {
            JsonObject conversation = new JsonObject();
            conversation.addProperty("sessionId", thread.conversation().sessionId());
            conversation.addProperty("scope", thread.conversation().scope());
            value.add("conversation", conversation);
        }
        value.add("packs", packs(thread.toggles()));
        AgentSession.Settings settings = thread.settings();
        value.addProperty("application", settings.application());
        value.add("product", packs(settings.product()));
        value.add("session", packs(settings.session()));
        JsonArray targets = new JsonArray();
        settings.targets().stream().sorted().forEach(targets::add);
        value.add("targets", targets);
        JsonObject scoped = new JsonObject();
        settings.targetPacks().forEach((id, toggles) -> scoped.add(id, packs(toggles)));
        value.add("targetPacks", scoped);
        JsonArray updates = new JsonArray();
        for (AgentUpdate update : thread.updates()) updates.add(update.stored());
        value.add("updates", updates);
        return value;
    }

    private static Thread read(JsonObject value, AgentTransport.Conversation conversation) {
        JsonArray updates = value.getAsJsonArray("updates");
        if (updates.size() > 256) throw new IllegalArgumentException("Conversation Exceeds Its Limit");
        List<AgentUpdate> history = new ArrayList<>();
        for (JsonElement update : updates) history.add(AgentUpdate.restore(update.getAsJsonObject()));
        JsonArray targets = value.getAsJsonArray("targets");
        if (targets.size() > 128) throw new IllegalArgumentException("Too Many Conversation Targets");
        Set<String> selected = new LinkedHashSet<>();
        for (JsonElement target : targets) selected.add(target.getAsString());
        Map<String, AgentToggles> scoped = new LinkedHashMap<>();
        JsonObject targetPacks = value.getAsJsonObject("targetPacks");
        if (targetPacks.size() > 4096) throw new IllegalArgumentException("Too Many Conversation Targets");
        targetPacks.entrySet().forEach(entry -> scoped.put(entry.getKey(), packs(entry.getValue().getAsJsonObject())));
        AgentSession.Settings settings = new AgentSession.Settings(text(value, "application"), AgentContext.Runtime.DESKTOP,
                packs(value.getAsJsonObject("product")), packs(value.getAsJsonObject("session")), selected, scoped);
        return new Thread(new Owner(text(value, "user"), text(value, "realm")), text(value, "id"), text(value, "profile"),
                text(value, "title"), text(value, "agent"), packs(value.getAsJsonObject("packs")), settings, history, conversation, value.has("name") ? text(value, "name") : "");
    }

    private static JsonObject packs(AgentToggles toggles) {
        return toggles.json();
    }

    private static AgentToggles packs(JsonObject value) {
        return AgentToggles.read(value);
    }

    private static String text(JsonObject value, String name) { return value.get(name).getAsString(); }
}
