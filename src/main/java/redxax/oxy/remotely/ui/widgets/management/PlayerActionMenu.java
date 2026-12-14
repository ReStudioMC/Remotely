package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.managed.PlayerAction;
import redxax.oxy.remotely.data.player.PlayerFiles;
import redxax.oxy.remotely.data.player.management.PlayerOperation;
import redxax.oxy.remotely.data.player.management.PlayerOperationResult;
import redxax.oxy.remotely.data.player.model.BanInfo;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.player.PlayerActionResult;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.ToggleWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PlayerActionMenu {
    private static final Identifier LOADING = Identifier.animatedIcon("loadingBlue");
    private static final long CONFIRM_MILLIS = 5000;
    private static final Pattern VARIABLES = Pattern.compile("\\$([a-zA-Z0-9_]+)");

    private PlayerActionMenu() { }

    public static Controls mount(MountableButtonWidget row, Supplier<Screen> parent, Supplier<UnifiedPlayer> player, PlayerManagerController controller) {
        return new Controls(row, parent, player, controller);
    }

    public static final class Controls {
        private final MountableButtonWidget row;
        private final Supplier<Screen> parent;
        private final Supplier<UnifiedPlayer> player;
        private final PlayerManagerController controller;
        private final IconButton[] buttons = new IconButton[4];
        private final Appearance[] displayed = new Appearance[4];
        private UUID displayedPlayer;
        private Selection armed;
        private Map<UUID, Selection> pending;
        private Selection editing;
        private PopupWidget form;
        private long confirmUntil;
        private boolean closed;

        private Controls(MountableButtonWidget row, Supplier<Screen> parent, Supplier<UnifiedPlayer> player, PlayerManagerController controller) {
            this.row = row;
            this.parent = parent;
            this.player = player;
            this.controller = controller;
            for (int index = 0; index < buttons.length; index++) {
                int slot = index;
                IconButton button = new IconButton.Builder().size(18, 18).autoWidthOnTextChange(true)
                        .onClick(() -> activate(slot)).build();
                button.setAnimateLayout(true);
                button.setAnimateLayoutPosition(false);
                button.entranceAnimationEnabled = false;
                row.addMountedWidget(button);
                buttons[index] = button;
            }
            update();
        }

        public void update() {
            if (closed) return;
            UnifiedPlayer target = player.get();
            if (armed != null) {
                if (System.currentTimeMillis() > confirmUntil || !matches(armed, target)) armed = null;
                else if (row.isVisible()) FrameSchedule.deadline(confirmUntil + 1);
            }
            if (editing != null && !matches(editing, target)) closeForm();
            displayedPlayer = target == null ? null : target.getUuid();
            Selection request = pending == null ? null : pending.get(displayedPlayer);
            for (int index = 0; index < buttons.length; index++) {
                IconButton button = buttons[index];
                if (target == null) {
                    displayed[index] = null;
                    button.setActive(false);
                    continue;
                }
                PlayerOperation.Type type = operation(index, target, controller);
                boolean available = controller.supportsPlayerOperation(target, type);
                boolean enabled = available && request == null;
                boolean confirming = armed != null && armed.slot() == index;
                boolean busy = request != null && request.slot() == index;
                boolean offline = type == PlayerOperation.Type.KICK && !target.isOnline();
                Appearance previous = displayed[index];
                if (previous != null && previous.type() == type && previous.available() == available && previous.enabled() == enabled
                        && previous.confirming() == confirming && previous.busy() == busy && previous.offline() == offline) continue;
                displayed[index] = new Appearance(type, available, enabled, confirming, busy, offline);
                button.setIcon(busy ? LOADING : Identifier.icon(icon(type)));
                button.setMessage(confirming ? label(type) + "?" : "");
                button.setAccent(confirming ? ThemeManager.getAccent("danger") : accent(type));
                button.setHint(busy ? "Applying " + label(type) : confirming ? "Click Again To Confirm"
                        : label(type) + (available ? "" : offline ? " · Player Is Offline" : " · Unavailable On This Server"));
                button.setActive(enabled);
            }
        }

        private void activate(int slot) {
            UnifiedPlayer target = player.get();
            Screen screen = parent.get();
            if (closed || target == null || !ScreenManager.getInstance().isScreenActive(screen)) return;
            PlayerOperation.Type type = operation(slot, target, controller);
            if (!Objects.equals(displayedPlayer, target.getUuid()) || displayed[slot] == null || displayed[slot].type() != type
                    || !controller.supportsPlayerOperation(target, type)) {
                update();
                return;
            }
            if (pending != null && pending.containsKey(target.getUuid())) return;
            if (type == PlayerOperation.Type.KICK || type == PlayerOperation.Type.BAN) {
                armed = null;
                if (editing != null) closeForm();
                showForm(new Selection(slot, type, target, screen, controller));
            } else if (armed != null && armed.slot() == slot && System.currentTimeMillis() <= confirmUntil && matches(armed, target)) {
                submit(armed, target, "", controller.isIpUnban(target, type));
            } else {
                armed = new Selection(slot, type, target, screen, controller);
                confirmUntil = System.currentTimeMillis() + CONFIRM_MILLIS;
            }
            update();
        }

        private boolean matches(Selection selection, UnifiedPlayer target) {
            return target != null && selection.screen() == parent.get() && ScreenManager.getInstance().isScreenActive(selection.screen())
                    && selection.playerId().equals(target.getUuid()) && selection.playerName().equals(PlayerDetails.name(target))
                    && selection.context().matches(controller.playerActionContext())
                    && operation(selection.slot(), target, controller) == selection.type()
                    && selection.ipUnban() == controller.isIpUnban(target, selection.type())
                    && (!selection.ipUnban() || selection.address().equals(PlayerFiles.address(target.getIp().getValue())))
                    && controller.supportsPlayerOperation(target, selection.type());
        }

        private void showForm(Selection selection) {
            editing = selection;
            TextInputWidget reason = new TextInputWidget.Builder().placeholder("Reason (Optional)").maxLength(256).size(240, 22).build();
            ToggleWidget ipBan = new ToggleWidget.Builder().toggled(false).build();
            Runnable confirm = () -> {
                if (editing != selection || form == null || !form.isVisible()) return;
                UnifiedPlayer target = player.get();
                if (!matches(selection, target) || ipBan.getValue() && (!selection.address().equals(PlayerFiles.address(target.getIp().getValue()))
                        || !controller.supportsPlayerOperation(target, selection.type(), true))) {
                    closeForm();
                    showResult(label(selection.type()), selection.playerName(), PlayerActionResult.Outcome.CONFLICT, "");
                    return;
                }
                closeForm();
                submit(selection, target, reason.getText(), ipBan.getValue());
            };
            reason.onEnter = confirm;
            PopupWidget.Builder builder = new PopupWidget.Builder(label(selection.type()) + " · " + selection.playerName()).width(360)
                    .setResizable(false).padding(5).rowGap(4).addRow("Reason", reason);
            if (selection.type() == PlayerOperation.Type.BAN && !selection.address().isBlank() && controller.supportsPlayerOperation(player.get(), selection.type(), true)) {
                builder.addRow(new PopupWidget.PopupRow.Builder("IP Ban", ipBan).contentWidth().build());
            }
            builder.addTitleAction(selection.type() == PlayerOperation.Type.BAN ? "Ban" : "Kick", confirm, PopupWidget.TitleActionRole.DESTRUCTIVE);
            builder.onClose(() -> { if (editing == selection) { editing = null; form = null; } });
            form = builder.build();
            form.setOwnerScreen(selection.screen());
            form.show();
        }

        private void closeForm() {
            PopupWidget current = form;
            editing = null;
            form = null;
            if (current != null) current.hide();
        }

        private void submit(Selection selection, UnifiedPlayer target, String reason, boolean flag) {
            armed = null;
            if (pending == null) pending = new LinkedHashMap<>();
            pending.put(selection.playerId(), selection);
            update();
            AsyncTools.withTimeout(controller.submitPlayerOperation(target, selection.type(), reason, flag), TaskSchedulers.current(), Duration.ofSeconds(25))
                    .whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
                        pending.remove(selection.playerId());
                        update();
                        if (selection.type() == PlayerOperation.Type.BAN && failure == null && result != null && result.success()) {
                            offerBanUndo(selection, reason.trim(), flag);
                        } else {
                            showResult(label(selection.type()), selection.playerName(), result, failure);
                        }
                    }));
        }

        private void offerBanUndo(Selection selection, String reason, boolean ipBan) {
            AsyncTools.withTimeout(controller.refreshPlayerFiles(), TaskSchedulers.current(), Duration.ofSeconds(2))
                    .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                        Notification.Builder notice = new Notification.Builder().message(label(selection.type()) + " · " + selection.playerName())
                                .description("Completed").type(Notification.Type.SUCCESS);
                        UnifiedPlayer current = controller.currentPlayer(selection.playerId());
                        BanInfo ban = failure == null ? matchingBan(selection, current, ipBan) : null;
                        if (ban != null && !ban.created().isBlank() && (reason.isEmpty() || reason.equals(ban.reason()))) {
                            notice.action("Unban", () -> undoBan(selection, ipBan, ban));
                        }
                        notice.build();
                    }));
        }

        private void undoBan(Selection selection, boolean ipBan, BanInfo expected) {
            if (!selection.context().matches(controller.playerActionContext())) {
                showResult("Remove Ban", selection.playerName(), PlayerActionResult.Outcome.CONFLICT, "");
                return;
            }
            AsyncTools.withTimeout(controller.refreshPlayerFiles(), TaskSchedulers.current(), Duration.ofSeconds(2))
                    .whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                        UnifiedPlayer current = controller.currentPlayer(selection.playerId());
                        if (failure == null && expected.equals(matchingBan(selection, current, ipBan))) {
                            controller.unbanPlayer(current);
                        } else {
                            showResult("Remove Ban", selection.playerName(), PlayerActionResult.Outcome.CONFLICT,
                                    "Ban Could Not Be Matched. Review The Player List");
                        }
                    }));
        }

        private BanInfo matchingBan(Selection selection, UnifiedPlayer current, boolean ipBan) {
            if (current == null || !selection.context().matches(controller.playerActionContext())
                    || !selection.playerId().equals(current.getUuid()) || !selection.playerName().equals(PlayerDetails.name(current))
                    || ipBan != controller.isIpUnban(current, PlayerOperation.Type.UNBAN)
                    || ipBan && !selection.address().equals(PlayerFiles.address(current.getIp().getValue()))
                    || !controller.supportsPlayerOperation(current, PlayerOperation.Type.UNBAN, ipBan)) return null;
            return current.getBan().getValue();
        }

        public void close() {
            closed = true;
            armed = null;
            closeForm();
        }
    }

    private record Appearance(PlayerOperation.Type type, boolean available, boolean enabled, boolean confirming, boolean busy, boolean offline) { }

    private record Selection(int slot, PlayerOperation.Type type, UUID playerId, String playerName, Screen screen,
                             PlayerManagerController.ActionContext context, String address, boolean ipUnban) {
        private Selection(int slot, PlayerOperation.Type type, UnifiedPlayer player, Screen screen, PlayerManagerController controller) {
            this(slot, type, player.getUuid(), PlayerDetails.name(player), screen, controller.playerActionContext(),
                    PlayerFiles.address(player.getIp().getValue()), controller.isIpUnban(player, type));
        }
    }

    private static String icon(PlayerOperation.Type type) {
        return switch (type) {
            case KICK -> "delete.png";
            case BAN -> "close.png";
            case UNBAN -> "heart.png";
            case OP -> "op.png";
            case DEOP -> "deop.png";
            case WHITELIST -> "start.png";
            case UNWHITELIST -> "stop.png";
            default -> "terminal.png";
        };
    }

    private static Accent accent(PlayerOperation.Type type) {
        return switch (type) {
            case KICK, BAN -> ThemeManager.getAccent("danger");
            case UNBAN -> ThemeManager.getAccent("nice");
            case OP, DEOP -> ThemeManager.getAccent("calm");
            default -> null;
        };
    }

    public static void custom(Screen parent, Supplier<UnifiedPlayer> players, PlayerManagerController controller, PlayerAction action) {
        UnifiedPlayer player = players.get();
        if (player == null || action == null || action.command == null || !controller.canExecutePlayerAction("command")) return;
        String template = action.command;
        Map<String, TextInputWidget> variables = new LinkedHashMap<>();
        Matcher matcher = VARIABLES.matcher(template);
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!name.equals("name") && !name.equals("uuid")) variables.computeIfAbsent(name, key -> new TextInputWidget.Builder().placeholder(key).maxLength(512).size(240, 18).build());
        }
        if (variables.isEmpty()) {
            performCommand(player, controller, resolveCommand(template, player, variables), null);
            return;
        }
        PopupWidget[] form = new PopupWidget[1];
        MountableButtonWidget target = new MountableButtonWidget.Builder(action.name).description(template).iconPath(action.icon).build();
        target.setHeight(30);
        IconButton[] submit = new IconButton[1];
        PlayerManagerController.ActionContext context = controller.playerActionContext();
        Runnable execute = () -> {
            if (submit[0] == null || !submit[0].active) return;
            UnifiedPlayer current = players.get();
            if (current == null || !player.getUuid().equals(current.getUuid()) || !Objects.equals(player.getName(), current.getName())
                    || !context.matches(controller.playerActionContext()) || !ScreenManager.getInstance().isScreenActive(parent)) {
                form[0].hide();
                showResult("Run Commands", PlayerDetails.name(player), PlayerActionResult.Outcome.CONFLICT, "");
                return;
            }
            String command = resolveCommand(template, current, variables);
            submit[0].setActive(false);
            variables.values().forEach(field -> field.setActive(false));
            target.setDescription("Running Commands");
            performCommand(current, controller, command, form[0]);
        };
        submit[0] = new IconButton.Builder().imagePath("start.png").hint("Run Commands").size(18, 18).onClick(execute).build();
        List<TextInputWidget> fields = new ArrayList<>(variables.values());
        for (int index = 0; index < fields.size(); index++) {
            int next = index + 1;
            fields.get(index).onEnter = next < fields.size() ? () -> form[0].setFocusedWidget(fields.get(next)) : execute;
        }
        target.addMountedWidget(submit[0]);
        PopupWidget.Builder builder = new PopupWidget.Builder(action.name).width(360).padding(5).rowGap(4).setResizable(false).addRow("", target);
        variables.forEach((name, field) -> builder.addRow(PlayerDetails.label(name), field));
        form[0] = builder.build();
        form[0].setOwnerScreen(parent);
        form[0].show();
    }

    private static String resolveCommand(String template, UnifiedPlayer player, Map<String, TextInputWidget> variables) {
        StringBuilder command = new StringBuilder();
        Matcher tokens = VARIABLES.matcher(template);
        int cursor = 0;
        while (tokens.find()) {
            command.append(template, cursor, tokens.start());
            String token = tokens.group(1);
            command.append(token.equals("name") ? PlayerDetails.name(player) : token.equals("uuid") ? player.getUuid().toString() : variables.get(token).getText());
            cursor = tokens.end();
        }
        return command.append(template, cursor, template.length()).toString();
    }

    private static void performCommand(UnifiedPlayer player, PlayerManagerController controller, String command, PopupWidget form) {
        controller.submitPlayerCommands(player, command)
                .whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (form != null) form.hide();
                    showResult("Run Commands", PlayerDetails.name(player), result, failure);
                }));
    }

    private static PlayerOperation.Type operation(int index, UnifiedPlayer player, PlayerManagerController controller) {
        return switch (index) {
            case 0 -> PlayerOperation.Type.KICK;
            case 1 -> player.getBan().getValue() == null ? PlayerOperation.Type.BAN : PlayerOperation.Type.UNBAN;
            case 2 -> player.isOp() ? PlayerOperation.Type.DEOP : PlayerOperation.Type.OP;
            default -> controller.isWhitelisted(player) ? PlayerOperation.Type.UNWHITELIST : PlayerOperation.Type.WHITELIST;
        };
    }

    static String label(PlayerOperation.Type type) {
        return switch (type) {
            case KICK -> "Kick Player";
            case BAN -> "Ban Player";
            case UNBAN -> "Remove Ban";
            case OP -> "Make Operator";
            case DEOP -> "Remove Operator";
            case WHITELIST -> "Add To Whitelist";
            case UNWHITELIST -> "Remove From Whitelist";
            case COMMAND -> "Run Commands";
            default -> "Player Action";
        };
    }

    static void showResult(String label, String player, PlayerOperationResult result, Throwable failure) {
        PlayerActionResult.Outcome outcome = failure != null || result == null ? PlayerActionResult.Outcome.UNKNOWN : result.outcome();
        String reason = result == null || result.reason() == null ? "" : result.reason();
        showResult(label, player, outcome, reason);
    }

    private static void showResult(String label, String player, PlayerActionResult.Outcome outcome, String reason) {
        String title = label + " · " + player;
        switch (outcome) {
            case CONFIRMED -> new Notification(title, "Completed", Notification.Type.SUCCESS);
            case SUBMITTED -> new Notification(title, "Sent To Server. Check The Player List Or Console For The Result", Notification.Type.INFO);
            case UNKNOWN -> new Notification(title, "Result Unknown. Check The Player List Or Console Before Trying Again", Notification.Type.WARN);
            case UNAVAILABLE -> new Notification(title, reason.isBlank() ? "This Action Is Unavailable For This Player" : reason, Notification.Type.WARN);
            case DENIED -> new Notification(title, reason.isBlank() ? "The Server Denied This Action" : reason, Notification.Type.ERROR);
            case CONFLICT -> new Notification(title, reason.isBlank() ? "Player State Changed. Review The Player List Before Trying Again" : reason, Notification.Type.WARN);
            case FAILED -> new Notification(title, reason.isBlank() ? "The Server Could Not Complete This Action" : reason, Notification.Type.ERROR);
        }
    }
}
