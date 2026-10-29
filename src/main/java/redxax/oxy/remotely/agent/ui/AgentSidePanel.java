package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.agent.AgentProfile;
import redxax.oxy.remotely.agent.AgentPrompt;
import redxax.oxy.remotely.agent.AgentThreadStore;
import redxax.oxy.remotely.agent.AgentService;
import redxax.oxy.remotely.agent.AgentSession;
import redxax.oxy.remotely.agent.AgentTargets;
import restudio.rebase.agent.server.AgentServerRegistry;
import redxax.oxy.remotely.agent.transport.AgentControls;
import restudio.rebase.agent.AgentCapability;
import restudio.rebase.agent.AuthorityFence;
import restudio.rebase.agent.AgentContext;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.desktop.StartQueryWidget;
import restudio.rescreen.ui.desktop.StartCatalog;
import restudio.rescreen.ui.desktop.StartEntry;
import restudio.rescreen.ui.desktop.StartMenuWidget;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

public final class AgentSidePanel implements FileEditorScreen.Extension {
    private static final int MIN_WIDTH = 220;
    private final ReScreen screen;
    private final AgentAssistant assistant;
    private final Supplier<AgentFocus> focusSource;
    private final Supplier<List<AgentFocus>> referencesSource;
    private final SidePanel panel;
    private final List<DisplacedPanel> displaced = new ArrayList<>();
    private record DisplacedPanel(ReScreen owner, SidePanel panel) {}
    private Supplier<ReScreen> peerSource = () -> null;
    private ReScreen peerScreen;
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
    private AgentSession queueOwner;
    private AgentSession.Queue displayedQueue;
    private final AgentThreads threads;
    private long threadsRevision = -1;
    private List<PopupRow> displayedApprovals = List.of();
    private final RowWidget navigation;
    private final IconButton section;
    private final IconButton browse;
    private final IconButton refresh;
    private final ContextMenuWidget settingsMenu;
    private final ContextMenuWidget agentsMenu;
    private String page = "";
    private String returnPage = "";
    private boolean setupDirty;
    private AgentService popupService;
    private final AgentTranscript transcript;
    private AgentSession transcriptOwner;
    private AgentSession.Transcript admittedTranscript;
    private final Container empty;
    private final IconMessage emptyMessage;
    private final AgentComposer composer;
    private final MountableButtonWidget toolbar;
    private final AnimatedButton fast;
    private AgentPrompt displayedDraft = AgentPrompt.EMPTY;
    private Map<String, AgentFocus> displayedReferences = Map.of();
    private final IconButton agent;
    private final IconButton history;
    private final SquareButtonWidget newChat;
    private final IconButton saving;
    private long savingUntil;
    private final DropDownWidget<AgentControls.Choice> model;
    private final DropDownWidget<AgentControls.Choice> thinking;
    private final IconButton send;
    private boolean stopping;
    private AgentSession actionOwner;
    private AgentSession.Turn actionTurn;
    private final IconButton toggle;
    private final AnimatedButton attention;
    private final RowWidget choices;
    private final RowWidget actions;
    private Map<String, List<AgentForm>> sections;
    private Map<String, AgentFocus> mentionChoices = Map.of();
    private AuthorityFence.VisibilityStamp mentionAuthority;
    private AgentService mentionService;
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
    private String sessionId = "";
    private String displayedUser;
    private AgentThreadStore.Owner displayedOwner;
    private record DraftContext(AgentThreadStore.Owner owner, String session) {}
    private String attentionStamp = "";
    private String displayedHistoryFailure = "";
    private boolean syncing;
    private boolean closed;
    private AgentForm popup;
    private String layoutStamp = "";
    private String composerBounds = "";
    private boolean compactScrolling;
    private IntSupplier contentTop;
    private IntSupplier bottomReserve;
    private AgentSession popupSession;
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
        navigation = new RowWidget.Builder().addWidget(section, browse, new RowWidget.Builder().build(), refresh, back).padding(4).size(260, 18).build();
        navigation.setFixedWidth(section, () -> section.isVisible() ? 18 : 0);
        navigation.setFixedWidth(browse, () -> browse.isVisible() ? 18 : 0);
        navigation.setFixedWidth(refresh, () -> refresh.isVisible() ? 18 : 0);
        navigation.setFixedWidth(back, () -> 18);
        navigation.setVisible(false);
        ContextMenuWidget.Builder settings = new ContextMenuWidget.Builder(screen);
        settings.addItem("Instructions", this::instructions, "Edit Instructions For This Agent");
        for (String name : List.of("Connection", "Tools And Access", "Integrations", "Tasks", "Activity")) settings.addItem(name, () -> show(name), "Open " + name);
        settingsMenu = settings.build();
        agentsMenu = new ContextMenuWidget.Builder(screen)
                .addItem("Find Agent", () -> setup("Agents"), "Find An Agent")
                .addItem("Saved Agents", () -> setup("Navigation"), "Open Saved Agents")
                .addItem("Manual Agent", this::directoryManual, "Add An Agent").build();
        directory = new AgentDirectoryPanel(assistant::service, this::setup, () -> { setupDirty = true; refreshDetails(); }, this::displaySetup);
        directory.compact();
        controls = new AgentSettingsController(assistant::service, assistant.config(), this::display);
        connection = new AgentConnectionPanel(assistant::service, this::refreshDetails, this::compose, this::display, this::instructions);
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
        threads = new AgentThreads(assistant::service, this::conversation, this::newConversation);
        transcript = new AgentTranscript(screen, this::reviewLink, this::projectionCurrent);
        transcript.capabilities(this::capabilityTitle);
        transcript.embeds(assistant.embeds());
        emptyMessage = new IconMessage(0, 0, 260, 110, "Regen\nYour Workspace, Within Reach", "Regen.png");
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
        composer.focusOwner(this::focusComposer);
        composer.attachmentsChanged(value -> {
            if (!syncing) { displayedDraft = value; assistant.draft(sessionId, value); }
        });
        composer.setResolver(this::tags);
        agent = icon("Regen.png", "Choose Agent", this::chooseAgent);
        model = connection.modelSelector();
        thinking = connection.thinkingSelector();
        thinking.setOpenAbove(true);
        thinking.setOverlayOnly(true);
        thinking.selectable = true;
        thinking.setEnableHoverColors(true);
        thinking.setAnimateElevation(false);
        thinking.setCollaborationEnabled(false);
        model.setOpenAbove(true);
        model.setAnimateLayout(false);
        model.setCollaborationEnabled(false);
        model.selectable = true;
        model.setEnableHoverColors(true);
        model.setAnimateElevation(false);
        SquareButtonWidget more = new SquareButtonWidget.Builder().identifier(Identifier.icon("settings.png")).hint("Regen Options").onClick(this::more).size(18, 18).build();
        more.setCollaborationEnabled(false);
        newChat = new SquareButtonWidget.Builder().identifier(Identifier.icon("newchat.png")).hint("New Conversation").size(18, 18).entranceAnimation(false)
                .onClick(this::newConversation).build();
        history = icon("history.png", "Threads", () -> show("Threads"));
        saving = icon("save.png", "Saving Conversations", () -> {});
        saving.setActive(false);
        saving.setClickableSurface(false);
        saving.setCursorHoverReactive(false);
        saving.setOpacity(0f);
        attention = button("Continue Setup", this::openAttention);
        choices = new RowWidget.Builder().addWidget(agent, attention, new RowWidget.Builder().build(), saving, history, newChat, more).padding(4).size(260, 18).build();
        choices.setFixedWidth(saving, () -> 18);
        choices.setFixedWidth(history, () -> 18);
        choices.setFixedWidth(agent, () -> 18);
        choices.setFixedWidth(attention, () -> attention.isVisible() ? Math.max(0, Math.min(width(attention), choices.getWidth() - 18 * 5 - 24)) : 0);
        send = icon("start.png", "Send", this::sendOrStop);
        fast = button("Fast Mode", this::toggleFastMode);
        fast.selectable = true;
        fast.setHint("Fast Mode Uses More Of Your Provider Allowance");
        SquareButtonWidget attach = new SquareButtonWidget.Builder().identifier(Identifier.icon("mention.png")).hint("Attach Files Or Mention Context").onClick(this::attachments).size(18, 18).build();
        attach.setCollaborationEnabled(false);
        actions = new RowWidget.Builder().addWidget(attach, model, thinking, fast, new RowWidget.Builder().build(), send).padding(4).size(260, 18).build();
        actions.setFixedWidth(model, () -> modelWidth());
        actions.setFixedWidth(thinking, () -> connection.thinkingAvailable() ? Math.min(connection.thinkingWidth(), Math.max(0, footerWidth() / 2)) : 0);
        actions.setFixedWidth(fast, () -> fast.isVisible() ? width(fast) : 0);
        actions.setFixedWidth(send, () -> 18);
        for (AnimatedWidget widget : List.of(navigation, choices, attention, actions, model, thinking, more, attach)) {
            widget.entranceAnimationEnabled = false;
            widget.setAnimateLayout(false);
        }
        composer.setAnimateLayout(true);
        composer.setAnimateLayoutPosition(false);
        composer.footer(actions);
        toolbar = new MountableButtonWidget("", null, null, new ArrayList<>(List.of(choices, navigation)), null) {
            @Override public boolean mouseClicked(ReMouseEvent event) {
                if (!headerHit(choices, event.x(), event.y()) && !headerHit(navigation, event.x(), event.y())) return false;
                screen.setFocusedWidget(this);
                return super.mouseClicked(event);
            }
            @Override public boolean keyPressed(ReKeyEvent event) {
                return isVisible() && isActive() && screen.getFocusedWidget() == this && super.keyPressed(event);
            }
            @Override public boolean textInput(ReTextInputEvent event) {
                return isVisible() && isActive() && screen.getFocusedWidget() == this && super.textInput(event);
            }
        };
        toolbar.headerPadding(6).mountedGap(4);
        toolbar.entranceAnimationEnabled = false;
        toolbar.setCollaborationEnabled(false);
        panel = screen.createSidePanel("assistant").right().collapsible("Regen").inputPriority(true)
                .minWidth(MIN_WIDTH).width(MIN_WIDTH).maxWidthRatio(65).relativeWidth()
                .toolbar(toolbar).padding(6).gap(0).scrolling(false).layout(new ManagedLayout() {
                    @Override public void layout(Container container) {
                        allocate(container);
                        super.layout(container);
                        transcript.setPosition(container.getX() + 1, transcript.getY());
                        transcript.setWidth(Math.max(1, container.getEffectiveWidth() - 2));
                    }
                });
        toolbar.setClickableSurface(true);
        toolbar.autoSetHovered = false;
        toolbar.selectable = true;
        toolbar.setSelected(false);
        toolbar.setRelativeScissor(-1, -1, -1, -4);
        panel.container().setCollaborationEnabled(false);
        panel.container().setAnimateLayout(false);
        panel.container().reflowAnimation(false);
        panel.container().enableSelecting(false).scrollbarInside(false).contentFade(false);
        panel.addWidget(transcript, empty, approvalsBox, composer);
        mounted = List.of(transcript, empty, approvalsBox, composer);
        panel.onUserVisibilityChanged(value -> {
            syncPeerScreen();
            assistant.expanded(value);
            if (value) closePeers();
            else {
                composer.setFocused(false);
                toolbar.setFocused(false);
                model.setFocused(false);
                restorePeers();
            }
        });
        panel.show().collapsed(!assistant.expanded());
        toggle = icon("Regen.png", "Regen", () -> {
            if (closed) return;
            if (panel.isVisible()) panel.collapse(); else panel.expand();
        });
        screen.header().addRight(toggle);
        if (assistant.expanded()) closePeers();
        controls.activate(screen, this::refreshDetails);
        connection.activate(screen);
        directory.activate(screen);
        tick();
    }

    public AnimatedWidget toggleButton() { return toggle; }
    public SidePanel panel() { return panel; }
    public AgentSidePanel renderedByOwner() { panel.renderedByOwner(); return this; }

    public AgentSidePanel peers(Supplier<ReScreen> source) {
        peerSource = Objects.requireNonNull(source);
        refreshPeers();
        return this;
    }

    public void refreshPeers() {
        syncPeerScreen();
        if (panel.isVisible()) closePeers();
    }

    private void syncPeerScreen() {
        ReScreen next = peerSource.get();
        if (next == screen) next = null;
        if (next == peerScreen) return;
        restorePeers(true);
        peerScreen = next;
        if (panel.isVisible()) closePeers();
    }

    private void closePeers() {
        closePeers(screen);
        if (peerScreen != null) closePeers(peerScreen);
    }

    private void closePeers(ReScreen owner) {
        for (SidePanel other : owner.getSidePanels()) {
            if (rightPeer(other) && owner.isSidePanelShown(other)) {
                DisplacedPanel entry = new DisplacedPanel(owner, other);
                if (!displaced.contains(entry)) displaced.add(entry);
                other.collapse(false);
            }
        }
    }

    private boolean rightPeer(SidePanel other) {
        return other != panel && !other.isLeftAnchored() && !other.isBottomAnchored() && other.mode() == SidePanel.Mode.COLLAPSIBLE;
    }

    private void restorePeers() {
        restorePeers(false);
    }

    private void restorePeers(boolean switching) {
        if (switching || !hasVisiblePeer()) {
            for (DisplacedPanel entry : displaced) {
                SidePanel other = entry.panel();
                if (entry.owner().getSidePanels().contains(other) && rightPeer(other) && other.isCollapsed()) other.collapsed(false);
            }
        }
        displaced.clear();
    }

    private boolean hasVisiblePeer() {
        return hasVisiblePeer(screen) || peerScreen != null && hasVisiblePeer(peerScreen);
    }

    private boolean hasVisiblePeer(ReScreen owner) {
        return owner.getSidePanels().stream().anyMatch(other -> rightPeer(other) && owner.isSidePanelShown(other));
    }

    private static AnimatedButton button(String label, Runnable action) {
        AnimatedButton button = new AnimatedButton.Builder().label(label).onClick(action).size(TextRenderer.cachedWidth(label) + 10, 18).build();
        button.setAnimateLayout(false);
        button.entranceAnimationEnabled = false;
        button.setCollaborationEnabled(false);
        return button;
    }

    private static boolean headerHit(Widget widget, double x, double y) {
        if (!widget.isVisible() || !widget.isActive()) return false;
        if (widget instanceof RowWidget row) return row.getWidgets().stream().anyMatch(child -> headerHit(child, x, y));
        return (widget instanceof IconButton || widget instanceof SquareButtonWidget || widget instanceof AnimatedButton) && widget.isMouseOver(x, y);
    }

    private static IconButton icon(String path, String hint, Runnable action) {
        IconButton button = new IconButton.Builder().imagePath(path).iconSize(16).hint(hint).onClick(action).size(18, 18)
                .animateLayout(false).animateElevation(false).roundedCorners(false).entranceAnimation(false).build();
        button.setCollaborationEnabled(false);
        return button;
    }

    private static int width(AnimatedButton button) { return TextRenderer.cachedWidth(button.getMessage()) + 10; }

    private int paneWidth() { return Math.max(1, panel.container().getEffectiveWidth() - panel.container().getPadding() * 2); }
    private int approvalsWidth() { return Math.max(1, approvalsBox.getEffectiveWidth() - approvalsBox.getPadding() * 2); }

    private String capabilityTitle(String id) {
        AgentService service = assistant.service();
        AgentSession owner = service == null ? null : service.session();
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
        return Math.max(0, composer.getWidth() - 14 - 18 - 18 - (fast.isVisible() ? width(fast) + 4 : 0) - 16);
    }

    private int modelWidth() {
        return Math.min(connection.modelWidth(), Math.max(0, footerWidth() - (connection.thinkingAvailable() ? Math.min(connection.thinkingWidth(), footerWidth() / 2) + 4 : 0)));
    }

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
        int visibleOptions = Math.max(1, Math.min(8, (available - rowHeight - padding) / 18));
        model.setMaxVisibleItems(visibleOptions);
        thinking.setMaxVisibleItems(visibleOptions);
        int toolbarWidth = Math.max(1, container.getWidth() - 12);
        choices.setWidth(toolbarWidth);
        if (navigation.isVisible()) navigation.setWidth(toolbarWidth);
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
        int minimumApproval = approvalsBox.isVisible() ? 26 : 0;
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
        int approvalHeight = approvalsBox.isVisible() ? Math.min(Math.min(200, budget / 3), remaining - composerHeight) : 0;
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
        syncPeerScreen();
        if (!screen.isSidePanelShown(panel) && composer.isFocused()) composer.setFocused(false);
        if (!screen.header().rightButtons.contains(toggle)) { screen.header().addRight(toggle); screen.header().build(); }
        if (panel.isVisible() && hasVisiblePeer()) panel.collapse();
        assistant.refresh();
        String user = assistant.user();
        AgentThreadStore.Owner draftOwner = assistant.owner();
        if (!Objects.equals(displayedUser, user) || !Objects.equals(displayedOwner, draftOwner)) clearMentions();
        displayedUser = user;
        displayedOwner = draftOwner;
        if (screen.isSidePanelShown(panel)) controls.backgroundFromPanel(focus.serverId());
        AgentService pollingService = assistant.service();
        AgentTargets.Availability availability = pollingService == null ? null : pollingService.targets().availability();
        boolean catalogReady = availability == null || availability.available();
        String catalogFailure = catalogReady ? "" : availability.detail();
        if (catalogReady) controls.tick();
        connection.tick();
        directory.tick();
        if (catalogReady) threads.tick();
        if (page.equals("Threads") && threadsRevision != threads.revision()) {
            threadsRevision = threads.revision();
            details.bind("Threads", threads.rows());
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
        boolean catalogChanged = focusCatalog != catalogRevision;
        if (!sourceFocus.equals(rawFocus) || catalogChanged) {
            rawFocus = sourceFocus;
            focusCatalog = catalogRevision;
            next = assistant.focus(sourceFocus);
        }
        if (!next.equals(focus) || catalogChanged) {
            focus = next;
            List<AgentComposer.Context> contexts = new ArrayList<>();
            AgentFocus server = assistant.serverFocus(focus.serverId());
            if (!server.kind().isBlank() && !focus.kind().equals("server")) {
                contexts.add(new AgentComposer.Context(server.key(), server.label(), server.icon() == null ? Identifier.icon("server.png") : server.icon(), server.serverId()));
            }
            contexts.add(new AgentComposer.Context(focus.key(), focus.label(), focus.icon() == null ? Identifier.icon(focusIcon(focus.kind())) : focus.icon(), focus.detail()));
            composer.contexts(contexts);
            toggle.setHint(focus.label() + (focus.path().isEmpty() ? "" : "\n" + focus.path()));
            composer.refreshTags();
        }
        AgentService service = assistant.service();
        AgentSession session = service == null ? null : service.session();
        AgentService.History historyState = service == null ? null : service.historyState();
        boolean historyLoading = historyState != null && historyState.state() == AgentService.HistoryState.LOADING;
        boolean historyReady = historyState == null || historyState.state() == AgentService.HistoryState.READY;
        history.setActive(historyReady);
        newChat.setActive(historyReady);
        if (!historyReady) model.setFocused(false);
        long now = System.nanoTime();
        if (service == null || !historyReady || !service.historyFailure().isBlank()) savingUntil = 0;
        else if (service.historyPending()) savingUntil = now + 500_000_000L;
        saving.setOpacity(now < savingUntil ? 1f : 0f);
        List<PopupRow> pendingApprovals = new ArrayList<>(controls.approvalRows());
        pendingApprovals.addAll(connection.approvalRows());
        if (!pendingApprovals.equals(displayedApprovals)) {
            boolean arrived = pendingApprovals.stream().anyMatch(row -> !displayedApprovals.contains(row));
            displayedApprovals = List.copyOf(pendingApprovals);
            approvals.bind("Approve Agent Actions", displayedApprovals);
            if (arrived) { conversation(); panel.expand(); assistant.expanded(true); }
        }
        AgentSession.Snapshot snapshot = session == null ? null : session.snapshot();
        AgentProfile profile = snapshot != null ? snapshot.profile() : service == null ? null : service.directory().snapshot().selectedProfile();
        agent.setHint(profile == null ? "Choose Agent" : "Choose Agent\n" + profile.title());
        String nextId = snapshot == null ? "" : snapshot.id();
        if (mentionAuthority != null && (!mentionAuthority.current() || service != mentionService || !nextId.equals(mentionSession))) clearMentions();
        assistant.selected(nextId);
        composer.contextIdentity(new DraftContext(displayedOwner, nextId));
        composer.setActive(historyReady);
        AgentPrompt nextDraft = assistant.promptDraft(nextId);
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
                || !fileScopeReferences.equals(references) || !fileScopeServer.equals(focus.serverId())
                || completionControls != (session == null ? -1 : session.controls().revision())
                || composer.queryPrefix() == '@' && completionResources != assistant.resourceReferences(fileServers, focus))) queryMentions(completionQuery);
        bindQueue(session);
        transcript.running(snapshot != null && snapshot.turn().pending());
        AgentSession.Transcript projection = session == null ? null : session.transcript();
        transcriptOwner = session;
        admittedTranscript = projection;
        transcript.history(nextId, projection == null ? List.of() : projection.updates());
        transcript.activity(snapshot != null && snapshot.turn().pending()
                ? snapshot.turn().state() == AgentSession.TurnState.STARTING || snapshot.turn().startedAt() == 0 ? "Starting Up"
                : snapshot.turn().state() == AgentSession.TurnState.CANCELLING ? "Stopping…"
                : session != null && (!session.controls().permissions().isEmpty() || session.approvals().stream().anyMatch(value -> value.state().name().equals("PENDING")))
                ? "Waiting For Approval" : "Working" : "", snapshot == null ? 0 : snapshot.turn().id(),
                snapshot == null ? 0 : snapshot.turn().startedAt(), snapshot == null ? 0 : snapshot.turn().endedAt());
        boolean pending = snapshot != null && snapshot.turn().pending();
        actionOwner = session;
        actionTurn = snapshot == null ? null : snapshot.turn();
        AgentSession.SendMode defaultMode = connection.defaultSendMode();
        if (stopping != pending) {
            stopping = pending;
            send.setIcon(stopping ? "stop.png" : "start.png");
            send.setAccent(stopping ? ThemeManager.getAccent("danger") : ThemeManager.getDefaultAccent());
        }
        String shortcuts = defaultMode == AgentSession.SendMode.QUEUE ? "Enter To Queue. Ctrl + Enter To Steer. Shift + Enter For A New Line" : "Enter To Steer. Ctrl + Enter To Queue. Shift + Enter For A New Line";
        String action = pending ? snapshot.turn().state() == AgentSession.TurnState.CANCELLING ? "Stopping" : snapshot.turn().cancellable() ? "Stop" : "Starting" : "Send";
        send.setHint(action + "\n" + shortcuts);
        send.setActive(historyReady && catalogReady && snapshot != null && (snapshot.state() == AgentSession.State.READY || snapshot.state() == AgentSession.State.CONNECTING)
                && (pending ? snapshot.turn().cancellable() : !composer.prompt().isBlank() && !composer.busy()));
        fast.setVisible(connection.fastModeAvailable());
        fast.setHint(connection.fastMode() ? "Fast Mode Is On. Uses More Of Your Provider Allowance" : "Fast Mode Uses More Of Your Provider Allowance");
        fast.setSelected(connection.fastMode());
        if (!connection.fastMode() && fast.isFocused()) {
            actions.clearFocus();
            composer.focusEditor();
        }
        String nextAttention = !connection.attention().isEmpty() && !connection.attentionTab().equals("Approvals") ? connection.attentionTab() : "";
        String historyFailure = service == null ? "" : service.historyFailure();
        if (!historyFailure.equals(displayedHistoryFailure)) {
            displayedHistoryFailure = historyFailure;
            if (!historyFailure.isBlank()) new Notification(historyReady ? "Conversation Save Failed" : "Conversations Unavailable", historyFailure, Notification.Type.INFO);
        }
        String detail = !catalogReady ? catalogFailure : historyState != null && !historyReady ? historyState.detail() : !historyFailure.isBlank() ? historyFailure : snapshot == null ? "Choose An Agent To Begin" : snapshot.detail();
        boolean requires = !catalogReady || !historyReady || !historyFailure.isBlank() || !nextAttention.isEmpty() || snapshot == null || snapshot.state() != AgentSession.State.READY;
        attention.setActive(!historyLoading && (!catalogReady ? availability.admission() == AgentServerRegistry.Admission.FAILED : snapshot == null || snapshot.state() != AgentSession.State.CONNECTING));
        boolean savedRecovery = snapshot != null && session.recoveryAvailable();
        attention.setText(!catalogReady ? availability.admission() == AgentServerRegistry.Admission.FAILED ? "Retry Server Catalog" : "Loading Servers" : historyLoading ? "Loading Conversations" : !historyReady ? "Retry Loading" : !historyFailure.isBlank() ? "Retry Saving" : savedRecovery ? "Continue With Saved Context" : !nextAttention.isEmpty() ? nextAttention.equals("Approvals") ? "Review Approval" : "Sign In"
                : snapshot == null ? "Choose Agent" : snapshot.state() == AgentSession.State.CONNECTING ? "Connecting" : "Connect");
        attention.setHint(detail);
        if (!nextAttention.equals(attentionStamp)) {
            attentionStamp = nextAttention;
            if (!nextAttention.isEmpty()) { panel.expand(); assistant.expanded(true); }
        }
        boolean chatting = page.isEmpty();
        if (!chatting) model.setFocused(false);
        boolean historyEmpty = transcript.empty();
        transcript.setVisible(chatting && !historyEmpty);
        empty.setVisible(chatting && historyEmpty);
        String provider = session != null && !session.controls().identity().title().isBlank() ? session.controls().identity().title() : profile == null ? "" : profile.title();
        String emptyStatus = !catalogReady ? "Regen\n" + catalogFailure : historyLoading ? "Regen\nLoading Conversations" : snapshot != null && snapshot.state() == AgentSession.State.CONNECTING
                ? "Connecting" + (provider.isBlank() ? "" : "\n" + provider)
                : "Regen\nYour Workspace, Within Reach" + (provider.isBlank() ? "" : "\n" + provider);
        if (!emptyStatus.equals(emptyMessage.getMessage())) {
            emptyMessage.setMessage(emptyStatus);
            empty.updateWidgetPositions();
        }
        approvalsBox.setVisible(chatting && !displayedApprovals.isEmpty());
        composer.setVisible(chatting);
        queuedRows.values().forEach(row -> { if (row.widget.isVisible() != chatting) row.widget.setVisible(chatting); });
        if (choices.isVisible() != chatting) choices.setVisible(chatting);
        attention.setVisible(chatting && requires);
        if (navigation.isVisible() == chatting) navigation.setVisible(!chatting);
        section.setVisible(!chatting && !page.startsWith("setup:") && !page.equals("review") && !page.equals("Threads"));
        section.setHint("Settings\n" + page);
        browse.setVisible(page.startsWith("setup:"));
        refresh.setVisible(page.startsWith("setup:"));
        if (!chatting) details.tick();
        approvals.tick();
        if (approvals.revision() != approvalsRevision) {
            approvalsRevision = approvals.revision();
            approvalsBox.replaceWidgetsFromIndex(0, approvals.widgets(), false);
        }
        mountWidgets();
        allocate(panel.container());
        layout();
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

    private void compose(String value) {
        displayedDraft = displayedDraft.withText(value);
        assistant.draft(sessionId, displayedDraft);
        composer.setPrompt(displayedDraft);
    }

    private void sendOrStop() {
        AgentService service = assistant.service();
        AgentSession session = service == null ? null : service.session();
        if (session == null) { chooseAgent(); return; }
        assistant.refresh();
        AgentSession.Snapshot snapshot = session.snapshot();
        if (service != assistant.service() || session != service.session() || session != actionOwner || actionTurn == null
                || !snapshot.id().equals(sessionId) || snapshot.turn().id() != actionTurn.id() || snapshot.turn().generation() != actionTurn.generation()
                || !Objects.equals(displayedUser, assistant.user()) || !Objects.equals(displayedOwner, assistant.owner()) || snapshot.turn().pending() != stopping) return;
        if (!snapshot.turn().pending()) { submit(false); return; }
        try { session.cancelPrompt(snapshot.turn().id(), snapshot.turn().generation()); }
        catch (RuntimeException unavailable) {
            new Notification("Agent Action Failed", Objects.requireNonNullElse(unavailable.getMessage(), "The Conversation Is Unavailable"), Notification.Type.INFO);
        }
    }

    private void submit(boolean alternate) {
        AgentService service = assistant.service();
        AgentSession session = service == null ? null : service.session();
        if (session == null) { chooseAgent(); return; }
        assistant.refresh();
        if (service != assistant.service() || session != service.session() || !session.snapshot().id().equals(sessionId)
                || !Objects.equals(displayedUser, assistant.user()) || !Objects.equals(displayedOwner, assistant.owner())
                || !displayedDraft.equals(assistant.promptDraft(sessionId)) || composer.busy()) return;
        AgentPrompt value = composer.prompt();
        if (value.isBlank() || !value.equals(displayedDraft)) return;
        AgentContext origin;
        try { origin = session.context(); }
        catch (RuntimeException unavailable) { return; }
        if (!origin.userId().equals(displayedUser) || session.snapshot().state() != AgentSession.State.READY
                && session.snapshot().state() != AgentSession.State.CONNECTING) return;
        AgentFocus captured = Objects.requireNonNullElse(focusSource.get(), AgentFocus.empty());
        AgentSession.SendMode mode = connection.defaultSendMode();
        if (alternate) mode = mode == AgentSession.SendMode.STEER ? AgentSession.SendMode.QUEUE : AgentSession.SendMode.STEER;
        Map<String, AgentFocus> sent = assistant.references(sessionId);
        try {
            AgentSession.Submission submission = session.submit(value, assistant.reference(sessionId, captured), origin, mode);
            assistant.queued(session, submission.id(), origin, value);
            StringBuilder kept = new StringBuilder();
            sent.forEach((token, reference) -> {
                if ((reference.kind().equals("server") || reference.kind().equals("instance")) && value.text().contains(token)) kept.append(token).append(' ');
            });
            displayedDraft = kept.isEmpty() ? AgentPrompt.EMPTY : AgentPrompt.text(kept.toString());
            assistant.draft(sessionId, displayedDraft);
            composer.setPrompt(displayedDraft);
            transcript.latest();
        } catch (RuntimeException unavailable) {
            new Notification("Message Not Sent", Objects.requireNonNullElse(unavailable.getMessage(), "The Conversation Is Unavailable"), Notification.Type.INFO);
        }
    }

    private void newConversation() {
        AgentService service = assistant.service();
        AgentSession owner = service == null ? null : service.session();
        if (service != null && service.historyState().state() != AgentService.HistoryState.READY) return;
        if (owner == null) { chooseAgent(); return; }
        try { controls.newConversationFromPanel(owner, owner.context(), focus.serverId()); conversation(); }
        catch (RuntimeException unavailable) { }
    }

    private void bindQueue(AgentSession owner) {
        AgentSession.Queue snapshot = owner == null ? null : owner.queue();
        if (queueOwner == owner && displayedQueue == snapshot) return;
        if (queueOwner != owner) {
            queuedRows.values().forEach(row -> WidgetCleanup.cleanup(row.widget));
            queuedRows.clear();
        }
        queueOwner = owner;
        displayedQueue = snapshot;
        Map<Long, QueuedRow> next = new LinkedHashMap<>();
        if (snapshot != null) for (AgentSession.QueuedMessage value : snapshot.messages()) {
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
        private final AgentSession owner;
        private final MountableButtonWidget widget;
        private final IconButton undo;
        private AgentSession.QueuedMessage value;
        private QueuedRow(AgentSession owner, AgentSession.QueuedMessage value) {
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
        private void bind(AgentSession.QueuedMessage value) {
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
            AgentSession.QueuedMessage latest = owner.queue().messages().stream().filter(item -> item.id() == value.id()).findFirst().orElse(null);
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
                new Notification("Queued Message Not Restored", Objects.requireNonNullElse(unavailable.getMessage(), "The Message Is No Longer Queued"), Notification.Type.INFO);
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
                new Notification("Queued Message Not Removed", Objects.requireNonNullElse(unavailable.getMessage(), "The Conversation Is Unavailable"), Notification.Type.INFO);
            }
        }
    }

    private void chooseAgent() {
        setup("Agents");
        directory.firstOpen();
        directory.enter("Registry");
    }

    private void directoryManual() { directory.manual(); }
    private void directoryRefresh() { directory.refreshSources(); }
    private void instructions() { directory.instructions(); }

    private void setup(String id) {
        if (id.equals("Conversation")) {
            conversation();
            controls.connectFromPanel(focus.serverId());
            return;
        }
        page = "setup:" + (id.equals("Registry") || id.equals("Home") ? "Agents" : id);
        popup = null;
        updateSetup();
        panel.expand();
        layoutStamp = "";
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
        details.bind(id.equals("Navigation") ? "Saved Agents" : id.equals("Profiles") ? "Agent Settings" : "Choose Agent", rows);
    }

    private void conversation() {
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
        AgentService service = assistant.service();
        if (service != null && !service.targets().availability().available()) {
            if (service.targets().admission() == AgentServerRegistry.Admission.FAILED) service.targets().retryAdmission();
            return;
        }
        if (service != null && service.historyState().state() == AgentService.HistoryState.FAILED) { service.reloadHistory(); return; }
        if (service != null && service.historyLoading()) return;
        if (service != null && !service.historyFailure().isBlank()) { service.saveHistory(); return; }
        if (service == null || service.directory().snapshot().selectedProfile() == null) { chooseAgent(); return; }
        AgentSession owner = service.session();
        if (owner != null) {
            AgentSession.Snapshot captured = owner.snapshot();
            if (owner.recoveryAvailable()) {
                try { service.continueWithSavedContext(owner, captured.generation()); }
                catch (RuntimeException unavailable) { new Notification("Conversation Not Continued", Objects.requireNonNullElse(unavailable.getMessage(), "Reconnect To Continue"), Notification.Type.INFO); }
                return;
            }
        }
        if (!attentionStamp.isEmpty()) { show(attentionStamp); return; }
        controls.connectFromPanel(focus.serverId());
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
        page = id;
        popup = null;
        bindSections(id);
        panel.expand();
        layoutStamp = "";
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
        if (closed) return;
        if (popup != null && popup != value) popup.hide();
        AgentService service = assistant.service();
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
        ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(screen)
                .addItem("Attach Files", composer::selectFiles, "Choose Images Or Files")
                .addItem("Mention Context", this::mention, "Mention A File Or Context");
        screen.showContextMenu(composer.getX() + 7, composer.getY() + composer.getHeight() - 29, menu);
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
        AgentService service = assistant.service();
        AgentSession owner = service == null ? null : service.session();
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
            catalog.requestSearch(new StartMenuWidget.Search(requested.query(), List.of(), requested.category(), requested.provider(), true, scopes));
            completionResources = assistant.resourceReferences(fileServers, focus);
            List<AgentFocus> local = new ArrayList<>();
            local.add(Objects.requireNonNullElse(focusSource.get(), AgentFocus.empty()));
            local.addAll(referencesSource.get());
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
            if (suggestions.size() < 8) {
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
        references.values().stream().map(AgentFocus::serverId).filter(value -> !value.isBlank()).forEach(servers::add);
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
        AgentService service = assistant.service();
        if (closed || service != mentionService || !sessionId.equals(mentionSession) || mentionAuthority == null || !mentionAuthority.current()) return;
        if (composer.queryPrefix() == '/') {
            AgentControls.Command command = commandChoices.get(id);
            AgentSession owner = service == null ? null : service.session();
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
                    || !fileServers.contains(value.serverId()) || !value.key().equals(Objects.requireNonNullElse(focusSource.get(), AgentFocus.empty()).key())
                    && completionResources.stream().noneMatch(resource -> resource.key().equals(value.key())))) { queryMentions(completionQuery); return; }
            if ((value.kind().equals("file") || value.kind().equals("folder"))
                    && (selected == null ? !fileServers.contains(value.serverId()) : !scopes.contains(selected.scopeId()))) { queryMentions(completionQuery); return; }
            if (selected != null && (current == null || !selected.equals(current.entry()))
                    || !service.targets().snapshot().revision().equals(mentionRevision)) { queryMentions(completionQuery); return; }
            try {
                String token = assistant.mention(sessionId, value);
                if (!composer.insertMention(token)) assistant.draft(sessionId, displayedDraft);
            } catch (RuntimeException unavailable) {
                new Notification("Context Not Added", Objects.requireNonNullElse(unavailable.getMessage(), "The Context Is Unavailable"), Notification.Type.INFO);
            }
        }
        layoutStamp = "";
    }

    private boolean projectionCurrent() {
        if (closed) return false;
        AgentService service = assistant.service();
        AgentSession owner = service == null ? null : service.session();
        return owner != null && owner == transcriptOwner && admittedTranscript != null && owner.transcriptCurrent(admittedTranscript)
                && transcript.matches(admittedTranscript.sessionId(), admittedTranscript.updates());
    }

    private void reviewLink(String value) {
        if (!projectionCurrent()) return;
        AgentSession original = assistant.service().session();
        AgentSession.Transcript originalHistory = admittedTranscript;
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException invalid) { return; }
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null || uri.getRawUserInfo() != null) {
            new Notification("Link Unavailable", "Only Web Links Can Be Opened From Agent Messages", Notification.Type.INFO);
            return;
        }
        display(new AgentForm.Builder("Open External Link")
                .addRow("url", "", new MountableButtonWidget.Builder(value).description("This Link Was Supplied By The Agent").build())
                .addRow("open", "", button("Open Link", () -> { if (!closed && assistant.service().session() == original && original.transcriptCurrent(originalHistory)) ScreenManager.getInstance().hostActions().openBrowser(value); }))
                .build());
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        restorePeers();
        peerScreen = null;
        peerSource = () -> null;
        toggle.setActive(false);
        screen.removeSidePanel(panel);
        if (popup != null) popup.hideImmediately();
        controls.cleanup();
        connection.close();
        directory.close();
        details.retire();
        approvals.retire();
        approvalsBox.replaceWidgetsFromIndex(0, List.of(), false);
        transcript.cleanup();
        composer.cleanup();
        screen.hideContextMenu(settingsMenu);
        screen.hideContextMenu(agentsMenu);
        toolbar.cleanup();
        queuedRows.values().forEach(row -> WidgetCleanup.cleanup(row.widget));
        queuedRows.clear();
        threads.close();
        assistant.detached(screen);
    }
}
