package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.InstanceOption;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.InstanceSource;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.LinkConfig;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.screens.PopupOverlay;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.util.List;
import java.util.function.Consumer;

import static redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.MODE_LIVE;
import static redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.POLICY_AUTO_WHEN_STOPPED;
import static redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.POLICY_AUTO_WITH_RESTART;
import static redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.POLICY_MANUAL;
import static redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.RELAUNCHED_ICON;
import static redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.SOURCE_LOCAL_INSTANCE;
import static redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.SOURCE_TRACKED_PACK;

public final class RelaunchedSyncPopup implements AutoCloseable {
    private static final String PACK_PREFIX = "relaunched://modpack/";
    private static final int CONTROL_WIDTH = 175;
    private static final int CONTROL_HEIGHT = 20;
    private static final int ENTRY_HEIGHT = 22;

    enum SyncBehavior {
        AUTOMATIC("Automatic", POLICY_AUTO_WHEN_STOPPED, "Syncs Changes Automatically When The Server Is Stopped"),
        MANUAL("Manual", POLICY_MANUAL, "Shows Pending Changes Until You Click Sync Now"),
        AUTOMATIC_RESTART("Automatic + Restart", POLICY_AUTO_WITH_RESTART, "Restarts The Server To Apply Changes Automatically");

        private static final List<SyncBehavior> OPTIONS = List.of(values());
        private final String label;
        private final String policy;
        private final String description;

        SyncBehavior(String label, String policy, String description) {
            this.label = label;
            this.policy = policy;
            this.description = description;
        }

        String label() {
            return label;
        }

        static SyncBehavior fromPolicy(String policy) {
            if (POLICY_MANUAL.equalsIgnoreCase(policy)) return MANUAL;
            if (POLICY_AUTO_WITH_RESTART.equalsIgnoreCase(policy)) return AUTOMATIC_RESTART;
            return AUTOMATIC;
        }
    }

    public record Selection(LinkConfig link, InstanceOption instance) { }

    private final Screen owner;
    private final InstanceSource source;
    private final Consumer<Selection> onSubmit;
    private final PopupWidget popup;
    private final IconButton instanceButton;
    private final IconButton filesButton;
    private final TextInputWidget packInput;
    private final AnimatedButton switchSource;
    private final AnimatedButton primary;

    private List<InstanceOption> instances = List.of();
    private ItemSelectorWidget selector;
    private PopupWidget filesPopup;
    private String instanceId = "";
    private String instanceName = "";
    private List<String> included = List.of();
    private List<String> excluded = List.of();
    private SyncBehavior behavior;
    private boolean trackedPack;
    private boolean loading;
    private boolean loadFailed;
    private boolean choosingFiles;
    private boolean busy;
    private boolean closed;

    public static RelaunchedSyncPopup show(Screen owner, InstanceSource source, LinkConfig original, boolean allowTrackedPack,
                                            String primaryLabel, Consumer<Selection> onSubmit) {
        RelaunchedSyncPopup view = new RelaunchedSyncPopup(owner, source, original, allowTrackedPack, primaryLabel, onSubmit);
        view.popup.centerOnOwner();
        view.popup.show();
        view.loadInstances(false);
        return view;
    }

    private RelaunchedSyncPopup(Screen owner, InstanceSource source, LinkConfig original, boolean allowTrackedPack,
                                String primaryLabel, Consumer<Selection> onSubmit) {
        this.owner = owner;
        this.source = source;
        this.onSubmit = onSubmit;
        trackedPack = allowTrackedPack && original != null && SOURCE_TRACKED_PACK.equalsIgnoreCase(original.sourceKind());
        if (original != null && SOURCE_LOCAL_INSTANCE.equalsIgnoreCase(original.sourceKind())) {
            instanceId = original.sourceId();
            instanceName = original.sourceName();
            included = original.includedFiles();
            excluded = original.excludedFiles();
        }
        behavior = SyncBehavior.fromPolicy(original == null ? "" : original.applyPolicy());

        instanceButton = new IconButton.Builder().identifier(RELAUNCHED_ICON).label("Select Instance")
                .size(CONTROL_WIDTH, CONTROL_HEIGHT).iconSize(12).iconPadding(5)
                .onClick(this::openSelector).build();
        DropDownWidget<SyncBehavior> behaviorDropdown = new DropDownWidget.Builder<>(SyncBehavior.OPTIONS)
                .displayFunction(SyncBehavior::label).selectedItem(behavior)
                .size(CONTROL_WIDTH, CONTROL_HEIGHT).hint(behavior.description).build();
        behaviorDropdown.setOnSelectionChanged(selected -> {
            if (selected == null) return;
            behavior = selected;
            behaviorDropdown.setHint(selected.description);
        });
        filesButton = new IconButton.Builder().imagePath("explorer.png").label("Choose Files")
                .size(CONTROL_WIDTH, CONTROL_HEIGHT).onClick(this::chooseFiles).build();

        packInput = allowTrackedPack ? new TextInputWidget.Builder().placeholder("Pack Slug")
                .text(trackedPack ? original.sourceId() : "").size(CONTROL_WIDTH, CONTROL_HEIGHT)
                .onChange(text -> updateButtons()).onEnter(this::submit).build() : null;
        switchSource = allowTrackedPack ? new AnimatedButton.Builder().label("Use Tracked Pack")
                .size(CONTROL_WIDTH, CONTROL_HEIGHT).onClick(this::toggleSource).build() : null;

        PopupWidget.Builder builder = new PopupWidget.Builder("Sync From Relaunched")
                .width(280).setResizable(false).setExpandWithDropdowns(true).setAntiOutOfBound(true)
                .onClose(this::close)
                .addRow("instance", "Instance", instanceButton);
        if (packInput != null) builder.addRow("pack", "Pack Slug", packInput);
        builder.addRow("behavior", "Behavior", behaviorDropdown).addRow("files", "Files", filesButton);
        if (switchSource != null) builder.addRow("source", "", switchSource);
        popup = builder.addTitleAction(primaryLabel, this::submit, PopupWidget.TitleActionRole.PRIMARY).build();
        primary = popup.getTitleActions().getFirst();
        popup.setOwnerScreen(owner);
        popup.setAnimateLayout(false);
        updateSource();
    }

    void setBusy(boolean busy) {
        if (closed || this.busy == busy) return;
        this.busy = busy;
        if (busy) closeSelector();
        updateButtons();
    }

    private void loadInstances(boolean refresh) {
        if (closed || loading) return;
        loading = true;
        loadFailed = false;
        populateSelector();
        source.listRelaunchedInstances(refresh).whenComplete((options, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || !popup.isManagedByOverlay() && (filesPopup == null || !filesPopup.isManagedByOverlay())) return;
            loading = false;
            loadFailed = failure != null;
            if (!loadFailed) {
                instances = options == null ? List.of() : options.stream()
                        .filter(option -> option != null && !option.id().isBlank()).toList();
                updateInstance();
            }
            populateSelector();
        }));
    }

    private void openSelector() {
        if (closed || busy || trackedPack) return;
        closeSelector();
        PopupOverlay overlay = ScreenManager.getInstance().getPopupOverlay();
        ItemSelectorWidget opened = new ItemSelectorWidget.Builder(overlay).size(210, 200)
                .entryHeight(ENTRY_HEIGHT).searchPlaceholder("Search Instances")
                .emptyMessage("No Relaunched Instances Found").build();
        selector = opened;
        opened.setLayer(900);
        opened.onClose = () -> {
            overlay.remove(opened);
            if (selector == opened) selector = null;
        };
        Screen.Point point = overlay.pointFrom(instanceButton);
        populateSelector();
        overlay.addDrawableChild(opened);
        opened.show(point.x(), point.y() + instanceButton.getHeight() + 2);
    }

    private void populateSelector() {
        ItemSelectorWidget open = selector;
        if (open == null) return;
        open.beginBatch();
        open.clearItems();
        if (loading && instances.isEmpty()) {
            addEntry(open, "Loading Instances...", Identifier.icon("reload.png"), "", "", null);
        } else {
            for (InstanceOption option : instances) {
                String label = name(option);
                addEntry(open, label, option.icon(), metadata(option),
                        (label + " " + option.minecraftVersion() + " " + option.loader()).trim(), () -> select(option));
            }
            if (loadFailed) {
                addEntry(open, "Could Not Load Instances", Identifier.icon("info.png"), "Try Refreshing The List", "", null);
            } else if (instances.isEmpty()) {
                addEntry(open, "No Relaunched Instances Found", Identifier.icon("info.png"), "Create An Instance In Relaunched First", "", null);
            }
            addEntry(open, "Refresh Instances", Identifier.icon("reload.png"), "", "refresh reload", () -> {
                loadInstances(true);
                openSelector();
            });
        }
        open.endBatch();
    }

    private static void addEntry(ItemSelectorWidget selector, String label, Identifier icon, String hint, String terms, Runnable action) {
        selector.addIconItem(label, icon, hint, terms, ENTRY_HEIGHT - 2, 2, action);
    }

    private void select(InstanceOption option) {
        if (closed || busy) return;
        if (!instanceId.equals(option.id()) && !instanceId.equals(option.path())) {
            included = List.of();
            excluded = List.of();
        }
        instanceId = option.id();
        instanceName = name(option);
        updateInstance();
    }

    private void updateInstance() {
        InstanceOption option = findInstance(instances, instanceId);
        if (option != null) instanceName = name(option);
        instanceButton.setMessage(instanceId.isBlank() ? "Select Instance" : instanceName.isBlank() ? instanceId : instanceName);
        instanceButton.setIcon(option == null ? RELAUNCHED_ICON : option.icon());
        String hint = metadata(option);
        instanceButton.setHint(hint.isBlank() ? "Choose A Relaunched Instance" : hint);
        updateButtons();
    }

    private void updateButtons() {
        String sourceId = trackedPack ? normalizeSlug(packInput.getText()) : instanceId;
        boolean hasSource = !sourceId.isBlank() && (switchSource != null || findInstance(instances, instanceId) != null);
        primary.setActive(!busy && !choosingFiles && hasSource);
        instanceButton.setActive(!busy && !choosingFiles);
        int total = included.size() + excluded.size();
        filesButton.setMessage(choosingFiles ? "Opening Files..." : total == 0 ? "Choose Files" : "Choose Files (" + total + " Custom)");
        filesButton.setActive(!busy && !choosingFiles && !instanceId.isBlank() && source.supportsFileSelection());
        filesButton.setHint(instanceId.isBlank() ? "Select An Instance First" : "Choose Which Files To Sync");
        if (switchSource != null) switchSource.setActive(!busy && !choosingFiles);
    }

    private void toggleSource() {
        if (closed || busy || choosingFiles) return;
        closeSelector();
        trackedPack = !trackedPack;
        updateSource();
    }

    private void updateSource() {
        popup.setRowVisibility("instance", !trackedPack);
        popup.setRowVisibility("files", !trackedPack);
        if (switchSource != null) {
            popup.setRowVisibility("pack", trackedPack);
            switchSource.setMessage(trackedPack ? "Use Local Instance" : "Use Tracked Pack");
        }
        updateInstance();
        popup.fitContentHeight(Math.max(160, ScreenManager.getInstance().getDesktopWorkArea().height() - 40));
    }

    private void chooseFiles() {
        if (closed || busy || choosingFiles || trackedPack || instanceId.isBlank() || !source.supportsFileSelection()) return;
        closeSelector();
        choosingFiles = true;
        updateButtons();
        source.prepareFilePicker(owner, popup, draft(), (nextIncluded, nextExcluded) -> {
            if (closed) return;
            included = nextIncluded;
            excluded = nextExcluded;
            updateButtons();
        }).whenComplete((open, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || !popup.isManagedByOverlay()) return;
            choosingFiles = false;
            updateButtons();
            if (busy) return;
            try {
                if (failure != null) {
                    Notification.error("Could Not Open Files", "Check That The Relaunched Instance Is Available", failure);
                } else if (open != null) {
                    filesPopup = open.get();
                }
            } catch (RuntimeException error) {
                Notification.error("Could Not Open Files", "Check That The Relaunched Instance Is Available", error);
            }
        }));
    }

    private LinkConfig draft() {
        String kind = trackedPack ? SOURCE_TRACKED_PACK : SOURCE_LOCAL_INSTANCE;
        String id = trackedPack ? normalizeSlug(packInput.getText()) : instanceId;
        String name = trackedPack || instanceName.isBlank() ? id : instanceName;
        return new LinkConfig(kind, id, name, MODE_LIVE, behavior.policy,
                trackedPack ? List.of() : included, trackedPack ? List.of() : excluded, "");
    }

    private void submit() {
        if (closed || busy || choosingFiles) return;
        LinkConfig link = draft();
        if (link.sourceId().isBlank()) return;
        InstanceOption instance = trackedPack ? null : findInstance(instances, instanceId);
        if (switchSource == null && instance == null) return;
        close();
        onSubmit.accept(new Selection(link, instance));
    }

    private void closeSelector() {
        ItemSelectorWidget open = selector;
        if (open != null) open.hide();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        closeSelector();
        if (filesPopup != null) filesPopup.hide();
        popup.getRows().forEach(row -> row.getWidgets().forEach(WidgetCleanup::cleanup));
        popup.hide();
    }

    static InstanceOption findInstance(List<InstanceOption> options, String id) {
        if (id == null || id.isBlank()) return null;
        for (InstanceOption option : options) {
            if (option != null && (id.equals(option.id()) || id.equals(option.path()))) return option;
        }
        return null;
    }

    private static String name(InstanceOption option) {
        return option.name().isBlank() ? option.id() : option.name();
    }

    private static String metadata(InstanceOption option) {
        if (option == null) return "";
        if (option.minecraftVersion().isBlank()) return option.loader();
        if (option.loader().isBlank()) return option.minecraftVersion();
        return option.minecraftVersion() + " • " + option.loader();
    }

    private static String normalizeSlug(String raw) {
        String slug = raw.trim();
        if (slug.regionMatches(true, 0, PACK_PREFIX, 0, PACK_PREFIX.length())) slug = slug.substring(PACK_PREFIX.length());
        while (slug.startsWith("/")) slug = slug.substring(1);
        while (slug.endsWith("/")) slug = slug.substring(0, slug.length() - 1);
        return slug.trim();
    }
}
