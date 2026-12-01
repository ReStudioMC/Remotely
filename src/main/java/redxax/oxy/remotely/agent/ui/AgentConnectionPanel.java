package redxax.oxy.remotely.agent.ui;

import restudio.rebase.agent.AgentLaunchSettings;
import com.google.gson.GsonBuilder;
import restudio.rebase.agent.AgentClient;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentRedaction;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentTargets;
import restudio.rebase.agent.catalog.AgentDirectory;
import restudio.rebase.agent.transport.AgentControls;
import restudio.rebase.agent.transport.AgentTransport.Login;
import restudio.rebase.agent.transport.AgentControls.Choice;
import restudio.rebase.agent.transport.AgentControls.Config;
import restudio.rebase.agent.transport.AgentControls.Permission;
import restudio.rebase.agent.transport.AgentControls.Selector;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.ui.widgets.editor.TextAreaWidget;
import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffPlugin;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

final class AgentConnectionPanel {
    private final Supplier<AgentClient> services;
    private final Runnable refresh;
    private final Consumer<String> compose;
    private final AgentForm loginPanel = new AgentForm.Builder("Agent Login").build();
    private ReScreen screen;
    private AgentForm authReview;
    private Login login;
    private AgentThread loginOwner;
    private AgentContext loginContext;
    private long loginGeneration;
    private TerminalWidget terminal;
    private final AgentForm connection = new AgentForm.Builder("Agent Authentication And Session").build();
    private final AgentForm permissions = new AgentForm.Builder("Agent Permission Requests").build();
    private final AgentForm integrations = new AgentForm.Builder("Connected Integrations").build();
    private final AgentModelPicker modelPicker;
    private List<AgentControls.Command> commands = List.of();
    private AgentThread session;
    private long generation = -1;
    private long revision = -1;
    private volatile boolean active;
    private AgentContext contextStamp;
    private String unavailableDetail = "";
    private AgentControls.View unavailableControls;
    private String attention = "";
    private String attentionTab = "Connection";
    private final Map<String, MessageRow> messages = new LinkedHashMap<>();
    private final Map<String, ActionRow> actions = new LinkedHashMap<>();
    private final Map<String, SelectionRow> selections = new LinkedHashMap<>();
    private final Map<String, PermissionRow> requests = new LinkedHashMap<>();
    private final Map<String, AgentDirectory.Preference> restored = new LinkedHashMap<>();
    private boolean syncingAccess;
    private final DropDownWidget<AgentProfile.Access> accessMode = new DropDownWidget.Builder<>(List.of(AgentProfile.Access.FULL_ACCESS, AgentProfile.Access.ASK))
            .displayFunction(value -> value == AgentProfile.Access.FULL_ACCESS ? "Full Access" : "Ask").selectedItem(AgentProfile.Access.FULL_ACCESS)
            .onSelectionChanged(value -> { if (!syncingAccess && value != null) changeAccess(value); }).size(120, 18).entranceAnimation(false).build();
    private final PopupRow accessRow = new PopupRow.Builder("Agent Access", accessMode).id("access-mode").build();
    private boolean syncingSendMode;
    private boolean savingSendMode;
    private final DropDownWidget<AgentThread.SendMode> sendMode = new DropDownWidget.Builder<>(List.of(AgentThread.SendMode.STEER, AgentThread.SendMode.QUEUE))
            .displayFunction(mode -> mode == AgentThread.SendMode.STEER ? "Steer" : "Queue").selectedItem(AgentThread.SendMode.STEER)
            .onSelectionChanged(mode -> { if (!syncingSendMode && mode != null) setDefaultSendMode(mode); }).size(110, 18).entranceAnimation(false).build();
    private final MountableButtonWidget sendModeCard = new MountableButtonWidget.Builder("Default Send Mode")
            .description("Enter Uses This Mode. Ctrl+Enter Uses The Other Mode. Shift+Enter Adds A Line").addWidget(sendMode).build();
    private final PopupRow sendModeRow = row("send-mode", sendModeCard);
    private final PopupRow instructionsRow;
    private Config fastConfig;
    private String fastOn = "";
    private String fastOff = "";
    private record Binding(AgentThread owner, AgentContext context, long generation, long revision) { }

    private final Consumer<AgentForm> present;

    AgentConnectionPanel(Supplier<AgentClient> services, Runnable refresh, Consumer<String> compose, Consumer<AgentForm> present, Runnable instructions, AgentModelPicker modelPicker) {
        this.present = present;
        this.services = services;
        this.refresh = refresh;
        this.compose = compose;
        this.modelPicker = modelPicker;
        instructionsRow = row("instructions", action("Instructions", instructions));
        loginPanel.setRows(List.of());
        sendModeCard.entranceAnimationEnabled = false;
        sendModeCard.setEnableHoverColors(false);
        sendModeCard.setCursorHoverReactive(false);
        sendMode.setOverlayOnly(true);
    }

    Map<String, List<AgentForm>> sections() {
        return Map.of("Approvals", List.of(permissions), "Connection", List.of(connection, loginPanel), "Integrations", List.of(integrations));
    }

    List<PopupRow> approvalRows() {
        if (!current(session, contextStamp, generation) || session.controls().revision() != revision) return List.of();
        return requests.values().stream().flatMap(request -> request.rows.stream()).toList();
    }

    AgentThread.SendMode defaultSendMode() {
        AgentDirectory directory = directory();
        try { return directory == null ? AgentThread.SendMode.STEER : directory.sendMode(); }
        catch (IllegalStateException unavailable) { return AgentThread.SendMode.STEER; }
    }

    void setDefaultSendMode(AgentThread.SendMode mode) {
        AgentDirectory directory = directory();
        if (directory == null || savingSendMode) return;
        savingSendMode = true;
        sendMode.setActive(false);
        try { directory.rememberSendMode(mode).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            savingSendMode = false;
            syncSendMode();
            if (failure != null && active) Notification.error("Send Mode Not Saved", "Retry To Keep Your Send Mode", failure);
            if (active) refresh.run();
        })); } catch (RuntimeException failure) {
            savingSendMode = false;
            syncSendMode();
            if (active) Notification.error("Send Mode Not Saved", "Retry To Keep Your Send Mode", failure);
        }
    }

    private void changeAccess(AgentProfile.Access value) {
        AgentClient service = services.get();
        if (service == null) return;
        try { AgentSettingsController.applyAccess(service, value, failure -> ScreenManager.getInstance().execute(() ->
                Notification.error("Agent Access Not Saved", "Reload The Profile And Retry", failure))); }
        catch (RuntimeException failure) { Notification.error("Agent Access Not Saved", "Choose A Saved Profile And Retry", failure); }
    }

    private void syncSendMode() {
        syncingSendMode = true;
        try {
            AgentThread.SendMode value = defaultSendMode();
            if (sendMode.getSelectedItem() != value) sendMode.setSelectedItem(value);
            sendMode.setActive(directory() != null && !savingSendMode);
        } finally { syncingSendMode = false; }
    }

    enum FastMode { UNAVAILABLE, OFF, ON }

    FastMode fastMode() {
        if (fastConfig == null || !fastConfig.available() || !current(session, contextStamp, generation) || session.controls().revision() != revision) return FastMode.UNAVAILABLE;
        boolean enabled = fastConfig.type().equals("boolean") ? fastConfig.currentBoolean() : fastOn.equals(fastConfig.currentValue());
        return enabled ? FastMode.ON : FastMode.OFF;
    }

    void toggleFastMode() {
        FastMode mode = fastMode();
        if (mode == FastMode.UNAVAILABLE) return;
        Config config = fastConfig;
        Binding binding = new Binding(session, contextStamp, generation, revision);
        if (config.type().equals("boolean")) {
            boolean value = !config.currentBoolean();
            run(session, contextStamp, generation, revision, () -> remember(binding,
                    preference(binding.owner().controls(), "config:" + config.id(), config.category(), config.type(), config.name(), config.options(), Boolean.toString(value)),
                    binding.owner().setBooleanConfig(binding.revision(), config.id(), value)));
        } else {
            String value = mode == FastMode.ON ? fastOff : fastOn;
            run(session, contextStamp, generation, revision, () -> remember(binding,
                    preference(binding.owner().controls(), "config:" + config.id(), config.category(), config.type(), config.name(), config.options(), value),
                    binding.owner().setConfig(binding.revision(), config.id(), value)));
        }
    }

    private void bindFastMode(AgentControls.View controls) {
        fastConfig = null;
        fastOn = "";
        fastOff = "";
        for (Config config : controls.configs()) {
            if (!saved(config) || !config.available()) continue;
            String key = words(config.id() + config.name() + config.category());
            if (config.type().equals("boolean") && (key.contains("fastmode") || words(config.id()).equals("fast") || words(config.name()).equals("fast"))) {
                fastConfig = config;
                return;
            }
            if (!config.type().equals("select") || !(key.contains("fast") || key.contains("speed") || key.contains("servicetier"))) continue;
            List<Choice> enabled = config.options().stream().filter(choice -> fastChoice(choice.id()) || fastChoice(choice.name())).toList();
            List<Choice> disabled = config.options().stream().filter(choice -> normalChoice(choice.id()) || normalChoice(choice.name())).toList();
            if (enabled.size() == 1 && disabled.size() == 1) {
                fastConfig = config;
                fastOn = enabled.getFirst().id();
                fastOff = disabled.getFirst().id();
                return;
            }
        }
    }

    private static String words(String value) { return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""); }
    private static boolean fastChoice(String value) { return List.of("fast", "fastmode").contains(words(value)); }
    private static boolean normalChoice(String value) { return List.of("normal", "standard", "default").contains(words(value)); }

    String attention() { return attention; }
    String attentionTab() { return attentionTab; }
    List<AgentControls.Command> commands() {
        return current(session, contextStamp, generation) && session.controls().revision() == revision ? commands : List.of();
    }

    void activate(ReScreen screen) { this.screen = screen; active = true; revision = -1; tick(); }
    void close() {
        active = false;
        requests.values().forEach(PermissionRow::retire);
        requests.clear();
        closeAuthReview();
        detachLogin();
        screen = null;
        session = null;
        commands = List.of();
        fastConfig = null;
        revision = -1;
    }

    void tick() {
        if (!active) return;
        syncSendMode();
        AgentClient service = services.get();
        AgentThread owner = service == null ? null : service.session();
        syncingAccess = true;
        try {
            AgentProfile profile = owner != null ? owner.snapshot().profile() : service == null ? null : service.directory().snapshot().selectedProfile();
            AgentProfile.Access access = profile == null ? AgentProfile.Access.FULL_ACCESS : profile.access();
            if (accessMode.getSelectedItem() != access) accessMode.setSelectedItem(access);
            accessMode.setActive(profile != null);
            accessMode.setHint("Full Access Runs Allowed Actions Automatically. Features Set To Ask Still Require Approval");
        } finally { syncingAccess = false; }
        AgentControls.View controls = owner == null ? AgentControls.View.unavailable("Connect A Saved Agent Profile") : owner.controls();
        AgentContext captured = null;
        AgentTargets.Availability availability = owner == null ? null : owner.availability();
        String failure = availability == null || availability.available() ? "" : availability.detail();
        if (!failure.isEmpty()) {
            if (unavailableControls == null || !failure.equals(unavailableDetail)) unavailableControls = AgentControls.View.unavailable(failure);
            controls = unavailableControls;
        }
        if (owner != null && failure.isEmpty()) {
            try { captured = owner.observedContext(); }
            catch (RuntimeException unavailable) { controls = AgentControls.View.unavailable("Agent Access Requires A Current Sign-In And Context"); }
        }
        AgentThread.Snapshot snapshot = owner == null ? null : owner.snapshot();
        long nextGeneration = snapshot == null ? 0 : snapshot.generation();
        updateLogin(owner, captured, nextGeneration);
        if (owner == session && generation == nextGeneration && revision == controls.revision() && Objects.equals(captured, contextStamp) && failure.equals(unavailableDetail)
                && (captured == null || captured.authority().current())) return;
        if (owner != session) modelPicker.dismiss();
        closeAuthReview();
        session = owner;
        generation = nextGeneration;
        revision = controls.revision();
        contextStamp = captured;
        unavailableDetail = failure;
        attentionTab = controls.permissions().isEmpty() ? "Connection" : "Approvals";
        attention = owner == null ? "" : !controls.permissions().isEmpty() ? owner.snapshot().id() + ":" + nextGeneration + ":" + controls.permissions().stream().map(Permission::id).sorted().toList()
                : controls.authentication() == AgentControls.Authentication.REQUIRED ? owner.snapshot().id() + ":" + nextGeneration + ":auth" : "";
        Binding binding = new Binding(owner, captured, nextGeneration, controls.revision());
        AgentControls.View advertised = controls;
        bindFastMode(controls);
        List<PopupRow> rows = new ArrayList<>();
        rows.add(sendModeRow);
        rows.add(accessRow);
        rows.add(instructionsRow);
        String status = !failure.isEmpty() ? failure : controls.connected() ? "Connected" : controls.authentication() == AgentControls.Authentication.IN_PROGRESS ? "Signing In"
                : controls.authentication() == AgentControls.Authentication.REQUIRED ? "Sign In To Continue" : snapshot == null ? "Choose An Agent" : switch (snapshot.state()) {
                    case NEW -> "Not Connected";
                    case CONNECTING -> "Connecting";
                    case DISCONNECTED, CLOSED -> "Disconnected";
                    case FAILED -> "Connection Failed";
                    case READY -> "Access Unavailable";
                };
        String identity = controls.identity().title().isBlank() ? "Connection" : controls.identity().title();
        String hint = controls.detail();
        if (snapshot != null && snapshot.state() == AgentThread.State.FAILED) {
            identity = "Connection Failed";
            hint = AgentRedaction.text(snapshot.detail());
            status = hint.isBlank() ? "Try Connecting Again" : hint;
        }
        rows.add(message("identity", identity, status));
        messages.get("identity").widget.setHint(hint);
        boolean signingIn = !controls.connected() && controls.authentication() == AgentControls.Authentication.REQUIRED;
        if (!signingIn) actions.entrySet().stream().filter(entry -> entry.getKey().startsWith("auth:")).forEach(entry -> entry.getValue().button.setActive(false));
        for (AgentControls.AuthMethod method : signingIn ? controls.authMethods() : List.<AgentControls.AuthMethod>of()) {
            ActionRow item = actions.computeIfAbsent("auth:" + method.id(), ActionRow::new);
            item.bind(method.name(), method.description(), "Sign In", binding,
                    () -> reviewAuthentication(binding.owner(), binding.context(), binding.generation(), binding.revision(), method),
                    owner != null && captured != null && method.available());
            item.button.setHint(method.description().isBlank() ? "Sign In Through The Agent" : method.description());
            rows.add(item.row);
        }
        if (signingIn && controls.authMethods().isEmpty()) rows.add(message("auth-empty", "Sign In", "The Agent Has Not Offered A Sign-In Method"));
        boolean preparing = owner != null && owner.snapshot().state() == AgentThread.State.CONNECTING;
        Selector models = controls.models();
        Config reasoning = controls.configs().stream().filter(config -> !config.type().equals("boolean") && reasoning(config)).findFirst().orElse(null);
        AgentModelPicker.Options thinking = reasoning == null ? null : new AgentModelPicker.Options(reasoning.options(),
                reasoning.currentValue(), (reasoning.available() || preparing && saved(reasoning)) && captured != null);
        modelPicker.bind(new AgentModelPicker.Options(models.options(), models.current(), (models.available() || preparing) && captured != null),
                value -> run(binding.owner(), binding.context(), binding.generation(), binding.revision(),
                        () -> choose(binding, preference(advertised, "model", "model", "select", "Model", models.options(), value.id()),
                                () -> binding.owner().setModel(binding.revision(), value.id()))),
                thinking, reasoning == null ? null : value -> run(binding.owner(), binding.context(), binding.generation(), binding.revision(),
                        () -> choose(binding, saved(reasoning) ? preference(advertised, "config:" + reasoning.id(), reasoning.category(), reasoning.type(), reasoning.name(), reasoning.options(), value.id()) : null,
                                () -> binding.owner().setConfig(binding.revision(), reasoning.id(), value.id()))).thenRun(this::tick));
        Selector modes = controls.modes();
        Config modeConfig = controls.configs().stream().filter(config -> same(config, "mode", modes))
                .max(Comparator.comparing(Config::available)).orElse(null);
        boolean configuredMode = modeConfig != null && (modeConfig.available() || !modes.available());
        if (!configuredMode && !modes.options().isEmpty()) rows.add(selection("mode", "Mode", modes, binding, false));
        for (Config config : controls.configs()) {
            if (config == reasoning || same(config, "model", models) || same(config, "mode", modes) && (!configuredMode || config != modeConfig)) continue;
            SelectionRow item = selections.computeIfAbsent("config:" + config.id(), SelectionRow::new);
            String detail = config == fastConfig && config.description().isBlank() ? "Uses More Of Your Provider Allowance" : config.description();
            item.bind(config.name(), detail, config.options(), config.currentValue(), config.currentBoolean(),
                    config.type().equals("boolean"), (config.available() || preparing && saved(config)) && captured != null, binding,
                    value -> choose(binding, saved(config) ? preference(advertised, "config:" + config.id(), config.category(), config.type(), config.name(), config.options(), value.id()) : null,
                            () -> binding.owner().setConfig(binding.revision(), config.id(), value.id())),
                    value -> choose(binding, saved(config) ? preference(advertised, "config:" + config.id(), config.category(), config.type(), config.name(), config.options(), Boolean.toString(value)) : null,
                            () -> binding.owner().setBooleanConfig(binding.revision(), config.id(), value)));
            rows.add(item.row());
        }
        commands = List.copyOf(controls.commands());
        connection.setRows(rows);
        List<PopupRow> decisions = new ArrayList<>();
        for (Permission permission : controls.permissions()) {
            PermissionRow item = requests.computeIfAbsent(permission.id(), PermissionRow::new);
            item.bind(permission, binding, controls.connected());
            decisions.addAll(item.rows);
        }
        List<Permission> pendingPermissions = controls.permissions();
        requests.entrySet().removeIf(entry -> {
            if (pendingPermissions.stream().anyMatch(value -> value.id().equals(entry.getKey()))) return false;
            entry.getValue().retire();
            return true;
        });
        if (decisions.isEmpty()) decisions.add(message("permission-empty", "No Pending Approvals", "Requests Appear Here When The Agent Needs Your Decision"));
        permissions.setRows(decisions);
        renderIntegrations(owner, controls);
        refresh.run();
    }

    private static boolean saved(Config config) {
        return (config.type().equals("boolean") || config.type().equals("select"))
                && AgentLaunchSettings.safeMetadata(config.id(), config.name(), config.category()) && safeOptions(config.options());
    }

    private static boolean safeOptions(List<Choice> options) {
        return options.size() <= 256 && options.stream().allMatch(option -> AgentLaunchSettings.safeMetadata(option.id(), option.name(), option.group()));
    }

    private static AgentDirectory.Preference preference(AgentControls.View controls, String id, String category, String type, String name, List<Choice> options, String value) {
        try {
            if ((!type.equals("boolean") && !type.equals("select")) || !AgentLaunchSettings.safeMetadata(controls.identity().name(), controls.identity().version(), id, category, name)
                    || !safeOptions(options) || type.equals("boolean") && !value.equals("true") && !value.equals("false")
                    || type.equals("select") && options.stream().noneMatch(option -> option.id().equals(value))) return null;
            String schema = new GsonBuilder().create().toJson(List.of(controls.identity().name(), controls.identity().version(), id, category, type, name,
                    options.stream().map(option -> List.of(option.id(), option.name(), option.group())).toList()));
            return new AgentDirectory.Preference(id, schema, value);
        } catch (RuntimeException unavailable) { return null; }
    }

    private Async<Void> choose(Binding binding, AgentDirectory.Preference preference, Supplier<Async<Void>> operation) {
        if (binding.owner().snapshot().state() != AgentThread.State.CONNECTING) return remember(binding, preference, operation.get());
        if (preference == null) return Async.failed(new IllegalStateException("This Agent Choice Requires A Connected Agent"));
        AgentDirectory directory = directory();
        if (directory == null) return Async.failed(new IllegalStateException("Saved Agent Choices Are Unavailable"));
        AgentProfile profile = binding.owner().snapshot().profile();
        return binding.owner().rememberChoice(() -> directory.remember(profile, preference));
    }

    private Async<Void> remember(Binding binding, AgentDirectory.Preference preference, Async<Void> operation) {
        if (preference == null) return operation;
        restored.put(preference.id(), preference);
        return operation.thenApply(ignored -> {
            ScreenManager.getInstance().execute(() -> {
                if (!current(binding.owner(), binding.context(), binding.generation()) || !preference.equals(restored.get(preference.id()))) return;
                AgentDirectory directory = directory();
                if (directory == null) return;
                directory.remember(binding.owner().snapshot().profile(), preference).whenComplete((saved, failure) -> {
                    if (failure != null) ScreenManager.getInstance().execute(() -> {
                        if (current(binding.owner(), binding.context(), binding.generation())) Notification.error("Agent Choice Not Saved", "Your Choice Applies Now. Retry To Keep It After Restart", failure);
                    });
                });
            });
            return null;
        });
    }

    private AgentDirectory directory() {
        try {
            AgentClient service = services.get();
            return service == null ? null : service.directory();
        } catch (IllegalStateException unavailable) { return null; }
    }

    private void reviewAuthentication(AgentThread owner, AgentContext captured, long expected, long controlsRevision, AgentControls.AuthMethod method) {
        if (!current(owner, captured, expected) || owner.controls().revision() != controlsRevision) return;
        if (!method.type().equals("terminal")) {
            run(owner, captured, expected, controlsRevision, () -> owner.authenticate(controlsRevision, method.id()));
            return;
        }
        closeAuthReview();
        List<String> argv = new ArrayList<>(owner.snapshot().profile().launch().argv());
        argv.addAll(method.arguments());
        Map<String, String> environment = new LinkedHashMap<>(owner.snapshot().profile().launch().environment());
        environment.putAll(method.environment());
        String detail = String.join("\n", List.of("Agent: " + owner.controls().identity().title(), "Profile: " + owner.snapshot().profile().title(),
                "ACP Executable: " + owner.snapshot().profile().launch().executable(), "Working Directory: " + owner.snapshot().profile().launch().directory(),
                "Authentication Method: " + method.id(), "Exact Login Argv: " + AgentLaunchSettings.argumentsJson(argv),
                "Exact Literal Login Environment: " + new GsonBuilder().setPrettyPrinting().create().toJson(environment),
                "This Starts The Agent's Advertised Login Command With Your Computer Account. Terminal Input And Output Stay In This Transient Login View."));
        TextAreaWidget review = new TextAreaWidget(0, 0, 500, 280);
        review.entranceAnimationEnabled = false;
        review.setAnimateLayout(false);
        review.setReadOnly(true);
        review.setWordWrap(true);
        review.setText(detail);
        authReview = new AgentForm.Builder("Review Agent Login")
                .addRow("review", "", review).addTitleAction("Start Reviewed Login", () -> {
                    closeAuthReview();
                    run(owner, captured, expected, controlsRevision, () -> owner.authenticate(controlsRevision, method.id()));
                }, AgentForm.Role.PRIMARY).onClose(this::closeAuthReview).build();
        present.accept(authReview);
    }

    private void closeAuthReview() {
        AgentForm previous = authReview;
        authReview = null;
        if (previous != null) previous.setVisible(false);
    }

    private void updateLogin(AgentThread owner, AgentContext captured, long expected) {
        Login next = owner == null || captured == null || !captured.authority().current() ? null : owner.login();
        if (next == login && (next == null || owner == loginOwner && expected == loginGeneration && Objects.equals(captured, loginContext)
                && current(owner, captured, expected))) return;
        detachLogin();
        login = next;
        loginOwner = owner;
        loginContext = captured;
        loginGeneration = expected;
        if (next == null) {
            loginPanel.setRows(List.of());
            refresh.run();
            return;
        }
        terminal = AgentLoginTerminal.create(next, () -> current(owner, captured, expected) && owner.login() == next);
        terminal.entranceAnimationEnabled = false;
        terminal.setAnimateLayout(false);
        loginPanel.setRows(List.of(row("policy", card("Interactive Agent Login", "Type Directly In This Terminal. Input And Output Are Not Added To Conversation History")),
                row("terminal", terminal), row("cancel", action("Cancel Login", () -> {
                    if (current(owner, captured, expected) && owner.login() == next) next.close();
                }))));
        refresh.run();
    }

    private void detachLogin() {
        if (terminal != null) terminal.shutdown();
        terminal = null;
        login = null;
        loginOwner = null;
        loginContext = null;
    }

    private PopupRow message(String id, String title, String detail) {
        MessageRow item = messages.computeIfAbsent(id, MessageRow::new);
        item.widget.setName(title);
        item.widget.setMessage(title);
        item.widget.setDescription(detail);
        return item.row;
    }

    private static final class MessageRow {
        private final MountableButtonWidget widget = card("", "");
        private final PopupRow row;
        private MessageRow(String id) { row = row(id, widget); }
    }

    private final class ActionRow {
        private Binding binding;
        private Runnable action;
        private final AnimatedButton button = action("", () -> {
            Binding captured = binding;
            Runnable operation = action;
            if (captured != null && operation != null && current(captured.owner(), captured.context(), captured.generation())
                    && captured.owner().controls().revision() == captured.revision()) operation.run();
        });
        private final PopupRow row;
        private ActionRow(String id) { row = row(id, button); }
        private void bind(String title, String detail, String label, Binding next, Runnable operation, boolean enabled) {
            binding = next;
            action = operation;
            row.setLabel(title.equals(label) ? "" : title);
            button.setText(label);
            button.setWidth(TextRenderer.cachedWidth(label) + 10);
            button.setHint(detail);
            button.setActive(enabled);
        }
    }

    private PopupRow selection(String id, String title, Selector value, Binding binding, boolean model) {
        SelectionRow item = selections.computeIfAbsent(id, SelectionRow::new);
        item.bind(title, value.detail(), value.options(), value.current(), false, false, (value.available() || binding.owner() != null && binding.owner().snapshot().state() == AgentThread.State.CONNECTING) && binding.context() != null, binding,
                selected -> choose(binding, preference(binding.owner().controls(), id, id, "select", title, value.options(), selected.id()),
                        () -> model ? binding.owner().setModel(binding.revision(), selected.id()) : binding.owner().setMode(binding.revision(), selected.id())), ignored -> Async.completed(null));
        return item.row();
    }

    private static boolean reasoning(Config config) {
        String key = (config.id() + " " + config.category() + " " + config.name()).toLowerCase(Locale.ROOT);
        return key.contains("reasoning") || key.contains("thinking") || key.contains("effort");
    }

    private static boolean same(Config config, String category, Selector selector) {
        return config.category().equals(category) && config.options().equals(selector.options()) && config.currentValue().equals(selector.current());
    }

    private final class SelectionRow {
        private Binding binding;
        private boolean syncing;
        private List<Choice> options = List.of();
        private String selected = "";
        private Function<Choice, Async<Void>> choose;
        private Function<Boolean, Async<Void>> change;
        private final DropDownWidget<Choice> dropdown = new DropDownWidget.Builder<Choice>(List.of()).displayFunction(Choice::name).emptyText("Not Advertised").itemHeight(18)
                .onSelectionChanged(value -> {
                    Binding captured = binding;
                    if (syncing || captured == null || value == null || value.id().equals(selected) || !options.contains(value)) return;
                    run(captured.owner(), captured.context(), captured.generation(), captured.revision(), () -> choose.apply(value));
                }).size(140, 18).build();
        private final ToggleWidget toggle = new ToggleWidget.Builder().onChange(value -> {
            Binding captured = binding;
            if (!syncing && captured != null) run(captured.owner(), captured.context(), captured.generation(), captured.revision(), () -> change.apply(value));
        }).size(36, 18).build();
        private final PopupRow row;
        private final PopupRow booleanRow;
        private boolean bool;
        private SelectionRow(String id) {
            dropdown.entranceAnimationEnabled = false;
            toggle.entranceAnimationEnabled = false;
            dropdown.setAnimateLayout(false);
            toggle.setAnimateLayout(false);
            row = AgentConnectionPanel.row(id, dropdown);
            booleanRow = AgentConnectionPanel.row(id + ":boolean", toggle);
        }
        private PopupRow row() { return bool ? booleanRow : row; }
        private void bind(String title, String detail, List<Choice> values, String current, boolean checked, boolean bool, boolean available,
                          Binding next, Function<Choice, Async<Void>> choose, Function<Boolean, Async<Void>> change) {
            binding = next;
            this.choose = choose;
            this.change = change;
            this.bool = bool;
            syncing = true;
            try {
                Choice selection = values.stream().filter(value -> value.id().equals(current)).findFirst().orElse(null);
                if (!options.equals(values)) { options = values; dropdown.setItems(values, selection); }
                else if (selection != null && !selection.equals(dropdown.getSelectedItem())) dropdown.setSelectedItem(selection);
                else if (selection == null && dropdown.getSelectedItem() != null) dropdown.clearSelection();
                selected = current;
                toggle.setValue(checked);
                toggle.setVisible(bool);
                toggle.setActive(bool && available);
                dropdown.setVisible(!bool);
                dropdown.setActive(!bool && available && !values.isEmpty());
                dropdown.setHint(detail);
                toggle.setHint(detail);
                row.setLabel(title);
                booleanRow.setLabel(title);
            } finally { syncing = false; }
        }
    }

    private final class PermissionRow {
        private Permission permission;
        private Binding binding;
        private AgentContent.Review review;
        private boolean expanded;
        private final MountableButtonWidget heading = card("", "");
        private final TextAreaWidget exact = new TextAreaWidget(0, 0, 300, 180);
        private final CodeEditorWidget preview = new CodeEditorWidget(0, 0, 300, 180);
        private final Map<Integer, DiffPlugin.LineType> diffLines = new LinkedHashMap<>();
        private final PopupRow changes;
        private final PopupRow header;
        private final PopupRow payload;
        private final AnimatedButton details = action("Review Action", () -> {
            expanded = !expanded;
            revision = -1;
        });
        private final PopupRow disclosure;
        private final AnimatedButton cancel = action("Cancel", () -> answer(null, true));
        private final PopupRow cancellation;
        private final Map<String, AnimatedButton> buttons = new LinkedHashMap<>();
        private final Map<String, PopupRow> options = new LinkedHashMap<>();
        private List<PopupRow> rows = List.of();
        private PermissionRow(String id) {
            exact.entranceAnimationEnabled = false;
            exact.setAnimateLayout(false);
            exact.setReadOnly(true);
            exact.setWordWrap(true);
            preview.setReadOnly(true);
            preview.setMonospace(true);
            preview.setWordWrap(false);
            preview.setAnimateLayout(false);
            preview.registerPlugin(new DiffPlugin(diffLines));
            changes = row("diff:" + id, preview);
            header = row("request:" + id, heading);
            payload = row("exact:" + id, exact);
            disclosure = row("details:" + id, details);
            cancellation = row("cancel:" + id, cancel);
        }
        private void bind(Permission next, Binding bound, boolean connected) {
            if (permission == null || !Objects.equals(permission.toolCall(), next.toolCall())) {
                expanded = false;
                review = AgentContent.review(next.toolCall());
                exact.setText(review.text());
                AgentContent.Diff diff = AgentContent.diff(next.toolCall());
                diffLines.clear();
                if (diff != null) diffLines.putAll(diff.lines());
                preview.setText(diff == null ? "" : diff.text());
            }
            permission = next;
            binding = bound;
            heading.setName(next.title());
            heading.setMessage(next.title());
            heading.setDescription(next.agent().title() + " · " + next.detail() + " · " + next.reason());
            details.setText(expanded ? "Hide Details" : "Review Action");
            details.setWidth(TextRenderer.cachedWidth(details.getMessage()) + 10);
            List<PopupRow> nextRows = new ArrayList<>(List.of(header, disclosure));
            if (expanded) {
                if (!diffLines.isEmpty()) nextRows.add(changes);
                nextRows.add(payload);
            }
            for (AgentControls.Option option : next.options()) {
                AnimatedButton button = buttons.computeIfAbsent(option.id(), ignored -> action(option.name(), () -> answer(option.id(), false)));
                button.setText(option.name());
                button.setWidth(TextRenderer.cachedWidth(option.name()) + 10);
                boolean reject = option.kind().startsWith("reject");
                boolean complete = next.complete() && review.complete();
                button.setActive(bound.context() != null && connected && !option.kind().endsWith("_always") && (complete && expanded || reject));
                button.setHint(!next.complete() ? next.reason() : !review.complete() ? "The Complete Action Cannot Be Displayed" : !expanded && !reject ? "Review The Action Before Approving" : option.kind());
                nextRows.add(options.computeIfAbsent(option.id(), ignored -> row("option:" + next.id() + ":" + option.id(), button)));
            }
            buttons.keySet().retainAll(next.options().stream().map(AgentControls.Option::id).toList());
            options.keySet().retainAll(buttons.keySet());
            nextRows.add(cancellation);
            cancel.setActive(bound.context() != null && connected);
            rows = List.copyOf(nextRows);
        }
        private void answer(String id, boolean cancelled) {
            Binding captured = binding;
            Permission requested = permission;
            if (captured == null || requested == null) return;
            if (!cancelled) {
                AgentControls.Option option = requested.options().stream().filter(value -> value.id().equals(id)).findFirst().orElse(null);
                if (option == null || option.kind().endsWith("_always") || !option.kind().startsWith("reject") && (!expanded || !requested.complete() || !review.complete())) return;
            }
            run(captured.owner(), captured.context(), captured.generation(), captured.revision(), () -> captured.owner().answerPermission(captured.revision(), requested.id(), id));
        }
        private void retire() { binding = null; permission = null; review = null; exact.setText(""); preview.setText(""); diffLines.clear(); buttons.values().forEach(button -> button.setActive(false)); }
    }

    private void renderIntegrations(AgentThread owner, AgentControls.View controls) {
        List<PopupRow> rows = new ArrayList<>();
        rows.add(message("integrations-builtin", "ReStudio Tools", "Tools Use Your Existing Session Permissions"));
        if (owner != null) {
            rows.add(message("integrations-profile", owner.snapshot().profile().title(), "Profile Changes Apply To A New Conversation"));
            owner.snapshot().profile().integrations().forEach(integration -> rows.add(message("integration:" + integration.id(), integration.title(),
                    integration.transport() + " · " + integration.endpoint() + " · " + (!integration.enabled() ? "Disabled" : !controls.connected() ? "Disconnected" : "Connected Through The Agent"))));
        }
        if (owner == null || owner.snapshot().profile().integrations().isEmpty()) rows.add(message("integrations-none", "No External Integrations", "Add Integrations In Agent Settings"));
        integrations.setRows(rows);
    }

    private boolean current(AgentThread owner, AgentContext captured, long expected) {
        try {
            AgentClient service = services.get();
            return active && owner != null && service != null && service.session() == owner && owner.snapshot().generation() == expected
                    && captured != null && captured.authority().current() && captured.equals(owner.observedContext());
        } catch (RuntimeException unavailable) { return false; }
    }

    private Async<Void> run(AgentThread owner, AgentContext captured, long expected, long controlsRevision, Supplier<Async<Void>> operation) {
        if (!current(owner, captured, expected) || owner.controls().revision() != controlsRevision) {
            new Notification("Agent Context Changed", "Review The Current Connection And Retry", Notification.Type.ERROR);
            revision = -1;
            return Async.failed(new IllegalStateException("Agent Context Changed"));
        }
        try {
            Async<Void> result = Async.pending();
            operation.get().whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                if (!active || session != owner || owner.snapshot().generation() != expected) {
                    result.fail(new Async.Cancellation());
                    return;
                }
                revision = -1;
                if (failure == null) result.complete(null);
                else {
                    Notification.error("Agent Control Failed", "The Agent Did Not Accept This Request. Refresh Its Current Controls", failure);
                    result.fail(failure);
                }
            }));
            return result;
        } catch (RuntimeException failure) {
            Notification.error("Agent Control Failed", "The Agent Control Is No Longer Available", failure);
            revision = -1;
            return Async.failed(failure);
        }
    }

    private static MountableButtonWidget card(String title, String detail) {
        MountableButtonWidget widget = new MountableButtonWidget.Builder(title).description(detail).build();
        widget.setEnableHoverColors(false);
        widget.setCursorHoverReactive(false);
        widget.entranceAnimationEnabled = false;
        widget.setAnimateLayout(false);
        return widget;
    }
    private static PopupRow row(String id, AnimatedWidget... widgets) { return new PopupRow.Builder("", widgets).id(id).build(); }
    private static AnimatedButton action(String title, Runnable run) {
        AnimatedButton button = new AnimatedButton.Builder().label(title).onClick(run).size(TextRenderer.cachedWidth(title) + 10, 18).build();
        button.entranceAnimationEnabled = false;
        button.setAnimateLayout(false);
        return button;
    }
}
