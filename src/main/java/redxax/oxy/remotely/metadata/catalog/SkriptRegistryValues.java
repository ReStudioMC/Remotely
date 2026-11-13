package redxax.oxy.remotely.metadata.catalog;

import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.OptionCatalogLoader;
import restudio.rebase.ui.screens.editor.completion.skript.SkriptMinecraftValue.Category;
import restudio.rebase.ui.screens.editor.completion.skript.SkriptMinecraftValues;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SkriptRegistryValues implements SkriptMinecraftValues {
    private final ServerSettingsCatalogService service;
    private final FlowManager flows;
    private final String serverId;
    private final String version;
    private final Map<Category, Values> admitted = new EnumMap<>(Category.class);
    private final Set<Category> requested = EnumSet.noneOf(Category.class);
    private ServerSettingsCatalogService.View view;
    private long generation = -1;
    private boolean closed;

    public SkriptRegistryValues(ServerSettingsCatalogService service, FlowManager flows, String serverId, String version) {
        this.service = service;
        this.flows = flows;
        this.serverId = serverId;
        this.version = version;
    }

    @Override
    public synchronized List<String> values(Category category) {
        if (closed) return List.of();
        String source = switch (category) {
            case ITEM -> "item";
            case BLOCK -> "block";
            case ENTITY -> "entity_type";
            case SOUND -> "sound";
            case PARTICLE -> "particle";
            case ENCHANTMENT -> "enchantment";
            case POTION_EFFECT -> "potion_effect";
            case BIOME -> "biome";
            case ATTRIBUTE -> "attribute";
            default -> "";
        };
        if (source.isEmpty()) return List.of();
        long current = flows == null ? 0L : flows.currentServerConnectionToken(serverId).generation();
        if (view == null || generation != current) {
            releaseView();
            generation = current;
            view = service.open(serverId, current, version);
        }
        String id = "server:minecraft:" + source;
        if (current > 0 && requested.add(category)) OptionCatalogLoader.preload(serverId, id);
        var snapshot = view.catalog(id, "", List.of());
        if (snapshot == null) return List.of();
        Values previous = admitted.get(category);
        if (previous != null && previous.stamp().equals(snapshot.stamp())) return previous.ids();
        List<String> values = snapshot.items().stream()
                .filter(item -> item.item().available() && item.state() == ResolvedCatalogRepository.ItemState.AVAILABLE)
                .map(ResolvedCatalogRepository.ResolvedItem::value).toList();
        admitted.put(category, new Values(snapshot.stamp(), values));
        return values;
    }

    @Override
    public synchronized void close() {
        closed = true;
        releaseView();
    }

    private void releaseView() {
        if (view != null) view.close();
        view = null;
        admitted.clear();
        requested.clear();
    }

    private record Values(ResolvedCatalogRepository.Stamp stamp, List<String> ids) {}
}
