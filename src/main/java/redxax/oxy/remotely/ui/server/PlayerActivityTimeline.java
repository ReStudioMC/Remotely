package redxax.oxy.remotely.ui.server;

import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TimelineWidget;
import restudio.rescreen.util.Identifier;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

final class PlayerActivityTimeline {
    record Item(String id, UUID player, String name, long time, String title, String description, String value, String details) {
        Item {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("Activity ID Is Required");
            name = name == null || name.isBlank() ? player == null ? "Unknown Player" : player.toString() : name;
            title = title == null ? "" : title;
            description = description == null ? "" : description;
            value = value == null ? "" : value;
            details = details == null ? "" : details;
        }
    }

    private record Selection(Item item, int index) {}

    private final TimelineWidget timeline = new TimelineWidget(0, 0, 400, 32);
    private final IconButton open = new IconButton.Builder().imagePath("external.png").iconSize(16).iconPadding(2).size(18, 18)
            .hint("Open Player").animateElevation(false).onClick(this::openPlayer).build();
    private final MountableButtonWidget summary = new MountableButtonWidget.Builder("No Activity In This Range").iconPadding(6).iconInset(0).headerPadding(4)
            .addWidget(open).build();
    private final PopupWidget.PopupRow timelineRow = new PopupWidget.PopupRow.Builder("", timeline).minHeight(32).build();
    private final PopupWidget.PopupRow summaryRow = new PopupWidget.PopupRow.Builder("", summary).minHeight(32).build();
    private final List<PopupWidget.PopupRow> rows = List.of(timelineRow, summaryRow);
    private List<Item> source = List.of();
    private List<Item> items = List.of();
    private Map<String, Selection> selections = Map.of();
    private Function<UUID, Identifier> icons;
    private Consumer<UUID> onOpenPlayer;
    private String selected;

    PlayerActivityTimeline() {
        summary.setHeight(32);
        summary.setClickableSurface(false);
        open.setVisible(false);
        timeline.setOnSelect(this::select);
    }

    List<PopupWidget.PopupRow> rows() { return rows; }
    String selectedId() { return selected; }
    String latestId() { return items.isEmpty() ? null : items.getLast().id(); }
    boolean followingLatest() { return selected == null || Objects.equals(selected, latestId()); }

    void setIconSource(Function<UUID, Identifier> source) {
        icons = source;
        showSelection();
    }

    void setOnOpenPlayer(Consumer<UUID> listener) {
        onOpenPlayer = listener;
        showSelection();
    }

    void setItems(List<Item> values) {
        List<Item> next = values == null ? List.of() : values;
        if (source.equals(next)) return;
        boolean follow = followingLatest();
        source = List.copyOf(next);
        items = source.stream().sorted(Comparator.comparingLong(Item::time).thenComparing(Item::id)).toList();
        Map<String, Selection> admitted = new LinkedHashMap<>();
        List<TimelineWidget.Event> events = new ArrayList<>();
        long first = items.isEmpty() ? 0 : items.getFirst().time();
        long last = items.isEmpty() ? 0 : items.getLast().time();
        double span = Math.max(1d, (double) last - first);
        for (int index = 0; index < items.size(); index++) {
            Item item = items.get(index);
            if (admitted.put(item.id(), new Selection(item, index)) != null) throw new IllegalArgumentException("Duplicate Activity ID: " + item.id());
            String label = item.title();
            events.add(new TimelineWidget.Event(item.id(), ((double) item.time() - first) / span, label,
                    label + "\n" + item.description() + "\n" + item.details()));
        }
        selections = Map.copyOf(admitted);
        if (follow || selected == null || !selections.containsKey(selected)) selected = latestId();
        timeline.setEvents(events);
        timeline.setSelectedId(selected);
        showSelection();
    }

    void resetSelection() {
        selected = null;
        if (items.isEmpty()) {
            timeline.setSelectedId(null);
            showSelection();
        } else {
            setItems(List.of());
        }
    }

    void select(String id) {
        if (id == null || !selections.containsKey(id) || Objects.equals(selected, id)) return;
        selected = id;
        timeline.setSelectedId(id);
        showSelection();
    }

    void close() { summary.setGeneratedIcon(null); }

    private void showSelection() {
        Selection current = selected == null ? null : selections.get(selected);
        Item item = current == null ? null : current.item();
        summary.setName(item == null ? "No Activity In This Range" : item.title());
        summary.setDescription(item == null ? "Change The Range Or Filters To Find Recorded Activity" : item.description());
        summary.setHint(item == null ? "" : item.title() + "\n" + item.description()
                + "\n" + item.details() + "\nRecord " + (current.index() + 1) + " Of " + items.size());
        summary.setGeneratedIcon(item == null || item.player() == null || icons == null ? null : icons.apply(item.player()));
        open.setVisible(item != null && item.player() != null && onOpenPlayer != null);
    }

    private void openPlayer() {
        Selection current = selected == null ? null : selections.get(selected);
        if (current != null && current.item().player() != null && onOpenPlayer != null) onOpenPlayer.accept(current.item().player());
    }
}
