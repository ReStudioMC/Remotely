package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.ui.server.rewind.RewindView;
import redxax.oxy.remotely.ui.server.rewind.RewindView.Action;
import redxax.oxy.remotely.ui.server.rewind.RewindView.Control;
import redxax.oxy.remotely.ui.server.rewind.ServerRewindController;
import restudio.rebase.backend.feature.RewindFeature;
import restudio.rebase.rewind.RewindDiffDocument;
import restudio.rebase.ui.widgets.FileChangesTreeWidget;
import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rebase.ui.widgets.editor.language.EditorLanguageRegistry;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffPlugin;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffSyntaxHighlighter;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.ScreenRoute;
import restudio.rescreen.ui.desktop.DesktopWindowBehaviorProvider;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.SidePanel;
import restudio.rescreen.ui.rescreen.TabsManager;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.TimelineWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

public final class ServerRewindScreen extends ReScreen implements DesktopWindowBehaviorProvider {
    private final Screen parent;
    private final ServerRewindController controller;
    private final Map<String, MountableButtonWidget> eventRows = new HashMap<>();
    private final Map<String, PopupWidget.PopupRow> pointRows = new HashMap<>();
    private final Map<Action, SquareButtonWidget> headerActions = new HashMap<>();
    private final Setting trackingSection = new Setting.Builder("Tracking").build();
    private final Setting historySection = new Setting.Builder("Saved Points").build();
    private final Setting emptySection = new Setting.Builder("Change History").build();
    private final Setting changeSection = new Setting.Builder("File Change").build();
    private final Setting fileHistorySection = new Setting.Builder("File History").build();
    private final Setting restoreSection = new Setting.Builder("Restore").build();
    private final Setting historyNotice = new Setting.Builder("Notice").build();
    private final Setting changeNotice = new Setting.Builder("Notice").build();
    private final MountableButtonWidget trackingRow = row("Automatic History", "", "history.png");
    private final MountableButtonWidget emptyRow = row("Loading History", "", "history.png");
    private final MountableButtonWidget noPoints = row("No Matching Points", "Try A Different Search", "search.png");
    private final MountableButtonWidget noFiles = row("No Changed Files", "This Point Has No File Changes", "file.png");
    private final MountableButtonWidget contentState = row("", "", "file.png");
    private final MountableButtonWidget versionNotes = row("Version Details", "", "info.png");
    private final MountableButtonWidget restoreRow = row("Review Restore", "", "reload.png");
    private final MountableButtonWidget allFiles = row("Review All Tracked Files", "Worlds Stay Excluded", "folder.png");
    private final MountableButtonWidget historyMessage = row("History Notice", "", "info.png");
    private final MountableButtonWidget changeMessage = row("History Notice", "", "info.png");
    private final CodeEditorWidget editor = new CodeEditorWidget(0, 0, 400, 300);
    private final DiffSyntaxHighlighter syntax = new DiffSyntaxHighlighter();
    private final TimelineWidget timeline = new TimelineWidget(0, 0, 400, 32);
    private SidePanel files;
    private Container history;
    private Container changes;
    private FileChangesTreeWidget fileTree;
    private final Map<String, PointTab> pointTabs = new HashMap<>();
    private PointTab activePoint;
    private boolean restorePointView;
    private boolean restorePointScroll;
    private boolean refreshing;
    private PopupWidget.PopupRow noPointsRow;
    private SearchMode historySearch;
    private SearchMode fileSearch;
    private ToggleWidget tracking;
    private IconButton emptyAction;
    private IconButton readFile;
    private IconButton restoreButton;
    private List<RewindView.Event> admittedEvents = List.of();
    private List<RewindView.File> admittedFiles;
    private List<RewindView.Event> admittedFileEvents = List.of();
    private RewindDiffDocument document;
    private DiffPlugin diffPlugin;
    private Action primaryAction = Action.ENABLE;
    private Action restoreAction = Action.PREVIEW_FILE;
    private String pointQuery = "";
    private String fileQuery = "";
    private String languagePath = "";
    private String initialFile;
    private String initialPoint;
    private boolean built;
    private boolean loaded;
    private boolean closed;

    public ServerRewindScreen(Screen parent, RemotelyClient client, String serverId, RewindFeature feature) {
        this.parent = parent;
        preserveStateOnDisplay = true;
        autoResizeContainers = false;
        enableNavigation(parent);
        controller = new ServerRewindController(client, serverId, feature, () -> this, this::refreshView);
    }

    public void openFileHistory(String path) {
        if (loaded || closed) throw new IllegalStateException("File History Is Already Open");
        initialFile = Objects.requireNonNull(path, "path");
    }

    public void selectPointOnOpen(String id) {
        if (loaded || closed) throw new IllegalStateException("Rewind Is Already Open");
        initialPoint = Objects.requireNonNull(id, "id");
    }

    @Override public boolean navigateRoute(String state) {
        if (closed) return false;
        if (!state.isEmpty()) {
            try { UUID.fromString(state); }
            catch (IllegalArgumentException invalid) { return false; }
        }
        if (!built || !controller.view().browseable()) {
            initialPoint = state.isEmpty() ? null : state;
            return true;
        }
        if (state.isEmpty()) tabs().setActiveTab(history);
        else {
            if (controller.pointTitle(state) == null) return false;
            openPoint(state);
        }
        return true;
    }

    private void routeState() {
        ScreenRoute route = screenRoute();
        if (route == null) return;
        String point = activePoint == null ? "" : activePoint.selected;
        if (point != null && !point.equals(route.state())) screenRoute(route.state(point));
    }

    @Override public String getDesktopAppId() { return "server-rewind"; }
    @Override public String getDesktopAppTitle() { return "Rewind"; }
    @Override public String getDesktopAppIconPath() { return "Rewind.png"; }
    @Override public DesktopWindowBehavior getDesktopWindowBehavior() { return DesktopWindowBehavior.DEFAULT_REPLACE; }

    @Override
    public void init() {
        super.init();
        if (closed) return;
        if (!built) buildWorkspace();
        refreshView();
        if (!loaded) {
            loaded = true;
            if (initialFile == null) controller.load();
            else controller.loadFile(initialFile);
        }
    }

    private void buildWorkspace() {
        historySearch = search("Search Saved Points", value -> {
            pointQuery = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
            filterPoints();
        });
        fileSearch = search("Search Files", value -> {
            fileQuery = value == null ? "" : value;
            fileTree.setQuery(fileQuery);
            updateFileState();
        });
        header().size(28).exit("close.png", this::close, "Close");
        addHeaderAction("reload.png", Action.REFRESH, "Refresh History");
        addHeaderAction("settings.png", Action.SETTINGS, "Configuration");
        addHeaderAction("add.png", Action.CAPTURE, "Save Point");
        header().build();
        history = container("rewind-history", historySearch);
        changes = container("rewind-changes", fileSearch);
        tracking = new ToggleWidget.Builder().size(40, 18).onChange(() -> controller.dispatch(Action.ENABLE)).build();
        trackingRow.addMountedWidget(tracking);
        addRow(trackingSection, "tracking", trackingRow);
        emptyAction = new IconButton.Builder().label("Enable Rewind").imagePath("add.png").size(140, 20).autoWidthOnTextChange(true)
                .onClick(() -> controller.dispatch(primaryAction)).build();
        emptyRow.addMountedWidget(emptyAction);
        addRow(emptySection, "empty", emptyRow);
        noPointsRow = new PopupWidget.PopupRow.Builder("", noPoints).id("empty").minHeight(30).build();
        historyMessage.setOnClick(() -> controller.dispatch(Action.DETAILS));
        changeMessage.setOnClick(() -> controller.dispatch(Action.DETAILS));
        for (MountableButtonWidget message : List.of(historyMessage, changeMessage)) {
            message.addMountedWidget(new SquareButtonWidget.Builder().imagePath("info.png").size(20, 20)
                    .hint("View Issues").onClick(() -> controller.dispatch(Action.DETAILS)).build());
        }
        addRow(historyNotice, "notice", historyMessage);
        addRow(changeNotice, "notice", changeMessage);
        history.replaceWidgets(List.of(trackingSection, emptySection, historySection, historyNotice));
        files = createSidePanel("rewind-files").collapsible("Files").left().y(54).width(208)
                .minWidth(160).maxWidth(380).maxWidthRatio(45).padding(3).gap(0).scrolling(true);
        fileTree = new FileChangesTreeWidget(this, files.container(), controller::inspectPath, controller::reviewFiles, path -> {
            controller.followFile(path);
            tabs().setActiveTab(history);
        });
        readFile = new IconButton.Builder().label("Read File").imagePath("reload.png").size(80, 20).autoWidthOnTextChange(true)
                .onClick(() -> controller.dispatch(Action.RETRY_DIFF)).build();
        contentState.addMountedWidget(readFile);
        editor.setReadOnly(true);
        editor.setMonospace(true);
        editor.setWordWrap(false);
        editor.setShowLineNumbers(true);
        editor.setShowCursorLineHighlight(false);
        editor.setSyntaxHighlighter(syntax);
        timeline.setOnSelect(controller::selectFileEvent);
        addRow(fileHistorySection, "timeline", timeline);
        addRow(changeSection, "details", versionNotes);
        addRow(changeSection, "state", contentState);
        changeSection.addRow(new PopupWidget.PopupRow.Builder("", editor).id("content").build());
        restoreRow.setClickableSurface(false);
        restoreButton = new IconButton.Builder().label("Review").imagePath("reload.png").size(92, 20).autoWidthOnTextChange(true).onClick(this::reviewRestore).build();
        restoreRow.addMountedWidget(restoreButton);
        allFiles.setOnClick(() -> controller.dispatch(Action.ALL));
        addRow(restoreSection, "restore", restoreRow);
        addRow(restoreSection, "all", allFiles);
        changes.replaceWidgets(List.of(fileHistorySection, changeSection, restoreSection, changeNotice));
        tabs().builder().position(5, 31).size(Math.max(80, width - 10), 18).allowAdd(false).allowClose(true).independent(true)
                .allowRename(false).allowReorder(false).onTabSelected(this::selectTab)
                .onTabCloseRequested(tab -> tab.getData() instanceof String).onTabClosed(this::closePoint)
                .onTabContextMenu((tab, event) -> {
                    if (tab.getData() instanceof String) tabs().menu(tab).closeActions().show(event.x(), event.y());
                }).build();
        tabs().addTab("History", history, "history.png");
        built = true;
        tabs().setActiveTab(history);
    }

    private Container container(String id, SearchMode search) {
        return createContainer(id, 5, 54, Math.max(100, width - 10), Math.max(80, height - 59))
                .layout(new ManagedLayout()).padding(4).columns(1).verticalSpacing(4).scrolling(true).setSearchMode(search);
    }

    private static SearchMode search(String placeholder, Consumer<String> changed) {
        SearchMode mode = new SearchMode(false);
        mode.setPlaceholder(placeholder);
        mode.setOnTextChange(changed);
        mode.setOnSearchEnter(changed);
        return mode;
    }

    private void addHeaderAction(String icon, Action action, String hint) {
        SquareButtonWidget button = new SquareButtonWidget.Builder().imagePath(icon).hint(hint)
                .onClick(() -> controller.dispatch(action)).build();
        headerActions.put(action, button);
        if (action == Action.CAPTURE) header().primary(button);
        else header().utilities(button);
    }

    private void refreshView() {
        if (controller == null || !built || closed || refreshing) return;
        refreshing = true;
        try {
            if (initialFile != null && controller.view().browseable()) {
                initialFile = null;
                String point = controller.view().selectedId();
                if (point != null) openPoint(point);
            }
            syncPoints();
            if (initialPoint != null && controller.view().browseable()) {
                String point = initialPoint;
                initialPoint = null;
                openPoint(point);
            }
            refreshContent();
            routeState();
        } finally {
            refreshing = false;
        }
    }

    private void refreshContent() {
        RewindView view = controller.view();
        boolean saved = view.state() == RewindView.State.HISTORY;
        headerActions.forEach((action, button) -> {
            Control control = view.controls().get(action);
            button.setActive(control != null && control.active());
            header().setButtonVisible(button, control != null && control.visible());
        });
        tracking.setValue(view.tracking());
        updateControl(tracking, view.controls().get(Action.ENABLE));
        trackingRow.setDescription(view.subtitle());
        tracking.setHint(view.tracking() ? "Turn Off To Stop Recording. Saved Points Are Kept" : "Turn On To Record File Changes");
        Control recording = view.controls().get(Action.ENABLE);
        trackingSection.setVisible(recording != null && recording.visible() && view.state() != RewindView.State.LOADING);
        historySection.setVisible(saved);
        historySection.setTitleBadge(Integer.toString(view.events().size()));
        emptySection.setVisible(!saved);
        updateEmpty(view);
        updateEvents(view);
        if (!view.files().equals(admittedFiles)) {
            admittedFiles = view.files();
            fileTree.setChanges(admittedFiles.stream().map(file -> new FileChangesTreeWidget.Change(file.path(), file.kind(), file.description())).toList());
        }
        updateFileState();
        fileTree.setSelectedPath(view.inspectedPath());
        if (restorePointView && activePoint != null) {
            restorePointView = false;
            fileTree.setQuery(fileQuery);
            fileTree.restoreView(activePoint.tree);
        }
        fileTree.setActive(changesActive() && view.browseable());
        Control review = view.controls().get(Action.PREVIEW_FILE);
        fileTree.setReviewEnabled(review != null && review.active() && review.visible());
        changeSection.setTitle(view.inspectedPath().isBlank() ? "File Change" : view.inspectedPath());
        changeSection.setTitleBadge(view.document() == null ? "" : view.document().comparable()
                ? "+" + view.document().additions() + "  -" + view.document().deletions() : "");
        updateFileTimeline(view);
        updateDocument(view.document(), view.inspectedPath());
        versionNotes.setDescription(view.document() == null ? "" : view.document().detail());
        changeSection.setRowVisibility("details", view.document() != null && view.document().readable() && !view.document().detail().isBlank());
        updateContentState(view);
        restoreAction = view.recoveryRequired() ? recoveryAction(view) : view.restoreAction();
        updateControl(restoreRow, view.controls().get(restoreAction));
        updateControl(restoreButton, view.controls().get(restoreAction));
        restoreButton.setMessage(switch (restoreAction) {
            case RETRY -> "Retry";
            case RECOVER -> "Recover";
            case RESTORE -> "Restore";
            case REFRESH -> "Refresh";
            default -> "Review";
        });
        restoreRow.setName(view.recoveryRequired() && restoreAction == Action.REFRESH ? "Check The Previous Restore" : view.restoreTitle());
        restoreRow.setDescription(view.restoreSummary());
        updateControl(allFiles, view.controls().get(Action.ALL));
        restoreSection.setRowVisibility("all", !view.recoveryRequired() && view.selectedId() != null);
        restoreSection.setVisible(saved && (view.recoveryRequired() || !view.inspectedPath().isBlank()));
        for (MountableButtonWidget message : List.of(historyMessage, changeMessage)) {
            message.setDescription(view.notice());
            Control details = view.controls().get(Action.DETAILS);
            message.setActive(details != null && details.active());
        }
        historyNotice.setVisible(!view.notice().isBlank());
        changeNotice.setVisible(!view.notice().isBlank());
        updatePositions();
    }

    private void updateEmpty(RewindView view) {
        primaryAction = view.recoveryRequired() ? recoveryAction(view) : switch (view.state()) {
            case DISABLED -> Action.ENABLE;
            case EMPTY -> Action.CAPTURE;
            default -> Action.REFRESH;
        };
        emptyRow.setName(view.recoveryRequired() ? "Restore Needs Attention" : switch (view.state()) {
            case LOADING -> "Loading History";
            case UNAVAILABLE -> "History Is Unavailable";
            case DISABLED -> "Automatic History Is Off";
            case EMPTY -> "No Saved Points Yet";
            case HISTORY -> "";
        });
        emptyRow.setDescription(view.recoveryRequired() ? view.restoreSummary() : switch (view.state()) {
            case LOADING -> "Loading Saved Points And Recording Notices";
            case UNAVAILABLE -> "Choose Refresh History To Try Again. View Issues For Details";
            case DISABLED -> "Enable Rewind To Save Config And Script Changes Automatically. World Saves Are Not Recorded";
            case EMPTY -> view.selectedDescription();
            case HISTORY -> "";
        });
        if (!controller.fileHistoryPath().isBlank() && view.selectedId() == null
                && (view.state() == RewindView.State.DISABLED || view.state() == RewindView.State.EMPTY)) {
            emptyRow.setName("No Saved Changes For This File");
            emptyRow.setDescription(controller.fileHistoryPath());
        }
        Control control = view.controls().get(primaryAction);
        updateControl(emptyAction, control);
        emptyAction.setMessage(control == null ? "Refresh History" : control.label());
        emptyAction.setVisible(view.recoveryRequired() || view.state() != RewindView.State.LOADING);
    }

    private void updateContentState(RewindView view) {
        boolean readable = view.contentState() == RewindView.ContentState.READY;
        changeSection.setRowVisibility("content", readable);
        changeSection.setRowVisibility("state", !readable);
        updateControl(readFile, view.controls().get(Action.RETRY_DIFF));
        contentState.setName(switch (view.contentState()) {
            case EMPTY -> "Choose A File";
            case IDLE -> "Saved Content Is Not Loaded";
            case LOADING -> "Reading Saved Content";
            case FAILED -> "Could Not Read This File";
            case UNAVAILABLE -> "Text Preview Is Unavailable";
            case READY -> "";
        });
        contentState.setDescription(view.document() == null ? view.diffSummary() : view.document().detail());
    }

    private void updateEvents(RewindView view) {
        if (!admittedEvents.equals(view.events())) {
            admittedEvents = view.events();
            List<PopupWidget.PopupRow> rows = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (RewindView.Event event : admittedEvents.reversed()) {
                ids.add(event.id());
                MountableButtonWidget widget = eventRows.computeIfAbsent(event.id(), id -> {
                    MountableButtonWidget created = row("", "", "history.png");
                    created.setOnClick(() -> openPoint(id));
                    created.selectable = true;
                    return created;
                });
                widget.setName(event.label());
                widget.setDescription(event.hint());
                rows.add(pointRows.computeIfAbsent(event.id(), id -> new PopupWidget.PopupRow.Builder("", widget).id(id).minHeight(30).build()));
            }
            eventRows.keySet().retainAll(ids);
            pointRows.keySet().retainAll(ids);
            rows.add(noPointsRow);
            historySection.setRows(rows);
        } else if (historySection.getRows().isEmpty()) historySection.addRow(noPointsRow);
        for (Map.Entry<String, MountableButtonWidget> entry : eventRows.entrySet()) {
            boolean selected = entry.getKey().equals(view.selectedId());
            entry.getValue().setSelected(selected);
            entry.getValue().setAccent(selected ? ThemeManager.getDefaultAccent() : null);
            entry.getValue().setActive(view.browseable());
        }
        filterPoints();
    }

    private void filterPoints() {
        if (!built) return;
        boolean fileEmpty = pointQuery.isBlank() && admittedEvents.isEmpty() && !controller.fileHistoryPath().isBlank();
        noPoints.setName(fileEmpty ? "No Saved Changes For This File" : "No Matching Points");
        noPoints.setDescription(fileEmpty ? controller.fileHistoryPath() : "Try A Different Search");
        boolean matches = false;
        for (RewindView.Event event : admittedEvents) {
            boolean visible = pointQuery.isBlank() || (event.label() + " " + event.hint()).toLowerCase(Locale.ROOT).contains(pointQuery);
            historySection.setRowVisibility(event.id(), visible);
            matches |= visible;
        }
        historySection.setRowVisibility("empty", !matches);
        fitHistory();
        history.updateWidgetPositions();
    }

    private void fitHistory() {
        if (historySection.isCollapsed) return;
        int trackingHeight = trackingSection.isVisible() ? trackingSection.getHeight() + 4 : 0;
        int noticeHeight = historyNotice.isVisible() ? Math.min(80, historyNotice.getHeight()) + 4 : 0;
        historySection.fitContentHeight(Math.max(70, history.getHeight() - trackingHeight - noticeHeight - 12));
    }

    private void updateFileState() {
        noFiles.setName(admittedFiles == null || admittedFiles.isEmpty() ? "No Changed Files" : "No Files Match");
        noFiles.setDescription(admittedFiles == null || admittedFiles.isEmpty() ? "This Point Has No File Changes" : "Clear Search To Show All Files");
        if (files.container().getWidgets().isEmpty()) files.container().addWidget(noFiles);
    }

    private void updateFileTimeline(RewindView view) {
        if (!admittedFileEvents.equals(view.fileEvents())) {
            admittedFileEvents = view.fileEvents();
            timeline.setEvents(admittedFileEvents.stream().map(event -> new TimelineWidget.Event(event.id(), event.position(), event.label(), event.hint())).toList());
        }
        timeline.setSelectedId(view.selectedId());
        timeline.setActive(view.browseable() && admittedFileEvents.size() > 1);
        fileHistorySection.setVisible(!view.inspectedPath().isBlank() && admittedFileEvents.size() > 1);
        fileHistorySection.setTitleBadge(admittedFileEvents.size() + " Versions");
    }

    private void updateDocument(RewindDiffDocument next, String path) {
        if (!languagePath.equals(path)) {
            languagePath = path;
            editor.setLanguage(EditorLanguageRegistry.detect(path));
        }
        if (document == next) {
            syntax.prepare();
            restoreEditorScroll(path);
            return;
        }
        document = next;
        if (diffPlugin != null) editor.unregisterPlugin(diffPlugin);
        diffPlugin = null;
        syntax.setLineTypes(document != null && document.comparable() ? document.lineTypes() : Map.of());
        editor.setText(document == null ? "" : document.text());
        syntax.prepare();
        if (document != null && document.comparable()) {
            diffPlugin = new DiffPlugin(document.lineTypes());
            editor.registerPlugin(diffPlugin);
        }
        restoreEditorScroll(path);
    }

    private void restoreEditorScroll(String path) {
        if (!restorePointScroll || activePoint == null || document == null) return;
        restorePointScroll = false;
        if (!path.equals(activePoint.path)) return;
        editor.setScrollOffsetX(activePoint.editorX);
        editor.setScrollOffsetY(activePoint.editorY);
        changes.setScrollOffset(activePoint.scroll);
    }

    private void reviewRestore() {
        List<String> selected = fileTree.selectedPaths();
        if (restoreAction == Action.PREVIEW_FILE && !selected.isEmpty()) controller.reviewFiles(selected);
        else controller.dispatch(restoreAction);
    }

    private static Action recoveryAction(RewindView view) {
        return view.restoreAction() == Action.RECOVER || view.restoreAction() == Action.RETRY ? view.restoreAction() : Action.REFRESH;
    }

    private boolean changesActive() {
        return tabs().getActiveTab() != null && tabs().getActiveTab().getContainer() == changes;
    }

    private void openPoint(String id) {
        String title = controller.pointTitle(id);
        if (title == null) return;
        PointTab point = pointTabs.get(id);
        if (point == null) {
            TabsManager.Tab tab = tabs().addTab(title, changes, "history.png");
            tab.setData(id);
            point = new PointTab(tab);
            pointTabs.put(id, point);
        }
        point.selected = id;
        tabs().setActiveTab(tabs().getTabs().indexOf(point.tab));
    }

    private void syncPoints() {
        for (Map.Entry<String, PointTab> entry : List.copyOf(pointTabs.entrySet())) {
            String title = controller.pointTitle(entry.getKey());
            if (title == null) tabs().removeTab(tabs().getTabs().indexOf(entry.getValue().tab));
            else if (!title.equals(entry.getValue().tab.getName())) entry.getValue().tab.setName(title);
        }
        String selected = controller.view().selectedId();
        if (activePoint != null && selected != null) activePoint.selected = selected;
    }

    private void savePointView() {
        if (activePoint == null) return;
        activePoint.query = fileQuery;
        activePoint.tree = fileTree.saveView();
        activePoint.scroll = changes.getScrollOffset();
        if (document != null) {
            activePoint.path = languagePath;
            activePoint.editorX = editor.getScrollOffsetX();
            activePoint.editorY = editor.getScrollOffsetY();
        }
    }

    private void closePoint(TabsManager.Tab tab) {
        if (!(tab.getData() instanceof String id)) return;
        pointTabs.remove(id);
        tabs().previousTabs.remove(tab);
        if (tabs().previousTab == tab) tabs().previousTab = null;
        controller.forgetPoint(id);
    }

    private void selectTab(TabsManager.Tab tab) {
        if (!built) return;
        PointTab next = tab.getData() instanceof String id ? pointTabs.get(id) : null;
        if (next != activePoint) {
            savePointView();
            activePoint = next;
            restorePointView = next != null;
            restorePointScroll = next != null;
            if (next != null) fileQuery = next.query;
        }
        getContainerLifecycle().selectContainer(tab.getContainer());
        if (activePoint != null) controller.selectEvent(activePoint.selected);
        fileTree.setActive(changesActive() && controller.view().browseable());
        if (header().searchBox instanceof TextInputWidget input) {
            String query = changesActive() ? fileQuery : pointQuery;
            if (!Objects.equals(input.getText(), query)) input.setText(query);
        }
        refreshView();
        updatePositions();
    }

    @Override
    protected boolean isSidePanelActive(SidePanel panel) {
        return panel != files || built && changesActive();
    }

    @Override
    protected void onSidePanelWidthChanged() {
        super.onSidePanelWidthChanged();
        updatePositions();
    }

    @Override
    public void updatePositions() {
        super.updatePositions();
        if (!built) return;
        files.y(54).height(Math.max(60, height - 59));
        if (changesActive() && controller.view().state() == RewindView.State.HISTORY) {
            if (!files.isAvailable()) files.show();
        } else if (files.isAvailable()) files.hideImmediately();
        tabs().layoutBounds(5, 31, Math.max(80, width - 10), 18);
        int left = changesActive() ? files.layoutWidth(5) : 5;
        history.bounds(5, 54, Math.max(100, width - 10), Math.max(80, height - 59));
        changes.bounds(left, 54, Math.max(100, width - left - 5), Math.max(80, height - 59));
        fitHistory();
        fileTree.layout();
        int restoreHeight = restoreSection.isVisible() ? 96 : 0;
        int noticeHeight = changeNotice.isVisible() ? 60 : 0;
        int timelineHeight = fileHistorySection.isVisible() ? 44 : 0;
        int notesHeight = document != null && !document.detail().isBlank() ? 38 : 0;
        editor.setHeight(Math.max(80, changes.getHeight() - restoreHeight - noticeHeight - timelineHeight - notesHeight - 78));
        history.updateWidgetPositions();
        changes.updateWidgetPositions();
    }

    private static void addRow(Setting setting, String id, AnimatedWidget widget) {
        setting.addRow(new PopupWidget.PopupRow.Builder("", widget).id(id).minHeight(widget.getHeight()).build());
    }

    private static MountableButtonWidget row(String name, String description, String icon) {
        MountableButtonWidget widget = new MountableButtonWidget.Builder(name).description(description).iconPath(icon).build();
        widget.setHeight(30);
        return widget;
    }

    private static void updateControl(AnimatedWidget widget, Control control) {
        widget.setActive(control != null && control.active());
        widget.setVisible(control != null && control.visible());
    }

    private void dispose() {
        if (closed) return;
        closed = true;
        controller.close();
        pointTabs.clear();
        activePoint = null;
    }

    private static final class PointTab {
        private final TabsManager.Tab tab;
        private FileChangesTreeWidget.ViewState tree;
        private String selected;
        private String query = "";
        private String path = "";
        private float editorX;
        private float editorY;
        private float scroll;

        private PointTab(TabsManager.Tab tab) {
            this.tab = tab;
            selected = (String) tab.getData();
        }
    }

    @Override
    public boolean keyPressed(ReKeyEvent event) {
        if (super.keyPressed(event)) return true;
        if (event.key() != ReKey.ESCAPE) return false;
        if (!event.repeat()) close();
        return event.finish(true);
    }

    @Override
    public void close() {
        dispose();
        ScreenManager manager = ScreenManager.getInstance();
        manager.goBack(this, parent);
        manager.discardHistoryScreen(this);
    }

    @Override
    public void removed() {
        dispose();
        super.removed();
    }
}
