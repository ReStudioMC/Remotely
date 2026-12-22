package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.player.management.PlayerAnalytics;
import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import redxax.oxy.remotely.data.player.management.PlayerSectionState;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import restudio.resync.player.PlayerHistoryFeed;
import redxax.oxy.remotely.ui.server.PlayerSavedStatistics.Stat;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerStatistic;
import redxax.oxy.remotely.ui.widgets.management.PlayerHeadButton;
import redxax.oxy.remotely.ui.widgets.management.PlayerDetails;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.LineGraphWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.TimelineWidget;
import restudio.rescreen.ui.widgets.TitledRowWidget;

import restudio.rescreen.util.Identifier;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class PlayerDashboard {
    private static final int RESIDENT_SCOPES = 6;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEE, MMM d").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter DAY_LABEL = DateTimeFormatter.ofPattern("MM-dd").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("h:mm a").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter ACTIVITY_TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private final PlayerManagementScreen screen;
    private final Container container;
    private final LineGraphWidget trend = new LineGraphWidget();
    private final LineGraphWidget rhythm = new LineGraphWidget();
    private final TitledRowWidget charts;
    private final DropDownWidget<String> trendMetric;
    private final DropDownWidget<String> rhythmMetric;
    private int metricIndex;
    private int rhythmIndex;
    private final PopupWidget overview = section("Activity");
    private final PopupWidget history = section("Timeline");
    private final PlayerActivityTimeline activity;
    private final IconButton activityDetails;
    private boolean detailedActivity;
    private List<PopupWidget.PopupRow> rankingRows = List.of();
    private final LineGraphWidget breakdown = new LineGraphWidget();
    private final DropDownWidget<String> statisticMetric;
    private final MountableButtonWidget historyNotice = new MountableButtonWidget.Builder("Loading Session History").description("Recorded Visits Appear Here").build();
    private final TitledRowWidget serverSummary;
    private final TitledRowWidget playerSummary;
    private final TitledRowWidget serverDetails;
    private final List<PopupWidget.PopupRow> serverOverviewRows;
    private final List<PopupWidget.PopupRow> playerOverviewRows;
    private final PopupWidget.PopupRow timelineControls;
    private final PopupWidget.PopupRow rankingControls;
    private final PopupWidget.PopupRow breakdownRow;
    private final IconButton rankingPeriod = metricValue();
    private final PopupWidget.PopupRow coverageRow;
    private final PopupWidget.PopupRow sessionMoreRow;
    private final PopupWidget.PopupRow leaderMoreRow;
    private final DropDownWidget<String> leaderboardMetric;
    private final MountableButtonWidget rankingHeader;
    private final MountableButtonWidget coverage = new MountableButtonWidget.Builder("Recorded Player Statistics").description("Loading Recorded Player Statistics").build();
    private PlayerAnalytics.Statistics serverStats = PlayerAnalytics.Statistics.empty(0);
    private long serverStatsStamp = -1;
    private boolean serverStatsKnown;
    private final PopupWidget statistics = section("Statistics");
    private final Map<String, IconButton> lifetime = new LinkedHashMap<>();
    private final List<PopupWidget.PopupRow> statMetrics = new ArrayList<>();
    private final Map<String, IconButton> values = new LinkedHashMap<>();
    private final Map<String, MountableButtonWidget> metricWidgets = new LinkedHashMap<>();
    private final Map<String, Row> rows = new LinkedHashMap<>();
    private final Map<String, String> eventLabels = new LinkedHashMap<>();
    private final DropDownWidget<Integer> range;
    private final IconButton clearDay;
    private final DropDownWidget<String> eventFilter;
    private final TextInputWidget timelineSearch;
    private final IconButton sessionMore;
    private final AnimatedButton statsMore;
    private PlayerAnalytics owner;
    private AutoCloseable activitySubscription;
    private AutoCloseable historyWatch;
    private HistoryScope historyScope;
    private boolean active;
    private record HistoryScope(UUID player, Set<String> topics) {}
    private Async<PlayerAnalytics.Snapshot> refreshing;
    private List<PlayerAnalytics.Day> trendDays;
    private int trendMetricIndex = -1;
    private String trendPopulation;
    private record RhythmInput(int metric, String range, boolean server, List<Long> hours, List<List<PlayerAnalytics.TimeRank>> leaders) {}
    private RhythmInput rhythmInput;
    private TimelineData timeline;
    private TimelineData timelinePrepared;
    private final Map<ActivityScope, ResidentActivity> residentActivity = new LinkedHashMap<>(8, .75f, true);
    private TimelineInput timelinePending;
    private TimelineInput timelineWorking;
    private long timelineRequest;
    private String activityQuery = "";
    private boolean historyFailed;
    private final Map<Long, LineGraphWidget.Breakdown> dayDetails = new LinkedHashMap<>();
    private PlayerManagementSnapshot playerData;
    private PlayerSavedStatistics.Request savedPending;
    private PlayerSavedStatistics.Request savedWorking;
    private PlayerSavedStatistics.Request savedRejected;
    private PlayerSavedStatistics.Data savedSource;
    private PlayerSavedStatistics.View savedView;
    private Object lifetimeSource;
    private List<Stat> breakdownItems;
    private String breakdownMetric;
    private boolean statisticsAvailable;
    private PopupWidget statisticPopup;
    private PopupWidget inspection;
    private long summaryOnline = -1;
    private long request;
    private int days = PlayerAnalytics.DEFAULT_DAYS;
    private UUID viewPlayer;
    private final Map<UUID, View> views = new LinkedHashMap<>();
    private record View(int days, int metric, int rhythm, long day, String event, String leaderboard, String statistic, String query, String activity, int sessions, int leaders, int statistics, boolean detailed) {}
    private String query = "";
    private String searchText = "";
    private String eventType = "All Activity";
    private long day;
    private int sessionLimit = 40;
    private int statsLimit = 40;
    private int leaderLimit = 5;
    private final IconButton leaderMore;

    PlayerDashboard(PlayerManagementScreen screen, Container container) {
        this.screen = screen;
        this.container = container;
        activity = new PlayerActivityTimeline();
        activity.setIconSource(screen::playerFace);
        activity.setOnOpenPlayer(screen::selectPlayer);
        activityDetails = new IconButton.Builder().imagePath("notebook.png").size(18, 18).iconSize(16).hint("Show Activity List")
                .animateElevation(false).onClick(() -> { detailedActivity = !detailedActivity; renderTimeline(null); }).build();
        viewPlayer = screen.player.getUuid();
        range = new DropDownWidget.Builder<>(List.of(7, 30, 90, 0)).selectedItem(days).displayFunction(value -> value == 0 ? "All Time" : value + " Days")
                .size(84, 18).hint("Time Range").animateElevation(false).onSelectionChanged(value -> { days = value; invalidate(); }).build();
        eventFilter = new DropDownWidget.Builder<>(List.of("All Activity", "Sessions")).displayFunction(this::eventLabel).size(132, 18).animateElevation(false)
                .onSelectionChanged(value -> { eventType = value; sessionLimit = 40; syncHistoryWatch(); tables(); }).build();
        timelineSearch = new TextInputWidget.Builder().placeholder("Search Timeline").hint("Search Players, Activity And Sources").search(true).size(220, 18).animateElevation(false)
                .onChange(value -> {
                    String normalized = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
                    if (activityQuery.equals(normalized)) return;
                    activityQuery = normalized;
                    sessionLimit = 40;
                    tables();
                }).build();
        clearDay = new IconButton.Builder().imagePath("close.png").size(18, 18).iconSize(16).hint("Clear Day Filter")
                .animateElevation(false).onClick(() -> selectDay(0)).build();
        clearDay.setActive(false);
        statMetrics.add(statGroup("", "Time Played", "Distance Travelled", "Blocks Mined"));
        statMetrics.add(statGroup("", "Mob Kills", "Player Kills", "Deaths"));
        serverSummary = primaryMetrics(false, "Active Players", "Play Time", "Peak Online");
        playerSummary = primaryMetrics(true, "Play Time", "Sessions", "Longest Session");
        serverDetails = metrics("Sessions", "Typical Session", "7 Day Retention");
        historyNotice.setHeight(30);
        List<String> trendOptions = List.of("Play Time", "Sessions");
        trendMetric = new DropDownWidget.Builder<>(trendOptions).size(112, 14).animateElevation(false)
                .onSelectionChanged(value -> { metricIndex = switch (value) { case "Players" -> 1; case "Joins" -> 2; case "Peak Online" -> 3; case "Sessions" -> 4; default -> 0; }; renderTrend(); }).build();
        trend.setHeight(180);
        trend.setTitle("Daily Play Time");
        trend.setHeaderWidget(trendMetric);
        trend.setOnSelect(point -> selectDay(Long.parseLong(point.key())));
        List<String> rhythmOptions = List.of("Hours", "Weekdays");
        rhythmMetric = new DropDownWidget.Builder<>(rhythmOptions).size(112, 14).animateElevation(false)
                .onSelectionChanged(value -> { rhythmIndex = rhythmOptions.indexOf(value); renderRhythm(); }).build();
        rhythm.setHeight(180);
        rhythm.setTitle("Activity By Hour");
        rhythm.setStyle(LineGraphWidget.Style.BAR);
        rhythm.setHeaderWidget(rhythmMetric);
        rhythm.setMinimumSpacing(12);
        rhythm.setValueFormatter(PlayerDashboard::axisTime);
        charts = new TitledRowWidget.Builder().gap(0).fieldSpacing(4).minFieldWidth(320)
                .addField("", trend)
                .addField("", rhythm).width(600).autoHeight().build();
        sessionMore = more("Load More", () -> { sessionLimit += 40; renderTimeline(null); });
        statistics.addTitleAction("Details", this::openStatistics, PopupWidget.TitleActionRole.SECONDARY);
        statsMore = statistics.getTitleActions().getFirst();
        leaderMore = more("More Players", () -> { leaderLimit += 5; refreshStatistics(); });
        leaderboardMetric = new DropDownWidget.Builder<>(List.of("Play Time", "Sessions", "Lifetime Play Time", "Mob Kills", "Player Kills", "Deaths", "Blocks Mined", "Items Crafted", "Distance Travelled", "Jumps"))
                .selectedItem("Lifetime Play Time").size(112, 14).animateElevation(false).onSelectionChanged(value -> { leaderLimit = 5; refreshStatistics(); }).build();
        statisticMetric = new DropDownWidget.Builder<>(List.of("Blocks Mined", "Items Crafted", "Mobs Killed", "Items Used"))
                .size(112, 14).animateElevation(false).onSelectionChanged(value -> refreshStatistics()).build();
        breakdown.setHeight(160);
        breakdown.setTitle("Blocks Mined");
        breakdown.setStyle(LineGraphWidget.Style.BAR);
        breakdown.setMinimumSpacing(62);
        breakdown.setHeaderWidget(statisticMetric);
        RowWidget filters = new RowWidget.Builder().addWidget(timelineSearch).addWidget(eventFilter).addWidget(activityDetails).addWidget(clearDay)
                .padding(4).size(600, 18).build();
        filters.setFixedWidth(eventFilter, () -> 116);
        filters.setFixedWidth(activityDetails, () -> 18);
        filters.setFixedWidth(clearDay, () -> 18);
        timelineControls = new PopupWidget.PopupRow.Builder("", filters).minHeight(18).build();
        rankingHeader = new MountableButtonWidget.Builder("Leaders").addWidget(rankingPeriod).addWidget(leaderboardMetric).headerPadding(3).build();
        rankingHeader.setHeight(18);
        rankingHeader.setClickableSurface(false);
        rankingControls = new PopupWidget.PopupRow.Builder("", rankingHeader).minHeight(18).build();
        breakdownRow = new PopupWidget.PopupRow.Builder("", breakdown).minHeight(160).build();
        serverOverviewRows = List.of(new PopupWidget.PopupRow.Builder("", serverSummary).minHeight(32).build(),
                new PopupWidget.PopupRow.Builder("", serverDetails).minHeight(20).build());
        playerOverviewRows = List.of(new PopupWidget.PopupRow.Builder("", playerSummary).minHeight(32).build());
        coverage.setHeight(26);
        coverageRow = new PopupWidget.PopupRow.Builder("", coverage).minHeight(26).build();
        sessionMoreRow = new PopupWidget.PopupRow.Builder("", sessionMore).minHeight(18).build();
        leaderMoreRow = new PopupWidget.PopupRow.Builder("", leaderMore).minHeight(18).build();
        history.setRows(List.of(row("loading-sessions", "Loading Activity", false).row()));
        statistics.setRows(List.of(coverageRow));
        renderLeaderboard();
        container.replaceWidgets(List.of(overview, charts, historyNotice, history, statistics));
        renderLayout();
    }

    private TitledRowWidget primaryMetrics(boolean personal, String... names) {
        TitledRowWidget.Builder fields = new TitledRowWidget.Builder().gap(0).fieldSpacing(4).minFieldWidth(130).width(600).autoHeight();
        for (String name : names) {
            String key = personal ? "player-" + name : name;
            MountableButtonWidget metric = new MountableButtonWidget.Builder("Loading").description(name).iconPadding(6).headerPadding(6).build();
            metric.setHeight(32);
            metric.setClickableSurface(false);
            metricWidgets.put(key, metric);
            fields.addField("", metric);
        }
        return fields.build();
    }

    private TitledRowWidget metrics(String... names) {
        TitledRowWidget.Builder fields = new TitledRowWidget.Builder().gap(0).fieldSpacing(4).minFieldWidth(130).width(600).autoHeight();
        for (String name : names) {
            IconButton value = metricValue();
            values.put(name, value);
            MountableButtonWidget metric = new MountableButtonWidget.Builder(name).iconPadding(6).headerPadding(6).addWidget(value).build();
            metric.setHeight(20);
            metric.setClickableSurface(false);
            metricWidgets.put(name, metric);
            fields.addField("", metric);
        }
        return fields.build();
    }

    private void primary(String key, String value, String detail) {
        MountableButtonWidget metric = metricWidgets.get(key);
        metric.setName(value);
        String label = key.startsWith("player-") ? key.substring(7) : key;
        metric.setDescription(label + (detail.isBlank() ? "" : " · " + detail));
    }

    private PopupWidget.PopupRow statGroup(String title, String... names) {
        TitledRowWidget.Builder facts = new TitledRowWidget.Builder().gap(0).fieldSpacing(6).minFieldWidth(130).width(600).autoHeight();
        for (String name : names) {
            IconButton value = metricValue();
            lifetime.put(name, value);
            MountableButtonWidget metric = new MountableButtonWidget.Builder(name).iconPadding(6).headerPadding(6).addWidget(value).build();
            metric.setHeight(20);
            metric.setClickableSurface(false);
            facts.addField("", metric);
        }
        return new PopupWidget.PopupRow.Builder(title, facts.build()).minHeight(20).build();
    }

    private static IconButton metricValue() {
        IconButton value = new IconButton.Builder().label("Unknown").transparent(true).autoWidthOnTextChange(true).size(60, 14).animateElevation(false).build();
        value.setActive(false);
        setValue(value, "Unknown");
        return value;
    }

    private static void setValue(IconButton widget, String text) {
        widget.setLabelParts(List.of(new IconButton.LabelPart(text, true)));
    }

    private boolean server() { return viewPlayer == null; }

    void selectionChanged() {
        UUID selected = screen.serverSelected() ? null : screen.player.getUuid();
        if (Objects.equals(selected, viewPlayer)) return;
        rememberActivity();
        views.put(viewPlayer, new View(days, metricIndex, rhythmIndex, day, eventType, leaderboardMetric.getSelectedItem(), statisticMetric.getSelectedItem(), searchText, timelineSearch.getText(), sessionLimit, leaderLimit, statsLimit, detailedActivity));
        viewPlayer = selected;
        playerData = null;
        savedSource = null;
        savedView = null;
        savedPending = null;
        savedRejected = null;
        View view = views.get(selected);
        detailedActivity = view != null && view.detailed();
        days = view == null ? PlayerAnalytics.DEFAULT_DAYS : view.days();
        metricIndex = view == null ? 0 : view.metric();
        rhythmIndex = view == null ? 0 : view.rhythm();
        day = view == null ? 0 : view.day();
        eventType = view == null ? "All Activity" : view.event();
        sessionLimit = view == null ? 40 : view.sessions();
        leaderLimit = view == null ? 5 : view.leaders();
        statsLimit = view == null ? 40 : view.statistics();
        searchText = view == null ? "" : view.query();
        query = searchText.strip().toLowerCase(Locale.ROOT);
        String activity = view == null ? "" : view.activity();
        activityQuery = activity.strip().toLowerCase(Locale.ROOT);
        timelineSearch.setText(activity);
        range.setItems(List.of(7, 30, 90, 0), days);
        List<String> options = server() ? List.of("Play Time", "Players", "Joins", "Peak Online") : List.of("Play Time", "Sessions");
        trendMetric.setItems(options, metricIndex == 4 ? "Sessions" : options.get(metricIndex));
        rhythmMetric.setItems(List.of("Hours", "Weekdays"), rhythmIndex == 0 ? "Hours" : "Weekdays");
        leaderboardMetric.setItems(List.of("Play Time", "Sessions", "Lifetime Play Time", "Mob Kills", "Player Kills", "Deaths", "Blocks Mined", "Items Crafted", "Distance Travelled", "Jumps"), view == null ? "Lifetime Play Time" : view.leaderboard());
        statisticMetric.setItems(List.of("Blocks Mined", "Items Crafted", "Mobs Killed", "Items Used"), view == null ? "Blocks Mined" : view.statistic());
        clearReport(false);
        syncHistoryWatch();
    }

    void playerData(PlayerManagementSnapshot snapshot) {
        PlayerManagementSnapshot previous = playerData;
        if (previous == snapshot) return;
        playerData = snapshot;
        if (!active || server() || sameStatistics(previous, snapshot)) return;
        refreshStatistics();
    }

    private static boolean sameStatistics(PlayerManagementSnapshot previous, PlayerManagementSnapshot snapshot) {
        if (previous == null || snapshot == null || !previous.player().getUuid().equals(snapshot.player().getUuid())
                || !Objects.equals(previous.player().getName(), snapshot.player().getName())) return false;
        PlayerSectionState<?> previousState = previous.section(PlayerSection.STATS);
        PlayerSectionState<?> state = snapshot.section(PlayerSection.STATS);
        if (previousState.status() != state.status() || previousState.updatedAt() != state.updatedAt()) return false;
        PlayerData before = previous.playerData();
        PlayerData after = snapshot.playerData();
        return before == after || before != null && after != null && before.statistics() == after.statistics()
                && before.flattenedStatistics() == after.flattenedStatistics();
    }

    void search(String text) {
        searchText = text == null ? "" : text;
        String normalized = searchText.strip().toLowerCase(Locale.ROOT);
        if (query.equals(normalized)) return;
        query = normalized;
        sessionLimit = 40;
        tables();
        refreshStatistics();
    }

    private void invalidate() {
        rememberActivity();
        day = 0;
        clearReport(true);
        if (owner != null) showSnapshot(owner.snapshot());
    }

    private void clearReport(boolean resetLimits) {
        request++;
        if (!resetLimits) refreshing = null;
        summaryOnline = -1;
        if (resetLimits) {
            sessionLimit = 40;
            leaderLimit = 5;
            statsLimit = 40;
        }
        timeline = null;
        timelinePrepared = null;
        timelinePending = null;
        activity.resetSelection();
        retireActivityRows();
        rankingRows = List.of();
        historyFailed = false;
        trendDays = null;
        rhythmInput = null;
        if (statisticPopup != null) statisticPopup.hide();
        if (inspection != null) inspection.hide();
        container.resetScroll();
        trend.scrollController().snap(0);
        rhythm.scrollController().snap(0);
        if (active && (!resetLimits || server())) {
            requestSavedStatistics();
            if (server()) renderLeaderboard();
            renderStats();
        }
        if (!restoreActivity()) renderLayout();
    }

    void refresh(boolean force) {
        if (!active) return;
        PlayerAnalytics current = screen.controller.getPlayerAnalytics();
        bind(current);
        if (force && savedRejected != null) {
            savedRejected = null;
            refreshStatistics();
        }
        PlayerAnalytics.Snapshot shown = current.snapshot();
        showSnapshot(shown);
        List<UnifiedPlayer> roster = screen.controller.analyticsRoster();
        if (roster == null) {
            switch (screen.controller.getLoadState()) {
                case UNAVAILABLE, FAILED -> showHistoryFailure();
                default -> { }
            }
            return;
        }
        if (viewPlayer != null && roster.stream().noneMatch(player -> viewPlayer.equals(player.getUuid()))) {
            roster = new ArrayList<>(roster);
            roster.add(screen.player.snapshot());
        }
        if (force && historyFailed) {
            historyFailed = false;
            renderLayout();
        }
        Async<PlayerAnalytics.Snapshot> work = current.refresh(roster, force, viewPlayer);
        if (work == refreshing) return;
        if (work.isDone()) {
            refreshing = null;
            if (work.failure() != null) showHistoryFailure();
            else if (shown != current.snapshot()) showSnapshot(current.snapshot());
            return;
        }
        refreshing = work;
        UUID player = viewPlayer;
        work.whenComplete((snapshot, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (!hasOwner(current) || !Objects.equals(player, viewPlayer) || work != refreshing) return;
            refreshing = null;
            if (failure != null) {
                showHistoryFailure();
                return;
            }
            showSnapshot(snapshot);
        }));
    }

    private boolean isCurrent(PlayerAnalytics analytics, long ticket) {
        return ticket == request && hasOwner(analytics);
    }

    private boolean hasOwner(PlayerAnalytics analytics) {
        return !screen.disposed() && active && analytics == owner && analytics == screen.controller.getPlayerAnalytics();
    }

    private void showSnapshot(PlayerAnalytics.Snapshot snapshot) {
        if (screen.disposed() || !active) return;
        admitServerStatistics(snapshot);
        if (server()) updateOnlineSummary();
        tables();
    }

    private void admitServerStatistics(PlayerAnalytics.Snapshot snapshot) {
        if (!server() || snapshot.revision() < serverStatsStamp) return;
        serverStatsStamp = snapshot.revision();
        PlayerAnalytics.Statistics next = snapshot.statistics();
        boolean known = next.total() > 0 || next.available() || snapshot.capturedAt() > 0 && !owner.busy();
        if (serverStats.equals(next) && serverStatsKnown == known) return;
        serverStats = next;
        serverStatsKnown = known;
        refreshStatistics();
    }

    private void showHistoryFailure() {
        if (historyFailed) return;
        historyFailed = true;
        renderLayout();
    }

    void active(boolean value) {
        if (active == value) return;
        active = value;
        if (value) {
            PlayerAnalytics current = screen.controller.getPlayerAnalytics();
            boolean retained = current == owner;
            bind(current);
            if (retained && !server()) refreshStatistics();
            restoreActivity();
            tables();
        } else {
            request++;
            refreshing = null;
            timelinePending = null;
            savedPending = null;
            if (statisticPopup != null) statisticPopup.hide();
            if (inspection != null) inspection.hide();
            closeLease(activitySubscription);
            activitySubscription = null;
            closeLease(historyWatch);
            historyWatch = null;
            historyScope = null;
        }
    }

    private void bind(PlayerAnalytics current) {
        if (current != owner) {
            closeLease(activitySubscription);
            activitySubscription = null;
            closeLease(historyWatch);
            historyWatch = null;
            historyScope = null;
            owner = current;
            residentActivity.clear();
            serverStats = PlayerAnalytics.Statistics.empty(0);
            serverStatsStamp = -1;
            serverStatsKnown = false;
            clearReport(false);
        }
        if (active && activitySubscription == null) activitySubscription = current.observe(snapshot -> {
            if (screen.disposed() || !active || current != owner) return;
            showSnapshot(snapshot);
        });
        if (historyWatch == null) syncHistoryWatch();
    }

    private void syncHistoryWatch() {
        if (!active || owner == null) return;
        Set<String> known = timeline == null ? Set.of() : timeline.view().source().catalog().topics().getOrDefault(eventType, Set.of());
        Set<String> topics = !known.isEmpty() ? known : switch (eventType) {
            case "All Activity" -> Set.of("*");
            case "Sessions" -> Set.of("sessions");
            case "CHAT" -> Set.of("chat");
            case "COMMAND" -> Set.of("command");
            case "JOIN", "LEAVE", "JOIN_OBSERVED", "LEAVE_OBSERVED" -> Set.of("state");
            case "FLOW_EXECUTE" -> Set.of("flow");
            case "ADVANCEMENT" -> Set.of("advancement");
            case "DEATH" -> Set.of("combat");
            default -> Set.of(eventType.startsWith("history_type_definition:") ? "custom" : "*");
        };
        try { topics = PlayerHistoryFeed.categories(topics); }
        catch (IllegalArgumentException ignored) { topics = Set.of("*"); }
        HistoryScope next = new HistoryScope(viewPlayer, topics);
        if (historyWatch != null && next.equals(historyScope)) return;
        closeLease(historyWatch);
        historyScope = next;
        historyWatch = screen.controller.watchHistory(viewPlayer, topics);
    }

    private static void closeLease(AutoCloseable lease) {
        if (lease == null) return;
        try { lease.close(); } catch (Exception ignored) { }
    }

    private void renderActivity() {
        summaryOnline = -1;
        if (hasSessions()) {
            renderSummary();
            renderTrend();
            renderRhythm();
        }
        if (server()) {
            renderLeaderboard();
            renderStats();
        }
    }

    private void renderSummary() {
        PlayerAnalytics.Report report = activityReport();
        if (report == null) return;
        if (server()) {
            primary("Active Players", Integer.toString(report.active()), report.newcomers() + " New · " + report.returning() + " Returning");
            primary("Play Time", PlayerDetails.duration(report.playTime()), "");
            updateOnlineSummary();
            setValue(values.get("Sessions"), Integer.toString(report.sessions()));
            metricWidgets.get("Sessions").setName("Sessions · " + PlayerDetails.duration(report.average()) + " Average");
            setValue(values.get("Typical Session"), PlayerDetails.duration(report.median()));
            metricWidgets.get("Typical Session").setName("Typical Session · " + PlayerDetails.duration(report.longest()) + " Longest");
            setValue(values.get("7 Day Retention"), report.eligible() == 0 ? "Unavailable" : Math.round(report.retained() * 100d / report.eligible()) + "%");
        } else {
            primary("player-Play Time", PlayerDetails.duration(report.playTime()), "");
            primary("player-Sessions", Integer.toString(report.sessions()), PlayerDetails.duration(report.average()) + " Average Length");
            primary("player-Longest Session", PlayerDetails.duration(report.longest()), "");
        }
    }

    private void updateOnlineSummary() {
        if (!server() || !hasSessions()) return;
        long online = screen.controller.getOnlinePlayerCount();
        if (online == summaryOnline) return;
        summaryOnline = online;
        primary("Peak Online", Integer.toString(timeline.report().peak()), online + " Online Now");
    }

    private String rangeLabel() { return days == 0 ? "All Time" : days + " Days"; }

    private void renderLeaderboard() {
        PlayerAnalytics.Report report = activityReport();
        if (!server()) return;
        List<PopupWidget.PopupRow> entries = new ArrayList<>();
        String selected = leaderboardMetric.getSelectedItem();
        if (selected == null) selected = "Lifetime Play Time";
        List<String> options = new ArrayList<>();
        if (report == null || hasSessions()) options.addAll(List.of("Play Time", "Sessions"));
        for (PlayerAnalytics.Metric metric : serverStats.metrics()) if (!metric.leaders().isEmpty()) options.add(metric.title().equals("Play Time") ? "Lifetime Play Time" : metric.title());
        if (!options.contains(selected)) options.add(selected);
        if (!leaderboardMetric.getItems().equals(options)) leaderboardMetric.setItems(options, selected);
        leaderboardMetric.setVisible(options.size() > 1);
        rankingHeader.setName(options.size() > 1 ? "Leaders" : "Leaders · " + selected);
        if (report != null && !hasSessions() && serverStats.metrics().stream().noneMatch(metric -> !metric.leaders().isEmpty())) {
            rankingRows = List.of();
            return;
        }
        setValue(rankingPeriod, selected.equals("Play Time") || selected.equals("Sessions") ? rangeLabel() : "All Time");
        entries.add(rankingControls);
        if (selected.equals("Play Time") || selected.equals("Sessions")) {
            if (report != null) {
                Comparator<PlayerAnalytics.Rank> order = selected.equals("Sessions") ? Comparator.comparingInt(PlayerAnalytics.Rank::sessions).reversed().thenComparing(Comparator.comparingLong(PlayerAnalytics.Rank::playTime).reversed())
                        : Comparator.comparingLong(PlayerAnalytics.Rank::playTime).reversed();
                List<PlayerAnalytics.Rank> matching = report.ranks().stream().filter(rank -> matches(rank.name())).sorted(order).toList();
                int place = 0;
                for (PlayerAnalytics.Rank rank : matching.stream().limit(leaderLimit).toList()) {
                    int position = place++;
                    Row row = row("ranking-" + position, (position + 1) + ". " + rank.name(), true);
                    row.widget().setHead(rank.name(), rank.player());
                    row.widget().setDescription(rank.sessions() + " Sessions · Last Seen " + timestamp(rank.lastSeen()));
                    row.widget().setOnClick(() -> screen.selectPlayer(rank.player()));
                    row.value().setLabelParts(List.of(new IconButton.LabelPart(selected.equals("Sessions") ? Integer.toString(rank.sessions()) : PlayerDetails.duration(rank.playTime()), true)));
                    entries.add(row.row());
                }
                if (matching.size() > leaderLimit) entries.add(leaderMoreRow);
                if (matching.isEmpty()) entries.add(row("no-ranks", "No Recorded Player Sessions", false).row());
            } else entries.add(row("loading-leaders", "Loading Player Rankings", false).row());
        } else {
            String metricName = selected.equals("Lifetime Play Time") ? "Play Time" : selected;
            PlayerAnalytics.Metric metric = serverStats.metrics().stream().filter(item -> item.title().equals(metricName)).findFirst().orElse(null);
            if (metric != null) {
                List<PlayerAnalytics.StatRank> matching = metric.leaders().stream().filter(item -> matches(item.name())).toList();
                int place = 0;
                for (PlayerAnalytics.StatRank leader : matching.stream().limit(leaderLimit).toList()) {
                    int position = place++;
                    Row row = row("ranking-" + position, (position + 1) + ". " + leader.name(), true);
                    row.widget().setHead(leader.name(), leader.player());
                    row.widget().setDescription(metric.title() + " · Recorded Lifetime Total");
                    row.widget().setOnClick(() -> screen.selectPlayer(leader.player()));
                    row.value().setLabelParts(List.of(new IconButton.LabelPart(metricValue(leader.value(), metric.unit()), true)));
                    entries.add(row.row());
                }
                if (matching.size() > leaderLimit) entries.add(leaderMoreRow);
                if (matching.isEmpty()) entries.add(row("no-leaders", "No Recorded " + metric.title(), false).row());
            } else entries.add(row("no-leader-data", "Recorded Statistics Unavailable", false).row());
        }
        rankingRows = List.copyOf(entries);
    }

    private static String timestamp(long value) { return value <= 0 ? "Unknown" : TIME.format(Instant.ofEpochMilli(value)); }

    private void renderTrend() {
        PlayerAnalytics.Report report = activityReport();
        if (report == null) return;
        List<PlayerAnalytics.Day> days = report.days();
        String population = server() ? "Server" : PlayerDetails.name(screen.player);
        boolean changed = !days.equals(trendDays) || !population.equals(trendPopulation);
        if (changed) {
            dayDetails.clear();
            for (PlayerAnalytics.Day item : days) {
                PlayerAnalytics.DayDetails detail = item.details();
                List<LineGraphWidget.Detail> rows = detail.leaders().stream().map(rank -> new LineGraphWidget.Detail(Identifier.icon("steve.png"),
                        rank.name() + " · " + PlayerDetails.duration(rank.playTime()), false, () -> screen.playerFace(rank.player()))).toList();
                String period = detail.first() <= 0 ? "No Time Range" : HOUR.format(Instant.ofEpochMilli(detail.first())) + " – " + HOUR.format(Instant.ofEpochMilli(detail.last()));
                dayDetails.put(item.start(), new LineGraphWidget.Breakdown(DATE.format(Instant.ofEpochMilli(item.start())), PlayerDetails.duration(item.playTime()),
                        period, detail.sessions() + " Session" + (detail.sessions() == 1 ? "" : "s"),
                        server() ? item.players() + " Players · " + item.joins() + " Joins · Peak " + item.peak() : "Recorded Sessions For " + population, rows));
            }
            trendDays = days;
            trendPopulation = population;
        }
        if (changed || trendMetricIndex != metricIndex) {
            renderTrendValues(days, population);
            trendMetricIndex = metricIndex;
        }
        trend.setSelectedKey(day == 0 ? "" : Long.toString(day));
        clearDay.setActive(day != 0);
        clearDay.setHint(day == 0 ? "No Day Filter" : "Clear " + DATE.format(Instant.ofEpochMilli(day)));
    }

    private void renderTrendValues(List<PlayerAnalytics.Day> days, String population) {
        String title = List.of("Daily Play Time", "Active Players", "Player Joins", "Peak Online", "Daily Sessions").get(metricIndex);
        trend.setTitle(title);
        trend.setValueFormatter(metricIndex == 0 ? PlayerDashboard::axisTime : value -> Long.toString(Math.round(value)));
        double peak = days.stream().mapToDouble(item -> switch (metricIndex) { case 1 -> item.players(); case 2 -> item.joins(); case 3 -> item.peak(); case 4 -> item.details().sessions(); default -> 0; }).max().orElse(0);
        trend.setMaximum(metricIndex == 0 ? timeMaximum(days.stream().mapToLong(PlayerAnalytics.Day::playTime).max().orElse(0)) : Math.max(2, Math.ceil(peak * 1.1 / 2) * 2));
        trend.setSummary((this.days == 0 ? "Last 90 Days" : rangeLabel()) + " · " + population);
        trend.setPoints(days.stream().map(item -> new LineGraphWidget.Point(Long.toString(item.start()),
                DAY_LABEL.format(Instant.ofEpochMilli(item.start())),
                switch (metricIndex) { case 0 -> item.playTime(); case 1 -> item.players(); case 2 -> item.joins(); case 4 -> item.details().sessions(); default -> item.peak(); },
                DATE.format(Instant.ofEpochMilli(item.start())) + "\n" + PlayerDetails.duration(item.playTime()) + " Play Time\n"
                        + (server() ? item.players() + " Players · " + item.joins() + " Joins · Peak " + item.peak() : item.details().sessions() + " Recorded Sessions") + "\nClick To Filter Timeline", dayDetails.get(item.start()))).toList());
    }

    private void selectDay(long value) {
        day = value == day ? 0 : value;
        sessionLimit = 40;
        renderTrend();
        tables();
    }

    private void renderRhythm() {
        PlayerAnalytics.Report report = activityReport();
        if (report == null) return;
        List<List<PlayerAnalytics.TimeRank>> leadersByPeriod = rhythmIndex == 0 ? report.hourLeaders() : report.weekdayLeaders();
        RhythmInput input = new RhythmInput(rhythmIndex, rangeLabel(), server(), report.hours(), leadersByPeriod);
        if (input.equals(rhythmInput)) return;
        rhythmInput = input;
        List<LineGraphWidget.Point> points = new ArrayList<>();
        String[] names = {"Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};
        int count = rhythmIndex == 0 ? 24 : 7;
        long busiest = -1;
        String favorite = "No Recorded Activity";
        for (int index = 0; index < count; index++) {
            long total = 0;
            for (int other = 0; other < (rhythmIndex == 0 ? 7 : 24); other++) total += report.hours().get(rhythmIndex == 0 ? other * 24 + index : index * 24 + other);
            String name = rhythmIndex == 0 ? String.format(Locale.ROOT, "%02d:00", index) : names[index];
            if (total > busiest) { busiest = total; favorite = name; }
            List<PlayerAnalytics.TimeRank> leaders = leadersByPeriod.get(index);
            List<LineGraphWidget.Detail> rows = leaders.stream().map(rank -> new LineGraphWidget.Detail(Identifier.icon("steve.png"),
                    rank.name() + " · " + PlayerDetails.duration(rank.playTime()), false, () -> screen.playerFace(rank.player()))).toList();
            points.add(new LineGraphWidget.Point(Integer.toString(index), rhythmIndex == 0 ? Integer.toString(index) : name.substring(0, 3), total,
                    name + "\n" + PlayerDetails.duration(total) + " Combined Player Time",
                    new LineGraphWidget.Breakdown(name, PlayerDetails.duration(total), "Local Time", rangeLabel(),
                            server() ? "Combined Player Time" : "Recorded Player Time", rows)));
        }
        rhythm.setTitle(rhythmIndex == 0 ? "Activity By Hour" : "Activity By Weekday");
        rhythm.setPoints(points);
        rhythm.setSummary(busiest > 0 ? "Busiest · " + favorite : "Local Time");
        rhythm.setMaximum(timeMaximum(Math.max(0, busiest)));
    }

    private static String axisTime(double milliseconds) {
        long seconds = Math.round(milliseconds / 1000);
        if (seconds < 60) return seconds + "s";
        if (seconds < 3600) return seconds / 60 + "m";
        return seconds % 3600 == 0 ? seconds / 3600 + "h" : String.format(Locale.ROOT, "%.1fh", seconds / 3600d);
    }

    private static long timeMaximum(long peak) {
        if (peak <= 0) return 60_000;
        long step = peak >= 21_600_000 ? 3_600_000 : peak >= 3_600_000 ? 1_800_000 : peak >= 900_000 ? 300_000 : peak >= 60_000 ? 60_000 : 10_000;
        long padded = peak + Math.max(1_000, peak / 12);
        return Math.max(step, (padded + step - 1) / step * step);
    }

    private record ActivityScope(UUID player, int days, ZoneId zone) {}

    private record TimelineInput(ActivityScope scope, PlayerAnalytics.Snapshot snapshot, PlayerActivityFeed.Filter filter) {
        boolean matches(TimelineInput other) {
            return other != null && scope.equals(other.scope) && snapshot.revision() == other.snapshot.revision() && filter.equals(other.filter);
        }
    }

    private record TimelineData(ActivityScope scope, long revision, boolean partial, PlayerActivityFeed.Filter filter,
                                PlayerAnalytics.Report report, PlayerActivityFeed.View view) {
        boolean matches(TimelineInput input) {
            return scope.equals(input.scope()) && revision == input.snapshot().revision() && filter.equals(input.filter());
        }
    }
    private record ResidentActivity(TimelineData data, String selection) {}
    private record TimelineResult(TimelineData data, TimelineWidget.EventUpdate update, boolean reordered) {}
    private record ActivityAnchor(PopupWidget.PopupRow row, int offset, String latest, boolean follow) {}

    private ActivityScope activityScope() { return new ActivityScope(viewPlayer, days, ZoneId.systemDefault()); }

    private PlayerAnalytics.Report activityReport() { return timeline == null ? null : timeline.report(); }

    private PlayerActivityFeed.Filter timelineFilter() { return new PlayerActivityFeed.Filter(day, query, eventType, activityQuery); }

    private void rememberActivity() {
        if (timeline == null) return;
        residentActivity.put(timeline.scope(), new ResidentActivity(timeline, activity.selectedId()));
        if (residentActivity.size() > RESIDENT_SCOPES) {
            var entries = residentActivity.entrySet().iterator();
            entries.next();
            entries.remove();
        }
    }

    private boolean restoreActivity() {
        if (!active || timeline != null) return false;
        ResidentActivity resident = residentActivity.get(activityScope());
        if (resident == null) return false;
        timelinePrepared = resident.data();
        if (!resident.data().filter().equals(timelineFilter())) return false;
        TimelineWidget.EventUpdate update = TimelineWidget.prepareSeries(activity.eventSeries(), resident.data().view(), false);
        showTimeline(new TimelineResult(resident.data(), update, true), null, resident.selection());
        return true;
    }

    private void tables() {
        if (!active || owner == null) return;
        PlayerAnalytics.Snapshot settled = owner.historySnapshot(viewPlayer);
        if (settled == null) return;
        TimelineInput input = new TimelineInput(activityScope(), settled, timelineFilter());
        boolean shown = timeline != null && timeline.matches(input);
        if (shown || timelineRequest == request && input.matches(timelineWorking)) {
            timelinePending = null;
            return;
        }
        timelinePending = input;
        projectTimeline();
    }

    private void projectTimeline() {
        if (timelineWorking != null || timelinePending == null) return;
        TimelineInput input = timelinePending;
        timelinePending = null;
        TimelineData previous = timeline;
        TimelineData prepared = timelinePrepared == null ? previous : timelinePrepared;
        timelineWorking = input;
        long ticket = request;
        timelineRequest = ticket;
        PlayerAnalytics current = owner;
        TimelineWidget.EventSeries series = activity.eventSeries();
        boolean reuseReport = prepared != null && input.scope().equals(prepared.scope()) && input.snapshot().revision() == prepared.revision();
        Async<PlayerAnalytics.Report> reportWork = reuseReport ? Async.completed(prepared.report()) : current.report(input.snapshot(), input.scope().player(), input.scope().days());
        reportWork.thenCompose(report -> AsyncTools.supply(TaskSchedulers.current(), () -> buildTimeline(input, report, previous, prepared, series)))
                .whenComplete((result, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
                    timelineWorking = null;
                    if (isCurrent(current, ticket)) {
                        if (failure == null) timelinePrepared = result.data();
                        if (previous != timeline) tables();
                        else if (input.filter().equals(timelineFilter())) {
                            if (failure == null) {
                                ResidentActivity resident = previous == null ? residentActivity.get(input.scope()) : null;
                                showTimeline(result, previous, resident == null ? null : resident.selection());
                            } else showHistoryFailure();
                        }
                    }
                    projectTimeline();
                }));
    }

    private static TimelineResult buildTimeline(TimelineInput input, PlayerAnalytics.Report report, TimelineData previous,
                                                TimelineData prepared, TimelineWidget.EventSeries series) {
        PlayerActivityFeed.View prior = previous == null ? null : previous.view();
        PlayerActivityFeed.View reusable = prepared == null ? prior : prepared.view();
        PlayerActivityFeed.Source source = PlayerActivityFeed.source(report, reusable == null ? null : reusable.source());
        PlayerActivityFeed.View view = PlayerActivityFeed.view(source, input.filter(), report.until(), reusable);
        boolean sameOrder = view.sameOrder(prior);
        TimelineWidget.EventUpdate update = view == prior ? null : TimelineWidget.prepareSeries(series, view, sameOrder);
        return new TimelineResult(new TimelineData(input.scope(), input.snapshot().revision(), input.snapshot().partial(), input.filter(), report, view), update, !sameOrder);
    }

    private void showTimeline(TimelineResult result, TimelineData previous, String selection) {
        TimelineData next = result.data();
        ActivityAnchor anchor = null;
        if (result.reordered() && previous != null && detailedActivity && next.filter().equals(previous.filter())) {
            Row visible = visibleActivityRow();
            if (visible != null) {
                boolean follow = activity.followingLatest() && previous.view().size() > 0 && visible == rows.get("timeline-" + previous.view().id(previous.view().size() - 1))
                        && Math.abs(container.scrollController().target() - container.scrollController().offset()) < 2;
                anchor = new ActivityAnchor(visible.row(), history.rowOffset(visible.row()), activity.latestId(), follow);
            }
        }
        timeline = next;
        boolean recovering = historyFailed;
        historyFailed = false;
        boolean activityChanged = previous == null || next.report() != previous.report();
        if (activityChanged) renderActivity();
        if (previous == null || next.view().source().catalog() != previous.view().source().catalog() || !Objects.equals(eventFilter.getSelectedItem(), eventType)) updateEventFilter();
        if (result.update() != null) activity.setView(next.view(), result.update(), selection);
        if (result.reordered()) retireActivityRows();
        syncHistoryWatch();
        if (result.update() != null) renderTimeline(anchor);
        else {
            updateTimelineBadge();
            if (activityChanged || recovering) renderLayout();
            else updateActivityBadge();
        }
    }

    private void updateEventFilter() {
        PlayerActivityFeed.Catalog catalog = timeline.view().source().catalog();
        Map<String, String> labels = new LinkedHashMap<>(catalog.labels());
        if (!labels.containsKey(eventType) && eventLabels.containsKey(eventType)) labels.put(eventType, eventLabels.get(eventType));
        boolean labelsChanged = !eventLabels.equals(labels);
        eventLabels.clear();
        eventLabels.putAll(labels);
        List<String> types = new ArrayList<>(List.of("All Activity", "Sessions"));
        types.addAll(catalog.types());
        if (!types.contains(eventType)) types.add(eventType);
        if (labelsChanged || !eventFilter.getItems().equals(types) || !Objects.equals(eventFilter.getSelectedItem(), eventType)) eventFilter.setItems(types, eventType);
    }

    private void renderTimeline(ActivityAnchor anchor) {
        if (timeline == null) return;
        PlayerActivityFeed.View feed = timeline.view();
        List<PopupWidget.PopupRow> entries = new ArrayList<>();
        entries.add(timelineControls);
        entries.addAll(activity.rows());
        activityDetails.setSelected(detailedActivity);
        activityDetails.setHint(detailedActivity ? "Hide Activity List" : "Show Activity List");
        if (detailedActivity) {
            String previous = "";
            int earliest = Math.max(0, feed.size() - sessionLimit);
            for (int index = feed.size() - 1; index >= earliest; index--) {
                PlayerActivityFeed.Entry item = feed.entry(index);
                String date = DATE.format(Instant.ofEpochMilli(item.time()));
                String key = "timeline-" + item.id();
                Row entry = row(key, item.title(feed.until()), false);
                entry.widget().setDescription(item.description(ACTIVITY_TIME));
                entry.widget().setHint(item.details());
                entry.widget().setHead(item.name(), item.player());
                entry.widget().setOnClick(() -> activity.select(item.id()));
                entry.row().setLabel(date.equals(previous) ? "" : date);
                entries.add(entry.row());
                previous = date;
            }
            if (feed.size() > sessionLimit) {
                sessionMore.setMessage("Load More · " + (feed.size() - sessionLimit) + " Remaining");
                entries.add(sessionMoreRow);
            }
        }
        updateTimelineBadge();
        history.setRows(entries);
        renderLayout();
        if (anchor != null) {
            if (anchor.follow() && !Objects.equals(anchor.latest(), activity.latestId()) && feed.size() > 0) {
                Row newest = rows.get("timeline-" + feed.id(feed.size() - 1));
                if (newest != null) {
                    float top = history.getY() + history.rowOffset(newest.row()) - container.getContentTop() + container.scrollController().offset();
                    container.scrollController().reveal(top, top + history.rowHeight(newest.row()));
                }
            } else {
                int offset = history.rowOffset(anchor.row());
                if (offset >= 0) {
                    float shift = offset - anchor.offset();
                    float target = container.scrollController().target() + shift;
                    container.scrollController().setOffset(container.scrollController().offset() + shift);
                    container.scrollController().setTarget(target);
                }
            }
        }
    }

    private void updateTimelineBadge() {
        long shownDay = timeline.filter().day();
        history.setTitleBadge((shownDay == 0 ? "" : DATE.format(Instant.ofEpochMilli(shownDay)) + " · ") + timeline.view().size() + " Records"
                + (timeline.partial() ? " · Partial History" : ""));
    }

    private Row visibleActivityRow() {
        int top = container.getContentTop();
        int bottom = top + container.getContentHeight();
        PlayerActivityFeed.View feed = timeline.view();
        int earliest = Math.max(0, feed.size() - sessionLimit);
        for (int index = feed.size() - 1; index >= earliest; index--) {
            Row row = rows.get("timeline-" + feed.id(index));
            if (row == null) continue;
            int offset = history.rowOffset(row.row());
            int y = history.getY() + offset;
            if (offset >= 0 && y + history.rowHeight(row.row()) > top && y < bottom) return row;
        }
        return null;
    }

    private String eventLabel(String type) {
        String label = eventLabels.get(type);
        if (label != null) return label;
        return type.startsWith("history_type_definition:") ? "History Type" : PlayerDetails.label(type);
    }

    private void retireActivityRows() {
        rows.entrySet().removeIf(entry -> {
            if (!entry.getKey().startsWith("timeline-") || activity.contains(entry.getKey().substring("timeline-".length()))) return false;
            entry.getValue().widget().setHead(null, null);
            entry.getValue().widget().setOnClick(null);
            return true;
        });
    }

    private boolean matches(String text) { return query.isBlank() || text.toLowerCase(Locale.ROOT).contains(query); }

    private void refreshStatistics() {
        if (!active) return;
        if (server()) renderLeaderboard();
        else requestSavedStatistics();
        renderStats();
        fit(statistics);
        container.updateWidgetPositions();
    }

    private PlayerSavedStatistics.Request savedRequest() {
        if (!active || server() || playerData == null || !viewPlayer.equals(playerData.player().getUuid()) || !playerData.supports(PlayerSection.STATS)) return null;
        PlayerData data = playerData.playerData();
        if (data == null) return null;
        List<PlayerStatistic> values = data.flattenedStatistics();
        var input = new PlayerSavedStatistics.Input(viewPlayer, values == null ? List.of() : values, data.statistics());
        return new PlayerSavedStatistics.Request(input, query, statisticDetailsOpen());
    }

    private void requestSavedStatistics() {
        PlayerSavedStatistics.Request requested = savedRequest();
        if (requested == null || requested.matches(savedWorking) || requested.matches(savedRejected) || savedView != null && savedView.matches(requested)) {
            savedPending = null;
            return;
        }
        savedPending = requested;
        prepareSavedStatistics();
    }

    private void prepareSavedStatistics() {
        if (savedWorking != null || savedPending == null) return;
        PlayerSavedStatistics.Request requested = savedPending;
        savedPending = null;
        savedWorking = requested;
        PlayerSavedStatistics.Data source = savedSource;
        PlayerSavedStatistics.View previous = savedView;
        AsyncTools.supply(TaskSchedulers.current(), () -> PlayerSavedStatistics.project(requested, source, previous))
                .whenComplete((prepared, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
                    savedWorking = null;
                    PlayerSavedStatistics.Request wanted = savedRequest();
                    if (wanted != null && wanted.input().matches(requested.input())) {
                        if (failure == null) savedSource = prepared.data();
                        if (wanted.matches(requested)) {
                            if (failure == null) {
                                savedView = prepared;
                                savedRejected = null;
                            } else savedRejected = requested;
                            refreshStatistics();
                        }
                    }
                    prepareSavedStatistics();
                }));
    }

    private void renderStats() {
        List<PopupWidget.PopupRow> entries = new ArrayList<>();
        if (server()) {
            renderServerStats(entries);
            entries.addAll(rankingRows);
        } else renderSavedStats(entries);
        statsMore.setActive(server() || statisticsAvailable);
        statistics.setRows(entries);
        if (statisticDetailsOpen()) renderStatisticPopup();
    }

    private boolean statisticDetailsOpen() {
        return statisticPopup != null && statisticPopup.isVisible() && statisticPopup.isActive();
    }

    private void renderSavedStats(List<PopupWidget.PopupRow> entries) {
        PlayerSavedStatistics.Request requested = savedRequest();
        PlayerSectionState<?> state = playerData == null ? null : playerData.section(PlayerSection.STATS);
        boolean queued = requested != null && !requested.matches(savedRejected) && (savedView == null || !requested.input().matches(savedView.data().input));
        statisticsAvailable = requested != null && savedView != null && savedView.data().available;
        if (!statisticsAvailable) {
            boolean loading = state == null || state.status() == PlayerSectionState.Status.LOADING || queued;
            statistics.setTitleBadge("All Time");
            Row notice = row("no-stats", loading ? "Loading Saved Statistics" : "Saved Statistics Unavailable", false);
            notice.widget().setDescription(loading ? "Waiting For This Player's Saved Totals" : "This Server Has Not Provided Saved Player Statistics");
            entries.add(notice.row());
            return;
        }
        if (lifetimeSource != savedView.data()) {
            lifetimeSource = savedView.data();
            lifetime(savedView.data().totals);
        }
        entries.addAll(statMetrics);
        renderBreakdown();
        if (!breakdown.points().isEmpty()) entries.add(breakdownRow);
        statistics.setTitleBadge(updated("All Time", state.updatedAt()) + (queued || state.status() == PlayerSectionState.Status.LOADING ? " · Refreshing"
                : state.status() == PlayerSectionState.Status.STALE ? " · Out Of Date" : ""));
    }

    private void renderServerStats(List<PopupWidget.PopupRow> entries) {
        statistics.setTitleBadge(updated("All Time", serverStats.capturedAt()) + (serverStats.partial() ? " · Partial" : ""));
        if (!serverStats.available()) {
            coverage.setName(serverStatsKnown ? "Saved Statistics Unavailable" : "Loading Saved Statistics");
            coverage.setDescription(serverStatsKnown ? "This Server Has Not Provided Saved Player Statistics" : "Waiting For Player Statistics");
            entries.add(coverageRow);
            return;
        }
        if (lifetimeSource != serverStats) {
            lifetimeSource = serverStats;
            for (IconButton value : lifetime.values()) setValue(value, "Unavailable");
            for (PlayerAnalytics.Metric metric : serverStats.metrics()) {
                String name = metric.title().equals("Play Time") ? "Time Played" : metric.title();
                IconButton total = lifetime.get(name);
                if (total != null) setValue(total, metricValue(metric.total(), metric.unit()));
            }
        }
        entries.addAll(statMetrics);
    }

    private void openStatistics() {
        if (server()) { inspectStatistics(); return; }
        if (!statisticsAvailable) return;
        if (inspection != null) inspection.hide();
        if (statisticPopup == null) {
            statisticPopup = new PopupWidget.Builder("Player Statistics").width(440).setResizable(false).setExpandWithDropdowns(true)
                    .virtualizeRows(true).padding(5).rowGap(3).build();
            statisticPopup.setOwnerScreen(screen);
        }
        statisticPopup.show();
        requestSavedStatistics();
        renderStatisticPopup();
    }

    private void renderStatisticPopup() {
        statisticPopup.setTitle(PlayerDetails.name(screen.player) + " · Statistics");
        statisticPopup.setTitleBadge(playerData == null ? "All Time" : updated("All Time", playerData.section(PlayerSection.STATS).updatedAt()));
        List<PopupWidget.PopupRow> entries = new ArrayList<>();
        PlayerSavedStatistics.Request requested = savedRequest();
        if (requested == null || savedView == null || !savedView.matches(requested) || savedView.details() == null) {
            String title = requested == null || requested.matches(savedRejected) ? "Saved Statistics Unavailable" : "Loading Saved Statistics";
            entries.add(row("statistics-details-status", title, false).row());
        } else {
            List<PlayerSavedStatistics.Detail> filtered = savedView.details();
            int shown = Math.min(statsLimit, filtered.size());
            for (int position = 0; position < shown; position++) {
                PlayerSavedStatistics.Detail value = filtered.get(position);
                Row item = row("statistic-" + position, value.name(), true, 18);
                setValue(item.value(), statValue(value.stat()));
                entries.add(item.row());
            }
            if (filtered.size() > statsLimit) {
                Row more = row("more-statistics", "More Statistics", false);
                more.widget().setOnClick(() -> { statsLimit += 40; renderStatisticPopup(); });
                entries.add(more.row());
            }
            if (entries.isEmpty()) entries.add(row("no-stat-match", query.isBlank() ? "No Recorded Statistics" : "No Matching Statistics", false).row());
        }
        statisticPopup.setRows(entries);
        statisticPopup.fitContentHeight(Math.max(100, screen.height - 60));
    }

    private static String metricValue(long value, PlayerAnalytics.Unit unit) {
        return switch (unit) {
            case TICKS -> PlayerDetails.duration(Math.min(value, Long.MAX_VALUE / 50) * 50);
            case CENTIMETERS -> distance(value);
            case COUNT -> String.format(Locale.ROOT, "%,d", value);
        };
    }

    private void lifetime(PlayerSavedStatistics.Totals totals) {
        setValue(lifetime.get("Deaths"), Long.toString(totals.deaths()));
        setValue(lifetime.get("Player Kills"), Long.toString(totals.kills()));
        setValue(lifetime.get("Mob Kills"), Long.toString(totals.mobs()));
        setValue(lifetime.get("Blocks Mined"), String.format(Locale.ROOT, "%,d", totals.mined()));
        setValue(lifetime.get("Distance Travelled"), distance(totals.distance()));
        setValue(lifetime.get("Time Played"), metricValue(totals.played(), PlayerAnalytics.Unit.TICKS));
    }

    private static String statValue(Stat stat) {
        if (stat.category().equals("minecraft:custom")) {
            if (stat.id().endsWith("_one_cm")) return distance(stat.value());
            if (Set.of("minecraft:play_time", "minecraft:play_one_minute", "minecraft:total_world_time", "minecraft:time_since_death", "minecraft:time_since_rest", "minecraft:sneak_time").contains(stat.id())) return metricValue(stat.value(), PlayerAnalytics.Unit.TICKS);
            if (stat.id().startsWith("minecraft:damage_")) return String.format(Locale.ROOT, "%.1f Health", stat.value() / 10d);
        }
        return String.format(Locale.ROOT, "%,d", stat.value());
    }

    private static String distance(long centimeters) {
        double meters = centimeters / 100d;
        return meters >= 1000 ? String.format(Locale.ROOT, "%.2f km", meters / 1000) : String.format(Locale.ROOT, "%.1f m", meters);
    }

    DropDownWidget<Integer> rangeControl() { return range; }
    String searchText() { return searchText; }

    private void renderBreakdown() {
        Map<String, List<Stat>> groups = savedView.breakdowns();
        List<String> options = List.of("Blocks Mined", "Items Crafted", "Mobs Killed", "Items Used").stream()
                .filter(name -> groups.containsKey(category(name))).toList();
        String selected = statisticMetric.getSelectedItem();
        if (!options.isEmpty() && !options.contains(selected)) selected = options.getFirst();
        List<Stat> items = groups.getOrDefault(category(selected), List.of());
        if (items == breakdownItems && Objects.equals(selected, breakdownMetric) && (options.isEmpty() || statisticMetric.getItems().equals(options))) return;
        if (!options.isEmpty() && (!statisticMetric.getItems().equals(options) || !Objects.equals(statisticMetric.getSelectedItem(), selected))) {
            statisticMetric.setItems(options, selected);
        }
        if (options.size() > 1) statisticMetric.setWidth(112);
        breakdown.setHeaderWidget(options.size() > 1 ? statisticMetric : null);
        String title = selected == null ? "Blocks Mined" : selected;
        breakdown.setTitle(title);
        breakdown.setSummary("Top " + items.size() + " · All Time");
        breakdown.setPoints(items.stream().map(value -> {
            String label = PlayerDetails.label(value.id());
            String amount = statValue(value);
            return new LineGraphWidget.Point(value.key(), label, value.value(), label + "\n" + amount + " " + title,
                    new LineGraphWidget.Breakdown(label, amount, title, "All Time", "Saved Player Statistics", List.of()),
                    value.category().equals("minecraft:killed") ? LineGraphWidget.Visual.entity(value.id()) : LineGraphWidget.Visual.item(value.id()));
        }).toList());
        breakdownItems = items;
        breakdownMetric = selected;
    }

    private static String category(String name) {
        if (name == null) return "minecraft:mined";
        return switch (name) {
            case "Items Crafted" -> "minecraft:crafted";
            case "Mobs Killed" -> "minecraft:killed";
            case "Items Used" -> "minecraft:used";
            default -> "minecraft:mined";
        };
    }

    private boolean hasSessions() { return timeline != null && !timeline.report().visits().isEmpty(); }

    private void updateActivityBadge() {
        PlayerAnalytics.Report report = activityReport();
        overview.setTitleBadge(updated(rangeLabel(), report == null ? 0 : report.until()) + (timeline != null && timeline.partial() ? " · Observed Time" : ""));
    }

    private void renderLayout() {
        boolean sessions = hasSessions();
        boolean timelineVisible = timeline != null;
        boolean needsPlacement = sessions && !overview.isVisible() || timelineVisible && !history.isVisible();
        overview.setVisible(sessions);
        updateActivityBadge();
        if (sessions) overview.setRows(server() ? serverOverviewRows : playerOverviewRows);
        historyNotice.setVisible(historyFailed || !timelineVisible);
        historyNotice.setName(historyFailed ? "Activity History Unavailable" : "Loading Activity");
        historyNotice.setDescription(historyFailed ? "Click To Refresh Activity History" : "Recorded Sessions And Events Appear Here");
        historyNotice.setOnClick(historyFailed ? () -> refresh(true) : null);
        history.setVisible(timelineVisible);
        charts.setVisible(sessions);
        if (!active) return;
        if (needsPlacement) container.updateWidgetPositions();
        fitSections();
    }

    void resize() {
        if (!active) return;
        container.updateWidgetPositions();
        fitSections();
    }

    private void fitSections() {
        fit(overview);
        fit(history);
        fit(statistics);
        container.updateWidgetPositions();
    }

    private static void fit(PopupWidget section) {
        if (!section.isVisible()) return;
        int collapsedHeight = section.getHeight();
        section.fitContentHeight();
        if (section.isCollapsed) {
            section.setHeight(collapsedHeight);
            section.snapAnimatedHeight();
        }
    }

    void close() {
        active(false);
        if (inspection != null) inspection.hide();
        if (statisticPopup != null) statisticPopup.hide();
        activity.resetSelection();
        activity.close();
        residentActivity.clear();
        for (Row entry : rows.values()) entry.widget().setHead(null, null);
        rows.clear();
    }

    private Row row(String key, String name, boolean withValue) {
        return row(key, name, withValue, 30);
    }

    private Row row(String key, String name, boolean withValue, int height) {
        Row row = rows.computeIfAbsent(key, ignored -> {
            PlayerHeadButton widget = new PlayerHeadButton(name, List.of(), null);
            widget.headerPadding(6);
            widget.iconPadding = 6;
            widget.setHeight(height);
            IconButton value = null;
            if (withValue) {
                value = new IconButton.Builder().label("").transparent(true).autoWidthOnTextChange(true).animateElevation(false).active(false).size(90, 14).build();
                widget.addMountedWidget(value);
            }
            return new Row(widget, value, new PopupWidget.PopupRow.Builder("", widget).minHeight(height).build());
        });
        row.widget().setName(name);
        return row;
    }

    private static String updated(String scope, long time) {
        return scope + (time > 0 ? " · Updated " + timestamp(time) : "");
    }

    private void inspectStatistics() {
        PlayerAnalytics.Report report = activityReport();
        List<PopupWidget.PopupRow> entries = new ArrayList<>();
        entries.add(fact("statistics-updated", "Updated", timestamp(serverStats.capturedAt())));
        if (serverStats.stale() > 0) entries.add(fact("statistics-stale", "Awaiting Refresh", Integer.toString(serverStats.stale())));
        if (serverStats.failed() > 0) entries.add(fact("statistics-failed", "Could Not Be Read", Integer.toString(serverStats.failed())));
        if (serverStats.partial()) entries.add(row("statistics-partial", "Some Saved Statistics Are Unavailable", false, 18).row());
        if (report != null) {
            Row retention = row("statistics-retention", "7 Day Retention", false);
            retention.widget().setDescription("Players Who Return At Least Seven Days After Their First Visit");
            entries.add(retention.row());
            entries.add(fact("statistics-eligible", "Eligible Players", Integer.toString(report.eligible())));
            entries.add(fact("statistics-returned", "Returned Players", Integer.toString(report.retained())));
        }
        inspect("Statistics Details", entries);
    }

    private PopupWidget.PopupRow fact(String key, String name, String value) {
        Row entry = row("inspection-" + key, name, true, 18);
        setValue(entry.value(), value);
        return entry.row();
    }

    private void inspect(String title, List<PopupWidget.PopupRow> entries) {
        if (statisticPopup != null) statisticPopup.hide();
        if (inspection == null) {
            inspection = new PopupWidget.Builder(title).width(400).setResizable(false).padding(5).rowGap(4).build();
            inspection.setOwnerScreen(screen);
        }
        inspection.setTitle(title);
        inspection.setRows(entries);
        inspection.fitContentHeight(Math.max(100, screen.height - 60));
        inspection.show();
    }

    private static PopupWidget section(String title) {
        return new PopupWidget.Builder(title).pos(0, 0).setAntiOutOfBound(false).setResizable(false).setExpandWithDropdowns(true).virtualizeRows(true)
                .enableCollapseOnClose(true).padding(5).rowGap(4).build();
    }
    private static IconButton more(String label, Runnable action) { return new IconButton.Builder().label(label).size(120, 18).animateElevation(false).onClick(action).build(); }
    private record Row(PlayerHeadButton widget, IconButton value, PopupWidget.PopupRow row) {}
}
