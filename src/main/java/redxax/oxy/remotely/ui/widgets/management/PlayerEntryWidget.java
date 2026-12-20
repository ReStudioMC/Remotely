package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.integrations.luckperms.ReSyncLuckPermsClient;
import restudio.resync.permissions.LuckPermsManagementContract.PageRequest;
import redxax.oxy.remotely.data.managed.PlayerAction;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.ui.server.WorldHistoryNavigation;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController.Actions;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController.ActionValue;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.*;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.TimeUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;


public class PlayerEntryWidget extends PlayerHeadButton {

    private UnifiedPlayer player;
    private final PlayerManagerController controller;
    private final Supplier<Screen> host;

    private String cachedPrefix = "";
    private String cachedSuffix = "";
    private String cachedGroup = "";
    private boolean lpDataRequested = false;

    private PlayerActionMenu.Controls controls;
    private final List<SquareButtonWidget> actionButtons = new ArrayList<>();
    private Actions displayedActions;

    public PlayerEntryWidget(UnifiedPlayer player, PlayerManagerController controller, Supplier<Screen> host) {
        super(player.getName(), List.of(), null);
        entrySurface = true;
        setRichText(true);
        setCursorHoverReactive(true);
        this.player = player;
        this.controller = controller;
        this.host = host;
        setHead(player.getName(), player.getUuid());
        this.ClickableWhenInactive = true;
        setHeight(30);
        iconSize = 26;
    }

    private void setupButtons() {
        controls = PlayerActionMenu.mount(this, host, () -> player, controller);
        addMountedWidget(new SquareButtonWidget.Builder().imagePath("info.png").size(18, 18).hint("Player Data")
                .accentType(ThemeManager.getAccent("calm")).onClick(this::openPlayerData).build());
        updateButtonsState();
    }

    public void update(UnifiedPlayer newPlayerState) {
        this.player = newPlayerState;
        this.name = player.getName() != null ? player.getName() : "Unknown";
        setHead(player.getName(), player.getUuid());
        if (controls != null) {
            controls.update();
            updateButtonsState();
        }
    }

    private void updateButtonsState() {
        Actions actions = controller.playerActionsSnapshot();
        if (actions != displayedActions) {
            mountedWidgets.removeAll(actionButtons);
            rebuildActionButtons(actions.values());
            mountedWidgets.addAll(0, actionButtons);
            displayedActions = actions;
            invalidatePaint();
        }
        if (actionButtons.isEmpty()) return;
        boolean commands = controller.canExecutePlayerAction("command");
        for (SquareButtonWidget button : actionButtons) button.setActive(commands);
    }

    private void rebuildActionButtons(List<ActionValue> actions) {
        for (SquareButtonWidget button : actionButtons) button.cleanup();
        actionButtons.clear();
        for (ActionValue value : actions) {
            PlayerAction action = new PlayerAction(value.name(), value.icon(), value.command());
            action.uuid = value.uuid();
            SquareButtonWidget button = new SquareButtonWidget.Builder().identifier(Identifier.icon(action.icon)).size(18, 18).hint(action.name + "\n" + action.command)
                    .onClick(() -> PlayerActionMenu.custom(host.get(), () -> player, controller, action)).build();
            actionButtons.add(button);
        }
    }

    public UnifiedPlayer getPlayer() {
        return player;
    }

    @Override
    public void tick() {
        super.tick();
        if (controls != null) {
            controls.update();
            updateButtonsState();
        }
    }

    @Override
    protected void preparePaint(IDrawContext context, int mouseX, int mouseY, float delta) {
        super.preparePaint(context, mouseX, mouseY, delta);
        if (!inViewport() || ScreenManager.getInstance().isWidgetCaptureRendering()) return;
        if (controls == null) setupButtons();
        if (!lpDataRequested) {
            ReSyncLuckPermsClient lp = controller.getLuckPermsClient();
            if (lp != null && lp.isAvailable()) {
                lpDataRequested = true;
                lp.users(new PageRequest("", 1, player.getUuid().toString())).thenAccept(page -> {
                    if (page.items().isEmpty()) return;
                    var user = page.items().getFirst();
                    ScreenManager.getInstance().execute(() -> {
                        cachedPrefix = user.prefix();
                        cachedSuffix = user.suffix();
                        cachedGroup = user.primaryGroup();
                        invalidatePaint();
                    });
                });
            }
        }

    }

    @Override
    protected void drawContent(IDrawContext ctx, int mouseX, int mouseY) {
        StringBuilder displayName = new StringBuilder();
        if (!cachedPrefix.isEmpty()) displayName.append(cachedPrefix);
        displayName.append(player.getName() != null ? player.getName() : "Unknown");
        if (!cachedSuffix.isEmpty()) displayName.append(cachedSuffix);

        name = displayName.toString().replace("&", "§");
        hiddenText = cachedGroup;

        boolean isBanned = player.getBan().getValue() != null;
        String statusText = "";
        if (isBanned) {
            String reason = player.getBan().getValue().reason();
            String expires = player.getBan().getValue().expires();
            description = "Banned For " + reason + " | Expires: " + expires;
            accentType = ThemeManager.getAccent("danger");
        } else if (player.isOnline()) {
            statusText = "Online";
            if (player.isOp()) {
                statusText += " | Operator";
                accentType = ThemeManager.getAccent("calm");
            }
            else accentType = ThemeManager.getDefaultAccent();
            active = true;
            description = statusText;
        } else {
            description = player.getOnline().getValue() == null ? "Presence Unknown" : "Offline";
            if (player.isOp()) description += " | Operator";
            long lastSeen = player.getLastSeenValue();
            if (lastSeen > 0) {
                description += " | Last seen: " + TimeUtils.timeSense(lastSeen);
            }
            accentType = ThemeManager.getDefaultAccent();
            active = false;
        }
        titleColor = player.isOnline() ? ThemeManager.getColor(ThemeColor.text) : ThemeManager.getColor(ThemeColor.textDark);
        if (controller.isWhitelistEnabled() && controller.isWhitelisted(player)) description += " | Whitelisted";

        super.drawContent(ctx, mouseX, mouseY);
    }

    private void openPlayerData() {
        WorldHistoryNavigation.openPlayer(ScreenManager.getInstance().diagnosticReportScreen(), controller, player);
    }

    @Override
    public void cleanup() {
        if (controls != null) controls.close();
        super.cleanup();
    }
}
