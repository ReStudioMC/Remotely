package redxax.oxy.remotely.ui.server.containers;

import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import restudio.rebase.backend.player.PlayerSnapshot;
import restudio.rescreen.config.ConfigStore;
import restudio.rescreen.util.SearchUtils;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

record PlayerListing(Filter filter, Sort sort, boolean opsFirst, String query) {
    enum Filter {
        ALL("All Players"), ONLINE("Online"), OFFLINE("Offline"), OPS("Operators"), BANNED("Banned"), UNBANNED("Not Banned");

        final String label;
        Filter(String label) { this.label = label; }

        boolean includes(UnifiedPlayer player) {
            return switch (this) {
                case ALL -> true;
                case ONLINE -> player.isOnline();
                case OFFLINE -> player.presence() == PlayerSnapshot.Presence.OFFLINE;
                case OPS -> player.isOp();
                case BANNED -> banned(player);
                case UNBANNED -> !banned(player);
            };
        }
    }

    enum Sort {
        ONLINE("Online First"), NAME("Name"), RECENT("Recently Seen"), BANNED("Banned First");

        final String label;
        Sort(String label) { this.label = label; }
    }

    static PlayerListing load(ConfigStore config) {
        Sort sort = Sort.RECENT;
        if (config != null) {
            String saved = config.get("players.sort", sort.name());
            for (Sort option : Sort.values()) {
                if (option.name().equals(saved)) sort = option;
            }
        }
        return new PlayerListing(Filter.ALL, sort, config != null && config.bool("players.opsFirst", false), "");
    }

    void saveSort(ConfigStore config) {
        if (config == null) return;
        config.set("players.sort", sort.name());
        config.set("players.opsFirst", Boolean.toString(opsFirst));
        config.save();
    }

    private static boolean banned(UnifiedPlayer player) {
        return player.getBan().getValue() != null;
    }

    boolean unchanged() {
        return filter == Filter.ALL && sort == Sort.ONLINE && !opsFirst && query.isEmpty();
    }

    List<UnifiedPlayer> select(List<UnifiedPlayer> snapshot) {
        if (unchanged()) return snapshot;
        var players = snapshot.stream().filter(player -> filter.includes(player) && matches(player));
        Comparator<UnifiedPlayer> order = switch (sort) {
            case ONLINE -> null;
            case NAME -> Comparator.comparing(player -> Objects.requireNonNullElse(player.getName(), ""), String.CASE_INSENSITIVE_ORDER);
            case RECENT -> Comparator.comparingLong((UnifiedPlayer player) -> player.isOnline() ? Long.MAX_VALUE : player.getLastSeenValue()).reversed();
            case BANNED -> Comparator.comparing(PlayerListing::banned).reversed();
        };
        if (opsFirst) {
            Comparator<UnifiedPlayer> ops = Comparator.comparing(UnifiedPlayer::isOp).reversed();
            order = order == null ? ops : ops.thenComparing(order);
        }
        return (order == null ? players : players.sorted(order)).toList();
    }

    private boolean matches(UnifiedPlayer player) {
        return query.isEmpty() || SearchUtils.isFuzzyMatch(Objects.requireNonNullElse(player.getName(), ""), query)
                || SearchUtils.isFuzzyMatch(player.getUuid().toString(), query);
    }
}
