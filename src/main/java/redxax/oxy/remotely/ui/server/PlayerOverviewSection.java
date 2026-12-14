package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.data.managed.PlayerAction;
import redxax.oxy.remotely.data.player.management.PlayerManagementSnapshot;
import redxax.oxy.remotely.data.player.model.UnifiedPlayer;
import redxax.oxy.remotely.ui.widgets.management.PlayerActionMenu;
import redxax.oxy.remotely.ui.widgets.management.PlayerDetails;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController.ActionValue;
import redxax.oxy.remotely.ui.widgets.management.PlayerManagerController.Actions;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.widgets.TitledRowWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.util.Identifier;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class PlayerOverviewSection implements AutoCloseable {
    private static final int MIN_MAP_HEIGHT = 96;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("MMM d, HH:mm").withZone(ZoneId.systemDefault());
    private final PlayerManagementScreen screen;
    private final Container container;
    private final PlayerDetails details = new PlayerDetails();
    private final PlayerMapPreview map;
    private final PopupWidget nearby;
    private final int mapChrome;
    private int mapHeight = -1;
    private int mapWidth = -1;
    private final PopupWidget commands = new PopupWidget.Builder("Custom Actions").pos(0, 0).setAntiOutOfBound(false).setResizable(false).setExpandWithDropdowns(true)
            .enableCollapseOnClose(true).padding(5).rowGap(4).build();
    private final MountableButtonWidget identity;
    private String playTime = "Unknown";
    private String lastSeen = "Unknown";
    private int sessionCount;
    private final MountableButtonWidget ban = PlayerManagementScreen.line("Ban", "", "close.png");
    private final Map<String, Command> actions = new LinkedHashMap<>();
    private final PlayerActionMenu.Controls controls;
    private String stamp = "";
    private Actions actionSource;
    private boolean commandsAllowed;
    private boolean closed;
    private UUID target;

    PlayerOverviewSection(PlayerManagementScreen screen, Container container) {
        this.screen = screen;
        this.container = container;
        map = new PlayerMapPreview(screen);
        nearby = new PopupWidget.Builder("Nearby Players").pos(0, 0).setAntiOutOfBound(false).setResizable(false)
                .setExpandWithDropdowns(true).enableCollapseOnClose(true).setMinSize(1, 1).padding(4).topPadding(0).rowGap(0).build();
        map.setHeight(MIN_MAP_HEIGHT);
        nearby.setRows(List.of(new PopupWidget.PopupRow.Builder("", map).minHeight(MIN_MAP_HEIGHT).build()));
        nearby.fitContentHeight();
        mapChrome = nearby.getHeight() - map.getHeight();
        identity = new MountableButtonWidget.Builder(PlayerDetails.name(screen.player)).iconPath("steve.png").iconInset(0).build();
        identity.setHeight(34);
        controls = PlayerActionMenu.mount(identity, () -> screen, () -> screen.player, screen.controller);
        identity.setOnClick(screen::copyUuid);
        container.replaceWidgets(List.of(identity, details.widget(), nearby, ban, commands));
        ban.setVisible(false);
        retarget(screen.player);
    }

    void retarget(UnifiedPlayer player) {
        if (closed) return;
        if (!player.getUuid().equals(target)) {
            target = player.getUuid();
            playTime = "Unknown";
            lastSeen = "Unknown";
            sessionCount = 0;
            stamp = "";
            details.update(null);
            map.update(null);
        }
        tick();
    }

    void update(PlayerManagementSnapshot value) {
        if (closed || value == null || !screen.player.getUuid().equals(value.player().getUuid())) return;
        details.update(value);
        map.update(value);
        if (value.dossier() != null) {
            var dossier = value.dossier();
            playTime = PlayerDetails.duration(dossier.getTotalPlayTimeMs());
            sessionCount = dossier.getSessions().size();
            lastSeen = date(dossier.getLastSeenAt());
        } else {
            long now = System.currentTimeMillis();
            long total = value.localSessions().stream().mapToLong(visit -> Math.max(0, (visit.endTime > 0 ? visit.endTime : screen.player.isOnline() ? now : visit.startTime) - visit.startTime)).sum();
            playTime = PlayerDetails.duration(total);
            sessionCount = value.localSessions().size();
            lastSeen = date(screen.player.getLastSeenValue());
        }
        tick();
    }

    void tick() {
        if (closed) return;
        String next = PlayerDetails.name(screen.player) + "|" + screen.player.isOnline() + "|" + screen.player.isOp() + "|" + screen.player.getBan().getValue() + "|" + screen.controller.isWhitelisted(screen.player) + "|" + playTime + "|" + lastSeen + "|" + sessionCount;
        if (!next.equals(stamp)) {
            stamp = next;
            identity.setName(PlayerDetails.name(screen.player));
            identity.setDescription((screen.player.isOnline() ? "Online" : "Offline") + (screen.player.isOp() ? " · Operator" : "") + (screen.controller.isWhitelisted(screen.player) ? " · Whitelisted" : "") + " · " + playTime + " Played · " + sessionCount + " Sessions · Last Seen " + lastSeen);
            ban.setVisible(screen.player.getBan().getValue() != null);
            ban.setDescription(String.valueOf(screen.player.getBan().getValue()));
        }
        Identifier face = screen.playerFace(screen.player.getUuid());
        if (!Objects.equals(identity.getIconId(), face)) identity.setIcon(face);
        controls.update();
        boolean allowed = screen.controller.canExecutePlayerAction("command");
        if (allowed != commandsAllowed) {
            commandsAllowed = allowed;
            actions.values().forEach(action -> action.widget().setActive(allowed));
        }
        Actions configured = screen.controller.playerActionsSnapshot();
        if (configured == actionSource) { resize(); return; }
        actionSource = configured;
        List<PopupWidget.PopupRow> rows = new ArrayList<>();
        Set<String> retained = new LinkedHashSet<>();
        for (ActionValue value : configured.values()) {
            if (value.command() == null || value.command().isBlank()) continue;
            PlayerAction action = new PlayerAction(value.name(), value.icon(), value.command());
            action.uuid = value.uuid();
            retained.add(action.uuid);
            Command entry = actions.computeIfAbsent(action.uuid, id -> {
                MountableButtonWidget widget = PlayerManagementScreen.line(action.name, action.command, action.icon);
                return new Command(widget, new PopupWidget.PopupRow.Builder("", widget).id(id).minHeight(30).build());
            });
            entry.widget().setName(action.name);
            entry.widget().setDescription(action.command);
            entry.widget().setIcon(Identifier.icon(action.icon));
            entry.widget().setOnClick(() -> screen.executePlayerAction(action));
            entry.widget().setActive(allowed);
            rows.add(entry.row());
        }
        actions.entrySet().removeIf(entry -> {
            if (retained.contains(entry.getKey())) return false;
            WidgetCleanup.cleanup(entry.getValue().widget());
            return true;
        });
        List<PopupWidget.PopupRow> pairs = new ArrayList<>();
        for (int index = 0; index < rows.size(); index += 2) {
            TitledRowWidget.Builder pair = new TitledRowWidget.Builder().fieldSpacing(6).minFieldWidth(112).size(400, 30);
            for (int item = index; item < Math.min(index + 2, rows.size()); item++) pair.addField("", rows.get(item).getWidgets().getFirst());
            pairs.add(new PopupWidget.PopupRow.Builder("", pair.build()).minHeight(30).build());
        }
        commands.setRows(pairs);
        commands.setTitleBadge(Integer.toString(rows.size()));
        commands.setVisible(!rows.isEmpty());
        container.updateWidgetPositions();
        resize();
    }

    private static String date(long time) { return time > 0 ? DATE.format(Instant.ofEpochMilli(time)) : "Unknown"; }
    void resize() {
        if (closed) return;
        int occupied = container.calculateTotalHeight() - nearby.getHeight();
        int height = Math.max(MIN_MAP_HEIGHT, container.getContentHeight() - container.getPadding() * 2 - occupied - mapChrome);
        int width = nearby.getWidth();
        if (mapHeight == height && mapWidth == width) return;
        mapHeight = height;
        mapWidth = width;
        map.setHeight(height);
        int collapsedHeight = nearby.getHeight();
        nearby.fitContentHeight();
        if (nearby.isCollapsed) {
            nearby.setHeight(collapsedHeight);
            nearby.snapAnimatedHeight();
        }
        nearby.scrollController().snap(0);
        container.updateWidgetPositions();
    }

    void updateMap(PlayerManagementSnapshot value) {
        if (!closed && screen.player.getUuid().equals(value.player().getUuid())) map.update(value);
    }

    void active(boolean value) {
        int top = container.getContentTop();
        boolean visible = value && !nearby.isCollapsed && nearby.getY() + nearby.getHeight() > top && nearby.getY() < top + container.getContentHeight();
        map.active(visible, screen.previewNeedsSurface());
    }

    boolean dismissContainer() { return map.dismissContainer(); }
    void suspend() { map.suspend(); }

    WorldMapSession surface(UUID id) { return map.surface(id); }
    @Override public void close() { closed = true; controls.close(); map.cleanup(); }
    private record Command(MountableButtonWidget widget, PopupWidget.PopupRow row) {}
}
