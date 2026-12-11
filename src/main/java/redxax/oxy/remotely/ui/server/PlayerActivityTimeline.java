package redxax.oxy.remotely.ui.server;

import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TimelineWidget;
import restudio.rescreen.util.Identifier;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

final class PlayerActivityTimeline {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss").withZone(ZoneId.systemDefault());
    private final TimelineWidget timeline = new TimelineWidget(0, 0, 400, 32);
    private final IconButton open = new IconButton.Builder().imagePath("external.png").iconSize(16).iconPadding(2).size(18, 18)
            .hint("Open Player").animateElevation(false).onClick(this::openPlayer).build();
    private final MountableButtonWidget summary = new MountableButtonWidget.Builder("No Activity In This Range").iconPadding(6).iconInset(0).headerPadding(4)
            .addWidget(open).build();
    private final PopupWidget.PopupRow timelineRow = new PopupWidget.PopupRow.Builder("", timeline).minHeight(32).build();
    private final PopupWidget.PopupRow summaryRow = new PopupWidget.PopupRow.Builder("", summary).minHeight(32).build();
    private final List<PopupWidget.PopupRow> rows = List.of(timelineRow, summaryRow);
    private PlayerActivityFeed.View view;
    private Function<UUID, Identifier> icons;
    private Consumer<UUID> onOpenPlayer;

    PlayerActivityTimeline() {
        summary.setHeight(32);
        summary.setClickableSurface(false);
        open.setVisible(false);
        timeline.setOnSelect(ignored -> showSelection());
    }

    List<PopupWidget.PopupRow> rows() { return rows; }
    String selectedId() { return timeline.getSelectedId(); }
    String latestId() { return view == null || view.size() == 0 ? null : view.id(view.size() - 1); }
    boolean followingLatest() { return timeline.getSelectedId() == null || Objects.equals(timeline.getSelectedId(), latestId()); }
    boolean contains(String id) { return view != null && view.indexOf(id) >= 0; }
    TimelineWidget.EventSeries eventSeries() { return timeline.eventSeries(); }

    void setIconSource(Function<UUID, Identifier> source) {
        icons = source;
        showSelection();
    }

    void setOnOpenPlayer(Consumer<UUID> listener) {
        onOpenPlayer = listener;
        showSelection();
    }

    void setView(PlayerActivityFeed.View next, TimelineWidget.EventUpdate update, String selection) {
        boolean follow = followingLatest();
        view = next;
        timeline.applyEvents(update);
        if (selection != null && contains(selection)) timeline.setSelectedId(selection);
        else if (follow || timeline.getSelectedId() == null) timeline.setSelectedId(latestId());
        showSelection();
    }

    void resetSelection() {
        view = null;
        timeline.setEvents(List.of());
        timeline.setSelectedId(null);
        showSelection();
    }

    void select(String id) {
        if (id == null || Objects.equals(timeline.getSelectedId(), id) || !contains(id)) return;
        timeline.setSelectedId(id);
        showSelection();
    }

    void close() { summary.setGeneratedIcon(null); }

    private int selectedIndex() {
        String id = timeline.getSelectedId();
        return view == null || id == null ? -1 : view.indexOf(id);
    }

    private void showSelection() {
        int index = selectedIndex();
        PlayerActivityFeed.Entry entry = index < 0 ? null : view.entry(index);
        String title = entry == null ? "No Activity In This Range" : entry.title(view.until());
        String description = entry == null ? "Change The Range Or Filters To Find Recorded Activity" : entry.description(DATE);
        UUID player = entry == null ? null : entry.player();
        summary.setName(title);
        summary.setDescription(description);
        summary.setHint(entry == null ? "" : title + "\n" + description + "\n" + entry.details() + "\nRecord " + (index + 1) + " Of " + view.size());
        summary.setGeneratedIcon(player == null || icons == null ? null : icons.apply(player));
        open.setVisible(player != null && onOpenPlayer != null);
    }

    private void openPlayer() {
        int index = selectedIndex();
        if (index < 0 || onOpenPlayer == null) return;
        UUID player = view.entry(index).player();
        if (player != null) onOpenPlayer.accept(player);
    }
}
