package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.ui.widgets.management.PlayerDetails;
import restudio.rebase.minecraft.player.PlayerStatistic;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;

final class PlayerSavedStatistics {
    private static final Set<String> CATEGORIES = Set.of("minecraft:custom", "minecraft:mined", "minecraft:crafted", "minecraft:used", "minecraft:broken",
            "minecraft:picked_up", "minecraft:dropped", "minecraft:killed", "minecraft:killed_by");
    private static final Set<String> BREAKDOWNS = Set.of("minecraft:mined", "minecraft:crafted", "minecraft:killed", "minecraft:used");
    private static final Comparator<Stat> HIGHEST = Comparator.comparingLong(Stat::value).reversed().thenComparing(Stat::key);
    private static final Comparator<Stat> DISPLAY = Comparator.comparingLong(Stat::value).thenComparing(Stat::key);

    record Input(UUID player, List<PlayerStatistic> values, Map<String, Object> document) {
        boolean matches(Input other) { return other != null && player.equals(other.player) && values == other.values && document == other.document; }
    }

    record Request(Input input, String query, boolean details) {
        boolean matches(Request other) { return other != null && input.matches(other.input) && query.equals(other.query) && details == other.details; }
    }

    record Stat(String key, String category, String id, long value) {}
    record Detail(Stat stat, String name, String searchable) {}
    record Totals(long played, long distance, long mined, long mobs, long kills, long deaths) {}

    static final class Data {
        final Input input;
        final List<Stat> entries;
        final Totals totals;
        final boolean available;
        private List<Detail> named;
        private List<Detail> sorted;

        Data(Input input, List<Stat> entries, Totals totals, boolean available) {
            this.input = input;
            this.entries = entries;
            this.totals = totals;
            this.available = available;
        }

        List<Detail> names() {
            if (named == null) named = entries.stream().map(stat -> {
                String name = statName(stat);
                return new Detail(stat, name, (name + " " + stat.key()).toLowerCase(Locale.ROOT));
            }).toList();
            return named;
        }

        List<Detail> details() {
            if (sorted == null) sorted = names().stream().sorted(Comparator.comparing(Detail::name)).toList();
            return sorted;
        }
    }

    record View(Data data, String query, Map<String, List<Stat>> breakdowns, List<Detail> details) {
        boolean matches(Request request) {
            return data.input.matches(request.input()) && query.equals(request.query()) && (!request.details() || details != null || !data.available);
        }
    }

    private PlayerSavedStatistics() {}

    static View project(Request request, Data previous, View previousView) {
        Input input = request.input();
        Data source = previous != null && input.matches(previous.input) ? previous : admit(input);
        if (!source.available) return new View(source, request.query(), Map.of(), List.of());
        boolean sameFilter = previousView != null && previousView.data == source && previousView.query.equals(request.query());
        Map<String, List<Stat>> breakdowns = sameFilter ? previousView.breakdowns : breakdowns(source, request.query());
        List<Detail> details = sameFilter ? previousView.details : null;
        if (request.details() && details == null) {
            details = source.details();
            if (!request.query().isBlank()) details = details.stream().filter(value -> value.searchable().contains(request.query())).toList();
        }
        return new View(source, request.query(), breakdowns, details);
    }

    private static Data admit(Input input) {
        Map<String, Stat> accepted = new LinkedHashMap<>();
        for (PlayerStatistic value : input.values()) {
            if (value == null || value.key() == null || value.value() < 0) continue;
            String key = statisticKey(value.key());
            if (key == null) continue;
            int separator = key.indexOf('.');
            accepted.put(key, new Stat(key, key.substring(0, separator), key.substring(separator + 1), value.value()));
        }
        if (accepted.containsKey("minecraft:custom.minecraft:play_time")) accepted.remove("minecraft:custom.minecraft:play_one_minute");
        long mined = 0;
        long distance = 0;
        for (Stat value : accepted.values()) {
            if (value.category().equals("minecraft:mined")) mined = add(mined, value.value());
            if (value.category().equals("minecraft:custom") && value.id().endsWith("_one_cm")) distance = add(distance, value.value());
        }
        long played = custom(accepted, "play_time");
        if (!accepted.containsKey("minecraft:custom.minecraft:play_time")) played = custom(accepted, "play_one_minute");
        Totals totals = new Totals(played, distance, mined, custom(accepted, "mob_kills"), custom(accepted, "player_kills"), custom(accepted, "deaths"));
        Map<String, Object> document = input.document();
        boolean available = !accepted.isEmpty() || document != null
                && (document.get("stats") instanceof Map<?, ?> || document.keySet().stream().anyMatch(key -> key.startsWith("minecraft:")));
        return new Data(input, List.copyOf(accepted.values()), totals, available);
    }

    private static long custom(Map<String, Stat> stats, String id) {
        Stat value = stats.get("minecraft:custom.minecraft:" + id);
        return value == null ? 0 : value.value();
    }

    private static long add(long first, long second) {
        return second > Long.MAX_VALUE - first ? Long.MAX_VALUE : first + second;
    }

    private static Map<String, List<Stat>> breakdowns(Data source, String query) {
        Map<String, PriorityQueue<Stat>> top = new LinkedHashMap<>();
        if (query.isBlank()) source.entries.forEach(stat -> admitBreakdown(top, stat));
        else source.names().stream().filter(detail -> detail.searchable().contains(query)).forEach(detail -> admitBreakdown(top, detail.stat()));
        Map<String, List<Stat>> result = new LinkedHashMap<>();
        top.forEach((key, items) -> result.put(key, items.stream().sorted(DISPLAY).toList()));
        return Map.copyOf(result);
    }

    private static void admitBreakdown(Map<String, PriorityQueue<Stat>> top, Stat stat) {
        if (stat.value() <= 0 || !BREAKDOWNS.contains(stat.category())) return;
        PriorityQueue<Stat> items = top.computeIfAbsent(stat.category(), ignored -> new PriorityQueue<>(12, HIGHEST.reversed()));
        if (items.size() < 12) items.add(stat);
        else if (HIGHEST.compare(stat, items.element()) < 0) {
            items.remove();
            items.add(stat);
        }
    }

    private static String statisticKey(String raw) {
        String key = raw.startsWith("stats.") ? raw.substring(6) : raw;
        int separator = key.indexOf('.');
        if (separator < 0 || separator == key.length() - 1) return null;
        String category = key.substring(0, separator);
        if (!CATEGORIES.contains(category)) return null;
        return key.substring(separator + 1).contains(":") ? key : null;
    }

    private static String statName(Stat stat) {
        if (!stat.category().equals("minecraft:custom")) {
            String category = switch (stat.category()) {
                case "minecraft:mined" -> "Blocks Mined";
                case "minecraft:crafted" -> "Items Crafted";
                case "minecraft:used" -> "Items Used";
                case "minecraft:broken" -> "Items Broken";
                case "minecraft:picked_up" -> "Items Collected";
                case "minecraft:dropped" -> "Items Dropped";
                case "minecraft:killed" -> "Mobs Killed";
                case "minecraft:killed_by" -> "Killed By";
                default -> PlayerDetails.label(stat.category());
            };
            return category + " · " + PlayerDetails.label(stat.id());
        }
        return switch (stat.id()) {
            case "minecraft:play_time", "minecraft:play_one_minute" -> "Time Played";
            case "minecraft:total_world_time" -> "World Time Played";
            case "minecraft:time_since_death" -> "Time Since Death";
            case "minecraft:time_since_rest" -> "Time Since Rest";
            case "minecraft:sneak_time" -> "Time Sneaking";
            case "minecraft:walk_one_cm" -> "Walking Distance";
            case "minecraft:sprint_one_cm" -> "Sprinting Distance";
            case "minecraft:crouch_one_cm" -> "Sneaking Distance";
            case "minecraft:fly_one_cm" -> "Flight Distance";
            case "minecraft:aviate_one_cm" -> "Elytra Distance";
            case "minecraft:swim_one_cm" -> "Swimming Distance";
            case "minecraft:fall_one_cm" -> "Fall Distance";
            case "minecraft:climb_one_cm" -> "Climbing Distance";
            case "minecraft:walk_on_water_one_cm" -> "Walking On Water Distance";
            case "minecraft:walk_under_water_one_cm" -> "Walking Underwater Distance";
            case "minecraft:boat_one_cm" -> "Boat Distance";
            case "minecraft:minecart_one_cm" -> "Minecart Distance";
            case "minecraft:horse_one_cm" -> "Horse Distance";
            case "minecraft:pig_one_cm" -> "Pig Distance";
            case "minecraft:strider_one_cm" -> "Strider Distance";
            default -> PlayerDetails.label(stat.id());
        };
    }

}
