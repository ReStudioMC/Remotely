package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.player.management.PlayerAnalytics;
import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import redxax.oxy.remotely.data.player.management.PlayerSectionState;
import restudio.resync.player.PlayerHistoryFeed;
import restudio.rebase.minecraft.player.PlayerData;
import restudio.rebase.minecraft.player.PlayerStatistic;
import redxax.oxy.remotely.ui.widgets.management.PlayerHeadButton;
import redxax.oxy.remotely.ui.widgets.management.PlayerDetails;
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
import restudio.rescreen.ui.widgets.TitledRowWidget;

import restudio.rescreen.util.Identifier;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class PlayerDashboard {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("EEE, MMM d").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter DAY_LABEL = DateTimeFormatter.ofPattern("MM-dd").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("h:mm a").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter ACTIVITY_TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter ACTIVITY_DATE = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss").withZone(ZoneId.systemDefault());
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
    private PlayerAnalytics.Report report;
    private PlayerAnalytics.Snapshot pendingSnapshot;
    private PlayerAnalytics.Snapshot reportingSnapshot;
    private Async<PlayerAnalytics.Snapshot> refreshing;
    private List<PlayerAnalytics.Day> trendDays;
    private int trendMetricIndex = -1;
    private String trendPopulation;
    private record RhythmInput(int metric, String range, boolean server, List<Long> hours, List<List<PlayerAnalytics.TimeRank>> leaders) {}
    private RhythmInput rhythmInput;
    private List<PlayerAnalytics.Session> timelineVisits;
    private List<PlayerAnalytics.Event> timelineEvents;
    private List<String> timelineEventTypes = List.of();
    private long timelineUntil;
    private List<Feed> timeline = List.of();
    private long timelineDay;
    private String timelineQuery;
    private String timelineType;
    private String timelineSearchStamp;
    private String activityQuery = "";
    private boolean historyFailed;
    private final Map<Long, LineGraphWidget.Breakdown> dayDetails = new LinkedHashMap<>();
    private PlayerManagementSnapshot playerData;
    private List<PlayerStatistic> statSource;
    private List<Stat> recordedStats = List.of();
    private List<Stat> filteredStats = List.of();
    private List<Stat> breakdownSource;
    private String breakdownQuery;
    private String breakdownMetric;
    private boolean statisticsAvailable;
    private PopupWidget statisticPopup;
    private PopupWidget inspection;
    private String statQuery = "";
    private UUID statPlayer;
    private boolean lifetimeServer;
    private long reportStamp = -1;
    private long summaryOnline = -1;
    private long request;
    private int days = 30;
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
                .animateElevation(false).onClick(() -> { detailedActivity = !detailedActivity; tables(); }).build();
        viewPlayer = screen.player.getUuid();
        range = new DropDownWidget.Builder<>(List.of(7, 30, 90, 0)).selectedItem(30).displayFunction(value -> value == 0 ? "All Time" : value + " Days")
                .size(84, 18).animateElevation(false).onSelectionChanged(value -> { days = value; invalidate(); }).build();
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
        sessionMore = more("Load More", () -> { sessionLimit += 40; tables(); });
        statistics.addTitleAction("Details", this::openStatistics, PopupWidget.TitleActionRole.SECONDARY);
        statsMore = statistics.getTitleActions().getFirst();
        leaderMore = more("More Players", () -> { leaderLimit += 5; renderLeaderboard(); renderStats(); });
        leaderboardMetric = new DropDownWidget.Builder<>(List.of("Play Time", "Sessions", "Lifetime Play Time", "Mob Kills", "Player Kills", "Deaths", "Blocks Mined", "Items Crafted", "Distance Travelled", "Jumps"))
                .selectedItem("Lifetime Play Time").size(112, 14).animateElevation(false).onSelectionChanged(value -> { leaderLimit = 5; renderLeaderboard(); renderStats(); }).build();
        statisticMetric = new DropDownWidget.Builder<>(List.of("Blocks Mined", "Items Crafted", "Mobs Killed", "Items Used"))
                .size(112, 14).animateElevation(false).onSelectionChanged(value -> renderStats()).build();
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
        views.put(viewPlayer, new View(days, metricIndex, rhythmIndex, day, eventType, leaderboardMetric.getSelectedItem(), statisticMetric.getSelectedItem(), searchText, timelineSearch.getText(), sessionLimit, leaderLimit, statsLimit, detailedActivity));
        request++;
        report = null;
        activity.resetSelection();
        viewPlayer = selected;
        playerData = null;
        View view = views.get(selected);
        detailedActivity = view != null && view.detailed();
        days = view == null ? 30 : view.days();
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
        if (server() || sameStatistics(previous, snapshot)) return;
        renderStats();
        renderLayout();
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
        if (report == null) { renderStats(); renderLayout(); }
        else render();
    }

    private void invalidate() {
        day = 0;
        clearReport(true);
        refresh(false);
    }

    private void clearReport(boolean resetLimits) {
        request++;
        pendingSnapshot = null;
        reportingSnapshot = null;
        refreshing = null;
        reportStamp = -1;
        summaryOnline = -1;
        if (resetLimits) {
            sessionLimit = 40;
            leaderLimit = 5;
            statsLimit = 40;
        }
        report = null;
        timelineVisits = null;
        timelineEvents = null;
        timeline = List.of();
        retireActivityRows(Set.of());
        activity.resetSelection();
        rankingRows = List.of();
        historyFailed = false;
        trendDays = null;
        rhythmInput = null;
        if (statisticPopup != null) statisticPopup.hide();
        if (inspection != null) inspection.hide();
        container.resetScroll();
        trend.scrollController().snap(0);
        rhythm.scrollController().snap(0);
        renderLeaderboard();
        renderStats();
        renderLayout();
    }

    void refresh(boolean force) {
        PlayerAnalytics current = screen.controller.getPlayerAnalytics();
        bind(current);
        showSnapshot(current.snapshot());
        Async<PlayerAnalytics.Snapshot> work = current.refresh(screen.players(), force, viewPlayer);
        if (work == refreshing) return;
        refreshing = work;
        long ticket = request;
        work.whenComplete((snapshot, failure) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (!isCurrent(current, ticket) || work != refreshing) return;
            refreshing = null;
            if (failure != null) {
                showHistoryFailure();
                return;
            }
            showSnapshot(snapshot);
        }));
    }

    private boolean isCurrent(PlayerAnalytics analytics, long ticket) {
        return !screen.disposed() && active && analytics == owner && ticket == request && analytics == screen.controller.getPlayerAnalytics();
    }

    private void showSnapshot(PlayerAnalytics.Snapshot snapshot) {
        if (screen.disposed() || !active || snapshot.capturedAt() <= 0 || snapshot.revision() < reportStamp) return;
        if (reportStamp == snapshot.revision()) {
            if (report != null && server()) updateOnlineSummary();
            if (historyFailed) {
                historyFailed = false;
                renderLayout();
            }
            return;
        }
        if (reportingSnapshot != null && snapshot.revision() <= reportingSnapshot.revision()
                || pendingSnapshot != null && snapshot.revision() <= pendingSnapshot.revision()) return;
        pendingSnapshot = snapshot;
        reportNext();
    }

    private void reportNext() {
        if (reportingSnapshot != null || pendingSnapshot == null) return;
        PlayerAnalytics current = owner;
        PlayerAnalytics.Snapshot snapshot = pendingSnapshot;
        pendingSnapshot = null;
        reportingSnapshot = snapshot;
        long ticket = request;
        current.report(snapshot, viewPlayer, days).whenComplete((value, error) -> ScreenManager.getInstance().executeQuiet(() -> {
            if (!isCurrent(current, ticket)) return;
            reportingSnapshot = null;
            if (error != null) {
                showHistoryFailure();
                reportNext();
                return;
            }
            report = value;
            serverStats = snapshot.statistics();
            historyFailed = false;
            reportStamp = snapshot.revision();
            summaryOnline = -1;
            syncHistoryWatch();
            render();
            reportNext();
        }));
    }

    private void showHistoryFailure() {
        if (historyFailed) return;
        historyFailed = true;
        renderLayout();
    }

    void active(boolean value) {
        if (active == value) return;
        active = value;
        if (value) bind(screen.controller.getPlayerAnalytics());
        else {
            request++;
            pendingSnapshot = null;
            reportingSnapshot = null;
            refreshing = null;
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
        Set<String> known = new HashSet<>();
        if (report != null && !"All Activity".equals(eventType) && !"Sessions".equals(eventType)) for (PlayerAnalytics.Event event : report.events()) {
            if (eventType.equals(event.type()) && event.category() != null && !event.category().isBlank()) known.add(event.category());
        }
        Set<String> topics = !known.isEmpty() ? Set.copyOf(known) : switch (eventType) {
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

    private void render() {
        if (report == null) return;
        renderSummary();
        renderTrend();
        renderRhythm();
        renderLeaderboard();
        tables();
        renderStats();
        renderLayout();
    }

    private void renderSummary() {
        if (report == null) return;
        primary("Active Players", Integer.toString(report.active()), report.newcomers() + " New · " + report.returning() + " Returning");
        primary("Play Time", PlayerDetails.duration(report.playTime()), "");
        updateOnlineSummary();
        setValue(values.get("Sessions"), Integer.toString(report.sessions()));
        metricWidgets.get("Sessions").setName("Sessions · " + PlayerDetails.duration(report.average()) + " Average");
        setValue(values.get("Typical Session"), PlayerDetails.duration(report.median()));
        metricWidgets.get("Typical Session").setName("Typical Session · " + PlayerDetails.duration(report.longest()) + " Longest");
        setValue(values.get("7 Day Retention"), report.eligible() == 0 ? "Unavailable" : Math.round(report.retained() * 100d / report.eligible()) + "%");
        primary("player-Play Time", PlayerDetails.duration(report.playTime()), "");
        primary("player-Sessions", Integer.toString(report.sessions()), PlayerDetails.duration(report.average()) + " Average Length");
        primary("player-Longest Session", PlayerDetails.duration(report.longest()), "");
    }

    private void updateOnlineSummary() {
        if (!server()) return;
        long online = screen.controller.getOnlinePlayerCount();
        if (online == summaryOnline) return;
        summaryOnline = online;
        primary("Peak Online", Integer.toString(report.peak()), online + " Online Now");
    }

    private String rangeLabel() { return days == 0 ? "All Time" : days + " Days"; }

    private void renderLeaderboard() {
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

    private record Feed(long time, String key, String name, String title, String description, String details, UUID player, String value) {}

    private void tables() {
        if (report == null) return;
        String latest = activity.latestId();
        boolean following = activity.followingLatest();
        List<PlayerAnalytics.Session> visits = report.visits();
        List<PlayerAnalytics.Event> events = report.events();
        boolean visitsChanged = !visits.equals(timelineVisits);
        boolean open = visitsChanged ? visits.stream().anyMatch(session -> session.end() <= 0) : timelineUntil > 0;
        long until = open ? report.until() : 0L;
        boolean eventsChanged = !events.equals(timelineEvents);
        boolean sourceChanged = eventsChanged || visitsChanged || until != timelineUntil;
        boolean filtersChanged = timelineDay != day || !query.equals(timelineQuery) || !eventType.equals(timelineType) || !activityQuery.equals(timelineSearchStamp);
        boolean refreshed = sourceChanged && timelineVisits != null && !filtersChanged;
        Row anchor = refreshed && detailedActivity ? visibleActivityRow() : null;
        int anchorOffset = anchor == null ? 0 : history.rowOffset(anchor.row());
        boolean latestVisible = anchor != null && !timeline.isEmpty() && anchor == rows.get("timeline-" + timeline.getFirst().key())
                && Math.abs(container.scrollController().target() - container.scrollController().offset()) < 2;
        long dayEnd = day == 0 ? 0 : Instant.ofEpochMilli(day).atZone(ZoneId.systemDefault()).plusDays(1).toInstant().toEpochMilli();
        if (sourceChanged || filtersChanged) {
            boolean labelsChanged = false;
            if (eventsChanged) {
                Map<String, String> labels = new LinkedHashMap<>();
                for (PlayerAnalytics.Event event : events) labels.computeIfAbsent(event.type(), ignored -> eventTitle(event));
                timelineEventTypes = labels.keySet().stream().filter(type -> !type.equals("All Activity") && !type.equals("Sessions")).sorted().toList();
                if (!labels.containsKey(eventType) && eventLabels.containsKey(eventType)) labels.put(eventType, eventLabels.get(eventType));
                labelsChanged = !eventLabels.equals(labels);
                eventLabels.clear();
                eventLabels.putAll(labels);
            }
            List<String> types = new ArrayList<>(List.of("All Activity", "Sessions"));
            types.addAll(timelineEventTypes);
            if (!types.contains(eventType)) types.add(eventType);
            if (labelsChanged || !eventFilter.getItems().equals(types) || !Objects.equals(eventFilter.getSelectedItem(), eventType)) eventFilter.setItems(types, eventType);
            List<Feed> feed = new ArrayList<>();
            if (eventType.equals("All Activity") || eventType.equals("Sessions")) {
                for (PlayerAnalytics.Session session : visits) {
                    long end = session.end() <= 0 ? report.until() : session.end();
                    String title = "Session";
                    String finish = session.end() <= 0 ? "Still Online" : (session.partial() ? "Observed Until " : "Left ") + HOUR.format(Instant.ofEpochMilli(session.end()));
                    if (!matchesActivity(session.name() + " " + session.source() + " Sessions " + (session.partial() ? "Observed On Server" : "Joined Server") + " " + finish)
                            || day != 0 && (end <= day || session.start() >= dayEnd)) continue;
                    long time = !session.partial() && session.end() > 0 ? session.end() : session.start();
                    feed.add(new Feed(time, "visit-" + session.id(), session.name(), title,
                            finish,
                            (session.partial() ? "Observed From · " : "Started · ") + timestamp(session.start()) + "\n"
                                    + (session.end() <= 0 ? "Still Online" : (session.partial() ? "Observed Until · " : "Ended · ") + timestamp(session.end()))
                                    + "\nSource · " + session.source(),
                            session.player(), PlayerDetails.duration(Math.max(0, end - session.start()))));
                }
            }
            if (!eventType.equals("Sessions")) {
                for (PlayerAnalytics.Event event : events) {
                    if (!matchesActivity(event.name() + " " + eventTitle(event) + " " + eventLabel(event.type()) + " " + event.detail() + " " + event.source()) || !eventType.equals("All Activity") && !eventType.equals(event.type())
                            || day != 0 && (event.time() < day || event.time() >= dayEnd)) continue;
                    String detail = activityDetail(event.detail());
                    feed.add(new Feed(event.time(), "event-" + event.id(), event.name(), eventTitle(event),
                            detail,
                            "Source · " + event.source(), event.player(), ""));
                }
            }
            feed.sort(Comparator.comparingLong(Feed::time).reversed().thenComparing(Feed::key, Comparator.reverseOrder()));
            timeline = List.copyOf(feed);
            Set<String> retained = new HashSet<>();
            for (Feed item : timeline) retained.add("timeline-" + item.key());
            retireActivityRows(retained);
            activity.setItems(timeline.stream().map(item -> new PlayerActivityTimeline.Item(item.key(), item.player(), item.name(), item.time(),
                    activityTitle(item), activityDescription(item, ACTIVITY_DATE), item.value(), item.details())).toList());
            timelineVisits = visits;
            timelineEvents = events;
            timelineUntil = until;
            timelineDay = day;
            timelineQuery = query;
            timelineType = eventType;
            timelineSearchStamp = activityQuery;
        }
        List<Feed> feed = timeline;
        List<PopupWidget.PopupRow> entries = new ArrayList<>();
        entries.add(timelineControls);
        entries.addAll(activity.rows());
        activityDetails.setSelected(detailedActivity);
        activityDetails.setHint(detailedActivity ? "Hide Activity List" : "Show Activity List");
        if (detailedActivity) {
            String previous = "";
            for (Feed item : feed.stream().limit(sessionLimit).toList()) {
                String date = DATE.format(Instant.ofEpochMilli(item.time()));
                String key = "timeline-" + item.key();
                Row entry = row(key, activityTitle(item), false);
                entry.widget().setDescription(activityDescription(item, ACTIVITY_TIME));
                entry.widget().setHint(item.details());
                entry.widget().setHead(item.name(), item.player());
                entry.widget().setOnClick(() -> activity.select(item.key()));
                entry.row().setLabel(date.equals(previous) ? "" : date);
                entries.add(entry.row());
                previous = date;
            }
            if (feed.size() > sessionLimit) {
                sessionMore.setMessage("Load More · " + (feed.size() - sessionLimit) + " Remaining");
                entries.add(sessionMoreRow);
            }
        }
        history.setTitle("Timeline");
        history.setTitleBadge((day == 0 ? "" : DATE.format(Instant.ofEpochMilli(day)) + " · ") + feed.size() + " Records"
                + (owner != null && owner.snapshot().partial() ? " · Partial History" : ""));
        history.setRows(entries);
        renderLayout();
        if (refreshed && anchor != null) {
            if (following && latestVisible && !Objects.equals(latest, activity.latestId()) && !feed.isEmpty()) {
                Row newest = rows.get("timeline-" + feed.getFirst().key());
                if (newest != null) {
                    float top = history.getY() + history.rowOffset(newest.row()) - container.getContentTop() + container.scrollController().offset();
                    container.scrollController().reveal(top, top + history.rowHeight(newest.row()));
                }
            } else {
                int offset = history.rowOffset(anchor.row());
                if (offset >= 0) {
                    float shift = offset - anchorOffset;
                    float target = container.scrollController().target() + shift;
                    container.scrollController().setOffset(container.scrollController().offset() + shift);
                    container.scrollController().setTarget(target);
                }
            }
        }
    }

    private Row visibleActivityRow() {
        int top = container.getContentTop();
        int bottom = top + container.getContentHeight();
        for (Feed item : timeline.stream().limit(sessionLimit).toList()) {
            Row row = rows.get("timeline-" + item.key());
            if (row == null) continue;
            int offset = history.rowOffset(row.row());
            int y = history.getY() + offset;
            if (offset >= 0 && y + history.rowHeight(row.row()) > top && y < bottom) return row;
        }
        return null;
    }

    private static String activityDetail(String detail) {
        if (detail == null || detail.isBlank() || Set.of("Tracked Player Event", "Observed In Server Output", "Observed In Persistent Log", "No Additional Details Recorded").contains(detail)) return "";
        return detail;
    }

    private static String activityDescription(Feed item, DateTimeFormatter time) {
        return item.name() + " · " + item.title() + " · " + time.format(Instant.ofEpochMilli(item.time()));
    }

    private static String activityTitle(Feed item) {
        if (item.key().startsWith("visit-")) return "Session · " + item.value();
        return item.description().isBlank() ? item.title() : item.description();
    }

    private String eventLabel(String type) {
        String label = eventLabels.get(type);
        if (label != null) return label;
        return type.startsWith("history_type_definition:") ? "History Type" : PlayerDetails.label(type);
    }

    private static String eventTitle(PlayerAnalytics.Event event) {
        return event.title() == null || event.title().isBlank() ? PlayerDetails.label(event.type()) : event.title();
    }

    private void retireActivityRows(Set<String> retained) {
        rows.entrySet().removeIf(entry -> {
            if (!entry.getKey().startsWith("timeline-") || retained.contains(entry.getKey())) return false;
            entry.getValue().widget().setHead(null, null);
            entry.getValue().widget().setOnClick(null);
            return true;
        });
    }

    private boolean matches(String text) { return query.isBlank() || text.toLowerCase(Locale.ROOT).contains(query); }

    private boolean matchesActivity(String text) { return matches(text) && (activityQuery.isBlank() || text.toLowerCase(Locale.ROOT).contains(activityQuery)); }

    private void renderStats() {
        statistics.setTitle("Statistics");
        statistics.setTitleBadge("All Time");
        statistics.setHint("");
        List<PopupWidget.PopupRow> entries = new ArrayList<>();
        if (server()) {
            renderServerStats(entries);
        } else {
            List<PlayerStatistic> source = playerData == null || playerData.playerData() == null ? List.of() : playerData.playerData().flattenedStatistics();
            if (source == null) source = List.of();
            boolean changed = statSource != source || !screen.player.getUuid().equals(statPlayer);
            if (changed) {
                statSource = source;
                statPlayer = screen.player.getUuid();
                Map<String, Stat> admitted = new LinkedHashMap<>();
                for (PlayerStatistic value : source) {
                    if (value == null || value.key() == null || value.value() < 0) continue;
                    String key = statisticKey(value.key());
                    if (key == null) continue;
                    int separator = key.indexOf('.');
                    admitted.put(key, new Stat(key, key.substring(0, separator), key.substring(separator + 1), value.value()));
                }
                if (admitted.containsKey("minecraft:custom.minecraft:play_time")) admitted.remove("minecraft:custom.minecraft:play_one_minute");
                recordedStats = List.copyOf(admitted.values());
                statQuery = null;
            }
            Map<String, Object> document = playerData == null || playerData.playerData() == null ? Map.of() : playerData.playerData().statistics();
            statisticsAvailable = playerData != null && playerData.supports(PlayerSection.STATS) && (!recordedStats.isEmpty()
                    || document != null && (document.get("stats") instanceof Map<?, ?> || document.keySet().stream().anyMatch(key -> key.startsWith("minecraft:"))));
            if (statisticsAvailable) {
                if (changed || lifetimeServer || statQuery == null) lifetime(recordedStats);
                if (!query.equals(statQuery)) {
                    statQuery = query;
                    filteredStats = recordedStats.stream().filter(value -> matches(statName(value) + " " + value.key()))
                            .sorted(Comparator.comparing(PlayerDashboard::statName)).toList();
                }
                entries.addAll(statMetrics);
                renderBreakdown();
                if (!breakdown.points().isEmpty()) entries.add(breakdownRow);
                PlayerSectionState<?> state = playerData.section(PlayerSection.STATS);
                statistics.setTitleBadge(updated("All Time", state.updatedAt()) + (state.status() == PlayerSectionState.Status.STALE ? " · Out Of Date" : state.status() == PlayerSectionState.Status.LOADING ? " · Refreshing" : ""));
            } else {
                boolean loading = playerData == null || playerData.section(PlayerSection.STATS).status() == PlayerSectionState.Status.LOADING;
                Row notice = row("no-stats", loading ? "Loading Saved Statistics" : "Saved Statistics Unavailable", false);
                notice.widget().setDescription(loading ? "Waiting For This Player's Saved Totals" : "This Server Has Not Provided Saved Player Statistics");
                entries.add(notice.row());
            }
        }
        if (server()) entries.addAll(rankingRows);
        statsMore.setActive(server() || statisticsAvailable);
        statistics.setRows(entries);
        if (statisticPopup != null && statisticPopup.isVisible()) renderStatisticPopup();
        resize();
    }

    private void renderServerStats(List<PopupWidget.PopupRow> entries) {
        lifetimeServer = true;
        coverage.setName(serverStats.available() ? "Saved Statistics" : "Saved Statistics Unavailable");
        coverage.setDescription((serverStats.capturedAt() > 0 ? "Updated " + timestamp(serverStats.capturedAt()) : "Waiting For Player Statistics")
                + (serverStats.stale() > 0 ? " · " + serverStats.stale() + " Awaiting Refresh" : "")
                + (serverStats.failed() > 0 ? " · " + serverStats.failed() + " Could Not Be Read" : ""));
        statistics.setTitleBadge(updated("All Time", serverStats.capturedAt()) + (serverStats.partial() ? " · Partial" : ""));
        if (!serverStats.available()) {
            coverage.setDescription("This Server Has Not Provided Saved Player Statistics");
            entries.add(coverageRow);
            return;
        }
        for (IconButton value : lifetime.values()) setValue(value, "Unavailable");
        for (PlayerAnalytics.Metric metric : serverStats.metrics()) {
            String name = metric.title().equals("Play Time") ? "Time Played" : metric.title();
            IconButton total = lifetime.get(name);
            if (total != null) {
                setValue(total, metricValue(metric.total(), metric.unit()));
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
        renderStatisticPopup();
        statisticPopup.fitContentHeight(Math.max(100, screen.height - 60));
        statisticPopup.show();
    }

    private void renderStatisticPopup() {
        statisticPopup.setTitle(PlayerDetails.name(screen.player) + " · Statistics");
        statisticPopup.setTitleBadge(playerData == null ? "All Time" : updated("All Time", playerData.section(PlayerSection.STATS).updatedAt()));
        List<PopupWidget.PopupRow> entries = new ArrayList<>();
        int position = 0;
        for (Stat value : filteredStats.stream().limit(statsLimit).toList()) {
            Row item = row("statistic-" + position++, statName(value), true, 18);
            setValue(item.value(), statValue(value));
            entries.add(item.row());
        }
        if (filteredStats.size() > statsLimit) {
            Row more = row("more-statistics", "More Statistics", false);
            more.widget().setOnClick(() -> { statsLimit += 40; renderStatisticPopup(); });
            entries.add(more.row());
        }
        if (entries.isEmpty()) entries.add(row("no-stat-match", query.isBlank() ? "No Recorded Statistics" : "No Matching Statistics", false).row());
        statisticPopup.setRows(entries);
        statisticPopup.fitContentHeight(Math.max(100, screen.height - 60));
    }

    private static String statisticKey(String raw) {
        String key = raw.startsWith("stats.") ? raw.substring(6) : raw;
        int separator = key.indexOf('.');
        if (separator < 0 || separator == key.length() - 1) return null;
        String category = key.substring(0, separator);
        if (!Set.of("minecraft:custom", "minecraft:mined", "minecraft:crafted", "minecraft:used", "minecraft:broken", "minecraft:picked_up",
                "minecraft:dropped", "minecraft:killed", "minecraft:killed_by").contains(category)) return null;
        return key.substring(separator + 1).contains(":") ? key : null;
    }

    private static String metricValue(long value, PlayerAnalytics.Unit unit) {
        return switch (unit) {
            case TICKS -> PlayerDetails.duration(Math.min(value, Long.MAX_VALUE / 50) * 50);
            case CENTIMETERS -> distance(value);
            case COUNT -> String.format(Locale.ROOT, "%,d", value);
        };
    }

    private void lifetime(List<Stat> statistics) {
        lifetimeServer = false;
        Map<String, Long> custom = new LinkedHashMap<>();
        long mined = 0;
        long movement = 0;
        for (Stat statistic : statistics) {
            if (statistic.category().equals("minecraft:mined")) mined = add(mined, statistic.value());
            if (statistic.category().equals("minecraft:custom")) {
                custom.put(statistic.id(), statistic.value());
                if (statistic.id().endsWith("_one_cm")) movement = add(movement, statistic.value());
            }
        }
        setValue(lifetime.get("Deaths"), Long.toString(custom.getOrDefault("minecraft:deaths", 0L)));
        setValue(lifetime.get("Player Kills"), Long.toString(custom.getOrDefault("minecraft:player_kills", 0L)));
        setValue(lifetime.get("Mob Kills"), Long.toString(custom.getOrDefault("minecraft:mob_kills", 0L)));
        setValue(lifetime.get("Blocks Mined"), String.format(Locale.ROOT, "%,d", mined));
        setValue(lifetime.get("Distance Travelled"), distance(movement));
        setValue(lifetime.get("Time Played"), metricValue(custom.getOrDefault("minecraft:play_time", custom.getOrDefault("minecraft:play_one_minute", 0L)), PlayerAnalytics.Unit.TICKS));
    }

    private static long add(long first, long second) { return second > Long.MAX_VALUE - first ? Long.MAX_VALUE : first + second; }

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

    private static String statValue(Stat stat) {
        if (stat.category().equals("minecraft:custom")) {
            if (stat.id().endsWith("_one_cm")) return distance(stat.value());
            if (Set.of("minecraft:play_time", "minecraft:play_one_minute", "minecraft:total_world_time", "minecraft:time_since_death", "minecraft:time_since_rest", "minecraft:sneak_time").contains(stat.id())) return metricValue(stat.value(), PlayerAnalytics.Unit.TICKS);
            if (stat.id().startsWith("minecraft:damage_")) return String.format(Locale.ROOT, "%.1f Health", stat.value() / 10d);
        }
        return String.format(Locale.ROOT, "%,d", stat.value());
    }

    private record Stat(String key, String category, String id, long value) {}

    private static String distance(long centimeters) {
        double meters = centimeters / 100d;
        return meters >= 1000 ? String.format(Locale.ROOT, "%.2f km", meters / 1000) : String.format(Locale.ROOT, "%.1f m", meters);
    }

    DropDownWidget<Integer> rangeControl() { return range; }
    String searchText() { return searchText; }

    private void renderBreakdown() {
        String selected = statisticMetric.getSelectedItem();
        if (recordedStats == breakdownSource && query.equals(breakdownQuery) && Objects.equals(selected, breakdownMetric)) return;
        List<String> options = List.of("Blocks Mined", "Items Crafted", "Mobs Killed", "Items Used").stream()
                .filter(name -> recordedStats.stream().anyMatch(value -> value.category().equals(category(name)) && value.value() > 0 && matches(statName(value) + " " + value.key()))).toList();
        if (!options.isEmpty()) {
            selected = options.contains(selected) ? selected : options.getFirst();
            statisticMetric.setItems(options, selected);
        }
        if (options.size() > 1) statisticMetric.setWidth(112);
        breakdown.setHeaderWidget(options.size() > 1 ? statisticMetric : null);
        String category = category(selected);
        List<Stat> items = recordedStats.stream().filter(value -> value.category().equals(category) && value.value() > 0 && matches(statName(value) + " " + value.key()))
                .sorted(Comparator.comparingLong(Stat::value).reversed().thenComparing(Stat::key)).limit(12)
                .sorted(Comparator.comparingLong(Stat::value).thenComparing(Stat::key)).toList();
        String title = selected;
        breakdown.setTitle(title);
        breakdown.setSummary("Top " + items.size() + " · All Time");
        breakdown.setPoints(items.stream().map(value -> new LineGraphWidget.Point(value.key(), PlayerDetails.label(value.id()), value.value(),
                PlayerDetails.label(value.id()) + "\n" + statValue(value) + " " + title,
                new LineGraphWidget.Breakdown(PlayerDetails.label(value.id()), statValue(value), title, "All Time",
                        "Saved Player Statistics", List.of()),
                value.category().equals("minecraft:killed") ? LineGraphWidget.Visual.entity(value.id()) : LineGraphWidget.Visual.item(value.id()))).toList());
        breakdownSource = recordedStats;
        breakdownQuery = query;
        breakdownMetric = selected;
    }

    private static String category(String name) {
        return switch (name) {
            case "Items Crafted" -> "minecraft:crafted";
            case "Mobs Killed" -> "minecraft:killed";
            case "Items Used" -> "minecraft:used";
            default -> "minecraft:mined";
        };
    }

    private boolean hasSessions() { return report != null && !report.visits().isEmpty(); }

    private void renderLayout() {
        boolean sessions = hasSessions();
        overview.setVisible(sessions);
        overview.setTitleBadge(updated(rangeLabel(), report == null ? 0 : report.until()) + (owner != null && owner.snapshot().partial() ? " · Observed Time" : ""));
        if (sessions) overview.setRows(server() ? serverOverviewRows : playerOverviewRows);
        historyNotice.setVisible(historyFailed || report == null);
        historyNotice.setName(historyFailed ? "Activity History Unavailable" : "Loading Activity");
        historyNotice.setDescription(historyFailed ? "Click To Refresh Activity History" : "Recorded Sessions And Events Appear Here");
        historyNotice.setOnClick(historyFailed ? () -> refresh(true) : null);
        history.setVisible(report != null);
        charts.setVisible(sessions);
        resize();
    }

    void resize() {
        container.updateWidgetPositions();
        for (PopupWidget section : List.of(overview, history, statistics)) {
            int collapsedHeight = section.getHeight();
            section.fitContentHeight();
            if (section.isCollapsed) {
                section.setHeight(collapsedHeight);
                section.snapAnimatedHeight();
            }
        }
        container.updateWidgetPositions();
    }

    void close() {
        active(false);
        if (inspection != null) inspection.hide();
        if (statisticPopup != null) statisticPopup.hide();
        activity.resetSelection();
        activity.close();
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
