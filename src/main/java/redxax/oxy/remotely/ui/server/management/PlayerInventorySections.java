package redxax.oxy.remotely.ui.server.management;

import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.management.PlayerSection;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import restudio.rebase.minecraft.player.PlayerData;
import redxax.oxy.remotely.ui.widgets.management.InventoryWidget;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.widgets.MountableButtonWidget;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongConsumer;

public final class PlayerInventorySections implements AutoCloseable {
    private UnifiedPlayer player;
    private final PlayerManagerController controller;
    private final BooleanSupplier canManipulate;
    private final Runnable interactionListener;
    private final LongConsumer refreshScheduler;
    private final Function<String, MountableButtonWidget> emptyRowFactory;
    private final Map<InventoryWidget.Mode, View> views = new EnumMap<>(InventoryWidget.Mode.class);

    private static final class View {
        private final Container container;
        private final InventoryWidget inventory;
        private final MountableButtonWidget status;
        private final InventoryWidget.Mode mode;
        private boolean unavailable = true;
        private String failure;
        private PlayerData data;
        private long revision = -1L;
        private String owner;
        private String feedback;

        private View(Container container, InventoryWidget inventory, MountableButtonWidget status, InventoryWidget.Mode mode) {
            this.container = container;
            this.inventory = inventory;
            this.status = status;
            this.mode = mode;
        }
    }

    public PlayerInventorySections(UnifiedPlayer player, PlayerManagerController controller, BooleanSupplier canManipulate, Runnable interactionListener, LongConsumer refreshScheduler, Function<String, MountableButtonWidget> emptyRowFactory) {
        this.player = player;
        this.controller = controller;
        this.canManipulate = canManipulate;
        this.interactionListener = interactionListener;
        this.refreshScheduler = refreshScheduler;
        this.emptyRowFactory = emptyRowFactory;
    }

    public void retarget(UnifiedPlayer value) {
        boolean changed = !player.getUuid().equals(value.getUuid());
        player = value;
        for (View view : views.values()) {
            view.inventory.retarget(value);
            if (changed) {
                view.unavailable = true;
                view.failure = null;
                view.data = null;
                view.revision = -1L;
                view.owner = null;
                view.inventory.setVisible(false);
                view.feedback = null;
            }
        }
        updateFeedback();
    }

    public void suspend() {
        for (View view : views.values()) {
            view.inventory.suspend();
            view.inventory.setVisible(false);
            view.unavailable = true;
            view.failure = null;
            view.data = null;
            view.revision = -1L;
            view.owner = null;
            view.feedback = null;
        }
        updateFeedback();
    }

    public void cancelInteractions() {
        for (View view : views.values()) view.inventory.cancelInteraction(view.data, view.revision, view.owner);
    }

    public void render(Container container, PlayerData data, InventoryWidget.Mode mode, String searchQuery, String failure) {
        render(container, data, -1L, mode, searchQuery, failure);
    }

    public void render(Container container, PlayerData data, long revision, InventoryWidget.Mode mode, String searchQuery, String failure) {
        render(container, data, revision, null, mode, searchQuery, failure);
    }

    public void render(Container container, PlayerData data, long revision, String owner, InventoryWidget.Mode mode, String searchQuery, String failure) {
        View view = views.computeIfAbsent(mode, ignored -> {
            InventoryWidget inventory = new InventoryWidget(0, 0, container.getEffectiveWidth(), container.getHeight(), player, controller, null, mode, canManipulate, interactionListener, refreshScheduler);
            MountableButtonWidget status = emptyRowFactory.apply("Waiting For Inventory Data");
            container.layout(new ManagedLayout()).columns(1).enableSelecting(false);
            container.replaceWidgets(List.of(inventory, status));
            return new View(container, inventory, status, mode);
        });
        boolean unavailable = failure != null || data == null;
        if (view.unavailable != unavailable || !Objects.equals(view.failure, failure)) view.feedback = null;
        view.unavailable = unavailable;
        view.failure = failure;
        if (!Objects.equals(view.owner, owner) || revision < 0 || revision >= view.revision) {
            view.data = data;
            view.revision = revision;
            view.owner = owner;
        }
        view.inventory.setVisible(!unavailable);
        view.inventory.setData(data, revision, owner);
        view.inventory.setSearchQuery(searchQuery);
        updateFeedback(view);
        resize(view);
    }

    public void updateFeedback() {
        views.values().forEach(this::updateFeedback);
    }

    private void updateFeedback(View view) {
        String feedback;
        if (view.unavailable) feedback = view.failure != null ? view.failure : view.mode == InventoryWidget.Mode.INVENTORY ? "Waiting For Inventory Data" : "Waiting For Ender Chest Data";
        else if (view.revision >= 0L && canManipulate.getAsBoolean()) feedback = "";
        else {
            feedback = view.revision < 0L ? "Waiting For Inventory Revision" : controller.inventoryEditReason(player);
            if (feedback == null || feedback.isBlank()) feedback = "Inventory Is Read Only";
            if (view.inventory.isInteractionActive()) {
                PlayerManagementSnapshot snapshot = controller.getPlayerManagementService().getSnapshot(player);
                PlayerSection section = view.mode == InventoryWidget.Mode.ENDER_CHEST ? PlayerSection.ENDER_CHEST : PlayerSection.INVENTORY;
                view.data = snapshot.playerData();
                view.revision = snapshot.section(section).revision();
                view.owner = snapshot.inventoryStreamId(section);
                view.inventory.cancelInteraction(view.data, view.revision, view.owner);
            }
        }
        if (Objects.equals(view.feedback, feedback)) return;
        view.feedback = feedback;
        view.status.setName(view.unavailable ? "Inventory" : "Read Only");
        view.status.setDescription(feedback);
        view.status.setVisible(view.unavailable);
        view.container.padding(view.unavailable ? 4 : 0).verticalSpacing(view.status.isVisible() ? 4 : 0).scrolling(view.unavailable).backgroundDrawing(view.unavailable);
        resize(view);
    }

    private void resize(View view) {
        view.inventory.setSize(view.container.getEffectiveWidth(), Math.max(1, view.container.getHeight()));
        view.container.updateWidgetPositions();
    }

    public void resize() {
        views.values().forEach(this::resize);
    }

    @Override public void close() {
        views.values().forEach(view -> view.inventory.cleanup());
        views.clear();
    }
}
