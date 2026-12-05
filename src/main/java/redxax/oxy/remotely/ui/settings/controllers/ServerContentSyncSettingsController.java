package redxax.oxy.remotely.ui.settings.controllers;

import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.ApplyOutcome;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.InstanceOption;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.LinkConfig;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.PlanPreview;
import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider.StateSnapshot;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.settings.Setting;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.PopupWidget.PopupRow;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

public final class ServerContentSyncSettingsController {
    private static final String SYNC_ROW_ID = "relaunchedSyncRow";
    private static final int MAX_PREVIEW_ITEMS = 25;

    private final Supplier<Screen> popupOwner;
    private final ServerContentSyncProvider provider;
    private final Consumer<StateSnapshot> listener;

    private final Setting setting = new Setting.Builder("Relaunched Sync").build();

    private MountableButtonWidget unlinkedRowWidget;
    private PopupRow unlinkedRow;

    private MountableButtonWidget linkedRowWidget;
    private SquareButtonWidget syncNowButton;
    private SquareButtonWidget viewChangesButton;
    private SquareButtonWidget editSettingsButton;
    private SquareButtonWidget unlinkButton;
    private PopupRow linkedRow;

    private StateSnapshot snapshot;
    private StateSnapshot queuedSnapshot;
    private boolean snapshotScheduled;

    private List<InstanceOption> discoveredInstances = List.of();
    private InstanceOption lastSelectedInstance;
    private RelaunchedSyncPopup configPopup;

    private boolean saving;
    private boolean unlinking;
    private boolean checking;
    private boolean applying;
    private Notification applyNotice;
    private long actionGeneration;
    private long checkGeneration;

    private PopupWidget changesPopup;
    private boolean closed;

    public ServerContentSyncSettingsController(Supplier<Screen> popupOwner, ServerContentSyncProvider provider) {
        this.popupOwner = Objects.requireNonNull(popupOwner, "popupOwner");
        this.provider = provider == null ? ServerContentSyncProvider.unavailable("Sync From Relaunched Is Unavailable") : provider;
        this.snapshot = this.provider.snapshot();
        if (!this.provider.available()) {
            this.listener = null;
            String reason = this.provider.unavailableReason();
            setting.addRow("", message("Sync From Relaunched Unavailable",
                    reason == null || reason.isBlank() ? "Sync From Relaunched Is Unavailable" : reason));
            return;
        }
        buildCardWidgets();
        this.listener = this::receiveSnapshot;
        this.provider.addListener(this.listener);
        this.provider.instanceSource().listRelaunchedInstances(false).whenComplete((options, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || failure != null || options == null) return;
            discoveredInstances = options;
            updateCard();
        }));
        updateCard();
    }

    public List<Setting> getSettings() {
        if (closed) return List.of();
        if (provider.available()) updateCard();
        return List.of(setting);
    }

    public void cleanup() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            queuedSnapshot = null;
            actionGeneration++;
            checkGeneration++;
        }
        if (listener != null) provider.removeListener(listener);
        closeConfigPopup();
        closeChangesPopup();
        clearRows(setting.getRows());
        setting.setRows(List.of());
    }

    private void buildCardWidgets() {
        unlinkedRowWidget = new MountableButtonWidget.Builder("Sync From Relaunched")
                .description("Link A Relaunched Instance To Keep Mods And Configs In Sync")
                .iconPath("miniRelaunched.png")
                .onClick(this::openConfigPopup)
                .build();
        unlinkedRow = new PopupRow.Builder("", unlinkedRowWidget).id(SYNC_ROW_ID).build();

        syncNowButton = new SquareButtonWidget.Builder()
                .imagePath("download.png")
                .hint("Sync Now")
                .accentType(ThemeManager.getAccent("calm"))
                .size(18, 18)
                .onClick(this::applySync)
                .build();
        viewChangesButton = new SquareButtonWidget.Builder()
                .imagePath("explorer.png")
                .hint("View Changes")
                .size(18, 18)
                .onClick(this::openChangesPopup)
                .build();
        editSettingsButton = new SquareButtonWidget.Builder()
                .imagePath("edit.png")
                .hint("Sync Settings")
                .accentType(ThemeManager.getAccent("calm"))
                .size(18, 18)
                .onClick(this::openConfigPopup)
                .build();
        unlinkButton = new SquareButtonWidget.Builder()
                .imagePath("unmerge.png")
                .hint("Unlink")
                .accentType(ThemeManager.getAccent("danger"))
                .size(18, 18)
                .onClick(this::unlink)
                .build();
        linkedRowWidget = new MountableButtonWidget.Builder("Relaunched Sync")
                .description("Automatic • Up To Date")
                .iconPath("miniRelaunched.png")
                .addButton(syncNowButton)
                .addButton(viewChangesButton)
                .addButton(editSettingsButton)
                .addButton(unlinkButton)
                .build();
        linkedRow = new PopupRow.Builder("", linkedRowWidget).id(SYNC_ROW_ID).build();
    }

    private void receiveSnapshot(StateSnapshot next) {
        synchronized (this) {
            if (closed) return;
            queuedSnapshot = next;
            if (snapshotScheduled) return;
            snapshotScheduled = true;
        }
        ScreenManager.getInstance().execute(this::publishSnapshot);
    }

    private void publishSnapshot() {
        StateSnapshot next;
        synchronized (this) {
            snapshotScheduled = false;
            if (closed) return;
            next = queuedSnapshot;
        }
        snapshot = next != null ? next : provider.snapshot();
        if (applyNotice != null && snapshot != null && snapshot.syncing() && !snapshot.statusMessage().isBlank()) {
            applyNotice.update().description(snapshot.statusMessage());
        }
        updateCard();
    }

    private void updateCard() {
        if (closed || !provider.available()) return;
        boolean busy = isBusy();
        if (configPopup != null) configPopup.setBusy(busy);
        if (!isLinked(snapshot)) {
            unlinkedRowWidget.setActive(!busy);
            if (!setting.getRows().equals(List.of(unlinkedRow))) setting.setRows(List.of(unlinkedRow));
            return;
        }
        LinkConfig link = snapshot.link();
        InstanceOption instance = ServerContentSyncProvider.SOURCE_LOCAL_INSTANCE.equalsIgnoreCase(link.sourceKind())
                ? linkedInstance(link.sourceId()) : null;
        PlanPreview plan = snapshot.pendingPlan();
        boolean hasDetails = plan != null && (plan.hasChanges() || !plan.unavailable().isEmpty());

        String title = linkedDisplayName(link);
        linkedRowWidget.setName(title);
        linkedRowWidget.setMessage(title);
        linkedRowWidget.setDescription(linkedDescription(snapshot));
        linkedRowWidget.setIcon(instance != null && instance.customIcon() ? instance.icon() : ServerContentSyncProvider.RELAUNCHED_ICON);

        syncNowButton.setActive(!busy);
        viewChangesButton.setVisible(hasDetails);
        viewChangesButton.setActive(!busy && hasDetails);
        editSettingsButton.setActive(!busy);
        unlinkButton.setActive(!busy);

        if (!setting.getRows().equals(List.of(linkedRow))) setting.setRows(List.of(linkedRow));
    }

    private void openConfigPopup() {
        if (closed || !provider.available() || isBusy()) return;
        Screen owner = resolveOwnerScreen();
        if (owner == null) return;
        closeConfigPopup();
        closeChangesPopup();

        LinkConfig existing = isLinked(snapshot) ? snapshot.link() : null;
        configPopup = RelaunchedSyncPopup.show(owner, provider.instanceSource(), existing, true,
                existing == null ? "Link & Sync" : "Save", this::saveConfig);
    }

    private void saveConfig(RelaunchedSyncPopup.Selection selection) {
        configPopup = null;
        if (closed || isBusy()) return;
        LinkConfig config = selection.link();
        boolean wasLinked = isLinked(snapshot);
        saving = true;
        long generation = ++actionGeneration;
        updateCard();
        provider.saveLink(config).whenComplete((saved, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || generation != actionGeneration) return;
            saving = false;
            if (failure != null) {
                Notification.error("Relaunched Sync Failed", errorMessage(failure, "Could Not Save Sync Link"), failure);
                updateCard();
                return;
            }
            StateSnapshot current = provider.snapshot();
            if (saved != null && (current == null || current.link() == null)) {
                snapshot = new StateSnapshot(true, "", saved, current != null && current.syncing(),
                        current == null ? "" : current.statusMessage(),
                        current == null ? null : current.pendingPlan(),
                        current == null ? "" : current.lastError(),
                        current == null ? 0L : current.lastCheckedAt());
            } else {
                snapshot = current;
            }
            lastSelectedInstance = selection.instance();
            updateCard();
            if (wasLinked) {
                new Notification("Relaunched Sync Saved", config.sourceName(), Notification.Type.SUCCESS);
                checkNow();
            } else {
                applySync();
            }
        }));
    }

    private void unlink() {
        if (closed || isBusy() || !isLinked(snapshot)) return;
        closeConfigPopup();
        closeChangesPopup();
        unlinking = true;
        long generation = ++actionGeneration;
        updateCard();
        provider.unlink().whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || generation != actionGeneration) return;
            unlinking = false;
            if (failure != null) {
                Notification.error("Unlink Failed", errorMessage(failure, "Could Not Unlink Relaunched Sync"), failure);
                updateCard();
                return;
            }
            snapshot = provider.snapshot();
            new Notification("Relaunched Sync Unlinked", "Server Is No Longer Linked To A Relaunched Source", Notification.Type.INFO);
            updateCard();
        }));
    }

    private void checkNow() {
        if (closed || checking || isBusy()) return;
        checking = true;
        long generation = ++checkGeneration;
        updateCard();
        provider.checkNow().whenComplete((plan, failure) -> ScreenManager.getInstance().execute(() -> {
            if (closed || generation != checkGeneration) return;
            checking = false;
            snapshot = provider.snapshot();
            updateCard();
        }));
    }

    private void applySync() {
        if (closed || isBusy() || !isLinked(snapshot)) return;
        closeChangesPopup();
        applying = true;
        long generation = ++actionGeneration;
        updateCard();
        Notification progress = new Notification.Builder()
                .message("Syncing Content")
                .description("Applying Changes To Server")
                .type(Notification.Type.INFO)
                .loading(true)
                .autoSlideOut(false)
                .build();
        applyNotice = progress;
        provider.applyNow(true).whenComplete((outcome, failure) -> ScreenManager.getInstance().execute(() -> {
            applyNotice = null;
            if (closed || generation != actionGeneration) {
                progress.update().loading(false).autoSlideOut(true);
                return;
            }
            applying = false;
            snapshot = provider.snapshot();
            updateCard();
            if (failure != null) {
                progress.update()
                        .message("Content Sync Failed")
                        .description(errorMessage(failure, "Could Not Apply Content Sync"))
                        .type(Notification.Type.ERROR)
                        .cause(failure)
                        .loading(false)
                        .autoSlideOut(true);
                return;
            }
            if (outcome == null) {
                progress.update()
                        .message("Content Synced")
                        .description("Server Content Is Up To Date")
                        .type(Notification.Type.SUCCESS)
                        .loading(false)
                        .autoSlideOut(true);
                return;
            }
            String status = outcome.status().toUpperCase(Locale.ROOT);
            if ("FAILED".equals(status) || "ERROR".equals(status)) {
                progress.update()
                        .message("Content Sync Failed")
                        .description(outcome.message().isBlank() ? "Could Not Apply Content Sync" : outcome.message())
                        .type(Notification.Type.ERROR)
                        .loading(false)
                        .autoSlideOut(true);
            } else if ("WAITING".equals(status) || "DEFERRED".equals(status) || "PENDING".equals(status)) {
                progress.update()
                        .message("Waiting For Server To Stop")
                        .description(outcome.message().isBlank() ? "Changes Will Apply Once The Server Stops" : outcome.message())
                        .type(Notification.Type.INFO)
                        .loading(false)
                        .autoSlideOut(true);
            } else {
                progress.update()
                        .message(outcome.unavailable() > 0 ? "Content Sync Finished With Skipped Files" : "Content Synced")
                        .description(formatOutcomeSummary(outcome))
                        .type(Notification.Type.SUCCESS)
                        .loading(false)
                        .autoSlideOut(true);
            }
        }));
    }

    private void openChangesPopup() {
        if (closed || snapshot == null || snapshot.pendingPlan() == null) return;
        PlanPreview plan = snapshot.pendingPlan();
        Screen owner = resolveOwnerScreen();
        if (owner == null) return;
        closeChangesPopup();
        int width = Math.min(540, Math.max(300, owner.width - 40));
        PopupWidget.Builder builder = new PopupWidget.Builder("Pending Content Changes")
                .width(width)
                .setMinSize(300, 180)
                .setAntiOutOfBound(true)
                .setResizable(true)
                .virtualizeRows(true)
                .padding(6)
                .rowGap(4)
                .onClose(this::closeChangesPopup);
        String sourceLabel = !plan.sourceName().isBlank() ? plan.sourceName() : linkedDisplayName(snapshot.link());
        String uploadSuffix = plan.uploadBytes() > 0 ? " • Upload " + formatBytes(plan.uploadBytes()) : "";
        MountableButtonWidget summary = new MountableButtonWidget.Builder(sourceLabel.isBlank() ? "Relaunched Sync" : sourceLabel)
                .description(formatPlanSummary(plan) + uploadSuffix)
                .build();
        builder.addRow("", summary);
        boolean anyListed = false;
        anyListed |= addChangeSection(builder, "Added", "", plan.addedPaths());
        anyListed |= addChangeSection(builder, "Updated", "", plan.updatedPaths());
        anyListed |= addChangeSection(builder, "Removed", "", plan.removedPaths());
        anyListed |= addChangeSection(builder, "Preserved Conflicts", "Kept Existing Server Files", plan.preservedConflicts());
        anyListed |= addChangeSection(builder, "Client-Only Skipped", "Skipped Automatically For Servers", plan.skippedClientOnly());
        anyListed |= addChangeSection(builder, "Files Unavailable On Remote Host", plan.blocked()
                ? "Sync Needs Every Required Mod Or Plugin" : "Existing Server Files Will Be Kept", plan.unavailable());
        if (!anyListed) {
            builder.addRow("", message("No Pending Changes", "Server Content Matches The Linked Source"));
        }
        if (plan.hasChanges() && !plan.blocked()) {
            builder.addTitleAction("Sync Now", this::applySync, PopupWidget.TitleActionRole.PRIMARY);
        }
        PopupWidget popup = builder.build();
        popup.setOwnerScreen(owner);
        popup.setAnimateLayout(false);
        popup.fitContentHeight(Math.max(160, ScreenManager.getInstance().getDesktopWorkArea().height() - 40));
        popup.centerOnOwner();
        changesPopup = popup;
        popup.show();
    }

    private boolean addChangeSection(PopupWidget.Builder builder, String title, String subtitle, List<String> paths) {
        if (paths == null || paths.isEmpty()) return false;
        builder.addRow("", message(title + " (" + paths.size() + ")", subtitle));
        int limit = Math.min(paths.size(), MAX_PREVIEW_ITEMS);
        for (int index = 0; index < limit; index++) {
            String path = paths.get(index);
            if (path == null || path.isBlank()) continue;
            builder.addRow("", message(path, ""));
        }
        if (paths.size() > limit) {
            builder.addRow("", message("+" + (paths.size() - limit) + " More", ""));
        }
        return true;
    }

    private void closeConfigPopup() {
        RelaunchedSyncPopup existing = configPopup;
        configPopup = null;
        if (existing != null) existing.close();
    }

    private void closeChangesPopup() {
        PopupWidget existing = changesPopup;
        changesPopup = null;
        if (existing != null) {
            clearRows(existing.getRows());
            existing.hide();
        }
    }

    private String linkedDescription(StateSnapshot current) {
        if (current.syncing() && !current.statusMessage().isBlank()) return current.statusMessage();
        if (applying || current.syncing()) return "Syncing...";
        if (!current.lastError().isBlank()) return current.lastError();
        if (isWaitingForStop(current)) return "Waiting For Server To Stop";
        String behaviorLabel = RelaunchedSyncPopup.SyncBehavior.fromPolicy(current.link().applyPolicy()).label();
        if (checking) return behaviorLabel + " • Checking...";
        PlanPreview plan = current.pendingPlan();
        if (plan != null && (plan.hasChanges() || !plan.unavailable().isEmpty())) return behaviorLabel + " • " + formatPlanSummary(plan);
        if (!current.statusMessage().isBlank()) return behaviorLabel + " • " + current.statusMessage();
        return behaviorLabel + " • Up To Date";
    }

    private boolean isWaitingForStop(StateSnapshot current) {
        String text = current.statusMessage().toLowerCase(Locale.ROOT);
        return text.contains("waiting") && text.contains("stop");
    }

    private InstanceOption linkedInstance(String id) {
        InstanceOption selected = lastSelectedInstance;
        if (selected != null && (id.equals(selected.id()) || id.equals(selected.path()))) return selected;
        return RelaunchedSyncPopup.findInstance(discoveredInstances, id);
    }

    private boolean isBusy() {
        return saving || unlinking || applying || (snapshot != null && snapshot.syncing());
    }

    private static boolean isLinked(StateSnapshot current) {
        return current != null && current.link() != null && !current.link().sourceId().isBlank();
    }

    private static String linkedDisplayName(LinkConfig link) {
        if (link == null) return "";
        return !link.sourceName().isBlank() ? link.sourceName() : link.sourceId();
    }

    private static String formatPlanSummary(PlanPreview plan) {
        if (plan == null) return "Up To Date";
        List<String> parts = new ArrayList<>();
        if (!plan.addedPaths().isEmpty()) parts.add("+" + plan.addedPaths().size() + " Added");
        if (!plan.updatedPaths().isEmpty()) parts.add(plan.updatedPaths().size() + " Updated");
        if (!plan.removedPaths().isEmpty()) parts.add("-" + plan.removedPaths().size() + " Removed");
        if (!plan.preservedConflicts().isEmpty()) parts.add(plan.preservedConflicts().size() + " Preserved");
        if (!plan.skippedClientOnly().isEmpty()) parts.add(plan.skippedClientOnly().size() + " Client-Only Skipped");
        if (!plan.unavailable().isEmpty()) parts.add(plan.unavailable().size() + " Unavailable On Remote Host");
        if (!parts.isEmpty()) return String.join(", ", parts);
        return !plan.summary().isBlank() ? plan.summary() : "Up To Date";
    }

    private static String formatOutcomeSummary(ApplyOutcome outcome) {
        if (outcome == null) return "Server Content Is Up To Date";
        List<String> parts = new ArrayList<>();
        if (outcome.installed() > 0) parts.add("+" + outcome.installed() + " Installed");
        if (outcome.removed() > 0) parts.add("-" + outcome.removed() + " Removed");
        if (outcome.preserved() > 0) parts.add(outcome.preserved() + " Preserved");
        if (outcome.skippedClientOnly() > 0) parts.add(outcome.skippedClientOnly() + " Client-Only Skipped");
        if (outcome.unavailable() > 0) parts.add(outcome.unavailable() + " Unavailable On Remote Host");
        if (!parts.isEmpty()) return String.join(", ", parts);
        return !outcome.message().isBlank() ? outcome.message() : "Server Content Is Up To Date";
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.ROOT, "%.2f GiB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    private Screen resolveOwnerScreen() {
        Screen owner = popupOwner.get();
        return owner != null ? owner : ScreenManager.getInstance().getCurrentScreen();
    }

    private static MountableButtonWidget message(String title, String description) {
        return new MountableButtonWidget.Builder(title).description(description).hiddenText(description).build();
    }

    private static void clearRows(List<PopupRow> rows) {
        rows.forEach(row -> row.getWidgets().forEach(WidgetCleanup::cleanup));
    }

    private static String errorMessage(Throwable failure, String fallback) {
        Throwable current = failure;
        while (current != null && current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        String text = current == null ? null : current.getMessage();
        return text == null || text.isBlank() ? fallback : text;
    }
}
