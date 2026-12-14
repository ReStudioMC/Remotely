package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.resync.ReSyncAgentScope;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import restudio.rebase.agent.AgentApproval;
import restudio.rebase.agent.AgentAccess;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentClient;
import restudio.rebase.agent.AgentControllerConnection;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentThreadStore;
import restudio.rebase.agent.AgentTaskView;
import restudio.rebase.agent.AgentTargets;
import restudio.rebase.agent.AgentToggles;
import restudio.rebase.agent.AgentToggles.Mode;
import restudio.rebase.agent.AgentUpdate;
import restudio.rebase.agent.runtime.AgentConsent;
import restudio.rebase.agent.AgentAvailability;
import restudio.rebase.agent.AgentRedaction;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.agent.AgentPack;
import restudio.rebase.agent.AgentTask;
import restudio.rebase.agent.AgentToolProvider.RetainedTask;
import restudio.rebase.agent.EffectiveCapabilityCatalog;
import restudio.rebase.agent.server.AgentServerRegistry;
import restudio.rebase.agent.server.ServerAgentTools;
import restudio.rebase.ui.widgets.editor.TextAreaWidget;
import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.PanelContent;
import restudio.rescreen.ui.rescreen.PanelSection;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public final class AgentSettingsController {
    private static final String USER_DISCONNECTED = "Disconnected By You";
    enum Replacement {
        NEW_CHAT("New Chat", "newchat.png", "Agent Launch Changed. Start A New Chat"),
        CHOOSE("Choose Agent", "search.png", "Choose An Agent For A New Chat");

        final String label;
        final String icon;
        final String detail;

        Replacement(String label, String icon, String detail) {
            this.label = label;
            this.icon = icon;
            this.detail = detail;
        }
    }

    private enum Scope { PRODUCT, PROFILE, SESSION }

    record Selection(AgentClient service, AgentThread thread, long generation, long turn) {
        static Selection capture(AgentClient service, AgentThread thread) {
            AgentThread.Snapshot snapshot = thread == null ? null : thread.snapshot();
            return new Selection(service, thread, snapshot == null ? -1 : snapshot.generation(), snapshot == null ? -1 : snapshot.turn().id());
        }

        boolean current(AgentClient owner) {
            if (owner != service || owner.session() != thread) return false;
            if (thread == null) return true;
            AgentThread.Snapshot now = thread.snapshot();
            return generation == now.generation() && turn == now.turn().id();
        }
    }

    private enum OpenMode { AUTOMATIC, NEW_CHAT, SWITCH, RETRY }
    private record PendingOpen(long operation, Selection origin, AgentProfile profile, AgentAccess.Identity identity,
                               AgentConsent.Principal principal, String serverId, OpenMode mode) {
        boolean explicit() { return mode != OpenMode.AUTOMATIC; }
    }
    private record RequestedProfile(Selection origin, AgentProfile profile, OpenMode mode) { }
    private record Opened(AgentClient service, AgentThreadStore.Owner owner, String id, String serverId, AgentProfile profile) { }
    private record ConnectionAttempt(AgentClient service, AgentThread thread, long previousGeneration) { }
    private record OpenChoice(AgentClient service, AgentProfile profile) { }
    private record OpenFailure(OpenChoice choice, String detail) { }
    private Opened opened;
    private Opened previousOpen;
    private PendingOpen pendingOpen;
    private ConnectionAttempt connectionAttempt;
    private OpenChoice automaticOpen;
    private RequestedProfile requestedProfile;
    private OpenFailure openFailure;
    private String panelServer = "";
    private long openOperation;

    private final Supplier<AgentClient> services;
    private final AgentForm connection = new AgentForm.Builder("Agent Connection").build();
    private final AgentForm access = new AgentForm.Builder("Tools And Access").build();
    private final AgentForm approvals = new AgentForm.Builder("Approvals").build();
    private final AgentForm tasks = new AgentForm.Builder("Tasks").build();
    private final AgentForm recovery = new AgentForm.Builder("Task Recovery").build();
    private List<RetainedTask> recoveryStamp;
    private final AgentForm activity = new AgentForm.Builder("Agent Activity").build();
    private ActivityStamp activityStamp;
    private final Map<String, ActivityRow> activityRows = new LinkedHashMap<>();
    private final Map<String, AgentPackRow> packRows = new LinkedHashMap<>();
    private final Map<String, AgentPackRow> targetPackRows = new LinkedHashMap<>();
    private final Map<String, AgentApprovalRow> approvalRows = new LinkedHashMap<>();
    private final Map<String, TaskRow> taskRows = new LinkedHashMap<>();
    private final Map<String, GrantRow> grantRows = new LinkedHashMap<>();
    private final Map<String, ToolRow> toolRows = new LinkedHashMap<>();
    private final Map<String, ServerRow> serverRows = new LinkedHashMap<>();
    private final Map<String, MountableButtonWidget> notes = new LinkedHashMap<>();
    private final Map<String, PopupRow> noteRows = new LinkedHashMap<>();
    private final MountableButtonWidget status = text("Agent Host Unavailable");
    private final IconButton reconnect = AgentPane.icon("reload.png", "Retry Connection", () -> retryFromPanel(panelServer));
    private final IconButton disconnect = AgentPane.icon("stop.png", "Disconnect Agent", this::disconnect);
    private final DropDownWidget<Scope> scope;
    private final IconButton clearTools = AgentPane.icon("close.png", "Disable All Tools In This Conversation", () -> operate(() -> {
        AgentThread owner = requireSession();
        for (AgentCapability tool : owner.activeTools()) owner.setToolEnabled(tool.id(), false);
    }));
    private final MountableButtonWidget toolSummary = card("No Tools Enabled", "");
    private final TextInputWidget toolSearch = new TextInputWidget.Builder().placeholder("Search Features, Tools And Servers").maxLength(256).entranceAnimation(false).build();
    private final ToggleWidget serverToggle;
    private final MountableButtonWidget serverUse;
    private final IconButton readAccess = AgentPane.icon("info.png", "Review Server Read Access", this::reviewReadAccess);
    private final PopupRow scopeRow;
    private final PopupRow emptyApproval = row("approval-empty", text("No Pending Approvals"));
    private final PopupRow emptyTask = row("task-empty", text("No Agent Tasks"));
    private String chosenServer = "";
    private AgentForm serverForm;
    private ServerEditorStamp editorStamp;
    private record ServerEditorStamp(AgentForm form, Object packs, Object grants, String revision) {}
    private boolean serverSyncing;
    private Map<String, PopupRow> packList = Map.of();
    private List<PopupRow> targetPackList = List.of();
    private List<PopupRow> globalGrantList = List.of();
    private List<PopupRow> localGrantList = List.of();
    private List<PopupRow> serverList = List.of();
    private Map<String, List<ToolRow>> toolsByPack = Map.of();
    private final Map<String, PanelSection> sections = new LinkedHashMap<>();
    private final Map<String, Boolean> beforeSearch = new LinkedHashMap<>();
    private PopupRow integrationsRow;
    private AccessStamp accessStamp;
    private record AccessStamp(AgentThread session, Object packs, Object grants, Object servers, String catalog, String query) {}
    private Object serverStamp;
    private ReScreen screen;
    private Runnable refresh = () -> {};
    private AgentForm detailPopup;
    private AgentThread detailOwner;
    private AgentContext detailContext;
    private AgentClient service;
    private AgentThread session;
    private View view;
    private boolean active;
    private boolean requested;
    private boolean accessRequested;
    private boolean loading;
    private boolean syncing;
    private AgentThread observedSession;
    private Runnable stopObservation = () -> {};
    private record BackgroundRecovery(AgentClient service, AgentThread thread, long generation, AgentContext context, long until) { }
    private BackgroundRecovery backgroundRecovery;
    private AgentClient backgroundOpened;
    private record BackgroundSelection(AgentThreadStore.Owner owner, String server, String id, AgentProfile profile, AgentThread.Settings settings) { }
    private BackgroundSelection backgroundSelection;
    private final Consumer<AgentThread.Snapshot> sessionListener = snapshot -> ScreenManager.getInstance().execute(() -> {
        if (!active || session == null || observedSession != session || !session.snapshot().equals(snapshot)) return;
        taskRows.values().forEach(TaskRow::validateDetails);
        nextRefresh = 0;
    });
    private long generation;
    private long nextRefresh;
    private String displayedCatalog = "";
    private List<AgentCapability> displayedActive;
    private Object packStamp;
    private List<AgentApproval> approvalStamp = List.of();
    private List<AgentTaskView> taskStamp = List.of();
    private Object grantStamp;

    private final Consumer<AgentForm> present;
    private final Consumer<Replacement> replace;
    private final Predicate<String> hasDraft;

    AgentSettingsController(Supplier<AgentClient> services, Consumer<AgentForm> present, Consumer<Replacement> replace, Predicate<String> hasDraft) {
        this.replace = replace;
        this.hasDraft = hasDraft;
        this.present = present;
        this.services = Objects.requireNonNull(services, "services");
        syncing = true;
        toolSearch.setHeight(18);
        toolSearch.setOnChange(() -> {
            serverStamp = null;
            renderServers();
            renderAccess();
        });
        scope = new DropDownWidget.Builder<>(Arrays.asList(Scope.values())).selectedItem(Scope.PROFILE)
                .displayFunction(AgentSettingsController::scopeName).onSelectionChanged(value -> {
                    if (syncing) return;
                    renderPacks();
                    renderAccess();
                }).entranceAnimation(false).build();
        scope.setHint("Off Hides The Whole Group. Ask Requires Approval. On Allows Use When Every Level Permits It");
        scopeRow = new PopupRow.Builder("Applies To", scope).id("scope").build();
        serverToggle = new ToggleWidget.Builder().onChange(enabled -> {
            if (!serverSyncing) selectTarget(chosenServer, enabled);
        }).entranceAnimation(false).build();
        serverUse = new MountableButtonWidget.Builder("Share With The Agent").addWidget(readAccess).addWidget(serverToggle).build();
        serverUse.setEnableHoverColors(false);
        serverUse.setCursorHoverReactive(false);
        serverUse.entranceAnimationEnabled = false;
        toolSummary.addMountedWidget(clearTools);
        status.addMountedWidget(disconnect);
        status.addMountedWidget(reconnect);
        connection.setRows(List.of(row("status", status)));
        approvals.setRows(List.of(emptyApproval));
        tasks.setRows(List.of(emptyTask));
        access.setRows(List.of(row("search", toolSearch), note("access-empty", "Open An Agent Session To Configure Tools And Access", "")));
        reconnect.setActive(false);
        reconnect.setVisible(false);
        disconnect.setActive(false);
        clearTools.setActive(false);
        syncing = false;
    }

    void backgroundFromPanel(String serverId, boolean chatting) {
        if (!panelServer.equals(serverId)) {
            if (ReSyncAgentScope.restricted(panelServer) || ReSyncAgentScope.restricted(serverId)) {
                pendingOpen = null;
                automaticOpen = null;
                backgroundOpened = null;
                openOperation++;
            }
            panelServer = serverId;
        }
        AgentClient owner = services.get();
        if (!active || owner == null) return;
        if (ReSyncAgentScope.restricted(serverId) && owner.targets().snapshot().server(serverId) == null) return;
        if (!chatting) {
            if (pendingOpen != null && pendingOpen.explicit()) resumeOpen();
            return;
        }
        resumeOpen();
        AgentProfile selected = owner.directory().snapshot().selectedProfile();
        boolean selectedHere = requestedProfile != null && requestedProfile.profile().equals(selected) && requestedProfile.origin().current(owner);
        if (!selectedHere) requestedProfile = null;
        if (pendingOpen != null || owner.historyState().state() != AgentClient.HistoryState.READY
                || owner.targets().admission() != AgentServerRegistry.Admission.READY) return;
        AgentThread current = owner.session();
        AgentThread.Snapshot captured = current == null ? null : current.snapshot();
        if (selectedHere) {
            OpenMode mode = requestedProfile.mode();
            requestedProfile = null;
            backgroundOpened = owner;
            automaticOpen = new OpenChoice(owner, selected);
            startOpen(owner, serverId, current, selected, mode);
            return;
        }
        if (current != null && !ReSyncAgentScope.matches(serverId, current.settings())) {
            if (captured.turn().pending()) return;
            for (AgentThread candidate : owner.sessions().reversed()) {
                if (candidate.snapshot().state() != AgentThread.State.CLOSED && candidate.snapshot().profile().sameLaunch(selected)
                        && ReSyncAgentScope.matches(serverId, candidate.settings())) {
                    operate(() -> owner.selectSession(candidate.snapshot().id()), false);
                    return;
                }
            }
            if (selected == null || owner.conversationOwner() == null || matches(automaticOpen, owner, selected)) return;
            automaticOpen = new OpenChoice(owner, selected);
            startOpen(owner, serverId, current, selected, OpenMode.AUTOMATIC);
            return;
        }
        if (current == null && backgroundOpened != owner) {
            BackgroundSelection previous = backgroundSelection;
            if (previous != null && previous.owner().equals(owner.conversationOwner()) && previous.server().equals(serverId)) {
                for (AgentThread candidate : owner.sessions()) {
                    AgentThread.Snapshot observed = candidate.snapshot();
                    if (!observed.id().equals(previous.id()) || !observed.profile().equals(previous.profile())
                            || !candidate.settings().equals(previous.settings())) continue;
                    operate(() -> owner.selectSession(previous.id()), false);
                    return;
                }
            }
        }
        if (captured == null || captured.state() == AgentThread.State.CLOSED) {
            if (backgroundOpened == owner || matches(automaticOpen, owner, selected) || selected == null || owner.conversationOwner() == null) return;
            if (owner.availability(selected).state() != AgentAvailability.State.READY) return;
            backgroundOpened = owner;
            automaticOpen = new OpenChoice(owner, selected);
            startOpen(owner, serverId, current, selected, OpenMode.AUTOMATIC);
            return;
        }
        backgroundOpened = owner;
        AgentProfile saved = captured.profile();
        AgentThreadStore.Owner currentOwner = owner.conversationOwner();
        BackgroundSelection previous = backgroundSelection;
        AgentThread.Settings settings = current.settings();
        if (currentOwner != null && (previous == null || !currentOwner.equals(previous.owner()) || !serverId.equals(previous.server())
                || !captured.id().equals(previous.id()) || !saved.equals(previous.profile()) || !settings.equals(previous.settings()))) {
            backgroundSelection = new BackgroundSelection(currentOwner, serverId, captured.id(), saved, settings);
        }
        automaticOpen = null;
        boolean disconnected = captured.state() == AgentThread.State.DISCONNECTED;
        boolean retrying = disconnected && captured.detail().endsWith(". Reconnecting");
        boolean restore = captured.state() == AgentThread.State.NEW || disconnected && (captured.detail().equals("Saved Conversation. Reconnect To Continue")
                || captured.detail().equals("Agent Sign-In Changed. Reconnect To Continue"));
        if (!restore && !retrying || captured.turn().pending() || current.recoveryAvailable() || replacement(owner, captured) != null) {
            backgroundRecovery = null;
            return;
        }
        AgentContext context;
        try { context = current.observedContext(); }
        catch (IllegalStateException unavailable) { return; }
        if (context == null || backgroundRecovery != null && backgroundRecovery.service() == owner && backgroundRecovery.thread() == current
                && backgroundRecovery.generation() == captured.generation() && context.sameAccess(backgroundRecovery.context())) return;
        if (owner.availability(saved).state() != AgentAvailability.State.READY) return;
        backgroundRecovery = new BackgroundRecovery(owner, current, captured.generation(), context, System.nanoTime() + 10_000_000_000L);
        if (restore) operate(owner::reconnectInBackground, false);
    }

    boolean recovering(AgentThread thread) {
        return backgroundRecovery != null && backgroundRecovery.thread() == thread && backgroundRecovery.generation() == thread.snapshot().generation()
                && System.nanoTime() < backgroundRecovery.until();
    }

    void panelHidden() {
        backgroundOpened = null;
        if (requestedProfile != null || pendingOpen != null) {
            requestedProfile = null;
            pendingOpen = null;
            openOperation++;
        }
    }

    void profileSelectedFromPanel(AgentProfile selected, boolean newChat) {
        AgentClient owner = services.get();
        if (owner == null || !selected.equals(owner.directory().snapshot().selectedProfile())) return;
        sessionSelectedFromPanel();
        backgroundSelection = null;
        requestedProfile = new RequestedProfile(Selection.capture(owner, owner.session()), selected, newChat ? OpenMode.NEW_CHAT : OpenMode.SWITCH);
        automaticOpen = null;
    }

    void sessionSelectedFromPanel() {
        pendingOpen = null;
        requestedProfile = null;
        connectionAttempt = null;
        openFailure = null;
        openOperation++;
    }

    boolean connectionPending() { return pendingOpen != null || requestedProfile != null; }

    String connectionFailure(AgentClient owner, AgentProfile selected) {
        return openFailure != null && matches(openFailure.choice(), owner, selected) ? openFailure.detail() : "";
    }

    List<PopupRow> approvalRows() {
        if (approvalRows.isEmpty() || view == null || view.catalog() == null || !view.catalog().context().authority().current()) return List.of();
        AgentClient owner = services.get();
        return owner == service && owner.session() == session ? approvals.getRows() : List.of();
    }


    public String attention() {
        if (view == null || view.session() == null) return "";
        String pending = view.approvals().stream().filter(value -> value.state() == AgentApproval.State.PENDING).map(AgentApproval::id).sorted().collect(Collectors.joining(","));
        return pending.isEmpty() ? "" : view.snapshot().id() + ":" + view.snapshot().generation() + ":" + pending;
    }

    public Map<String, List<AgentForm>> sections() {
        requested = true;
        Map<String, List<AgentForm>> sections = new LinkedHashMap<>();
        sections.put("Connection", List.of(connection));
        sections.put("Approvals", List.of(approvals));
        sections.put("Tools And Access", List.of(access));
        sections.put("Tasks", List.of(tasks, recovery));
        sections.put("Activity", List.of(activity));
        return Map.copyOf(sections);
    }

    void integrations(Runnable action) {
        integrationsRow = row("integrations", AgentPane.field("MCP Integrations", "Manage External Tools For This Agent",
                AgentPane.icon("edit.png", "Manage MCP Integrations", action)));
        accessStamp = null;
    }

    void requestSection(String id) {
        if (accessRequested || !id.equals("Tools And Access")) return;
        accessRequested = true;
        try {
            if (!current(view)) {
                invalidateView();
                return;
            }
        } catch (RuntimeException unavailable) {
            invalidateView();
            return;
        }
        renderTools();
    }

    public void activate(ReScreen screen, Runnable refresh) {
        this.screen = screen;
        this.refresh = refresh;
        active = true;
        observeSession(session);
        generation++;
        nextRefresh = 0;
    }

    public void cleanup() {
        opened = null;
        previousOpen = null;
        pendingOpen = null;
        connectionAttempt = null;
        requestedProfile = null;
        openOperation++;
        active = false;
        toolRows.values().forEach(ToolRow::retire);
        closeDetails();
        observeSession(null);
        screen = null;
        generation++;
        activityRows.clear();
        activityStamp = null;
        approvalRows.values().forEach(AgentApprovalRow::close);
        approvalRows.clear();
        approvalStamp = List.of();
        replaceRows(approvals, List.of(emptyApproval));
        taskRows.values().forEach(TaskRow::close);
    }

    public void tick() {
        if (!active || !requested) return;
        reportConnectionFailure();
        if (detailPopup != null) {
            try {
                if (detailOwner != requireSession() || !detailContext.equals(detailOwner.context()) || !detailContext.authority().current()) closeDetails();
            } catch (RuntimeException unavailable) { closeDetails(); }
        }
        if (view != null && view.catalog() != null && !view.catalog().context().authority().current()) invalidateView();
        taskRows.values().forEach(TaskRow::validateDetails);
        if (loading || System.nanoTime() < nextRefresh) return;
        loading = true;
        nextRefresh = System.nanoTime() + 250_000_000L;
        long expected = generation;
        String consentTarget = chosenServer;
        Async.supplyAsync(() -> read(consentTarget)).whenComplete((next, failure) -> ScreenManager.getInstance().execute(() -> {
            loading = false;
            if (!active || expected != generation) return;
            if (failure != null) {
                invalidateView();
                status.setName("Agent Controls Unavailable");
                status.setMessage("Agent Controls Unavailable");
                status.setDescription(message(failure));
                replaceRows(access, List.of(row("search", toolSearch), note("access-unavailable", "Agent Access Is Unavailable", message(failure))));
                approvalRows.values().forEach(AgentApprovalRow::close);
                taskRows.values().forEach(TaskRow::close);
                replaceRows(approvals, List.of(emptyApproval));
                replaceRows(tasks, List.of(emptyTask));
                grantRows.values().forEach(row -> row.toggle.setActive(false));
                packRows.values().forEach(row -> row.widget().setActive(false));
                targetPackRows.values().forEach(row -> row.widget().setActive(false));
                serverStamp = null;
                displayedActive = null;
                displayedCatalog = "";
                packStamp = null;
                grantStamp = null;
                approvalStamp = List.of();
                taskStamp = List.of();
                return;
            }
            apply(next);
        }));
    }

    private View read(String consentTarget) {
        AgentClient owner = services.get();
        if (owner == null) return null;
        AgentThread current = owner.session();
        AgentServerRegistry.Snapshot servers = owner.targets().snapshot();
        ConsentView consent = consent(owner, consentTarget);
        if (current == null) {
            return new View(owner, null, null, null, null, servers, List.of(), List.of(), List.of(), owner.directory().snapshot().selectedProfile() == null ? AgentAvailability.unavailable("Choose An Agent Profile") : owner.availability(owner.directory().snapshot().selectedProfile()), consent, consentTarget, List.of(), List.of());
        }
        AgentThread.Snapshot snapshot = current.snapshot();
        if (snapshot.state() == AgentThread.State.CLOSED) {
            return new View(owner, current, snapshot, null, null, servers, List.of(), List.of(), List.of(), null, consent, consentTarget, List.of(), List.of());
        }
        if (owner.targets().admission() != AgentServerRegistry.Admission.READY || replacement(owner, snapshot) != null) {
            return new View(owner, current, snapshot, null, null, servers, List.of(), List.of(), List.of(), owner.availability(snapshot.profile()), consent, consentTarget, List.of(), List.of());
        }
        EffectiveCapabilityCatalog effective = current.catalog();
        List<AgentTaskView> taskViews = current.taskViews();
        AgentThread.Settings controls = current.settings();
        List<AgentApproval> decisions = current.approvals();
        List<AgentCapability> exact = current.activeTools();
        if (!snapshot.equals(current.snapshot()) || !effective.context().equals(current.context()) || !controls.equals(current.settings())
                || !owner.targets().snapshot().revision().equals(servers.revision())) {
            throw new IllegalStateException("Agent Controls Changed. Refreshing");
        }
        return new View(owner, current, snapshot, controls, effective, servers, decisions, exact, taskViews,
                owner.availability(snapshot.profile()), consent(owner, consentTarget), consentTarget, current.history(), current.recoveries());
    }

    private static ConsentView consent(AgentClient owner, String target) {
        if (!(owner.access() instanceof AgentConsent consent)) return null;
        return new ConsentView(consent, consent.principal(), consent.choices(), consent.grants(""), target, consent.grants(target));
    }

    private void apply(View next) {
        try {
            if (!current(next)) {
                invalidateView();
                return;
            }
        } catch (RuntimeException failure) {
            invalidateView();
            status.setDescription(message(failure));
            return;
        }
        AgentThread previous = session;
        service = next == null ? null : next.service();
        session = next == null ? null : next.session();
        view = next;
        observeSession(session);
        if (session != previous) {
            toolRows.values().forEach(ToolRow::retire);
            activityStamp = null;
            activityRows.clear();
            recoveryStamp = null;
            closeDetails();
            approvalRows.values().forEach(AgentApprovalRow::close);
            approvalRows.clear();
            replaceRows(approvals, List.of(emptyApproval));
            taskRows.values().forEach(TaskRow::close);
            taskRows.clear();
            displayedCatalog = "";
            displayedActive = null;
            packStamp = null;
            approvalStamp = List.of();
            taskStamp = List.of();
            grantStamp = null;
            grantRows.clear();
            serverStamp = null;
        }
        boolean hostReady = next != null && next.host() != null && next.host().state() == AgentAvailability.State.READY;
        AgentProfile selectedProfile = service == null ? null : service.directory().snapshot().selectedProfile();
        String failure = connectionFailure(service, selectedProfile);
        String name = !failure.isBlank() ? "Connection Failed" : connectionPending() ? "Connecting" : next == null ? "Agent Host Unavailable"
                : session != null ? title(next.snapshot().state().name()) : selectedProfile == null ? "Choose An Agent" : hostReady ? "Starting Agent" : "Agent Host Unavailable";
        status.setName(name);
        status.setMessage(name);
        status.setDescription(!failure.isBlank() ? failure : next == null ? "Agent Service Is Unavailable" : session == null
                ? selectedProfile == null ? "Choose An Agent To Begin" : selectedProfile.title() : next.snapshot().profile().title() + " · " + next.snapshot().detail());
        if (next != null && next.host() != null && next.host().state() != AgentAvailability.State.READY) status.setDescription(next.host().reason());
        boolean connecting = next != null && next.snapshot() != null && next.snapshot().state() == AgentThread.State.CONNECTING;
        boolean ready = next != null && next.snapshot() != null && next.snapshot().state() == AgentThread.State.READY;
        boolean historyReady = service != null && service.historyState().state() == AgentClient.HistoryState.READY;
        if (service != null && !historyReady) {
            AgentClient.History history = service.historyState();
            String historyName = history.state() == AgentClient.HistoryState.LOADING ? "Loading Conversations" : "Conversations Unavailable";
            status.setName(historyName);
            status.setMessage(historyName);
            status.setDescription(history.detail());
        }
        if (service != null && historyReady) {
            AgentTargets.Availability availability = service.targets().availability();
            if (!availability.available()) {
                String title = availability.admission() == AgentServerRegistry.Admission.LOADING ? "Loading Servers" : "Servers Unavailable";
                status.setName(title);
                status.setMessage(title);
                status.setDescription(availability.detail());
            }
        }
        Replacement replacement = replacement(service, next == null ? null : next.snapshot());
        boolean retry = service != null && historyReady && !connectionPending() && (replacement != null || !connecting && (!failure.isBlank()
                || hostReady && session != null && !ready && next.snapshot().state() != AgentThread.State.CLOSED && !session.recoveryAvailable()));
        reconnect.setIcon(Identifier.icon(replacement != null ? replacement.icon : "reload.png"));
        reconnect.setHint(replacement != null ? replacement.label : session != null && next.snapshot().detail().equals(USER_DISCONNECTED) && failure.isBlank() ? "Reconnect Agent" : "Retry Connection");
        reconnect.setActive(retry);
        reconnect.setVisible(retry);
        disconnect.setVisible(session != null && (connecting || ready));
        disconnect.setActive(disconnect.isVisible());
        if (replacement != null && historyReady && service.targets().availability().available()) {
            status.setName(replacement.label);
            status.setMessage(replacement.label);
            status.setDescription(replacement.detail);
        } else if (ready && historyReady && service.targets().availability().available() && hostReady && failure.isBlank()) {
            status.setName(next.snapshot().profile().title());
            status.setMessage(next.snapshot().profile().title());
            status.setDescription("Connected");
        }
        clearTools.setActive(next != null && next.controls() != null && !next.active().isEmpty());
        if (next == null || next.catalog() == null) {
            packRows.values().forEach(value -> value.widget().setActive(false));
            targetPackRows.values().forEach(value -> value.widget().setActive(false));
            packStamp = null;
            toolSummary.setName("No Tools Enabled");
        }
        renderTools();
        renderApprovals();
        renderActivity();
        renderTasks();
        renderRecoveries();
        if (next != null && next.catalog() != null && !next.catalog().context().authority().current()) invalidateView();
    }

    private void renderTools() {
        if (!accessRequested) return;
        renderServers();
        renderPacks();
        renderGrants();
        renderCatalog();
        renderAccess();
        renderServer();
    }

    private boolean current(View next) {
        AgentClient owner = services.get();
        if (next == null) return owner == null;
        String selected = chosenServer;
        if (owner != next.service() || owner.session() != next.session() || !selected.equals(next.selection())
                || !next.servers().revision().equals(owner.targets().snapshot().revision())
                || !Objects.equals(next.consent(), consent(owner, selected))) return false;
        if (next.session() == null) return true;
        if (!next.snapshot().equals(next.session().snapshot())) return false;
        if (next.catalog() == null) return next.snapshot().state() == AgentThread.State.CLOSED || owner.targets().admission() != AgentServerRegistry.Admission.READY || replacement(owner, next.snapshot()) != null;
        AgentContext captured = next.catalog().context();
        return captured.equals(next.session().context()) && next.controls().equals(next.session().settings())
                && next.snapshot().equals(next.session().snapshot()) && captured.authority().current();
    }

    private void invalidateView() {
        accessStamp = null;
        closeDetails();
        view = null;
        approvalRows.values().forEach(AgentApprovalRow::close);
        approvalRows.clear();
        taskRows.values().forEach(TaskRow::close);
        taskRows.clear();
        recoveryStamp = null;
        replaceRows(recovery, List.of(note("recovery-unavailable", "Task Recovery Requires Current Access", "")));
        replaceRows(approvals, List.of(emptyApproval));
        replaceRows(tasks, List.of(emptyTask));
        approvalStamp = List.of();
        taskStamp = List.of();
        replaceRows(access, List.of(row("search", toolSearch), note("access-refreshing", "Agent Access Is Refreshing", "")));
        activityStamp = null;
        activityRows.values().forEach(row -> row.bind(null, null));
        replaceRows(activity, List.of(note("activity-refreshing", "Agent Activity Requires Current Access", "")));
        displayedActive = null;
        displayedCatalog = "";
        packStamp = null;
        grantStamp = null;
        grantRows.values().forEach(row -> row.toggle.setActive(false));
        packRows.values().forEach(row -> row.widget().setActive(false));
        targetPackRows.values().forEach(row -> row.widget().setActive(false));
        serverRows.values().forEach(row -> row.select.setActive(false));
        serverStamp = null;
        clearTools.setActive(false);
        nextRefresh = 0;
    }

    private String query() { return toolSearch.getText().trim().toLowerCase(Locale.ROOT); }

    private AgentServerRegistry.Server server(String id) {
        if (view == null || id.isBlank()) return null;
        return view.servers().servers().stream().filter(server -> server.id().equals(id)).findFirst().orElse(null);
    }

    private void renderServers() {
        if (view == null) return;
        Set<String> selected = view.controls() == null ? Set.of() : view.controls().targets();
        String query = query();
        boolean restricted = selected.stream().anyMatch(ReSyncAgentScope::restricted);
        boolean editable = session != null && view.controls() != null && !restricted;
        List<Object> stamp = List.of(view.servers().revision(), selected, query, editable, session == null ? "" : session.snapshot().id());
        if (stamp.equals(serverStamp)) return;
        Set<String> ids = new LinkedHashSet<>();
        List<PopupRow> rows = new ArrayList<>();
        for (AgentServerRegistry.Server server : view.servers().servers()) {
            if (restricted ? !selected.contains(server.id()) : ReSyncAgentScope.restricted(server.id())) continue;
            ids.add(server.id());
            ServerRow item = serverRows.computeIfAbsent(server.id(), ServerRow::new);
            item.bind(server, selected.contains(server.id()), editable);
            if (query.isBlank() || (server.name() + " " + server.backend()).toLowerCase(Locale.ROOT).contains(query)) rows.add(item.row);
        }
        serverRows.keySet().retainAll(ids);
        serverList = List.copyOf(rows);
        serverStamp = stamp;
    }

    private final class ServerRow {
        private final String id;
        private boolean syncing;
        private final ToggleWidget select;
        private final MountableButtonWidget widget;
        private final PopupRow row;
        private ServerRow(String id) {
            this.id = id;
            select = new ToggleWidget.Builder().onChange(enabled -> { if (!syncing) selectTarget(id, enabled); }).entranceAnimation(false).build();
            widget = new MountableButtonWidget.Builder("").addWidget(select).onClick(() -> openServer(id)).build();
            widget.entranceAnimationEnabled = false;
            row = row("server:" + id, widget);
        }
        private void bind(AgentServerRegistry.Server server, boolean selected, boolean editable) {
            widget.setName(server.name());
            widget.setMessage(server.name());
            widget.setDescription(server.backend() + " · " + (selected ? "Shared With The Agent" : "Not Shared"));
            widget.setHint("Open To Review Features And Permissions On This Server");
            syncing = true;
            try { if (select.getValue() != selected) select.setValue(selected); }
            finally { syncing = false; }
            select.setActive(editable);
            select.setHint(selected ? "Stop Sharing This Server With The Agent" : "Share This Server With The Agent");
        }
    }

    private void openServer(String id) {
        operate(() -> {
            AgentThread owner = requireSession();
            AgentServerRegistry.Server server = server(id);
            if (server == null) throw new IllegalStateException("This Server Is No Longer Available");
            AgentContext captured = owner.context();
            closeDetails();
            chosenServer = id;
            packStamp = null;
            grantStamp = null;
            AgentForm form = new AgentForm.Builder(server.name()).onClose(this::closeDetails).build();
            serverForm = form;
            detailPopup = form;
            detailOwner = owner;
            detailContext = captured;
            renderPacks();
            renderGrants();
            renderServer();
            present.accept(form);
        });
    }

    private void renderServer() {
        AgentForm form = serverForm;
        if (form == null) return;
        ServerEditorStamp stamp = new ServerEditorStamp(form, packStamp, grantStamp, view == null ? "" : view.servers().revision());
        if (stamp.equals(editorStamp)) return;
        editorStamp = stamp;
        AgentServerRegistry.Server server = server(chosenServer);
        if (server == null || view.controls() == null) {
            form.setRows(List.of(note("server-missing", "This Server Is Unavailable", "Open Tools And Access Again To Review Current Servers")));
            return;
        }
        boolean selected = view.controls().targets().contains(server.id());
        serverSyncing = true;
        try { if (serverToggle.getValue() != selected) serverToggle.setValue(selected); }
        finally { serverSyncing = false; }
        serverToggle.setActive(session != null && !ReSyncAgentScope.restricted(chosenServer));
        serverUse.setDescription(server.backend() + " · " + (selected ? "The Agent Can Use This Server" : "The Agent Cannot Use This Server"));
        readAccess.setVisible(!ReSyncAgentScope.restricted(chosenServer));
        readAccess.setActive(session != null && readAccess.isVisible());
        List<PopupRow> rows = new ArrayList<>();
        rows.add(row("server-use", serverUse));
        rows.add(section("server-features", "Features On This Server", targetPackList, true, false));
        if (!localGrantList.isEmpty()) rows.add(section("server-permissions", "Session Permissions", localGrantList, false, false));
        replaceRows(form, rows);
    }

    private PopupRow section(String key, String title, List<PopupRow> items, boolean open, boolean searching) {
        PanelSection section = sections.computeIfAbsent(key, ignored -> new PanelSection(title, open));
        section.setTitle(title);
        if (searching) {
            beforeSearch.putIfAbsent(key, section.isCollapsed);
            if (section.isCollapsed) section.collapse(false);
        } else {
            Boolean previous = beforeSearch.remove(key);
            if (previous != null && previous != section.isCollapsed) section.collapse(previous);
        }
        section.setEntries(items.stream().map(item -> new PanelContent.Entry((AnimatedWidget) item.getWidgets().getFirst())).toList());
        return row(key, section);
    }

    private void renderPacks() {
        if (view == null || view.catalog() == null) return;
        AgentThread.Settings controls = view.controls();
        Scope selectedScope = scope.getSelectedItem() == null ? Scope.PROFILE : scope.getSelectedItem();
        List<Object> stamp = List.of(view.catalog().revision(), view.catalog().generation(), controls, view.snapshot().profile(), selectedScope, chosenServer);
        if (stamp.equals(packStamp)) return;
        Map<String, PopupRow> global = new LinkedHashMap<>();
        List<PopupRow> local = new ArrayList<>();
        boolean localEditable = !chosenServer.isBlank() && controls.targets().contains(chosenServer);
        AgentToggles serverPacks = controls.targetPacks().getOrDefault(chosenServer, AgentToggles.disabled());
        for (AgentPack pack : view.catalog().packs()) {
            if (controls.targets().stream().anyMatch(ReSyncAgentScope::restricted) && !ReSyncAgentScope.PACKS.packs().containsKey(pack.id())) continue;
            AgentPackRow packRow = packRows.computeIfAbsent(pack.id(), id -> new AgentPackRow(pack.title(), mode -> changePack(id, mode, false)));
            AgentToggles values = switch (selectedScope) {
                case PRODUCT -> controls.product();
                case PROFILE -> view.snapshot().profile().toggles();
                case SESSION -> controls.session();
            };
            Mode product = controls.product().mode(pack.id());
            Mode profile = view.snapshot().profile().toggles().mode(pack.id());
            Mode conversation = controls.session().mode(pack.id());
            Mode effective = product.intersect(profile).intersect(conversation);
            packRow.update(pack.title(), pack.summary(), values.mode(pack.id()), effective, true,
                    featureScopes(effective, product, profile, conversation, null),
                    "Applies To " + scopeName(selectedScope) + ". Your Account Permissions And Agent Access Mode Still Apply");
            global.put(pack.id(), row("pack:" + pack.id(), packRow.widget()));
            if (chosenServer.isBlank()) continue;
            AgentPackRow localRow = targetPackRows.computeIfAbsent(pack.id(), id -> new AgentPackRow(pack.title(), mode -> changePack(id, mode, true)));
            Mode mode = serverPacks.mode(pack.id());
            localRow.update(pack.title(), pack.summary(), mode, effective.intersect(mode), localEditable,
                    featureScopes(effective.intersect(mode), product, profile, conversation, mode),
                    localEditable ? "Applies Only To This Server" : "Share This Server With The Agent Before Changing Its Features");
            local.add(row("server-pack:" + pack.id(), localRow.widget()));
        }
        packList = global;
        targetPackList = List.copyOf(local);
        packStamp = stamp;
    }

    private static String featureScopes(Mode effective, Mode product, Mode profile, Mode conversation, Mode server) {
        if (effective == Mode.ENABLED) return "";
        List<String> scopes = new ArrayList<>();
        if (product == effective) scopes.add("All Agents");
        if (profile == effective) scopes.add("This Agent");
        if (conversation == effective) scopes.add("This Conversation");
        if (server == effective) scopes.add("This Server");
        return AgentPackRow.label(effective) + " For " + String.join(", ", scopes);
    }

    private void renderCatalog() {
        if (view == null || view.catalog() == null) return;
        String stamp = view.catalog().revision() + ":" + view.catalog().generation() + ":" + view.servers().revision() + ":" + view.active().stream().map(AgentCapability::id).sorted().collect(Collectors.joining(","));
        if (!stamp.equals(displayedCatalog)) {
            AgentThread owner = session;
            AgentContext captured = view.catalog().context();
            Map<String, List<EffectiveCapabilityCatalog.Entry>> grouped = new LinkedHashMap<>();
            for (EffectiveCapabilityCatalog.Entry entry : view.catalog().entries()) grouped.computeIfAbsent(entry.capability().id(), ignored -> new ArrayList<>()).add(entry);
            toolRows.entrySet().removeIf(item -> {
                if (grouped.containsKey(item.getKey())) return false;
                item.getValue().retire();
                return true;
            });
            Map<String, List<ToolRow>> byPack = new LinkedHashMap<>();
            grouped.forEach((id, entries) -> {
                ToolRow item = toolRows.computeIfAbsent(id, ToolRow::new);
                item.bind(owner, captured, entries, owner.toolEnabled(id));
                byPack.computeIfAbsent(entries.getFirst().capability().pack(), ignored -> new ArrayList<>()).add(item);
            });
            toolsByPack = byPack;
            displayedCatalog = stamp;
        }
        if (!view.active().equals(displayedActive)) {
            int count = view.active().size();
            String name = count == 0 ? "No Tools Enabled" : count + (count == 1 ? " Tool Enabled" : " Tools Enabled");
            toolSummary.setName(name);
            toolSummary.setMessage(name);
            toolSummary.setDescription("Turn Off Any Tool The Agent Should Not Use In This Conversation");
            displayedActive = view.active();
        }
    }

    private void renderAccess() {
        if (view == null || view.catalog() == null) {
            accessStamp = null;
            replaceRows(access, List.of(row("search", toolSearch), note("access-empty", "Open An Agent Session To Configure Tools And Access", "")));
            return;
        }
        String query = query();
        AccessStamp stamp = new AccessStamp(session, packStamp, grantStamp, serverStamp, displayedCatalog, query);
        if (stamp.equals(accessStamp)) return;
        boolean searching = !query.isBlank();
        List<PopupRow> rows = new ArrayList<>();
        rows.add(row("search", toolSearch));
        boolean restricted = view.controls().targets().stream().anyMatch(ReSyncAgentScope::restricted);
        if (restricted) rows.add(note("resync-only", "ReSync Only", "This Conversation Can Only Use ReSync On The Connected Minecraft Server"));
        rows.add(scopeRow);
        rows.add(row("tool-summary", toolSummary));
        int headerSize = rows.size();
        if (!restricted) {
            if (integrationsRow != null && "mcp integrations external tools".contains(query)) rows.add(integrationsRow);
            List<PopupRow> grants = "application permissions".contains(query) ? globalGrantList : globalGrantList.stream()
                    .filter(item -> (item.id + " " + ((AnimatedWidget) item.getWidgets().getFirst()).getMessage()).toLowerCase(Locale.ROOT).contains(query)).toList();
            if (!grants.isEmpty()) rows.add(section("permissions", "Application Permissions", grants, false, searching));
        }
        if (!serverList.isEmpty()) rows.add(section("servers", "Servers · " + serverList.size(), serverList, false, searching));
        else if (!searching) rows.add(note("servers-empty", "No Servers Available", ""));
        Set<String> listed = new LinkedHashSet<>();
        for (AgentPack pack : view.catalog().packs()) {
            listed.add(pack.id());
            if (restricted && !ReSyncAgentScope.PACKS.packs().containsKey(pack.id())) continue;
            PopupRow packRow = packList.get(pack.id());
            if (packRow == null) continue;
            List<ToolRow> tools = toolsByPack.getOrDefault(pack.id(), List.of());
            boolean packMatch = !searching || (pack.title() + " " + pack.summary()).toLowerCase(Locale.ROOT).contains(query);
            List<ToolRow> matched = packMatch ? tools : tools.stream().filter(tool -> tool.matches(query)).toList();
            if (!packMatch && matched.isEmpty()) continue;
            List<PopupRow> items = new ArrayList<>();
            items.add(packRow);
            matched.forEach(tool -> items.add(tool.row));
            String count = matched.size() == tools.size() ? Integer.toString(tools.size()) : matched.size() + "/" + tools.size();
            rows.add(section("tools:" + pack.id(), pack.title() + " · " + count, items, false, searching));
        }
        if (!restricted) {
            List<PopupRow> other = toolsByPack.entrySet().stream().filter(entry -> !listed.contains(entry.getKey()))
                    .flatMap(entry -> entry.getValue().stream()).filter(tool -> !searching || tool.matches(query)).map(tool -> tool.row).toList();
            if (!other.isEmpty()) rows.add(section("other-tools", "Other Tools · " + other.size(), other, false, searching));
        }
        if (searching && rows.size() == headerSize) {
            rows.add(note("no-matches", "No Matching ReStudio Tools", ""));
            if (!restricted && integrationsRow != null) rows.add(integrationsRow);
        }
        accessStamp = stamp;
        replaceRows(access, rows);
    }

    private final class ToolRow {
        private AgentThread owner;
        private AgentContext context;
        private EffectiveCapabilityCatalog.Entry entry;
        private String search = "";
        private boolean syncing;
        private final ToggleWidget select = new ToggleWidget.Builder().onChange(enabled -> {
            if (syncing) return;
            displayedCatalog = "";
            operate(() -> {
                requireBound();
                owner.setToolEnabled(entry.capability().id(), enabled);
                displayedCatalog = "";
            });
        }).entranceAnimation(false).build();
        private final MountableButtonWidget widget = new MountableButtonWidget.Builder("").addWidget(select).onClick(() -> operate(() -> {
            requireBound();
            toolDetails(owner, context, entry);
        })).build();
        private final PopupRow row;
        private ToolRow(String id) {
            widget.entranceAnimationEnabled = false;
            row = row("tool:" + id, widget);
        }
        private boolean matches(String query) { return search.contains(query); }
        private void bind(AgentThread owner, AgentContext context, List<EffectiveCapabilityCatalog.Entry> entries, boolean selected) {
            this.owner = owner;
            this.context = context;
            List<EffectiveCapabilityCatalog.Entry> ready = entries.stream().filter(EffectiveCapabilityCatalog.Entry::ready).toList();
            entry = ready.isEmpty() ? entries.getFirst() : ready.getFirst();
            AgentCapability capability = entry.capability();
            widget.setName(capability.title());
            widget.setMessage(capability.title());
            String where = ready.isEmpty() ? reason(entry) : entries.size() == 1 ? targetName(entry.targetId()) + " · Ready"
                    : "Ready On " + ready.size() + " Of " + entries.size() + " Targets";
            widget.setDescription(where);
            widget.setHint(capability.summary());
            search = (capability.id() + " " + capability.title() + " " + capability.summary() + " "
                    + entries.stream().map(value -> targetName(value.targetId()) + " " + reason(value)).collect(Collectors.joining(" "))).toLowerCase(Locale.ROOT);
            syncing = true;
            try { if (select.getValue() != selected) select.setValue(selected); }
            finally { syncing = false; }
            select.setActive(selected || !ready.isEmpty());
            select.setHint(selected ? "Enabled For This Conversation. Required Permissions And Approvals Still Apply" : reason(entry));
        }
        private void requireBound() {
            if (owner == null || context == null || entry == null) throw new IllegalStateException("Tool Context Changed");
            requireContext(owner, context);
            if (view == null || view.catalog() == null || !view.catalog().entries().contains(entry)) throw new IllegalStateException("Tool Availability Changed");
        }
        private void retire() { owner = null; context = null; entry = null; select.setActive(false); }
    }

    private String targetName(String id) {
        if (id.isBlank()) return "Application";
        if (view == null) return "Server";
        return view.servers().servers().stream().filter(server -> server.id().equals(id))
                .map(server -> server.name() + " · " + server.backend()).findFirst().orElse("Server Unavailable");
    }

    private static String reason(EffectiveCapabilityCatalog.Entry entry) {
        return !entry.visible() ? "Feature Pack Is Disabled" : !entry.granted() ? "Required Permission Is Missing"
                : entry.availability().state() == AgentAvailability.State.READY ? "Ready" : entry.availability().reason();
    }

    private void requireContext(AgentThread owner, AgentContext captured) {
        if (requireSession() != owner || !captured.equals(owner.context()) || !captured.authority().current()) {
            throw new IllegalStateException("Agent Context Changed. Review The Current Controls");
        }
    }

    private void toolDetails(AgentThread owner, AgentContext captured, EffectiveCapabilityCatalog.Entry entry) {
        operate(() -> {
            requireContext(owner, captured);
            closeDetails();
            AgentCapability tool = entry.capability();
            TextAreaWidget details = textArea(330);
            details.setText(String.join("\n", List.of("Tool: " + tool.id(), "Version: " + tool.version(), "Target: " + entry.targetId(),
                    "Effect: " + tool.effect(), "Risk: " + tool.risk(), "Permission: " + reason(entry), "Required Grants: " + tool.requiredGrants(),
                    "Pack: " + tool.pack(), "Expected Revision: " + tool.revision(), "Idempotency: " + tool.idempotency(),
                    "Input Schema:", new GsonBuilder().setPrettyPrinting().create().toJson(tool.inputSchema().json()),
                    "Output Schema:", new GsonBuilder().setPrettyPrinting().create().toJson(tool.outputSchema().json()))));
            detailOwner = owner;
            detailContext = captured;
            detailPopup = new AgentForm.Builder(tool.title())
                    .addRow("details", "", details).onClose(this::closeDetails).build();
            present.accept(detailPopup);
        });
    }

    private void reviewReadAccess() {
        operate(() -> {
            AgentThread owner = requireSession();
            if (view == null || view.catalog() == null || !current(view)) throw new IllegalStateException("Agent Access Is Refreshing");
            AgentServerRegistry.Server chosen = server(chosenServer);
            if (chosen == null) throw new IllegalStateException("Choose A Server First");
            if (!(service().access() instanceof AgentConsent consent)) throw new IllegalStateException("This Host Has No Local Consent Controls");
            AgentConsent.Principal principal = consent.principal();
            if (principal == null) throw new IllegalStateException("Agent Access Is Unavailable");
            AgentContext captured = owner.context();
            List<AgentCapability> reads = view.catalog().entries().stream().filter(entry -> entry.targetId().equals(chosen.id()))
                    .map(EffectiveCapabilityCatalog.Entry::capability).filter(tool -> tool.effect() == AgentCapability.Effect.READ
                            && owner.toolEnabled(tool.id()) && Set.of(ServerAgentTools.OVERVIEW, ServerAgentTools.LOGS).contains(tool.pack()))
                    .filter(tool -> tool.requiredGrants().stream().noneMatch(grant -> view.catalog().capabilities().values().stream()
                            .anyMatch(other -> other.effect() != AgentCapability.Effect.READ && other.requiredGrants().contains(grant))))
                    .distinct().toList();
            if (reads.isEmpty()) throw new IllegalStateException("This Server Has No Safe Overview Or Log Permissions");
            closeDetails();
            ToggleWidget overview = new ToggleWidget.Builder().toggled(true).build();
            ToggleWidget logs = new ToggleWidget.Builder().toggled(true).build();
            detailOwner = owner;
            detailContext = captured;
            detailPopup = new AgentForm.Builder("Review Server Read Access")
                    .addRow("target", "", card(chosen.name(), chosen.backend()))
                    .addRow("overview", "Read Server Overview", overview)
                    .addRow("logs", "Read Server Logs", logs)
                    .addRow("policy", "", card("Confirm Exact Read Access",
                            "Confirmation Selects This Server, Enables Only These Read Packs Across Existing Scopes And Allows Their Exact Read Permissions For Your Current Session"))
                    .addTitleAction("Confirm Read Access", () -> operate(() -> {
                        requireContext(owner, captured);
                        if (!principal.equals(consent.principal())) throw new IllegalStateException("Your Agent Session Changed");
                        List<AgentCapability> selected = reads.stream().filter(tool -> tool.pack().equals(ServerAgentTools.OVERVIEW) ? overview.getValue() : logs.getValue()).toList();
                        if (selected.isEmpty()) throw new IllegalStateException("Choose At Least One Read Capability");
                        AgentThread.Settings controls = owner.settings();
                        Map<String, Mode> productEdits = new LinkedHashMap<>();
                        AgentToggles profile = owner.snapshot().profile().toggles();
                        AgentToggles sessionPacks = controls.session();
                        AgentToggles local = controls.targetPacks().getOrDefault(chosen.id(), AgentToggles.ready());
                        for (String pack : selected.stream().map(AgentCapability::pack).distinct().toList()) {
                            if (controls.product().mode(pack) == Mode.DISABLED) productEdits.put(pack, reviewedReadMode(pack));
                            profile = enableReviewedReads(profile, pack);
                            sessionPacks = enableReviewedReads(sessionPacks, pack);
                            local = enableReviewedReads(local, pack);
                        }
                        Set<String> targets = new LinkedHashSet<>(controls.targets());
                        targets.add(chosen.id());
                        Map<String, AgentToggles> targetPacks = new LinkedHashMap<>(controls.targetPacks());
                        targetPacks.put(chosen.id(), local);
                        closeDetails();
                        owner.configure(owner.snapshot().profile(), new AgentThread.Settings(controls.application(), controls.runtime(),
                                controls.product(), sessionPacks, targets, targetPacks));
                        for (String grant : selected.stream().flatMap(tool -> tool.requiredGrants().stream()).distinct().toList()) {
                            consent.grant(principal, chosen.id(), grant, true);
                        }
                        AgentProfile saved = service().directory().snapshot().profiles().get(owner.snapshot().profile().id());
                        if (saved == null) throw new IllegalStateException("Read Access Is Applied In This Conversation. The Saved Profile Is Unavailable");
                        AgentToggles committedProfile = profile;
                        service().directory().save(saved.withToggles(committedProfile), service().directory().snapshot().saved().revision(), productEdits)
                                .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                                    if (!active || session != owner) return;
                                    new Notification.Builder().message(failure == null ? "Read Access Saved" : "Read Access Not Saved").description(failure == null
                                            ? "Your Read Choices Apply Now" : "The Read Choices Apply To This Conversation. Reload The Profile Before Saving Again").type(failure == null ? Notification.Type.INFO : Notification.Type.ERROR).cause(failure).build();
                                }));
                    }), AgentForm.Role.PRIMARY).onClose(this::closeDetails).build();
            present.accept(detailPopup);
        });
    }

    private void closeDetails() {
        AgentForm previous = detailPopup;
        detailPopup = null;
        detailOwner = null;
        detailContext = null;
        if (previous != null && previous == serverForm) {
            serverForm = null;
            editorStamp = null;
            chosenServer = "";
            packStamp = null;
            grantStamp = null;
            nextRefresh = 0;
        }
        if (previous != null) previous.setVisible(false);
    }

    private static AgentToggles enableReviewedReads(AgentToggles toggles, String pack) {
        if (toggles.mode(pack) != Mode.DISABLED) return toggles;
        return toggles.with(pack, reviewedReadMode(pack));
    }

    private static Mode reviewedReadMode(String pack) { return pack.equals(ServerAgentTools.LOGS) ? Mode.ASK : Mode.ENABLED; }

    private void renderApprovals() {
        List<AgentApproval> values = view == null ? List.of() : view.approvals();
        if (values.equals(approvalStamp)) return;
        List<AgentApproval> pending = values.stream().filter(value -> value.state() == AgentApproval.State.PENDING).toList();
        Set<String> ids = pending.stream().map(AgentApproval::id).collect(Collectors.toSet());
        approvalRows.entrySet().removeIf(entry -> {
            if (ids.contains(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        List<PopupRow> rows = new ArrayList<>();
        AgentThread owner = session;
        for (AgentApproval approval : pending) {
            AgentApprovalRow current = approvalRows.computeIfAbsent(approval.id(), ignored -> new AgentApprovalRow(approval, (id, answer) -> {
                if (requireSession() != owner || !approval.invocation().context().authority().current()) throw new IllegalStateException("Agent Session Changed");
                nextRefresh = 0;
                return owner.answerApproval(id, answer);
            }, present));
            rows.addAll(current.rows());
        }
        replaceRows(approvals, rows.isEmpty() ? List.of(emptyApproval) : rows);
        approvalStamp = values;
    }

    private void renderGrants() {
        ConsentView consent = view == null ? null : view.consent();
        if (consent == null || consent.principal() == null) {
            if (Objects.equals(grantStamp, "unavailable")) return;
            grantRows.clear();
            PopupRow unavailable = note("grant-unavailable", "Permissions Unavailable", consent == null ? "This Agent Service Has No Permission Controls" : "Agent Access Is Unavailable");
            globalGrantList = List.of(unavailable);
            localGrantList = List.of(note("grant-local-unavailable", "Permissions Unavailable", consent == null ? "This Agent Service Has No Permission Controls" : "Agent Access Is Unavailable"));
            grantStamp = "unavailable";
            return;
        }
        boolean localReady = !chosenServer.isBlank() && chosenServer.equals(consent.target());
        if (!chosenServer.isBlank() && !localReady) nextRefresh = 0;
        Set<String> selected = view.controls() == null ? Set.of() : view.controls().targets();
        List<Object> stamp = List.of(consent, selected, session == null ? "" : session.snapshot().id(), chosenServer);
        if (stamp.equals(grantStamp)) return;
        List<PopupRow> global = new ArrayList<>();
        List<PopupRow> local = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>();
        for (AgentConsent.Grant grant : consent.choices()) {
            if (ReSyncAgentScope.restricted(chosenServer) && !grant.id().startsWith("resync.")) continue;
            if (!grant.global() && !localReady) continue;
            String targetId = grant.global() ? "" : chosenServer;
            String key = (grant.global() ? "application:" : "target:" + targetId + ":") + grant.id();
            keys.add(key);
            GrantRow current = grantRows.get(key);
            if (current == null || !current.principal.equals(consent.principal()) || current.owner != consent.owner() || current.session != session) {
                current = new GrantRow(consent.owner(), consent.principal(), session, targetId, grant);
                grantRows.put(key, current);
            }
            boolean allowed = (grant.global() ? consent.global() : consent.local()).contains(grant.id());
            current.update(allowed, session != null && view.controls() != null && (grant.global() || selected.contains(targetId)));
            (grant.global() ? global : local).add(row("grant:" + key, current.widget));
        }
        grantRows.keySet().retainAll(keys);
        if (global.isEmpty()) global.add(note("grant-empty", consent.choices().isEmpty() ? "Open An Agent Session To Load Permissions" : "No Application Permissions", ""));
        if (local.isEmpty()) local.add(note("grant-local-empty", localReady ? "No Permissions For This Server" : "Loading Server Permissions", ""));
        globalGrantList = List.copyOf(global);
        localGrantList = List.copyOf(local);
        grantStamp = stamp;
    }

    private void renderActivity() {
        List<AgentUpdate> history = view == null ? List.of() : view.history();
        AgentThread owner = session;
        AgentContext captured = view == null || view.catalog() == null ? null : view.catalog().context();
        ActivityStamp stamp = new ActivityStamp(owner == null ? "" : owner.snapshot().id(), captured, history);
        if (stamp.equals(activityStamp)) return;
        if (activityStamp != null && stamp.sessionId().equals(activityStamp.sessionId()) && history.equals(activityStamp.history())) {
            activityRows.values().forEach(row -> row.bind(owner, captured));
            activityStamp = stamp;
            return;
        }
        Map<String, List<AgentUpdate>> groups = new LinkedHashMap<>();
        for (AgentUpdate update : history) {
            if (update.toolCallId().isBlank() && !update.type().equals("tool_call") && !update.type().equals("tool_call_update")) continue;
            String key = update.generation() + ":" + (update.toolCallId().isBlank() ? Long.toString(update.sequence()) : update.toolCallId());
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(update);
        }
        activityRows.keySet().retainAll(groups.keySet());
        List<PopupRow> rows = new ArrayList<>();
        groups.forEach((key, values) -> {
            ActivityRow card = activityRows.computeIfAbsent(key, ActivityRow::new);
            card.bind(owner, captured);
            card.update(values);
            rows.add(card.row);
        });
        replaceRows(activity, rows.isEmpty() ? List.of(note("activity-empty", "No Agent Tool Activity", "")) : rows);
        activityStamp = stamp;
    }

    private record ActivityStamp(String sessionId, AgentContext context, List<AgentUpdate> history) {
        private ActivityStamp { history = List.copyOf(history); }
    }

    private final class ActivityRow {
        private final String key;
        private final MountableButtonWidget widget;
        private final PopupRow row;
        private AgentThread owner;
        private AgentContext context;
        private List<AgentUpdate> updates = List.of();
        private String details;

        private ActivityRow(String key) {
            this.key = key;
            widget = new MountableButtonWidget.Builder("Agent Tool Activity").onClick(this::details).build();
            widget.entranceAnimationEnabled = false;
            row = row("activity:" + key, widget);
        }

        private void bind(AgentThread owner, AgentContext context) {
            this.owner = owner;
            this.context = context;
        }

        private void update(List<AgentUpdate> values) {
            if (updates.equals(values)) return;
            updates = List.copyOf(values);
            details = null;
            AgentUpdate last = updates.getLast();
            AgentUpdate.Payload payload = updates.stream().map(AgentUpdate::payload).filter(value -> !value.title().isBlank()).findFirst().orElse(last.payload());
            AgentToolFace face = AgentToolFace.of(payload, payload.title(), id -> {
                AgentCapability capability = view.catalog() == null ? null : view.catalog().capabilities().get(id);
                return capability == null ? "" : capability.title();
            });
            widget.setName(face.name());
            widget.setMessage(face.name());
            widget.setDescription(AgentToolFace.statusLabel(last.status()));
        }

        private void details() {
            operate(() -> {
                if (!active || activityRows.get(key) != this) throw new IllegalStateException("Agent Activity Changed");
                AgentThread capturedOwner = owner;
                AgentContext captured = context;
                requireContext(capturedOwner, captured);
                closeDetails();
                if (details == null) {
                    StringBuilder text = new StringBuilder();
                    for (AgentUpdate update : updates) {
                        text.append(update.type()).append(" · ").append(update.status()).append('\n');
                        text.append(AgentContent.describe(update.payload())).append('\n');
                    }
                    details = text.toString();
                }
                TextAreaWidget text = textArea(340);
                text.setText(details);
                detailOwner = capturedOwner;
                detailContext = captured;
                detailPopup = new AgentForm.Builder("Agent Tool Activity")
                        .addRow("details", "", text).onClose(AgentSettingsController.this::closeDetails).build();
                present.accept(detailPopup);
            });
        }
    }

    private void renderRecoveries() {
        List<RetainedTask> values = view == null ? List.of() : view.recoveries();
        if (values.equals(recoveryStamp)) return;
        recoveryStamp = values;
        Set<String> retained = values.stream().map(value -> "recovery:" + value.id()).collect(Collectors.toSet());
        notes.keySet().removeIf(id -> id.startsWith("recovery:") && !retained.contains(id));
        noteRows.keySet().removeIf(id -> id.startsWith("recovery:") && !retained.contains(id));
        List<PopupRow> rows = new ArrayList<>();
        for (RetainedTask task : values) rows.add(note("recovery:" + task.id(), task.capabilityId(), "Target: " + (task.target() == null ? "Application" : task.target().id()) + " · Task: " + task.id()
                        + " · Mutation: " + task.mutationId() + " · Recovery: " + task.recoveryId()));
        replaceRows(recovery, rows.isEmpty() ? List.of(note("recovery-empty", "No Retained Recovery Identities", "")) : rows);
    }

    private void renderTasks() {
        List<AgentTaskView> values = view == null ? List.of() : view.tasks();
        if (values.equals(taskStamp) && !taskRows.isEmpty()) return;
        Set<String> ids = values.stream().map(AgentTaskView::id).collect(Collectors.toSet());
        taskRows.entrySet().removeIf(entry -> {
            if (ids.contains(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        List<PopupRow> rows = new ArrayList<>();
        for (AgentTaskView task : values) {
            TaskRow current = taskRows.computeIfAbsent(task.id(), ignored -> new TaskRow(task.id()));
            current.update(task);
            rows.add(row("task:" + task.id(), current.widget));
        }
        replaceRows(tasks, rows.isEmpty() ? List.of(emptyTask) : rows);
        taskStamp = values;
    }

    static void applyAccess(AgentClient service, AgentProfile.Access mode, Consumer<Throwable> failure) {
        AgentThread owner = service.session();
        AgentProfile current = owner == null ? service.directory().snapshot().selectedProfile() : owner.snapshot().profile();
        if (current == null) throw new IllegalStateException("Choose An Agent Profile");
        if (current.access() == mode) return;
        AgentProfile saved = service.directory().snapshot().profiles().get(current.id());
        if (saved == null) throw new IllegalStateException("Saved Profile Is Unavailable");
        service.directory().save(saved.withAccess(mode), service.directory().snapshot().saved().revision()).whenComplete((snapshot, problem) -> {
            if (problem != null) failure.accept(problem);
        });
    }

    private void changePack(String pack, Mode mode, boolean server) {
        operate(() -> {
            AgentThread owner = requireSession();
            AgentThread.Settings current = owner.settings();
            if (current.targets().stream().anyMatch(ReSyncAgentScope::restricted) && !ReSyncAgentScope.PACKS.packs().containsKey(pack)) return;
            AgentProfile profile = owner.snapshot().profile();
            AgentToggles sessionPacks = current.session();
            Map<String, AgentToggles> targetPacks = new LinkedHashMap<>(current.targetPacks());
            Scope selectedScope = scope.getSelectedItem() == null ? Scope.PROFILE : scope.getSelectedItem();
            if (server) {
                if (chosenServer.isBlank() || !current.targets().contains(chosenServer)) throw new IllegalStateException("Share This Server With The Agent First");
                targetPacks.put(chosenServer, targetPacks.getOrDefault(chosenServer, AgentToggles.disabled()).with(pack, mode));
            } else switch (selectedScope) {
                case PRODUCT, PROFILE -> {
                    var directory = service().directory();
                    var saved = directory.snapshot();
                    AgentProfile previous = saved.profiles().get(profile.id());
                    if (previous == null) throw new IllegalStateException("Saved Profile Is Unavailable");
                    AgentProfile next = selectedScope == Scope.PROFILE ? previous.withToggles(previous.toggles().with(pack, mode)) : previous;
                    directory.save(next, saved.saved().revision(), selectedScope == Scope.PRODUCT ? Map.of(pack, mode) : Map.of())
                            .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                                if (failure != null && active) {
                                    packStamp = null;
                                    nextRefresh = 0;
                                    Notification.error("Feature Access Not Saved", message(failure), failure);
                                }
                            }));
                    return;
                }
                case SESSION -> sessionPacks = sessionPacks.with(pack, mode);
            }
            owner.configure(profile, new AgentThread.Settings(current.application(), current.runtime(), current.product(), sessionPacks, current.targets(), targetPacks));
        });
    }

    private void selectTarget(String id, boolean enabled) {
        operate(() -> {
            AgentThread owner = requireSession();
            if (id.isBlank()) throw new IllegalStateException("Choose A Server");
            AgentThread.Settings current = owner.settings();
            if (ReSyncAgentScope.restricted(id) || current.targets().stream().anyMatch(ReSyncAgentScope::restricted)) return;
            Set<String> selected = new LinkedHashSet<>(current.targets());
            Map<String, AgentToggles> targetPacks = new LinkedHashMap<>(current.targetPacks());
            if (enabled) {
                if (selected.add(id)) targetPacks.put(id, targetPacks.getOrDefault(id, AgentToggles.ready()).withDefaults());
            } else selected.remove(id);
            owner.configure(owner.snapshot().profile(), new AgentThread.Settings(current.application(), current.runtime(),
                    current.product(), current.session(), selected, targetPacks));
        });
        serverStamp = null;
    }

    void retryFromPanel(String serverId) {
        operate(() -> {
            AgentClient owner = service();
            AgentProfile selected = owner.directory().snapshot().selectedProfile();
            AgentThread current = owner.session();
            Replacement replacement = replacement(owner, current == null ? null : current.snapshot());
            if (replacement != null) {
                replace.accept(replacement);
                return;
            }
            boolean retrySelected = !connectionFailure(owner, selected).isBlank();
            if (!retrySelected && current != null && current.snapshot().state() != AgentThread.State.CLOSED) {
                reconnect(owner, current);
                return;
            }
            if (selected == null) throw new IllegalStateException("Choose An Agent To Begin");
            PendingOpen pending = pendingOpen;
            if (pending != null && pending.origin().current(owner) && pending.profile().equals(selected)
                    && pending.serverId().equals(serverId)) return;
            pendingOpen = null;
            openOperation++;
            automaticOpen = new OpenChoice(owner, selected);
            startOpen(owner, serverId, current, selected, OpenMode.RETRY);
        });
    }

    private static boolean matches(OpenChoice choice, AgentClient owner, AgentProfile profile) {
        return choice != null && choice.service() == owner && profile != null && choice.profile().sameLaunch(profile);
    }

    static Replacement replacement(AgentClient owner, AgentThread.Snapshot snapshot) {
        if (owner == null || snapshot == null) return null;
        var directory = owner.directory().snapshot();
        AgentProfile current = snapshot.profile();
        AgentProfile saved = directory.profiles().get(current.id());
        if (current.sameLaunch(saved)) return null;
        return saved != null && saved.equals(directory.selectedProfile()) ? Replacement.NEW_CHAT : Replacement.CHOOSE;
    }

    private void startOpen(AgentClient owner, String serverId, AgentThread previous, AgentProfile profile, OpenMode mode) {
        openFailure = null;
        try { open(owner, serverId, previous, profile, mode); }
        catch (RuntimeException failure) {
            pendingOpen = null;
            failOpen(owner, profile, mode != OpenMode.AUTOMATIC, failure);
        }
        nextRefresh = 0;
    }

    private void open(AgentClient owner, String serverId, AgentThread previous, AgentProfile profile, OpenMode mode) {
        if (owner.targets().admission() == AgentServerRegistry.Admission.FAILED) owner.targets().retryAdmission();
        AgentAccess.Identity identity = owner.access().identity();
        AgentConsent.Principal principal = owner.access() instanceof AgentConsent consent ? consent.principal() : null;
        PendingOpen request = new PendingOpen(++openOperation, Selection.capture(owner, previous),
                profile, identity, principal, serverId, mode);
        pendingOpen = request;
        if (owner.historyState().state() == AgentClient.HistoryState.FAILED) owner.reloadHistory();
        resumeOpen();
    }

    private void resumeOpen() {
        PendingOpen request = pendingOpen;
        if (request == null) return;
        AgentClient owner = services.get();
        try {
            if (!active || request.operation() != openOperation || !request.origin().current(owner)
                    || !request.profile().equals(owner.directory().snapshot().selectedProfile())) { pendingOpen = null; return; }
            AgentAccess.Identity identity = owner.access().identity();
            if (!identity.userId().equals(request.identity().userId()) || identity.deadlineNanos() - request.identity().deadlineNanos() < 0) { pendingOpen = null; return; }
            if (owner.access() instanceof AgentConsent consent) {
                AgentConsent.Principal principal = consent.principal();
                if (principal == null || request.principal() == null || !principal.userId().equals(request.principal().userId())
                        || !principal.sessionId().equals(request.principal().sessionId())) { pendingOpen = null; return; }
            } else if (!identity.grantRevision().equals(request.identity().grantRevision()) || !identity.policyRevision().equals(request.identity().policyRevision())) {
                pendingOpen = null;
                return;
            }
            AgentClient.History history = owner.historyState();
            if (history.state() == AgentClient.HistoryState.LOADING) return;
            if (history.state() == AgentClient.HistoryState.FAILED) throw new IllegalStateException(history.detail());
            AgentServerRegistry.Admission admission = owner.targets().admission();
            if (admission == AgentServerRegistry.Admission.LOADING) return;
            if (admission == AgentServerRegistry.Admission.FAILED) {
                String detail = owner.targets().admissionFailure();
                throw new IllegalStateException(detail.isBlank() ? "Server Access Could Not Be Loaded" : detail);
            }
            pendingOpen = null;
            AuthorityFence fence = owner.access().fence();
            long epoch = fence.epoch();
            AgentAccess.Identity admitted = owner.access().identity();
            AuthorityFence.Stamp origin = fence.capture(epoch, admitted.deadlineNanos());
            openAdmitted(owner, request, origin);
        } catch (RuntimeException failure) {
            pendingOpen = null;
            failOpen(request.origin().service(), request.profile(), request.explicit(), failure);
        }
    }

    private void failOpen(AgentClient owner, AgentProfile profile, boolean explicit, RuntimeException failure) {
        String detail = message(failure);
        openFailure = new OpenFailure(new OpenChoice(owner, profile), detail);
        status.setDescription(detail);
        if (explicit && !AgentControllerConnection.recoverable(failure)) Notification.error("Agent Connection Failed", detail, failure);
    }

    private void openAdmitted(AgentClient owner, PendingOpen request, AuthorityFence.Stamp origin) {
        String serverId = request.serverId();
        AgentServerRegistry.Snapshot snapshot = owner.targets().snapshot();
        boolean restricted = ReSyncAgentScope.restricted(serverId);
        Set<String> selected = snapshot.servers().stream().map(AgentServerRegistry.Server::id)
                .filter(id -> restricted ? serverId.equals(id) : !ReSyncAgentScope.restricted(id))
                .filter(id -> !(owner.access() instanceof AgentConsent consent) || consent.owns(id))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (restricted && !selected.contains(serverId)) throw new IllegalStateException("Reconnect To The In-Game ReSync Server");
        if (selected.size() > 128) {
            if (!selected.contains(serverId)) throw new IllegalStateException("Open A Server Before Starting This Conversation");
            selected = Set.of(serverId);
        }
        AgentToggles packs = restricted ? ReSyncAgentScope.PACKS : AgentToggles.ready();
        Map<String, AgentToggles> targetPacks = selected.stream().collect(Collectors.toUnmodifiableMap(id -> id, id -> packs));
        if (owner.targets().admission() != AgentServerRegistry.Admission.READY || !snapshot.revision().equals(owner.targets().snapshot().revision())) throw new IllegalStateException("Server Access Changed. Try Connecting Again");
        origin.requireCurrent();
        AgentToggles product = readToggles("product");
        if (!request.origin().current(owner) || !request.profile().equals(owner.directory().snapshot().selectedProfile())) return;
        AgentThread thread = null;
        Opened leaving = null;
        if (request.mode() == OpenMode.SWITCH) {
            AgentToggles effective = product.applying(owner.directory().snapshot().saved().productFeatures());
            AgentThread latest = blank(owner, opened, serverId, effective, packs, selected, targetPacks);
            if (latest != null && opened.profile().equals(request.profile())) {
                thread = latest == request.origin().thread() ? latest : owner.selectSession(opened.id());
            } else {
                if (latest != null && latest == request.origin().thread() && latest.snapshot().state() == AgentThread.State.READY) leaving = opened;
                AgentThread previous = blank(owner, previousOpen, serverId, effective, packs, selected, targetPacks);
                if (previous != null && previousOpen.profile().equals(request.profile()) && previous.snapshot().state() == AgentThread.State.READY) {
                    thread = owner.selectSession(previousOpen.id());
                    opened = previousOpen;
                    previousOpen = leaving;
                }
            }
        }
        if (thread == null) {
            String id = "remotely-agent-" + UUID.randomUUID();
            thread = leaving == null ? owner.openSelected(id, product, packs, selected, targetPacks, serverId)
                    : owner.openProfileSwitch(id, product, packs, selected, targetPacks, serverId);
            previousOpen = leaving;
            opened = new Opened(owner, owner.conversationOwner(), thread.snapshot().id(), serverId, request.profile());
        }
        connectionAttempt = new ConnectionAttempt(owner, thread, -1);
    }

    private AgentThread blank(AgentClient owner, Opened opened, String serverId, AgentToggles product, AgentToggles packs,
                              Set<String> selected, Map<String, AgentToggles> targetPacks) {
        if (opened == null || opened.service() != owner || opened.owner() == null || !opened.owner().equals(owner.conversationOwner())
                || !opened.serverId().equals(serverId) || !opened.profile().equals(owner.directory().snapshot().profiles().get(opened.profile().id()))
                || hasDraft.test(opened.id())) return null;
        for (AgentThread candidate : owner.sessions()) {
            AgentThread.Snapshot state = candidate.snapshot();
            if (!state.id().equals(opened.id()) || !state.profile().equals(opened.profile()) || state.turn().id() != 0
                    || state.state() != AgentThread.State.READY && state.state() != AgentThread.State.CONNECTING
                    || candidate.started() || candidate.queuedCount() != 0 || AgentThreads.hasRun(candidate)) continue;
            AgentThread.Settings settings = candidate.settings();
            if (settings.product().equals(product) && settings.session().equals(packs)
                    && settings.targets().equals(selected) && settings.targetPacks().equals(targetPacks)) return candidate;
        }
        return null;
    }

    private void reconnect(AgentClient owner, AgentThread thread) {
        long previous = thread.snapshot().generation();
        owner.reconnect();
        connectionAttempt = new ConnectionAttempt(owner, thread, previous);
    }

    private void reportConnectionFailure() {
        ConnectionAttempt attempt = connectionAttempt;
        if (attempt == null) return;
        AgentClient owner = services.get();
        if (owner != attempt.service()) {
            connectionAttempt = null;
            return;
        }
        AgentThread.Snapshot snapshot = attempt.thread().snapshot();
        if (owner.session() != attempt.thread()) {
            connectionAttempt = null;
            if (attempt.previousGeneration() == -1 && snapshot.profile().sameLaunch(owner.directory().snapshot().selectedProfile())
                    && !owner.sessions().contains(attempt.thread())) {
                failOpen(owner, snapshot.profile(), false, new IllegalStateException("The Conversation Could Not Be Opened"));
            }
            return;
        }
        if (snapshot.generation() <= attempt.previousGeneration() || snapshot.state() == AgentThread.State.NEW
                || snapshot.state() == AgentThread.State.CONNECTING) return;
        connectionAttempt = null;
        if (snapshot.state() != AgentThread.State.FAILED) return;
        String detail = AgentRedaction.text(snapshot.detail());
        new Notification("Could Not Connect To " + snapshot.profile().title(),
                detail.isBlank() ? "Review The Agent Connection Settings And Try Again" : detail, Notification.Type.ERROR);
    }

    private void disconnect() {
        sessionSelectedFromPanel();
        operate(() -> {
            AgentThread owner = requireSession();
            owner.disconnected(owner.snapshot().generation(), USER_DISCONNECTED);
        });
    }

    private void observeSession(AgentThread owner) {
        if (observedSession == owner) return;
        stopObservation.run();
        stopObservation = () -> {};
        observedSession = owner;
        if (owner != null && active && owner.snapshot().state() != AgentThread.State.CLOSED) stopObservation = service().observe(owner, sessionListener);
    }

    private AgentClient service() {
        AgentClient owner = services.get();
        if (owner == null) throw new IllegalStateException("Agent Host Is Unavailable");
        return owner;
    }

    private AgentThread requireSession() {
        AgentThread current = service().session();
        if (current == null || current != session) throw new IllegalStateException("Agent Session Changed");
        return current;
    }

    private void operate(Runnable action) {
        operate(action, true);
    }

    private void operate(Runnable action, boolean explicit) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            packStamp = null;
            grantStamp = null;
            if (explicit && !AgentControllerConnection.recoverable(failure)) Notification.error("Agent Action Failed", message(failure), failure);
        }
        nextRefresh = 0;
    }

    private AgentToggles readToggles(String scope) {
        return service().readPacks(scope);
    }

    private PopupRow note(String id, String title, String detail) {
        MountableButtonWidget widget = notes.computeIfAbsent(id, ignored -> text(title));
        widget.setName(title);
        widget.setMessage(title);
        widget.setDescription(detail);
        if (id.startsWith("recovery:")) widget.setHiddenText("Inspect The Owning Service Before Retrying. A Recovery Identity Does Not Establish Final Target State");
        return noteRows.computeIfAbsent(id, ignored -> row(id, widget));
    }

    private void replaceRows(AgentForm setting, List<PopupRow> rows) {
        List<PopupRow> before = setting.getRows();
        boolean same = before.size() == rows.size();
        for (int index = 0; same && index < before.size(); index++) {
            same = before.get(index).id.equals(rows.get(index).id) && before.get(index).getWidgets().equals(rows.get(index).getWidgets());
        }
        if (same) return;
        setting.setRows(rows);
        if (active && screen != null) refresh.run();
    }

    private final class TaskRow {
        private final MountableButtonWidget widget;
        private final IconButton cancel;
        private final IconButton dismiss;
        private AgentTaskView value;
        private AgentForm popup;
        private DetailRequest details;

        private TaskRow(String id) {
            AgentThread owner = session;
            cancel = AgentPane.icon("stop.png", "Cancel Task", () -> operate(() -> {
                if (requireSession() != owner) throw new IllegalStateException("Agent Session Changed");
                owner.cancel(id).whenComplete((accepted, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (!active || session != owner) return;
                    if (failure != null || !Boolean.TRUE.equals(accepted)) Notification.error("Task Not Cancelled", failure == null
                            ? "The Owner Did Not Accept Cancellation" : message(failure), failure);
                    nextRefresh = 0;
                }));
            }));
            dismiss = AgentPane.icon("close.png", "Dismiss Task", () -> operate(() -> {
                if (requireSession() != owner) throw new IllegalStateException("Agent Session Changed");
                owner.releaseTask(id);
            }));
            widget = new MountableButtonWidget.Builder(id).onClick(this::details).addWidget(cancel).addWidget(dismiss).build();
            widget.entranceAnimationEnabled = false;
        }

        private void update(AgentTaskView task) {
            value = task;
            widget.setName(task.capabilityId());
            widget.setMessage(task.capabilityId());
            widget.setHiddenText(outcome(task) + (task.state() == AgentTask.State.RUNNING ? " · " + Math.round(task.progress() * 100) + "%" : ""));
            widget.setDescription(task.targetId() + " · " + AgentRedaction.text(task.message()));
            widget.setHint("Task: " + task.id() + "\nMutation: " + task.mutationId() + "\nRecovery: " + (task.result() == null ? "" : task.result().recoveryId())
                    + "\nA Task Outcome Does Not Establish Final Server Health Or State");
            cancel.setVisible(task.state() == AgentTask.State.RUNNING);
            cancel.setActive(cancel.isVisible() && task.cancellable());
            dismiss.setVisible(!cancel.isVisible());
            dismiss.setActive(dismiss.isVisible());
        }

        private void details() {
            close();
            if (value == null || !active || screen == null || view == null || view.catalog() == null) return;
            DetailRequest request = new DetailRequest(value.id(), session, view.catalog().context(), generation, selectedTarget());
            details = request;
            ScreenManager.getInstance().execute(() -> publishDetails(request));
        }

        private String selectedTarget() {
            return chosenServer;
        }

        private AgentTaskView authorizedDetails(DetailRequest request) {
            if (details != request || !active || screen == null || request.generation() != generation || session != request.owner()
                    || service().session() != request.owner() || taskRows.get(request.id()) != this
                    || !request.target().equals(selectedTarget()) || !request.context().equals(request.owner().context())) return null;
            AgentTaskView task = request.owner().taskView(request.id());
            if (task == null || !request.context().equals(request.owner().context())) return null;
            return task;
        }

        private void validateDetails() {
            if (details == null) return;
            try {
                if (authorizedDetails(details) == null) close();
            } catch (RuntimeException unavailable) {
                close();
            }
        }

        private void publishDetails(DetailRequest request) {
            try {
                AgentTaskView current = authorizedDetails(request);
                if (current == null) {
                    if (details == request) close();
                    return;
                }
                List<String> lines = new ArrayList<>(List.of("Action: " + current.capabilityId(), "Target: " + current.targetId(),
                        "Task: " + current.id(), "Mutation: " + current.mutationId(), "Outcome: " + outcome(current),
                        AgentRedaction.text(current.message()), "Task Completion Does Not Establish Final Server Health Or State"));
                if (current.result() != null) {
                    lines.add("Result: " + AgentRedaction.text(current.result().message()));
                    lines.add("Recovery: " + current.result().recoveryId());
                    lines.add(new GsonBuilder().setPrettyPrinting().create().toJson(AgentRedaction.json(current.result().data())));
                }
                TextAreaWidget result = textArea(280);
                result.setText(String.join("\n", lines));
                AgentForm prepared = new AgentForm.Builder("Agent Task Result")
                        .addRow("result", "", result).onClose(this::close).build();
                if (authorizedDetails(request) == null) {
                    if (details == request) close();
                    return;
                }
                popup = prepared;
                present.accept(popup);
            } catch (RuntimeException unavailable) {
                if (details == request) close();
            }
        }

        private void close() {
            details = null;
            AgentForm previous = popup;
            popup = null;
            if (previous != null) previous.setVisible(false);
        }
    }

    private final class GrantRow {
        private final AgentConsent owner;
        private final AgentConsent.Principal principal;
        private final AgentThread session;
        private final ToggleWidget toggle;
        private final MountableButtonWidget widget;
        private boolean updating = true;

        private GrantRow(AgentConsent owner, AgentConsent.Principal principal, AgentThread session, String targetId, AgentConsent.Grant grant) {
            this.owner = owner;
            this.principal = principal;
            this.session = session;
            toggle = new ToggleWidget.Builder().toggled(false).onChange(allowed -> {
                if (updating) return;
                operate(() -> {
                    if (requireSession() != session || service().access() != owner) throw new IllegalStateException("Agent Session Changed");
                    if (!targetId.isBlank() && !session.settings().targets().contains(targetId)) throw new IllegalStateException("Select This Target First");
                    owner.grant(principal, targetId, grant.id(), allowed);
                });
            }).entranceAnimation(false).build();
            widget = AgentPane.field(String.join(", ", grant.actions()), grant.global() ? "Application Permission · " + grant.id() : "Target: " + targetName(targetId), toggle);
            updating = false;
        }

        private void update(boolean allowed, boolean editable) {
            updating = true;
            try {
                if (toggle.getValue() != allowed) toggle.setValue(allowed);
                toggle.setActive(editable);
                toggle.setHint(editable ? "Allow These Exact Actions For This Session" : "Select This Target Before Allowing Its Actions");
                widget.setHiddenText(allowed ? "Allowed" : "Not Allowed");
            } finally {
                updating = false;
            }
        }
    }

    private static TextAreaWidget textArea(int height) {
        CodeEditorWidget text = new CodeEditorWidget(0, 0, 250, height);
        text.setReadOnly(true);
        text.setWordWrap(true);
        text.setActive(false);
        text.setEnableHoverColors(false);
        text.setCursorHoverReactive(false);
        text.setShowCursorLineHighlight(false);
        text.setShowSearchMatchHighlight(false);
        text.setShowLineNumbers(false);
        text.setShowSearchNavigation(false);
        text.entranceAnimationEnabled = false;
        text.setAnimateLayout(false);
        return text;
    }

    private static MountableButtonWidget text(String title) {
        return card(title, "");
    }

    private static MountableButtonWidget card(String title, String detail) {
        MountableButtonWidget widget = new MountableButtonWidget.Builder(title).description(detail).build();
        widget.setEnableHoverColors(false);
        widget.setCursorHoverReactive(false);
        widget.entranceAnimationEnabled = false;
        return widget;
    }

    private static PopupRow row(String id, AnimatedWidget... widgets) {
        return new PopupRow.Builder("", widgets).id(id).build();
    }

    private static String scopeName(Scope value) {
        return switch (value) {
            case PRODUCT -> "All Agents";
            case PROFILE -> "This Agent";
            case SESSION -> "This Conversation";
        };
    }

    private static String title(String value) {
        return Arrays.stream(value.toLowerCase(Locale.ROOT).split("_")).map(word -> Character.toUpperCase(word.charAt(0)) + word.substring(1)).collect(Collectors.joining(" "));
    }

    private static String outcome(AgentTaskView task) {
        if (task.state() == AgentTask.State.SUCCEEDED && (task.capabilityId().startsWith("server.lifecycle.")
                || task.capabilityId().equals("server.console.command"))) return "Action Accepted";
        return title(task.state().name());
    }

    private static String message(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null) cause = cause.getCause();
        return cause.getMessage() == null ? "Agent Action Failed" : cause.getMessage();
    }

    private record View(AgentClient service, AgentThread session, AgentThread.Snapshot snapshot, AgentThread.Settings controls,
                        EffectiveCapabilityCatalog catalog, AgentServerRegistry.Snapshot servers, List<AgentApproval> approvals,
                        List<AgentCapability> active, List<AgentTaskView> tasks, AgentAvailability host, ConsentView consent, String selection, List<AgentUpdate> history, List<RetainedTask> recoveries) {}

    private record ConsentView(AgentConsent owner, AgentConsent.Principal principal, List<AgentConsent.Grant> choices,
                               Set<String> global, String target, Set<String> local) {}

    private record DetailRequest(String id, AgentThread owner, AgentContext context, long generation, String target) {}
}
