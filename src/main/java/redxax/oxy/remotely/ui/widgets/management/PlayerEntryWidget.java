package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.util.BrowserSafeState;

import redxax.oxy.remotely.data.integrations.luckperms.ReSyncLuckPermsClient;
import restudio.resync.permissions.LuckPermsManagementContract.PageRequest;
import redxax.oxy.remotely.data.managed.PlayerAction;
import redxax.oxy.remotely.data.player.management.PlayerOperation;
import redxax.oxy.remotely.data.player.model.PlayerHead;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.ui.server.PlayerManagementScreen;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.*;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.TimeUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;


public class PlayerEntryWidget extends MountableButtonWidget {

    private UnifiedPlayer player;
    private final PlayerManagerController controller;
    private final PlayerHead head;

    private String cachedPrefix = "";
    private String cachedSuffix = "";
    private String cachedGroup = "";
    private boolean lpDataRequested = false;

    private SquareButtonWidget kickButton;
    private SquareButtonWidget banButton;
    private SquareButtonWidget opButton;
    private SquareButtonWidget whitelistButton;
    private SquareButtonWidget infoButton;
    private final List<SquareButtonWidget> actionButtons = new ArrayList<>();
    private boolean buttonsInitialized = false;
    private int lastActionsHash = Integer.MIN_VALUE;
    private int controlsStamp = Integer.MIN_VALUE;

    public PlayerEntryWidget(UnifiedPlayer player, PlayerManagerController controller) {
        super(player.getName(), "", "", BrowserSafeState.list(), null);
        setRichText(true);
        setCursorHoverReactive(true);
        setIconInset(0);
        this.player = player;
        this.controller = controller;
        this.head = new PlayerHead(ScreenManager.getInstance().imageAssets(), 64);
        this.head.update(player.getName(), player.getUuid());
        setIcon(Identifier.icon("steve.png"));
        this.ClickableWhenInactive = true;
        setHeight(30);
        iconSize = 26;

        setupButtons();
    }

    private void setupButtons() {
        mountedWidgets.clear();
        kickButton = new SquareButtonWidget.Builder().size(18, 18).onClick(() -> PlayerActionMenu.perform(ScreenManager.getInstance().getCurrentScreen(), player, controller, PlayerOperation.Type.KICK)).build();
        banButton = new SquareButtonWidget.Builder().size(18, 18).onClick(() -> PlayerActionMenu.perform(ScreenManager.getInstance().getCurrentScreen(), player, controller, player.getBan().getValue() == null ? PlayerOperation.Type.BAN : PlayerOperation.Type.UNBAN)).build();
        opButton = new SquareButtonWidget.Builder().size(18, 18).onClick(() -> PlayerActionMenu.perform(ScreenManager.getInstance().getCurrentScreen(), player, controller, player.isOp() ? PlayerOperation.Type.DEOP : PlayerOperation.Type.OP)).build();
        whitelistButton = new SquareButtonWidget.Builder().size(18, 18).onClick(() -> PlayerActionMenu.perform(ScreenManager.getInstance().getCurrentScreen(), player, controller, controller.isWhitelisted(player) ? PlayerOperation.Type.UNWHITELIST : PlayerOperation.Type.WHITELIST)).build();
        infoButton = new SquareButtonWidget.Builder().imagePath("info.png").size(18, 18).hint("Player Data").accentType(ThemeManager.getAccent("calm")).onClick(this::openPlayerData).build();
        updateButtonsState(controller.isServerRunning());
    }

    public void update(UnifiedPlayer newPlayerState) {
        this.player = newPlayerState;
        this.name = player.getName() != null ? player.getName() : "Unknown";
        head.update(player.getName(), player.getUuid());
        setIcon(head.image());
        boolean serverRunning = controller.isServerRunning();
        updateButtonsState(serverRunning);
    }

    private void updateButtonsState(boolean serverRunning) {
        List<PlayerAction> actions = controller.getPlayerActions();
        controlsStamp = PlayerActionMenu.stamp(player, controller);
        PlayerActionMenu.configure(kickButton, player, controller, PlayerOperation.Type.KICK);
        PlayerActionMenu.configure(banButton, player, controller, player.getBan().getValue() == null ? PlayerOperation.Type.BAN : PlayerOperation.Type.UNBAN);
        PlayerActionMenu.configure(opButton, player, controller, player.isOp() ? PlayerOperation.Type.DEOP : PlayerOperation.Type.OP);
        PlayerActionMenu.configure(whitelistButton, player, controller, controller.isWhitelisted(player) ? PlayerOperation.Type.UNWHITELIST : PlayerOperation.Type.WHITELIST);
        int actionsHash = hashActions(actions);
        if (!buttonsInitialized || actionsHash != lastActionsHash) {
            rebuildActionButtons(actions);
            mountedWidgets.clear();
            mountedWidgets.addAll(actionButtons);
            mountedWidgets.add(kickButton);
            mountedWidgets.add(banButton);
            mountedWidgets.add(opButton);
            mountedWidgets.add(whitelistButton);
            mountedWidgets.add(infoButton);
            buttonsInitialized = true;
            lastActionsHash = actionsHash;
        }
        for (SquareButtonWidget button : actionButtons) button.setActive(controller.canExecutePlayerAction("command"));
    }



    private void rebuildActionButtons(List<PlayerAction> actions) {
        for (SquareButtonWidget button : actionButtons) button.cleanup();
        actionButtons.clear();
        if (actions == null) return;
        for (PlayerAction action : actions) {
            SquareButtonWidget button = new SquareButtonWidget.Builder().identifier(Identifier.icon(action.icon)).size(18, 18).hint(action.name + "\n" + action.command)
                    .onClick(() -> PlayerActionMenu.custom(ScreenManager.getInstance().getCurrentScreen(), player, controller, action)).build();
            actionButtons.add(button);
        }
    }

    private int hashActions(List<PlayerAction> actions) {
        if (actions == null || actions.isEmpty()) return 0;
        int hash = 1;
        for (PlayerAction action : actions) {
            hash = 31 * hash + Objects.hash(action.name, action.icon, action.command);
        }
        return hash;
    }

    public UnifiedPlayer getPlayer() {
        return player;
    }

    @Override
    public void tick() {
        super.tick();
        if (controlsStamp != PlayerActionMenu.stamp(player, controller)) updateButtonsState(controller.isServerRunning());
        head.update(player.getName(), player.getUuid());
        Identifier face = head.image();
        if (!Objects.equals(getIconId(), face)) setIcon(face);

        if (!lpDataRequested) {
            ReSyncLuckPermsClient lp = controller.getLuckPermsClient();
            if (lp != null && lp.isAvailable()) {
                lpDataRequested = true;
                lp.users(new PageRequest("", 1, player.getUuid().toString())).thenAccept(page -> {
                    if (!page.items().isEmpty()) {
                        var user = page.items().getFirst();
                        cachedPrefix = user.prefix();
                        cachedSuffix = user.suffix();
                        cachedGroup = user.primaryGroup();
                    }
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

    @Override
    public void cleanup() {
        head.close();
        super.cleanup();
    }

    private void openPlayerData() {
        ScreenManager.getInstance().setScreen(new PlayerManagementScreen(player, controller, ScreenManager.getInstance().getCurrentScreen()));
    }


}
