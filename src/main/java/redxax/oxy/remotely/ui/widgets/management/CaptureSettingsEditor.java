package redxax.oxy.remotely.ui.widgets.management;

import com.google.gson.JsonObject;
import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.flow.data.FlowJson;
import redxax.oxy.remotely.ui.settings.controllers.ReSyncSettingsController;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.CaptureSettings;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class CaptureSettingsEditor implements Setting.Changes, AutoCloseable {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMM d, uuuu HH:mm:ss", Locale.ENGLISH).withZone(ZoneId.systemDefault());
    private final Runnable changed;
    private final boolean editable;
    private List<Setting> sections;
    private final Map<ToggleWidget, Boolean> switches = new LinkedHashMap<>();
    private final Map<TextInputWidget, String> fields = new LinkedHashMap<>();
    private MountableButtonWidget status;
    private boolean closed;
    private final ReSyncFlowClient client;
    private final UUID player;
    private final int generation;
    private final Map<UUID, String> names = new LinkedHashMap<>();
    private final Map<String, UUID> byName = new LinkedHashMap<>();
    private CaptureSettings original;
    private final ToggleWidget history = toggle(), blocks = toggle(), containers = toggle(), transfers = toggle(), terrain = toggle();
    private final ToggleWidget replay = toggle(), rolling = toggle(), deaths = toggle(), reports = toggle(), markers = toggle(), everyone = toggle();
    private TextInputWidget worlds, historySize, age, included, excluded, radius, slots, window, before, after, expiry, protect, storage;

    public CaptureSettingsEditor(ReSyncFlowClient client, UUID player, Runnable changed) {
        this.changed = changed;
        editable = client.retraceActions().contains(Action.POLICY);
        this.client = client;
        this.player = player;
        generation = client.collaborationGeneration();
    }

    public static boolean available(ReSyncFlowClient client) {
        return client != null && FlowJson.integer(client.getPlayerControlCapabilities(), "captureSettingsVersion", 0) == CaptureSettings.VERSION
            && client.retraceActions().contains(Action.GET_POLICY);
    }

    public static void open(ReScreen owner, ReSyncFlowClient client, UUID player) {
        if (!available(client)) {
            new Notification("Connect To ReSync With Capture Management Access", Notification.Type.WARN);
            return;
        }
        new ReSyncSettingsController(() -> client, player).open(owner);
    }

    public boolean current(ReSyncFlowClient source) {
        return !closed && source == client && client.collaborationGeneration() == generation
            && editable == client.retraceActions().contains(Action.POLICY);
    }

    public List<Setting> settings() {
        if (sections == null) load();
        return sections;
    }

    private boolean current() {
        return current(client) && available(client);
    }

    private void release() {
        if (sections != null) {
            for (Setting section : sections) {
                section.clearFocus();
                section.setChanges(null);
            }
        }
        original = null;
        names.clear();
        byName.clear();
        switches.clear();
        fields.clear();
    }

    @Override public void close() {
        closed = true;
        release();
    }

    private void reload() {
        if (!current()) return;
        release();
        load();
        changed.run();
    }

    private void load() {
        var loading = new Setting.Builder("ReSync");
        note(loading, "Loading Capture Settings", "Reading World History And Recording Options");
        sections = List.of(loading.build());
        PlayerReplay.send(client, PlayerReplay.request("capture_settings", player, null)).whenComplete((reply, failure) ->
            ScreenManager.getInstance().execute(() -> {
                if (!current()) return;
                if (failure != null) {
                    unavailable(failure);
                    return;
                }
                try {
                    original = CaptureSettings.decode(FlowJson.string(reply, "settings", ""));
                    show(reply);
                } catch (RuntimeException invalid) {
                    unavailable(invalid);
                    return;
                }
                changed.run();
            }));
    }

    private void unavailable(Throwable failure) {
        var error = new Setting.Builder("ReSync");
        error.addRow("", new MountableButtonWidget.Builder("Reload Capture Settings").iconPath("reload.png")
            .description(failure.getMessage() == null ? "Capture Settings Unavailable" : failure.getMessage()).onClick(this::reload).build());
        sections = List.of(error.build());
        changed.run();
    }

    private static void problem(Throwable failure) {
        new Notification("Capture Settings", failure.getMessage() == null ? "Capture Settings Unavailable" : failure.getMessage(), Notification.Type.ERROR);
    }

    private void roster() {
        var app = RemotelyClient.INSTANCE;
        var manager = app == null ? null : app.getFlowManager();
        if (manager == null) return;
        String server = client.getServerId();
        var roster = manager.getPlayerRoster(server);
        var dossiers = roster == null ? manager.getOnlinePlayersForServer(server) : roster.getDossiers();
        for (var entry : dossiers) {
            if (entry == null || entry.getPlayerName() == null || entry.getPlayerName().isBlank() || entry.getPlayerId() == null) continue;
            try { names.put(UUID.fromString(entry.getPlayerId()), entry.getPlayerName()); }
            catch (IllegalArgumentException ignored) {}
        }
        names.forEach((id, name) -> {
            String key = name.toLowerCase(Locale.ROOT);
            byName.put(key, byName.containsKey(key) ? null : id);
        });
    }

    private static ToggleWidget toggle() { return new ToggleWidget.Builder().compactTrack().build(); }

    private void option(Setting.Builder form, ToggleWidget widget, boolean value, String label, String detail) {
        widget.setValue(value);
        switches.put(widget, value);
        widget.setActive(editable);
        form.addRow(new PopupWidget.PopupRow.Builder(label, widget).description(detail).contentWidth().build());
    }

    private TextInputWidget field(Setting.Builder form, String label, Object value, String help) {
        var input = new TextInputWidget.Builder().maxLength(32768).size(174, 18).text(value.toString()).build();
        fields.put(input, input.getText());
        input.setActive(editable);
        form.addRow(new PopupWidget.PopupRow.Builder(label, input).description(help).build());
        return input;
    }

    private static void note(Setting.Builder form, String title, String detail) {
        var row = new MountableButtonWidget.Builder(title).description(detail).entranceAnimation(false).build();
        row.setHeight(30);
        row.setHint(title + " · " + detail);
        form.addRow("", row);
    }

    private static String time(long millis) { return millis > 0 ? DATE.format(Instant.ofEpochMilli(millis)) : "Unavailable"; }
    private static String size(JsonObject data, String key) { return PlayerReplay.Recording.size(FlowJson.longValue(data, key, 0)); }

    private void summary(Setting.Builder form, JsonObject data) {
        note(form, "History " + size(data, "historyBytes") + " · Recordings " + size(data, "recordingBytes"),
            "History Includes " + size(data, "sharedBytes") + " Shared With Replay · Protected " + size(data, "protectedBytes"));
        long growth = FlowJson.longValue(data, "growth", 0);
        long seconds = FlowJson.longValue(data, "elapsed", 0) / 1000;
        note(form, "Oldest Recording · " + time(FlowJson.longValue(data, "oldest", 0)),
            seconds == 0 ? "Reopen To Measure Storage Growth" : (growth < 0 ? "Released " : "Added ")
                + PlayerReplay.Recording.size(Math.abs(growth)) + " Over " + seconds + " Seconds");
        String pressure = FlowJson.string(data, "pressure", "");
        String gap = FlowJson.string(data, "gap", "");
        if (!pressure.isBlank() || !gap.isBlank()) note(form, pressure.isBlank() ? "Last Recording Gap" : pressure, gap);
    }

    private void incidents(Setting.Builder form, JsonObject data) {
        for (var receipt : FlowJson.array(data, "incidents")) {
            var incident = receipt.getAsJsonObject();
            String state = FlowJson.string(incident, "state", "").toLowerCase(Locale.ROOT);
            if (state.isBlank()) state = "unknown";
            String label = FlowJson.string(incident, "label", "Marker");
            String detail = FlowJson.string(incident, "detail", "");
            long first = FlowJson.longValue(incident, "savedFrom", 0);
            long last = FlowJson.longValue(incident, "savedTo", 0);
            if (first > 0) detail += " · " + time(first) + " To " + time(last) + " · Protected Until " + time(FlowJson.longValue(incident, "protect", 0));
            UUID subject = UUID.fromString(FlowJson.string(incident, "player", ""));
            note(form, Character.toUpperCase(state.charAt(0)) + state.substring(1) + " · " + name(subject) + " · " + label, detail);
        }
    }

    private void show(JsonObject data) {
        roster();
        var groups = new ArrayList<Setting>();
        var form = new Setting.Builder("Capture Settings");
        var policy = original.replay();
        status = new MountableButtonWidget.Builder(statusText()).description(editable
            ? "Save To Apply Immediately. Existing Clips Keep Their Expiry." : "Read Only · Replay And Container Access Required").build();
        form.addRow("", status);
        if (player != null) note(form, name(player), FlowJson.string(data, "playerState", "Unavailable"));
        if (editable) form.addDropdown("Preset", "Moderation Records Changes. History Adds Terrain. Replay Records Players. History And Replay Enables Both.",
            List.of("Off", "Moderation", "History", "Replay", "History And Replay", "Custom"), "Custom", value -> value, this::preset);
        form.addRow("", new MountableButtonWidget.Builder("Reload From Server").iconPath("reload.png")
            .description("Discard Unsaved ReSync Changes And Refresh Storage Details").onClick(this::reload).build());
        var first = form.build();
        first.setChanges(this);
        groups.add(first);

        form = new Setting.Builder("World History");
        option(form, history, original.history(), "World History", "Keep An Archive Of Observed Changes And Coverage Gaps");
        worlds = field(form, "World Names", String.join(", ", original.worlds()), "Separate Names With Commas. Empty Includes Every World In History And Replay.");
        option(form, blocks, original.blocks(), "Block Changes", "Observe Nearby Sections, Signs And Player Edits");
        option(form, containers, original.containers(), "Container Interactions", "Record Items Moved Between Players And Containers");
        option(form, transfers, original.transfers(), "Hopper Transfers", "Track Verified Container Links. Requires Container Interactions.");
        option(form, terrain, original.terrain(), "Terrain Previews", "Store Additional Map Surfaces For Recorded Views");
        age = field(form, "History Age In Seconds", original.historySeconds(), "Older Unprotected Data Can Be Reclaimed");
        historySize = field(form, "History Storage In MiB", mib(original.historyBytes()), "Includes Shared Recording Data");
        groups.add(form.build());

        form = new Setting.Builder("Player Recordings");
        option(form, replay, policy.enabled(), "Automatic Replay", "Record The Selected Players. Terrain And Visual Events Use More Storage.");
        option(form, everyone, original.everyone(), "All Players", "Include Future Players Automatically. Exclusions Always Win.");
        included = field(form, "Selected Players", format(policy.players()), "Enter Names Or UUIDs Separated By Commas");
        excluded = field(form, "Excluded Players", format(policy.excluded()), "Stop Existing Captures And Block Manual And Automatic Recording");
        if (player != null && editable) {
            String choice = policy.excluded().contains(player) ? "Exclude" : policy.players().contains(player) ? "Include" : "Default";
            form.addDropdown("Selected Player", List.of("Default", "Include", "Exclude"), choice, value -> value, this::selectPlayer);
        }
        radius = field(form, "Radius In Chunks", policy.radius(), "0 For The Current Chunk, Up To 10");
        slots = field(form, "Simultaneous Recordings", original.slots(), "1 To 5. Extra Automatic Requests Wait In Order.");
        storage = field(form, "Replay Storage In MiB", mib(policy.bytes()), "1 To 2048. Oldest Unprotected Automatic Recordings Are Reclaimed First.");
        expiry = field(form, "Expiry In Seconds", original.expiry(), "Automatic Recordings Expire After Capture Ends, Even When Disabled. Rolling Windows Set A Minimum.");
        groups.add(form.build());

        form = new Setting.Builder("Rolling Recordings And Incidents");
        option(form, rolling, policy.rolling(), "Rolling Window", "Keep Recent Footage For Pre-Roll. Continuous Capture Uses More Storage.");
        window = field(form, "Window In Seconds", policy.seconds(), "5 To 3600 Seconds Per Rolling Recording");
        option(form, deaths, policy.deaths(), "Deaths", "Protect Footage Around A Player Death");
        option(form, reports, policy.reports(), "Manual Reports", "Protect Footage When An Operator Files A Report");
        option(form, markers, policy.markers(), "Operator Markers", "Protect Footage When An Operator Marks An Incident");
        before = field(form, "Pre-Roll In Seconds", original.before(), "0 To 3600. Only Already Recorded Footage Can Be Preserved.");
        after = field(form, "Post-Roll In Seconds", original.after(), "1 To 3600. Overlapping Incidents Share Recordings.");
        protect = field(form, "Protection In Seconds", original.protection(), "Keep Incident Footage For This Long After Post-Roll. Pin To Keep Permanently.");
        groups.add(form.build());

        form = new Setting.Builder("Storage And Coverage");
        summary(form, data);
        groups.add(form.build());
        if (FlowJson.array(data, "incidents").size() > 0) {
            form = new Setting.Builder("Recent Incidents");
            incidents(form, data);
            groups.add(form.build());
        }
        sections = List.copyOf(groups);
    }

    private String statusText() {
        return (original.history() ? "History On" : "History Off") + " · " + (original.replay().enabled() ? "Automatic Replay On" : "Automatic Replay Off");
    }

    private void preset(String choice) {
        if (choice == null || choice.equals("Custom")) return;
        boolean both = choice.equals("History And Replay");
        boolean changes = both || choice.equals("Moderation") || choice.equals("History");
        boolean record = both || choice.equals("Replay");
        history.setValue(changes);
        blocks.setValue(changes);
        containers.setValue(changes);
        transfers.setValue(changes);
        terrain.setValue(both || choice.equals("History"));
        replay.setValue(record);
        rolling.setValue(record);
        deaths.setValue(record);
        reports.setValue(record);
        markers.setValue(record);
        everyone.setValue(false);
        if (record && player != null && included.getText().isBlank()) included.setText(name(player));
    }

    private String name(UUID id) {
        String value = names.get(id);
        if (value == null || !id.equals(byName.get(value.toLowerCase(Locale.ROOT)))) return id.toString();
        return value;
    }

    private String format(List<UUID> players) {
        List<String> result = new ArrayList<>();
        for (var id : players) result.add(name(id));
        return String.join(", ", result);
    }

    private static List<String> values(TextInputWidget input) {
        var result = new ArrayList<String>();
        for (String item : input.getText().split(",")) if (!item.isBlank()) result.add(item.strip());
        return List.copyOf(result);
    }

    private List<UUID> players(TextInputWidget input) {
        var result = new ArrayList<UUID>();
        for (String value : values(input)) {
            UUID matched = byName.get(value.toLowerCase(Locale.ROOT));
            try { result.add(matched == null ? UUID.fromString(value) : matched); }
            catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("Use A Unique Player Name Or UUID For " + value); }
        }
        if (result.size() != new LinkedHashSet<>(result).size()) throw new IllegalArgumentException("Remove Duplicate Players");
        return result;
    }

    private void selectPlayer(String choice) {
        try {
            var selected = players(included);
            var blocked = players(excluded);
            selected.remove(player);
            blocked.remove(player);
            if ("Include".equals(choice)) selected.add(player);
            if ("Exclude".equals(choice)) blocked.add(player);
            included.setText(format(selected));
            excluded.setText(format(blocked));
        } catch (RuntimeException invalid) { problem(invalid); }
    }

    private static String mib(long bytes) { return bytes % 1048576 == 0 ? Long.toString(bytes >> 20) : Double.toString(bytes / 1048576.0); }
    private static int number(TextInputWidget input) { return Integer.parseInt(input.getText().strip()); }
    private static long bytes(TextInputWidget input) { return Math.round(Double.parseDouble(input.getText().strip()) * 1048576); }

    @Override public boolean hasPending() {
        if (closed || original == null || !editable) return false;
        for (var entry : switches.entrySet()) if (entry.getKey().getValue() != entry.getValue()) return true;
        for (var entry : fields.entrySet()) if (!entry.getKey().getText().equals(entry.getValue())) return true;
        return false;
    }

    private CaptureSettings proposal() {
        var policy = new Retrace.Policy(replay.getValue(), number(radius), number(window), bytes(storage), players(included),
            players(excluded), rolling.getValue(), deaths.getValue(), reports.getValue(), markers.getValue());
        return new CaptureSettings(original.authority(), original.revision(), history.getValue(), values(worlds),
            blocks.getValue(), containers.getValue(), transfers.getValue(), terrain.getValue(), bytes(historySize), number(age),
            policy, everyone.getValue(), number(slots), number(before), number(after), number(expiry), number(protect));
    }

    @Override public String validate() {
        if (!hasPending()) return "";
        if (!current()) return "ReSync Access Changed. Reload Settings.";
        try {
            proposal();
            return "";
        } catch (NumberFormatException invalid) {
            return "Check Capture Numbers";
        } catch (IllegalArgumentException invalid) {
            return invalid.getMessage();
        }
    }

    @Override public Async<Void> prepare() {
        if (!hasPending()) return Async.completed(null);
        if (!current()) return Async.failed(new IllegalStateException("ReSync Access Changed. Reload Settings."));
        var proposed = proposal();
        var request = PlayerReplay.request("save_capture_settings", player, null);
        request.addProperty("captureSettings", proposed.encode());
        Async<Void> saved = Async.pending();
        PlayerReplay.send(client, request).whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!current()) {
                saved.fail(new Async.Cancellation());
                return;
            }
            if (failure != null) {
                saved.fail(failure);
                return;
            }
            try {
                var committed = CaptureSettings.decode(FlowJson.string(reply, "settings", ""));
                if (!proposed.committed().equals(committed)) throw new IllegalStateException("Capture Settings Changed. Reload From Server.");
                original = committed;
                switches.replaceAll((widget, previous) -> widget.getValue());
                fields.replaceAll((widget, previous) -> widget.getText());
                status.setName(statusText());
                new Notification("ReSync Settings Saved", Notification.Type.SUCCESS);
                saved.complete(null);
            } catch (RuntimeException invalid) {
                saved.fail(invalid);
            }
        }));
        return saved;
    }
}
