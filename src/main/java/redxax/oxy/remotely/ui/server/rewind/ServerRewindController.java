package redxax.oxy.remotely.ui.server.rewind;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.rewind.RewindView.Action;
import redxax.oxy.remotely.ui.server.rewind.RewindView.Control;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.BrowserSafeState;
import restudio.rebase.backend.CapabilityDescriptor;
import restudio.rebase.backend.feature.RewindFeature;
import restudio.rebase.rewind.RewindDiffDocument;
import restudio.rebase.rewind.RewindFeatures;
import restudio.rebase.rewind.RewindModels;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Notification;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class ServerRewindController implements AutoCloseable {
    private static final int PAGE_SIZE = 24;
    private static final int MAX_RESTORE_PATHS = 128;
    private static final BigInteger MIB = BigInteger.valueOf(1048576);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM yyyy • HH:mm", Locale.ENGLISH);
    private final RemotelyClient client;
    private final RewindFeature feature;
    private final String serverId;
    private final ServerScreenHost host;
    private final Supplier<Screen> screen;
    private final Runnable changed;
    private final BrowserSafeState.LongValue authGeneration = new BrowserSafeState.LongValue();
    private final Runnable authListener = this::authenticationChanged;
    private final Set<String> paths = new LinkedHashSet<>();
    private final Map<String, PointSelection> pointSelections = new HashMap<>();
    private final Map<String, String> pointTitles = new HashMap<>();
    private final Map<String, String> dates = new HashMap<>();
    private final Map<String, Long> pointTimes = new HashMap<>();
    private RewindModels.Status timelineStatus;
    private String timelinePath = "";
    private List<RewindView.Event> timelineEvents = List.of();
    private RewindModels.Status fileTimelineStatus;
    private String fileTimelinePath = "";
    private List<RewindView.Event> fileTimelineEvents = List.of();
    private final ZoneId displayZone = ZoneId.systemDefault();
    private final Stamp owner;
    private RewindModels.Status status;
    private List<RewindModels.Entry> savedPoints = List.of();
    private List<Detail> recordingGaps = List.of();
    private RewindModels.Entry entry;
    private RewindModels.Preview preview;
    private List<Detail> previewDetails = List.of();
    private List<Detail> gaps = List.of();
    private RewindView view;
    private PopupWidget policySetting;
    private MountableButtonWidget policySave;
    private MountableButtonWidget allowanceLabel;
    private boolean policyExactBytes;
    private PopupWidget detailPopup;
    private final List<MountableButtonWidget> detailRows = new ArrayList<>();
    private MountableButtonWidget detailBack;
    private MountableButtonWidget detailNext;
    private PopupWidget actionsPopup;
    private final Map<Action, MountableButtonWidget> actionWidgets = new EnumMap<>(Action.class);
    private Map<Action, Control> controls = Map.of();
    private String inspectedPath = "";
    private boolean fileHistory;
    private TaskScheduler.ScheduledTask previewExpiry;
    private DiffStamp diffStamp;
    private RewindDiffDocument diffDocument;
    private final Map<DiffStamp, PreparedDiff> documents = new LinkedHashMap<>(16, 0.75f, true);
    private DiffStamp readingDiff;
    private long readingGeneration;
    private final Set<DiffStamp> prefetched = new LinkedHashSet<>();
    private int recordingReports;
    private int documentChars;
    private boolean diffLoading;
    private String diffError = "";
    private List<Detail> shownDetails = List.of();
    private int detailPage;
    private RewindModels.Policy policyBase;
    private ToggleWidget dependencies;
    private TextInputWidget includes;
    private TextInputWidget excludes;
    private TextInputWidget retention;
    private TextInputWidget checkpoints;
    private TextInputWidget allowance;
    private PopupWidget confirmation;
    private long generation;
    private long previewExpires;
    private boolean allFiles;
    private boolean busy;
    private boolean waitExpired;
    private boolean closed;
    private boolean sessionInvalid;
    private boolean loaded;
    private String error = "";
    private String outcome = "";

    public ServerRewindController(RemotelyClient client, String serverId, RewindFeature feature, Supplier<Screen> screen, Runnable changed) {
        this.client = Objects.requireNonNull(client, "client");
        this.feature = Objects.requireNonNull(feature, "feature");
        this.serverId = Objects.requireNonNull(serverId, "serverId");
        this.screen = Objects.requireNonNull(screen, "screen");
        this.changed = Objects.requireNonNull(changed, "changed");
        host = client.getHost().serverScreenHost(client);
        owner = stamp();
        host.addAuthStateListener(authListener);
        publish();
    }

    public RewindView view() {
        return view;
    }

    public void dispatch(Action action) {
        if (!authorityCurrent() || action == null) return;
        if (action == Action.MENU) {
            showActions();
            return;
        }
        Control control = controls.get(action);
        if (control != null && control.active() && control.visible()) act(action);
    }

    public void reviewFiles(List<String> selected) {
        if (!available() || entry == null || selected == null || selected.isEmpty()) return;
        Set<String> requested = new LinkedHashSet<>(selected);
        if (requested.size() > MAX_RESTORE_PATHS) {
            error = "Choose At Most 128 Files To Review";
            publish();
            return;
        }
        Set<String> visible = new LinkedHashSet<>(view.files().stream().map(RewindView.File::path).toList());
        if (!visible.containsAll(requested)) return;
        allFiles = false;
        paths.clear();
        paths.addAll(requested);
        requestPreview();
    }

    public void followFile(String path) {
        if (!browseable() || path == null) return;
        RewindModels.Entry selected = entry != null && entry.changes().stream().anyMatch(change -> change.path().equals(path)) ? entry
                : status.entries().stream().filter(point -> point.changes().stream().anyMatch(change -> change.path().equals(path))).findFirst().orElse(null);
        if (selected == null) {
            invalidatePreview();
            clearDiff();
            entry = null;
            paths.clear();
            allFiles = false;
            inspectedPath = path;
            fileHistory = true;
            outcome = "";
            updateGaps();
            publish();
            return;
        }
        invalidatePreview();
        if (!path.equals(inspectedPath)) outcome = "";
        inspectedPath = path;
        fileHistory = true;
        if (entry == null || !entry.id().equals(selected.id())) select(selected);
        else {
            clearDiff();
            requestDiff();
            publish();
        }
    }

    public String fileHistoryPath() {
        return fileHistory ? inspectedPath : "";
    }

    public void load() {
        load(null);
    }

    public void loadFile(String path) {
        load(Objects.requireNonNull(path, "path"));
    }

    private void load(String path) {
        if (!authorityCurrent() || busy) return;
        CapabilityDescriptor capability = feature.capability();
        if (!capability.available()) {
            generation++;
            error = capability.detail().isBlank() ? "Rewind Is Unavailable. Refresh History To Try Again" : capability.detail();
            outcome = "";
            invalidatePreview();
            publish();
            return;
        }
        invalidatePreview();
        run(feature::status, value -> {
            admit(value);
            if (path != null) followFile(path);
            outcome = "Rewind Refreshed";
        });
        loadOperations(generation);
    }

    private void loadOperations(long request) {
        Async<RewindModels.OperationState> loading;
        try {
            loading = Objects.requireNonNull(feature.loadOperationState(), "Saved Restore State Is Unavailable");
        } catch (RuntimeException failure) {
            loading = Async.failed(failure);
        }
        loading.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!current(request)) return;
            RewindModels.OperationState operation = feature.operationState();
            if (failure != null && error.isBlank() && operation.error().isBlank()) error = message(failure);
            if (operation.ready()) outcome = "Restore Access Is Ready";
            publish();
        }));
    }

    private Stamp stamp() {
        return new Stamp(serverId, host.authenticationSession(), host.hostedNetworkAccount(), client.getApiClient(), authGeneration.get());
    }

    private boolean current(long request) {
        return authorityCurrent() && generation == request;
    }

    private boolean authorityCurrent() {
        return !closed && !sessionInvalid && owner.equals(stamp());
    }

    private boolean ready() {
        return authorityCurrent() && !busy && feature.capability().available();
    }

    private boolean available() {
        return ready() && status != null && status.available();
    }

    private boolean browseable() {
        return ready() && status != null;
    }

    private boolean pending() {
        return !pendingId().isBlank();
    }

    private RewindModels.OperationState operations() {
        return authorityCurrent() ? feature.operationState() : new RewindModels.OperationState(false, false, "", "");
    }

    private String serverPendingId() {
        return !authorityCurrent() || status == null || status.pendingRestore() == null ? "" : status.pendingRestore();
    }

    private String pendingId() {
        String operation = operations().pendingOperationId();
        if (operation != null && !operation.isBlank()) return operation;
        return serverPendingId();
    }

    private boolean guardClear() {
        return status != null && "clear".equals(status.restoreGuard());
    }

    private boolean canChangePolicy() {
        return ready() && status != null && status.canChangePolicy() && !status.revision().isBlank();
    }

    private boolean criticalReady() {
        RewindModels.OperationState operation = operations();
        return ready() && operation.ready() && !operation.inFlight();
    }

    private boolean canRecover() {
        return criticalReady() && pending();
    }

    private void authenticationChanged() {
        if (owner.equals(stamp())) return;
        authGeneration.incrementAndGet();
        ScreenManager.getInstance().execute(this::sessionChanged);
    }

    private void sessionChanged() {
        if (closed || owner.equals(stamp())) return;
        generation++;
        sessionInvalid = true;
        busy = false;
        waitExpired = false;
        Screen target = screen.get();
        if (target != null) target.setFocusedWidget(null);
        if (policySetting != null) policySetting.setFocusedWidget(null);
        status = null;
        savedPoints = List.of();
        recordingReports = 0;
        pointSelections.clear();
        pointTitles.clear();
        recordingGaps = List.of();
        entry = null;
        invalidateDocuments();
        invalidatePreview();
        dismissConfirmation();
        hidePopup(policySetting);
        hidePopup(detailPopup);
        hidePopup(actionsPopup);
        clearDiff();
        error = "Your Sign-In Session Changed. Close And Reopen Rewind";
        publish();
    }

    private <T> void run(Supplier<Async<T>> operation, Consumer<T> accepted) {
        if (!ready()) return;
        busy = true;
        waitExpired = false;
        error = "";
        outcome = "";
        long request = ++generation;
        publish();
        Async<T> result;
        try {
            result = Objects.requireNonNull(operation.get(), "Rewind Request Is Unavailable");
        } catch (RuntimeException failure) {
            result = Async.failed(failure);
        }
        Async<T> observed = result;
        observed.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!current(request)) {
                if (authorityCurrent()) publish();
                return;
            }
            busy = false;
            waitExpired = false;
            error = "";
            if (failure == null) {
                try {
                    accepted.accept(Objects.requireNonNull(value, "Rewind Response Is Missing"));
                    requestDiff();
                } catch (RuntimeException invalid) {
                    error = message(invalid);
                }
            } else error = message(failure);
            if (!error.isBlank()) invalidatePreview();
            publish();
        }));
        AsyncTools.withTimeout(observed, client.getComposition().scheduler(), Duration.ofSeconds(120))
                .whenComplete((value, failure) -> {
                    if (failure == null || observed.isDone()) return;
                    ScreenManager.getInstance().execute(() -> {
                        if (!current(request) || observed.isDone()) return;
                        busy = false;
                        waitExpired = true;
                        error = message(failure);
                        invalidatePreview();
                        publish();
                    });
                });
    }

    private void admit(RewindModels.Status value) {
        if (value.available() && value.revision().isBlank()) throw new IllegalStateException("Rewind Could Not Verify The Loaded History. Refresh History To Try Again");
        if (new BigInteger(value.policy().maxBytes()).signum() <= 0 || value.policy().retentionDays() <= 0 || value.policy().checkpointHours() <= 0) {
            throw new IllegalStateException("Rewind Received Invalid Storage Or Retention Settings. Refresh History To Try Again");
        }
        if (status == null || !status.revision().equals(value.revision()) || !status.policyRevision().equals(value.policyRevision())
                || status.available() != value.available() || status.canChangePolicy() != value.canChangePolicy()) invalidateDocuments();
        status = value;
        savedPoints = value.entries().stream().filter(ServerRewindController::savedPoint).toList();
        recordingReports = value.entries().size() - savedPoints.size();
        pointSelections.keySet().retainAll(savedPoints.stream().map(RewindModels.Entry::id).toList());
        for (DiffStamp cached : List.copyOf(documents.keySet())) {
            if (!value.available() || value.entries().stream().noneMatch(point -> point.id().equals(cached.entryId())
                    && point.changes().stream().anyMatch(change -> change.path().equals(cached.path())))) {
                documentChars -= documentSize(documents.remove(cached));
            }
        }
        List<String> retainedDates = value.entries().stream().map(RewindModels.Entry::created).toList();
        dates.keySet().retainAll(retainedDates);
        pointTimes.keySet().retainAll(retainedDates);
        pointTitles.clear();
        for (RewindModels.Entry point : savedPoints) pointTitles.put(point.id(), date(point.created()));
        recordingGaps = value.entries().stream().filter(point -> !savedPoint(point)).flatMap(point -> point.gaps().stream())
                .filter(gap -> gap.path().isBlank()).map(gap -> gapDetail(gap, false)).distinct().toList();
        loaded = true;
        invalidatePreview();
        if (entry != null) entry = savedPoints.stream().filter(item -> item.id().equals(entry.id())).findFirst().orElse(null);
        if (entry == null) paths.clear();
        else paths.retainAll(entry.changes().stream().map(RewindModels.Change::path).toList());
        if (entry == null && !savedPoints.isEmpty()) entry = fileHistory && !inspectedPath.isBlank()
                ? savedPoints.stream().filter(point -> point.changes().stream().anyMatch(change -> change.path().equals(inspectedPath))).findFirst().orElse(null)
                : savedPoints.getFirst();
        if (entry != null && entry.changes().stream().noneMatch(change -> change.path().equals(inspectedPath))) inspectedPath = "";
        if (inspectedPath.isBlank() && entry != null && !entry.changes().isEmpty()) inspectedPath = entry.changes().getFirst().path();
        updateGaps();
        if (!Objects.equals(policyBase, value.policy())) makePolicy(value.policy());
    }

    private void invalidatePreview() {
        if (previewExpiry != null) previewExpiry.cancel();
        previewExpiry = null;
        boolean hadPreview = preview != null;
        preview = null;
        previewDetails = List.of();
        previewExpires = 0;
        if (diffStamp != null && diffStamp.previewId() != null) clearDiff();
        if (hadPreview && entry != null && entry.changes().stream().noneMatch(change -> change.path().equals(inspectedPath))) {
            inspectedPath = entry.changes().isEmpty() ? "" : entry.changes().getFirst().path();
        }
    }

    private void publish() {
        if (closed) return;
        CapabilityDescriptor capability = feature.capability();
        RewindModels.OperationState operation = operations();
        boolean working = busy || operation.inFlight();
        boolean tracking = status != null && status.policy().enabled();
        List<Detail> details = new ArrayList<>();
        if (!capability.available()) details.add(new Detail("Rewind Unavailable", capability.detail()));
        if (!error.isBlank()) details.add(new Detail("Rewind Could Not Finish", error));
        if (waitExpired) details.add(new Detail("Request Still Running", "Refresh To Check Its Result Before Trying Another Restore"));
        if (status != null && !status.available() && !status.reason().isBlank()) details.add(new Detail("History Unavailable", status.reason()));
        if (!operation.error().isBlank()) details.add(new Detail("Restore Recovery Information Unavailable", operation.error()));
        if (status != null && "unknown".equals(status.restoreGuard())) details.add(new Detail("Restore Needs Attention", "The Server Could Not Confirm Its Previous Restore. Refresh Before Continuing"));
        if (pending()) details.add(new Detail("Unfinished Restore", "Stop The Server, Then Recover The Previous Restore"));
        for (Detail gap : gaps) details.add(new Detail(gap.name().isBlank() ? "Recording Interrupted" : gap.name(), gap.description()));
        if (preview != null) details.addAll(previewDetails);
        shownDetails = List.copyOf(new LinkedHashSet<>(details));
        detailPage = boundedPage(detailPage, shownDetails.size());
        updateDetails();
        if (policySetting != null) {
            policySave.setActive(canChangePolicy());
            for (AnimatedWidget input : List.of(dependencies, includes, excludes, retention, checkpoints, allowance)) input.setActive(canChangePolicy());
        }
        Map<Action, Control> nextControls = new EnumMap<>(Action.class);
        nextControls.put(Action.MENU, new Control("More", authorityCurrent(), true));
        nextControls.put(Action.ENABLE, new Control(tracking ? "Disable Rewind" : "Enable Rewind", canChangePolicy(), true));
        nextControls.put(Action.SETTINGS, new Control("Tracking Settings", status != null && authorityCurrent(), true));
        nextControls.put(Action.CAPTURE, new Control("Save Point", available() && guardClear() && serverPendingId().isBlank() && tracking, true));
        nextControls.put(Action.REFRESH, new Control(busy ? "Working" : "Refresh History", authorityCurrent() && !busy, true));
        nextControls.put(Action.ALL, new Control("Review All Tracked Files", available() && entry != null, true));
        nextControls.put(Action.PREVIEW, new Control(preview == null ? "Review Restore" : "Preview Again", available() && entry != null
                && (allFiles || !paths.isEmpty() && paths.size() <= MAX_RESTORE_PATHS), entry != null));
        nextControls.put(Action.PREVIEW_FILE, new Control("Review File Restore", available() && entry != null && !inspectedPath.isBlank(), !inspectedPath.isBlank()));
        nextControls.put(Action.RESTORE, new Control("Restore Files", restorable(), preview != null));
        nextControls.put(Action.RECOVER, new Control("Recover Restore", canRecover(), pending()));
        nextControls.put(Action.RETRY, new Control("Retry Restore Access", ready() && !operation.inFlight(), !operation.ready() || !operation.error().isBlank()));
        nextControls.put(Action.DETAILS, new Control("View Issues", !shownDetails.isEmpty(), !shownDetails.isEmpty()));
        nextControls.put(Action.FILE_HISTORY, new Control(fileHistory ? "All History" : "File History", browseable() && (fileHistory || !inspectedPath.isBlank()), fileHistory || !inspectedPath.isBlank()));
        nextControls.put(Action.RETRY_DIFF, new Control("Read File", browseable() && !inspectedPath.isBlank() && !diffLoading, !inspectedPath.isBlank() && !diffLoading && diffDocument == null));
        controls = Map.copyOf(nextControls);
        updateActions();
        List<RewindModels.Entry> retained = savedPoints;
        List<RewindView.Event> events = timelineEvents();
        List<RewindModels.Change> displayedChanges = preview != null && !preview.changes().isEmpty() ? preview.changes() : entry == null ? List.of() : entry.changes();
        Set<String> missing = preview == null ? Set.of() : new LinkedHashSet<>(preview.missing().stream().map(RewindModels.Missing::path).toList());
        List<RewindView.File> files = displayedChanges.stream().map(change -> new RewindView.File(change.path(), change.kind(),
                (missing.contains(change.path()) ? "Original Needed • " : "") + words(change.kind()) + " • " + words(change.recovery()))).toList();
        RewindView.State state = !retained.isEmpty() ? RewindView.State.HISTORY : !authorityCurrent() || !capability.available()
                ? RewindView.State.UNAVAILABLE : status == null
                ? busy || !loaded && error.isBlank() ? RewindView.State.LOADING : RewindView.State.UNAVAILABLE
                : !status.available() && !status.canChangePolicy() ? RewindView.State.UNAVAILABLE
                : !tracking ? RewindView.State.DISABLED : !status.available() ? RewindView.State.UNAVAILABLE : RewindView.State.EMPTY;
        String title = state == RewindView.State.UNAVAILABLE || !capability.available() ? "Rewind Unavailable" : working ? "Rewind Is Working" : "Rewind";
        String subtitle = status == null ? state == RewindView.State.LOADING ? "Loading Saved History" : "Refresh History To Try Again"
                : (tracking ? "Tracking On" : "Tracking Off") + " • " + retained.size() + " Saved Points • " + size(status.usedBytes()) + " Stored"
                + (recordingReports == 0 ? "" : " • " + recordingReports + " Recording Notices");
        String selectedTitle = entry == null ? status == null ? state == RewindView.State.LOADING ? "Loading History" : "History Is Not Loaded" : "No Saved Points Yet"
                : pointLabel(entry) + " • " + entry.changes().size() + " Changes";
        String selectedDescription = entry == null ? status == null ? "Refresh To Load Saved Points"
                : recordingReports > 0 ? "No File Changes Were Saved During " + recordingReports + " Recording Attempts. View Issues For Details"
                : tracking ? "File Changes Are Saved Automatically. Choose Save Point To Record Changes Now" : "Enable Rewind To Start Recording Changes"
                : date(entry.created());
        String diffTitle = inspectedPath.isBlank() ? "" : diffLoading ? "Reading File" : preview != null && !preview.changes().isEmpty() ? "Current → Saved"
                : diffDocument != null && !diffDocument.comparable() ? "Available File Content" : "Earlier → Saved";
        RewindView.ContentState contentState = inspectedPath.isBlank() ? RewindView.ContentState.EMPTY
                : diffDocument != null ? diffDocument.readable() ? RewindView.ContentState.READY : RewindView.ContentState.UNAVAILABLE
                : diffLoading ? RewindView.ContentState.LOADING : !diffError.isBlank() ? RewindView.ContentState.FAILED : RewindView.ContentState.IDLE;
        String diffSummary = inspectedPath.isBlank() ? "Choose A File To View Its Saved Changes" : !diffError.isBlank() ? diffError
                : diffDocument != null ? diffDocument.summary() : diffLoading ? "Reading Its Saved Version" : "Read The Saved Version To Inspect Its Content";
        String scope = allFiles ? "All Tracked Files" : paths.size() + " Selected Files";
        boolean fileDefault = !allFiles && paths.isEmpty();
        Action restoreAction = pending() ? operation.ready() ? Action.RECOVER : Action.RETRY : !operation.ready() && preview != null ? Action.RETRY
                : preview != null && restorable() ? Action.RESTORE : preview == null && fileDefault ? Action.PREVIEW_FILE : Action.PREVIEW;
        boolean matched = outcome.equals("Files Already Match This Point");
        String restoreTitle = pending() ? "Finish The Previous Restore" : matched ? "Current Files Match This Point" : preview == null ? fileDefault ? "Restore This File" : "Review Restore • " + scope
                : preview.changes().isEmpty() ? "Some Files Cannot Be Restored" : "Restore Review • " + preview.changes().size() + " Files";
        String restoreSummary = pending() ? operation.ready() ? "Stop Server, Then Recover The Existing Restore Request" : "Retry Access To Read The Previous Restore Before Continuing"
                : operation.inFlight() ? "Waiting For The Current Restore To Finish"
                : matched ? "No Restore Is Needed. The View Above Shows The Saved Changes"
                : preview == null ? fileDefault ? "Review Changes Before Replacing This File" : "Compare Current Files With This Saved Point"
                : !preview.missing().isEmpty() ? preview.missing().size() + " Files Need Attention. Open Issues For Details"
                : !preview.canRestore() ? "Some Files Cannot Be Restored. Open Issues For Details"
                : !operation.ready() ? "This App Cannot Save Restore Recovery Information. Retry Access To Continue"
                : preview.requiresStop() ? "Stop The Server Before Restoring. Your Current Files Will Be Kept For Undo"
                : "Review Complete. Your Current Files Will Be Saved For Undo";
        String notice = !error.isBlank() ? error : pending() ? "Restore Needs Recovery. Stop Server First"
                : waitExpired ? "Rewind Has Not Confirmed The Result Yet. Refresh History To Check" : status != null && !status.available() ? status.reason()
                : !gaps.isEmpty() ? "Some Files Were Not Recorded"
                : preview != null && !preview.missing().isEmpty() ? preview.missing().size() + " Files Need Attention Before Restoring"
                : preview != null && !preview.warnings().isEmpty() ? preview.warnings().size() + " Restore Notices. Open Issues For Details"
                : !allFiles && paths.size() > MAX_RESTORE_PATHS ? "Select At Most 128 Files Before Previewing"
                : outcome.equals("No New Changes Since The Latest Point") || outcome.equals("Saved Current Point")
                || outcome.startsWith("Restore ") || outcome.startsWith("Recovery ") ? outcome : "";
        if (!capability.available() && !capability.detail().isBlank()) notice = capability.detail();
        boolean recoveryRequired = pending() || status != null && !guardClear();
        view = new RewindView(state, tracking, recoveryRequired, title, subtitle, selectedTitle, selectedDescription, entry == null ? null : entry.id(),
                fileHistory && preview == null && !inspectedPath.isBlank() ? "Recorded Events For " + inspectedPath : "Choose A Saved Point, Then A File To Inspect Its Changes",
                events, fileTimelineEvents(), files, inspectedPath, browseable(), diffTitle, diffSummary, contentState, diffDocument, restoreTitle, restoreSummary, restoreAction, notice, controls);
        changed.run();
    }

    private List<RewindView.Event> timelineEvents() {
        String path = fileHistory && preview == null ? inspectedPath : "";
        if (timelineStatus == status && timelinePath.equals(path)) return timelineEvents;
        timelineStatus = status;
        timelinePath = path;
        timelineEvents = eventsFor(path);
        return timelineEvents;
    }

    private List<RewindView.Event> fileTimelineEvents() {
        if (fileTimelineStatus == status && fileTimelinePath.equals(inspectedPath)) return fileTimelineEvents;
        fileTimelineStatus = status;
        fileTimelinePath = inspectedPath;
        fileTimelineEvents = inspectedPath.isBlank() ? List.of() : eventsFor(inspectedPath);
        return fileTimelineEvents;
    }

    private List<RewindView.Event> eventsFor(String path) {
        List<RewindModels.Entry> retained = savedPoints;
        List<RewindModels.Entry> points = retained.stream().filter(point -> path.isBlank() || point.changes().stream()
                .anyMatch(change -> change.path().equals(path))).sorted(Comparator.comparingLong(this::pointTime)).toList();
        List<RewindView.Event> events = new ArrayList<>();
        long earliest = points.isEmpty() ? 0 : pointTime(points.getFirst());
        long latest = points.isEmpty() ? 0 : pointTime(points.getLast());
        for (int index = 0; index < points.size(); index++) {
            RewindModels.Entry point = points.get(index);
            double position = !path.isBlank() ? points.size() == 1 ? 0.5 : (double) index / (points.size() - 1)
                    : latest > earliest ? Math.max(0, Math.min(1, (double) (pointTime(point) - earliest) / (latest - earliest)))
                    : points.size() == 1 ? 0.5 : (double) index / (points.size() - 1);
            events.add(new RewindView.Event(point.id(), position, date(point.created()),
                    pointDescription(point)));
        }
        return List.copyOf(events);
    }

    private long pointTime(RewindModels.Entry point) {
        return pointTimes.computeIfAbsent(point.created(), value -> {
            try {
                return parseInstant(value).toEpochMilli();
            } catch (RuntimeException failure) {
                return 0L;
            }
        });
    }

    private void act(Action action) {
        switch (action) {
            case ENABLE -> { if (status != null) setEnabled(!status.policy().enabled()); }
            case SETTINGS -> showTracking();
            case REFRESH -> load();
            case CAPTURE -> capture();
            case ALL -> {
                if (browseable() && entry != null) {
                    allFiles = true;
                    paths.clear();
                    invalidatePreview();
                    requestPreview();
                }
            }
            case PREVIEW -> requestPreview();
            case PREVIEW_FILE -> reviewFiles(List.of(inspectedPath));
            case RESTORE -> confirmRestore();
            case RECOVER -> confirmRecovery();
            case RETRY -> {
                if (ready()) {
                    outcome = "Checking Restore Access";
                    publish();
                    loadOperations(generation);
                }
            }
            case DETAILS -> showDetails();
            case MENU -> showActions();
            case FILE_HISTORY -> { if (browseable() && (fileHistory || !inspectedPath.isBlank())) { fileHistory = !fileHistory; publish(); } }
            case RETRY_DIFF -> { clearDiff(); requestDiff(); }
        }
    }

    public void selectEvent(String id) {
        if (!browseable()) return;
        savedPoints.stream().filter(point -> point.id().equals(id)).findFirst()
                .ifPresent(point -> select(point, pointSelections.computeIfAbsent(id, key -> new PointSelection("", false))));
    }

    public String pointTitle(String id) {
        return pointTitles.get(id);
    }

    public void forgetPoint(String id) {
        pointSelections.remove(id);
    }

    public void selectFileEvent(String id) {
        if (!browseable() || inspectedPath.isBlank()) return;
        status.entries().stream().filter(point -> point.id().equals(id) && point.changes().stream()
                .anyMatch(change -> change.path().equals(inspectedPath))).findFirst().ifPresent(this::select);
    }

    public void inspectPath(String path) {
        if (!browseable() || entry == null || path == null) return;
        List<RewindModels.Change> changes = preview == null || preview.changes().isEmpty() ? entry.changes() : preview.changes();
        if (changes.stream().noneMatch(change -> change.path().equals(path))) return;
        if (!path.equals(inspectedPath)) outcome = "";
        inspectedPath = path;
        requestDiff();
    }

    private void clearDiff() {
        diffStamp = null;
        diffDocument = null;
        diffLoading = false;
        diffError = "";
    }

    private void invalidateDocuments() {
        readingGeneration++;
        readingDiff = null;
        prefetched.clear();
        documents.clear();
        documentChars = 0;
        clearDiff();
    }

    private DiffStamp selectedDiff() {
        return entry == null || inspectedPath.isBlank() || status == null ? null
                : diffStamp(entry.id(), inspectedPath, preview == null || preview.changes().isEmpty() ? null : preview.id());
    }

    private DiffStamp diffStamp(String entryId, String path, String previewId) {
        return new DiffStamp(entryId, path, previewId, status.revision(), status.policyRevision(), owner);
    }

    private boolean currentDiff(DiffStamp stamp) {
        return authorityCurrent() && status != null && stamp.owner().equals(owner) && status.revision().equals(stamp.revision())
                && status.policyRevision().equals(stamp.policyRevision());
    }

    private void requestDiff() {
        if (!browseable()) return;
        DiffStamp selected = selectedDiff();
        if (selected == null) { clearDiff(); return; }
        if (selected.equals(diffStamp) && (diffLoading || diffDocument != null)) return;
        if (preview != null && previewExpires <= client.getComposition().clock().millis()) {
            expiredPreview();
            return;
        }
        clearDiff();
        prefetched.clear();
        diffStamp = selected;
        PreparedDiff cached = selected.previewId() == null ? documents.get(selected) : null;
        if (cached != null) {
            diffDocument = cached.document();
            publish();
            prefetchDiff();
            return;
        }
        diffLoading = true;
        publish();
        if (readingDiff == null) readDiff(selected);
    }

    private void readDiff(DiffStamp selected) {
        long request = ++readingGeneration;
        readingDiff = selected;
        Async<PreparedDiff> reading;
        try {
            reading = Objects.requireNonNull(feature.diff(selected.entryId(), selected.path(), selected.previewId()), "File Change Is Unavailable")
                    .thenCompose(value -> {
                        if (!selected.entryId().equals(value.entryId()) || !selected.path().equals(value.path()) || !Objects.equals(selected.previewId(), value.previewId())) {
                            throw new IllegalStateException("File Change Does Not Match This Selection");
                        }
                        return AsyncTools.supply(client.getComposition().scheduler(), () -> new PreparedDiff(value, RewindDiffDocument.from(value)));
                    });
        } catch (RuntimeException failure) {
            reading = Async.failed(failure);
        }
        AsyncTools.withTimeout(reading, client.getComposition().scheduler(), Duration.ofSeconds(120))
                .whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (request != readingGeneration || !currentDiff(selected)) return;
                    readingDiff = null;
                    boolean selectedNow = selected.equals(diffStamp) && selected.equals(selectedDiff());
                    if (selected.previewId() != null && (!selectedNow || previewExpires <= client.getComposition().clock().millis())) {
                        if (selectedNow) expiredPreview();
                    } else {
                        if (failure == null && selected.previewId() == null) remember(selected, value);
                        if (selectedNow) {
                            diffLoading = false;
                            if (failure == null) diffDocument = value.document();
                            else diffError = message(failure);
                            publish();
                        }
                    }
                    if (diffLoading && diffStamp != null && diffStamp.equals(selectedDiff())) {
                        PreparedDiff cached = diffStamp.previewId() == null ? documents.get(diffStamp) : null;
                        if (cached != null) {
                            diffLoading = false;
                            diffDocument = cached.document();
                            publish();
                        } else readDiff(diffStamp);
                    }
                    if (failure == null && readingDiff == null) prefetchDiff();
                }));
    }

    private void prefetchDiff() {
        if (!browseable() || readingDiff != null || diffLoading || diffDocument == null || diffStamp == null || diffStamp.previewId() != null) return;
        List<RewindView.Event> events = view.fileEvents();
        int selected = -1;
        for (int index = 0; index < events.size(); index++) if (events.get(index).id().equals(entry.id())) { selected = index; break; }
        if (selected < 0) return;
        for (int index : new int[]{selected - 1, selected + 1}) {
            if (index < 0 || index >= events.size()) continue;
            DiffStamp neighbor = diffStamp(events.get(index).id(), inspectedPath, null);
            if (!documents.containsKey(neighbor) && prefetched.add(neighbor)) {
                readDiff(neighbor);
                return;
            }
        }
    }

    private void remember(DiffStamp stamp, PreparedDiff value) {
        int chars = documentSize(value);
        if (chars > 2 * 1024 * 1024) return;
        PreparedDiff previous = documents.remove(stamp);
        if (previous != null) documentChars -= documentSize(previous);
        while (!documents.isEmpty() && (documents.size() >= 8 || documentChars + chars > 2 * 1024 * 1024)) {
            DiffStamp oldest = documents.keySet().iterator().next();
            documentChars -= documentSize(documents.remove(oldest));
        }
        documents.put(stamp, value);
        documentChars += chars;
    }

    private static int documentSize(PreparedDiff value) {
        return value.document().text().length() + Objects.requireNonNullElse(value.source().before().text(), "").length()
                + Objects.requireNonNullElse(value.source().after().text(), "").length();
    }

    private void showActions() {
        if (closed) return;
        if (actionsPopup == null) {
            actionsPopup = new PopupWidget.Builder("Rewind Actions").size(460, 360).setResizable(true).build();
            for (Action action : List.of(Action.ENABLE, Action.SETTINGS, Action.CAPTURE, Action.REFRESH, Action.FILE_HISTORY,
                    Action.ALL, Action.DETAILS, Action.RECOVER, Action.RETRY, Action.RETRY_DIFF)) {
                MountableButtonWidget widget = new MountableButtonWidget.Builder("").onClick(() -> {
                    hidePopup(actionsPopup);
                    act(action);
                }).build();
                actionWidgets.put(action, widget);
                actionsPopup.addRow(new PopupWidget.PopupRow.Builder("", widget).id(action.name()).build());
            }
        }
        updateActions();
        showPopup(actionsPopup);
    }

    private void updateActions() {
        if (actionsPopup == null) return;
        actionWidgets.forEach((action, widget) -> {
            Control control = controls.get(action);
            widget.setName(control == null ? "" : control.label());
            widget.setActive(control != null && control.active());
            actionsPopup.setRowVisibility(action.name(), control != null && control.visible());
        });
    }

    private void makePolicy(RewindModels.Policy policy) {
        policyBase = policy;
        if (policySetting == null) {
            dependencies = new ToggleWidget.Builder().build();
            includes = input("", 16384);
            excludes = input("", 16384);
            retention = input("", 8);
            checkpoints = input("", 8);
            allowance = input("", 40);
            policySetting = new PopupWidget.Builder("Tracking Settings").size(560, 400).setResizable(true).build();
            row(policySetting, "Worlds Stay Excluded", "Records Configs, Scripts And Selected Data. World Saves Are Not Recorded");
            control(policySetting, "Include Paths", "Files Or Folders Inside The Server Folder, Separated By Commas", includes);
            control(policySetting, "Exclude Paths", "Files Or Folders To Skip, Even When Included Above", excludes);
            control(policySetting, "History Days", "Days To Keep Saved Changes", retention);
            control(policySetting, "Checkpoint Hours", "Hours Between Saved Recovery Checkpoints", checkpoints);
            allowanceLabel = new MountableButtonWidget.Builder("Allowance MiB").description("Maximum History Storage").addWidget(allowance).build();
            policySetting.addRow("", allowanceLabel);
            control(policySetting, "Keep Dependency Files", "Keep JARs For Offline Recovery", dependencies);
            row(policySetting, "Also Skipped", "Logs, Caches And Generated Files");
            row(policySetting, "Databases", "Use A Database Backup To Keep Related Data Consistent");
            policySave = action(policySetting, "Save Settings", "", () -> savePolicy(policyExactBytes), true);
        }
        dependencies.setValue(policy.retainDependencies());
        includes.setText(ruleText(policy.includes()));
        excludes.setText(ruleText(policy.excludes()));
        retention.setText(Integer.toString(policy.retentionDays()));
        checkpoints.setText(Integer.toString(policy.checkpointHours()));
        BigInteger[] size = new BigInteger(policy.maxBytes()).divideAndRemainder(MIB);
        policyExactBytes = size[1].signum() != 0;
        allowance.setText(policyExactBytes ? policy.maxBytes() : size[0].toString());
        allowanceLabel.setName(policyExactBytes ? "Allowance Bytes" : "Allowance MiB");
    }

    private void showTracking() {
        if (status == null || !authorityCurrent()) return;
        if (policySetting == null) makePolicy(status.policy());
        showPopup(policySetting);
    }

    private void showDetails() {
        if (shownDetails.isEmpty() || !authorityCurrent()) return;
        if (detailPopup == null) {
            detailPopup = new PopupWidget.Builder("Rewind Issues").size(480, 300).setResizable(true).build();
            for (int index = 0; index < PAGE_SIZE; index++) {
                MountableButtonWidget widget = new MountableButtonWidget.Builder("").build();
                widget.setClickableSurface(false);
                detailRows.add(widget);
                detailPopup.addRow(new PopupWidget.PopupRow.Builder("", widget).id("detail-" + index).build());
            }
            detailBack = new MountableButtonWidget.Builder("Previous").onClick(() -> { if (detailPage > 0) { detailPage--; updateDetails(); } }).build();
            detailNext = new MountableButtonWidget.Builder("Next").onClick(() -> { if ((detailPage + 1) * PAGE_SIZE < shownDetails.size()) { detailPage++; updateDetails(); } }).build();
            detailPopup.addRow(new PopupWidget.PopupRow.Builder("", detailBack).id("previous").build());
            detailPopup.addRow(new PopupWidget.PopupRow.Builder("", detailNext).id("next").build());
        }
        updateDetails();
        showPopup(detailPopup);
    }

    private void updateDetails() {
        if (detailPopup == null) return;
        int start = detailPage * PAGE_SIZE;
        for (int index = 0; index < PAGE_SIZE; index++) {
            boolean visible = start + index < shownDetails.size();
            detailPopup.setRowVisibility("detail-" + index, visible);
            if (!visible) continue;
            Detail detail = shownDetails.get(start + index);
            MountableButtonWidget widget = detailRows.get(index);
            widget.setName(detail.name());
            widget.setDescription(detail.description());
        }
        detailBack.setName("Previous • " + (detailPage + 1) + " / " + Math.max(1, (shownDetails.size() + PAGE_SIZE - 1) / PAGE_SIZE));
        detailPopup.setRowVisibility("previous", shownDetails.size() > PAGE_SIZE);
        detailPopup.setRowVisibility("next", shownDetails.size() > PAGE_SIZE);
        detailBack.setVisible(shownDetails.size() > PAGE_SIZE);
        detailNext.setVisible(shownDetails.size() > PAGE_SIZE);
        detailBack.setActive(detailPage > 0);
        detailNext.setActive((detailPage + 1) * PAGE_SIZE < shownDetails.size());
    }

    private void showPopup(PopupWidget popup) {
        Screen target = screen.get();
        if (target == null || closed) return;
        popup.setWidth(Math.min(popup.getWidth(), Math.max(100, target.width - 24)));
        popup.fitContentHeight(Math.max(80, Math.min(popup.getHeight(), target.height - 24)));
        popup.setPosition(Math.max(8, (target.width - popup.getWidth()) / 2), Math.max(8, (target.height - popup.getHeight()) / 2));
        target.remove(popup);
        target.addDrawableChild(popup);
        popup.show();
    }

    private void hidePopup(PopupWidget popup) {
        if (popup == null) return;
        popup.hideImmediately();
        Screen target = screen.get();
        if (target != null) target.remove(popup);
    }

    private static boolean savedPoint(RewindModels.Entry point) {
        return !point.changes().isEmpty() || point.checkpoint() || !point.reason().equalsIgnoreCase("Automatic Capture");
    }

    private void updateGaps() {
        Set<Detail> next = new LinkedHashSet<>();
        Set<RewindModels.Gap> current = new LinkedHashSet<>(status.gaps());
        current.forEach(gap -> next.add(gapDetail(gap, false)));
        next.addAll(recordingGaps);
        if (entry != null) entry.gaps().forEach(gap -> next.add(gapDetail(gap, !current.contains(gap))));
        gaps = List.copyOf(next);
    }

    private Detail gapDetail(RewindModels.Gap gap, boolean earlier) {
        String reason = gap.reason();
        if (reason.equalsIgnoreCase("Rewind Refuses Hard Linked Files") || reason.equalsIgnoreCase("Rewind Refuses Hard-Linked Files")) {
            reason = "Skipped This File Because Its Data Is Shared With Another File";
        } else if (reason.equalsIgnoreCase("Database Capture Requires A Proven Consistent Snapshot")
                || reason.equalsIgnoreCase("Database configuration requires a proven consistent snapshot, which is unavailable")) {
            reason = "Skipped This Database File. Use A Database Backup To Save It Safely";
        }
        if (gap.path().isBlank()) {
            String from = "Capture unavailable from ";
            String since = "Capture unavailable since ";
            if (reason.startsWith(from)) {
                int split = reason.indexOf(" to ", from.length());
                int end = split < 0 ? -1 : reason.indexOf(": ", split + 4);
                if (end > split) return new Detail("Recording Interrupted", date(reason.substring(from.length(), split)) + " → " + date(reason.substring(split + 4, end)) + ". Reason: " + reason.substring(end + 2));
            }
            if (reason.startsWith(since)) {
                int end = reason.indexOf(": ", since.length());
                if (end > 0) return new Detail("Recording Paused", "Since " + date(reason.substring(since.length(), end)) + ". Reason: " + reason.substring(end + 2));
            }
            return new Detail("Recording Interrupted", reason);
        }
        if (reason.equals("A selected directory is now a regular file and cannot prove descendant absence")) reason = "A File Replaced This Folder. Rewind Could Not Check The Files That Were Inside It";
        return new Detail((earlier ? "At This Point • " : "") + gap.path(), reason);
    }

    private static String pointDescription(RewindModels.Entry point) {
        String reason = point.reason();
        String label = pointLabel(point);
        if (!reason.isBlank() && !reason.equalsIgnoreCase("Manual Capture") && !reason.equalsIgnoreCase("Automatic Capture")) label += " • " + reason;
        return label + (point.changes().isEmpty() ? " • No File Content Changes" : " • " + point.changes().size() + " Changed Files");
    }

    private static String pointLabel(RewindModels.Entry point) {
        String reason = point.reason().toLowerCase(Locale.ROOT);
        if (reason.contains("pre-restore") || reason.contains("pre_restore") || reason.contains("before restore")) return "Before Restore";
        if (reason.contains("manual")) return "Manual Save";
        if (reason.contains("restore")) return "After Restore";
        if (point.checkpoint()) return "Recovery Checkpoint";
        if (point.changes().isEmpty()) return point.gaps().isEmpty() ? "File Details Updated" : "Recording Resumed";
        return "Automatic Changes";
    }

    private String date(String value) {
        return dates.computeIfAbsent(value, timestamp -> {
            try {
                return DATE.format(parseInstant(timestamp).atZone(displayZone));
            } catch (RuntimeException failure) {
                if (!timestamp.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}([.][0-9]+)?(Z|[+-][0-9]{2}:[0-9]{2})")) return timestamp;
                int month = Integer.parseInt(timestamp.substring(5, 7));
                int day = Integer.parseInt(timestamp.substring(8, 10));
                if (month < 1 || month > 12 || day < 1 || day > 31) return timestamp;
                String[] months = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
                String offset = timestamp.endsWith("Z") ? "Z" : timestamp.substring(timestamp.length() - 6);
                String zone = offset.equals("Z") || offset.equals("+00:00") ? "UTC" : "UTC" + offset;
                return day + " " + months[month - 1] + " " + timestamp.substring(0, 4) + " • " + timestamp.substring(11, 16) + " " + zone;
            }
        });
    }

    private static Instant parseInstant(String value) {
        return Instant.parse(value.endsWith("+00:00") ? value.substring(0, value.length() - 6) + "Z" : value);
    }

    private static String words(String value) {
        String spaced = value.replace('_', ' ').replace('-', ' ');
        return spaced.isEmpty() ? "" : Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }

    private static String size(String value) {
        BigDecimal bytes = new BigDecimal(value);
        String[] units = {"B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB"};
        int unit = 0;
        while (bytes.compareTo(BigDecimal.valueOf(1024)) >= 0 && unit < units.length - 1) { bytes = bytes.divide(BigDecimal.valueOf(1024)); unit++; }
        return bytes.setScale(unit == 0 ? 0 : 1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + " " + units[unit];
    }

    private void savePolicy(boolean exactBytes) {
        if (!canChangePolicy()) return;
        RewindModels.Policy draft;
        try {
            int days = positive(retention.getText(), "History Days");
            int hours = positive(checkpoints.getText(), "Checkpoint Hours");
            BigInteger bytes = new BigInteger(allowance.getText().strip());
            if (!exactBytes) bytes = bytes.multiply(MIB);
            if (bytes.signum() <= 0) throw new IllegalArgumentException("Allowance Must Be A Positive Whole Number");
            draft = new RewindModels.Policy(status.policy().enabled(), rules(includes.getText()), rules(excludes.getText()), days, hours,
                    bytes.toString(), dependencies.getValue());
        } catch (RuntimeException failure) {
            new Notification.Builder().message("Check Tracking Settings").description(message(failure)).type(Notification.Type.WARN).cause(failure).build();
            return;
        }
        applyPolicy(draft);
    }

    private void setEnabled(boolean value) {
        if (!canChangePolicy()) return;
        RewindModels.Policy stored = status.policy();
        applyPolicy(new RewindModels.Policy(value, stored.includes(), stored.excludes(), stored.retentionDays(),
                stored.checkpointHours(), stored.maxBytes(), stored.retainDependencies()));
    }

    private void applyPolicy(RewindModels.Policy draft) {
        if (!canChangePolicy()) return;
        String revision = status.revision();
        String policyRevision = status.policyRevision();
        RewindModels.Policy stored = status.policy();
        invalidatePreview();
        run(() -> feature.setPolicy(revision, draft), value -> {
            admit(value);
            if (!value.policy().equals(draft) || !stored.equals(draft)
                    && (value.policyRevision().isBlank() || policyRevision.equals(value.policyRevision()))) {
                throw new IllegalStateException(value.reason().isBlank() ? "Tracking Settings Were Not Confirmed. Refresh History To Check Whether They Were Saved" : value.reason());
            }
            if (stored.equals(value.policy())) makePolicy(value.policy());
            outcome = stored.enabled() == value.policy().enabled() ? "Tracking Settings Saved"
                    : value.policy().enabled() ? "Rewind Enabled" : "Rewind Disabled";
        });
    }

    private void capture() {
        Set<String> prior = status == null ? Set.of() : new LinkedHashSet<>(status.entries().stream().map(RewindModels.Entry::id).toList());
        if (!available() || !guardClear() || !serverPendingId().isBlank() || !status.policy().enabled()) return;
        invalidatePreview();
        run(() -> feature.capture("Manual Capture"), value -> {
            admit(value);
            if (!value.available()) throw new IllegalStateException(value.reason().isBlank() ? "Rewind Could Not Confirm The New Saved Point. Refresh History To Check" : value.reason());
            outcome = value.entries().stream().anyMatch(point -> !prior.contains(point.id())) ? "Saved Current Point" : "No New Changes Since The Latest Point";
        });
    }

    private void select(RewindModels.Entry selected) {
        select(selected, null);
    }

    private void select(RewindModels.Entry selected, PointSelection selection) {
        if (!browseable()) return;
        if (entry != null && entry.id().equals(selected.id())) return;
        if (entry != null) pointSelections.put(entry.id(), new PointSelection(inspectedPath, fileHistory));
        entry = selected;
        if (selection != null) {
            inspectedPath = selection.path();
            fileHistory = selection.fileHistory();
        }
        clearDiff();
        if (entry.changes().stream().noneMatch(change -> change.path().equals(inspectedPath))) inspectedPath = "";
        if (inspectedPath.isBlank() && !entry.changes().isEmpty()) inspectedPath = entry.changes().getFirst().path();
        outcome = "";
        paths.clear();
        allFiles = false;
        invalidatePreview();
        updateGaps();
        requestDiff();
        publish();
    }

    private void requestPreview() {
        if (!available() || entry == null || !allFiles && (paths.isEmpty() || paths.size() > MAX_RESTORE_PATHS)) return;
        String entryId = entry.id();
        String revision = status.revision();
        List<String> selected = allFiles ? List.of() : List.copyOf(paths);
        invalidatePreview();
        run(() -> feature.preview(entryId, selected), value -> {
            if (!entryId.equals(value.entryId()) || value.id().isBlank()) throw new IllegalStateException("Preview Does Not Match The Selected Point. Refresh And Preview Again");
            if (!revision.equals(value.revision())) throw new IllegalStateException("Server History Changed. Refresh And Preview Again");
            long expires = parseInstant(value.expires()).toEpochMilli();
            if (expires <= client.getComposition().clock().millis()) throw new IllegalStateException("Preview Expired. Preview Again");
            if (value.changes().isEmpty() && value.missing().isEmpty()) {
                outcome = "Files Already Match This Point";
                return;
            }
            preview = value;
            previewExpires = expires;
            previewExpiry = client.getComposition().scheduler().schedule(() -> ScreenManager.getInstance().execute(() -> {
                if (authorityCurrent() && preview == value) expiredPreview();
            }), Duration.ofMillis(Math.max(1, previewExpires - client.getComposition().clock().millis())));
            if (!value.changes().isEmpty()) {
                if (value.changes().stream().noneMatch(change -> change.path().equals(inspectedPath))) inspectedPath = "";
                if (inspectedPath.isBlank()) inspectedPath = value.changes().getFirst().path();
            }
            List<Detail> details = new ArrayList<>();
            value.missing().forEach(missing -> details.add(new Detail("Missing: " + missing.path(), missing.reason() + dependencyIdentity(missing))));
            value.warnings().forEach(warning -> details.add(new Detail("Warning", warning)));
            previewDetails = List.copyOf(details);
            detailPage = 0;
            outcome = "Restore Review Is Ready";
        });
    }

    private boolean restorable() {
        return available() && criticalReady() && guardClear() && !pending() && preview != null && preview.canRestore()
                && preview.missing().isEmpty() && !preview.changes().isEmpty() && previewExpires > client.getComposition().clock().millis();
    }

    private void confirmRestore() {
        if (!restorable()) {
            expiredPreview();
            return;
        }
        RewindModels.Preview selected = preview;
        long request = generation;
        ToggleWidget stopped = new ToggleWidget.Builder().toggled(false).build();
        PopupWidget.Builder builder = new PopupWidget.Builder("Restore Tracked Files").width(480).setResizable(true);
        builder.addRow("", new MountableButtonWidget.Builder(allFiles ? "All Tracked Files" : "Selected Changes")
                .description(selected.changes().size() + " Files Will Change. A Pre-Restore Point Is Kept For Undo").build());
        builder.addRow("", new MountableButtonWidget.Builder("Server Is Stopped")
                .description("Confirm You Stopped The Server. Rewind Checks Again Before Changing Files").addWidget(stopped).build());
        builder.addTitleAction("Confirm Restore", () -> {
            if (!current(request) || preview != selected || !restorable()) {
                dismissConfirmation();
                expiredPreview();
                return;
            }
            if (!stopped.getValue()) {
                new Notification("Stop Server First", "Stop The Server, Then Confirm It Is Stopped In The Restore Window", Notification.Type.WARN);
                return;
            }
            String operation;
            try {
                operation = RewindFeatures.operationId();
                if (operation == null || !operation.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")) {
                    throw new IllegalStateException("Rewind Could Not Safely Start The Restore. Close And Reopen Server Settings");
                }
            } catch (RuntimeException failure) {
                error = message(failure);
                dismissConfirmation();
                publish();
                return;
            }
            dismissConfirmation();
            invalidatePreview();
            run(() -> feature.restore(selected.id(), operation), value -> restoreResult(value, operation, false));
        }, PopupWidget.TitleActionRole.DESTRUCTIVE);
        showConfirmation(builder);
    }

    private void confirmRecovery() {
        if (!canRecover()) return;
        String operation = pendingId();
        if (operation.isBlank()) return;
        long request = generation;
        ToggleWidget stopped = new ToggleWidget.Builder().toggled(false).build();
        PopupWidget.Builder builder = new PopupWidget.Builder("Recover Restore").width(480).setResizable(true);
        builder.addRow("", new MountableButtonWidget.Builder("Restore Request").description(operation).build());
        builder.addRow("", new MountableButtonWidget.Builder("Server Is Stopped")
                .description("Confirm The Server Is Stopped Before Recovering The Existing Restore").addWidget(stopped).build());
        builder.addRow("", new MountableButtonWidget.Builder("Review History After Recovery")
                .description("Recovery May Return Files To Pre-Restore Values. Unexpected Edits Are Preserved").build());
        builder.addTitleAction("Confirm Recovery", () -> {
            if (!current(request) || !canRecover() || !operation.equals(pendingId())) {
                dismissConfirmation();
                return;
            }
            if (!stopped.getValue()) {
                new Notification("Stop Server First", Notification.Type.WARN);
                return;
            }
            dismissConfirmation();
            invalidatePreview();
            run(() -> feature.recover(operation), value -> restoreResult(value, operation, true));
        }, PopupWidget.TitleActionRole.DESTRUCTIVE);
        showConfirmation(builder);
    }

    private void restoreResult(RewindModels.Status value, String operation, boolean recovery) {
        admit(value);
        RewindModels.Settlement settlement = value.settledOperation();
        if (settlement != null && operation.equals(settlement.operationId())) {
            outcome = switch (settlement.outcome()) {
                case "committed" -> "Restore Finished. Select The Pre-Restore Point To Undo";
                case "rolled_back" -> "Restore Rolled Back. Review Files And History Before Restoring Again";
                case "rejected" -> "Restore Request Rejected. Review The Server Notice Before Restoring Again";
                default -> "Restore Outcome Unknown. Refresh Rewind To Check";
            };
        } else outcome = recovery ? "Recovery Was Not Confirmed. Check The Listed Restore Requests" : "Restore Was Not Confirmed. Check Recovery";
        if (pending()) outcome += operation.equals(pendingId()) ? ". This Request Still Needs Recovery" : ". Another Restore Request Needs Recovery";
        if (!value.available()) error = value.reason().isBlank() ? "History Is Unavailable. Review The Restore Result And Refresh Rewind" : value.reason();
    }

    private void expiredPreview() {
        if (preview == null || previewExpires > client.getComposition().clock().millis()) return;
        error = "Preview Expired. Preview Again";
        invalidatePreview();
        requestDiff();
        publish();
    }

    private void showConfirmation(PopupWidget.Builder builder) {
        dismissConfirmation();
        Screen target = screen.get();
        if (target == null || closed) return;
        confirmation = builder.onClose(this::dismissConfirmation).build();
        target.addDrawableChild(confirmation);
        confirmation.show();
    }

    private void dismissConfirmation() {
        PopupWidget current = confirmation;
        confirmation = null;
        if (current == null) return;
        current.hideImmediately();
        Screen target = screen.get();
        if (target != null) target.remove(current);
    }

    private static int boundedPage(int page, int size) {
        return Math.min(page, Math.max(0, (size - 1) / PAGE_SIZE));
    }

    private static TextInputWidget input(String text, int limit) {
        return new TextInputWidget.Builder().maxLength(Math.max(limit, text.length())).text(text).size(limit <= 40 ? 88 : 240, 22).build();
    }

    private static void row(PopupWidget setting, String name, String description) {
        setting.addRow("", new MountableButtonWidget.Builder(name).description(description).build());
    }

    private static void control(PopupWidget setting, String name, String description, AnimatedWidget widget) {
        setting.addRow("", new MountableButtonWidget.Builder(name).description(description).addWidget(widget).build());
    }

    private static MountableButtonWidget action(PopupWidget setting, String name, String description, Runnable click, boolean active) {
        MountableButtonWidget widget = new MountableButtonWidget.Builder(name).description(description).onClick(click).build();
        widget.setActive(active);
        setting.addRow("", widget);
        return widget;
    }

    private static int positive(String value, String label) {
        try {
            int parsed = Integer.parseInt(value.strip());
            if (parsed > 0) return parsed;
        } catch (NumberFormatException ignored) {
        }
        throw new IllegalArgumentException(label + " Must Be A Positive Whole Number");
    }

    private static List<String> rules(String value) {
        Set<String> result = new LinkedHashSet<>();
        List<String> values = new ArrayList<>();
        StringBuilder item = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < value.length(); index++) {
            char next = value.charAt(index);
            if (next == '"') {
                if (quoted && index + 1 < value.length() && value.charAt(index + 1) == '"') {
                    item.append('"');
                    index++;
                } else quoted = !quoted;
            } else if (next == ',' && !quoted) {
                values.add(item.toString());
                item.setLength(0);
            } else item.append(next);
        }
        if (quoted) throw new IllegalArgumentException("Close The Double Quotes Around Each Path");
        values.add(item.toString());
        for (String raw : values) {
            String path = raw.strip();
            if (path.isBlank()) continue;
            if (path.startsWith("/") || path.contains("\\") || path.contains(":") || List.of(path.split("/")).contains("..")) {
                throw new IllegalArgumentException("Use Relative Paths Inside This Server");
            }
            if (path.getBytes(StandardCharsets.UTF_8).length > 256) throw new IllegalArgumentException("Path Is Too Long. Use A Shorter Relative Path");
            result.add(path);
        }
        if (result.size() > 32) throw new IllegalArgumentException("Use At Most 32 Paths In Each List");
        return List.copyOf(result);
    }

    private static String ruleText(List<String> values) {
        return String.join(", ", values.stream().map(value -> "\"" + value.replace("\"", "\"\"") + "\"").toList());
    }

    private static String dependencyIdentity(RewindModels.Missing missing) {
        String identity = "";
        if (missing.provider() != null && !missing.provider().isBlank()) identity += " • " + missing.provider();
        if (missing.projectId() != null && !missing.projectId().isBlank()) identity += " • Project " + missing.projectId();
        if (missing.versionId() != null && !missing.versionId().isBlank()) identity += " • Version " + missing.versionId();
        if (missing.hash() != null && !missing.hash().isBlank()) identity += " • Hash " + missing.hash();
        return identity;
    }

    private static String message(Throwable failure) {
        while (failure.getCause() != null && failure.getCause() != failure) failure = failure.getCause();
        return failure.getMessage() == null || failure.getMessage().isBlank() ? "Rewind Could Not Finish The Request. Refresh History To Check Its Result" : failure.getMessage();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        generation++;
        clearDiff();
        dismissConfirmation();
        hidePopup(policySetting);
        hidePopup(detailPopup);
        hidePopup(actionsPopup);
        host.removeAuthStateListener(authListener);
        status = null;
        savedPoints = List.of();
        recordingReports = 0;
        pointSelections.clear();
        pointTitles.clear();
        recordingGaps = List.of();
        entry = null;
        invalidateDocuments();
        dates.clear();
        pointTimes.clear();
        timelineStatus = null;
        timelineEvents = List.of();
        fileTimelineStatus = null;
        fileTimelinePath = "";
        fileTimelineEvents = List.of();
        invalidatePreview();
    }

    private record DiffStamp(String entryId, String path, String previewId, String revision, String policyRevision, Stamp owner) {}
    private record PreparedDiff(RewindModels.FileDiff source, RewindDiffDocument document) {}
    private record PointSelection(String path, boolean fileHistory) {}
    private record Detail(String name, String description) {}
    private record Stamp(String serverId, String session, String account, Object api, long generation) {}
}
