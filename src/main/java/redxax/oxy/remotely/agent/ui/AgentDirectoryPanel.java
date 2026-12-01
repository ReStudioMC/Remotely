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
import restudio.rebase.ui.widgets.editor.TextAreaWidget;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Screen;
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

final class AgentDirectoryPanel {
    private final Supplier<AgentClient> services;
    private final Consumer<String> selectTab;
    private final Runnable refresh;
    private final AgentForm home = new AgentForm.Builder("Installed Agents").build();
    private final AgentForm profiles = new AgentForm.Builder("Saved Profiles").build();
    private final AgentForm sessions = new AgentForm.Builder("Conversations").build();
    private final AgentForm registry = new AgentForm.Builder("Official ACP Registry").build();
    private final AgentForm editor = new AgentForm.Builder("Agent Profile").build();
    private final AgentForm integrations = new AgentForm.Builder("External Integrations").build();
    private final TextInputWidget search = new TextInputWidget.Builder().placeholder("Search Registry").maxLength(256)
            .onChange(value -> { }).size(320, 18).entranceAnimation(false).build();
    private final TextInputWidget name = input("Profile Name", 128);
    private final TextInputWidget directory = input("Working Directory Absolute Path", 4096);
    private final TextAreaWidget instructions = new TextAreaWidget.Builder().size(500, 140).maxLength(AgentProfile.MAX_INSTRUCTIONS)
            .placeholder("Instructions").wordWrap(true).showLineNumbers(false).entranceAnimation(false).animateLayout(false).build();
    private String instructionsDraft = "";
    private final MountableButtonWidget profileStatus = card("Choose An Agent Or Saved Profile", "");
    private Screen screen;
    private AgentDirectory directoryOwner;
    private AgentDirectory.Snapshot snapshot;
    private String displayed = "";
    private String query = "";
    private List<AgentThread.Snapshot> sessionStamp;
    private long nextSessionRead;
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
    private boolean installedRequested;
    private boolean registryRequested;
    private boolean registryOpened;
    private boolean compact;
    private final Map<String, PopupRow> fixedRows = new LinkedHashMap<>();
    private final Map<String, MountableButtonWidget> messages = new LinkedHashMap<>();
    private final AgentDirectoryIcon.Cache icons = AgentDirectoryIcon.Cache.shared();
    private Async<InstallReview> preparing;
    private final Map<CandidateKey, CandidateRow> candidateRows = new LinkedHashMap<>();
    private final Map<String, CandidateRow> pickerRows = new LinkedHashMap<>();
    private final Map<String, ProfileRow> profileRows = new LinkedHashMap<>();
    private final Map<String, SessionRow> sessionRows = new LinkedHashMap<>();
    private final Map<String, IntegrationRow> integrationRows = new LinkedHashMap<>();
    private List<PopupRow> choices = List.of();
    private String choiceStamp = "";
    private Map<String, String> indexedChoiceSources;
    private List<Candidate> indexedChoices = List.of();
    private final Map<String, String> pickerSearch = new LinkedHashMap<>();

    private final Consumer<AgentForm> present;
    private final Runnable profileSelected;

    AgentDirectoryPanel(Supplier<AgentClient> services, Consumer<String> selectTab, Runnable refresh, Consumer<AgentForm> present, Runnable profileSelected) {
        this.present = present;
        this.profileSelected = profileSelected;
        this.services = services;
        this.selectTab = selectTab;
        this.refresh = refresh;
        search.setOnChange(() -> { renderRegistry(); refresh.run(); });
        name.setOnChange(this::edited);
        directory.setOnChange(this::edited);
        instructions.setLanguage("markdown");
        instructions.onChange = value -> { instructionsDraft = value; edited(); };
        editor.setRows(List.of(row("empty", profileStatus), row("manual", action("New Manual Profile", this::manual))));
        integrations.setRows(List.of(row("empty", card("Choose A Profile", "External MCP Connections Are Saved With A Profile"))));
    }

    void compact() { compact = true; }

    void firstOpen() {
        if (active) installedRequested = true;
    }

    Map<String, List<AgentForm>> sections() {
        Map<String, List<AgentForm>> result = new LinkedHashMap<>();
        result.put("Home", List.of(home));
        result.put("Navigation", List.of(profiles, sessions));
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
        tick();
    }

    void enter(String tab) {
        if (active && tab.equals("Registry") && !registryOpened) registryRequested = true;
    }

    void close() {
        active = false;
        cancelSetup();
        screen = null;
    }

    private void cancelSetup() {
        generation++;
        if (preparing != null) preparing.cancel();
        preparing = null;
        closePopup();
    }

    void tick() {
        if (!active) return;
        AgentClient owner = services.get();
        if (owner == null) {
            if (!displayed.equals("unavailable")) {
                cancelSetup();
                directoryOwner = null;
                snapshot = null;
                registryRequested |= registryOpened;
                registryOpened = false;
                home.setRows(List.of(message("home-loading", "Waiting For Agent Service", "")));
                profiles.setRows(List.of(message("profiles-loading", "Waiting For Agent Service", "")));
                sessions.setRows(List.of(message("sessions-loading", "Waiting For Agent Service", "")));
                registry.setRows(List.of(message("registry-loading", "Waiting For Agent Service", "")));
                sessionStamp = null;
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
            registryRequested |= registryOpened;
            registryOpened = false;
        }
        AgentDirectory.Snapshot next = directoryOwner.snapshot();
        if (popupCurrent != null && !popupCurrent.test(next)) closePopup();
        snapshot = next;
        if (installedRequested) {
            installedRequested = false;
            HostAvailability installed = next.providers().get("desktop-installed");
            if (installed != null && installed.available() && !next.sources().containsKey("desktop-installed") && !next.refreshing().contains("desktop-installed")) {
                operate(() -> complete(directoryOwner.refresh("desktop-installed"), "Agents Refreshed"));
            }
        }
        if (registryRequested && !registryOpened) {
            registryRequested = false;
            registryOpened = true;
            if (!next.sources().containsKey("acp-registry") && !next.refreshing().contains("acp-registry")) {
                operate(() -> complete(directoryOwner.refresh("acp-registry"), ""));
            }
        }
        if (!next.revision().equals(displayed)) {
            Map<String, String> sourceRevisions = next.sources().entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> entry.getValue().revision()));
            if (!sourceRevisions.equals(indexedSources)) {
                searchIndex = next.candidates().values().stream().collect(Collectors.toUnmodifiableMap(Candidate::key,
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
            renderHome();
            renderProfiles();
            renderRegistry();
            displayed = next.revision();
        }
        if (System.nanoTime() < nextSessionRead) return;
        nextSessionRead = System.nanoTime() + 250_000_000L;
        List<AgentThread.Snapshot> current = owner.threads();
        if (!current.equals(sessionStamp)) {
            List<PopupRow> rows = new ArrayList<>();
            for (AgentThread.Snapshot session : current) {
                SessionRow item = sessionRows.computeIfAbsent(session.id(), ignored -> new SessionRow());
                item.bind(session);
                rows.add(item.row);
            }
            sessionRows.keySet().retainAll(current.stream().map(AgentThread.Snapshot::id).toList());
            if (rows.isEmpty()) rows.add(message("no-conversations", "No Conversations Yet", "Choose An Agent To Start"));
            sessions.setRows(rows);
            sessionStamp = current;
            refresh.run();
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
        String stamp = snapshot.revision();
        if (stamp.equals(choiceStamp)) return choices;
        if (!Objects.equals(indexedChoiceSources, indexedSources)) {
            Map<String, Candidate> agents = new LinkedHashMap<>();
            snapshot.candidates().values().stream().sorted(Comparator.comparing(Candidate::title).thenComparing(value -> value.key().id())).forEach(candidate -> {
                Candidate previous = agents.get(candidate.agentId());
                if (previous == null || choicePriority(candidate) < choicePriority(previous)) agents.put(candidate.agentId(), candidate);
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
                : snapshot.failures().isEmpty() ? "Select An Installed Agent Or Install One From The ACP Registry" : String.join(". ", snapshot.failures().values());
        if (!status.isEmpty() || !snapshot.failures().isEmpty() || host != null && !host.available()) rows.add(message("picker-status", status.isEmpty() ? "Agent Setup" : status, detail));
        if (snapshot.failures().containsKey("profiles")) {
            PopupRow retry = fixed("picker-reload-profiles", () -> row("picker-reload-profiles", action("Reload Profiles", this::reloadProfiles)));
            ((AnimatedWidget) retry.getWidgets().getFirst()).setActive(!snapshot.loading() && !snapshot.saving());
            rows.add(retry);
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
        if (indexedChoices.isEmpty()) rows.add(message("picker-empty", "No Agents Found Yet", "Refresh To Check Installed Agents And The ACP Registry"));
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

    private static int choicePriority(Candidate candidate) {
        if (selectable(candidate)) return 0;
        return candidate.distributions().isEmpty() ? 2 : 1;
    }

    void refreshSources() {
        operate(() -> {
            requireDirectory();
            for (String id : List.of("desktop-installed", "acp-registry")) {
                HostAvailability provider = snapshot.providers().get(id);
                if (provider != null && provider.available() && !snapshot.refreshing().contains(id)) complete(directoryOwner.refresh(id), "Agents Refreshed");
            }
        });
    }

    private void renderHome() {
        List<PopupRow> rows = new ArrayList<>();
        PopupRow actions = fixed("home-actions", () -> row("home-actions", action("Refresh Installed", this::firstRefresh),
                action("Reload Profiles", this::reloadProfiles)));
        HostAvailability provider = snapshot.providers().get("desktop-installed");
        AnimatedWidget discover = (AnimatedWidget) actions.getWidgets().getFirst();
        discover.setActive(provider != null && provider.available() && !snapshot.refreshing().contains("desktop-installed"));
        discover.setHint(provider == null ? "Installed Discovery Is Unavailable" : provider.reason());
        rows.add(actions);
        if (provider != null && !provider.available()) rows.add(message("discovery-unavailable", "Local Discovery Unavailable", provider.reason()));
        snapshot.failures().forEach((id, detail) -> rows.add(message("failure:" + id, sourceName(id), detail)));
        List<Candidate> installed = snapshot.candidates().values().stream().filter(value -> !value.key().providerId().equals("acp-registry"))
                .sorted(Comparator.comparing(Candidate::title).thenComparing(value -> value.key().id())).toList();
        for (Candidate candidate : installed) rows.add(candidateRow(candidate));
        if (installed.isEmpty()) rows.add(message("installed-empty", "No Installed Agents Found", "Find An Agent In The ACP Registry"));
        rows.add(fixed("browse", () -> row("browse", action("Find Agents", () -> selectTab.accept("Registry")), action("Manual Command", this::manual))));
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
        private final AnimatedButton use = action("Select", this::choose);
        private final AnimatedButton info = action("Info", this::inspect);
        private final AnimatedButton update = action("Update", this::update);
        private final AgentDirectoryIcon widget = new AgentDirectoryIcon(icons, this::choose);
        private final PopupRow row;
        private CandidateRow(String id) {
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
            boolean selected = ready && snapshot.selectedProfile() != null && installed.agentId().equals(snapshot.selectedProfile().agentId())
                    && installed.launch().equals(snapshot.selectedProfile().launch());
            widget.setDescription(checking ? "Checking Local Installation" : selected ? "Selected" : ready ? AgentDirectoryPanel.this.update(candidate) == null ? "Installed" : "Update Available" : candidate.distributions().isEmpty() ? "Setup Unavailable" : "Available To Install");
            widget.setHint(candidate.detail());
            use.setText(ready ? "Select" : "Install");
            use.setVisible(!checking);
            use.setSelected(selected);
            use.setWidth(TextRenderer.cachedWidth(use.getMessage()) + 10);
            HostAvailability host = snapshot.host().get(ready ? Operation.CONNECT : Operation.INSTALL);
            use.setActive(!checking && !snapshot.saving() && !snapshot.installing() && preparing == null && host != null && host.available() && (ready || !candidate.distributions().isEmpty()));
            use.setHint(host == null ? "Unavailable On This Host" : !host.available() ? host.reason() : ready ? "Use This Agent" : "Install This Agent");
            update.setVisible(AgentDirectoryPanel.this.update(candidate) != null);
            update.setActive(!snapshot.saving() && !snapshot.installing() && preparing == null);
            update.setHint("Install The New Version. Existing Conversations Keep Their Current Agent");
        }
        private void choose() {
            Candidate captured = value;
            if (captured == null || snapshot == null) return;
            Candidate installed = installed(captured);
            if (installed != null) edit(installed);
            else if (!captured.distributions().isEmpty()) {
                if (!checkingInstalled()) prepare(captured, captured.distributions().getFirst());
            }
            else details(captured);
        }
        private void inspect() { if (value != null) details(value); }
        private void update() {
            if (value == null || snapshot == null) return;
            Candidate captured = installed(value);
            Candidate available = AgentDirectoryPanel.this.update(value);
            if (available != null) prepare(available, available.distributions().stream().filter(distribution -> distribution.id().equals(captured.facts().get("Distribution ID"))).findFirst().orElseThrow(), captured);
        }
    }

    private final class ProfileRow {
        private AgentProfile value;
        private final AnimatedButton select = action("Select", this::choose);
        private final MountableButtonWidget widget = card("", "");
        private final PopupRow row;
        private ProfileRow(String id) {
            RowWidget actions = new RowWidget.Builder().padding(4).addWidget(select, action("Edit", () -> edit(value)),
                    action("Remove", () -> remove(value))).size(280, 18).entranceAnimation(false).build();
            widget.setEmbeddedBody(List.of(actions), true);
            row = row("profile:" + id, widget);
        }
        private void bind(AgentProfile profile) {
            value = profile;
            widget.setName(profile.title());
            widget.setMessage(profile.title());
            widget.setDescription(profile.agentId());
            boolean selected = profile.id().equals(snapshot.saved().selectedProfileId());
            select.setText(selected ? "Selected" : "Select");
            select.setActive(!snapshot.saving());
        }
        private void choose() {
            AgentProfile profile = value;
            operate(() -> {
                requireProfile(profile);
                if (profile.equals(snapshot.selectedProfile()) && compact) { profileSelected.run(); return; }
                AgentClient owner = requireService();
                AgentDirectory directory = directoryOwner;
                long expected = generation;
                Async<AgentDirectory.Snapshot> operation = owner.selectProfile(profile.id(), snapshot.saved().revision());
                complete(operation, "Agent Selected");
                operation.whenComplete((committed, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (!compact || !active || failure != null || expected != generation || services.get() != owner || directoryOwner != directory) return;
                    AgentDirectory.Snapshot current = directory.snapshot();
                    if (current.saved().revision().equals(committed.saved().revision()) && profile.equals(current.selectedProfile())) profileSelected.run();
                }));
            });
        }
    }

    private final class SessionRow {
        private AgentThread.Snapshot value;
        private final MountableButtonWidget widget = new MountableButtonWidget.Builder("").onClick(() -> operate(() -> {
            requireService().selectSession(value.id());
            selectTab.accept("Conversation");
        })).entranceAnimation(false).build();
        private final PopupRow row = row("session:" + UUID.randomUUID(), widget);
        private void bind(AgentThread.Snapshot session) {
            value = session;
            widget.setName(session.profile().title());
            widget.setMessage(session.profile().title());
            widget.setDescription(session.state() + " · " + session.detail());
        }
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
            AnimatedButton reload = action("Refresh", this::refreshSources);
            RowWidget controls = new RowWidget.Builder().padding(4).addWidget(search, reload).size(280, 18).entranceAnimation(false).build();
            controls.setFixedWidth(reload, () -> 68);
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
            if (candidate.launch().configured()) builder.addTitleAction("Create Profile", () -> edit(candidate), AgentForm.Role.PRIMARY);
            for (Distribution distribution : candidate.distributions()) {
                builder.addRow("distribution:" + distribution.id(), "", new MountableButtonWidget.Builder("Install " + title(distribution.kind().name()))
                        .description(distribution.platform()).onClick(() -> prepare(candidate, distribution)).entranceAnimation(false).build());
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
                    if (known(review)) install(review, candidate.title());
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
                    install(review.approveUnreviewed(), candidate.title());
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
        String latest = candidate.facts().getOrDefault("Version", "");
        return snapshot.candidates().values().stream().filter(value -> intact(value) && value.agentId().equals(candidate.agentId())
                        && candidate.key().providerId().equals(value.facts().get("Install Source")) && candidate.key().id().equals(value.facts().get("Install Entry")))
                .sorted(Comparator.comparing((Candidate value) -> !value.facts().getOrDefault("Version", "").equals(latest))
                        .thenComparing(value -> value.key().id())).findFirst().orElse(null);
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

    private void edit(Candidate candidate) {
        operate(() -> {
            requireCandidate(candidate);
            if (compact) {
                AgentProfile saved = snapshot.saved().profiles().stream().filter(value -> value.agentId().equals(candidate.agentId()) && value.launch().equals(candidate.launch()))
                        .sorted(Comparator.comparing(value -> !value.id().equals(snapshot.saved().selectedProfileId()))).findFirst().orElse(null);
                if (saved != null) {
                    ProfileRow item = profileRows.computeIfAbsent(saved.id(), ProfileRow::new);
                    item.bind(saved);
                    item.choose();
                    return;
                }
            }
            editing = new AgentProfile("agent-" + UUID.randomUUID(), candidate.title(), candidate.agentId(), AgentToggles.ready(), candidate.launch(), List.of(), "new");
            if (compact) {
                edited();
                closePopup();
                editRevision = snapshot.saved().revision();
                name.setText(editing.title());
                directory.setText(editing.launch().directory());
                instructions.setText(editing.instructions());
                instructionsDraft = editing.instructions();
                save(true);
            } else loadEditor();
        });
    }

    private void edit(AgentProfile profile) {
        operate(() -> { requireProfile(profile); editing = profile; loadEditor(); });
    }

    void instructions() {
        operate(() -> {
            requireDirectory();
            AgentThread session = requireService().session();
            AgentProfile profile = session == null ? snapshot.selectedProfile() : snapshot.profiles().get(session.snapshot().profile().id());
            if (profile == null) throw new IllegalStateException("Choose A Saved Agent Profile To Edit Instructions");
            if (editOwner == directoryOwner && editing != null && editing.id().equals(profile.id())
                    && editing.revision().equals(profile.revision()) && Objects.equals(editRevision, snapshot.saved().revision())) {
                closePopup();
                selectTab.accept("Profiles");
                refresh.run();
                return;
            }
            editing = profile;
            loadEditor();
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

    private void loadEditor() {
        edited();
        closePopup();
        editOwner = directoryOwner;
        editRevision = snapshot.saved().revision();
        name.setText(editing.title());
        directory.setText(editing.launch().directory());
        instructions.setText(editing.instructions());
        instructionsDraft = editing.instructions();
        profileStatus.setName(editing.agentId());
        profileStatus.setMessage(editing.agentId());
        profileStatus.setDescription("Save Changes To Your Agent Profile");
        profileStatus.setHint("Policy Changes Apply To Open Conversations. Select The Profile Again To Apply Launch And Integration Changes");
        editor.setRows(List.of(fixed("editor-status", () -> row("editor-status", profileStatus)),
                message("editor-instructions-label", "Instructions", "Markdown Instructions Guide This Agent's Behavior Across Conversations. Up To 16,384 Characters"),
                fixed("editor-instructions", () -> row("editor-instructions", instructions)),
                fixed("editor-name", () -> field("editor-name", "Name", name)), fixed("editor-directory", () -> field("editor-directory", "Working Directory", directory)),
                message("editor-auth", "Provider And Model", "Authentication And Model Choices Appear When The Agent Starts"),
                fixed("editor-advanced", () -> row("editor-advanced", action("Command", this::advanced), action("Integrations", () -> selectTab.accept("Integrations")))),
                fixed("editor-save", () -> row("editor-save", action("Save", () -> save(false)), action("Save And Select", () -> save(true))))));
        renderIntegrations();
        selectTab.accept("Profiles");
        refresh.run();
    }

    private void save(boolean select) {
        operate(() -> {
            if (editing == null) throw new IllegalStateException("Choose A Profile");
            requireDirectory();
            AgentLaunch previous = editing.launch();
            AgentLaunch launch = new AgentLaunch(previous.executable(), previous.arguments(), directory.getText(), previous.allowDraft(), previous.environment());
            if (!launch.configured()) throw new IllegalArgumentException("Choose An ACP Agent And Working Directory");
            AgentProfile profile = new AgentProfile(editing.id(), name.getText(), editing.agentId(), editing.toggles(), launch, editing.integrations(), editing.revision(), editing.access(), instructionsDraft);
            AgentClient owner = requireService();
            if (owner.directory() != directoryOwner) throw new IllegalStateException("Agent Directory Changed");
            SaveOperation operation = new SaveOperation(++saveSequence, generation, editStamp, owner, directoryOwner, profile, editRevision, select);
            Async<AgentDirectory.Snapshot> pending = operation.directory().save(profile, operation.storeRevision());
            saveOperation = operation;
            pending.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> saved(operation, value, failure)));
        });
    }

    private void saved(SaveOperation operation, AgentDirectory.Snapshot value, Throwable failure) {
        if (!sameOwner(operation)) return;
        if (failure != null) {
            if (sameOperation(operation)) saveOperation = null;
            notice("Profile Not Saved", error(failure), failure);
            return;
        }
        if (operation.select() && sameForm(operation) && currentCommit(operation, value)) {
            try {
                operation.service().selectProfile(operation.profile().id(), value.saved().revision()).whenComplete((selected, rejected) ->
                        ScreenManager.getInstance().execute(() -> finishSave(operation, rejected == null ? selected : value, rejected)));
            } catch (RuntimeException rejected) {
                finishSave(operation, value, rejected);
            }
        } else finishSave(operation, value, null);
    }

    private void finishSave(SaveOperation operation, AgentDirectory.Snapshot value, Throwable selectionFailure) {
        if (!sameOwner(operation)) return;
        boolean current = sameForm(operation) && currentCommit(operation, value);
        if (current) {
            AgentDirectory.Snapshot committed = operation.directory().snapshot();
            editing = committed.profiles().get(operation.profile().id());
            editRevision = committed.saved().revision();
            edited();
        }
        if (sameOperation(operation)) saveOperation = null;
        notice(selectionFailure == null ? "Profile Saved" : "Agent Selection Failed", selectionFailure != null ? "Selection Failed. " + error(selectionFailure)
                : operation.profile().title(), selectionFailure);
        if (current && operation.select() && selectionFailure == null) profileSelected.run();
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
                                 AgentProfile profile, String storeRevision, boolean select) { }

    private void advanced() {
        operate(() -> {
            if (editing == null) throw new IllegalStateException("Choose A Profile");
            AgentProfile captured = editing;
            TextInputWidget executable = input("Absolute ACP Executable Path", 4096);
            executable.setText(captured.launch().executable());
            TextInputWidget args = input("Arguments As A JSON Array", 16384);
            args.setText(AgentLaunchSettings.argumentsJson(captured.launch().arguments()));
            ToggleWidget draft = new ToggleWidget.Builder().toggled(captured.launch().allowDraft()).size(36, 18).entranceAnimation(false).build();
            closePopup();
            profilePopup(captured, new AgentForm.Builder("Advanced Agent Command")
                    .addRow("warning", "", card("ACP Executable", "A Normal CLI May Need An ACP Adapter. Saving A Command Does Not Establish Readiness Or Authentication"))
                    .addRow("executable", "Executable", executable).addRow("args", "Arguments", args)
                    .addRow("draft", "Allow Draft ACP Transport", draft)
                    .addRow("environment", "", textArea(120, "Registry Literal Environment:\n" + new GsonBuilder().setPrettyPrinting().create().toJson(captured.launch().environment())))
                    .addTitleAction("Use Command In Profile", () -> operate(() -> {
                        if (editing != captured) throw new IllegalStateException("Profile Changed");
                        editing = captured.withLaunch(new AgentLaunch(executable.getText(), AgentLaunchSettings.parseArguments(args.getText()),
                                directory.getText(), draft.getValue(), captured.launch().environment()));
                        edited();
                        closePopup();
                        profileStatus.setDescription("Command Updated In This Form. Save The Profile To Commit It");
                    }), AgentForm.Role.PRIMARY).build());
        });
    }

    private void remove(AgentProfile profile) {
        operate(() -> {
            requireProfile(profile);
            closePopup();
            String expected = snapshot.saved().revision();
            profilePopup(profile, new AgentForm.Builder("Remove Agent Profile").addRow("profile", "", card(profile.title(), "The Profile Is Removed. Existing Conversation History Is Retained By Its Session"))
                    .addTitleAction("Remove Profile", () -> operate(() -> {
                        requireProfile(profile);
                        closePopup();
                        complete(directoryOwner.remove(profile.id(), expected), "Agent Profile Removed");
                    }), AgentForm.Role.PRIMARY).build());
        });
    }

    private final class IntegrationRow {
        private AgentIntegration value;
        private String profile;
        private final AnimatedButton toggle = action("Disable", () -> operate(() -> {
            requireCurrent();
            replaceIntegration(new AgentIntegration(value.id(), value.title(), value.transport(), value.endpoint(), value.arguments(), !value.enabled()));
        }));
        private final MountableButtonWidget widget = card("", "");
        private final PopupRow row;
        private IntegrationRow(String id) {
            RowWidget actions = new RowWidget.Builder().padding(4).addWidget(toggle, action("Remove", () -> operate(() -> {
                requireCurrent();
                editing = editing.withIntegrations(editing.integrations().stream().filter(item -> !item.id().equals(value.id())).toList());
                edited();
                renderIntegrations();
            }))).size(280, 18).entranceAnimation(false).build();
            widget.setEmbeddedBody(List.of(actions), true);
            row = row("integration:" + id, widget);
        }
        private void bind(AgentIntegration integration) {
            value = integration;
            profile = editing.id();
            widget.setName(value.title());
            widget.setMessage(value.title());
            widget.setDescription(value.transport() + " · " + value.endpoint());
            toggle.setText(value.enabled() ? "Disable" : "Enable");
        }
        private void requireCurrent() {
            requireDirectory();
            if (editing == null || !editing.id().equals(profile) || !editing.integrations().contains(value)) throw new IllegalStateException("Profile Changed");
        }
    }

    private void renderIntegrations() {
        List<PopupRow> rows = new ArrayList<>();
        rows.add(message("integrations-policy", "MCP Integrations", "These Connections Are Used When Starting A New Conversation"));
        if (editing != null) {
            rows.add(message("integrations-profile", editing.title(), "Save After Editing Integrations"));
            rows.add(fixed("integration-add", () -> row("integration-add", action("Add Integration", this::addIntegration))));
            for (AgentIntegration integration : editing.integrations()) {
                String key = editing.id() + ":" + integration.id();
                IntegrationRow item = integrationRows.computeIfAbsent(key, IntegrationRow::new);
                item.bind(integration);
                rows.add(item.row);
            }
            rows.add(fixed("integrations-save", () -> row("integrations-save", action("Save", () -> save(false)))));
        } else rows.add(message("integrations-empty", "Choose An Agent", "Select A Saved Agent First"));
        integrations.setRows(rows);
        refresh.run();
    }

    private void addIntegration() {
        operate(() -> {
            if (editing == null) throw new IllegalStateException("Choose A Profile");
            AgentProfile captured = editing;
            TextInputWidget title = input("Integration Name", 128);
            TextInputWidget endpoint = input("Absolute Executable, HTTPS Or Loopback HTTP URL", 4096);
            TextInputWidget arguments = input("Stdio Arguments As A JSON Array", 16384);
            arguments.setText("[]");
            DropDownWidget<AgentIntegration.Transport> transport = new DropDownWidget.Builder<>(List.of(AgentIntegration.Transport.values()))
                    .selectedItem(AgentIntegration.Transport.STDIO).displayFunction(Enum::name).size(140, 18).entranceAnimation(false).build();
            closePopup();
            profilePopup(captured, new AgentForm.Builder("Add MCP Integration")
                    .addRow("title", "Name", title).addRow("transport", "Transport", transport)
                    .addRow("endpoint", "Executable Or URL", endpoint).addRow("arguments", "Arguments", arguments)
                    .addRow("policy", "", card("No Stored Secrets", "Use The Provider's Own Authentication. Use HTTPS Or Loopback HTTP Without Credentials, Query Or Fragment"))
                    .addTitleAction("Add To Profile", () -> operate(() -> {
                        if (editing != captured) throw new IllegalStateException("Profile Changed");
                        AgentIntegration integration = new AgentIntegration("mcp-" + UUID.randomUUID(), title.getText(), transport.getSelectedItem(), endpoint.getText(),
                                transport.getSelectedItem() == AgentIntegration.Transport.STDIO ? AgentLaunchSettings.parseArguments(arguments.getText()) : List.of(), true);
                        replaceIntegration(integration);
                        closePopup();
                    }), AgentForm.Role.PRIMARY).build());
        });
    }

    private void replaceIntegration(AgentIntegration integration) {
        List<AgentIntegration> values = new ArrayList<>(editing.integrations());
        values.removeIf(value -> value.id().equals(integration.id()));
        values.add(integration);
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

    private void install(InstallReview review, String title) {
        AgentDirectory owner = directoryOwner;
        long expected = generation;
        Notification progress = new Notification.Builder().message("Installing " + title).description("Preparing Agent")
                .type(Notification.Type.INFO).loading(true).autoSlideOut(false).deduplicate(false).build();
        boolean[] finished = { false };
        Async<Void> pending;
        try {
            pending = owner.install(review, value -> {
                if (finished[0]) return;
                if (value.total() > 0) progress.updateProgress(value.stage(), value.current(), value.total());
                else progress.update().description(value.stage()).progress(-1, -1).commit();
            });
        } catch (RuntimeException failure) { pending = Async.failed(failure); }
        pending.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
            finished[0] = true;
            progress.update().message(failure == null ? "Agent Installed" : "Agent Installation Failed")
                    .description(failure == null ? title + " Is Ready To Select" : error(failure)).cause(failure)
                    .type(failure == null ? Notification.Type.SUCCESS : Notification.Type.ERROR).loading(false).autoSlideOut(true).progress(-1, -1).commit();
            if (active && expected == generation && directoryOwner == owner) displayed = "";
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
    private static TextInputWidget input(String placeholder, int limit) { return new TextInputWidget.Builder().placeholder(placeholder).maxLength(limit).size(140, 18).entranceAnimation(false).build(); }
    private static AnimatedButton action(String label, Runnable run) {
        return new AnimatedButton.Builder().label(label).onClick(run).size(TextRenderer.cachedWidth(label) + 10, 18).entranceAnimation(false).animateLayout(false).build();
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
