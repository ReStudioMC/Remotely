package redxax.oxy.remotely.agent;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public record AgentToggles(Map<String, Mode> packs, Mode defaultMode) {
    private static final AgentToggles READY = new AgentToggles(Map.of(), Mode.ENABLED);

    public enum Mode {
        DISABLED,
        ASK,
        ENABLED;

        public Mode intersect(Mode other) {
            return ordinal() <= other.ordinal() ? this : other;
        }
    }

    public AgentToggles {
        Objects.requireNonNull(packs, "packs");
        Objects.requireNonNull(defaultMode, "defaultMode");
        if (packs.size() > 128) throw new IllegalArgumentException("Too Many Agent Packs");
        packs.forEach((id, mode) -> {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("Pack ID Is Required");
            Objects.requireNonNull(mode, "mode");
        });
        packs = Map.copyOf(packs);
    }

    public AgentToggles(Map<String, Mode> packs) {
        this(packs, Mode.DISABLED);
    }

    public JsonObject json() {
        JsonObject value = new JsonObject();
        value.addProperty("$default", defaultMode.name());
        packs.forEach((id, mode) -> value.addProperty(id, mode.name()));
        return value;
    }

    public static AgentToggles read(JsonObject value) {
        if (value.size() > 129) throw new IllegalArgumentException("Too Many Agent Packs");
        Map<String, Mode> packs = new LinkedHashMap<>();
        Mode fallback = Mode.ENABLED;
        for (Map.Entry<String, JsonElement> entry : value.entrySet()) {
            if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Agent Pack Mode Is Invalid");
            Mode mode = Mode.valueOf(entry.getValue().getAsString());
            if (entry.getKey().equals("$default")) fallback = mode;
            else {
                if (!entry.getKey().matches("[a-z][a-z0-9._-]{0,159}")) throw new IllegalArgumentException("Agent Pack ID Is Invalid");
                packs.put(entry.getKey(), mode);
            }
        }
        return new AgentToggles(packs, fallback);
    }

    public static AgentToggles disabled() {
        return new AgentToggles(Map.of());
    }

    public static AgentToggles ready() {
        return READY;
    }

    public AgentToggles withDefaults() {
        return defaultMode == Mode.ENABLED ? this : new AgentToggles(packs, Mode.ENABLED);
    }

    public AgentToggles enableAll() {
        if (defaultMode == Mode.ENABLED && packs.values().stream().allMatch(mode -> mode == Mode.ENABLED)) return this;
        Map<String, Mode> values = new LinkedHashMap<>();
        packs.keySet().forEach(id -> values.put(id, Mode.ENABLED));
        return new AgentToggles(values, Mode.ENABLED);
    }

    public Mode mode(String pack) {
        return packs.getOrDefault(pack, defaultMode);
    }

    public AgentToggles with(String pack, Mode mode) {
        Map<String, Mode> next = new LinkedHashMap<>(packs);
        next.put(pack, mode);
        return new AgentToggles(next, defaultMode);
    }

    public static AgentToggles intersect(Set<String> packs, AgentToggles product, AgentToggles profile,
                                         AgentToggles session, AgentToggles target) {
        Map<String, Mode> result = new LinkedHashMap<>();
        for (String pack : packs) {
            result.put(pack, product.mode(pack).intersect(profile.mode(pack)).intersect(session.mode(pack)).intersect(target.mode(pack)));
        }
        return new AgentToggles(result);
    }
}
