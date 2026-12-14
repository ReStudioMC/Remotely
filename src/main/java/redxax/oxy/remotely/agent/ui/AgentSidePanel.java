package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.resync.ReSyncAgentScope;
import restudio.rebase.agent.AgentProfile;
import restudio.rebase.agent.AgentPrompt;
import restudio.rebase.agent.AgentThreadStore;
import restudio.rebase.agent.AgentClient;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentTargets;
import restudio.rebase.agent.server.AgentServerRegistry;
import restudio.rebase.agent.transport.AgentControls;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.desktop.StartQueryWidget;
import restudio.rescreen.ui.desktop.StartCatalog;
import restudio.rescreen.ui.desktop.StartEntry;
import restudio.rescreen.ui.desktop.StartMenuWidget;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.IconMessage;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Locale;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import static redxax.oxy.remotely.agent.ui.AgentPane.icon;

public final class AgentSidePanel implements FileEditorScreen.Extension {
    private static final Identifier LOADING = Identifier.animatedIcon("loadingBlue");
    private static final int MIN_WIDTH = 220;
    private final ReScreen screen;
    private final AgentAssistant assistant;
    private final Supplier<AgentFocus> focusSource;
    private final Supplier<List<AgentFocus>> referencesSource;
    private final SidePanel panel;
    private final AgentSettingsController controls;
    private final AgentConnectionPanel connection;
    private final AgentDirectoryPanel directory;
    private final AgentPane details;
    private final AgentPane approvals;
    private final Container approvalsBox;
    private long approvalsRevision = -1;
    private List<AnimatedWidget> mounted = List.of();
    private boolean mountDirty = true;
    private List<AgentCapability> capabilityList;
    private Map<String, String> capabilityTitles = Map.of();
    private final Map<Long, QueuedRow> queuedRows = new LinkedHashMap<>();
    private AgentThread queueOwner;
    private AgentThread.Queue displayedQueue;
    private final AgentThreads threads;
    private long threadsRevision = -1;
    private List<PopupRow> displayedApprovals = List.of();
    private final RowWidget navigation;
    private final IconButton section;
    private final IconButton browse;
    private final IconButton refresh;
    private final ContextMenuWidget settingsMenu;
    private final ContextMenuWidget agentsMenu;
    private final ContextMenuWidget attachmentsMenu;
    private String page = "";
    private String returnPage = "";
    private boolean setupDirty;
    private AgentClient popupService;
    private final AgentGallery gallery;
    private final AgentTranscript transcript;
    private AgentThread transcriptOwner;
    private AgentThread.Transcript admittedTranscript;
    private final Container empty;
    private final IconMessage emptyMessage;
    private final AgentComposer composer;
    private final MountableButtonWidget toolbar;
    private final IconButton fast;
    private AgentPrompt displayedDraft = AgentPrompt.EMPTY;
    private final Set<AgentThread> submitting = new HashSet<>();
    private Map<String, AgentFocus> displayedReferences = Map.of();
    private final IconButton agent;
    private final IconButton updateAgent;
    private final IconButton newChat;
    private final IconButton threadNewChat;
    private final IconButton history;
    private final IconButton saving;
    private long savingUntil;
    private final AgentModelPicker modelPicker;
    private final IconButton send;
    private boolean stopping;
    private AgentThread actionOwner;
    private AgentThread.Turn actionTurn;
    private final IconButton toggle;
    private final IconButton attention;
    private final RowWidget choices;
    private final RowWidget actions;
    private Map<String, List<AgentForm>> sections;
    private Map<String, AgentFocus> mentionChoices = Map.of();
    private AuthorityFence.VisibilityStamp mentionAuthority;
    private AgentClient mentionService;
    private String mentionSession = "";
    private String mentionRevision = "";
    private Map<String, StartEntry> contextChoices = Map.of();
    private List<AgentFocus> completionResources = List.of();
    private Map<String, AgentControls.Command> commandChoices = Map.of();
    private long completionCatalog = -1;
    private long completionControls = -1;
    private long fileScopeCatalog = -1;
    private String fileScopeServer = "";
    private Map<String, AgentFocus> fileScopeReferences = Map.of();
    private List<String> fileScopes = List.of();
    private Set<String> fileServers = Set.of();
    private String completionQuery = "";
    private record ContextQuery(String query, StartEntry.Category category, String provider) {}
    private AgentFocus focus = AgentFocus.empty();
    private AgentFocus rawFocus = AgentFocus.empty();
    private long focusCatalog = -1;
    private String focusTargets = "";
    private String sessionId = "";
    private String displayedUser;
    private AgentThreadStore.Owner displayedOwner;
    private record DraftContext(AgentThreadStore.Owner owner, String session) {}
    private String attentionStamp = "";
    private String displayedHistoryFailure = "";
    private boolean syncing;
    private boolean closed;
    private PopupWidget filePopup;
    private BooleanSupplier fileCurrent;
    private AgentForm popup;
    private String layoutStamp = "";
    private String composerBounds = "";
    private boolean compactScrolling;
    private boolean activated;
    private IntSupplier contentTop;
    private IntSupplier bottomReserve;
    private AgentThread popupSession;
    private AuthorityFence.VisibilityStamp popupAuthority;

    AgentSidePanel(ReScreen screen, AgentAssistant assistant, Supplier<AgentFocus> focusSource, Supplier<List<AgentFocus>> referencesSource) {
        this.screen = screen;
        this.assistant = assistant;
        this.focusSource = focusSource;
        this.referencesSource = referencesSource;
        assistant.mounted(screen);
        details = new AgentPane(this::paneWidth);
        approvals = new AgentPane(this::approvalsWidth);
        approvalsBox = new Container("assistant-approvals", 0, 0, 280, 120);
        approvalsBox.layout(new ManagedLayout()).columns(1).padding(4).scrolling(true).scrollbarInside(true).backgroundDrawing(false).enableSelecting(false).reflowAnimation(false);
        approvalsBox.setCollaborationEnabled(false);
        approvalsBox.setAnimateLayout(false);
        approvalsBox.setVisible(false);
        IconButton back = icon("close.png", "Back To Conversation", this::conversation);
        section = icon("settings.png", "Settings", this::settingsMenu);
        browse = icon("search.png", "Choose Agent", this::agentsMenu);
        refresh = icon("reload.png", "Refresh Agents", this::directoryRefresh);
        threadNewChat = icon("newchat.png", "New Chat", this::newChat);
        navigation = new RowWidget.Builder().addWidget(section, threadNewChat, browse, new RowWidget.Builder().build(), refresh, back).padding(4).size(260, 18).build();
        navigation.setFixedWidth(section, () -> section.isVisible() ? 18 : 0);
        navigation.setFixedWidth(threadNewChat, () -> threadNewChat.isVisible() ? 18 : 0);
        navigation.setFixedWidth(browse, () -> browse.isVisible() ? 18 : 0);
        navigation.setFixedWidth(refresh, () -> refresh.isVisible() ? 18 : 0);
        navigation.setFixedWidth(back, () -> 18);
        navigation.setVisible(false);
        directory = new AgentDirectoryPanel(assistant::service, this::setup, () -> { setupDirty = true; refreshDetails(); }, this::displaySetup,
                this::directoryAction, profile -> profileSelected(profile, false));
        directory.compact();
        ContextMenuWidget.Builder settings = new ContextMenuWidget.Builder(screen);
        settings.addItem("Instructions", this::instructions, "Edit Instructions For This Agent");
        settings.addItem("Connection", () -> show("Connection"), "Connection And Permissions");
        settings.addItem("Tools And Access", () -> show("Tools And Access"), "Manage ReStudio Tools");
        settings.addItem("Integrations", directory::integrations, "Manage MCP Servers");
        for (String name : List.of("Tasks", "Activity")) settings.addItem(name, () -> show(name), "Open " + name);
        settingsMenu = settings.build();
        agentsMenu = new ContextMenuWidget.Builder(screen)
                .addItem("Find Agent", () -> setup("Agents"), "Find An Agent")
                .addItem("Saved Agents", () -> setup("Navigation"), "Open Saved Agents")
                .addItem("Manual Agent", this::directoryManual, "Add An Agent").build();
        controls = new AgentSettingsController(assistant::service, this::display, this::replaceChat,
                id -> !assistant.promptDraft(id).isBlank() || !assistant.references(id).isEmpty());
        controls.integrations(directory::integrations);
        modelPicker = new AgentModelPicker(screen, this::canPickModel);
        connection = new AgentConnectionPanel(assistant::service, this::refreshDetails, this::compose, this::display, this::instructions, modelPicker);
        sections = new LinkedHashMap<>(controls.sections());
        sections.remove("Approvals");
        Map<String, List<AgentForm>> additional = new LinkedHashMap<>(connection.sections());
        directory.sections().forEach((id, values) -> additional.merge(id, values, (left, right) -> {
            List<AgentForm> merged = new ArrayList<>(left); merged.addAll(right); return List.copyOf(merged);
        }));
        additional.remove("Approvals");
        additional.forEach((id, values) -> {
            List<AgentForm> combined = new ArrayList<>(sections.getOrDefault(id, List.of()));
            combined.addAll(values);
            sections.put(id, List.copyOf(combined));
        });
        threads = new AgentThreads(assistant::service, () -> focus.serverId(), () -> page.equals("Threads") && activePanel(), this::sessionSelected);
        gallery = new AgentGallery(screen, this::galleryCurrent);
        transcript = new AgentTranscript(screen, gallery, this::reviewLink, this::reviewImage, this::projectionCurrent);
        transcript.capabilities(this::capabilityTitle);
        transcript.embeds((host, embed) -> {
            if (ReSyncAgentScope.restricted(focus.serverId()) && (!focus.serverId().equals(embed.server()) || !AgentEmbeds.reSync(embed.kind()))) {
                return AgentEmbeds.CARDS.create(host, embed);
            }
            return assistant.embeds().create(host, embed);
        });
        emptyMessage = new IconMessage(0, 0, 260, 110, "Regen", "Regen.png");
        emptyMessage.iconSize = 48;
        emptyMessage.entranceAnimationEnabled = false;
        emptyMessage.setAnimateLayout(false);
        emptyMessage.setCollaborationEnabled(false);
        empty = new Container("assistant-empty", 0, 0, 260, 110);
        empty.layout(new ManagedLayout() {
            @Override public void layout(Container container) {
                emptyMessage.setSize(container.getWidth(), emptyMessage.getContentHeight());
                super.layout(container);
                emptyMessage.setPosition(container.getX(), container.getY() + Math.max(0, (container.getHeight() - emptyMessage.getContentHeight()) / 2));
                if (!container.getOriginalYPositions().isEmpty()) container.getOriginalYPositions().set(0, emptyMessage.getY());
            }
        }).padding(0).scrolling(false).backgroundDrawing(false).enableSelecting(false).reflowAnimation(false);
        empty.setAnimateLayout(false);
        empty.setCollaborationEnabled(false);
        empty.addWidget(emptyMessage);
        composer = new AgentComposer(value -> {
            if (!syncing) { displayedDraft = displayedDraft.withText(value); assistant.draft(sessionId, displayedDraft); }
        }, this::submit, this::queryMentions, this::chooseMention);
        composer.gallery(gallery);
        composer.focusOwner(this::focusComposer);
        modelPicker.attach(composer);
        composer.attachmentsChanged(value -> {
            if (!syncing) { displayedDraft = value; assistant.draft(sessionId, value); }
        });
        composer.setResolver(this::tags);
        attachmentsMenu = new ContextMenuWidget.Builder(screen).addItem("Attach Files", composer::selectFiles, "Choose Images Or Files")
                .addItem("Mention Context", this::mention, "Mention A File Or Context").build();
        agent = icon("Regen.png", "Choose Agent", this::chooseAgent);
        updateAgent = icon("update.png", "Update Agent", () -> {
            if (page.isEmpty() && activePanel()) directory.updateSelected();
        });
        updateAgent.setVisible(false);
        SquareButtonWidget more = new SquareButtonWidget.Builder().identifier(Identifier.icon("settings.png")).hint("Regen Options").onClick(this::more).size(18, 18).build();
        more.setCollaborationEnabled(false);
        newChat = icon("newchat.png", "New Chat", this::newChat);
        history = icon("history.png", "Threads", () -> show("Threads"));
        saving = icon("save.png", "Saving Conversations", () -> {});
        saving.setActive(false);
        saving.setClickableSurface(false);
        saving.setCursorHoverReactive(false);
        saving.setOpacity(0f);
        attention = icon("reload.png", "Continue Setup", this::openAttention);
        choices = new RowWidget.Builder().addWidget(agent, updateAgent, attention, new RowWidget.Builder().build(), saving, newChat, history, more).padding(4).size(260, 18).build();
        choices.setFixedWidth(saving, () -> 18);
        choices.setFixedWidth(newChat, () -> 18);
        choices.setFixedWidth(history, () -> 18);
        choices.setFixedWidth(agent, () -> 18);
        choices.setFixedWidth(updateAgent, () -> updateAgent.isVisible() ? 18 : 0);
        choices.setFixedWidth(attention, () -> attention.isVisible() ? 18 : 0);
        send = icon("start.png", "Send", this::sendOrStop);
        fast = AgentModelPicker.accentButton("Fast", this::toggleFastMode);
        SquareButtonWidget attach = new SquareButtonWidget.Builder().identifier(Identifier.icon("mention.png")).hint("Attach Files Or Mention Context").onClick(this::attachments).size(18, 18).build();
        attach.setCollaborationEnabled(false);
        actions = new RowWidget.Builder().addWidget(attach, modelPicker.button(), fast, new RowWidget.Builder().build(), send).padding(4).size(260, 18).build();
        actions.setFixedWidth(modelPicker.button(), () -> Math.min(modelPicker.preferredWidth(), footerWidth()));
        actions.setFixedWidth(fast, this::fastWidth);
        actions.setFixedWidth(send, () -> 18);
        for (AnimatedWidget widget : List.of(navigation, choices, attention, actions, more, attach)) {
            widget.entranceAnimationEnabled = false;
            widget.setAnimateLayout(false);
        }
        composer.setAnimateLayout(true);
        composer.setAnimateLayoutPosition(false);
        composer.footer(actions);
        panel = screen.createSidePanel("assistant").right().collapsible("Regen").inputPriority(true)
                .minWidth(MIN_WIDTH).maxWidthRatio(65).widthAtMinimum()
                .toolbarRows(choices, navigation).padding(6).gap(0).scrolling(false).layout(new ManagedLayout() {
                    @Override public void layout(Container container) {
                        allocate(container);
                        super.layout(container);
                    }
                    @Override protected int width(Container container, AnimatedWidget widget, int width) {
                        return widget == transcript ? Math.max(1, container.getEffectiveWidth() - 2) : width;
                    }
                    @Override protected int x(Container container, AnimatedWidget widget, int x) {
                        return widget == transcript ? container.getX() + 1 : x;
                    }
                });
        toolbar = panel.toolbar();
        panel.replacement(screen.rightPanelSlot());
        panel.onSelected(value -> { if (!closed) assistant.expanded(value); });
        panel.container().setCollaborationEnabled(false);
        panel.container().setAnimateLayout(false);
        panel.container().reflowAnimation(false);
        panel.container().enableSelecting(false).scrollbarInside(false).contentFade(false);
        panel.addWidget(transcript, empty, approvalsBox, composer);
        mounted = List.of(transcript, empty, approvalsBox, composer);
        panel.onUserVisibilityChanged(value -> {
            assistant.expanded(value);
            if (!value) {
                gallery.close();
                directory.cancelSelection();
                controls.panelHidden();
                composer.setFocused(false);
                toolbar.setFocused(false);
                hidePanelMenus();
            }
        });
        toggle = icon("Regen.png", "Regen", () -> {
            if (closed || !assistant.showRegenButtons()) return;
            if (panel.isVisible()) panel.collapse(); else panel.expand();
        });
        attachToggle();
        try {
            tick();
        } catch (RuntimeException | Error failure) {
            try { close(); }
            catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    public void attachToggle() { attachToggle(assistant.showRegenButtons()); }

    public IconButton headerToggle() { return toggle; }

    private void attachToggle(boolean visible) {
        if (closed) return;
        var header = screen.header();
        if (!header.rightButtons.contains(toggle)) header.addRight(toggle).requestLayoutUpdate();
        header.setButtonVisible(toggle, visible);
    }

    public SidePanel panel() { return panel; }
    public AgentSidePanel renderedByOwner() { panel.renderedByOwner(); return this; }

    private int paneWidth() { return Math.max(1, panel.container().getEffectiveWidth() - panel.container().getPadding() * 2); }
    private int approvalsWidth() { return Math.max(1, approvalsBox.getEffectiveWidth() - approvalsBox.getPadding() * 2); }

    private String capabilityTitle(String id) {
        AgentClient service = assistant.service();
        AgentThread owner = service == null ? null : service.session();
        if (owner == null) return "";
        try {
            List<AgentCapability> tools = owner.activeTools();
            if (tools != capabilityList) {
                Map<String, String> titles = new LinkedHashMap<>();
                for (AgentCapability tool : tools) titles.put(tool.id(), tool.title());
                capabilityTitles = Map.copyOf(titles);
                capabilityList = tools;
            }
        } catch (RuntimeException unavailable) { return ""; }
        return capabilityTitles.getOrDefault(id, "");
    }

    private int footerWidth() {
        return Math.max(0, composer.getWidth() - 14 - 18 - 18 - (fast.isVisible() ? fastWidth() + 4 : 0) - 16);
    }

    private int fastWidth() { return fast.isVisible() ? TextRenderer.cachedWidth(fast.getMessage()) + 8 : 0; }

    public AgentSidePanel bounds(IntSupplier top, IntSupplier bottom) {
        contentTop = Objects.requireNonNull(top);
        bottomReserve = Objects.requireNonNull(bottom);
        layoutStamp = "";
        layout();
        return this;
    }

    private void scrolling(Container container, boolean enabled) {
        if (compactScrolling == enabled) return;
        compactScrolling = enabled;
        container.scrolling(enabled);
        if (!enabled) container.resetScroll();
    }

    private void allocate(Container container) {
        boolean compact = container.getContentHeight() < 260;
        int padding = compact ? 4 : 6;
        container.padding(padding);
        int available = Math.max(0, container.getContentHeight() - padding * 2);
        String bounds = container.getX() + ":" + container.getContentTop() + ":" + container.getEffectiveWidth() + ":" + container.getContentHeight() + ":" + padding;
        boolean resized = !composerBounds.equals(bounds);
        composerBounds = bounds;
        composer.setWidth(Math.max(1, container.getEffectiveWidth() - padding * 2));
        int rowHeight = 18;
        if (choices.getHeight() != rowHeight) choices.setHeight(rowHeight);
        if (navigation.getHeight() != rowHeight) navigation.setHeight(rowHeight);
        if (attention.getHeight() != rowHeight) attention.setHeight(rowHeight);
        if (!page.isEmpty()) {
            scrolling(container, true);
            details.fit(container.getContentHeight() - padding, padding);
            return;
        }
        if (actions.getHeight() != rowHeight) actions.setHeight(rowHeight);
        int rows = 2 + (approvalsBox.isVisible() ? 1 : 0) + queuedRows.size();
        int gaps = (rows - 1) * padding;
        int approvalContent = approvalsBox.isVisible() ? approvalsBox.calculateTotalHeight() + 2 * approvalsBox.getPadding() : 0;
        int minimumApproval = Math.min(approvalContent, 72);
        int queueHeight = queuedRows.size() * 22;
        int minimumComposer = composer.minimumHeight();
        int budget = Math.max(available, gaps + 1 + minimumComposer + minimumApproval + queueHeight);
        scrolling(container, budget > available);
        int remaining = budget - gaps - 1 - queueHeight;
        int composerLimit = remaining - minimumApproval;
        if (composer.getHeight() > composerLimit || composer.getHeight() < minimumComposer) {
            composer.setAnimateLayout(false);
            composer.setHeight(Math.clamp(composer.getHeight(), minimumComposer, composerLimit));
            composer.setAnimateLayout(true);
        }
        int target = composer.preferredHeight(Math.min(composerLimit, Math.max(minimumComposer, budget / 2)));
        if (resized) composer.setAnimateLayout(false);
        composer.setHeight(target);
        if (resized) composer.setAnimateLayout(true);
        int composerHeight = composer.getHeight();
        int approvalHeight = approvalsBox.isVisible() ? Math.min(approvalContent, Math.min(Math.max(minimumApproval, Math.min(200, budget / 3)), remaining - composerHeight)) : 0;
        if (approvalsBox.isVisible()) approvalsBox.setHeight(approvalHeight);
        int transcriptHeight = budget - gaps - composerHeight - approvalHeight - queueHeight;
        transcript.setViewportHeight(transcriptHeight);
        empty.setHeight(Math.max(1, transcriptHeight));
    }

    private void layout() {
        if (closed) return;
        int top = Math.max(0, contentTop == null ? screen.header().headerSize + 5 : contentTop.getAsInt());
        int bottom = Math.max(0, bottomReserve == null ? 8 + screen.getTotalBottomSidePanelHeight() : bottomReserve.getAsInt());
        String stamp = top + ":" + bottom + ":" + screen.getHeight() + ":" + panel.container().getWidth() + ":"
                + approvalsBox.isVisible() + ":" + composer.getHeight() + ":" + composer.getTargetHeight() + ":" + page + ":" + details.revision();
        if (layoutStamp.equals(stamp)) return;
        layoutStamp = stamp;
        panel.y(top).height(Math.max(0, screen.getHeight() - top - bottom));
        panel.updateContainerBounds();
        panel.container().updateWidgetPositions();
    }

    @Override
    public void tick() {
        if (closed) return;
        boolean visible = assistant.showRegenButtons();
        attachToggle(visible);
        if (!visible) {
            gallery.close();
            directory.cancelSelection();
            controls.panelHidden();
            if (panel.isAvailable()) {
                panel.hideImmediately();
                composer.setFocused(false);
                toolbar.setFocused(false);
                hidePanelMenus();
                if (popup != null) {
                    popup.hideImmediately();
                    conversation();
                }
            }
            return;
        }
        if (!panel.isAvailable()) panel.collapsed(!assistant.expanded()).show();
        if (!screen.isSidePanelShown(panel)) {
            gallery.close();
            if (composer.isFocused()) composer.setFocused(false);
            modelPicker.dismiss();
        }
        if (!activated) {
            if (!screen.isSidePanelShown(panel) && !assistant.prepared()) return;
            activated = true;
            controls.activate(screen, this::refreshDetails);
            connection.activate(screen);
            directory.activate(screen);
        }
        assistant.refresh();
        String user = assistant.user();
        AgentThreadStore.Owner draftOwner = assistant.owner();
        if (!Objects.equals(displayedUser, user) || !Objects.equals(displayedOwner, draftOwner)) clearMentions();
        displayedUser = user;
        displayedOwner = draftOwner;
        AgentClient pollingService = assistant.service();
        AgentTargets.Availability availability = pollingService == null ? null : pollingService.targets().availability();
        boolean catalogReady = availability == null || availability.available();
        String catalogFailure = catalogReady ? "" : availability.detail();
        controls.tick();
        directory.tick(screen.isSidePanelShown(panel), page.equals("setup:Agents"));
        if (page.equals("Threads") && screen.isSidePanelShown(panel)) {
            threads.tick();
            if (threadsRevision != threads.revision()) {
                threadsRevision = threads.revision();
                details.bind("Threads", threads.rows());
            }
        }
        if (assistant.takeSetupRequest()) chooseAgent();
        if (setupDirty && page.startsWith("setup:" ) && !details.reviewing()) updateSetup();
        if (details.finished()) {
            popup = null;
            if (returnPage.startsWith("setup:")) setup(returnPage.substring(6));
            else if (!returnPage.isEmpty()) show(returnPage);
            else conversation();
        }
        if (popup != null && (assistant.service() != popupService || popupAuthority != null && !popupAuthority.current()
                || popupSession != null && popupService.session() != popupSession)) {
            popup.hideImmediately();
            popup = null;
            popupSession = null;
            popupAuthority = null;
            conversation();
        }
        AgentFocus sourceFocus = Objects.requireNonNullElse(focusSource.get(), AgentFocus.empty());
        long catalogRevision = assistant.catalog().snapshot().revision();
        AgentFocus next = focus;
        String targetsRevision = pollingService == null ? "" : pollingService.targets().snapshot().revision();
        boolean catalogChanged = focusCatalog != catalogRevision || !focusTargets.equals(targetsRevision);
        if (!sourceFocus.equals(rawFocus) || catalogChanged) {
            rawFocus = sourceFocus;
            focusCatalog = catalogRevision;
            focusTargets = targetsRevision;
            next = assistant.focus(sourceFocus);
        }
        if (!next.equals(focus) || catalogChanged) {
            focus = next;
            List<AgentComposer.Context> contexts = new ArrayList<>();
            AgentFocus server = assistant.serverFocus(focus.serverId());
            if (!server.kind().isBlank() && !focus.kind().equals("server")) {
                contexts.add(new AgentComposer.Context(server.key(), server.label(), server.icon() == null ? Identifier.icon("terminal.png") : server.icon(), server.serverId()));
            }
            contexts.add(new AgentComposer.Context(focus.key(), focus.label(), focus.icon() == null ? Identifier.icon(focusIcon(focus.kind())) : focus.icon(), focus.detail()));
            composer.contexts(contexts);
            toggle.setHint("Regen\n" + focus.label() + (focus.path().isEmpty() ? "" : "\n" + focus.path()));
            composer.refreshTags();
        }
        if (activePanel()) controls.backgroundFromPanel(focus.serverId(), page.isEmpty());
        else {
            directory.cancelSelection();
            controls.panelHidden();
        }
        connection.tick();
        AgentClient service = assistant.service();
        AgentThread activeSession = service == null ? null : service.session();
        AgentThread session = activeSession != null && ReSyncAgentScope.matches(focus.serverId(), activeSession.settings()) ? activeSession : null;
        AgentClient.History historyState = service == null ? null : service.historyState();
        boolean historyLoading = historyState != null && historyState.state() == AgentClient.HistoryState.LOADING;
        boolean historyReady = historyState == null || historyState.state() == AgentClient.HistoryState.READY;
        history.setActive(historyReady || historyLoading && service.conversationOwner() != null);
        newChat.setActive(historyReady && !controls.connectionPending());
        threadNewChat.setActive(newChat.isActive());
        threadNewChat.setVisible(page.equals("Threads"));
        if (!historyReady) modelPicker.dismiss();
        long now = System.nanoTime();
        if (service == null || !historyReady || !service.historyFailure().isBlank()) savingUntil = 0;
        else if (service.historyPending()) savingUntil = now + 500_000_000L;
        saving.setOpacity(now < savingUntil ? 1f : 0f);
        List<PopupRow> pendingApprovals = new ArrayList<>();
        if (session == activeSession) {
            pendingApprovals.addAll(controls.approvalRows());
            pendingApprovals.addAll(connection.approvalRows());
        }
        if (!pendingApprovals.equals(displayedApprovals)) {
            boolean arrived = !screen.isSidePanelShown(panel) && pendingApprovals.stream()
                    .filter(row -> row.id.startsWith("approval:") || row.id.startsWith("request:"))
                    .anyMatch(row -> !displayedApprovals.contains(row));
            displayedApprovals = List.copyOf(pendingApprovals);
            approvals.bind("Approve Agent Actions", displayedApprovals);
            if (arrived) {
                conversation();
                panel.expand();
                assistant.expanded(true);
            }
        }
        AgentThread.Snapshot snapshot = session == null ? null : session.snapshot();
        AgentProfile selectedProfile = service == null ? null : service.directory().snapshot().selectedProfile();
        AgentProfile profile = snapshot == null ? selectedProfile : snapshot.profile();
        AgentSettingsController.Replacement replacement = AgentSettingsController.replacement(service, snapshot);
        String upgrade = directory.updateHint(profile);
        updateAgent.setVisible(!upgrade.isEmpty());
        if (!upgrade.isEmpty()) {
            updateAgent.setHint(upgrade);
            updateAgent.setActive(directory.canUpdate());
        }
        agent.setHint(profile == null ? "Choose Agent" : "Choose Agent\n" + profile.title());
        String nextId = snapshot == null ? "" : snapshot.id();
        if (mentionAuthority != null && (!mentionAuthority.current() || service != mentionService || !nextId.equals(mentionSession))) clearMentions();
        boolean restricted = ReSyncAgentScope.restricted(focus.serverId());
        if (!restricted && historyReady) assistant.selected(nextId);
        composer.contextIdentity(new DraftContext(displayedOwner, nextId));
        boolean available = session == activeSession && (!restricted || session != null && service.targets().snapshot().server(focus.serverId()) != null);
        composer.setActive(historyReady && available);
        AgentPrompt nextDraft = available ? assistant.promptDraft(nextId) : AgentPrompt.EMPTY;
        if (!nextId.equals(sessionId) || !displayedDraft.equals(nextDraft)) {
            sessionId = nextId;
            syncing = true;
            displayedDraft = nextDraft;
            composer.setPrompt(nextDraft);
            syncing = false;
        }
        Map<String, AgentFocus> references = assistant.references(sessionId);
        if (!references.equals(displayedReferences)) {
            displayedReferences = references;
            composer.refreshTags();
        }
        if (catalogReady && composer.queryPrefix() != 0 && (completionCatalog != assistant.catalog().snapshot().revision()
                || !mentionRevision.equals(targetsRevision) || !fileScopeReferences.equals(references) || !fileScopeServer.equals(focus.serverId())
                || completionControls != (session == null ? -1 : session.controls().revision())
                || composer.queryPrefix() == '@' && completionResources != assistant.resourceReferences(fileServers, focus))) queryMentions(completionQuery);
        bindQueue(session);
        boolean showTranscript = page.isEmpty() && screen.isSidePanelShown(panel);
        if (showTranscript) {
            transcript.running(snapshot != null && snapshot.turn().pending());
            AgentThread.Transcript projection = session == null ? null : session.transcript();
            transcriptOwner = session;
            admittedTranscript = projection;
            transcript.history(session, nextId, projection);
            transcript.activity(snapshot != null && snapshot.turn().pending()
                    ? snapshot.turn().state() == AgentThread.TurnState.STARTING || snapshot.turn().startedAt() == 0 ? "Starting Up"
                    : snapshot.turn().state() == AgentThread.TurnState.CANCELLING ? "Stopping…"
                    : session != null && (!session.controls().permissions().isEmpty() || session.approvals().stream().anyMatch(value -> value.state().name().equals("PENDING")))
                    ? "Waiting For Approval" : "Working" : "", snapshot == null ? 0 : snapshot.turn().id(),
                    snapshot == null ? 0 : snapshot.turn().startedAt(), snapshot == null ? 0 : snapshot.turn().endedAt());
        } else if (transcriptOwner != null && transcriptOwner != session) {
            transcriptOwner = null;
            admittedTranscript = null;
            transcript.history(null, "", null);
        }
        boolean pending = snapshot != null && snapshot.turn().pending();
        actionOwner = session;
        actionTurn = snapshot == null ? null : snapshot.turn();
        AgentThread.SendMode defaultMode = connection.defaultSendMode();
        if (stopping != pending) {
            stopping = pending;
            send.setIcon(stopping ? "stop.png" : "start.png");
            send.setAccent(stopping ? ThemeManager.getAccent("danger") : ThemeManager.getDefaultAccent());
        }
        String shortcuts = defaultMode == AgentThread.SendMode.QUEUE ? "Enter To Queue. Ctrl + Enter To Steer. Shift + Enter For A New Line" : "Enter To Steer. Ctrl + Enter To Queue. Shift + Enter For A New Line";
        boolean confirming = submitting.contains(session);
        boolean opening = snapshot != null && snapshot.state() == AgentThread.State.CONNECTING && session.observedContext() == null;
        String action = pending ? snapshot.turn().state() == AgentThread.TurnState.CANCELLING ? "Stopping" : snapshot.turn().cancellable() ? "Stop" : "Starting"
                : confirming ? "Retry Original Send" : opening ? "Connecting" : "Send";
        send.setHint(action + "\n" + shortcuts);
        send.setActive(available && historyReady && catalogReady && snapshot != null && (snapshot.state() == AgentThread.State.READY || snapshot.state() == AgentThread.State.CONNECTING)
                && (pending ? snapshot.turn().cancellable() : replacement == null && (confirming || !opening && !composer.prompt().isBlank() && !composer.busy())));
        AgentConnectionPanel.FastMode fastMode = connection.fastMode();
        fast.setVisible(fastMode != AgentConnectionPanel.FastMode.UNAVAILABLE);
        fast.setSelected(fastMode == AgentConnectionPanel.FastMode.ON);
        if (!fast.isVisible() && fast.isFocused()) {
            actions.clearFocus();
            composer.focusEditor();
        }
        String nextAttention = !connection.attention().isEmpty() && !connection.attentionTab().equals("Approvals") ? connection.attentionTab() : "";
        String historyFailure = service == null ? "" : service.historyFailure();
        if (!historyFailure.equals(displayedHistoryFailure)) {
            displayedHistoryFailure = historyFailure;
            if (historyReady && !historyFailure.isBlank()) new Notification("Conversation Save Failed", historyFailure, Notification.Type.INFO);
        }
        String connectionFailure = controls.connectionFailure(service, selectedProfile);
        boolean connecting = controls.connectionPending() || replacement == null && snapshot != null && snapshot.state() == AgentThread.State.CONNECTING;
        boolean savedRecovery = replacement == null && snapshot != null && session.recoveryAvailable();
        String detail = service == null ? "The Agent Service Is Unavailable" : !catalogReady ? catalogFailure : historyState != null && !historyReady ? historyState.detail() : !historyFailure.isBlank() ? historyFailure
                : !connectionFailure.isBlank() ? connectionFailure : replacement != null ? replacement.detail : snapshot != null ? snapshot.detail() : profile != null ? profile.title() : "Choose An Agent To Begin";
        boolean requires = !catalogReady || !historyReady || !historyFailure.isBlank() || !nextAttention.isEmpty() || connecting
                || !connectionFailure.isBlank() || replacement != null || snapshot == null || snapshot.state() != AgentThread.State.READY;
        attention.setActive(service != null && !historyLoading && (!catalogReady ? availability.admission() == AgentServerRegistry.Admission.FAILED
                : !connecting || savedRecovery || !nextAttention.isEmpty()));
        String attentionAction = !catalogReady ? availability.admission() == AgentServerRegistry.Admission.FAILED ? "Retry Server Catalog" : "Loading Servers"
                : service == null ? "Agents Unavailable" : historyLoading ? "Loading Conversations" : !historyReady ? "Retry Loading" : !historyFailure.isBlank() ? "Retry Saving"
                : replacement != null && !connecting ? replacement.label : savedRecovery ? "Continue With Saved Context" : !nextAttention.isEmpty() ? "Sign In" : connecting ? "Connecting"
                : snapshot == null && selectedProfile == null ? "Choose Agent" : snapshot != null && snapshot.state() == AgentThread.State.DISCONNECTED && connectionFailure.isBlank() ? "Reconnect" : "Retry Connection";
        attention.setIcon(!attention.isActive() ? LOADING : Identifier.icon(replacement != null ? replacement.icon : !nextAttention.isEmpty() ? "person.png"
                : savedRecovery ? "history.png" : snapshot == null && selectedProfile == null ? "search.png" : "reload.png"));
        attention.setHint(detail.isBlank() || attentionAction.equals(detail) ? attentionAction : attentionAction + "\n" + detail);
        if (!nextAttention.equals(attentionStamp)) {
            attentionStamp = nextAttention;
            if (!nextAttention.isEmpty()) { panel.expand(); assistant.expanded(true); }
        }
        boolean chatting = page.isEmpty();
        if (!chatting) modelPicker.dismiss();
        boolean historyEmpty = transcript.empty();
        transcript.setVisible(showTranscript && !historyEmpty);
        empty.setVisible(chatting && historyEmpty);
        String provider = session != null && !session.controls().identity().title().isBlank() ? session.controls().identity().title() : profile == null ? "" : profile.title();
        String providerLine = provider.isBlank() ? "" : "\n" + provider;
        String emptyStatus = !catalogReady ? "Regen\n" + catalogFailure : historyLoading ? "Regen\nLoading Conversations"
                : snapshot == null ? provider.isBlank() ? "Regen" : "Regen | " + provider
                : switch (snapshot.state()) {
                    case CONNECTING -> "Connecting" + providerLine;
                    case FAILED -> "Connection Failed" + providerLine;
                    default -> provider.isBlank() ? "Regen" : "Regen | " + provider;
                };
        if (!emptyStatus.equals(emptyMessage.getMessage())) {
            emptyMessage.setMessage(emptyStatus);
            empty.updateWidgetPositions();
        }
        approvalsBox.setVisible(chatting && !displayedApprovals.isEmpty());
        composer.setVisible(chatting);
        queuedRows.values().forEach(row -> { if (row.widget.isVisible() != chatting) row.widget.setVisible(chatting); });
        if (choices.isVisible() != chatting) choices.setVisible(chatting);
        boolean recovering = replacement == null && session != null && controls.recovering(session) && historyReady && catalogReady && historyFailure.isBlank()
                && connectionFailure.isBlank() && nextAttention.isBlank() && !savedRecovery;
        attention.setVisible(chatting && requires && !recovering);
        if (navigation.isVisible() == chatting) navigation.setVisible(!chatting);
        boolean setup = page.startsWith("setup:") && !page.equals("setup:Integrations");
        section.setVisible(!chatting && !setup && !page.equals("review") && !page.equals("Threads"));
        section.setHint("Settings\n" + (page.equals("setup:Integrations") ? "Integrations" : page));
        browse.setVisible(setup);
        refresh.setVisible(page.equals("setup:Agents") || page.equals("setup:Navigation"));
        if (!chatting) details.tick();
        approvals.tick();
        if (approvals.revision() != approvalsRevision) {
            approvalsRevision = approvals.revision();
            if (approvals.widgets().isEmpty()) approvalsBox.resetScroll();
            approvalsBox.replaceWidgetsFromIndex(0, approvals.widgets(), false);
        }
        mountWidgets();
        allocate(panel.container());
        layout();
        if (filePopup != null && (!filePopup.isVisible() || !fileCurrent.getAsBoolean())) closeFilePopup();
        gallery.tick();
    }

    private void mountWidgets() {
        List<AnimatedWidget> next;
        if (page.isEmpty()) {
            next = new ArrayList<>(List.of(transcript, empty, approvalsBox));
            queuedRows.values().forEach(row -> next.add(row.widget));
            next.add(composer);
        } else next = details.widgets();
        boolean reset = details.takeReset();
        if (!next.equals(mounted)) {
            boolean switched = page.isEmpty() != mounted.contains(composer);
            mounted = List.copyOf(next);
            panel.container().replaceWidgetsFromIndex(0, mounted, false);
            reset |= switched;
            layoutStamp = "";
        }
        if (reset) {
            compactScrolling = !page.isEmpty();
            panel.container().scrolling(compactScrolling);
            panel.container().resetScroll();
        }
    }

    private static String focusIcon(String kind) {
        return switch (kind) {
            case "file" -> "file.png";
            case "folder" -> "folder.png";
            case "player" -> "steve.png";
            case "resync" -> "ReSync.png";
            case "server" -> "terminal.png";
            default -> "server.png";
        };
    }

    private void focusComposer(Widget value) {
        if (value != null) {
            choices.setFocused(false);
            navigation.setFocused(false);
        }
        if (value != null || screen.getFocusedWidget() == composer) screen.setFocusedWidget(value);
    }

    private boolean canPickModel() {
        if (closed || !assistant.showRegenButtons() || !page.isEmpty() || !screen.isSidePanelShown(panel)) return false;
        AgentClient owner = assistant.service();
        return owner != null && owner.historyState().state() == AgentClient.HistoryState.READY;
    }

    private boolean activePanel() {
        ScreenManager manager = ScreenManager.getInstance();
        return !closed && screen.isSidePanelShown(panel) && manager.isScreenActive(screen) && manager.windowFocused();
    }

    private boolean directoryAction(AnimatedWidget row) {
        boolean setup = page.startsWith("setup:") || page.equals("review") && popup != null && popup.isVisible();
        return setup && activePanel() && row.isVisible() && row.isActive() && mounted.contains(row) && details.widgets().contains(row);
    }

    private void hidePanelMenus() {
        modelPicker.dismiss();
        screen.hideContextMenu(settingsMenu);
        screen.hideContextMenu(agentsMenu);
        screen.hideContextMenu(attachmentsMenu);
    }

    private void compose(String value) {
        displayedDraft = displayedDraft.withText(value);
        assistant.draft(sessionId, displayedDraft);
        composer.setPrompt(displayedDraft);
    }

    private void sendOrStop() {
        AgentClient service = assistant.service();
        AgentThread session = service == null ? null : service.session();
        if (session == null) {
            if (service != null && !service.targets().ready()) return;
            chooseAgent();
            return;
        }
        assistant.refresh();
        AgentThread.Snapshot snapshot = session.snapshot();
        if (service != assistant.service() || session != service.session() || session != actionOwner || actionTurn == null
                || !snapshot.id().equals(sessionId) || snapshot.turn().id() != actionTurn.id() || snapshot.turn().generation() != actionTurn.generation()
                || !Objects.equals(displayedUser, assistant.user()) || !Objects.equals(displayedOwner, assistant.owner()) || snapshot.turn().pending() != stopping) return;
        if (!snapshot.turn().pending()) { submit(false); return; }
        try { session.cancelPrompt(snapshot.turn().id(), snapshot.turn().generation()); }
        catch (RuntimeException unavailable) {
            new Notification.Builder().message("Agent Action Failed").description(Objects.requireNonNullElse(unavailable.getMessage(), "The Conversation Is Unavailable")).type(Notification.Type.INFO).cause(unavailable).build();
        }
    }

    private void submit(boolean alternate) {
        AgentClient service = assistant.service();
        if (service != null && (!service.targets().ready() || service.historyState().state() != AgentClient.HistoryState.READY)) return;
        AgentThread session = service == null ? null : service.session();
        if (session == null) { chooseAgent(); return; }
        assistant.refresh();
        if (service != assistant.service() || session != service.session() || !session.snapshot().id().equals(sessionId)
                || !Objects.equals(displayedUser, assistant.user()) || !Objects.equals(displayedOwner, assistant.owner())
                || !displayedDraft.equals(assistant.promptDraft(sessionId)) || composer.busy()) return;
        if (AgentSettingsController.replacement(service, session.snapshot()) != null) return;
        if (submitting.contains(session)) { session.confirmSubmission(); return; }
        AgentPrompt value = composer.prompt();
        if (value.isBlank() || !value.equals(displayedDraft)) return;
        AgentContext origin;
        try { origin = session.context(); }
        catch (RuntimeException unavailable) { return; }
        if (!origin.userId().equals(displayedUser) || session.snapshot().state() != AgentThread.State.READY
                && session.snapshot().state() != AgentThread.State.CONNECTING) return;
        AgentFocus captured = assistant.focus(focusSource.get());
        if (!captured.serverId().equals(focus.serverId()) || !ReSyncAgentScope.matches(captured.serverId(), session.settings())) return;
        if (ReSyncAgentScope.restricted(captured.serverId()) && (origin.targets().size() != 1 || origin.target(captured.serverId()) == null
                || service.targets().snapshot().server(captured.serverId()) == null
                || assistant.references(sessionId).values().stream().anyMatch(item -> !item.kind().equals("resync") || !captured.serverId().equals(item.serverId())))) return;
        AgentThread.SendMode mode = connection.defaultSendMode();
        if (alternate) mode = mode == AgentThread.SendMode.STEER ? AgentThread.SendMode.QUEUE : AgentThread.SendMode.STEER;
        String threadId = sessionId;
        AgentThreadStore.Owner owner = displayedOwner;
        StringBuilder kept = new StringBuilder();
        assistant.references(threadId).forEach((token, reference) -> {
            if ((reference.kind().equals("server") || reference.kind().equals("instance")) && value.text().contains(token)) kept.append(token).append(' ');
        });
        AgentPrompt remaining = kept.isEmpty() ? AgentPrompt.EMPTY : AgentPrompt.text(kept.toString());
        try {
            AgentThread.Submission submission = session.submit(value, assistant.reference(sessionId, captured, origin), session.submissionContext(origin), mode,
                    captured.serverId());
            submitting.add(session);
            submission.admission().whenComplete((ignored, rejection) -> ScreenManager.getInstance().execute(() -> {
                submitting.remove(session);
                if (service != assistant.service() || !Objects.equals(owner, assistant.owner()) || !origin.userId().equals(assistant.user())
                        || !service.sessions().contains(session)) return;
                if (rejection != null) {
                    if (!closed) messageNotSent(rejection);
                    return;
                }
                assistant.queued(session, submission.id(), origin, value);
                boolean sameDraft = value.equals(assistant.promptDraft(threadId));
                if (sameDraft) assistant.draft(threadId, remaining);
                if (closed || service.session() != session || !sessionId.equals(threadId)) return;
                if (sameDraft && value.equals(displayedDraft)) {
                    displayedDraft = remaining;
                    composer.setPrompt(remaining);
                }
                transcript.latest();
            }));
        } catch (RuntimeException unavailable) {
            messageNotSent(unavailable);
        }
    }

    private static void messageNotSent(Throwable failure) {
        new Notification.Builder().message("Message Not Sent").description(Objects.requireNonNullElse(failure.getMessage(), "The Conversation Is Unavailable")).type(Notification.Type.INFO).cause(failure).build();
    }

    private void bindQueue(AgentThread owner) {
        AgentThread.Queue snapshot = owner == null ? null : owner.queue();
        if (queueOwner == owner && displayedQueue == snapshot) return;
        if (queueOwner != owner) {
            queuedRows.values().forEach(row -> WidgetCleanup.cleanup(row.widget));
            queuedRows.clear();
        }
        queueOwner = owner;
        displayedQueue = snapshot;
        Map<Long, QueuedRow> next = new LinkedHashMap<>();
        if (snapshot != null) for (AgentThread.QueuedMessage value : snapshot.messages()) {
            if (owner.startupMessage(value.id())) continue;
            QueuedRow row = queuedRows.get(value.id());
            if (row == null) row = new QueuedRow(owner, value);
            else row.bind(value);
            next.put(value.id(), row);
        }
        queuedRows.forEach((id, row) -> { if (next.get(id) != row) WidgetCleanup.cleanup(row.widget); });
        queuedRows.clear();
        queuedRows.putAll(next);
        queuedRows.values().forEach(row -> { if (row.widget.isVisible() != page.isEmpty()) row.widget.setVisible(page.isEmpty()); });
        layoutStamp = "";
    }

    private final class QueuedRow {
        private final AgentThread owner;
        private final MountableButtonWidget widget;
        private final IconButton undo;
        private AgentThread.QueuedMessage value;
        private QueuedRow(AgentThread owner, AgentThread.QueuedMessage value) {
            this.owner = owner;
            undo = new IconButton.Builder().imagePath("goback.png").iconSize(16).hint("Edit Queued Message").onClick(this::undo).size(18, 18)
                    .flat(true).animateLayout(false).animateElevation(false).roundedCorners(false).entranceAnimation(false).build();
            IconButton delete = new IconButton.Builder().imagePath("delete.png").iconSize(16).hint("Delete Queued Message").onClick(this::delete).size(18, 18)
                    .flat(true).animateLayout(false).animateElevation(false).roundedCorners(false).entranceAnimation(false).build();
            undo.setCollaborationEnabled(false);
            delete.setCollaborationEnabled(false);
            widget = new MountableButtonWidget.Builder("").onClick(this::undo).addWidget(undo).addWidget(delete).headerPadding(4).mountedGap(3).flat(false).entranceAnimation(false).build();
            widget.setHeight(22);
            widget.setRoundedCorners(false);
            widget.setAnimateLayout(false);
            widget.setAnimateElevation(false);
            widget.setCollaborationEnabled(false);
            bind(value);
        }
        private void bind(AgentThread.QueuedMessage value) {
            if (value.equals(this.value)) return;
            this.value = value;
            int files = value.payload().attachments().size();
            String body = value.payload().text().replaceAll("@\\{([^{}|]+)\\|[^{}]+}", "@$1").strip();
            String text = files == 0 ? body : (body.isEmpty() ? "" : body + " · ") + files + (files == 1 ? " File" : " Files");
            String state = switch (value.state()) {
                case WAITING -> "Queued";
                case FAILED -> "Queue Failed";
            };
            widget.setName(state + " · " + text.replace('\n', ' ').replace('\r', ' '));
            widget.setDescription(null);
            widget.setHint(text + "\n" + state + (value.detail().isBlank() ? "" : " · " + value.detail()));
            undo.setActive(true);
        }
        private boolean current() { return !closed && assistant.service() != null && assistant.service().session() == owner && owner == queueOwner && queuedRows.get(value.id()) == this; }
        private void undo() {
            if (!current()) return;
            AgentThread.QueuedMessage latest = owner.queue().messages().stream().filter(item -> item.id() == value.id()).findFirst().orElse(null);
            if (latest == null) return;
            try {
                if (composer.busy()) return;
                AgentPrompt prompt = assistant.undoQueuedPrompt(owner, latest.id());
                displayedDraft = prompt;
                displayedReferences = assistant.references(sessionId);
                composer.restoreQueuedPrompt(prompt);
                composer.refreshTags();
                bindQueue(owner);
            } catch (RuntimeException unavailable) {
                new Notification.Builder().message("Queued Message Not Restored").description(Objects.requireNonNullElse(unavailable.getMessage(), "The Message Is No Longer Queued")).type(Notification.Type.INFO).cause(unavailable).build();
                return;
            }
            composer.focusEditor();
        }
        private void delete() {
            if (!current()) return;
            try {
                owner.deleteQueued(value.id());
                assistant.forgetQueued(owner, value.id());
            } catch (RuntimeException unavailable) {
                new Notification.Builder().message("Queued Message Not Removed").description(Objects.requireNonNullElse(unavailable.getMessage(), "The Conversation Is Unavailable")).type(Notification.Type.INFO).cause(unavailable).build();
            }
        }
    }

    private void replaceChat(AgentSettingsController.Replacement replacement) {
        if (replacement == AgentSettingsController.Replacement.NEW_CHAT) newChat();
        else chooseAgent();
    }

    private void newChat() {
        if (!activePanel()) return;
        AgentClient owner = assistant.service();
        AgentProfile selected = owner == null ? null : owner.directory().snapshot().selectedProfile();
        if (selected == null) { chooseAgent(); return; }
        modelPicker.dismiss();
        profileSelected(selected, true);
    }

    private void chooseAgent() {
        if (closed || !assistant.showRegenButtons()) return;
        if (assistant.service() == null) {
            new Notification("Agents Unavailable", "The Agent Service Is Unavailable", Notification.Type.INFO);
            return;
        }
        setup("Agents");
    }

    private void directoryManual() { directory.manual(); }
    private void directoryRefresh() { directory.refreshSources(); }
    private void instructions() { directory.instructions(); }

    private void setup(String id) {
        if (closed || !assistant.showRegenButtons()) return;
        directory.cancelSelection();
        page = "setup:" + (id.equals("Registry") || id.equals("Home") ? "Agents" : id);
        popup = null;
        updateSetup();
        panel.expand();
        layoutStamp = "";
        tick();
    }

    private void profileSelected(AgentProfile profile, boolean newChat) {
        if (!activePanel() || !assistant.showRegenButtons()) return;
        AgentClient owner = assistant.service();
        if (owner == null || !profile.equals(owner.directory().snapshot().selectedProfile())) return;
        conversation();
        controls.profileSelectedFromPanel(profile, newChat);
        tick();
    }

    private void sessionSelected() {
        controls.sessionSelectedFromPanel();
        conversation();
        tick();
    }

    private void updateSetup() {
        setupDirty = false;
        String id = page.substring(6);
        List<PopupRow> rows = new ArrayList<>();
        if (id.equals("Agents")) {
            rows.addAll(directory.choices());
            for (PopupRow row : rows) row.visible = directory.matches(row);
        } else {
            for (AgentForm section : directory.sections().getOrDefault(id, List.of())) rows.addAll(section.getRows());
        }
        details.bind(id.equals("Navigation") ? "Saved Agents" : id.equals("Profiles") ? "Agent Settings" : id.equals("Integrations") ? "Integrations" : "Choose Agent", rows);
    }

    private void conversation() {
        directory.cancelSelection();
        toolbar.setFocused(false);
        choices.setFocused(false);
        navigation.setFocused(false);
        page = "";
        popup = null;
        popupSession = null;
        popupAuthority = null;
        details.retire();
        layoutStamp = "";
        ScreenManager.getInstance().execute(() -> {
            if (!closed && page.isEmpty() && screen.isSidePanelShown(panel)) composer.focusEditor();
        });
    }

    private void refreshDetails() {
        layoutStamp = "";
        if (!page.isEmpty() && !page.startsWith("setup:") && !details.reviewing()) bindSections(page);
    }

    private void openAttention() {
        AgentClient service = assistant.service();
        if (service != null && !service.targets().availability().available()) {
            if (service.targets().admission() == AgentServerRegistry.Admission.FAILED) service.targets().retryAdmission();
            return;
        }
        if (service == null) return;
        if (service.historyState().state() == AgentClient.HistoryState.FAILED) { service.reloadHistory(); return; }
        if (service.historyLoading()) return;
        if (!service.historyFailure().isBlank()) { service.saveHistory(); return; }
        AgentThread owner = service.session();
        if (owner != null) {
            AgentThread.Snapshot captured = owner.snapshot();
            AgentSettingsController.Replacement replacement = AgentSettingsController.replacement(service, captured);
            if (replacement != null) {
                if (!controls.connectionPending()) replaceChat(replacement);
                return;
            }
            if (owner.recoveryAvailable()) {
                try { service.continueWithSavedContext(owner, captured.generation()); }
                catch (RuntimeException unavailable) { new Notification.Builder().message("Conversation Not Continued").description(Objects.requireNonNullElse(unavailable.getMessage(), "Reconnect To Continue"))
                        .type(Notification.Type.INFO).cause(unavailable).build(); }
                return;
            }
        }
        if (!attentionStamp.isEmpty()) { show(attentionStamp); return; }
        if (controls.connectionPending() || owner != null && owner.snapshot().state() == AgentThread.State.CONNECTING) return;
        if (owner == null && service.directory().snapshot().selectedProfile() == null) { chooseAgent(); return; }
        controls.retryFromPanel(focus.serverId());
    }

    private void toggleFastMode() {
        connection.toggleFastMode();
        ScreenManager.getInstance().execute(() -> {
            if (closed || !page.isEmpty() || !fast.isFocused()) return;
            actions.clearFocus();
            composer.focusEditor();
        });
    }

    private void settingsMenu() {
        if (!closed) screen.showContextMenu(section.getX(), section.getY() + section.getHeight() + 5, settingsMenu);
    }

    private void agentsMenu() {
        if (!closed) screen.showContextMenu(browse.getX(), browse.getY() + browse.getHeight() + 5, agentsMenu);
    }

    private void more() { show("Connection"); }

    private void show(String id) {
        if (closed || !assistant.showRegenButtons()) return;
        directory.cancelSelection();
        modelPicker.dismiss();
        page = id;
        popup = null;
        bindSections(id);
        panel.expand();
        layoutStamp = "";
        if (id.equals("Threads")) tick();
    }

    private void bindSections(String id) {
        controls.requestSection(id);
        if (id.equals("Threads")) {
            threads.tick();
            threadsRevision = threads.revision();
            details.bind("Threads", threads.rows());
            return;
        }
        List<PopupRow> rows = new ArrayList<>();
        for (AgentForm section : sections.getOrDefault(id, List.of())) rows.addAll(section.getRows());
        details.bind(id, rows);
    }

    private void displaySetup(AgentForm value) { present(value, false); }
    private void display(AgentForm value) { present(value, true); }

    private void present(AgentForm value, boolean sessionOwned) {
        if (closed || !assistant.showRegenButtons()) return;
        if (popup != null && popup != value) popup.hide();
        AgentClient service = assistant.service();
        popupService = service;
        popupSession = !sessionOwned || service == null ? null : service.session();
        popupAuthority = null;
        if (!sessionOwned && service != null) {
            try { popupAuthority = assistant.origin(); } catch (RuntimeException unavailable) { return; }
        }
        if (popupSession != null) {
            try {
                AuthorityFence.Stamp origin = popupSession.context().authority();
                popupAuthority = origin.fence().visibility(origin);
            } catch (RuntimeException unavailable) { popupSession = null; return; }
        }
        if (!page.equals("review")) returnPage = page;
        directory.cancelSelection();
        modelPicker.dismiss();
        page = "review";
        popup = value;
        details.bind(value);
        panel.expand();
        layoutStamp = "";
    }

    private List<StartQueryWidget.Tag> tags(String value) {
        List<StartQueryWidget.Tag> result = new ArrayList<>();
        assistant.references(sessionId).forEach((token, reference) -> {
            int index = value.indexOf(token);
            while (index >= 0) {
                int end = index + token.length();
                if ((index == 0 || Character.isWhitespace(value.charAt(index - 1))) && (end == value.length() || Character.isWhitespace(value.charAt(end)))) {
                    result.add(new StartQueryWidget.Tag(index, end, token, reference.icon() == null ? Identifier.icon(reference.kind().equals("folder") ? "folder.png" : reference.kind().equals("file") ? "file.png" : "server.png") : reference.icon(), reference.label() + "\n" + reference.detail()));
                }
                index = value.indexOf(token, end);
            }
        });
        return result;
    }

    private void attachments() {
        if (closed) return;
        screen.showContextMenu(composer.getX() + 7, composer.getY() + composer.getHeight() - 29, attachmentsMenu);
    }

    private void mention() {
        if (closed) return;
        composer.focusEditor();
        composer.insertEditableText("@");
    }

    private void clearMentions() {
        mentionChoices = Map.of();
        contextChoices = Map.of();
        completionResources = List.of();
        commandChoices = Map.of();
        completionCatalog = assistant.catalog().snapshot().revision();
        mentionAuthority = null;
        mentionService = null;
        mentionSession = "";
        mentionRevision = "";
        composer.suggestions(List.of());
    }

    private void queryMentions(String query) {
        completionQuery = query;
        if (closed || composer.queryPrefix() == 0) { clearMentions(); return; }
        AgentClient service = assistant.service();
        AgentThread owner = service == null ? null : service.session();
        AuthorityFence.VisibilityStamp authority;
        try { authority = assistant.origin(); }
        catch (RuntimeException unavailable) { clearMentions(); return; }
        mentionAuthority = authority;
        mentionService = service;
        mentionSession = sessionId;
        mentionRevision = service == null ? "" : service.targets().snapshot().revision();
        completionControls = owner == null ? -1 : owner.controls().revision();
        List<AgentComposer.Suggestion> suggestions = new ArrayList<>();
        Map<String, AgentFocus> choices = new LinkedHashMap<>();
        Map<String, StartEntry> entries = new LinkedHashMap<>();
        Map<String, AgentControls.Command> commands = new LinkedHashMap<>();
        if (composer.queryPrefix() == '/') {
            String filter = query.toLowerCase(Locale.ROOT);
            for (AgentControls.Command command : connection.commands()) {
                if (!(command.name() + " " + command.description()).toLowerCase(Locale.ROOT).contains(filter)) continue;
                String id = "command:" + command.name();
                commands.put(id, command);
                suggestions.add(new AgentComposer.Suggestion(id, command.name().startsWith("/") ? command.name() : "/" + command.name(), command.description() + (command.inputHint().isBlank() ? "" : "\n" + command.inputHint()), Identifier.icon("terminal.png")));
                if (suggestions.size() == 8) break;
            }
        } else {
            ContextQuery requested = contextQuery(query);
            StartCatalog catalog = assistant.catalog();
            List<String> scopes = fileScopes();
            boolean restricted = ReSyncAgentScope.restricted(focus.serverId());
            if (!restricted) catalog.requestSearch(new StartMenuWidget.Search(requested.query(), List.of(), requested.category(), requested.provider(), true, scopes));
            completionResources = assistant.resourceReferences(fileServers, focus);
            List<AgentFocus> local = new ArrayList<>();
            local.add(focus);
            if (!restricted) local.addAll(referencesSource.get());
            local.addAll(completionResources);
            String filter = requested.query().toLowerCase(Locale.ROOT);
            for (AgentFocus value : local) {
                if (value.kind().equals("resync") && (value.resourceType().isBlank() || value.resourceId().isBlank()
                        || service.targets().snapshot().server(value.serverId()) == null)) continue;
                if (value.kind().isBlank() || !(value.label() + " " + value.detail() + " " + value.resourceType()).toLowerCase(Locale.ROOT).contains(filter)) continue;
                if (!value.serverId().isBlank() && !fileServers.contains(value.serverId())) continue;
                if (requested.category() != null && !(requested.category() == StartEntry.Category.FILES && (value.kind().equals("file") || value.kind().equals("folder")))
                        && !(requested.category() == StartEntry.Category.RESOURCES && value.kind().equals("resync"))) continue;
                if (choices.values().stream().anyMatch(existing -> existing.key().equals(value.key()))) continue;
                String id = "open:" + value.key();
                choices.put(id, value);
                suggestions.add(new AgentComposer.Suggestion(id, value.label(), value.detail(), value.icon() == null ? Identifier.icon(focusIcon(value.kind())) : value.icon()));
                if (suggestions.size() == 8) break;
            }
            if (!restricted && suggestions.size() < 8) {
                for (StartEntry entry : catalog.search(requested.query(), requested.category() == null ? Set.of() : Set.of(requested.category()), List.of(), true, scopes, 16)) {
                    try {
                        AgentFocus value = AgentFocus.from(entry);
                        if (choices.values().stream().anyMatch(existing -> existing.key().equals(value.key()))) continue;
                        choices.put(entry.id(), value);
                        entries.put(entry.id(), entry);
                        suggestions.add(new AgentComposer.Suggestion(entry.id(), entry.title(), entry.detail(), entry.icon()));
                        if (suggestions.size() == 8) break;
                    } catch (IllegalArgumentException invalid) { }
                }
            }
        }
        completionCatalog = assistant.catalog().snapshot().revision();
        mentionChoices = Map.copyOf(choices);
        contextChoices = Map.copyOf(entries);
        commandChoices = Map.copyOf(commands);
        composer.suggestions(suggestions);
        layoutStamp = "";
    }

    private List<String> fileScopes() {
        StartCatalog.Snapshot catalog = assistant.catalog().snapshot();
        Map<String, AgentFocus> references = assistant.references(sessionId);
        if (fileScopeCatalog == catalog.revision() && fileScopeServer.equals(focus.serverId()) && fileScopeReferences.equals(references)) return fileScopes;
        Set<String> servers = new LinkedHashSet<>();
        if (!focus.serverId().isBlank()) servers.add(focus.serverId());
        if (!ReSyncAgentScope.restricted(focus.serverId())) references.values().stream().map(AgentFocus::serverId).filter(value -> !value.isBlank()).forEach(servers::add);
        Set<String> scopes = new LinkedHashSet<>();
        for (StartEntry entry : catalog.entries()) {
            if (entry.selection() != null && servers.contains(entry.selection().facts().get("serverId")) && !entry.scopeId().isBlank()) scopes.add(entry.scopeId());
        }
        fileScopeCatalog = catalog.revision();
        fileScopeServer = focus.serverId();
        fileScopeReferences = references;
        fileServers = Set.copyOf(servers);
        fileScopes = List.copyOf(scopes);
        return fileScopes;
    }

    private ContextQuery contextQuery(String value) {
        if (!value.startsWith("#")) return new ContextQuery(value, null, "");
        int separator = value.indexOf(':');
        String token = separator < 0 ? value : value.substring(0, separator);
        StartEntry.Category category = token.equalsIgnoreCase("#resync") ? StartEntry.Category.RESOURCES : StartCatalog.parseCategory(token);
        return category == null ? new ContextQuery(value, null, "") : new ContextQuery(separator < 0 ? "" : value.substring(separator + 1), category, "");
    }

    private void chooseMention(String id) {
        AgentClient service = assistant.service();
        if (closed || service != mentionService || !sessionId.equals(mentionSession) || mentionAuthority == null || !mentionAuthority.current()) return;
        if (composer.queryPrefix() == '/') {
            AgentControls.Command command = commandChoices.get(id);
            AgentThread owner = service == null ? null : service.session();
            if (command == null || owner == null || owner.controls().revision() != completionControls || !connection.commands().contains(command)) return;
            composer.insertCommand(command.name());
        } else {
            AgentFocus value = mentionChoices.get(id);
            if (value == null || service == null) return;
            StartEntry selected = contextChoices.get(id);
            StartCatalog.Prepared current = assistant.catalog().snapshot().byId().get(id);
            List<String> scopes = fileScopes();
            if (value.kind().equals("resync") && (service.targets().snapshot().server(value.serverId()) == null
                    || completionResources != assistant.resourceReferences(fileServers, focus)
                    || !fileServers.contains(value.serverId()) || !value.key().equals(assistant.focus(focusSource.get()).key())
                    && completionResources.stream().noneMatch(resource -> resource.key().equals(value.key())))) { queryMentions(completionQuery); return; }
            if ((value.kind().equals("file") || value.kind().equals("folder"))
                    && (selected == null ? !fileServers.contains(value.serverId()) : !scopes.contains(selected.scopeId()))) { queryMentions(completionQuery); return; }
            if (selected != null && (current == null || !selected.equals(current.entry()))
                    || !service.targets().snapshot().revision().equals(mentionRevision)) { queryMentions(completionQuery); return; }
            try {
                String token = assistant.mention(sessionId, value);
                if (!composer.insertMention(token)) assistant.draft(sessionId, displayedDraft);
            } catch (RuntimeException unavailable) {
                new Notification.Builder().message("Context Not Added").description(Objects.requireNonNullElse(unavailable.getMessage(), "The Context Is Unavailable")).type(Notification.Type.INFO).cause(unavailable).build();
            }
        }
        layoutStamp = "";
    }

    private boolean galleryCurrent() {
        return !closed && page.isEmpty() && screen.isSidePanelShown(panel) && Objects.equals(displayedOwner, assistant.owner());
    }

    private boolean projectionCurrent() {
        if (closed) return false;
        AgentClient service = assistant.service();
        AgentThread owner = service == null ? null : service.session();
        return owner != null && owner == transcriptOwner && admittedTranscript != null && owner.transcriptCurrent(admittedTranscript)
                && transcript.matches(admittedTranscript.sessionId(), admittedTranscript.updates());
    }

    private void reviewImage(String value) { reviewLink(value, true); }

    private void reviewLink(String value) { reviewLink(value, false); }

    private void reviewLink(String value, boolean image) {
        if (!projectionCurrent() || value == null || value.isBlank()) return;
        AgentThread original = transcriptOwner;
        AuthorityFence.VisibilityStamp access;
        try {
            AuthorityFence.Stamp origin = original.context().authority();
            access = origin.fence().visibility(origin);
        } catch (RuntimeException unavailable) { return; }
        BooleanSupplier current = () -> !closed && access.current() && transcriptOwner == original
                && assistant.service() != null && assistant.service().session() == original;
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException invalid) { uri = null; }
        if (uri != null && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null && uri.getRawUserInfo() == null) {
            if (image || !AgentLocalFile.mime(uri.getPath()).isEmpty()) {
                String path = uri.getPath();
                gallery.openUrl(path.isBlank() ? uri.getHost() : path.substring(path.lastIndexOf('/') + 1), value, current);
                return;
            }
            display(new AgentForm.Builder("Open External Link")
                    .addRow("url", "", new MountableButtonWidget.Builder(value).description("This Link Was Supplied By The Agent")
                            .addWidget(icon("external.png", "Open Link", () -> {
                                if (current.getAsBoolean()) ScreenManager.getInstance().hostActions().openBrowser(value);
                            })).build())
                    .build());
            return;
        }
        AgentLocalFile file = AgentLocalFile.resolve(value, AgentLocalFile.workspace(original));
        if (file == null) {
            new Notification("Link Unavailable", "Choose A Local File Or A Web Link", Notification.Type.INFO);
            return;
        }
        closeFilePopup();
        if (image || file.image()) {
            gallery.open(file.name(), file.mime(), file::bytes, current);
            return;
        }
        String detail = file.line() > 0 ? "Line " + file.line() : "This Path Was Supplied By The Agent";
        MountableButtonWidget path = new MountableButtonWidget.Builder(file.path()).description(detail).iconPath(file.icon()).build();
        path.setHint(file.path());
        fileCurrent = () -> galleryCurrent() && current.getAsBoolean();
        filePopup = new PopupWidget.Builder("Open Local File").width(Math.min(390, screen.width - 12)).setAntiOutOfBound(true)
                .addRow(new PopupRow.Builder("", path).minHeight(30).build())
                .addRow(new PopupRow.Builder("", new MountableButtonWidget.Builder("Open").iconPath(file.icon())
                        .description(file.folder() ? "Browse Folder" : "Open In Remotely")
                        .onClick(() -> {
                            closeFilePopup();
                            file.open(screen, false, current);
                        }).build()).minHeight(30).build())
                .addRow(new PopupRow.Builder("", new MountableButtonWidget.Builder("Reveal In Explorer").iconPath("explorer.png")
                        .description("Show The Location On This Device").onClick(() -> {
                            closeFilePopup();
                            file.open(screen, true, current);
                        }).build()).minHeight(30).build())
                .build().setOwnerScreen(screen);
        filePopup.setCollaborationEnabled(false);
        filePopup.setX((screen.width - filePopup.getWidth()) / 2);
        filePopup.setY((screen.height - filePopup.getHeight()) / 2);
        filePopup.show();
    }

    private void closeFilePopup() {
        if (filePopup == null) return;
        filePopup.hideImmediately();
        filePopup = null;
        fileCurrent = null;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        closeFilePopup();
        gallery.cleanup();
        toggle.setActive(false);
        screen.header().remove(toggle);
        screen.removeSidePanel(panel);
        if (popup != null) popup.hideImmediately();
        controls.cleanup();
        connection.close();
        directory.close();
        details.retire();
        approvals.retire();
        approvalsBox.replaceWidgetsFromIndex(0, List.of(), false);
        transcript.cleanup();
        hidePanelMenus();
        composer.cleanup();
        toolbar.cleanup();
        queuedRows.values().forEach(row -> WidgetCleanup.cleanup(row.widget));
        queuedRows.clear();
        threads.close();
        assistant.detached(screen);
    }
}
