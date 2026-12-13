package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.PopupWidget.TitleActionRole;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.PlayerRecording;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class PlayerRecordingPanel {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.ENGLISH).withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ENGLISH).withZone(ZoneId.systemDefault());
    private final UUID player;
    private final PlayerReplay.Listener listener;
    private final Runnable exit;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private ReSyncFlowClient client;
    private PlayerReplay replay;
    private PlayerReplayControls controls;
    private PopupWidget library, confirmation;
    private MountableButtonWidget status;
    private PopupRow statusRow, pager, filters;
    private DropDownWidget<Integer> range;
    private DropDownWidget<String> order;
    private SquareButtonWidget previousPage, nextPage;
    private boolean browsing, online, stopAction;
    private int shownPage = -1;
    private String failure = "";
    private List<PopupRow> visible = List.of();

    PlayerRecordingPanel(UUID player, PlayerReplay.Listener listener, Runnable exit) {
        this.player = player;
        this.listener = listener;
        this.exit = exit;
    }

    boolean available(ReSyncFlowClient source) {
        return source != null && FlowJson.integer(source.getPlayerControlCapabilities(), "playerRecordingVersion", 0) == PlayerRecording.VERSION;
    }

    boolean library() { return browsing; }
    boolean watching() { return replay != null && replay.current() != null; }
    boolean recording() { return replay != null && replay.active() != null; }
    PlayerReplay replay() { return replay; }
    PlayerReplayControls controls() { return controls; }

    void open(ReSyncFlowClient source, Screen owner, String name, boolean online) {
        if (owner == null || !available(source) || browsing || watching()) return;
        if (client != source) {
            close();
            client = source;
            replay = new PlayerReplay(player, client, listener);
        }
        if (controls == null) controls = new PlayerReplayControls(() -> replay, this::back);
        this.online = online;
        browsing = true;
        failure = "";
        status = new MountableButtonWidget.Builder("Loading Recordings").iconPath("history.png").build();
        statusRow = row("status", status);
        range = new DropDownWidget.Builder<>(List.of(0, 1, 7, 30, 90)).size(136, 18)
                .displayFunction(days -> days == 0 ? "All Time" : days == 1 ? "Today" : "Last " + days + " Days")
                .onSelectionChanged(days -> filter()).build();
        order = new DropDownWidget.Builder<>(List.of("Newest", "Oldest", "Longest", "Largest")).size(136, 18)
                .displayFunction(label -> label + " First").onSelectionChanged(value -> filter()).build();
        filters = new PopupRow.Builder("", range, order).id("filters").minHeight(18).build();
        previousPage = action("goback.png", "Previous Page", () -> page(-1));
        nextPage = action("goforward.png", "Next Page", () -> page(1));
        pager = new PopupRow.Builder("Page 1", previousPage, nextPage).id("pages").contentWidth().build();
        library = new PopupWidget.Builder("Recordings · " + name).width(398).setMinSize(320, 100).setResizable(true)
                .setAntiOutOfBound(true).setExpandWithDropdowns(true).padding(5).rowGap(3)
                .addRow(statusRow).onClose(this::dismiss).build().setOwnerScreen(owner);
        if (replay.busy()) populate();
        else filter();
        library.show();
    }

    void online(boolean value) {
        if (online == value) return;
        online = value;
        if (!browsing || confirmation != null) return;
        if (!replay.busy() && !watching()) {
            failure = "";
            replay.list(0);
        } else populate();
    }

    void changed() {
        if (browsing) populate();
        FrameSchedule.request();
    }

    void error(String message) {
        if (!browsing) {
            new Notification.Builder().message("Recording Unavailable").description(message).type(Notification.Type.ERROR).build();
            return;
        }
        failure = message;
        library.scrollController().snap(0);
    }

    void advance(ReSyncFlowClient source) {
        if (replay == null) return;
        if (source != client || !available(source)) {
            boolean showing = browsing || watching();
            close();
            if (showing) exit.run();
        } else if (watching() && !browsing) {
            replay.advance();
            if (!replay.paused() && !replay.loading()) FrameSchedule.animate();
        } else if (recording()) replay.refreshActive();
    }

    void playing() {
        if (!browsing) return;
        browsing = false;
        unmount(library);
    }

    void back() {
        if (!watching() || browsing) return;
        controls.reset();
        browsing = true;
        replay.leave();
        exit.run();
        if (!browsing) return;
        library.show();
        populate();
    }

    private void dismiss() {
        hide();
        exit.run();
    }

    void hide() {
        if (library == null) return;
        controls.reset();
        browsing = false;
        unmount(confirmation);
        unmount(library);
        confirmation = library = null;
        entries.clear();
        visible = List.of();
        status = null;
        statusRow = pager = filters = null;
        range = null;
        order = null;
        previousPage = nextPage = null;
        shownPage = -1;
        replay.leave();
    }

    private static void unmount(PopupWidget popup) {
        if (popup != null && popup.isManagedByOverlay()) ScreenManager.getInstance().getPopupOverlay().hidePopup(popup);
    }

    void close() {
        hide();
        if (replay != null) replay.close();
        controls = null;
        client = null;
        replay = null;
    }

    private boolean ready() {
        return browsing && confirmation == null && !replay.busy() && !watching();
    }

    private void toggleRecording() {
        if (!ready()) return;
        failure = "";
        if (recording()) replay.stop();
        else if (online) replay.start();
    }

    private void filter() {
        if (!ready()) return;
        failure = "";
        library.scrollController().snap(0);
        int days = range.getSelectedItem();
        long since = days == 0 ? 0 : LocalDate.now().minusDays(days - 1L).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        replay.filter(since, order.getSelectedItem().toLowerCase(Locale.ROOT));
    }

    private void refresh() {
        if (!ready()) return;
        failure = "";
        replay.list(replay.page());
    }

    private void page(int direction) {
        if (!ready() || direction > 0 && !replay.more() || direction < 0 && replay.page() == 0) return;
        failure = "";
        replay.list(replay.page() + direction);
    }

    private void populate() {
        boolean idle = ready();
        if (shownPage < 0 || stopAction != recording()) {
            stopAction = recording();
            library.clearTitleActions().addTitleAction("Refresh", this::refresh, "Refresh Recordings", TitleActionRole.SECONDARY);
            if (stopAction) library.addTitleAction("Stop Recording", this::toggleRecording, "Save The Current Recording", TitleActionRole.DESTRUCTIVE);
            else library.addTitleAction("Record", this::toggleRecording, "Record Until Stopped Or The Player Leaves", TitleActionRole.PRIMARY);
        }
        var actions = library.getTitleActions();
        actions.getFirst().setActive(idle);
        actions.getLast().setActive(idle && (stopAction || online));
        if (!stopAction) actions.getLast().setHint(online ? "Record Until Stopped Or The Player Leaves" : "Recording Requires An Online Player");
        if (shownPage != replay.page()) {
            shownPage = replay.page();
            library.scrollController().snap(0);
        }
        List<PopupRow> rows = new ArrayList<>();
        String activity = watching() ? "Loading Replay" : switch (replay.pending()) {
            case "open" -> "Opening Replay";
            case "delete" -> "Deleting";
            case "start" -> "Starting";
            case "stop" -> "Saving";
            case "list" -> "Loading";
            default -> "";
        };
        library.setTitleBadge(replay.recordings().isEmpty() ? "" : activity);
        boolean loading = "list".equals(replay.pending());
        if (replay.total() >= 0) {
            range.setActive(idle);
            order.setActive(idle);
            rows.add(filters);
            String count = replay.total() + (replay.total() == 1 ? " Recording" : " Recordings");
            filters.setLabel(count + " · " + PlayerReplayControls.duration(replay.totalTicks()) + " · " + PlayerReplay.Recording.size(replay.totalBytes()));
        }
        if (loading && !entries.isEmpty()) {
            previousPage.setActive(false);
            nextPage.setActive(false);
            entries.values().forEach(entry -> entry.setActive(false));
            return;
        }
        if (!failure.isEmpty() || replay.recordings().isEmpty() || loading) {
            if (!failure.isEmpty()) {
                status.setName("Recording Unavailable");
                status.setDescription(failure);
                status.setHint(failure);
                status.setIcon(Identifier.icon("history.png"));
                status.setAccent(ThemeManager.getAccent("danger"));
            } else {
                boolean filtered = range.getSelectedItem() != 0;
                status.setName(activity.isEmpty() ? "No Recordings" : loading ? "Loading Recordings" : activity + " Recording");
                status.setDescription(!activity.isEmpty() ? "" : filtered ? "Try A Wider Date Range"
                        : online ? "Choose Record To Start A Session" : "No Saved Sessions For This Player");
                status.setHint("");
                status.setIcon(Identifier.icon(activity.isEmpty() ? "video.png" : "loading.png"));
                status.setAccent(ThemeManager.getDefaultAccent());
            }
            rows.add(statusRow);
        }
        if (!loading && (shownPage > 0 || replay.more())) {
            pager.setLabel("Page " + (shownPage + 1) + (replay.total() < 0 ? "" : " Of " + Math.max(1, (replay.total() + 31) / 32)));
            previousPage.setActive(idle && shownPage > 0);
            nextPage.setActive(idle && replay.more());
            rows.add(pager);
        }
        boolean byDay = "Newest".equals(order.getSelectedItem()) || "Oldest".equals(order.getSelectedItem());
        String lastDay = "";
        Map<String, Entry> retained = new LinkedHashMap<>();
        List<PlayerReplay.Recording> results = loading || !failure.isEmpty() ? List.of() : replay.recordings();
        for (PlayerReplay.Recording item : results) {
            Entry entry = entries.get(item.id());
            if (entry != null && item.active() && entry.recording.active() && !item.equals(entry.recording)) {
                entry.recording = item;
                entry.card.setDescription(item.details());
                entry.card.setHint(entry.date + "\n" + item.details());
            } else if (entry == null || !item.equals(entry.recording)) entry = new Entry(item);
            entry.row.setLabel(byDay && !lastDay.equals(entry.day) ? entry.day : "");
            entry.card.setName(byDay ? entry.time : entry.date);
            lastDay = entry.day;
            entry.setActive(idle);
            retained.put(item.id(), entry);
            rows.add(entry.row);
        }
        entries.clear();
        entries.putAll(retained);
        if (!visible.equals(rows)) {
            visible = rows;
            library.setRows(rows);
            library.fitContentHeight(322);
        }
    }

    private static PopupRow row(String id, MountableButtonWidget card) {
        return new PopupRow.Builder("", card).id(id).minHeight(30).build();
    }

    private static SquareButtonWidget action(String icon, String hint, Runnable run) {
        return new SquareButtonWidget.Builder().identifier(Identifier.icon(icon)).size(18, 18).hint(hint).onClick(run).build();
    }

    private final class Entry {
        private PlayerReplay.Recording recording;
        private final String date, day, time;
        private final MountableButtonWidget card;
        private final SquareButtonWidget play, remove;
        private final PopupRow row;

        Entry(PlayerReplay.Recording recording) {
            this.recording = recording;
            Instant start = Instant.ofEpochMilli(recording.startedAt());
            day = DAY.format(start);
            time = TIME.format(start);
            date = day + " · " + time;
            MountableButtonWidget.Builder builder = new MountableButtonWidget.Builder(date).iconPath("video.png");
            if (recording.active()) {
                play = remove = null;
                builder.description(recording.details());
            } else {
                play = action("start.png", "Play Recording", this::open);
                play.setAccent(ThemeManager.getAccent("nice"));
                remove = action("delete.png", "Delete Recording", this::confirm);
                remove.setAccent(ThemeManager.getAccent("danger"));
                builder.description(recording.details()).onClick(this::open).addButton(play).addButton(remove);
            }
            card = builder.build();
            card.setHint(date + "\n" + recording.details());
            if (recording.active()) card.setAccent(ThemeManager.getAccent("danger"));
            row = row(recording.id(), card);
        }

        void setActive(boolean enabled) {
            card.setActive(enabled);
            if (play == null) return;
            play.setActive(enabled);
            remove.setActive(enabled);
        }

        private boolean current() {
            return ready() && entries.get(recording.id()) == this && !recording.active();
        }

        private void open() {
            if (!current()) return;
            failure = "";
            replay.open(recording.id());
        }

        private void confirm() {
            if (!current()) return;
            unmount(library);
            confirmation = new PopupWidget.Builder("Delete Recording").width(336).setResizable(false)
                    .addRow("", new MountableButtonWidget.Builder(date).iconPath("video.png")
                            .description(recording.name() + " · " + PlayerReplayControls.duration(recording.durationTicks()) + " · Cannot Be Undone").build())
                    .addTitleAction("Cancel", () -> finish(false), TitleActionRole.SECONDARY)
                    .addTitleAction("Delete", () -> finish(true), TitleActionRole.DESTRUCTIVE)
                    .onClose(() -> finish(false)).build().setOwnerScreen(library.getOwnerScreen());
            confirmation.show();
        }

        private void finish(boolean delete) {
            if (confirmation == null) return;
            unmount(confirmation);
            confirmation = null;
            library.show();
            if (delete && current()) {
                failure = "";
                replay.delete(recording.id());
            } else populate();
        }
    }
}
