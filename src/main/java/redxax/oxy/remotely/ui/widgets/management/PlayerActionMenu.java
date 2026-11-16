package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.player.management.PlayerOperation;
import restudio.rebase.backend.player.PlayerActionResult;
import redxax.oxy.remotely.data.managed.PlayerAction;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.Identifier;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class PlayerActionMenu {
    private static final Pattern VARIABLES = Pattern.compile("\\$([a-zA-Z0-9_]+)");

    private PlayerActionMenu() { }

    public static int stamp(UnifiedPlayer player, PlayerManagerController controller) {
        int stamp = player.getBan().getValue() == null ? 0 : 1;
        stamp = stamp * 31 + (player.isOp() ? 1 : 0);
        stamp = stamp * 31 + (controller.isWhitelisted(player) ? 1 : 0);
        for (PlayerOperation.Type type : PlayerOperation.Type.values()) stamp = stamp * 31 + (controller.supportsPlayerOperation(player, type) ? 1 : 0);
        return stamp;
    }

    public static List<IconButton> mount(MountableButtonWidget row, Screen parent, UnifiedPlayer player, PlayerManagerController controller) {
        return mount(row, parent, () -> player, controller);
    }

    public static List<IconButton> mount(MountableButtonWidget row, Screen parent, Supplier<UnifiedPlayer> player, PlayerManagerController controller) {
        List<IconButton> buttons = new ArrayList<>();
        for (int index = 0; index < 4; index++) {
            int action = index;
            IconButton button = new IconButton.Builder().size(18, 18).onClick(() -> {
                UnifiedPlayer target = player.get();
                if (target == null) return;
                PlayerOperation.Type type = operation(action, target, controller);
                perform(parent, target, controller, type);
            }).build();
            row.addMountedWidget(button);
            buttons.add(button);
        }
        UnifiedPlayer target = player.get();
        if (target != null) update(buttons, target, controller);
        return buttons;
    }

    public static void update(List<IconButton> buttons, UnifiedPlayer player, PlayerManagerController controller) {
        for (int index = 0; index < buttons.size(); index++) {
            Action action = describe(operation(index, player, controller), player, controller);
            IconButton button = buttons.get(index);
            button.setIcon(action.icon());
            button.setAccent(action.accent());
            button.setHint(action.hint());
            button.setActive(action.enabled());
        }
    }

    public static void configure(SquareButtonWidget button, UnifiedPlayer player, PlayerManagerController controller, PlayerOperation.Type type) {
        Action action = describe(type, player, controller);
        button.setIcon(action.icon());
        button.setAccent(action.accent());
        button.setHint(action.hint());
        button.setActive(action.enabled());
    }

    private static Action describe(PlayerOperation.Type type, UnifiedPlayer player, PlayerManagerController controller) {
        String icon = switch (type) {
            case KICK -> "delete.png";
            case BAN -> "close.png";
            case UNBAN -> "heart.png";
            case OP -> "op.png";
            case DEOP -> "deop.png";
            case WHITELIST -> "start.png";
            case UNWHITELIST -> "stop.png";
            default -> "terminal.png";
        };
        Accent accent = switch (type) {
            case KICK, BAN -> ThemeManager.getAccent("danger");
            case UNBAN -> ThemeManager.getAccent("nice");
            case OP, DEOP -> ThemeManager.getAccent("calm");
            default -> null;
        };
        boolean enabled = controller.supportsPlayerOperation(player, type);
        String hint = label(type) + (enabled ? "" : type == PlayerOperation.Type.KICK && !player.isOnline() ? " · Player Is Offline" : " · Unavailable On This Server");
        return new Action(Identifier.icon(icon), accent, hint, enabled);
    }

    public static void perform(Screen parent, UnifiedPlayer player, PlayerManagerController controller, PlayerOperation.Type type) {
        if (!controller.supportsPlayerOperation(player, type)) return;
        if (type == PlayerOperation.Type.BAN) new BanPlayerPopup(parent, player, controller);
        else confirm(parent, player, controller, type, label(type));
    }

    public static void custom(Screen parent, UnifiedPlayer player, PlayerManagerController controller, PlayerAction action) {
        if (action == null || action.command == null || !controller.canExecutePlayerAction("command")) return;
        String template = action.command;
        Map<String, TextInputWidget> variables = new LinkedHashMap<>();
        Matcher matcher = VARIABLES.matcher(template);
        while (matcher.find()) {
            String name = matcher.group(1);
            if (!name.equals("name") && !name.equals("uuid")) variables.computeIfAbsent(name, key -> new TextInputWidget.Builder().placeholder(key).maxLength(512).size(240, 18).build());
        }
        if (variables.isEmpty()) {
            performCommand(player, controller, resolveCommand(template, player, variables), null, null);
            return;
        }
        PopupWidget[] form = new PopupWidget[1];
        MountableButtonWidget target = new MountableButtonWidget.Builder(action.name).description(template).iconPath(action.icon).build();
        target.setHeight(30);
        IconButton[] submit = new IconButton[1];
        Runnable execute = () -> {
            if (submit[0] == null || !submit[0].active) return;
            String command = resolveCommand(template, player, variables);
            submit[0].setActive(false);
            variables.values().forEach(field -> field.setActive(false));
            target.setDescription("Waiting For Confirmation");
            performCommand(player, controller, command, form[0], target);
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

    private static void performCommand(UnifiedPlayer player, PlayerManagerController controller, String command, PopupWidget form, MountableButtonWidget target) {
        controller.submitPlayerCommands(player, command)
                .whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (failure == null && result != null && result.success()) {
                        if (form != null) form.hide();
                        new Notification("Commands", "Commands Sent For " + PlayerDetails.name(player), Notification.Type.SUCCESS);
                    } else if (failure == null && result != null && (result.outcome() == PlayerActionResult.Outcome.SUBMITTED || result.outcome() == PlayerActionResult.Outcome.UNKNOWN)) {
                        if (form != null) form.hide();
                        String status = result.outcome() == PlayerActionResult.Outcome.SUBMITTED ? "Sent. Awaiting Confirmation" : "Outcome Unknown";
                        new Notification("Commands", status + " · " + PlayerDetails.name(player), Notification.Type.INFO);
                    } else {
                        if (target != null) target.setDescription("Command Not Confirmed. Refresh Before Trying Again");
                        Notification.error("Command Not Confirmed", failure != null ? "Refresh Before Trying Again" : result == null ? "No Result Received" : result.reason(), failure);
                    }
                }));
    }

    private record Action(Identifier icon, Accent accent, String hint, boolean enabled) {}

    private static PlayerOperation.Type operation(int index, UnifiedPlayer player, PlayerManagerController controller) {
        return switch (index) {
            case 0 -> PlayerOperation.Type.KICK;
            case 1 -> player.getBan().getValue() == null ? PlayerOperation.Type.BAN : PlayerOperation.Type.UNBAN;
            case 2 -> player.isOp() ? PlayerOperation.Type.DEOP : PlayerOperation.Type.OP;
            default -> controller.isWhitelisted(player) ? PlayerOperation.Type.UNWHITELIST : PlayerOperation.Type.WHITELIST;
        };
    }

    private static String label(PlayerOperation.Type type) {
        return switch (type) {
            case KICK -> "Kick Player";
            case BAN -> "Ban Player";
            case UNBAN -> "Remove Ban";
            case OP -> "Make Operator";
            case DEOP -> "Remove Operator";
            case WHITELIST -> "Add To Whitelist";
            case UNWHITELIST -> "Remove From Whitelist";
            default -> "Player Action";
        };
    }

    public static void confirm(Screen parent, UnifiedPlayer player, PlayerManagerController controller, PlayerOperation.Type type, String label) {
        if (!controller.supportsPlayerOperation(player, type)) return;
        PopupWidget[] form = new PopupWidget[1];
        TextInputWidget reason = new TextInputWidget.Builder().placeholder("Reason (Optional)").maxLength(512).size(240, 22).build();
        MountableButtonWidget target = new MountableButtonWidget.Builder(PlayerDetails.name(player)).description(player.getUuid().toString()).iconPath("steve.png").build();
        target.setHeight(30);
        IconButton[] submit = new IconButton[1];
        submit[0] = new IconButton.Builder().imagePath("checkmark.png").hint(label).size(18, 18).onClick(() -> {
            if (!controller.supportsPlayerOperation(player, type)) { target.setDescription("This Action Is No Longer Available"); return; }
            submit[0].setActive(false);
            reason.setActive(false);
            target.setDescription("Waiting For Confirmation");
            AsyncTools.withTimeout(controller.submitPlayerOperation(player, type, reason.getText(), false), TaskSchedulers.current(), Duration.ofSeconds(25))
                    .whenComplete((result, failure) -> ScreenManager.getInstance().execute(() -> {
                        if (failure == null && result != null && result.success()) {
                            form[0].hide();
                            new Notification(label, "Confirmed For " + PlayerDetails.name(player), Notification.Type.SUCCESS);
                        } else if (failure == null && result != null && (result.outcome() == PlayerActionResult.Outcome.SUBMITTED || result.outcome() == PlayerActionResult.Outcome.UNKNOWN)) {
                            form[0].hide();
                            target.setDescription(result.outcome() == PlayerActionResult.Outcome.SUBMITTED ? "Sent. Awaiting Confirmation" : "Outcome Unknown");
                        } else {
                            String detail = failure != null ? "No Confirmation Received. Refresh Before Trying Again" : result == null ? "No Result Was Received" : result.reason();
                            target.setDescription(detail);
                            target.setAccent(ThemeManager.getAccent("danger"));
                            submit[0].setActive(false);
                            Notification.error("Action Not Confirmed", detail, failure);
                        }
                    }));
        }).build();
        PopupWidget.Builder builder = new PopupWidget.Builder(label).width(360).setResizable(false).padding(5).rowGap(4).addRow("", target);
        if (type == PlayerOperation.Type.KICK) builder.addRow("Reason", reason);
        target.addMountedWidget(submit[0]);
        form[0] = builder.build();
        form[0].setOwnerScreen(parent);
        form[0].show();
    }
}
