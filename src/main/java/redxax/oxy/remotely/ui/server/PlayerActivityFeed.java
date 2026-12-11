package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.player.management.PlayerAnalytics;
import redxax.oxy.remotely.ui.widgets.management.PlayerDetails;
import restudio.rescreen.ui.widgets.TimelineWidget;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class PlayerActivityFeed {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("h:mm a").withZone(ZoneId.systemDefault());
    private static final Set<String> EMPTY_DETAILS = Set.of("Tracked Player Event", "Observed In Server Output", "Observed In Persistent Log", "No Additional Details Recorded");
    private static final Comparator<Entry> ORDER = Comparator.comparingLong(Entry::time).thenComparing(Entry::id);

    record Filter(long day, String query, String type, String activityQuery) {
        boolean searching() { return !query.isBlank() || !activityQuery.isBlank(); }
        boolean all() { return day == 0 && "All Activity".equals(type) && !searching(); }

        boolean narrows(Filter previous) {
            return day == previous.day && type.equals(previous.type)
                    && query.contains(previous.query) && activityQuery.contains(previous.activityQuery);
        }

        boolean matches(String text) {
            return text.contains(query) && text.contains(activityQuery);
        }
    }

    record Catalog(Map<String, String> labels, Map<String, Set<String>> topics, List<String> types) {}
    record Source(List<PlayerAnalytics.Session> visits, List<PlayerAnalytics.Event> events, Catalog catalog, Ordered order, boolean open) {
        Entry prior(String id) {
            int index = order.indexOf(id);
            return index < 0 ? null : order.get(index);
        }
    }

    private record Ordered(Ordered prefix, List<Entry> entries, Map<String, Integer> indices, int size, int depth) {
        Entry get(int index) {
            int offset = prefix == null ? 0 : prefix.size;
            return index < offset ? prefix.get(index) : entries.get(index - offset);
        }

        int indexOf(String id) {
            Integer index = indices.get(id);
            if (index != null) return index;
            return prefix == null ? -1 : prefix.indexOf(id);
        }

        Ordered append(List<Entry> additions) {
            if (depth < 8) return indexed(this, additions);
            List<Entry> combined = new ArrayList<>(size + additions.size());
            appendTo(combined);
            combined.addAll(additions);
            return indexed(null, combined);
        }

        private void appendTo(List<Entry> target) {
            if (prefix != null) prefix.appendTo(target);
            target.addAll(entries);
        }
    }

    record View(Source source, Filter filter, int[] positions, int size, long until) implements TimelineWidget.EventSeries {
        Entry entry(int index) { return source.order.get(positions == null ? index : positions[index]); }
        @Override public String id(int index) { return entry(index).id(); }
        @Override public String label(int index) { return entry(index).title(until); }

        @Override public int indexOf(String id) {
            int index = source.order.indexOf(id);
            return index < 0 || positions == null ? index : Arrays.binarySearch(positions, 0, size, index);
        }

        boolean sameOrder(View previous) {
            if (previous == null || size != previous.size || source != previous.source && source.order.prefix != previous.source.order) return false;
            if (positions == previous.positions) return true;
            if (positions == null || previous.positions == null) return false;
            return Arrays.equals(positions, 0, size, previous.positions, 0, size);
        }
    }

    static final class Entry {
        private final String id;
        private final long time;
        private final PlayerAnalytics.Session session;
        private final PlayerAnalytics.Event event;
        private String searchLabel;
        private String searchText;

        private Entry(String id, long time, PlayerAnalytics.Session session, PlayerAnalytics.Event event) {
            this.id = id;
            this.time = time;
            this.session = session;
            this.event = event;
        }

        String id() { return id; }
        long time() { return time; }
        UUID player() { return session == null ? event.player() : session.player(); }
        String name() { return session == null ? event.name() : session.name(); }

        String title(long until) {
            if (session != null) return "Session · " + PlayerDetails.duration(Math.max(0, end(until) - session.start()));
            String detail = event.detail();
            return detail == null || detail.isBlank() || EMPTY_DETAILS.contains(detail) ? eventTitle(event) : detail;
        }

        String description(DateTimeFormatter format) {
            String name = name();
            UUID player = player();
            if (name == null || name.isBlank()) name = player == null ? "Unknown Player" : player.toString();
            return name + " · " + (session == null ? eventTitle(event) : "Session") + " · " + format.format(Instant.ofEpochMilli(time));
        }

        String details() {
            if (session == null) return "Source · " + event.source();
            return (session.partial() ? "Observed From · " : "Started · ") + timestamp(session.start()) + "\n"
                    + (session.end() <= 0 ? "Still Online" : (session.partial() ? "Observed Until · " : "Ended · ") + timestamp(session.end()))
                    + "\nSource · " + session.source();
        }

        private long end(long until) { return session.end() <= 0 ? until : session.end(); }

        private boolean matches(Filter filter, long dayEnd, long until, Catalog catalog) {
            if (session != null) {
                if (!"All Activity".equals(filter.type()) && !"Sessions".equals(filter.type())
                        || filter.day() != 0 && (end(until) <= filter.day() || session.start() >= dayEnd)) return false;
                return !filter.searching() || filter.matches(search(null));
            }
            if ("Sessions".equals(filter.type()) || !"All Activity".equals(filter.type()) && !filter.type().equals(event.type())
                    || filter.day() != 0 && (time < filter.day() || time >= dayEnd)) return false;
            return !filter.searching() || filter.matches(search(catalog.labels().get(event.type())));
        }

        private String search(String label) {
            if (searchText != null && (label == null ? searchLabel == null : label.equals(searchLabel))) return searchText;
            if (session == null) {
                searchText = (event.name() + " " + eventTitle(event) + " " + label + " " + event.detail() + " " + event.source()).toLowerCase(Locale.ROOT);
            } else {
                String finish = session.end() <= 0 ? "Still Online" : (session.partial() ? "Observed Until " : "Left ") + HOUR.format(Instant.ofEpochMilli(session.end()));
                searchText = (session.name() + " " + session.source() + " Sessions " + (session.partial() ? "Observed On Server" : "Joined Server") + " " + finish).toLowerCase(Locale.ROOT);
            }
            searchLabel = label;
            return searchText;
        }
    }

    private PlayerActivityFeed() {}

    static Source source(PlayerAnalytics.Report report, Source previous) {
        List<PlayerAnalytics.Session> visits = report.visits();
        List<PlayerAnalytics.Event> events = report.events();
        boolean sameVisits = previous != null && visits.equals(previous.visits);
        boolean sameEvents = previous != null && events.equals(previous.events);
        if (sameVisits && sameEvents) return previous;

        List<PlayerAnalytics.Event> additions = !sameEvents && previous != null ? newEvents(events, previous.events) : List.of();
        Catalog catalog = sameEvents ? previous.catalog : catalog(additions.isEmpty() ? events : additions, additions.isEmpty() ? null : previous.catalog);
        if (sameVisits && !additions.isEmpty()) {
            List<Entry> tail = new ArrayList<>(additions.size());
            for (PlayerAnalytics.Event event : additions) tail.add(eventEntry(event, null));
            tail.sort(ORDER);
            if (previous.order.size == 0 || ORDER.compare(previous.order.get(previous.order.size - 1), tail.getFirst()) < 0) {
                return new Source(visits, events, catalog, previous.order.append(tail), previous.open);
            }
        }

        List<Entry> entries = new ArrayList<>(visits.size() + events.size());
        for (PlayerAnalytics.Session visit : visits) {
            String id = "visit-" + visit.id();
            Entry prior = previous == null ? null : previous.prior(id);
            entries.add(prior != null && visit.equals(prior.session) ? prior
                    : new Entry(id, !visit.partial() && visit.end() > 0 ? visit.end() : visit.start(), visit, null));
        }
        for (PlayerAnalytics.Event event : events) entries.add(eventEntry(event, previous));
        entries.sort(ORDER);
        boolean open = sameVisits ? previous.open : visits.stream().anyMatch(visit -> visit.end() <= 0);
        return new Source(visits, events, catalog, indexed(null, entries), open);
    }

    static View view(Source source, Filter filter, long capturedAt, View previous) {
        long until = source.open ? capturedAt : 0;
        long day = filter.day();
        boolean sameClock = previous != null && (day == 0 || (previous.until <= day) == (until <= day));
        boolean reuse = sameClock && previous.source == source;
        if (reuse && filter.equals(previous.filter)) {
            return until == previous.until ? previous : new View(source, filter, previous.positions, previous.size, until);
        }
        if (filter.all()) return new View(source, filter, null, source.order.size, until);
        long dayEnd = day == 0 ? 0 : Instant.ofEpochMilli(day).atZone(ZoneId.systemDefault()).plusDays(1).toInstant().toEpochMilli();
        if (sameClock && filter.equals(previous.filter) && source.order.prefix == previous.source.order
                && (!filter.searching() || source.catalog.labels.equals(previous.source.catalog.labels))) {
            return appendView(source, filter, previous, dayEnd, until);
        }
        View candidates = reuse && filter.narrows(previous.filter) ? previous : null;
        int limit = candidates == null ? source.order.size : candidates.size;
        int[] positions = new int[limit];
        int size = 0;
        for (int i = 0; i < limit; i++) {
            int position = candidates == null || candidates.positions == null ? i : candidates.positions[i];
            if (source.order.get(position).matches(filter, dayEnd, until, source.catalog)) positions[size++] = position;
        }
        return new View(source, filter, size <= limit / 2 ? Arrays.copyOf(positions, size) : positions, size, until);
    }

    private static View appendView(Source source, Filter filter, View previous, long dayEnd, long until) {
        int start = previous.source.order.size;
        int[] additions = new int[source.order.size - start];
        int added = 0;
        for (int position = start; position < source.order.size; position++) {
            if (source.order.get(position).matches(filter, dayEnd, until, source.catalog)) additions[added++] = position;
        }
        if (added == 0) return new View(source, filter, previous.positions, previous.size, until);
        int size = previous.size + added;
        int[] positions = Arrays.copyOf(previous.positions, size);
        System.arraycopy(additions, 0, positions, previous.size, added);
        return new View(source, filter, positions, size, until);
    }

    private static Ordered indexed(Ordered prefix, List<Entry> entries) {
        Map<String, Integer> indices = new HashMap<>();
        int offset = prefix == null ? 0 : prefix.size;
        for (int index = 0; index < entries.size(); index++) {
            String id = entries.get(index).id();
            if ((prefix != null && prefix.indexOf(id) >= 0) || indices.put(id, offset + index) != null) {
                throw new IllegalArgumentException("Duplicate Activity ID: " + id);
            }
        }
        return new Ordered(prefix, Collections.unmodifiableList(entries), Collections.unmodifiableMap(indices), offset + entries.size(), prefix == null ? 0 : prefix.depth + 1);
    }

    private static List<PlayerAnalytics.Event> newEvents(List<PlayerAnalytics.Event> current, List<PlayerAnalytics.Event> previous) {
        int added = current.size() - previous.size();
        return added > 0 && current.subList(added, current.size()).equals(previous) ? current.subList(0, added) : List.of();
    }

    private static Entry eventEntry(PlayerAnalytics.Event event, Source previous) {
        String id = "event-" + event.id();
        Entry prior = previous == null ? null : previous.prior(id);
        return prior != null && event.equals(prior.event) ? prior : new Entry(id, event.time(), null, event);
    }

    private static Catalog catalog(List<PlayerAnalytics.Event> events, Catalog previous) {
        Map<String, String> labels = new LinkedHashMap<>();
        Map<String, Set<String>> topics = new LinkedHashMap<>();
        for (PlayerAnalytics.Event event : events) {
            labels.computeIfAbsent(event.type(), ignored -> eventTitle(event));
            if (!"All Activity".equals(event.type()) && !"Sessions".equals(event.type()) && event.category() != null && !event.category().isBlank()) {
                Set<String> categories = topics.computeIfAbsent(event.type(), type -> previous == null ? new HashSet<>()
                        : new HashSet<>(previous.topics.getOrDefault(type, Set.of())));
                categories.add(event.category());
            }
        }
        topics.replaceAll((type, categories) -> Set.copyOf(categories));
        if (previous != null) {
            previous.labels.forEach(labels::putIfAbsent);
            previous.topics.forEach(topics::putIfAbsent);
            if (previous.labels.equals(labels) && previous.topics.equals(topics)) return previous;
        }
        List<String> types = labels.keySet().stream().filter(type -> !"All Activity".equals(type) && !"Sessions".equals(type)).sorted().toList();
        return new Catalog(Map.copyOf(labels), Map.copyOf(topics), types);
    }

    private static String timestamp(long value) { return value <= 0 ? "Unknown" : TIME.format(Instant.ofEpochMilli(value)); }

    private static String eventTitle(PlayerAnalytics.Event event) {
        return event.title() == null || event.title().isBlank() ? PlayerDetails.label(event.type()) : event.title();
    }
}
