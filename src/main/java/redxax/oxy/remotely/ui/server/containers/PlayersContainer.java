package redxax.oxy.remotely.ui.server.containers;

import redxax.oxy.remotely.RemotelyClient;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import redxax.oxy.remotely.data.managed.PlayerAction;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.discord.DiscordRpcBridge;
import redxax.oxy.remotely.packcontent.ServerPackContent;
import redxax.oxy.remotely.ui.server.WorldHistoryNavigation;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.ui.server.ServerUiCapabilityProvider;
import redxax.oxy.remotely.ui.widgets.management.PlayerEntryWidget;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rebase.ui.widgets.ViewModeButton;
import restudio.rescreen.config.Config;
import restudio.rescreen.config.ConfigStore;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.rescreen.SelectableContainer;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.layout.FillLayout;
import restudio.rescreen.ui.rescreen.layout.ManagedLayout;
import restudio.rescreen.ui.widgets.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class PlayersContainer extends SelectableContainer implements WidgetCleanup {
    private ReScreen host;
    private TerminalWidget terminalWidget;
    private PlayerManagerController controller;
    private final ServerUiCapabilityProvider capabilities;
    private boolean gatheringMode;
    private final ViewModeButton viewSwitcher = ViewModeButton.players(() -> setGathering(!gatheringMode));
    private PlayerGatheringWidget gathering;
    private ServerScreenHost presentedHost;
    private ServerPackContent.Lease pack;
    private IconMessage emptyMessage;
    private final ConfigStore preferences = Config.configManager instanceof ConfigStore store ? store : null;
    private PlayerListing listing = PlayerListing.load(preferences);
    private final DropDownWidget<PlayerListing.Filter> filter = new DropDownWidget.Builder<>(List.of(PlayerListing.Filter.values()))
            .displayFunction(value -> value.label).size(86, 18).animateElevation(false).onSelectionChanged(value -> refreshListing()).build();
    private final DropDownWidget<PlayerListing.Sort> sort = new DropDownWidget.Builder<>(List.of(PlayerListing.Sort.values()))
            .selectedItem(listing.sort()).displayFunction(value -> value.label).size(98, 18).animateElevation(false).onSelectionChanged(value -> refreshListing()).build();
    private final SquareButtonWidget ops = new SquareButtonWidget.Builder().imagePath("op.png").size(18, 18).hint("Show Operators First")
            .onClick(this::toggleOps).build();
    private int bindingToken;
    private Async<PlayerManagerController> bindingTask;
    private boolean binding;
    private String bindingFailure = "";
    private List<UnifiedPlayer> lastSnapshot = List.of();
    private long childStamp = -1L;
    private boolean empty = true;
    private long viewToken;
    private boolean viewPending;
    private boolean viewDirty;
    private View view = new View(List.of(), Map.of(), List.of());
    private List<UnifiedPlayer> requestedSnapshot;

    private record View(List<UnifiedPlayer> players, Map<UUID, PlayerEntryWidget> rows, List<AnimatedWidget> widgets) { }
    private record Plan(List<UnifiedPlayer> players, List<UnifiedPlayer> updates, Map<UUID, PlayerEntryWidget> rows,
                        List<PlayerEntryWidget> created, boolean layout) { }

    public PlayersContainer(ReScreen host, Object instance, TerminalWidget terminalWidget, int x, int y, int width, int height) {
        this(host, instance, terminalWidget, x, y, width, height, defaultCapabilities());
    }

    public PlayersContainer(ReScreen host, Object instance, TerminalWidget terminalWidget, int x, int y, int width, int height, ServerUiCapabilityProvider capabilities) {
        super(x, y, width, height);
        useListLayout();
        this.host = host;
        this.terminalWidget = terminalWidget;
        this.capabilities = capabilities == null ? ServerUiCapabilityProvider.unavailable() : capabilities;
        emptyMessage = new IconMessage(0, 0, 64, 64, "Loading Players", "remotely.png");
        filter.setPriority(100);
        sort.setPriority(100);
        filter.setHint("Filter Players");
        sort.setHint("Sort Players");
        reflectOps(listing.opsFirst());
        updateViewSwitcher();
        bind(instance);
    }

    public PlayersContainer useListLayout() {
        layout(new ManagedLayout()).columns(1).padding(2).verticalSpacing(2).scrolling(true);
        setRelativeScissor(-1, -1, -5, -3);
        return this;
    }

    private void updateViewSwitcher() {
        viewSwitcher.mode(gatheringMode, gatheringMode ? "Switch To Player List" : "Switch To Player Gathering");
    }

    public List<AnimatedWidget> toolbar() {
        return List.of(viewSwitcher, ops, sort, filter);
    }

    private void toggleOps() {
        boolean enabled = !listing.opsFirst();
        reflectOps(enabled);
        updateListing(new PlayerListing(listing.filter(), listing.sort(), enabled, listing.query()));
    }

    private void reflectOps(boolean enabled) {
        ops.setAccent(enabled ? ThemeManager.getAccent("calm") : ThemeManager.getDefaultAccent());
        ops.setHint(enabled ? "Stop Showing Operators First" : "Show Operators First");
    }

    private void refreshListing() {
        updateListing(new PlayerListing(filter.getSelectedItem(), sort.getSelectedItem(), listing.opsFirst(), listing.query()));
    }

    private void setGathering(boolean enabled) {
        if (gatheringMode == enabled) return;
        presentationChanged();
        clearWidgets();
        gathering = null;
        view = new View(List.of(), Map.of(), List.of());
        gatheringMode = enabled;
        updateViewSwitcher();
        enableSelecting(!enabled);
        if (enabled) layout(new FillLayout()).padding(0).scrolling(false);
        else useListLayout();
        syncUi(lastSnapshot);
    }

    public void setPresentedHost(ServerScreenHost value) {
        if (presentedHost == value) return;
        if (value == null && gathering != null) gathering.onViewportExit();
        presentedHost = value;
        syncRenderScope();
    }

    private void syncRenderScope() {
        if (presentedHost == null || controller == null) {
            if (pack != null) {
                if (host.minecraftRenderScope() == pack.scope()) host.setMinecraftRenderScope(null);
                pack.close();
                pack = null;
            }
        } else if (pack == null) {
            pack = ServerPackContent.acquire(presentedHost, controller.getInstance(), controller.getReSyncServerId());
            host.setMinecraftRenderScope(pack.scope());
        }
    }

    public PlayersContainer addGroup(String title, List<? extends AnimatedWidget> widgets, Runnable onUngroup) {
        if (widgets == null || widgets.isEmpty()) return this;
        PopupWidget.Builder builder = new PopupWidget.Builder(title)
                .width(getEffectiveWidth() - 4)
                .setResizable(false)
                .enableCollapseOnClose(true);
        builder.addTitleAction("", onUngroup, "Ungroup", PopupWidget.TitleActionRole.SECONDARY);
        for (AnimatedWidget widget : widgets) builder.addRow("", widget);
        PopupWidget group = builder.build();
        group.collapse(false);
        addWidget(group);
        group.selectable = false;
        return this;
    }

    private static ServerUiCapabilityProvider defaultCapabilities() {
        RemotelyClient client = RemotelyClient.INSTANCE;
        return client == null || client.getServerUiCapabilityProvider() == null
                ? ServerUiCapabilityProvider.unavailable() : client.getServerUiCapabilityProvider();
    }

    public void setInstance(Object newInstance) {
        if (controller != null) controller.releaseUiBinding(this);
        controller = null;
        syncRenderScope();
        viewToken++;
        viewPending = false;
        viewDirty = false;
        view = new View(List.of(), Map.of(), List.of());
        requestedSnapshot = null;
        clearWidgets();
        gathering = null;
        lastSnapshot = List.of();
        bind(newInstance);
    }

    private void bind(Object target) {
        int token = ++bindingToken;
        if (bindingTask != null) bindingTask.cancel();
        binding = true;
        bindingFailure = "";
        bindingTask = PlayerManagerController.getOrCreateAsync(target, capabilities);
        bindingTask.whenComplete((value, failure) -> ScreenManager.getInstance().execute(() -> {
            if (token != bindingToken) return;
            binding = false;
            bindingTask = null;
            if (failure != null) {
                bindingFailure = failure.getMessage() == null || failure.getMessage().isBlank() ? "Player Management Is Unavailable" : failure.getMessage();
                return;
            }
            controller = value;
            syncRenderScope();
            controller.setUiBindings(this, terminalWidget);
        }));
    }

    @Override
    public void cleanup() {
        viewToken++;
        viewPending = false;
        requestedSnapshot = null;
        bindingToken++;
        if (bindingTask != null) bindingTask.cancel();
        bindingTask = null;
        binding = false;
        PlayerManagerController owner = controller;
        controller = null;
        setPresentedHost(null);
        if (owner != null) owner.releaseUiBinding(this);
        clearWidgets();
        gathering = null;
        view = new View(List.of(), Map.of(), List.of());
        lastSnapshot = List.of();
    }

    public void presentationChanged() {
        if (!ScreenManager.getInstance().presentationActive()) onViewportExit();
        viewToken++;
        viewPending = false;
        requestedSnapshot = null;
    }

    public void setTerminalWidget(TerminalWidget terminalWidget) {
        this.terminalWidget = terminalWidget;
        if (controller != null) {
            controller.setUiBindings(this, terminalWidget);
        }
    }

    public void setHost(ReScreen host) {
        if (this.host != host) setPresentedHost(null);
        this.host = host;
    }

    public void fullRefresh() {
        if (controller != null) controller.fullRefresh();
    }

    public void syncUi(List<UnifiedPlayer> snapshot) {
        if (snapshot == null || controller == null) return;
        lastSnapshot = snapshot;
        if (viewPending || !ScreenManager.getInstance().presentationActive()) return;
        if (requestedSnapshot == snapshot) return;
        requestedSnapshot = snapshot;
        PlayerListing selection = listing;
        if (gatheringMode && selection.unchanged()) {
            showGathering(snapshot, controller);
            finish(snapshot, Map.of(), List.of(), false, controller);
            return;
        }
        viewPending = true;
        long ticket = ++viewToken;
        PlayerManagerController owner = controller;
        int binding = bindingToken;
        View base = view;
        boolean dirty = viewDirty;
        boolean scene = gatheringMode;
        AsyncTools.supply(TaskSchedulers.current(), () -> {
            List<UnifiedPlayer> players = selection.select(snapshot);
            return scene ? new Plan(players, List.of(), Map.of(), List.of(), false) : plan(players, base, dirty);
        })
                .whenComplete((plan, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (!current(ticket, binding, owner, base)) return;
                    if (failure != null) {
                        viewPending = false;
                        requestedSnapshot = null;
                        return;
                    }
                    if (scene) {
                        showGathering(plan.players(), owner);
                        finish(plan.players(), Map.of(), List.of(), false, owner);
                    } else apply(plan, 0, ticket, binding, owner, base);
                }));
    }

    private void showGathering(List<UnifiedPlayer> players, PlayerManagerController owner) {
        if (players.isEmpty()) {
            if (gathering != null) clearWidgets();
            gathering = null;
            return;
        }
        if (gathering == null) {
            gathering = new PlayerGatheringWidget(owner, player -> WorldHistoryNavigation.openPlayer(host, owner, player));
            addWidget(gathering);
        }
        gathering.setPlayers(players);
    }

    private static Plan plan(List<UnifiedPlayer> players, View base, boolean dirty) {
        Map<UUID, UnifiedPlayer> previous = new HashMap<>();
        for (UnifiedPlayer player : base.players()) previous.put(player.getUuid(), player);
        Map<UUID, PlayerEntryWidget> rows = new HashMap<>();
        List<UnifiedPlayer> updates = new ArrayList<>();
        for (UnifiedPlayer player : players) {
            PlayerEntryWidget row = base.rows().get(player.getUuid());
            if (row != null) rows.put(player.getUuid(), row);
            if (dirty || row == null || !same(previous.get(player.getUuid()), player)) updates.add(player);
        }
        boolean layout = players.size() != base.players().size();
        for (int index = 0; !layout && index < players.size(); index++) {
            layout = !players.get(index).getUuid().equals(base.players().get(index).getUuid());
        }
        return new Plan(players, List.copyOf(updates), rows, new ArrayList<>(), layout);
    }

    private static boolean same(UnifiedPlayer left, UnifiedPlayer right) {
        return left == right || left != null && Objects.equals(left.getName(), right.getName()) && left.presence() == right.presence()
                && left.isOp() == right.isOp() && left.getPingValue() == right.getPingValue() && left.getLastSeenValue() == right.getLastSeenValue()
                && Objects.equals(left.getIp().getValue(), right.getIp().getValue()) && Objects.equals(left.getBan().getValue(), right.getBan().getValue());
    }

    private boolean current(long ticket, int binding, PlayerManagerController owner, View base) {
        return ScreenManager.getInstance().presentationActive() && ticket == viewToken && binding == bindingToken && controller == owner && view == base;
    }

    private void apply(Plan plan, int index, long ticket, int binding, PlayerManagerController owner, View base) {
        if (!current(ticket, binding, owner, base)) {
            discard(plan.created(), 0);
            return;
        }
        viewDirty = true;
        int end = Math.min(index + 32, plan.updates().size());
        try {
            for (int i = index; i < end; i++) {
                UnifiedPlayer player = plan.updates().get(i);
                PlayerEntryWidget row = plan.rows().get(player.getUuid());
                if (row == null) {
                    row = new PlayerEntryWidget(player, owner, () -> host);
                    plan.rows().put(player.getUuid(), row);
                    plan.created().add(row);
                } else row.update(player);
            }
        } catch (RuntimeException failure) {
            viewPending = false;
            requestedSnapshot = null;
            discard(plan.created(), 0);
            throw failure;
        }
        if (end < plan.updates().size()) {
            ScreenManager.getInstance().execute(() -> apply(plan, end, ticket, binding, owner, base));
            return;
        }
        if (!plan.layout()) {
            finish(plan.players(), base.rows(), base.widgets(), false, owner);
            return;
        }
        AsyncTools.supply(TaskSchedulers.current(), () -> {
            List<AnimatedWidget> widgets = plan.players().stream().map(player -> (AnimatedWidget) plan.rows().get(player.getUuid())).toList();
            return new View(plan.players(), Map.copyOf(plan.rows()), widgets);
        }).whenComplete((next, failure) -> ScreenManager.getInstance().execute(() -> {
            if (!current(ticket, binding, owner, base)) {
                discard(plan.created(), 0);
                return;
            }
            viewPending = false;
            if (failure != null) {
                requestedSnapshot = null;
                discard(plan.created(), 0);
                return;
            }
            finish(next.players(), next.rows(), next.widgets(), true, owner);
        }));
    }

    private void finish(List<UnifiedPlayer> players, Map<UUID, PlayerEntryWidget> rows, List<AnimatedWidget> widgets,
                        boolean layout, PlayerManagerController owner) {
        view = new View(players, rows, widgets);
        viewDirty = false;
        viewPending = false;
        if (layout) replaceWidgets(widgets);
        DiscordRpcBridge.updateServerMetrics(owner.getReSyncServerId(), owner.getOnlinePlayerCount(), 0, 0, 0, 0);
        syncUi(lastSnapshot);
    }

    private void discard(List<PlayerEntryWidget> rows, int index) {
        int end = Math.min(index + 32, rows.size());
        for (int i = index; i < end; i++) rows.get(i).cleanup();
        if (end < rows.size()) ScreenManager.getInstance().execute(() -> discard(rows, end));
    }

    public void search(String query) {
        String next = query == null ? "" : query.trim();
        updateListing(new PlayerListing(listing.filter(), listing.sort(), listing.opsFirst(), next));
    }

    private void updateListing(PlayerListing next) {
        if (listing.equals(next)) return;
        if (listing.sort() != next.sort() || listing.opsFirst() != next.opsFirst()) next.saveSort(preferences);
        listing = next;
        resetScroll();
        if (gathering != null) gathering.resetViewOnNextRoster();
        presentationChanged();
        syncUi(lastSnapshot);
    }

    private boolean empty() {
        long stamp = collaborationChildRevision();
        if (stamp != childStamp) {
            empty = getWidgets().isEmpty();
            childStamp = stamp;
        }
        return empty;
    }

    @Override
    protected void prepareChildren(IDrawContext ctx, int mouseX, int mouseY, float delta) {
        super.prepareChildren(ctx, mouseX, mouseY, delta);
        if (emptyMessage != null && empty()) {
            ServerUiCapabilityProvider.Availability availability = controller == null
                    ? binding ? ServerUiCapabilityProvider.Availability.loading("Loading Players") : ServerUiCapabilityProvider.Availability.missing(bindingFailure)
                    : controller.playersAvailability();
            boolean available = availability.available();
            PlayerManagerController.LoadState state = controller == null ? binding ? PlayerManagerController.LoadState.LOADING : PlayerManagerController.LoadState.UNAVAILABLE : controller.getLoadState();
            boolean loading = state == PlayerManagerController.LoadState.LOADING;
            boolean failed = state == PlayerManagerController.LoadState.FAILED;
            String failure = controller == null ? "Player Management Is Unavailable" : controller.getLoadFailure();
            String message = loading ? "Loading Players" : failed ? failure : !available ? availability.reason() : "No Players Found";
            String icon = loading ? "remotely.png" : !available || failed ? "report.png" : "emptyFolder.png";
            if (!Objects.equals(emptyMessage.getMessage(), message)) emptyMessage.setMessage(message);
            if (!Objects.equals(emptyMessage.iconPath, icon)) emptyMessage.setIcon(icon);
            emptyMessage.setPosition(getX() + (getWidth() - emptyMessage.getWidth()) / 2,
                    getY() + Math.max(0, (getHeight() - emptyMessage.getContentHeight()) / 2));
            emptyMessage.advanceOwner(paintOwner(), this, ctx, mouseX, mouseY, delta);
        }
    }

    @Override
    protected void drawContent(IDrawContext ctx, int mouseX, int mouseY) {
        if (emptyMessage != null && empty()) emptyMessage.submitPrepared(ctx, mouseX, mouseY, 0f);
        super.drawContent(ctx, mouseX, mouseY);
    }

    @Override
    protected void onSelectionContextMenu(double mouseX, double mouseY, List<AnimatedWidget> selectedWidgets) {
        showPlayersContextMenu(mouseX, mouseY);
    }

    @Override
    protected void onEmptyContextMenu(double mouseX, double mouseY) {
        showGeneralContextMenu(mouseX, mouseY);
    }

    private void showGeneralContextMenu(double mouseX, double mouseY) {
        ContextMenuWidget.Builder builder = new ContextMenuWidget.Builder(host)
            .addHeaderButton("reload.png", this::fullRefresh, "Refresh List");
        host.showContextMenu((int) mouseX, (int) mouseY, builder);
    }

    private void showPlayersContextMenu(double mouseX, double mouseY) {
        List<AnimatedWidget> selected = getSelectedWidgets();
        if (selected.isEmpty()) return;
        List<UnifiedPlayer> players = new ArrayList<>();
        for (AnimatedWidget w : selected) {
            if (w instanceof PlayerEntryWidget pew) {
                players.add(pew.getPlayer());
            }
        }
        if (players.isEmpty()) return;
        ContextMenuWidget.Builder builder = new ContextMenuWidget.Builder(host)
            .addHeaderButton(new IconButton.Builder().imagePath("delete.png").hint("Kick Selected").accentType(ThemeManager.getAccent("danger"))
                    .onClick(() -> kickSelected(players)).active(controller.canExecutePlayerAction("kick") && players.stream().anyMatch(UnifiedPlayer::isOnline)).build())
            .addHeaderButton(new IconButton.Builder().imagePath("close.png").hint("Ban Selected")
                    .onClick(() -> showBanMultiPopup(players)).active(controller.canExecutePlayerAction("ban")).build())
            .addHeaderButton(new IconButton.Builder().imagePath("heart.png").hint("Unban Selected")
                    .onClick(() -> unbanSelected(players)).active(controller.canExecutePlayerAction("unban")).build());

        IconButton operator = playerAction("op.png", "Toggle Op Selected", "op", () -> toggleOpSelected(players));
        if (controller.isWhitelistEnabled()) {
            builder.addSubmenu("Access", "op.png", access -> access
                    .addIconItem("Toggle Op Selected", operator, null)
                    .addIconItem("Whitelist Selected", playerAction("start.png", "Whitelist Selected", "whitelist",
                            () -> controller.setWhitelisted(players, true)), null)
                    .addIconItem("Unwhitelist Selected", playerAction("stop.png", "Unwhitelist Selected", "unwhitelist",
                            () -> controller.setWhitelisted(players, false)), null), "Manage Operator And Whitelist Access");
        } else {
            builder.addHeaderButton(operator);
        }

        List<PlayerAction> actions = controller.getPlayerActions();
        if (actions != null && actions.size() == 1) {
            PlayerAction action = actions.getFirst();
            builder.addHeaderButton(playerAction(action.icon, action.name, "command", () -> showCustomActionMultiPopup(action, players)));
        } else if (actions != null && !actions.isEmpty()) {
            builder.addSubmenu("Custom Actions", "terminal.png", custom -> {
                for (PlayerAction action : actions) {
                    String label = action.name == null || action.name.isBlank() ? "Custom Action" : action.name;
                    custom.addIconItem(label, playerAction(action.icon, label, "command",
                            () -> showCustomActionMultiPopup(action, players)), null);
                }
            }, "Run A Custom Action For The Selected Players");
        }
        host.showContextMenu((int) mouseX, (int) mouseY, builder);
    }

    private IconButton playerAction(String icon, String hint, String capability, Runnable action) {
        return new IconButton.Builder().imagePath(icon).hint(hint)
                .onClick(action).active(controller.canExecutePlayerAction(capability)).build();
    }

    private void kickSelected(List<UnifiedPlayer> players) {
        for (UnifiedPlayer p : players) controller.kickPlayer(p, "Kicked by operator");
    }

    private void unbanSelected(List<UnifiedPlayer> players) {
        for (UnifiedPlayer p : players) controller.unbanPlayer(p);
    }

    private void toggleOpSelected(List<UnifiedPlayer> players) {
        for (UnifiedPlayer p : players) controller.toggleOp(p);
    }

    private List<String> findCustomVariables(String command) {
        List<String> variables = new ArrayList<>();
        Pattern pattern = Pattern.compile("\\$([a-zA-Z0-9_]+)");
        Matcher matcher = pattern.matcher(command);
        while (matcher.find()) {
            String var = matcher.group(1);
            if (!"name".equalsIgnoreCase(var) && !"uuid".equalsIgnoreCase(var) && !variables.contains(var)) {
                variables.add(var);
            }
        }
        return new ArrayList<>(variables);
    }

    private void showCustomActionMultiPopup(PlayerAction action, List<UnifiedPlayer> players) {
        List<String> variables = findCustomVariables(action.command);
        if (variables.isEmpty()) {
            for (UnifiedPlayer p : players) controller.runCustomCommand(p, action.command);
            return;
        }
        PopupWidget.Builder builder = new PopupWidget.Builder("Execute: " + action.name)
            .size(300, 60 + variables.size() * 30).setAntiOutOfBound(true).setResizable(true);
        Map<String, TextInputWidget> inputs = new HashMap<>();
        Runnable execute = () -> {
            String template = action.command;
            for (Map.Entry<String, TextInputWidget> entry : inputs.entrySet()) {
                String value = entry.getValue().getText();
                template = template.replace("$" + entry.getKey(), value);
            }
            final String command = template;
            for (UnifiedPlayer p : players) controller.runCustomCommand(p, command);
            builder.getWidget().setVisible(false);
        };
        for (String var : variables) {
            TextInputWidget input = new TextInputWidget.Builder().placeholder("Enter value for $" + var).build();
            inputs.put(var, input);
            input.onEnter = () -> {
                int index = variables.indexOf(var);
                if (index >= 0 && index < variables.size() - 1) {
                    TextInputWidget nextWidget = inputs.get(variables.get(index + 1));
                    ((PopupWidget) builder.getWidget()).setFocusedWidget(nextWidget);
                } else {
                    execute.run();
                }
            };
            builder.addRow("", input);
        }
        builder.addTitleAction("Execute", execute, PopupWidget.TitleActionRole.PRIMARY);
        PopupWidget popup = builder.build();
        host.addDrawableChild(popup);
        popup.show();
    }

    private void showBanMultiPopup(List<UnifiedPlayer> players) {
        PopupWidget.Builder builder = new PopupWidget.Builder("Ban Selected")
            .width(320).setAntiOutOfBound(true).setResizable(true);
        TextInputWidget reason = new TextInputWidget.Builder().placeholder("Reason").size(280, 18).build();
        ToggleWidget ipBan = new ToggleWidget.Builder().toggled(false).build();
        builder.addRow(new PopupWidget.PopupRow.Builder("Reason", reason).contentWidth().build());
        builder.addRow(new PopupWidget.PopupRow.Builder("IP Ban?", ipBan).contentWidth().build());
        builder.addTitleAction("Ban", () -> {
            String r = reason.getText().trim();
            boolean ip = ipBan.getValue();
            for (UnifiedPlayer p : players) controller.banPlayer(p, r.isEmpty() ? "Banned by operator" : r, ip);
            builder.getWidget().setVisible(false);
        }, PopupWidget.TitleActionRole.DESTRUCTIVE);
        PopupWidget popup = builder.build();
        host.addDrawableChild(popup);
        popup.show();
    }
}
