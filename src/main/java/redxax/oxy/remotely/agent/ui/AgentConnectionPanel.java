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
import restudio.rescreen.ui.rescreen.PanelContent;
import restudio.rescreen.ui.rescreen.PanelSection;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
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
            .displayFunction(value -> value == AgentProfile.Access.FULL_ACCESS ? "Automatic" : "Ask").selectedItem(AgentProfile.Access.FULL_ACCESS)
            .onSelectionChanged(value -> { if (!syncingAccess && value != null) changeAccess(value); }).entranceAnimation(false).build();
    private final PanelSection access = new PanelSection("Permissions", true);
    private final PanelSection chat = new PanelSection("Conversation", true);
    private final PopupRow accessRow = row("permissions", access);
    private final PopupRow chatRow = row("conversation", chat);
    private final PanelContent.Entry tools = field("Regen Tools", "Server Actions", accessMode);
    private boolean syncingSendMode;
    private boolean savingSendMode;
    private final DropDownWidget<AgentThread.SendMode> sendMode = new DropDownWidget.Builder<>(List.of(AgentThread.SendMode.STEER, AgentThread.SendMode.QUEUE))
            .displayFunction(mode -> mode == AgentThread.SendMode.STEER ? "Steer" : "Queue").selectedItem(AgentThread.SendMode.STEER)
            .onSelectionChanged(mode -> { if (!syncingSendMode && mode != null) setDefaultSendMode(mode); }).entranceAnimation(false).build();
    private final PanelContent.Entry enter = field("Enter Key", "Ctrl+Enter Reverses It", sendMode);
    private final PanelContent.Entry instructionsEntry;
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
        instructionsEntry = field("Instructions", "Saved With This Agent", AgentPane.icon("edit.png", "Edit Instructions", instructions));
        loginPanel.setRows(List.of());
        accessMode.setHint("Automatic Runs Enabled Tools. Tools Set To Ask Still Require Approval");
        sendMode.setHint("Enter Uses This Mode. Ctrl+Enter Uses The Other Mode. Shift+Enter Adds A Line");
    }

    private static PanelContent.Entry field(String name, String detail, AnimatedWidget control) {
        return new PanelContent.Entry(AgentPane.field(name, detail, control));
    }

    Map<String, List<AgentForm>> sections() {
        return Map.of("Approvals", List.of(permissions), "Connection", List.of(connection, loginPanel));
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
            instructionsEntry.widget().setActive(profile != null);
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
        if (!failure.isBlank()) rows.add(message("availability", "Agent Unavailable", failure));
        boolean signingIn = !controls.connected() && controls.authentication() == AgentControls.Authentication.REQUIRED;
        if (!signingIn) actions.entrySet().stream().filter(entry -> entry.getKey().startsWith("auth:")).forEach(entry -> entry.getValue().button.setActive(false));
        for (AgentControls.AuthMethod method : signingIn ? controls.authMethods() : List.<AgentControls.AuthMethod>of()) {
            ActionRow item = actions.computeIfAbsent("auth:" + method.id(), ActionRow::new);
            item.bind(method.name(), method.description(), binding,
                    () -> reviewAuthentication(binding.owner(), binding.context(), binding.generation(), binding.revision(), method),
                    owner != null && captured != null && method.available());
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
                        () -> choose(binding, preference(advertised, "model", "model", "select", "Model", List.of(value), value.id()),
                                () -> binding.owner().setModel(binding.revision(), value.id()))),
                thinking, reasoning == null ? null : value -> run(binding.owner(), binding.context(), binding.generation(), binding.revision(),
                        () -> choose(binding, saved(reasoning) ? preference(advertised, "config:" + reasoning.id(), reasoning.category(), reasoning.type(), reasoning.name(), reasoning.options(), value.id()) : null,
                                () -> binding.owner().setConfig(binding.revision(), reasoning.id(), value.id()))).thenRun(this::tick));
        Selector modes = controls.modes();
        Config modeConfig = controls.configs().stream().filter(config -> same(config, "mode", modes))
                .max(Comparator.comparing(Config::available)).orElse(null);
        boolean configuredMode = modeConfig != null && (modeConfig.available() || !modes.available());
        List<PanelContent.Entry> permissionFields = new ArrayList<>();
        List<PanelContent.Entry> conversation = new ArrayList<>();
        permissionFields.add(tools);
        conversation.add(enter);
        conversation.add(instructionsEntry);
        String agent = controls.identity().title().isBlank() ? "Agent" : controls.identity().title();
        if (!configuredMode && !modes.options().isEmpty()) permissionFields.add(mode(agent, modes, binding));
        for (Config config : controls.configs()) {
            if (config == reasoning || same(config, "model", models) || same(config, "mode", modes) && (!configuredMode || config != modeConfig)) continue;
            SelectionRow item = selections.computeIfAbsent("config:" + config.id(), ignored -> new SelectionRow());
            boolean mode = config.category().equals("mode");
            String detail = mode ? "Files And Commands" : config == fastConfig ? "Uses More Credits"
                    : config.category().equals("collaboration_mode") ? "How The Agent Works" : config.description();
            String label = mode ? agent + " Mode" : config == fastConfig ? "Fast Mode"
                    : config.category().equals("collaboration_mode") ? "Collaboration" : config.name();
            item.bind(label, detail, config.options(), config.currentValue(), config.currentBoolean(),
                    config.type().equals("boolean"), (config.available() || preparing && saved(config)) && captured != null, binding,
                    value -> choose(binding, saved(config) ? preference(advertised, "config:" + config.id(), config.category(), config.type(), config.name(), config.options(), value.id()) : null,
                            () -> binding.owner().setConfig(binding.revision(), config.id(), value.id())),
                    value -> choose(binding, saved(config) ? preference(advertised, "config:" + config.id(), config.category(), config.type(), config.name(), config.options(), Boolean.toString(value)) : null,
                            () -> binding.owner().setBooleanConfig(binding.revision(), config.id(), value)));
            (mode ? permissionFields : conversation).add(item.entry());
        }
        access.setEntries(permissionFields);
        chat.setEntries(conversation);
        rows.add(accessRow);
        rows.add(chatRow);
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
            String schema = AgentLaunchSettings.preferenceSchema(controls.identity(), id, category, type, name, options, value);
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
        IconButton cancel = AgentPane.icon("close.png", "Cancel Login", () -> {
            if (current(owner, captured, expected) && owner.login() == next) next.close();
        });
        loginPanel.setRows(List.of(row("policy", AgentPane.field("Interactive Agent Login",
                "Type Directly In This Terminal. Input And Output Are Not Added To Conversation History", cancel)), row("terminal", terminal)));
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
        private final IconButton button = AgentPane.icon("start.png", "Sign In", () -> {
            Binding captured = binding;
            Runnable operation = action;
            if (captured != null && operation != null && current(captured.owner(), captured.context(), captured.generation())
                    && captured.owner().controls().revision() == captured.revision()) operation.run();
        });
        private final MountableButtonWidget method = AgentPane.field("", "", button);
        private final PopupRow row;
        private ActionRow(String id) { row = row(id, method); }
        private void bind(String title, String detail, Binding next, Runnable operation, boolean enabled) {
            binding = next;
            action = operation;
            method.setName(title);
            method.setMessage(title);
            method.setDescription(detail);
            button.setHint("Sign In With " + title + (detail.isBlank() ? "" : "\n" + detail));
            button.setActive(enabled);
        }
    }

    private PanelContent.Entry mode(String agent, Selector value, Binding binding) {
        SelectionRow item = selections.computeIfAbsent("mode", ignored -> new SelectionRow());
        item.bind(agent + " Mode", "Session Preset", value.options(), value.current(), false, false,
                (value.available() || binding.owner() != null && binding.owner().snapshot().state() == AgentThread.State.CONNECTING) && binding.context() != null, binding,
                selected -> choose(binding, preference(binding.owner().controls(), "mode", "mode", "select", "Mode", value.options(), selected.id()),
                        () -> binding.owner().setMode(binding.revision(), selected.id())), ignored -> Async.completed(null));
        return item.entry();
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
                }).build();
        private final ToggleWidget toggle = new ToggleWidget.Builder().onChange(value -> {
            Binding captured = binding;
            if (!syncing && captured != null) run(captured.owner(), captured.context(), captured.generation(), captured.revision(), () -> change.apply(value));
        }).build();
        private final PanelContent.Entry dropdownEntry = field("", "", dropdown);
        private final PanelContent.Entry toggleEntry = field("", "", toggle);
        private boolean bool;
        private PanelContent.Entry entry() { return bool ? toggleEntry : dropdownEntry; }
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
                dropdown.setHint(selection == null || selection.description().isBlank() ? detail : selection.description());
                toggle.setHint(detail);
                MountableButtonWidget field = (MountableButtonWidget) entry().widget();
                field.setName(title);
                field.setMessage(title);
                field.setDescription(detail);
            } finally { syncing = false; }
        }
    }

    private final class PermissionRow {
        private Permission permission;
        private Binding binding;
        private AgentContent.Review review;
        private AgentForm form;
        private boolean submitting;
        private final MountableButtonWidget heading = card("", "");
        private final IconButton details = AgentPane.icon("info.png", "Review Action", this::open);
        private final IconButton cancel = AgentPane.icon("close.png", "Cancel Permission Request", () -> answer(null));
        private final List<PopupRow> rows;

        private PermissionRow(String id) {
            heading.addMountedWidget(details);
            heading.addMountedWidget(cancel);
            rows = List.of(row("request:" + id, heading));
        }

        private void bind(Permission next, Binding bound, boolean connected) {
            if (!next.equals(permission)) {
                if (form != null) form.hide();
                review = null;
            }
            permission = next;
            binding = bound;
            heading.setName(next.title());
            heading.setMessage(next.title());
            heading.setDescription(submitting ? "Sending Decision…" : next.reason().isBlank() ? next.agent().title() : next.reason());
            heading.setHint(next.detail());
            details.setActive(!submitting && connected && bound.context() != null);
            cancel.setActive(details.isActive());
        }

        private void open() {
            if (permission == null || submitting) return;
            if (review == null) review = AgentContent.review(permission.toolCall());
            TextAreaWidget exact = new TextAreaWidget(0, 0, 280, 100);
            exact.setReadOnly(true);
            exact.setWordWrap(true);
            exact.setText(permission.detail() + (permission.reason().isBlank() ? "" : "\n\n" + permission.reason()) + "\n\n" + review.text());
            AgentForm.Builder builder = new AgentForm.Builder(permission.title()).addRow("exact", exact);
            AgentContent.Diff diff = AgentContent.diff(permission.toolCall());
            if (diff != null) {
                CodeEditorWidget preview = new CodeEditorWidget(0, 0, 280, 100);
                preview.setReadOnly(true);
                preview.setMonospace(true);
                preview.setWordWrap(false);
                preview.registerPlugin(new DiffPlugin(diff.lines()));
                preview.setText(diff.text());
                builder.addRow("diff", preview);
            }
            for (AgentControls.Option option : permission.options()) {
                if (option.kind().endsWith("_always")) continue;
                AnimatedButton button = action(option.name(), () -> answer(option.id()));
                boolean allowed = option.kind().startsWith("reject") || permission.complete() && review.complete();
                button.setActive(allowed);
                if (!allowed) button.setHint(permission.reason().isBlank() ? "The Complete Action Cannot Be Displayed" : permission.reason());
                builder.addRow("option:" + option.id(), button);
            }
            builder.addTitleAction("Cancel", () -> answer(null), AgentForm.Role.SECONDARY);
            form = builder.onClose(() -> form = null).build();
            present.accept(form);
        }

        private void answer(String id) {
            Binding captured = binding;
            Permission requested = permission;
            if (captured == null || requested == null || submitting) return;
            if (id != null) {
                AgentControls.Option option = requested.options().stream().filter(value -> value.id().equals(id)).findFirst().orElse(null);
                if (option == null || form == null || option.kind().endsWith("_always")
                        || !option.kind().startsWith("reject") && (!requested.complete() || review == null || !review.complete())) return;
            }
            submitting = true;
            if (form != null) form.hide();
            bind(requested, captured, true);
            run(captured.owner(), captured.context(), captured.generation(), captured.revision(),
                    () -> captured.owner().answerPermission(captured.revision(), requested.id(), id)).whenComplete((ignored, failure) -> {
                if (failure != null && permission == requested) {
                    submitting = false;
                    revision = -1;
                }
            });
        }

        private void retire() {
            binding = null;
            permission = null;
            review = null;
            if (form != null) form.hide();
            details.setActive(false);
            cancel.setActive(false);
        }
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
                    if (!(failure instanceof Async.Cancellation)) {
                        String detail = Objects.requireNonNullElse(failure.getMessage(), "The Agent Did Not Accept This Request");
                        Notification.error("Agent Control Failed", AgentRedaction.text(detail), failure);
                    }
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
