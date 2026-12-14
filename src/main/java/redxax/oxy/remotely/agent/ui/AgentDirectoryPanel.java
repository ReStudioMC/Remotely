package redxax.oxy.remotely.agent.ui;

import restudio.rebase.agent.AgentLaunchSettings;
import com.google.gson.GsonBuilder;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentClient;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentToggles;
import restudio.rebase.agent.catalog.AgentDirectory;
import restudio.rebase.agent.catalog.AgentDirectory.Candidate;
import restudio.rebase.agent.catalog.AgentDirectory.CandidateKey;
import restudio.rebase.agent.catalog.AgentDirectory.Distribution;
import restudio.rebase.agent.catalog.AgentDirectory.HostAvailability;
import restudio.rebase.agent.catalog.AgentDirectory.InstallReview;
import restudio.rebase.agent.catalog.AgentDirectory.Operation;
import restudio.rebase.agent.catalog.AgentIntegration;
import restudio.rebase.agent.catalog.AgentLaunch;
import redxax.oxy.remotely.agent.ui.AgentSettingsController.Selection;
import restudio.rebase.ui.widgets.editor.TextAreaWidget;
import restudio.rescreen.platform.Async;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Notification;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.math.BigInteger;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static redxax.oxy.remotely.agent.ui.AgentPane.icon;

final class AgentDirectoryPanel {
    private static final Duration REGISTRY_FRESHNESS = Duration.ofMinutes(5);
    private final Supplier<AgentClient> services;
    private final Consumer<String> selectTab;
    private final Runnable refresh;
    private final AgentForm home = new AgentForm.Builder("Installed Agents").build();
    private final AgentForm profiles = new AgentForm.Builder("Saved Profiles").build();
    private final AgentForm registry = new AgentForm.Builder("Official ACP Registry").build();
    private final AgentForm editor = new AgentForm.Builder("Agent Profile").build();
    private final AgentForm integrations = new AgentForm.Builder("Integrations").build();
    private final TextInputWidget search = new TextInputWidget.Builder().placeholder("Search Registry").maxLength(256)
            .onChange(value -> { }).size(320, 18).entranceAnimation(false).build();
    private final TextInputWidget name = input("Profile Name", 128);
    private final TextInputWidget directory = input("Working Directory Absolute Path", 4096);
    private final TextAreaWidget instructions = new TextAreaWidget.Builder().size(500, 140).maxLength(AgentProfile.MAX_INSTRUCTIONS)
            .placeholder("Agent Instructions").wordWrap(true).showLineNumbers(false).entranceAnimation(false).animateLayout(false).build();
    private String instructionsDraft = "";
    private final IconButton retryProfiles = icon("reload.png", "Reload Profiles", this::reloadProfiles);
    private final MountableButtonWidget pickerStatus = card("", "", retryProfiles);
    private final MountableButtonWidget profileStatus;
    private final IconButton disableByName = icon("hide.png", "Disable Codex Server By Name", this::disableCodexServer);
    private final MountableButtonWidget integrationStatus = card("", "", disableByName,
            icon("add.png", "Add MCP Server", this::addIntegration), icon("save.png", "Save Profile\nIntegration Changes Reconnect Active Chats", () -> save(false)));
    private Screen screen;
    private AgentDirectory directoryOwner;
    private AgentDirectory.Snapshot snapshot;
    private String displayed = "";
    private String query = "";
    private Map<String, String> indexedSources = Map.of();
    private Map<CandidateKey, String> searchIndex = Map.of();
    private AgentProfile editing;
    private AgentDirectory editOwner;
    private String editRevision;
    private long editStamp;
    private long saveSequence;
    private SaveOperation saveOperation;
    private AgentForm popup;
    private Predicate<AgentDirectory.Snapshot> popupCurrent;
    private boolean active;
    private long generation;
    private boolean showingAgents;
    private long nextRegistryCheck;
    private AgentProfile checkedProfile;
    private AgentDirectory.Snapshot checkedSnapshot;
    private Candidate selectedInstallation;
    private String updateHint = "";
    private boolean compact;
    private final Map<String, PopupRow> fixedRows = new LinkedHashMap<>();
    private final Map<String, MountableButtonWidget> messages = new LinkedHashMap<>();
    private final AgentDirectoryIcon.Cache icons = AgentDirectoryIcon.Cache.shared();
    private Async<InstallReview> preparing;
    private final Map<CandidateKey, CandidateRow> candidateRows = new LinkedHashMap<>();
    private final Map<String, CandidateRow> pickerRows = new LinkedHashMap<>();
    private final Map<String, ProfileRow> profileRows = new LinkedHashMap<>();
    private final Map<String, IntegrationRow> integrationRows = new LinkedHashMap<>();
    private List<String> inheritedServers = List.of();
    private Set<String> observedServers = Set.of();
    private String observedSession = "";
    private long observedRevision;
    private long serverRequest;
    private String serverStatus = "";
    private List<PopupRow> choices = List.of();
    private String choiceStamp = "";
    private Map<String, String> indexedChoiceSources;
    private List<Candidate> indexedChoices = List.of();
    private final Map<String, String> pickerSearch = new LinkedHashMap<>();

    private final Consumer<AgentForm> present;
    private final Predicate<AnimatedWidget> shown;
    private final Consumer<AgentProfile> profileSelected;
    private Selection pendingSelection;
    private AnimatedWidget selecting;

    AgentDirectoryPanel(Supplier<AgentClient> services, Consumer<String> selectTab, Runnable refresh, Consumer<AgentForm> present,
                        Predicate<AnimatedWidget> shown, Consumer<AgentProfile> profileSelected) {
        this.present = present;
        this.shown = shown;
        this.profileSelected = profileSelected;
        this.services = services;
        this.selectTab = selectTab;
        this.refresh = refresh;
        search.setOnChange(() -> { if (!compact) renderRegistry(); refresh.run(); });
        name.setOnChange(this::edited);
        directory.setOnChange(this::edited);
        instructions.setLanguage("markdown");
        instructions.onChange = value -> { instructionsDraft = value; edited(); };
        profileStatus = card("Agent Profile", "", icon("terminal.png", "Edit Agent Command", this::advanced),
                icon("link.png", "Edit Integrations", () -> operate(() -> showEditor("Integrations"))),
                icon("save.png", "Save Profile", () -> save(false)), icon("checkmark.png", "Save And Select Profile", () -> save(true)));
        editor.setRows(List.of(row("empty", card("Choose An Agent", "", icon("search.png", "Find Agent", () -> selectTab.accept("Registry")),
                icon("terminal.png", "New Manual Profile", this::manual)))));
    }

    void compact() { compact = true; }

    Map<String, List<AgentForm>> sections() {
        Map<String, List<AgentForm>> result = new LinkedHashMap<>();
        result.put("Home", List.of(home));
        result.put("Navigation", List.of(profiles));
        result.put("Registry", List.of(registry));
        result.put("Profiles", List.of(editor));
        result.put("Integrations", List.of(integrations));
        return result;
    }

    void activate(Screen screen) {
        this.screen = screen;
        active = true;
        generation++;
        displayed = "";
        tick(false, false);
    }

    void close() {
        active = false;
        cancelSetup();
        screen = null;
    }

    private void cancelSetup() {
        cancelSelection();
        generation++;
        serverRequest++;
        if (preparing != null) preparing.cancel();
        preparing = null;
        closePopup();
    }

    void cancelSelection() {
        pendingSelection = null;
        if (selecting != null) {
            selecting = null;
            displayed = "";
            choiceStamp = "";
        }
    }

    private Selection beginSelection(AgentClient owner) {
        pendingSelection = Selection.capture(owner, owner.session());
        return pendingSelection;
    }

    private boolean takeSelection(Selection selection) {
        if (selection == null || selection != pendingSelection) return false;
        cancelSelection();
        return active && selection.current(services.get());
    }

    void tick(boolean visible, boolean showAgents) {
        if (!active) return;
        AgentClient owner = services.get();
        if (owner == null) {
            if (!displayed.equals("unavailable")) {
                cancelSetup();
                directoryOwner = null;
                snapshot = null;
                showingAgents = false;
                home.setRows(List.of(message("home-loading", "Waiting For Agent Service", "")));
                profiles.setRows(List.of(message("profiles-loading", "Waiting For Agent Service", "")));
                registry.setRows(List.of(message("registry-loading", "Waiting For Agent Service", "")));
                displayed = "unavailable";
                refresh.run();
            }
            return;
        }
        if (directoryOwner != owner.directory()) {
            cancelSetup();
            edited();
            directoryOwner = owner.directory();
            displayed = "";
            indexedSources = Map.of();
            indexedChoiceSources = null;
            choiceStamp = "";
            showingAgents = false;
        }
        boolean opening = visible && !showingAgents;
        showingAgents = visible;
        long now = System.nanoTime();
        if (visible && (opening || now >= nextRegistryCheck)) {
            nextRegistryCheck = now + REGISTRY_FRESHNESS.toNanos();
            AgentDirectory.Snapshot current = directoryOwner.snapshot();
            HostAvailability installed = current.providers().get("desktop-installed");
            if (installed != null && installed.available() && !current.sources().containsKey("desktop-installed") && !current.refreshing().contains("desktop-installed")) {
                operate(() -> complete(directoryOwner.discover("desktop-installed"), ""));
            }
            HostAvailability registry = current.providers().get("acp-registry");
            if (registry != null && registry.available() && !current.refreshing().contains("acp-registry") && !directoryOwner.refreshedWithin("acp-registry", REGISTRY_FRESHNESS)) {
                operate(() -> {
                    Async<AgentDirectory.Snapshot> request = directoryOwner.refresh("acp-registry");
                    if (showAgents) complete(request, "");
                });
            }
        }
        AgentDirectory.Snapshot next = directoryOwner.snapshot();
        if (popupCurrent != null && !popupCurrent.test(next)) closePopup();
        snapshot = next;
        if (!next.revision().equals(displayed)) {
            Map<String, String> sourceRevisions = next.sources().entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> entry.getValue().revision()));
            if (!sourceRevisions.equals(indexedSources)) {
                if (!compact) searchIndex = next.candidates().values().stream().collect(Collectors.toUnmodifiableMap(Candidate::key,
                        candidate -> (candidate.title() + " " + candidate.agentId() + " " + candidate.detail() + " "
                                + candidate.facts().values().stream().collect(Collectors.joining(" "))).toLowerCase(Locale.ROOT)));
                indexedSources = sourceRevisions;
                candidateRows.entrySet().removeIf(item -> {
                    if (next.candidates().containsKey(item.getKey())) return false;
                    item.getValue().value = null;
                    item.getValue().use.setActive(false);
                    return true;
                });
            }
            renderProfiles();
            if (!compact) {
                renderHome();
                renderRegistry();
            }
            displayed = next.revision();
        }
    }

    private PopupRow fixed(String id, Supplier<PopupRow> factory) { return fixedRows.computeIfAbsent(id, ignored -> factory.get()); }

    private PopupRow message(String id, String title, String detail) {
        MountableButtonWidget widget = messages.computeIfAbsent(id, ignored -> card(title, detail));
        widget.setName(title);
        widget.setMessage(title);
        widget.setDescription(detail);
        return fixed("message:" + id, () -> row("message:" + id, widget));
    }

    List<PopupRow> choices() {
        if (snapshot == null) return List.of(message("loading", "Waiting For Agent Service", ""));
        String stamp = snapshot.revision() + (preparing == null ? "" : ":preparing");
        if (stamp.equals(choiceStamp)) return choices;
        if (!Objects.equals(indexedChoiceSources, indexedSources)) {
            Map<String, Candidate> agents = new LinkedHashMap<>();
            snapshot.candidates().values().stream().sorted(Comparator.comparing(Candidate::title).thenComparing(value -> value.key().id())).forEach(candidate -> {
                Candidate previous = agents.get(candidate.agentId());
                if (previous == null || preferred(candidate, previous)) agents.put(candidate.agentId(), candidate);
            });
            indexedChoices = agents.values().stream().sorted(Comparator.comparingInt(AgentDirectoryPanel::choicePriority).thenComparing(Candidate::title)).toList();
            indexedChoiceSources = indexedSources;
            pickerSearch.clear();
            for (Candidate value : indexedChoices) pickerSearch.put("choice:" + value.agentId(), (value.title() + " " + value.agentId() + " " + value.detail()).toLowerCase(Locale.ROOT));
        }
        List<PopupRow> rows = new ArrayList<>();
        rows.add(fixed("picker-search", () -> row("picker-search", search)));
        HostAvailability host = snapshot.host().get(Operation.INSTALL);
        String status = snapshot.installing() ? "Installing Agent" : checkingInstalled() ? "Checking Installed Agents" : snapshot.refreshing().isEmpty() ? "" : "Finding Agents";
        String detail = snapshot.installing() ? "Setup Is Running. You Can Keep Working" : host != null && !host.available() ? host.reason()
                : !snapshot.failures().isEmpty() ? String.join(". ", snapshot.failures().values())
                : checkingInstalled() ? "You Can Browse Agents While We Check" : "Loading The ACP Registry";
        if (!status.isEmpty() || !snapshot.failures().isEmpty() || host != null && !host.available()) {
            retryProfiles.setVisible(snapshot.failures().containsKey("profiles"));
            retryProfiles.setActive(!snapshot.loading() && !snapshot.saving());
            pickerStatus.setName(status.isEmpty() ? "Agent Setup" : status);
            pickerStatus.setDescription(detail);
            pickerStatus.setHint(detail);
            rows.add(fixed("picker-status", () -> row("picker-status", pickerStatus)));
        }
        AgentProfile selected = snapshot.selectedProfile();
        List<Candidate> ordered = indexedChoices.stream().sorted(Comparator.comparing((Candidate value) -> selected == null
                || !selectable(value) || !value.agentId().equals(selected.agentId())).thenComparingInt(AgentDirectoryPanel::choicePriority).thenComparing(Candidate::title)).toList();
        for (Candidate candidate : ordered) {
            CandidateRow item = pickerRows.computeIfAbsent(candidate.agentId(), ignored -> new CandidateRow("choice:" + candidate.agentId()));
            item.bind(candidate);
            rows.add(item.row);
        }
        pickerRows.keySet().retainAll(indexedChoices.stream().map(Candidate::agentId).toList());
        if (indexedChoices.isEmpty() && snapshot.refreshing().isEmpty()) rows.add(message("picker-empty", "No Agents Found Yet", "Refresh To Check Installed Agents And The ACP Registry"));
        choices = List.copyOf(rows);
        choiceStamp = stamp;
        return choices;
    }

    boolean matches(PopupRow row) {
        String text = pickerSearch.get(row.id);
        return text == null || search.getText().isBlank() || text.contains(search.getText().strip().toLowerCase(Locale.ROOT));
    }

    private boolean checkingInstalled() {
        return snapshot.refreshing().contains("desktop-installed");
    }

    private static boolean selectable(Candidate candidate) {
        return candidate.status() == AgentDirectory.Status.AVAILABLE && candidate.launch().configured();
    }

    private static boolean preferred(Candidate next, Candidate previous) {
        int priority = Integer.compare(choicePriority(next), choicePriority(previous));
        if (priority != 0) return priority < 0;
        if (!intact(next)) return false;
        if (!intact(previous)) return true;
        return newer(previous.facts().getOrDefault("Version", ""), next.facts().getOrDefault("Version", ""));
    }

    private static int choicePriority(Candidate candidate) {
        if (selectable(candidate)) return 0;
        return candidate.distributions().isEmpty() ? 2 : 1;
    }

    void refreshSources() {
        operate(() -> {
            requireDirectory();
            for (String id : List.of("desktop-installed", "acp-registry")) {
                HostAvailability provider = snapshot.providers().get(id);
                if (provider != null && provider.available() && !snapshot.refreshing().contains(id)) complete(directoryOwner.refresh(id), "");
            }
        });
    }

    private void renderHome() {
        List<PopupRow> rows = new ArrayList<>();
        PopupRow actions = fixed("home-actions", () -> row("home-actions", icon("reload.png", "Refresh Installed Agents", this::firstRefresh),
                icon("person.png", "Reload Profiles", this::reloadProfiles), icon("search.png", "Find Agent", () -> selectTab.accept("Registry")),
                icon("terminal.png", "New Manual Profile", this::manual)));
        HostAvailability provider = snapshot.providers().get("desktop-installed");
        AnimatedWidget discover = (AnimatedWidget) actions.getWidgets().getFirst();
        discover.setActive(provider != null && provider.available() && !snapshot.refreshing().contains("desktop-installed"));
        discover.setHint(provider == null ? "Installed Discovery Is Unavailable" : provider.available() ? "Refresh Installed Agents" : provider.reason());
        rows.add(actions);
        if (provider != null && !provider.available()) rows.add(message("discovery-unavailable", "Local Discovery Unavailable", provider.reason()));
        snapshot.failures().forEach((id, detail) -> rows.add(message("failure:" + id, sourceName(id), detail)));
        List<Candidate> installed = snapshot.candidates().values().stream().filter(value -> !value.key().providerId().equals("acp-registry"))
                .sorted(Comparator.comparing(Candidate::title).thenComparing(value -> value.key().id())).toList();
        for (Candidate candidate : installed) rows.add(candidateRow(candidate));
        if (installed.isEmpty()) rows.add(message("installed-empty", "No Installed Agents Found", "Find An Agent In The ACP Registry"));
        home.setRows(rows);
        refresh.run();
    }

    private void firstRefresh() {
        operate(() -> {
            requireDirectory();
            complete(directoryOwner.refresh("desktop-installed"), "Agents Refreshed");
        });
    }

    private void reloadProfiles() {
        operate(() -> {
            requireDirectory();
            complete(directoryOwner.reloadProfiles(), "Profiles Reloaded");
        });
    }

    private static String sourceName(String id) {
        return switch (id) {
            case "acp-registry" -> "ACP Registry";
            case "desktop-installed" -> "Installed Agents";
            default -> id;
        };
    }

    private PopupRow candidateRow(Candidate candidate) {
        CandidateRow item = candidateRows.computeIfAbsent(candidate.key(), ignored -> new CandidateRow("candidate:" + candidate.key().providerId() + ":" + candidate.key().id()));
        item.bind(candidate);
        return item.row;
    }

    private final class CandidateRow {
        private Candidate value;
        private final IconButton use = icon("checkmark.png", "Select Agent", this::choose);
        private final IconButton info = icon("info.png", "Agent Details", this::inspect);
        private final IconButton update = icon("update.png", "Update Agent", this::update);
        private final AgentDirectoryIcon widget = new AgentDirectoryIcon(icons, this::choose);
        private final PopupRow row;
        private CandidateRow(String id) {
            use.selectable = true;
            widget.addMountedWidget(use);
            widget.addMountedWidget(update);
            widget.addMountedWidget(info);
            widget.setSize(320, 30);
            widget.entranceAnimationEnabled = false;
            widget.setAnimateLayout(false);
            row = row(id, widget);
        }
        private void bind(Candidate candidate) {
            value = candidate;
            widget.setName(candidate.title());
            widget.setMessage(candidate.title());
            Candidate installed = installed(candidate);
            boolean ready = installed != null;
            boolean checking = !ready && !candidate.distributions().isEmpty() && checkingInstalled();
            Candidate registry = registry(candidate);
            String icon = registry == null ? candidate.facts().getOrDefault("Icon URL", "") : registry.facts().getOrDefault("Icon URL", "");
            String iconStamp = registry == null ? "" : snapshot.sources().get(registry.key().providerId()).revision();
            widget.bindIcon(icon, iconStamp);
            boolean selected = ready && matchesLaunch(installed, snapshot.selectedProfile());
            Candidate upgrade = AgentDirectoryPanel.this.update(candidate);
            String version = ready ? installed.facts().getOrDefault("Version", "") : "";
            String status = selecting == widget ? "Selecting Agent" : checking ? "Checking Local Installation" : upgrade != null ? "Update Available" : selected ? "Selected"
                    : ready ? "Installed" : candidate.distributions().isEmpty() ? "Setup Unavailable" : "Available To Install";
            widget.setDescription(version.isBlank() ? status : status + " · " + version);
            use.setIcon(ready ? "checkmark.png" : "download.png");
            use.setVisible(!checking && (ready || !candidate.distributions().isEmpty()));
            use.setSelected(selected);
            HostAvailability host = snapshot.host().get(ready ? Operation.CONNECT : Operation.INSTALL);
            use.setActive(!checking && !snapshot.saving() && !snapshot.installing() && preparing == null && host != null && host.available() && (ready || !candidate.distributions().isEmpty()));
            use.setHint(host == null ? "Unavailable On This Host" : !host.available() ? host.reason() : ready ? "Start A Conversation With This Agent" : "Install This Agent");
            update.setVisible(upgrade != null);
            update.setActive(canUpdate());
            if (upgrade != null) update.setHint(updateLabel(upgrade));
        }
        private void choose() {
            Candidate captured = value;
            if (captured == null || snapshot == null || !shown.test(widget)) return;
            if (!use.isVisible() || !use.isActive()) {
                if (!use.isVisible() && captured.distributions().isEmpty()) details(captured);
                return;
            }
            Candidate installed = installed(captured);
            if (installed != null) edit(installed, widget);
            else if (!captured.distributions().isEmpty()) {
                if (!checkingInstalled()) prepare(captured, captured.distributions().getFirst());
            }
            else details(captured);
        }
        private void inspect() { if (value != null && shown.test(widget)) details(value); }
        private void update() {
            if (value == null || snapshot == null || !shown.test(widget)) return;
            startUpdate(installed(value));
        }
    }

    private final class ProfileRow {
        private AgentProfile value;
        private final IconButton select = icon("checkmark.png", "Select Profile", this::choose);
        private final MountableButtonWidget widget = card("", "", select, icon("edit.png", "Edit Profile", () -> edit(value)),
                icon("delete.png", "Remove Profile", () -> remove(value)));
        private final PopupRow row;
        private ProfileRow(String id) {
            select.selectable = true;
            row = row("profile:" + id, widget);
        }
        private void bind(AgentProfile profile) {
            value = profile;
            widget.setName(profile.title());
            widget.setMessage(profile.title());
            boolean selected = profile.id().equals(snapshot.saved().selectedProfileId());
            widget.setDescription(selecting == widget ? "Selecting Agent" : selected ? "Selected · " + profile.agentId() : profile.agentId());
            select.setSelected(selected);
            select.setHint(selected && compact ? "Start A Conversation With This Profile" : "Select Profile");
            select.setActive(!snapshot.saving());
        }
        private void choose() {
            if (!shown.test(widget)) return;
            operate(() -> { requireProfile(value); select(value, widget, false); });
        }
    }

    private void select(AgentProfile profile, AnimatedWidget source, boolean create) {
        if (snapshot.saving()) return;
        if (profile.equals(snapshot.selectedProfile()) && compact) { profileSelected.accept(profile); return; }
        AgentClient owner = requireService();
        AgentDirectory directory = directoryOwner;
        Selection selection = beginSelection(owner);
        Async<AgentDirectory.Snapshot> operation = create ? directory.saveAndSelect(profile, snapshot.saved().revision())
                : owner.selectProfile(profile.id(), snapshot.saved().revision());
        selecting = source;
        operation.whenComplete((committed, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!takeSelection(selection) || directoryOwner != directory || !shown.test(source)) return;
            if (failure != null) { notice("Agent Not Selected", error(failure), failure); return; }
            AgentDirectory.Snapshot current = directory.snapshot();
            AgentProfile selected = current.selectedProfile();
            if (!current.saved().revision().equals(committed.saved().revision()) || !profile.sameConnection(selected)) return;
            notice("Agent Selected", selected.title(), null);
            if (compact) profileSelected.accept(selected);
        }));
    }

    private void renderProfiles() {
        List<PopupRow> rows = new ArrayList<>();
        for (AgentProfile profile : snapshot.saved().profiles()) {
            ProfileRow item = profileRows.computeIfAbsent(profile.id(), ProfileRow::new);
            item.bind(profile);
            rows.add(item.row);
        }
        profileRows.keySet().retainAll(snapshot.profiles().keySet());
        if (rows.isEmpty()) rows.add(message("profiles-empty", "No Saved Agents", "Select An Installed Agent First"));
        profiles.setRows(rows);
        refresh.run();
    }

    private void renderRegistry() {
        if (snapshot == null) return;
        query = search.getText().trim().toLowerCase(Locale.ROOT);
        List<PopupRow> rows = new ArrayList<>();
        rows.add(fixed("registry-search", () -> {
            IconButton reload = icon("reload.png", "Refresh Agents", this::refreshSources);
            RowWidget controls = new RowWidget.Builder().padding(4).addWidget(search, reload).size(280, 18).entranceAnimation(false).build();
            controls.setFixedWidth(reload, () -> 18);
            return row("registry-search", controls);
        }));
        HostAvailability provider = snapshot.providers().get("acp-registry");
        if (provider == null || !provider.available()) rows.add(message("registry-unavailable", "Registry Unavailable", provider == null ? "No Registry Provider Is Configured" : provider.reason()));
        List<Candidate> matches = snapshot.candidates().values().stream().filter(value -> value.key().providerId().equals("acp-registry"))
                .filter(value -> query.isBlank() || searchIndex.getOrDefault(value.key(), "").contains(query))
                .sorted(Comparator.comparing(Candidate::title).thenComparing(value -> value.key().id())).limit(100).toList();
        matches.forEach(value -> rows.add(candidateRow(value)));
        if (matches.isEmpty()) rows.add(message("registry-empty", "No Matching Agents", "Try Another Search"));
        registry.setRows(rows);
        refresh.run();
    }

    private void details(Candidate candidate) {
        operate(() -> {
            requireCandidate(candidate);
            closePopup();
            List<String> lines = new ArrayList<>(List.of("Agent: " + candidate.title(), "Identity: " + candidate.agentId(), "Source: " + candidate.key().providerId(),
                    "Source Revision: " + snapshot.sources().get(candidate.key().providerId()).revision(), "Readiness: " + title(candidate.status().name()), candidate.detail()));
            candidate.facts().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> lines.add(entry.getKey() + ": " + entry.getValue()));
            for (Distribution distribution : candidate.distributions()) lines.add("Setup: " + distribution.executable() + " " + AgentLaunch.argumentsJson(distribution.arguments())
                    + "\nEnvironment: " + new GsonBuilder().setPrettyPrinting().create().toJson(distribution.environment()));
            TextAreaWidget facts = textArea(230, String.join("\n", lines));
            AgentForm.Builder builder = new AgentForm.Builder(candidate.title()).addRow("facts", "", facts);
            if (candidate.launch().configured()) builder.addRow("select", icon("checkmark.png", compact ? "Select Agent" : "Create Profile", () -> edit(candidate, facts)));
            for (Distribution distribution : candidate.distributions()) {
                Runnable install = () -> prepare(candidate, distribution);
                String label = title(distribution.kind().name());
                builder.addRow("distribution:" + distribution.id(), new MountableButtonWidget.Builder(label)
                        .description(distribution.platform()).addWidget(icon("download.png", "Install " + label, install))
                        .onClick(install).entranceAnimation(false).build());
            }
            if (candidate.distributions().isEmpty() && !candidate.launch().configured()) builder.addRow("unavailable", "", card("Setup Unavailable", "See The Requirements Above Or Install This Agent From Its Website"));
            candidatePopup(candidate, builder.build());
        });
    }

    private void prepare(Candidate candidate, Distribution distribution) { prepare(candidate, distribution, null); }

    private void prepare(Candidate candidate, Distribution distribution, Candidate installed) {
        operate(() -> {
            requireCandidate(candidate);
            requireInstallation(installed);
            if (installed(candidate) == null && checkingInstalled()) {
                notice("Checking Installed Agents", "Wait For Local Agent Discovery To Finish", null);
                return;
            }
            if (preparing != null || snapshot.installing()) return;
            AgentDirectory owner = directoryOwner;
            long expected = generation;
            Async<InstallReview> operation = owner.prepareInstall(candidate.key(), distribution.id());
            preparing = operation;
            displayed = "";
            operation.whenComplete((review, failure) -> ScreenManager.getInstance().execute(() -> {
                if (preparing != operation) return;
                preparing = null;
                displayed = "";
                if (!active || expected != generation || directoryOwner != owner) return;
                if (failure != null) { notice("Agent Setup Unavailable", error(failure), failure); return; }
                operate(() -> {
                    requireCandidate(candidate);
                    requireInstallation(installed);
                    if (installed(candidate) == null && checkingInstalled()) {
                        notice("Checking Installed Agents", "Wait For Local Agent Discovery To Finish", null);
                        return;
                    }
                    closePopup();
                    if (known(review)) install(review, candidate.title(), installed);
                    else confirmInstall(candidate, review, installed);
                });
            }));
        });
    }

    private static boolean known(InstallReview review) {
        Distribution distribution = review.distribution();
        if (!distribution.equals(review.sourceDistribution())) return false;
        if (distribution.kind() == AgentDirectory.DistributionKind.ARCHIVE) return !distribution.sha256().isBlank()
                && Set.of("codex-acp", "claude-acp", "gemini", "opencode", "github-copilot-cli", "goose", "mistral-vibe", "qwen-code", "cursor").contains(review.candidate().id());
        if (distribution.kind() != AgentDirectory.DistributionKind.NPX) return false;
        return Set.of("@agentclientprotocol/codex-acp", "@agentclientprotocol/claude-agent-acp", "@zed-industries/codex-acp",
                "@zed-industries/claude-agent-acp", "@google/gemini-cli", "opencode-ai", "@github/copilot", "@qwen-code/qwen-code")
                .stream().anyMatch(name -> distribution.executable().startsWith(name + "@"));
    }

    private void confirmInstall(Candidate candidate, InstallReview review, Candidate installed) {
        if (screen == null) return;
        IconButton warning = new IconButton.Builder().label("Unreviewed Agent Setup").imagePath("report.png").size(260, 20).build();
        warning.setActive(false);
        String detail = review.distribution().kind() == AgentDirectory.DistributionKind.ARCHIVE && review.distribution().sha256().isBlank()
                ? "No Published Download Hash. This Download Will Be Recorded And Checked Locally"
                : "This Agent Setup Has Not Been Checked For Compatibility";
        warning.setHint(detail + ". Runs Third-Party Code With Your Computer Account. " + review.distribution().executable());
        ContextMenuWidget.Builder builder = new ContextMenuWidget.Builder(screen)
                .addIconItem("Unreviewed Agent Setup", warning, warning.getHint())
                .addItem("Runs Third-Party Code On Your Computer", () -> { }, detail)
                .addHeaderButton("info.png", () -> details(candidate), "Info")
                .addConfirmHeaderButton("download.png", () -> operate(() -> {
                    requireCandidate(candidate);
                    requireInstallation(installed);
                    install(review.approveUnreviewed(), candidate.title(), installed);
                }), "Install " + candidate.title(), ThemeManager.getAccent("danger"));
        if (screen instanceof ReScreen target) target.showContextMenu(screen.mouseX, screen.mouseY, builder);
        else {
            ContextMenuWidget menu = builder.build();
            screen.widgets.add(menu);
            menu.show(screen.mouseX, screen.mouseY);
        }
    }

    private Candidate installed(Candidate candidate) {
        if (!candidate.key().providerId().equals("acp-registry")) return selectable(candidate) ? candidate : null;
        return snapshot.candidates().values().stream().filter(value -> intact(value) && value.agentId().equals(candidate.agentId())
                        && candidate.key().providerId().equals(value.facts().get("Install Source")) && candidate.key().id().equals(value.facts().get("Install Entry")))
                .reduce((previous, next) -> preferred(next, previous) ? next : previous).orElse(null);
    }

    private static boolean intact(Candidate candidate) {
        return candidate.status() == AgentDirectory.Status.AVAILABLE && candidate.launch().configured()
                && !candidate.facts().getOrDefault("Installation", "").isBlank() && !candidate.facts().getOrDefault("Command Stamp", "").isBlank()
                && !candidate.facts().getOrDefault("Payload Hash", "").isBlank() && !candidate.facts().getOrDefault("Receipt Stamp", "").isBlank();
    }

    private void requireInstallation(Candidate captured) {
        if (captured == null) return;
        requireDirectory();
        if (!intact(captured) || !captured.equals(snapshot.candidates().get(captured.key()))) throw new IllegalStateException("Installed Agent Changed. Refresh Before Updating");
    }

    String updateHint(AgentProfile profile) {
        if (snapshot == null || profile == null || !profile.equals(snapshot.selectedProfile())) return "";
        if (checkedSnapshot != snapshot || !profile.equals(checkedProfile)) {
            checkedProfile = profile;
            checkedSnapshot = snapshot;
            selectedInstallation = snapshot.candidates().values().stream().filter(value -> intact(value) && matchesLaunch(value, profile)).findFirst().orElse(null);
            Candidate available = selectedInstallation == null ? null : update(selectedInstallation);
            updateHint = available == null ? "" : updateLabel(available);
        }
        return updateHint;
    }

    private static String updateLabel(Candidate available) {
        return ("Update " + available.title() + " " + available.facts().getOrDefault("Version", "")).strip();
    }

    boolean canUpdate() {
        return snapshot != null && !snapshot.saving() && !snapshot.installing() && preparing == null;
    }

    void updateSelected() {
        operate(() -> {
            requireDirectory();
            if (checkedSnapshot != snapshot || updateHint.isEmpty() || !canUpdate()) return;
            startUpdate(selectedInstallation);
        });
    }

    private void startUpdate(Candidate current) {
        if (current == null || !canUpdate()) return;
        Candidate available = update(current);
        if (available == null) return;
        Distribution distribution = available.distributions().stream().filter(value -> value.id().equals(current.facts().get("Distribution ID"))).findFirst().orElseThrow();
        Candidate local = installed(available);
        if (local != null && !local.equals(current) && sameDistribution(local, current) && update(local) == null
                && available.facts().getOrDefault("Version", "").equals(local.facts().get("Version"))) {
            requireInstallation(current);
            requireInstallation(local);
            AgentProfile selected = snapshot.selectedProfile();
            if (matchesLaunch(current, selected)) complete(directoryOwner.saveAndSelect(upgradedProfile(selected, local), snapshot.saved().revision()), "Agent Updated");
            else notice("Agent Already Installed", local.title(), null);
            return;
        }
        prepare(available, distribution, current);
    }

    private static boolean sameDistribution(Candidate first, Candidate second) {
        return first.agentId().equals(second.agentId()) && Objects.equals(first.facts().get("Install Source"), second.facts().get("Install Source"))
                && Objects.equals(first.facts().get("Install Entry"), second.facts().get("Install Entry"))
                && Objects.equals(first.facts().get("Distribution Kind"), second.facts().get("Distribution Kind"))
                && Objects.equals(first.facts().get("Distribution ID"), second.facts().get("Distribution ID"));
    }

    private static boolean matchesLaunch(Candidate candidate, AgentProfile profile) {
        if (profile == null || !candidate.agentId().equals(profile.agentId())) return false;
        AgentLaunch launch = candidate.launch();
        AgentLaunch saved = profile.launch();
        return launch.executable().equals(saved.executable()) && launch.arguments().equals(saved.arguments()) && launch.environment().equals(saved.environment());
    }

    private Candidate registry(Candidate candidate) {
        return snapshot.candidates().values().stream().filter(value -> value.key().providerId().equals("acp-registry") && value.agentId().equals(candidate.agentId())).findFirst().orElse(null);
    }

    private Candidate update(Candidate candidate) {
        Candidate installed = installed(candidate);
        Candidate available = registry(candidate);
        if (installed == null || available == null || !intact(installed)
                || !available.key().providerId().equals(installed.facts().get("Install Source"))
                || !available.key().id().equals(installed.facts().get("Install Entry"))) return null;
        Distribution distribution = available.distributions().stream().filter(value -> value.id().equals(installed.facts().get("Distribution ID"))
                && value.kind().name().equals(installed.facts().get("Distribution Kind"))).findFirst().orElse(null);
        if (distribution == null) return null;
        String old = installed.facts().getOrDefault("Version", "");
        String next = available.facts().getOrDefault("Version", "");
        if (distribution.kind() != AgentDirectory.DistributionKind.ARCHIVE) {
            String previous = installed.facts().getOrDefault("Distribution Executable", "");
            String separator = distribution.kind() == AgentDirectory.DistributionKind.NPX ? "@" : "==";
            int split = previous.lastIndexOf(separator);
            if (split < 1 || !distribution.executable().startsWith(previous.substring(0, split) + separator)) return null;
            old = previous.substring(split + separator.length());
            next = distribution.executable().substring(split + separator.length());
        }
        return newer(old, next) ? available : null;
    }

    private static boolean newer(String old, String next) {
        if (!old.matches("[0-9]+\\.[0-9]+\\.[0-9]+") || !next.matches("[0-9]+\\.[0-9]+\\.[0-9]+")) return false;
        String[] before = old.split("\\.");
        String[] after = next.split("\\.");
        for (int index = 0; index < before.length; index++) {
            int comparison = new BigInteger(after[index]).compareTo(new BigInteger(before[index]));
            if (comparison != 0) return comparison > 0;
        }
        return false;
    }

    private static AgentProfile upgradedProfile(AgentProfile selected, Candidate candidate) {
        AgentLaunch next = candidate.launch();
        AgentLaunch launch = new AgentLaunch(next.executable(), next.arguments(), selected.launch().directory(), selected.launch().allowDraft(), next.environment());
        return new AgentProfile("agent-" + UUID.randomUUID(), selected.title(), candidate.agentId(), selected.toggles(), launch, selected.integrations(), "new", selected.access(), selected.instructions());
    }

    private AgentProfile newProfile(Candidate candidate) {
        AgentProfile selected = snapshot.selectedProfile();
        if (compact && selected != null && intact(candidate) && candidate.agentId().equals(selected.agentId())) {
            Candidate previous = snapshot.candidates().values().stream().filter(value -> matchesLaunch(value, selected) && intact(value)).findFirst().orElse(null);
            Candidate upgrade = previous == null ? null : update(previous);
            if (upgrade != null && candidate.equals(installed(upgrade)) && sameDistribution(previous, candidate)) return upgradedProfile(selected, candidate);
        }
        return new AgentProfile("agent-" + UUID.randomUUID(), candidate.title(), candidate.agentId(), AgentToggles.ready(), candidate.launch(), List.of(), "new");
    }

    private void edit(Candidate candidate, AnimatedWidget source) {
        if (!shown.test(source)) return;
        operate(() -> {
            requireCandidate(candidate);
            if (compact) {
                AgentProfile saved = snapshot.saved().profiles().stream().filter(value -> matchesLaunch(candidate, value))
                        .sorted(Comparator.comparing(value -> !value.id().equals(snapshot.saved().selectedProfileId()))).findFirst().orElse(null);
                select(saved == null ? newProfile(candidate) : saved, source, saved == null);
                return;
            }
            editing = newProfile(candidate);
            loadEditor();
        });
    }

    private void edit(AgentProfile profile) {
        operate(() -> { requireProfile(profile); editing = profile; loadEditor(); });
    }

    void instructions() { openProfile("Profiles"); }

    void integrations() { openProfile("Integrations"); }

    private void openProfile(String tab) {
        operate(() -> {
            requireDirectory();
            AgentThread session = requireService().session();
            AgentThread.Snapshot current = session == null ? null : session.snapshot();
            AgentProfile profile = current == null ? null : snapshot.profiles().get(current.profile().id());
            if (profile == null) profile = snapshot.selectedProfile();
            if (profile == null) {
                selectTab.accept(snapshot.profiles().isEmpty() ? "Registry" : "Navigation");
                return;
            }
            if (editOwner == directoryOwner && editing != null && editing.id().equals(profile.id())
                    && editing.revision().equals(profile.revision()) && Objects.equals(editRevision, snapshot.saved().revision())) {
                closePopup();
                if (editing.sameLaunch(profile)) updateProfileStatus();
                showEditor(tab);
                return;
            }
            editing = profile;
            loadEditor(tab);
        });
    }

    void manual() {
        operate(() -> {
            requireDirectory();
            editing = new AgentProfile("agent-" + UUID.randomUUID(), "Manual Agent", AgentProfile.MANUAL_AGENT_ID, AgentToggles.ready(), AgentLaunch.empty(), List.of(), "new");
            loadEditor();
            advanced();
        });
    }

    private void loadEditor() { loadEditor("Profiles"); }

    private void loadEditor(String tab) {
        edited();
        closePopup();
        editOwner = directoryOwner;
        editRevision = snapshot.saved().revision();
        serverRequest++;
        inheritedServers = List.of();
        observedServers = Set.of();
        observedSession = "";
        serverStatus = "";
        integrationRows.clear();
        name.setText(editing.title());
        directory.setText(editing.launch().directory());
        instructions.setText(editing.instructions());
        instructionsDraft = editing.instructions();
        updateProfileStatus();
        profileStatus.setHint("Launch Changes Require A New Chat\nIntegration Changes Reconnect Active Chats");
        editor.setRows(List.of(fixed("editor-status", () -> row("editor-status", profileStatus)),
                fixed("editor-name", () -> field("editor-name", "Name", name)),
                fixed("editor-directory", () -> field("editor-directory", "Working Directory", directory)),
                fixed("editor-instructions", () -> row("editor-instructions", instructions))));
        showEditor(tab);
    }

    private boolean needsNewChat() {
        AgentThread session = requireService().session();
        if (session == null) return false;
        AgentProfile current = session.snapshot().profile();
        return editing.id().equals(current.id()) && !current.sameLaunch(snapshot.profiles().get(editing.id()));
    }

    private void updateProfileStatus() {
        profileStatus.setDescription(needsNewChat() ? "Saved · Start A New Chat" : editing.agentId());
    }

    private void showEditor(String tab) {
        requireEditor();
        if (tab.equals("Integrations")) {
            if (codex()) readServers();
            renderIntegrations();
        }
        selectTab.accept(tab);
        refresh.run();
    }

    private void requireEditor() {
        requireDirectory();
        if (editing == null || editOwner != directoryOwner) throw new IllegalStateException("Choose A Profile");
    }

    private boolean codex() { return editing.agentId().equals("codex-acp"); }

    private void readServers() {
        long request = ++serverRequest;
        AgentClient client = requireService();
        AgentProfile profile = editing;
        serverStatus = "Reading Codex Servers";
        Async<List<String>> pending;
        try { pending = directoryOwner.inheritedServers(profile); }
        catch (RuntimeException failure) { pending = Async.failed(failure); }
        pending.whenComplete((servers, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!active || request != serverRequest || services.get() != client || client.directory() != directoryOwner
                    || editOwner != directoryOwner || editing == null || !editing.id().equals(profile.id())) return;
            serverStatus = failure == null ? "" : "Could Not Read Codex Servers";
            if (failure == null) inheritedServers = servers;
            renderIntegrations();
        }));
    }

    private void save(boolean select) {
        if (!shown.test(profileStatus) && (select || !shown.test(integrationStatus))) return;
        operate(() -> {
            requireEditor();
            AgentLaunch previous = editing.launch();
            AgentLaunch launch = new AgentLaunch(previous.executable(), previous.arguments(), directory.getText(), previous.allowDraft(), previous.environment());
            if (!launch.configured()) throw new IllegalArgumentException("Choose An ACP Agent And Working Directory");
            AgentProfile profile = new AgentProfile(editing.id(), name.getText(), editing.agentId(), editing.toggles(), launch, editing.integrations(), editing.revision(), editing.access(), instructionsDraft);
            AgentClient owner = requireService();
            if (owner.directory() != directoryOwner) throw new IllegalStateException("Agent Directory Changed");
            SaveOperation operation = new SaveOperation(++saveSequence, generation, editStamp, owner, directoryOwner, profile, editRevision,
                    select ? beginSelection(owner) : null);
            Async<AgentDirectory.Snapshot> pending = select ? directoryOwner.saveAndSelect(profile, operation.storeRevision())
                    : directoryOwner.save(profile, operation.storeRevision());
            saveOperation = operation;
            pending.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> saved(operation, value, failure)));
        });
    }

    private void saved(SaveOperation operation, AgentDirectory.Snapshot value, Throwable failure) {
        if (!sameOwner(operation)) return;
        boolean selected = takeSelection(operation.selection()) && shown.test(profileStatus);
        if (failure != null) {
            if (sameOperation(operation)) saveOperation = null;
            notice("Profile Not Saved", error(failure), failure);
            return;
        }
        boolean current = sameForm(operation) && currentCommit(operation, value);
        if (current) {
            AgentDirectory.Snapshot committed = operation.directory().snapshot();
            editing = committed.profiles().get(operation.profile().id());
            editRevision = committed.saved().revision();
            snapshot = committed;
            updateProfileStatus();
            if (editOwner == directoryOwner) renderIntegrations();
            edited();
        }
        if (sameOperation(operation)) saveOperation = null;
        if (operation.selection() != null && (!selected || !current || !editing.equals(value.selectedProfile()))) return;
        notice(selected ? "Agent Selected" : "Profile Saved", operation.profile().title(), null);
        if (selected) profileSelected.accept(editing);
    }

    private boolean sameOwner(SaveOperation operation) {
        try {
            return active && generation == operation.screen() && services.get() == operation.service()
                    && directoryOwner == operation.directory() && operation.service().directory() == operation.directory();
        } catch (RuntimeException unavailable) { return false; }
    }

    private boolean sameOperation(SaveOperation operation) {
        return saveOperation != null && saveOperation.id() == operation.id();
    }

    private boolean sameForm(SaveOperation operation) {
        return sameOwner(operation) && sameOperation(operation) && editStamp == operation.edit() && editing != null
                && editing.id().equals(operation.profile().id()) && editing.revision().equals(operation.profile().revision())
                && name.getText().equals(operation.profile().title()) && directory.getText().trim().equals(operation.profile().launch().directory())
                && instructionsDraft.equals(operation.profile().instructions());
    }

    private static boolean currentCommit(SaveOperation operation, AgentDirectory.Snapshot value) {
        AgentDirectory.Snapshot current = operation.directory().snapshot();
        return value != null && value.profiles().get(operation.profile().id()) != null && current.saved().revision().equals(value.saved().revision())
                && Objects.equals(current.profiles().get(operation.profile().id()), value.profiles().get(operation.profile().id()));
    }

    private void edited() { editStamp++; }

    private record SaveOperation(long id, long screen, long edit, AgentClient service, AgentDirectory directory,
                                 AgentProfile profile, String storeRevision, Selection selection) { }

    private void advanced() {
        operate(() -> {
            if (editing == null) throw new IllegalStateException("Choose A Profile");
            AgentProfile captured = editing;
            TextInputWidget executable = input("Absolute ACP Executable Path", 4096);
            executable.setText(captured.launch().executable());
            TextInputWidget args = input("Arguments As A JSON Array", 16384);
            args.setText(AgentLaunchSettings.argumentsJson(captured.launch().arguments()));
            ToggleWidget draft = new ToggleWidget.Builder().toggled(captured.launch().allowDraft()).entranceAnimation(false).build();
            closePopup();
            profilePopup(captured, new AgentForm.Builder("Advanced Agent Command")
                    .addRow("warning", "", card("ACP Executable", "A Normal CLI May Need An ACP Adapter. Saving A Command Does Not Establish Readiness Or Authentication"))
                    .addRow("executable", "Executable", executable).addRow("args", "Arguments", args)
                    .addRow("draft", "Allow Draft ACP Transport", draft)
                    .addRow("environment", "", textArea(120, "Registry Literal Environment:\n" + new GsonBuilder().setPrettyPrinting().create().toJson(captured.launch().environment())))
                    .addRow("apply", icon("checkmark.png", "Use Command In Profile", () -> operate(() -> {
                        if (editing != captured) throw new IllegalStateException("Profile Changed");
                        editing = captured.withLaunch(new AgentLaunch(executable.getText(), AgentLaunchSettings.parseArguments(args.getText()),
                                directory.getText(), draft.getValue(), captured.launch().environment()));
                        edited();
                        closePopup();
                        profileStatus.setDescription("Unsaved Command");
                    }))).build());
        });
    }

    private void remove(AgentProfile profile) {
        operate(() -> {
            requireProfile(profile);
            closePopup();
            String expected = snapshot.saved().revision();
            profilePopup(profile, new AgentForm.Builder("Remove Agent Profile").addRow("profile", "", card(profile.title(), "Conversation History Will Be Kept"))
                    .addTitleAction("Remove Profile", () -> operate(() -> {
                        requireProfile(profile);
                        closePopup();
                        complete(directoryOwner.remove(profile.id(), expected), "Agent Profile Removed");
                    }), AgentForm.Role.PRIMARY).build());
        });
    }

    private final class IntegrationRow {
        private final String key;
        private final String server;
        private final ToggleWidget toggle = new ToggleWidget.Builder().entranceAnimation(false).onChange(this::change).build();
        private final MountableButtonWidget widget = card("", "", toggle);
        private final PopupRow row;
        private AgentIntegration value;

        private IntegrationRow(String key, String server) {
            this.key = key;
            this.server = server;
            if (server == null) widget.addMountedWidget(icon("delete.png", "Remove Integration", () -> operate(() -> { requireCurrent(); remove(); })));
            row = row("integration:" + key, widget);
        }

        private PopupRow bind(AgentIntegration integration) {
            value = integration;
            String title = server == null ? value.title() : server;
            widget.setName(title);
            widget.setMessage(title);
            boolean enabled = value == null || value.enabled();
            boolean missing = server != null && !enabled && serverStatus.isEmpty() && !inheritedServers.contains(server);
            widget.setDescription(server == null ? value.transport() + " · " + value.endpoint()
                    : missing ? "Blocked By Name · Missing From User Config" : "From Codex");
            toggle.setValue(enabled);
            toggle.setHint(missing ? "Remove Block For " + title + "\nClear Stale Blocks If Codex Cannot Start"
                    : (enabled ? "Disable " : "Enable ") + title);
            return row;
        }

        private void change(boolean enabled) {
            toggle.setValue(!enabled);
            operate(() -> {
                requireCurrent();
                if (server == null) replaceIntegration(new AgentIntegration(value.id(), value.title(), value.transport(), value.endpoint(), value.arguments(), enabled));
                else if (enabled) remove();
                else replaceIntegration(AgentIntegration.codexDisabled(server));
            });
        }

        private void remove() {
            changeIntegrations(editing.integrations().stream().filter(item -> !item.equals(value)).toList());
        }

        private void requireCurrent() {
            requireEditor();
            if (integrationRows.get(key) != this || value != null && !editing.integrations().contains(value)) throw new IllegalStateException("Profile Changed");
        }
    }

    private void renderIntegrations() {
        AgentClient client = requireService();
        AgentThread session = client.session();
        AgentProfile saved = snapshot.profiles().get(editing.id());
        String detail = serverStatus.isEmpty() ? "MCP Servers" : serverStatus;
        if (saved == null || !saved.integrations().equals(editing.integrations())) detail = "Unsaved Changes";
        else if (needsNewChat()) detail = "Saved · Start A New Chat";
        String title = name.getText().isBlank() ? editing.title() : name.getText();
        integrationStatus.setName(title);
        integrationStatus.setMessage(title);
        integrationStatus.setDescription(detail);

        disableByName.setVisible(codex());
        List<PopupRow> rows = new ArrayList<>();
        rows.add(fixed("integrations-profile", () -> row("integrations-profile", integrationStatus)));
        Map<String, AgentIntegration> servers = new LinkedHashMap<>();
        if (codex()) {
            for (String name : inheritedServers) servers.put(name, null);
            for (String name : observedServers(client, session)) servers.put(name, null);
        }
        for (AgentIntegration integration : editing.integrations()) {
            if (integration.transport() == AgentIntegration.Transport.CODEX_MCP) servers.put(integration.endpoint(), integration);
            else rows.add(integrationRows.computeIfAbsent("external:" + integration.id(), key -> new IntegrationRow(key, null)).bind(integration));
        }
        servers.forEach((name, override) -> rows.add(integrationRows.computeIfAbsent("codex:" + name, key -> new IntegrationRow(key, name)).bind(override)));
        integrationRows.values().removeIf(item -> item.server == null ? !editing.integrations().contains(item.value) : !servers.containsKey(item.server));
        integrations.setRows(rows);
        refresh.run();
    }

    private Set<String> observedServers(AgentClient client, AgentThread session) {
        if (session == null || !session.snapshot().profile().sameLaunch(editing)) return Set.of();
        AgentThread.Transcript transcript = session.transcript();
        if (transcript == null || !session.transcriptCurrent(transcript)) return Set.of();
        if (!observedSession.equals(transcript.sessionId()) || observedRevision != transcript.revision()) {
            observedServers = AgentToolFace.observedServers(client, editing);
            observedSession = transcript.sessionId();
            observedRevision = transcript.revision();
        }
        return observedServers;
    }

    private void disableCodexServer() {
        operate(() -> {
            requireEditor();
            if (!codex()) throw new IllegalStateException("Choose A Codex Profile");
            AgentProfile captured = editing;
            TextInputWidget server = input("Exact Codex Server Name", 128);
            closePopup();
            profilePopup(captured, new AgentForm.Builder("Disable Codex Server")
                    .addRow("server", "Server Name", server)
                    .addRow("disable", icon("stop.png", "Disable In Profile", () -> operate(() -> {
                        requireEditor();
                        if (editing != captured) throw new IllegalStateException("Profile Changed");
                        replaceIntegration(AgentIntegration.codexDisabled(server.getText()));
                        closePopup();
                    }))).build());
        });
    }

    private void addIntegration() {
        operate(() -> {
            requireEditor();
            AgentProfile captured = editing;
            TextInputWidget title = input("Integration Name", 128);
            TextInputWidget endpoint = input("Absolute Executable, HTTPS Or Loopback HTTP URL", 4096);
            TextInputWidget arguments = input("Stdio Arguments As A JSON Array", 16384);
            arguments.setText("[]");
            DropDownWidget<AgentIntegration.Transport> transport = new DropDownWidget.Builder<>(List.of(AgentIntegration.Transport.STDIO, AgentIntegration.Transport.HTTP, AgentIntegration.Transport.SSE))
                    .selectedItem(AgentIntegration.Transport.STDIO).displayFunction(Enum::name).entranceAnimation(false).build();
            closePopup();
            profilePopup(captured, new AgentForm.Builder("Add MCP Integration")
                    .addRow("title", "Name", title).addRow("transport", "Transport", transport)
                    .addRow("endpoint", "Executable Or URL", endpoint).addRow("arguments", "Arguments", arguments)
                    .addRow("policy", "", card("No Stored Secrets", "Use The Provider's Own Authentication. Use HTTPS Or Loopback HTTP Without Credentials, Query Or Fragment"))
                    .addRow("add", icon("add.png", "Add To Profile", () -> operate(() -> {
                        if (editing != captured) throw new IllegalStateException("Profile Changed");
                        requireEditor();
                        AgentIntegration integration = new AgentIntegration("mcp-" + UUID.randomUUID(), title.getText(), transport.getSelectedItem(), endpoint.getText(),
                                transport.getSelectedItem() == AgentIntegration.Transport.STDIO ? AgentLaunchSettings.parseArguments(arguments.getText()) : List.of(), true);
                        replaceIntegration(integration);
                        closePopup();
                    }))).build());
        });
    }

    private void replaceIntegration(AgentIntegration integration) {
        List<AgentIntegration> values = new ArrayList<>(editing.integrations());
        int index = 0;
        while (index < values.size() && !values.get(index).id().equals(integration.id())) index++;
        if (index == values.size()) values.add(integration);
        else if (values.get(index).transport() == integration.transport()) values.set(index, integration);
        else throw new IllegalArgumentException("Integration ID Already In Use");
        changeIntegrations(values);
    }

    private void changeIntegrations(List<AgentIntegration> values) {
        if (saveOperation != null && sameOwner(saveOperation) && saveOperation.profile().id().equals(editing.id())) {
            throw new IllegalStateException("Profile Save In Progress");
        }
        editing = editing.withIntegrations(values);
        edited();
        renderIntegrations();
    }

    private void requireCandidate(Candidate candidate) {
        requireDirectory();
        if (!Objects.equals(snapshot.candidates().get(candidate.key()), candidate)) throw new IllegalStateException("Agent Source Changed. Review It Again");
    }

    private void requireProfile(AgentProfile profile) {
        requireDirectory();
        if (!Objects.equals(snapshot.profiles().get(profile.id()), profile)) throw new IllegalStateException("Agent Profile Changed. Reload It");
    }

    private AgentClient requireService() {
        AgentClient service = services.get();
        if (!active || service == null) throw new IllegalStateException("Agent Service Is Unavailable");
        return service;
    }

    private void requireDirectory() {
        if (requireService().directory() != directoryOwner) throw new IllegalStateException("Agent Directory Changed");
        snapshot = directoryOwner.snapshot();
    }

    private void candidatePopup(Candidate candidate, AgentForm popup) {
        String revision = snapshot.sources().get(candidate.key().providerId()).revision();
        show(popup, current -> candidate.equals(current.candidates().get(candidate.key()))
                && current.sources().containsKey(candidate.key().providerId()) && revision.equals(current.sources().get(candidate.key().providerId()).revision()));
    }

    private void profilePopup(AgentProfile profile, AgentForm popup) {
        AgentProfile original = snapshot.profiles().get(profile.id());
        show(popup, current -> Objects.equals(original, current.profiles().get(profile.id())));
    }

    private void show(AgentForm next, Predicate<AgentDirectory.Snapshot> current) {
        popup = next;
        popupCurrent = current;
        present.accept(popup);
    }

    private void closePopup() {
        AgentForm previous = popup;
        popup = null;
        popupCurrent = null;
        if (previous != null) previous.setVisible(false);
    }

    private void install(InstallReview review, String title, Candidate previous) {
        AgentDirectory owner = directoryOwner;
        AgentClient client = requireService();
        AgentProfile selected = snapshot.selectedProfile();
        boolean reselect = previous != null && matchesLaunch(previous, selected);
        long expected = generation;
        Notification progress = new Notification.Builder().message((previous == null ? "Installing " : "Updating ") + title).description("Preparing Agent")
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).deduplicate(false).build();
        Async<Candidate> pending;
        try {
            pending = owner.installCandidate(review, value -> {
                if (value.total() > 0) progress.updateProgress(value.stage(), value.current(), value.total());
                else progress.update().description(value.stage()).progress(-1, -1).commit();
            });
        } catch (RuntimeException failure) { pending = Async.failed(failure); }
        pending.thenCompose(candidate -> {
            AgentDirectory.Snapshot current = owner.snapshot();
            if (!reselect || !selected.equals(current.selectedProfile())) return Async.<AgentDirectory.Snapshot>completed(null);
            if (!intact(candidate) || !sameDistribution(previous, candidate) || !candidate.equals(current.candidates().get(candidate.key()))) {
                return Async.<AgentDirectory.Snapshot>failed(new IllegalStateException("The Updated Agent Could Not Be Verified"));
            }
            return owner.saveAndSelect(upgradedProfile(selected, candidate), current.saved().revision());
        }).whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
            boolean switched = value != null && Objects.equals(value.selectedProfile(), owner.snapshot().selectedProfile());
            String message = previous == null ? "Agent Installed" : "Agent Updated";
            progress.update().message(failure == null ? message : "Agent Setup Failed")
                    .description(failure != null ? error(failure) : title + (switched ? " Is Selected" : " Is Ready To Select")).cause(failure)
                    .type(failure == null ? Notification.Type.SUCCESS : Notification.Type.ERROR).loading(false).autoSlideOut(true).progress(-1, -1).commit();
            if (!active || expected != generation || directoryOwner != owner || services.get() != client) return;
            displayed = "";
        }));
    }

    private void complete(Async<?> pending, String success) {
        long expected = generation;
        pending.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!active || expected != generation) return;
            if (failure != null || !success.isBlank()) notice(failure == null ? success : "Agent Action Failed", failure == null ? "" : error(failure), failure);
            displayed = "";
        }));
    }

    private void operate(Runnable operation) {
        try { operation.run(); } catch (RuntimeException failure) { notice("Agent Action Failed", error(failure), failure); }
    }

    private static void notice(String title, String detail, Throwable failure) {
        new Notification.Builder().message(title).description(detail).type(failure == null ? Notification.Type.INFO : Notification.Type.ERROR).cause(failure).build();
    }
    private static String error(Throwable failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        String message = cause.getMessage();
        return message == null || message.isBlank() || message.length() > 2048 ? "The Agent Operation Could Not Complete. Refresh The Current View And Retry" : message;
    }
    private static String title(String value) { return javaTitle(value.toLowerCase(Locale.ROOT).replace('_', ' ')); }
    private static String javaTitle(String value) { return Character.toUpperCase(value.charAt(0)) + value.substring(1); }
    private static TextInputWidget input(String placeholder, int limit) { return new TextInputWidget.Builder().placeholder(placeholder).maxLength(limit).entranceAnimation(false).build(); }
    private static MountableButtonWidget card(String title, String detail, AnimatedWidget... actions) {
        MountableButtonWidget widget = new MountableButtonWidget.Builder(title).description(detail).build();
        for (AnimatedWidget action : actions) widget.addMountedWidget(action);
        widget.setEnableHoverColors(false);
        widget.setCursorHoverReactive(false);
        widget.entranceAnimationEnabled = false;
        widget.setAnimateLayout(false);
        return widget;
    }
    private static PopupRow row(String id, AnimatedWidget... widgets) { return new PopupRow.Builder("", widgets).id(id).build(); }
    private static PopupRow field(String id, String title, TextInputWidget input) { return new PopupRow.Builder(title, input).id(id).build(); }
    private static TextAreaWidget textArea(int height, String value) {
        TextAreaWidget text = new TextAreaWidget(0, 0, 500, height);
        text.setReadOnly(true);
        text.setWordWrap(true);
        text.setText(value);
        text.entranceAnimationEnabled = false;
        text.setAnimateLayout(false);
        return text;
    }
}
