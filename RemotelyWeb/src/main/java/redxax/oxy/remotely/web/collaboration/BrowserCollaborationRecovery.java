package redxax.oxy.remotely.web.collaboration;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.browser.Storage;
import restudio.rebase.collaboration.CollaborationRecovery;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.JsonTreeParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;

public final class BrowserCollaborationRecovery implements CollaborationRecovery {
    private static final String NATIVE_OWNER = UUID.randomUUID().toString();
    private static final Map<String, Async<Store>> STORES = new LinkedHashMap<>();
    private final Store store;
    private final BiFunction<String, String, String> accounts;
    private record Account(String authority, String subject) {}
    private final Map<Account, String> scopes = new LinkedHashMap<>();

    private BrowserCollaborationRecovery(Store store, BiFunction<String, String, String> accounts) {
        this.store = store;
        this.accounts = accounts;
    }

    public static Async<BrowserCollaborationRecovery> open(String namespace, BiFunction<String, String, String> accounts) {
        if (namespace == null || namespace.isBlank() || accounts == null) {
            return Async.failed(new IllegalArgumentException("Collaboration Recovery Scope Is Required"));
        }
        Async<Store> opening = STORES.get(namespace);
        if (opening == null) {
            opening = Async.pending();
            STORES.put(namespace, opening);
            Async<Store> admitted = opening;
            try {
                Store store = new Store(namespace);
                claim(store.lock(NATIVE_OWNER)).whenComplete((owned, failure) -> {
                    if (failure != null || !Boolean.TRUE.equals(owned)) {
                        STORES.remove(namespace, admitted);
                        admitted.fail(failure == null ? new IllegalStateException("Collaboration Recovery Owner Is Unavailable") : failure);
                    } else {
                        store.owners.add(NATIVE_OWNER);
                        admitted.complete(store);
                    }
                });
            } catch (Throwable failure) {
                STORES.remove(namespace, admitted);
                admitted.fail(unavailable(failure));
            }
        }
        Async<BrowserCollaborationRecovery> result = Async.pending();
        opening.whenComplete((store, failure) -> {
            if (failure != null) result.fail(failure);
            else store.admit().whenComplete((ignored, problem) -> {
                if (problem != null) result.fail(problem);
                else result.complete(new BrowserCollaborationRecovery(store, accounts));
            });
        });
        return result;
    }

    @Override
    public List<Entry> entries() {
        List<Entry> result = new ArrayList<>();
        for (Resident resident : store.records.values()) {
            if (store.owners.contains(resident.entry().nativeOwner())) result.add(resident.entry());
        }
        return List.copyOf(result);
    }

    @Override
    public Entry refresh(String id) {
        Resident resident = store.read(id);
        if (resident == null) return null;
        store.requireOwner(resident.entry());
        return resident.entry();
    }

    @Override
    public void write(Entry entry) {
        Objects.requireNonNull(entry);
        store.requireOwner(entry);
        Entry before = refresh(entry.id());
        if (before != null && (!before.account().equals(entry.account()) || !before.subject().equals(entry.subject())
                || !before.kind().equals(entry.kind()))) throw new SecurityException("Original Collaboration Recovery Identity Is Required");
        String bytes = encode(entry);
        if (bytes.getBytes(StandardCharsets.UTF_8).length > 1024 * 1024) throw new IllegalStateException("Collaboration Recovery Record Is Too Large");
        store.commit(entry.id(), bytes);
        store.records.put(entry.id(), new Resident(bytes, entry));
    }

    @Override
    public void remove(String id) {
        refresh(id);
        store.commit(id, null);
        store.records.remove(id);
    }

    @Override
    public String nativeOwner() { return NATIVE_OWNER; }

    @Override
    public String account(String authority, String subject) {
        if (authority == null || authority.isBlank() || subject == null || subject.isBlank()) return "";
        Account key = new Account(authority, subject);
        String scope = scopes.get(key);
        if (scope != null) return scope;
        scope = Objects.requireNonNull(accounts.apply(authority, subject), "Original Recovery Account Is Required");
        if (scope.isBlank()) throw new IllegalStateException("Original Recovery Account Is Required");
        if (scopes.size() == 256) scopes.remove(scopes.keySet().iterator().next());
        scopes.put(key, scope);
        return scope;
    }

    private record Resident(String bytes, Entry entry) {}

    private static final class Store {
        private final Storage storage;
        private final String prefix;
        private final Set<String> owners = new LinkedHashSet<>();
        private final Map<String, Resident> records = new LinkedHashMap<>();
        private Async<Void> admission;

        private Store(String namespace) {
            storage = Objects.requireNonNull(Storage.getLocalStorage(), "Persistent Browser Storage Is Required");
            prefix = "remotely:collaboration:recovery:v1:" + namespace.length() + ":" + namespace + ":";
        }

        private String lock(String owner) { return prefix + "native:" + owner; }

        private Async<Void> admit() {
            if (admission != null && !admission.isDone()) return admission;
            Async<Void> result = Async.pending();
            admission = result;
            try {
                String probe = prefix + "probe:" + NATIVE_OWNER;
                storage.setItem(probe, NATIVE_OWNER);
                if (!NATIVE_OWNER.equals(storage.getItem(probe))) throw new IllegalStateException("Collaboration Recovery Storage Was Not Committed");
                storage.removeItem(probe);
                if (storage.getItem(probe) != null) throw new IllegalStateException("Collaboration Recovery Storage Was Not Removed");
                Set<String> found = new LinkedHashSet<>();
                Set<String> candidates = new LinkedHashSet<>();
                for (JsonElement key : JsonTreeParser.parseStrict(keys(prefix + "entry:")).getAsJsonArray()) {
                    if (found.size() >= 4096) throw new IllegalStateException("Collaboration Recovery Storage Is Full");
                    String id = key.getAsString().substring((prefix + "entry:").length());
                    found.add(id);
                    Resident resident = read(id);
                    if (resident != null && !owners.contains(resident.entry().nativeOwner())) candidates.add(resident.entry().nativeOwner());
                }
                records.keySet().retainAll(found);
                Async<Void> claiming = Async.completed(null);
                for (String owner : candidates) {
                    claiming = claiming.thenCompose(ignored -> claim(lock(owner)).thenApply(owned -> {
                        if (Boolean.TRUE.equals(owned)) owners.add(owner);
                        return null;
                    }));
                }
                claiming.whenComplete((ignored, failure) -> {
                    if (failure != null) result.fail(failure);
                    else {
                        try {
                            Set<String> settled = new LinkedHashSet<>();
                            for (JsonElement key : JsonTreeParser.parseStrict(keys(prefix + "entry:")).getAsJsonArray()) {
                                if (settled.size() >= 4096) throw new IllegalStateException("Collaboration Recovery Storage Is Full");
                                String id = key.getAsString().substring((prefix + "entry:").length());
                                settled.add(id);
                                read(id);
                            }
                            records.keySet().retainAll(settled);
                            result.complete(null);
                        } catch (Throwable problem) { result.fail(unavailable(problem)); }
                    }
                });
            } catch (Throwable failure) { result.fail(unavailable(failure)); }
            return result;
        }

        private String key(String id) {
            if (id == null || !id.matches("[A-Za-z0-9._-]{1,160}") || id.startsWith(".")) {
                throw new IllegalArgumentException("Collaboration Recovery Identity Is Invalid");
            }
            return prefix + "entry:" + id;
        }

        private Resident read(String id) {
            try {
                String bytes = storage.getItem(key(id));
                if (bytes == null) { records.remove(id); return null; }
                Resident resident = records.get(id);
                if (resident != null && resident.bytes().equals(bytes)) return resident;
                if (bytes.getBytes(StandardCharsets.UTF_8).length > 1024 * 1024) throw new IllegalStateException("Collaboration Recovery Record Is Too Large");
                Entry entry = decode(bytes);
                if (!id.equals(entry.id())) throw new SecurityException("Collaboration Recovery Identity Changed");
                resident = new Resident(bytes, entry);
                records.put(id, resident);
                return resident;
            } catch (Throwable failure) { records.remove(id); throw unavailable(failure); }
        }

        private void requireOwner(Entry entry) {
            if (!owners.contains(entry.nativeOwner())) throw new IllegalStateException("Collaboration Recovery Belongs To Another Live Document");
        }

        private void commit(String id, String bytes) {
            try {
                String key = key(id);
                if (bytes == null) storage.removeItem(key);
                else storage.setItem(key, bytes);
                if (!Objects.equals(bytes, storage.getItem(key))) throw new IllegalStateException("Collaboration Recovery Storage Was Not Committed");
            } catch (Throwable failure) { records.remove(id); throw unavailable(failure); }
        }
    }

    private static String encode(Entry entry) {
        JsonObject value = new JsonObject();
        value.addProperty("version", 1);
        value.addProperty("id", entry.id());
        value.addProperty("account", entry.account());
        value.addProperty("subject", entry.subject());
        value.addProperty("kind", entry.kind());
        value.addProperty("serverId", entry.serverId());
        value.addProperty("requestId", entry.requestId());
        value.addProperty("sessionId", entry.sessionId());
        value.addProperty("participantId", entry.participantId());
        value.addProperty("generation", entry.generation());
        value.addProperty("revision", entry.revision());
        value.addProperty("channelId", entry.channelId());
        value.addProperty("proof", entry.proof());
        value.addProperty("nativeOwner", entry.nativeOwner());
        value.addProperty("nativeSettled", entry.nativeSettled());
        if (entry.withdrawApproval()) value.addProperty("withdrawApproval", true);
        if (entry.action() != null) {
            JsonObject action = new JsonObject();
            action.addProperty("identity", entry.action().identity());
            action.addProperty("request", entry.action().request());
            action.addProperty("state", entry.action().state());
            action.addProperty("result", entry.action().result());
            value.add("action", action);
        }
        return JsonTreeParser.write(value);
    }

    private static Entry decode(String bytes) {
        JsonObject value = JsonTreeParser.parseStrict(bytes).getAsJsonObject();
        if (!value.has("version") || value.get("version").getAsInt() != 1) throw new IllegalArgumentException("Collaboration Recovery Version Is Unsupported");
        String kind = required(value, "kind");
        if (!Set.of("HOST", "SESSION", "PARTICIPANT", "ACTION").contains(kind)) throw new IllegalArgumentException("Collaboration Recovery Kind Is Invalid");
        JsonElement settled = value.get("nativeSettled");
        if (settled == null || !settled.isJsonPrimitive() || !settled.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Collaboration Recovery Native State Is Invalid");
        JsonElement withdrawal = value.get("withdrawApproval");
        if (withdrawal != null && (!withdrawal.isJsonPrimitive() || !withdrawal.getAsJsonPrimitive().isBoolean())) throw new IllegalArgumentException("Collaboration Recovery Approval State Is Invalid");
        Action action = null;
        if (value.has("action")) {
            JsonObject item = value.getAsJsonObject("action");
            action = new Action(required(item, "identity"), required(item, "request"), required(item, "state"), optional(item, "result"));
        }
        return new Entry(required(value, "id"), required(value, "account"), required(value, "subject"), kind,
                required(value, "serverId"), optional(value, "requestId"), optional(value, "sessionId"), optional(value, "participantId"),
                optional(value, "generation"), optional(value, "revision"), optional(value, "channelId"), optional(value, "proof"),
                required(value, "nativeOwner"), settled.getAsBoolean(), action, withdrawal != null && withdrawal.getAsBoolean());
    }

    private static String required(JsonObject value, String key) {
        String result = optional(value, key);
        if (result == null || result.isBlank()) throw new IllegalArgumentException("Collaboration Recovery Field Is Required: " + key);
        return result;
    }

    private static String optional(JsonObject value, String key) {
        JsonElement item = value.get(key);
        if (item == null || item.isJsonNull()) return null;
        if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Collaboration Recovery Field Is Invalid: " + key);
        return item.getAsString();
    }

    private static IllegalStateException unavailable(Throwable failure) {
        return new IllegalStateException("Collaboration Recovery Storage Is Unavailable", failure);
    }

    private static Async<Boolean> claim(String key) {
        Async<Boolean> result = Async.pending();
        try {
            hold(key, (owned, failure) -> {
                if (failure != null) result.fail(new IllegalStateException(failure));
                else result.complete(owned);
            });
        } catch (Throwable failure) { result.fail(unavailable(failure)); }
        return result;
    }

    @JSFunctor
    private interface Claimed extends JSObject {
        void complete(boolean owned, String failure);
    }

    @JSBody(params = {"key", "callback"}, script = """
            try {
                if (!window.navigator.locks || !window.navigator.locks.request) {
                    callback(false, 'Safe Collaboration Recovery Requires Browser Locks');
                    return;
                }
                window.navigator.locks.request(key, {mode: 'exclusive', ifAvailable: true}, function(lock) {
                    if (!lock) { callback(false, null); return; }
                    return new Promise(function() { callback(true, null); });
                }).catch(function(error) { callback(false, String(error)); });
            } catch (error) { callback(false, String(error)); }
            """)
    private static native void hold(String key, Claimed callback);

    @JSBody(params = "prefix", script = """
            var result = [];
            for (var i = 0; i < window.localStorage.length; i++) {
                var key = window.localStorage.key(i);
                if (key && key.indexOf(prefix) === 0) result.push(key);
            }
            return JSON.stringify(result);
            """)
    private static native String keys(String prefix);
}
