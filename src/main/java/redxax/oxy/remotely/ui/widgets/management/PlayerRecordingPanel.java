package redxax.oxy.remotely.ui.widgets.management;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.flow.data.FlowJson;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.PanelContent;
import restudio.rescreen.ui.rescreen.PanelSection;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.PopupWidget.TitleActionRole;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.PlayerRecording;
import restudio.resync.protocol.ReplayBundle;
import restudio.resync.protocol.Retrace.Action;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public final class PlayerRecordingPanel implements AutoCloseable {
    private static final ZoneId ZONE = ZoneId.systemDefault();
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEE, MMM d, uuuu", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH).withZone(ZONE);
    private static final long REFRESH_NANOS = PlayerRecording.PAGE_TICKS * PlayerReplay.TICK;

    private record Scope(ReSyncFlowClient client, int generation, UUID player, boolean serverList) {
        boolean canList() { return client != null && (player != null || serverList); }
    }

    private record Retention(boolean pinned, long protectedUntil, boolean automatic, long expires, String incident, String state) {
        boolean removable() { return !pinned && protectedUntil <= System.currentTimeMillis(); }
    }

    private final ReScreen owner;
    private final Container container;
    private final PlayerManagerController controller;
    private final Function<UUID, Identifier> face;
    private final MountableButtonWidget toolbar, notice;
    private final IconButton record;
    private final SquareButtonWidget menu, previous, next;
    private final Map<String, Row> rows = new LinkedHashMap<>();
    private final Map<LocalDate, PanelSection> sections = new LinkedHashMap<>();
    private ReSyncFlowClient source;
    private AutoCloseable capabilities;
    private Scope scope;
    private UUID selectedPlayer;
    private boolean active, online, managing, playback, export, pin, restore, fileAccess, loaded, more, coverageGaps;
    private int page, total, days;
    private long refreshAt;
    private String order = "Newest";
    private String search = "", protection = "All";
    private long revision;
    private boolean push;
    private String failure = "";
    private String activity = "";
    private Async<?> pending;
    private PopupWidget dialog;
    private ReplayBundle.Reader restoring;
    private List<PlayerReplay.Recording> recordings = List.of();
    private Map<String, Retention> retention = Map.of();
    private PlayerReplay.Recording activeRecording;

    public PlayerRecordingPanel(ReScreen owner, Container container, PlayerManagerController controller, Function<UUID, Identifier> face) {
        this.owner = owner;
        this.container = container;
        this.controller = controller;
        this.face = face;
        record = new IconButton.Builder().imagePath("video.png").label("Start Recording").size(84, 18).autoWidthOnTextChange(true)
            .onClick(this::toggleRecording).build();
        previous = action("goback.png", "Previous Page", () -> load(page - 1));
        next = action("goforward.png", "Next Page", () -> load(page + 1));
        menu = action("ContextMenu.png", "Recording Options", this::options);
        toolbar = row(new MountableButtonWidget.Builder("Recordings").description("Selected Player").iconPath("video.png").addWidget(record)
            .addButton(previous).addButton(next).addButton(menu));
        notice = row(new MountableButtonWidget.Builder("Recordings").description("Loading Recordings"));
    }

    public boolean available(boolean presented) {
        ReSyncFlowClient next = presented ? controller.playerRecordingClient() : null;
        if (next != source) {
            releaseCapabilities();
            source = next;
            if (next != null) capabilities = next.watchServerSettings();
        }
        return supported(source);
    }

    private static boolean supported(ReSyncFlowClient source) {
        return source != null && FlowJson.integer(source.getPlayerControlCapabilities(), "playerRecordingVersion", 0) == PlayerRecording.VERSION;
    }

    public void update(UUID player, boolean playerOnline, boolean show) {
        if (!show) {
            if (active) stopWork();
            active = false;
            return;
        }
        JsonObject caps = source == null ? null : source.getPlayerControlCapabilities();
        push = FlowJson.integer(caps, "recordingCatalogVersion", 0) == 1;
        boolean listed = FlowJson.integer(caps, "playerRecordingVersion", 0) == PlayerRecording.VERSION;
        boolean files = ReplayFiles.canOpen();
        boolean canManage = listed && FlowJson.bool(caps, "playerRecordingManage",
                !caps.has("playerRecordingPlayback") || source.retraceActions().contains(Action.PIN));
        boolean canPlay = listed && FlowJson.bool(caps, "playerRecordingPlayback", true);
        boolean canExport = canPlay && source.retraceActions().contains(Action.EXPORT);
        boolean canPin = listed && source.retraceActions().contains(Action.PIN);
        boolean canRestore = listed && files && source.retraceActions().contains(Action.RESTORE);
        Scope selection = new Scope(listed ? source : null, source == null ? -1 : source.collaborationGeneration(),
            player, listed && FlowJson.integer(caps, "playerRecordingServerListVersion", 0) == 1);
        boolean selectionChanged = !Objects.equals(scope, selection);
        boolean entered = !active;
        boolean permissionsChanged = canManage != managing || canPlay != playback || canExport != export || canPin != pin || canRestore != restore || files != fileAccess;
        boolean refreshOnline = playerOnline != online;
        if (selectionChanged || active && permissionsChanged) stopWork();
        if (selectionChanged) {
            scope = selection;
            if (!Objects.equals(selectedPlayer, player)) {
                selectedPlayer = player;
                days = 0;
                order = "Newest";
                search = "";
                protection = "All";
                sections.clear();
            }
            revision = 0;
            page = total = 0;
            loaded = more = coverageGaps = false;
            activeRecording = null;
            recordings = List.of();
            retention = Map.of();
            rows.clear();
            failure = "";
            container.resetScroll();
        }
        active = true;
        fileAccess = files;
        managing = canManage;
        playback = canPlay;
        export = canExport;
        pin = canPin;
        restore = canRestore;
        online = playerOnline;
        if (permissionsChanged) rows.clear();
        if (selection.canList() && pending == null && (selectionChanged || entered || permissionsChanged || refreshOnline)) load(page);
        else if (pending == null && due()) {
            if (!selection.serverList() && page > 0 && activeRecording != null) refreshLegacyActive();
            else load(page);
        }
        else if (selectionChanged || entered || permissionsChanged || refreshOnline) render();
    }

    private boolean due() {
        return loaded && failure.isEmpty() && (push ? scope.canList() && source.recordingRevision(scope.player()) > revision : refreshAt != 0 && System.nanoTime() >= refreshAt)
            && dialog == null && owner.getContextMenu() == null;
    }

    public void refresh() {
        if (scope != null && scope.canList()) load(page);
    }

    private void load(int requestedPage) {
        if (!ready() || !scope.canList() || requestedPage < 0 || requestedPage > page && !more) return;
        Scope ticket = scope;
        JsonObject request = PlayerReplay.request(ticket.player() == null ? "server_list" : "list", ticket.player(), null);
        request.addProperty("page", requestedPage);
        if (push) {
            request.addProperty("recordingCatalogVersion", 1);
            request.addProperty("recordingSearch", search);
            request.addProperty("recordingFilter", protection);
        }
        request.addProperty("since", days == 0 ? 0 : LocalDate.now(ZONE).minusDays(days - 1L).atStartOfDay(ZONE).toInstant().toEpochMilli());
        request.addProperty("order", order.toLowerCase(Locale.ROOT));
        boolean background = requestedPage == page && due();
        run(PlayerReplay.send(ticket.client(), request), background ? "" : "Loading Recordings", reply -> {
            List<PlayerReplay.Recording> items = new ArrayList<>();
            Map<String, Retention> policies = new LinkedHashMap<>();
            JsonObject states = FlowJson.object(reply, "retention");
            for (JsonElement element : FlowJson.array(reply, "recordings")) {
                var item = PlayerReplay.metadata(element.getAsJsonObject(), ticket.player());
                items.add(item);
                JsonObject state = FlowJson.object(states, item.id());
                if (state != null) policies.put(item.id(), new Retention(FlowJson.bool(state, "pinned", false), FlowJson.longValue(state, "protectedUntil", 0),
                    FlowJson.bool(state, "automatic", false), FlowJson.longValue(state, "expires", 0), FlowJson.string(state, "incident", ""),
                    FlowJson.string(state, "state", "")));
            }
            int nextPage = FlowJson.integer(reply, "page", requestedPage);
            if (page != nextPage) container.resetScroll();
            page = nextPage;
            recordings = List.copyOf(items);
            retention = Map.copyOf(policies);
            total = FlowJson.integer(reply, "total", items.size());
            more = FlowJson.bool(reply, "more", false);
            coverageGaps = FlowJson.bool(reply, "coverageGaps", false);
            revision = FlowJson.longValue(reply, "catalogRevision", 0);
            loaded = true;
            if (ticket.player() != null && ticket.serverList()) {
                JsonObject current = FlowJson.object(reply, "activeRecording");
                activeRecording = current == null ? null : PlayerReplay.metadata(current, ticket.player());
            } else if (ticket.player() != null && page == 0) activeRecording = items.stream().filter(PlayerReplay.Recording::active).findFirst().orElse(null);
            scheduleRefresh();
        });
    }

    private void refreshLegacyActive() {
        JsonObject request = PlayerReplay.request("status", activeRecording.player(), activeRecording.id());
        run(PlayerReplay.send(scope.client(), request), "", reply -> {
            PlayerReplay.Recording current = PlayerReplay.metadata(FlowJson.object(reply, "recording"), scope.player());
            activeRecording = current.active() ? current : null;
            scheduleRefresh();
        });
    }

    private void scheduleRefresh() {
        refreshAt = !push && (activeRecording != null || recordings.stream().anyMatch(PlayerReplay.Recording::active)) ? System.nanoTime() + REFRESH_NANOS : 0;
    }

    private void toggleRecording() {
        if (!ready() || !managing || scope.player() == null) return;
        if (activeRecording != null) stop(activeRecording);
        else if (online) mutate("start", scope.player(), null, "Starting Recording", 0);
    }

    private void stop(PlayerReplay.Recording item) {
        mutate("stop", item.player(), item.id(), "Saving Recording", scope.player() == null ? page : 0);
    }

    private void mutate(String action, UUID player, String id, String label, int targetPage) {
        if (!ready() || !managing) return;
        JsonObject request = PlayerReplay.request(action, player, id);
        run(PlayerReplay.send(scope.client(), request), label, reply -> load(targetPage));
    }

    private void open(PlayerReplay.Recording item) {
        if (!ready() || !playback || !admitted() || item.pages() == 0 || item.active() && !push) return;
        var target = new ReplayScreen.Saved(item.player(), UUID.fromString(item.id()), item.name());
        ScreenManager.getInstance().navigate(owner, new ReplayScreen(owner, scope.client(), target));
    }

    private void options() {
        if (!ready()) return;
        ContextMenuWidget.Builder choices = new ContextMenuWidget.Builder(owner);
        if (scope.canList()) choices.addIconItem("Filter And Sort", "search.png", this::filters, "Choose A Date Range And Sort Order");
        if (CaptureSettingsEditor.available(source)) choices.addIconItem("ReSync Settings", "settings.png",
            () -> CaptureSettingsEditor.open(owner, source, scope.player()), "Edit Recording Policy And Check Clip Status");
        if (scope.canList()) choices.addIconItem("Refresh Recordings", "reload.png", this::refresh, "Request The Latest Page");
        if (fileAccess) choices.addIconItem("Play From File", "folder.png", () -> select(false), "Play A Recording Saved On This Device");
        if (restore) choices.addIconItem("Restore From File", "backup.png", () -> select(true), "Copy A Saved Recording To This Server");
        showMenu(choices);
    }

    private void filters() {
        if (!ready() || !scope.canList()) return;
        var range = new DropDownWidget.Builder<>(List.of(0, 1, 7, 30, 90)).size(136, 18)
            .displayFunction(value -> value == 0 ? "All Time" : value == 1 ? "Today" : "Last " + value + " Days").build();
        var sort = new DropDownWidget.Builder<>(List.of("Newest", "Oldest", "Longest", "Largest")).size(136, 18)
            .displayFunction(value -> value + " First").build();
        range.setSelectedItem(days);
        sort.setSelectedItem(order);
        var form = new PopupWidget.Builder("Filter Recordings").width(340).setExpandWithDropdowns(true)
            .addRow("Date Range", range).addRow("Sort Order", sort);
        String[] filters = {search, protection};
        if (push) form.addTextField("Player Or Incident", search, value -> filters[0] = value)
            .addDropdown("Recording Type", List.of("All", "Protected", "Expiring", "Automatic", "Manual", "Incidents", "Active"),
                protection, value -> value, value -> filters[1] = value);
        dialog = form.addTitleAction("Apply", () -> {
                search = filters[0];
                protection = filters[1];
                closeDialog();
                days = range.getSelectedItem();
                boolean grouped = groupDates();
                order = sort.getSelectedItem();
                if (grouped != groupDates()) {
                    rows.clear();
                    sections.clear();
                }
                container.resetScroll();
                load(0);
            }, TitleActionRole.PRIMARY).onClose(this::closeDialog).build().setOwnerScreen(owner);
        dialog.show();
    }

    private void select(boolean upload) {
        if (!ready() || !fileAccess || upload && !restore) return;
        run(ReplayFiles.select(scope.player()), "Checking Recording", reader -> {
            if (reader == null) return;
            if (upload) confirmRestore(reader);
            else ScreenManager.getInstance().navigate(owner, new ReplayScreen(owner, reader));
        });
    }

    private void confirmRestore(ReplayBundle.Reader reader) {
        restoring = reader;
        dialog = new PopupWidget.Builder("Restore Recording").width(340)
            .addRow("", row(new MountableButtonWidget.Builder(reader.header().name()).description("Copy This Recording To The Server")))
            .addTitleAction("Cancel", this::closeDialog, TitleActionRole.SECONDARY)
            .addTitleAction("Restore", () -> {
                restoring = null;
                closeDialog();
                if (ready() && restore) transfer(() -> new ReplayFiles(scope.client(), reader.header().recording()).restore(reader)
                    .whenComplete((ignored, problem) -> reader.close()).onCancel(reader::close), "Restoring Recording", "Recording Restored", true);
                else reader.close();
            }, TitleActionRole.PRIMARY).onClose(this::closeDialog).build().setOwnerScreen(owner);
        dialog.show();
    }

    private void actions(Row row) {
        if (!row.current()) return;
        var item = row.recording;
        ContextMenuWidget.Builder choices = new ContextMenuWidget.Builder(owner);
        if (item.active()) {
            if (managing && scope.player() == null) choices.addIconItem("Stop Recording", "stop.png", () -> {
                if (row.current()) stop(item);
            }, "Save The Current Recording", ThemeManager.getAccent("danger"));
        } else {
            if (export) choices.addIconItem("Save A Copy", "download.png", () -> {
                if (row.current() && export) transfer(() -> files(item).export(), "Saving A Copy", "Recording Copy Saved", false);
            }, "Download This Recording");
            if (pin) {
                boolean kept = row.retention != null && row.retention.pinned();
                choices.addIconItem(kept ? "Remove Protection" : "Keep Recording", "pin.png", () -> {
                    if (row.current() && pin) transfer(() -> files(item).pin(item.durationTicks(), !kept), "Updating Recording",
                        kept ? "Recording Protection Removed" : "Recording Kept", true);
                }, kept ? "Allow Deletion And Normal Retention" : "Prevent Automatic Cleanup And Deletion");
            }
            if (managing && (row.retention == null || row.retention.removable())) choices
                .addIconItem("Delete Recording", "delete.png", () -> confirmDelete(row), "Permanently Delete This Recording", ThemeManager.getAccent("danger"));
        }
        showMenu(choices);
    }

    private void confirmDelete(Row row) {
        if (!row.current() || !managing) return;
        var item = row.recording;
        dialog = new PopupWidget.Builder("Delete Recording").width(340)
            .addRow("", row(new MountableButtonWidget.Builder(item.name()).description(details(item))))
            .addTitleAction("Cancel", this::closeDialog, TitleActionRole.SECONDARY)
            .addTitleAction("Delete", () -> {
                closeDialog();
                if (row.current()) mutate("delete", item.player(), item.id(), "Deleting Recording", page);
            }, TitleActionRole.DESTRUCTIVE).onClose(this::closeDialog).build().setOwnerScreen(owner);
        dialog.show();
    }

    private ReplayFiles files(PlayerReplay.Recording item) {
        return new ReplayFiles(scope.client(), UUID.fromString(item.id()));
    }

    private void transfer(Supplier<Async<Void>> operation, String progress, String success, boolean reload) {
        run(operation.get(), progress, ignored -> {
            new Notification(success, Notification.Type.SUCCESS);
            if (reload) load(page);
        });
    }

    private void showMenu(ContextMenuWidget.Builder choices) {
        owner.showContextMenu(owner.getMouseX(), owner.getMouseY(), choices);
    }

    private void closeDialog() {
        if (restoring != null) restoring.close();
        restoring = null;
        PopupWidget popup = dialog;
        dialog = null;
        if (popup != null && popup.isManagedByOverlay()) ScreenManager.getInstance().getPopupOverlay().hidePopup(popup);
    }

    private boolean ready() { return active && (pending == null || activity.isEmpty()) && dialog == null; }

    private boolean admitted() {
        if (scope.client() == null) return true;
        return controller.playerRecordingClient() == scope.client() && scope.generation() == scope.client().collaborationGeneration()
            && supported(scope.client());
    }

    private <T> void run(Async<T> operation, String progress, Consumer<T> success) {
        Async<?> previous = pending;
        Scope ticket = scope;
        pending = operation;
        if (previous != null) previous.cancel();
        activity = progress;
        failure = "";
        render();
        operation.whenComplete((value, error) -> ScreenManager.getInstance().execute(() -> {
            if (!active || scope != ticket || pending != operation || !admitted()) {
                if (value instanceof ReplayBundle.Reader reader) reader.close();
                return;
            }
            pending = null;
            activity = "";
            try {
                if (error != null) failure(error);
                else success.accept(value);
            } catch (RuntimeException invalid) {
                failure(invalid);
            }
            if (active) render();
        }));
    }

    private void failure(Throwable error) {
        failure = error.getMessage() == null || error.getMessage().isBlank() ? "Could Not Load Recordings" : error.getMessage();
        refreshAt = 0;
    }

    private void stopWork() {
        if (active) owner.hideContextMenu();
        closeDialog();
        Async<?> operation = pending;
        pending = null;
        activity = "";
        if (operation != null) operation.cancel();
    }

    private void render() {
        boolean listed = scope.canList();
        boolean idle = ready();
        boolean paging = listed && (page > 0 || more);
        record.setVisible(listed && scope.player() != null && managing && (online || activeRecording != null));
        boolean saving = activeRecording != null && finalizing(activeRecording);
        record.setActive(idle && loaded && !saving);
        record.setMessage(activeRecording == null ? "Start Recording" : saving ? "Finalizing" : "Stop Recording");
        record.setIcon(activeRecording == null ? "video.png" : "stop.png");
        record.setAccent(activeRecording == null ? ThemeManager.getDefaultAccent() : ThemeManager.getAccent("danger"));
        previous.setVisible(paging);
        previous.setActive(idle && page > 0);
        next.setVisible(paging);
        next.setActive(idle && more);
        menu.setVisible(listed || fileAccess);
        menu.setActive(idle);
        String count = loaded ? total + (total == 1 ? " Recording" : " Recordings") : scope.player() == null ? "Server Recordings" : "Recordings";
        toolbar.setName(paging ? count + " · Page " + (page + 1) : count);
        toolbar.setDescription(scope.player() == null ? "All Players" : "Selected Player");
        toolbar.setHint(coverageGaps ? "Some Recording Data Is Missing" : "");
        List<AnimatedWidget> widgets = new ArrayList<>();
        widgets.add(toolbar);
        if (!failure.isEmpty() || !activity.isEmpty() || recordings.isEmpty()) {
            notice.setName(!failure.isEmpty() ? "Recordings Unavailable" : !activity.isEmpty() ? "Recordings"
                : listed ? "No Recordings" : "Server Recordings Unavailable");
            notice.setDescription(!failure.isEmpty() ? failure : !activity.isEmpty() ? activity
                : listed ? days == 0 ? (managing ? "Choose An Online Player To Start A Recording" : "Saved Recordings Will Appear Here") : "Try A Wider Date Range"
                : scope.client() != null && scope.player() == null ? "Update ReSync To Browse All Recordings"
                : fileAccess ? "Choose Play From File In Recording Options" : "Connect To ReSync To Browse Recordings");
            widgets.add(notice);
        }
        Map<String, Row> visible = new LinkedHashMap<>();
        Map<LocalDate, List<PanelContent.Entry>> byDate = new LinkedHashMap<>();
        boolean grouped = groupDates();
        for (var item : recordings) {
            Row row = rows.get(item.id());
            Retention policy = retention.get(item.id());
            if (row == null || !Objects.equals(row.retention, policy) || row.recording.active() != item.active()) row = new Row(item, policy);
            else if (!row.recording.equals(item) || item.active()) {
                row.recording = item;
                row.card.setDescription(details(item));
                row.card.setHint(details(item));
            }
            row.card.setActive(idle);
            row.actions.setVisible(item.active() ? managing && scope.player() == null && !finalizing(item)
                : export || pin || managing && (policy == null || policy.removable()));
            row.play.setVisible(playback && item.pages() > 0 && (!item.active() || push));
            visible.put(item.id(), row);
            if (grouped) byDate.computeIfAbsent(day(item), ignored -> new ArrayList<>()).add(new PanelContent.Entry(row.card));
            else widgets.add(row.card);
        }
        sections.keySet().retainAll(byDate.keySet());
        byDate.forEach((day, entries) -> {
            PanelSection section = sections.computeIfAbsent(day, date -> new PanelSection(DATE.format(date), true));
            section.setEntries(entries);
            widgets.add(section);
        });
        rows.clear();
        rows.putAll(visible);
        if (!widgets.equals(container.widgetSnapshot())) container.replaceWidgetsFromIndex(0, widgets);
        FrameSchedule.request();
    }

    private static MountableButtonWidget row(MountableButtonWidget.Builder builder) {
        MountableButtonWidget card = builder.entranceAnimation(false).build();
        card.setHeight(30);
        return card;
    }

    private boolean groupDates() {
        return order.equals("Newest") || order.equals("Oldest");
    }

    private static LocalDate day(PlayerReplay.Recording item) {
        return Instant.ofEpochMilli(item.startedAt()).atZone(ZONE).toLocalDate();
    }

    private boolean finalizing(PlayerReplay.Recording item) {
        return item.active() && source != null && source.recordingFinalizing(item.id());
    }

    private String details(PlayerReplay.Recording item) {
        String time = TIME.format(Instant.ofEpochMilli(item.startedAt()));
        if (!groupDates()) time = DATE.format(day(item)) + " · " + time;
        String size = item.size();
        Retention state = retention.get(item.id());
        String type = state != null && state.automatic() ? "Automatic" : "Manual";
        if (finalizing(item)) type += " · Finalizing";
        else if (item.active()) type += item.pages() == 0 ? " · Starting" : " · Recording · Published Portion";
        else if (state != null && "Incomplete".equals(state.state())) type += " · Incomplete";
        if (state != null) {
            if (state.pinned()) type += " · Pinned";
            else if (state.protectedUntil() > System.currentTimeMillis()) type += " · Protected Until " + date(state.protectedUntil());
            else if (state.expires() > 0) type += " · Expires " + date(state.expires());
            if (!state.incident().isBlank()) type += " · " + state.incident();
        }
        return time + " · " + type + " · " + PlayerReplayControls.duration(item.durationTicks()) + (size.isEmpty() ? "" : " · " + size);
    }

    private static String date(long at) {
        Instant value = Instant.ofEpochMilli(at);
        return DATE.format(value.atZone(ZONE).toLocalDate()) + " " + TIME.format(value);
    }

    private static SquareButtonWidget action(String icon, String hint, Runnable run) {
        return new SquareButtonWidget.Builder().identifier(Identifier.icon(icon)).size(18, 18).hint(hint).onClick(run).build();
    }

    @Override public void close() {
        stopWork();
        releaseCapabilities();
        active = false;
    }

    private void releaseCapabilities() {
        if (capabilities != null) try { capabilities.close(); } catch (Exception ignored) {}
        capabilities = null;
        source = null;
    }

    private final class Row {
        private PlayerReplay.Recording recording;
        private final Retention retention;
        private final MountableButtonWidget card;
        private final SquareButtonWidget play, actions;

        private Row(PlayerReplay.Recording item, Retention retention) {
            recording = item;
            this.retention = retention;
            play = action("start.png", "Play Recording", this::open);
            actions = action("ContextMenu.png", "Recording Actions", () -> actions(this));
            card = new PlayerHeadButton(item.name().isBlank() ? "Player Recording" : item.name(), List.of(play, actions),
                this::open, () -> face.apply(recording.player()));
            card.setHeight(30);
            card.setDescription(details(item));
            card.setHint(details(item));
        }

        private boolean current() {
            return ready() && admitted() && rows.get(recording.id()) == this;
        }

        private void open() {
            if (current()) PlayerRecordingPanel.this.open(recording);
        }
    }
}
