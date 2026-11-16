package redxax.oxy.remotely.agent.ui;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.agent.AgentApproval;
import redxax.oxy.remotely.agent.AgentAccess;
import redxax.oxy.remotely.agent.AgentProfile;
import redxax.oxy.remotely.agent.AgentService;
import redxax.oxy.remotely.agent.AgentSession;
import redxax.oxy.remotely.agent.AgentTaskView;
import redxax.oxy.remotely.agent.AgentTargets;
import redxax.oxy.remotely.agent.AgentToggles;
import redxax.oxy.remotely.agent.AgentToggles.Mode;
import redxax.oxy.remotely.agent.AgentUpdate;
import redxax.oxy.remotely.agent.runtime.AgentConsent;
import redxax.oxy.remotely.config.RemotelyConfigStore;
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
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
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
import java.util.function.Supplier;
import java.util.stream.Collectors;

public final class AgentSettingsController {
    private enum Scope { PRODUCT, PROFILE, SESSION }

    private record PendingOpen(long operation, AgentService service, AgentSession previous, long sessionGeneration,
                               AgentProfile profile, AgentAccess.Identity identity, AgentConsent.Principal principal, String serverId) { }
    private PendingOpen pendingOpen;
    private long openOperation;

    private final Supplier<AgentService> services;
    private final RemotelyConfigStore config;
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
    private final AnimatedButton connect = action("Connect", this::connect);
    private final AnimatedButton reconnect = action("Reconnect", () -> operate(() -> service().reconnect()));
    private final AnimatedButton disconnect = action("Disconnect", this::disconnect);
    private final AnimatedButton newSession = action("New Session", () -> operate(() -> open(service())));
    private final DropDownWidget<AgentProfile.Access> accessMode;
    private final DropDownWidget<Scope> scope;
    private final AnimatedButton clearTools = action("Disable All", () -> operate(() -> {
        AgentSession owner = requireSession();
        for (AgentCapability tool : owner.activeTools()) owner.setToolEnabled(tool.id(), false);
    }));
    private final MountableButtonWidget toolSummary = card("No Tools Enabled", "");
    private final TextInputWidget toolSearch = input("Search Features, Tools And Servers", 256);
    private final ToggleWidget serverToggle;
    private final MountableButtonWidget serverUse;
    private final AnimatedButton readAccess = action("Review Read Access", this::reviewReadAccess);
    private final PopupRow scopeRow;
    private final PopupRow emptyApproval = row("approval-empty", text("No Pending Approvals"));
    private final PopupRow emptyTask = row("task-empty", text("No Agent Tasks"));
    private String chosenServer = "";
    private AgentForm serverForm;
    private boolean serverSyncing;
    private Map<String, PopupRow> packList = Map.of();
    private List<PopupRow> targetPackList = List.of();
    private List<PopupRow> globalGrantList = List.of();
    private List<PopupRow> localGrantList = List.of();
    private List<PopupRow> serverList = List.of();
    private Map<String, List<ToolRow>> toolsByPack = Map.of();
    private Object serverStamp;
    private ReScreen screen;
    private Runnable refresh = () -> {};
    private AgentForm detailPopup;
    private AgentSession detailOwner;
    private AgentContext detailContext;
    private AgentService service;
    private AgentSession session;
    private View view;
    private boolean active;
    private boolean requested;
    private boolean accessRequested;
    private boolean loading;
    private boolean syncing;
    private boolean savingConfig;
    private boolean configSavePending;
    private AgentSession observedSession;
    private AgentService backgroundService;
    private AgentSession backgroundSession;
    private AgentProfile backgroundProfile;
    private final Consumer<AgentSession.Snapshot> sessionListener = snapshot -> ScreenManager.getInstance().execute(() -> {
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

    public AgentSettingsController(Supplier<AgentService> services, RemotelyConfigStore config, Consumer<AgentForm> present) {
        this.present = present;
        this.services = Objects.requireNonNull(services, "services");
        this.config = Objects.requireNonNull(config, "config");
        syncing = true;
        toolSearch.setOnChange(() -> {
            serverStamp = null;
            renderServers();
            renderAccess();
        });
        accessMode = new DropDownWidget.Builder<>(List.of(AgentProfile.Access.FULL_ACCESS, AgentProfile.Access.ASK))
                .selectedItem(AgentProfile.Access.FULL_ACCESS).displayFunction(value -> value == AgentProfile.Access.FULL_ACCESS ? "Full Access" : "Ask")
                .onSelectionChanged(value -> { if (!syncing && value != null) changeAccess(value); }).size(150, 18).entranceAnimation(false).build();
        accessMode.setHint("Full Access Auto Approves Actions Allowed By Your Account. Ask Waits For Your Decision Before Each Tool Action");
        scope = new DropDownWidget.Builder<>(Arrays.asList(Scope.values())).selectedItem(Scope.PROFILE)
                .displayFunction(AgentSettingsController::scopeName).onSelectionChanged(value -> {
                    if (syncing) return;
                    renderPacks();
                    renderAccess();
                }).size(150, 18).entranceAnimation(false).build();
        scope.setHint("Choose Where Feature Changes Apply. A Feature Works Only When Every Level Allows It");
        scopeRow = new PopupRow.Builder("Applies To", scope).id("scope").build();
        serverToggle = new ToggleWidget.Builder().onChange(enabled -> {
            if (!serverSyncing) selectTarget(chosenServer, enabled);
        }).size(36, 18).entranceAnimation(false).build();
        serverUse = new MountableButtonWidget.Builder("Share With The Agent").addWidget(serverToggle).build();
        serverUse.setEnableHoverColors(false);
        serverUse.setCursorHoverReactive(false);
        serverUse.entranceAnimationEnabled = false;
        toolSummary.addMountedWidget(clearTools);
        connection.setRows(List.of(row("status", status), new PopupRow.Builder("Agent Access", accessMode).id("access-mode").build(), row("process-permissions", card("Agent Process Access",
                "The Agent Uses Your Computer Account. Tool Consent Does Not Create An OS Sandbox")),
                row("connection-actions", connect, disconnect), row("conversation-actions", reconnect, newSession)));
        approvals.setRows(List.of(emptyApproval));
        tasks.setRows(List.of(emptyTask));
        access.setRows(List.of(row("search", toolSearch), note("access-empty", "Open An Agent Session To Configure Tools And Access", "")));
        connect.setActive(false);
        reconnect.setActive(false);
        disconnect.setActive(false);
        clearTools.setActive(false);
        newSession.setActive(false);
        newSession.setHint("Replace The Current Agent Session. Accepted Operations Can Continue On Their Targets");
        syncing = false;
    }

    public void backgroundFromPanel() {
        AgentService owner = services.get();
        if (!active || owner == null) return;
        resumeOpen();
        if (pendingOpen != null || owner.historyState().state() != AgentService.HistoryState.READY
                || owner.targets().admission() != AgentServerRegistry.Admission.READY) return;
        AgentSession current = owner.session();
        if (current == null) return;
        AgentSession.Snapshot captured = current.snapshot();
        AgentProfile saved = captured.profile();
        if (owner.availability(saved).state() != AgentAvailability.State.READY) return;
        if (backgroundService == owner && backgroundSession == current && backgroundProfile != null
                && backgroundProfile.id().equals(saved.id()) && backgroundProfile.agentId().equals(saved.agentId())
                && backgroundProfile.launch().equals(saved.launch()) && backgroundProfile.integrations().equals(saved.integrations())) return;
        backgroundService = owner;
        backgroundSession = current;
        backgroundProfile = saved;
        if (captured.state() == AgentSession.State.NEW || captured.state() == AgentSession.State.DISCONNECTED
                && !captured.detail().equals("Disconnected By You")) operate(owner::reconnect);
    }

    public void connectFromPanel() { connect(); }
    public void connectFromPanel(String serverId) { connect(serverId); }
    public void newConversationFromPanel(String serverId) {
        operate(() -> open(service(), serverId));
    }
    public void newConversationFromPanel(AgentSession owner, AgentContext captured) {
        newConversationFromPanel(owner, captured, "");
    }
    public void newConversationFromPanel(AgentSession owner, AgentContext captured, String serverId) {
        operate(() -> { requireContext(owner, captured); open(service(), serverId); });
    }

    List<PopupRow> approvalRows() {
        try {
            if (view == null || !current(view)) return List.of();
            return approvalRows.values().stream().flatMap(value -> value.rows().stream()).toList();
        } catch (RuntimeException unavailable) { return List.of(); }
    }


    public String attention() {
        if (view == null || view.session() == null) return "";
        String pending = view.approvals().stream().filter(value -> value.state() == AgentApproval.State.PENDING).map(AgentApproval::id).sorted().collect(Collectors.joining(","));
        return pending.isEmpty() ? "" : view.snapshot().id() + ":" + view.snapshot().generation() + ":" + pending;
    }

    public Map<String, List<AgentForm>> sections() {
        requested = true;
        Map<String, List<AgentForm>> sections = new LinkedHashMap<>();
        sections.put("Conversation", List.of(connection, activity));
        sections.put("Approvals", List.of(approvals));
        sections.put("Tools And Access", List.of(access));
        sections.put("Tasks", List.of(tasks, recovery));
        sections.put("Activity", List.of(activity));
        return Map.copyOf(sections);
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
        pendingOpen = null;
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
        taskRows.values().forEach(TaskRow::close);
    }

    public void tick() {
        if (!active || !requested) return;
        resumeOpen();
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
        AgentService owner = services.get();
        if (owner == null) return null;
        AgentSession current = owner.session();
        AgentServerRegistry.Snapshot servers = owner.targets().snapshot();
        ConsentView consent = consent(owner, consentTarget);
        if (current == null) {
            return new View(owner, null, null, null, null, servers, List.of(), List.of(), List.of(), owner.directory().snapshot().selectedProfile() == null ? AgentAvailability.unavailable("Choose An Agent Profile") : owner.availability(owner.directory().snapshot().selectedProfile()), consent, consentTarget, List.of(), List.of());
        }
        AgentSession.Snapshot snapshot = current.snapshot();
        if (snapshot.state() == AgentSession.State.CLOSED) {
            return new View(owner, current, snapshot, null, null, servers, List.of(), List.of(), List.of(), null, consent, consentTarget, List.of(), List.of());
        }
        if (owner.targets().admission() != AgentServerRegistry.Admission.READY) {
            return new View(owner, current, snapshot, null, null, servers, List.of(), List.of(), List.of(), owner.availability(snapshot.profile()), consent, consentTarget, List.of(), List.of());
        }
        EffectiveCapabilityCatalog effective = current.catalog();
        List<AgentTaskView> taskViews = current.taskViews();
        AgentSession.Settings controls = current.settings();
        List<AgentApproval> decisions = current.approvals();
        List<AgentCapability> exact = current.activeTools();
        if (!snapshot.equals(current.snapshot()) || !effective.context().equals(current.context()) || !controls.equals(current.settings())
                || !owner.targets().snapshot().revision().equals(servers.revision())) {
            throw new IllegalStateException("Agent Controls Changed. Refreshing");
        }
        return new View(owner, current, snapshot, controls, effective, servers, decisions, exact, taskViews,
                owner.availability(snapshot.profile()), consent(owner, consentTarget), consentTarget, current.history(), current.recoveries());
    }

    private static ConsentView consent(AgentService owner, String target) {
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
        AgentSession previous = session;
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
        String name = next == null ? "Agent Host Unavailable" : session == null
                ? hostReady ? "Ready To Connect" : "Agent Host Unavailable" : title(next.snapshot().state().name());
        status.setName(name);
        status.setMessage(name);
        status.setDescription(next == null ? "No Agent Service Has Been Connected To This Application" : session == null
                ? "Choose A Saved Profile In Home, Then Connect" : next.snapshot().profile().title() + " · " + next.snapshot().detail());
        if (next != null && next.host() != null && next.host().state() != AgentAvailability.State.READY) status.setDescription(next.host().reason());
        boolean connecting = next != null && next.snapshot() != null && next.snapshot().state() == AgentSession.State.CONNECTING;
        boolean ready = next != null && next.snapshot() != null && next.snapshot().state() == AgentSession.State.READY;
        boolean historyReady = service != null && service.historyState().state() == AgentService.HistoryState.READY;
        if (service != null && !historyReady) {
            AgentService.History history = service.historyState();
            String historyName = history.state() == AgentService.HistoryState.LOADING ? "Loading Conversations" : "Conversations Unavailable";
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
        connect.setActive(historyReady && hostReady && !connecting && !ready);
        reconnect.setActive(session != null && hostReady && !connecting && !ready && next.snapshot().state() != AgentSession.State.CLOSED);
        disconnect.setActive(session != null && (connecting || ready));
        newSession.setActive(historyReady && !connecting);
        newSession.setMessage("New Conversation");
        syncing = true;
        try {
            AgentProfile selected = session != null ? session.snapshot().profile() : service == null ? null : service.directory().snapshot().selectedProfile();
            accessMode.setSelectedItem(selected == null ? AgentProfile.Access.FULL_ACCESS : selected.access());
            accessMode.setActive(selected != null);
        } finally { syncing = false; }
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
        AgentService owner = services.get();
        if (next == null) return owner == null;
        String selected = chosenServer;
        if (owner != next.service() || owner.session() != next.session() || !selected.equals(next.selection())
                || !next.servers().revision().equals(owner.targets().snapshot().revision())
                || !Objects.equals(next.consent(), consent(owner, selected))) return false;
        if (next.session() == null) return true;
        if (!next.snapshot().equals(next.session().snapshot())) return false;
        if (next.catalog() == null) return next.snapshot().state() == AgentSession.State.CLOSED || owner.targets().admission() != AgentServerRegistry.Admission.READY;
        AgentContext captured = next.catalog().context();
        return captured.equals(next.session().context()) && next.controls().equals(next.session().settings())
                && next.snapshot().equals(next.session().snapshot()) && captured.authority().current();
    }

    private void invalidateView() {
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
        boolean editable = session != null && view.controls() != null;
        List<Object> stamp = List.of(view.servers().revision(), selected, query, editable, session == null ? "" : session.snapshot().id());
        if (stamp.equals(serverStamp)) return;
        Set<String> ids = new LinkedHashSet<>();
        List<PopupRow> rows = new ArrayList<>();
        for (AgentServerRegistry.Server server : view.servers().servers()) {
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
            select = new ToggleWidget.Builder().onChange(enabled -> { if (!syncing) selectTarget(id, enabled); }).size(36, 18).entranceAnimation(false).build();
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
            AgentSession owner = requireSession();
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
        AgentServerRegistry.Server server = server(chosenServer);
        if (server == null || view.controls() == null) {
            form.setRows(List.of(note("server-missing", "This Server Is Unavailable", "Open Tools And Access Again To Review Current Servers")));
            return;
        }
        boolean selected = view.controls().targets().contains(server.id());
        serverSyncing = true;
        try { if (serverToggle.getValue() != selected) serverToggle.setValue(selected); }
        finally { serverSyncing = false; }
        serverToggle.setActive(session != null);
        serverUse.setDescription(server.backend() + " · " + (selected ? "The Agent Can Use This Server" : "The Agent Cannot Use This Server"));
        readAccess.setActive(session != null);
        List<PopupRow> rows = new ArrayList<>();
        rows.add(row("server-use", serverUse));
        rows.add(note("server-features", "Features On This Server", "These Choices Apply Only To " + server.name()));
        rows.addAll(targetPackList);
        rows.add(note("server-permissions", "Permissions On This Server", "Permissions Last For Your Current Session"));
        rows.addAll(localGrantList);
        rows.add(row("server-read", readAccess));
        form.setRows(rows);
    }

    private void renderPacks() {
        if (view == null || view.catalog() == null) return;
        AgentSession.Settings controls = view.controls();
        Scope selectedScope = scope.getSelectedItem() == null ? Scope.PROFILE : scope.getSelectedItem();
        List<Object> stamp = List.of(view.catalog().revision(), view.catalog().generation(), controls, view.snapshot().profile(), selectedScope, chosenServer);
        if (stamp.equals(packStamp)) return;
        Map<String, PopupRow> global = new LinkedHashMap<>();
        List<PopupRow> local = new ArrayList<>();
        boolean localEditable = !chosenServer.isBlank() && controls.targets().contains(chosenServer);
        AgentToggles serverPacks = controls.targetPacks().getOrDefault(chosenServer, AgentToggles.disabled());
        for (AgentPack pack : view.catalog().packs()) {
            AgentPackRow packRow = packRows.computeIfAbsent(pack.id(), id -> new AgentPackRow(pack.title(), mode -> changePack(id, mode, false)));
            AgentToggles values = switch (selectedScope) {
                case PRODUCT -> controls.product();
                case PROFILE -> view.snapshot().profile().toggles();
                case SESSION -> controls.session();
            };
            Mode effective = controls.product().mode(pack.id()).intersect(view.snapshot().profile().toggles().mode(pack.id()))
                    .intersect(controls.session().mode(pack.id()));
            packRow.update(pack.title(), pack.summary(), values.mode(pack.id()), effective, true,
                    "Applies To " + scopeName(selectedScope) + ". Your Account Permissions And Agent Access Mode Still Apply");
            global.put(pack.id(), row("pack:" + pack.id(), packRow.widget()));
            if (chosenServer.isBlank()) continue;
            AgentPackRow localRow = targetPackRows.computeIfAbsent(pack.id(), id -> new AgentPackRow(pack.title(), mode -> changePack(id, mode, true)));
            Mode mode = serverPacks.mode(pack.id());
            localRow.update(pack.title(), pack.summary(), mode, effective.intersect(mode), localEditable,
                    localEditable ? "Applies Only To This Server" : "Share This Server With The Agent Before Changing Its Features");
            local.add(row("server-pack:" + pack.id(), localRow.widget()));
        }
        packList = global;
        targetPackList = List.copyOf(local);
        packStamp = stamp;
    }

    private void renderCatalog() {
        if (view == null || view.catalog() == null) return;
        String stamp = view.catalog().revision() + ":" + view.catalog().generation() + ":" + view.servers().revision() + ":" + view.active().stream().map(AgentCapability::id).sorted().collect(Collectors.joining(","));
        if (!stamp.equals(displayedCatalog)) {
            AgentSession owner = session;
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
            replaceRows(access, List.of(row("search", toolSearch), note("access-empty", "Open An Agent Session To Configure Tools And Access", "")));
            return;
        }
        String query = query();
        List<PopupRow> rows = new ArrayList<>();
        rows.add(row("search", toolSearch));
        rows.add(note("features-header", "Features And Tools", "Each Feature Groups Related Tools. Off Hides Them, Ask Waits For Your Approval And On Lets The Agent Use Them"));
        rows.add(scopeRow);
        rows.add(row("tool-summary", toolSummary));
        Set<String> listed = new LinkedHashSet<>();
        for (AgentPack pack : view.catalog().packs()) {
            listed.add(pack.id());
            List<ToolRow> tools = toolsByPack.getOrDefault(pack.id(), List.of());
            boolean packMatch = query.isBlank() || (pack.title() + " " + pack.summary()).toLowerCase(Locale.ROOT).contains(query);
            List<ToolRow> matched = packMatch ? tools : tools.stream().filter(tool -> tool.matches(query)).toList();
            if (!packMatch && matched.isEmpty()) continue;
            PopupRow packRow = packList.get(pack.id());
            if (packRow != null) rows.add(packRow);
            for (ToolRow tool : matched) rows.add(tool.row);
        }
        List<ToolRow> other = toolsByPack.entrySet().stream().filter(entry -> !listed.contains(entry.getKey()))
                .flatMap(entry -> entry.getValue().stream()).filter(tool -> query.isBlank() || tool.matches(query)).toList();
        if (!other.isEmpty()) {
            rows.add(note("other-tools", "Other Tools", ""));
            other.forEach(tool -> rows.add(tool.row));
        }
        rows.add(note("permissions-header", "Application Permissions", "Permissions Last For Your Current Session. Feature Choices And Approvals Still Apply"));
        rows.addAll(globalGrantList);
        rows.add(note("servers-header", "Servers", "Choose Which Servers The Agent Can Use. Open A Server To Review Its Features And Permissions"));
        if (serverList.isEmpty()) rows.add(note("servers-empty", query.isBlank() ? "No Servers Available" : "No Matching Servers", ""));
        else rows.addAll(serverList);
        replaceRows(access, rows);
    }

    private final class ToolRow {
        private AgentSession owner;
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
        }).size(36, 18).entranceAnimation(false).build();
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
        private void bind(AgentSession owner, AgentContext context, List<EffectiveCapabilityCatalog.Entry> entries, boolean selected) {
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

    private void requireContext(AgentSession owner, AgentContext captured) {
        if (requireSession() != owner || !captured.equals(owner.context()) || !captured.authority().current()) {
            throw new IllegalStateException("Agent Context Changed. Review The Current Controls");
        }
    }

    private void toolDetails(AgentSession owner, AgentContext captured, EffectiveCapabilityCatalog.Entry entry) {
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
            AgentSession owner = requireSession();
            if (view == null || view.catalog() == null || !current(view)) throw new IllegalStateException("Agent Access Is Refreshing");
            AgentServerRegistry.Server chosen = server(chosenServer);
            if (chosen == null) throw new IllegalStateException("Choose A Server First");
            if (!(service().access() instanceof AgentConsent consent)) throw new IllegalStateException("This Host Has No Local Consent Controls");
            AgentConsent.Principal principal = consent.principal();
            if (principal == null) throw new IllegalStateException("Agent Access Is Unavailable");
            AgentContext captured = owner.context();
            List<AgentCapability> reads = view.catalog().entries().stream().filter(entry -> entry.targetId().equals(chosen.id()))
                    .map(EffectiveCapabilityCatalog.Entry::capability).filter(tool -> tool.effect() == AgentCapability.Effect.READ
                            && Set.of(ServerAgentTools.OVERVIEW, ServerAgentTools.LOGS).contains(tool.pack()))
                    .filter(tool -> tool.requiredGrants().stream().noneMatch(grant -> view.catalog().capabilities().values().stream()
                            .anyMatch(other -> other.effect() != AgentCapability.Effect.READ && other.requiredGrants().contains(grant))))
                    .distinct().toList();
            if (reads.isEmpty()) throw new IllegalStateException("This Server Has No Safe Overview Or Log Permissions");
            closeDetails();
            ToggleWidget overview = new ToggleWidget.Builder().toggled(true).size(36, 18).build();
            ToggleWidget logs = new ToggleWidget.Builder().toggled(true).size(36, 18).build();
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
                        AgentSession.Settings controls = owner.settings();
                        AgentToggles product = controls.product();
                        AgentToggles profile = owner.snapshot().profile().toggles();
                        AgentToggles sessionPacks = controls.session();
                        AgentToggles local = controls.targetPacks().getOrDefault(chosen.id(), AgentToggles.ready());
                        for (String pack : selected.stream().map(AgentCapability::pack).distinct().toList()) {
                            product = product.with(pack, Mode.ASK);
                            profile = profile.with(pack, Mode.ASK);
                            sessionPacks = sessionPacks.with(pack, Mode.ASK);
                            local = local.with(pack, Mode.ASK);
                        }
                        Set<String> targets = new LinkedHashSet<>(controls.targets());
                        targets.add(chosen.id());
                        Map<String, AgentToggles> targetPacks = new LinkedHashMap<>(controls.targetPacks());
                        targetPacks.put(chosen.id(), local);
                        closeDetails();
                        owner.configure(owner.snapshot().profile().withToggles(profile), new AgentSession.Settings(controls.application(), controls.runtime(),
                                product, sessionPacks, targets, targetPacks));
                        for (String grant : selected.stream().flatMap(tool -> tool.requiredGrants().stream()).distinct().toList()) {
                            consent.grant(principal, chosen.id(), grant, true);
                        }
                        Set<String> exact = owner.activeTools().stream().map(AgentCapability::id).collect(Collectors.toCollection(LinkedHashSet::new));
                        exact.addAll(selected.stream().map(AgentCapability::id).toList());
                        owner.activate(exact);
                        saveToggles("product", product);
                        persistConfig();
                        AgentProfile saved = service().directory().snapshot().profiles().get(owner.snapshot().profile().id());
                        if (saved == null) throw new IllegalStateException("Read Access Is Applied In This Conversation. The Saved Profile Is Unavailable");
                        AgentToggles committedProfile = profile;
                        service().directory().save(saved.withToggles(committedProfile), service().directory().snapshot().saved().revision())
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
            chosenServer = "";
            packStamp = null;
            grantStamp = null;
            nextRefresh = 0;
        }
        if (previous != null) previous.setVisible(false);
    }

    private void renderApprovals() {
        List<AgentApproval> values = view == null ? List.of() : view.approvals();
        if (values.equals(approvalStamp) && !approvalRows.isEmpty()) return;
        Set<String> ids = values.stream().map(AgentApproval::id).collect(Collectors.toSet());
        approvalRows.entrySet().removeIf(entry -> {
            if (ids.contains(entry.getKey())) return false;
            entry.getValue().close();
            return true;
        });
        List<PopupRow> rows = new ArrayList<>();
        for (AgentApproval approval : values) {
            AgentSession owner = session;
            AgentApprovalRow current = approvalRows.computeIfAbsent(approval.id(), ignored -> new AgentApprovalRow(approval,
                    (id, answer) -> operate(() -> {
                        if (requireSession() != owner || view == null || !current(view)) throw new IllegalStateException("Agent Session Changed");
                        owner.answerApproval(id, answer);
                    }), () -> screen, present));
            current.update(approval);
            if (approval.state() == AgentApproval.State.PENDING) rows.addAll(current.rows());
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
            localGrantList = List.of(unavailable);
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
        AgentSession owner = session;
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
        private AgentSession owner;
        private AgentContext context;
        private List<AgentUpdate> updates = List.of();
        private String details;

        private ActivityRow(String key) {
            this.key = key;
            widget = new MountableButtonWidget.Builder("Agent Tool Activity").onClick(this::details).build();
            widget.entranceAnimationEnabled = false;
            row = row("activity:" + key, widget);
        }

        private void bind(AgentSession owner, AgentContext context) {
            this.owner = owner;
            this.context = context;
        }

        private void update(List<AgentUpdate> values) {
            if (updates.equals(values)) return;
            updates = List.copyOf(values);
            details = null;
            AgentUpdate last = updates.getLast();
            String title = updates.stream().map(value -> value.payload().title()).filter(value -> !value.isBlank()).findFirst().orElse("Agent Tool Activity");
            widget.setName(title);
            widget.setMessage(title);
            widget.setDescription(last.toolCallId() + " · " + last.status());
        }

        private void details() {
            operate(() -> {
                if (!active || activityRows.get(key) != this) throw new IllegalStateException("Agent Activity Changed");
                AgentSession capturedOwner = owner;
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

    static void applyAccess(AgentService service, AgentProfile.Access mode, Consumer<Throwable> failure) {
        AgentSession owner = service.session();
        AgentProfile current = owner == null ? service.directory().snapshot().selectedProfile() : owner.snapshot().profile();
        if (current == null) throw new IllegalStateException("Choose An Agent Profile");
        if (current.access() == mode) return;
        AgentProfile saved = service.directory().snapshot().profiles().get(current.id());
        if (saved == null) throw new IllegalStateException("Saved Profile Is Unavailable");
        service.directory().save(saved.withAccess(mode), service.directory().snapshot().saved().revision()).whenComplete((snapshot, problem) -> {
            if (problem != null) failure.accept(problem);
        });
    }

    private void changeAccess(AgentProfile.Access mode) {
        operate(() -> applyAccess(service(), mode, failure -> ScreenManager.getInstance().execute(() -> {
            if (active) Notification.error("Agent Access Not Saved", message(failure), failure);
        })));
    }

    private void changePack(String pack, Mode mode, boolean server) {
        operate(() -> {
            AgentSession owner = requireSession();
            AgentSession.Settings current = owner.settings();
            AgentProfile profile = owner.snapshot().profile();
            AgentToggles product = current.product();
            AgentToggles sessionPacks = current.session();
            Map<String, AgentToggles> targetPacks = new LinkedHashMap<>(current.targetPacks());
            Scope selectedScope = scope.getSelectedItem() == null ? Scope.PROFILE : scope.getSelectedItem();
            if (server) {
                if (chosenServer.isBlank() || !current.targets().contains(chosenServer)) throw new IllegalStateException("Share This Server With The Agent First");
                targetPacks.put(chosenServer, targetPacks.getOrDefault(chosenServer, AgentToggles.disabled()).with(pack, mode));
            } else switch (selectedScope) {
                case PRODUCT -> product = product.with(pack, mode);
                case PROFILE -> profile = profile.withToggles(profile.toggles().with(pack, mode));
                case SESSION -> sessionPacks = sessionPacks.with(pack, mode);
            }
            owner.configure(profile, new AgentSession.Settings(current.application(), current.runtime(), product, sessionPacks, current.targets(), targetPacks));
            saveToggles("product", product);
            if (!server && selectedScope == Scope.PROFILE) {
                AgentProfile saved = service().directory().snapshot().profiles().get(profile.id());
                if (saved == null) throw new IllegalStateException("Saved Profile Is Unavailable");
                service().directory().save(saved.withToggles(profile.toggles()), service().directory().snapshot().saved().revision())
                        .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                            if (failure != null && active) Notification.error("Profile Access Not Saved", message(failure), failure);
                        }));
            }
            persistConfig();
        });
    }

    private void selectTarget(String id, boolean enabled) {
        operate(() -> {
            AgentSession owner = requireSession();
            if (id.isBlank()) throw new IllegalStateException("Choose A Server");
            AgentSession.Settings current = owner.settings();
            Set<String> selected = new LinkedHashSet<>(current.targets());
            Map<String, AgentToggles> targetPacks = new LinkedHashMap<>(current.targetPacks());
            if (enabled) {
                if (selected.add(id)) targetPacks.put(id, targetPacks.getOrDefault(id, AgentToggles.ready()).withDefaults());
            } else selected.remove(id);
            owner.configure(owner.snapshot().profile(), new AgentSession.Settings(current.application(), current.runtime(),
                    current.product(), current.session(), selected, targetPacks));
        });
        serverStamp = null;
    }

    private void persistConfig() {
        configSavePending = true;
        if (savingConfig) return;
        configSavePending = false;
        savingConfig = true;
        Async.supplyAsync(() -> {
            config.save();
            return null;
        }).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            savingConfig = false;
            if (failure != null && active) Notification.error("Agent Preferences Not Saved", message(failure), failure);
            if (configSavePending) persistConfig();
        }));
    }

    private void connect() { connect(""); }

    private void connect(String serverId) {
        pendingOpen = null;
        openOperation++;
        operate(() -> {
            AgentService owner = service();
            AgentProfile selected = owner.directory().snapshot().selectedProfile();
            if (selected == null) throw new IllegalStateException("Select An Agent Profile In Home");
            AgentSession current = owner.session();
            if (current != null && current.snapshot().state() != AgentSession.State.CLOSED) {
                AgentProfile captured = current.snapshot().profile();
                if (captured.id().equals(selected.id()) && captured.launch().equals(selected.launch()) && captured.integrations().equals(selected.integrations())) {
                    if (current.snapshot().state() == AgentSession.State.READY || current.snapshot().state() == AgentSession.State.CONNECTING) return;
                    owner.reconnect();
                    return;
                }
            }
            open(owner, serverId);
        });
    }

    private void open(AgentService owner) { open(owner, ""); }

    private void open(AgentService owner, String serverId) {
        if (owner.targets().admission() == AgentServerRegistry.Admission.FAILED) owner.targets().retryAdmission();
        AgentProfile profile = Objects.requireNonNull(owner.directory().snapshot().selectedProfile(), "Choose An Agent");
        AgentSession previous = owner.session();
        AgentAccess.Identity identity = owner.access().identity();
        AgentConsent.Principal principal = owner.access() instanceof AgentConsent consent ? consent.principal() : null;
        PendingOpen request = new PendingOpen(++openOperation, owner, previous, previous == null ? -1 : previous.snapshot().generation(),
                profile, identity, principal, serverId);
        pendingOpen = request;
        resumeOpen();
    }

    private void resumeOpen() {
        PendingOpen request = pendingOpen;
        if (request == null) return;
        AgentService owner = services.get();
        try {
            if (!active || request.operation() != openOperation || owner != request.service()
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
            AgentService.History history = owner.historyState();
            if (history.state() == AgentService.HistoryState.LOADING) return;
            if (history.state() == AgentService.HistoryState.FAILED) throw new IllegalStateException(history.detail());
            if (owner.session() != request.previous() || request.previous() != null
                    && request.previous().snapshot().generation() != request.sessionGeneration()) { pendingOpen = null; return; }
            AgentServerRegistry.Admission admission = owner.targets().admission();
            if (admission == AgentServerRegistry.Admission.LOADING) return;
            if (admission == AgentServerRegistry.Admission.FAILED) {
                String detail = owner.targets().admissionFailure();
                throw new IllegalStateException(detail.isBlank() ? "Server Access Could Not Be Loaded. Connect To Retry" : detail + ". Connect To Retry");
            }
            pendingOpen = null;
            AuthorityFence fence = owner.access().fence();
            long epoch = fence.epoch();
            AgentAccess.Identity admitted = owner.access().identity();
            AuthorityFence.Stamp origin = fence.capture(epoch, admitted.deadlineNanos());
            openAdmitted(owner, request.serverId(), origin);
        } catch (RuntimeException failure) {
            pendingOpen = null;
            status.setDescription(message(failure));
            Notification.error("Agent Connection Failed", message(failure), failure);
        }
    }

    private void openAdmitted(AgentService owner, String serverId, AuthorityFence.Stamp origin) {
        AgentServerRegistry.Snapshot snapshot = owner.targets().snapshot();
        Set<String> selected = snapshot.servers().stream().map(AgentServerRegistry.Server::id)
                .filter(id -> !(owner.access() instanceof AgentConsent consent) || consent.owns(id))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (selected.size() > 128) {
            if (!selected.contains(serverId)) throw new IllegalStateException("Open A Server Before Starting This Conversation");
            selected = Set.of(serverId);
        }
        Map<String, AgentToggles> targetPacks = selected.stream().collect(Collectors.toUnmodifiableMap(id -> id, id -> AgentToggles.ready()));
        if (owner.targets().admission() != AgentServerRegistry.Admission.READY || !snapshot.revision().equals(owner.targets().snapshot().revision())) throw new IllegalStateException("Server Access Changed. Try Connecting Again");
        origin.requireCurrent();
        owner.openSelected("remotely-agent-" + UUID.randomUUID(), readToggles("product"), AgentToggles.ready(), selected, targetPacks, serverId);
    }

    private void disconnect() {
        pendingOpen = null;
        openOperation++;
        operate(() -> {
            AgentSession owner = requireSession();
            owner.disconnected(owner.snapshot().generation(), "Disconnected By You");
        });
    }

    private void observeSession(AgentSession owner) {
        if (observedSession == owner) return;
        if (observedSession != null) observedSession.removeListener(sessionListener);
        observedSession = owner;
        if (owner != null && active && owner.snapshot().state() != AgentSession.State.CLOSED) owner.addListener(sessionListener);
    }

    private AgentService service() {
        AgentService owner = services.get();
        if (owner == null) throw new IllegalStateException("Agent Host Is Unavailable");
        return owner;
    }

    private AgentSession requireSession() {
        AgentSession current = service().session();
        if (current == null || current != session) throw new IllegalStateException("Agent Session Changed");
        return current;
    }

    private void operate(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            packStamp = null;
            grantStamp = null;
            Notification.error("Agent Action Failed", message(failure), failure);
        }
        nextRefresh = 0;
    }

    private AgentToggles readToggles(String scope) {
        String raw = config.get("remotely.agent.packs.v1." + scope, "{}");
        try {
            if (raw.length() > 32768) return AgentToggles.disabled();
            return AgentToggles.read(JsonParser.parseString(raw).getAsJsonObject());
        } catch (RuntimeException invalid) {
            return AgentToggles.disabled();
        }
    }

    private void saveToggles(String scope, AgentToggles values) {
        config.set("remotely.agent.packs.v1." + scope, values.json().toString());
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
        private final AnimatedButton cancel;
        private final AnimatedButton dismiss;
        private AgentTaskView value;
        private AgentForm popup;
        private DetailRequest details;

        private TaskRow(String id) {
            AgentSession owner = session;
            cancel = action("Cancel", () -> operate(() -> {
                if (requireSession() != owner) throw new IllegalStateException("Agent Session Changed");
                owner.cancel(id).whenComplete((accepted, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (!active || session != owner) return;
                    if (failure != null || !Boolean.TRUE.equals(accepted)) Notification.error("Task Not Cancelled", failure == null
                            ? "The Owner Did Not Accept Cancellation" : message(failure), failure);
                    nextRefresh = 0;
                }));
            }));
            dismiss = action("Dismiss", () -> operate(() -> {
                if (requireSession() != owner) throw new IllegalStateException("Agent Session Changed");
                owner.releaseTask(id);
            }));
            widget = new MountableButtonWidget.Builder(id).onClick(this::details).build();
            widget.entranceAnimationEnabled = false;
            widget.setEmbeddedBody(List.of(new RowWidget.Builder().padding(4).addWidget(cancel, dismiss).size(280, 18).build()), true);
        }

        private void update(AgentTaskView task) {
            value = task;
            widget.setName(task.capabilityId());
            widget.setMessage(task.capabilityId());
            widget.setHiddenText(outcome(task) + (task.state() == AgentTask.State.RUNNING ? " · " + Math.round(task.progress() * 100) + "%" : ""));
            widget.setDescription(task.targetId() + " · " + AgentRedaction.text(task.message()));
            widget.setHint("Task: " + task.id() + "\nMutation: " + task.mutationId() + "\nRecovery: " + (task.result() == null ? "" : task.result().recoveryId())
                    + "\nA Task Outcome Does Not Establish Final Server Health Or State");
            cancel.setActive(task.state() == AgentTask.State.RUNNING && task.cancellable());
            dismiss.setActive(task.state() != AgentTask.State.RUNNING);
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
            AgentTask task = request.owner().task(request.id());
            if (task == null || !request.context().equals(request.owner().context())) return null;
            return AgentTaskView.of(task);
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
        private final AgentSession session;
        private final ToggleWidget toggle;
        private final MountableButtonWidget widget;
        private boolean updating = true;

        private GrantRow(AgentConsent owner, AgentConsent.Principal principal, AgentSession session, String targetId, AgentConsent.Grant grant) {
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
            }).size(36, 18).entranceAnimation(false).build();
            widget = new MountableButtonWidget.Builder(String.join(", ", grant.actions()))
                    .description(grant.global() ? "Application Permission · " + grant.id() : "Target: " + targetName(targetId))
                    .addWidget(toggle).build();
            widget.setEnableHoverColors(false);
            widget.setCursorHoverReactive(false);
            widget.entranceAnimationEnabled = false;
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

    private static TextInputWidget input(String placeholder, int limit) {
        return new TextInputWidget.Builder().placeholder(placeholder).maxLength(limit).size(250, 18).entranceAnimation(false).build();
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

    private static AnimatedButton action(String label, Runnable action) {
        return new AnimatedButton.Builder().label(label).onClick(action).size(100, 18).entranceAnimation(false).build();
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

    private static PopupRow field(String id, String label, TextInputWidget input) {
        return new PopupRow.Builder(label, input).id(id).build();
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

    private record View(AgentService service, AgentSession session, AgentSession.Snapshot snapshot, AgentSession.Settings controls,
                        EffectiveCapabilityCatalog catalog, AgentServerRegistry.Snapshot servers, List<AgentApproval> approvals,
                        List<AgentCapability> active, List<AgentTaskView> tasks, AgentAvailability host, ConsentView consent, String selection, List<AgentUpdate> history, List<RetainedTask> recoveries) {}

    private record ConsentView(AgentConsent owner, AgentConsent.Principal principal, List<AgentConsent.Grant> choices,
                               Set<String> global, String target, Set<String> local) {}

    private record DetailRequest(String id, AgentSession owner, AgentContext context, long generation, String target) {}
}
