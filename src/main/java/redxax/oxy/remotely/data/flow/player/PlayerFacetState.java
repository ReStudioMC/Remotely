package redxax.oxy.remotely.data.flow.player;

import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.RandomAccess;
import java.util.Set;
import java.util.Map;

public class PlayerFacetState {
    private String facetId;
    private String moduleId;
    private long updatedAt;
    private PlayerFacetMetadata metadata;
    private String inventoryStreamId;
    private Map<String, Object> data = Map.of();

    public PlayerFacetState() {
    }

    public PlayerFacetState(String facetId, String moduleId, long updatedAt, PlayerFacetMetadata metadata, Map<String, Object> data) {
        this(facetId, moduleId, updatedAt, metadata, data, null);
    }

    public PlayerFacetState(String facetId, String moduleId, long updatedAt, PlayerFacetMetadata metadata, Map<String, Object> data, String inventoryStreamId) {
        this.facetId = facetId; this.moduleId = moduleId; this.updatedAt = updatedAt; this.metadata = metadata;
        this.data = data == null ? Map.of() : new FrozenMap(data);
        this.inventoryStreamId = inventoryStreamId;
    }

    private static Object freeze(Object value) {
        if (value instanceof FrozenMap || value instanceof FrozenList) return value;
        if (value instanceof Map<?, ?> map) return new FrozenMap(map);
        if (value instanceof List<?> list) return new FrozenList(list);
        return value;
    }

    private static final class FrozenMap extends AbstractMap<String, Object> {
        private final Map<String, Object> values;

        private FrozenMap(Map<?, ?> source) {
            Map<String, Object> copy = new LinkedHashMap<>();
            source.forEach((key, value) -> copy.put((String) key, freeze(value)));
            values = Collections.unmodifiableMap(copy);
        }

        @Override public Set<Entry<String, Object>> entrySet() { return values.entrySet(); }
        @Override public Object get(Object key) { return values.get(key); }
        @Override public boolean containsKey(Object key) { return values.containsKey(key); }
    }

    private static final class FrozenList extends AbstractList<Object> implements RandomAccess {
        private final List<Object> values;

        private FrozenList(List<?> source) {
            List<Object> copy = new ArrayList<>(source.size());
            for (Object value : source) copy.add(freeze(value));
            values = Collections.unmodifiableList(copy);
        }

        @Override public Object get(int index) { return values.get(index); }
        @Override public int size() { return values.size(); }
    }

    public String getFacetId() {
        return facetId;
    }

    public String getModuleId() {
        return moduleId;
    }

    public long getUpdatedAt() {
        return updatedAt;
    }

    public PlayerFacetMetadata getMetadata() {
        return metadata;
    }

    public String getInventoryStreamId() { return inventoryStreamId; }

    public Map<String, Object> getData() {
        return data == null ? Map.of() : data;
    }
}
