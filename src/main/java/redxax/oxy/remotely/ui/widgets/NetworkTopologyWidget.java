package redxax.oxy.remotely.ui.widgets;

import redxax.oxy.remotely.network.NetworkDefinition;
import redxax.oxy.remotely.network.NetworkMember;
import redxax.oxy.remotely.network.NetworkMemberObservation;
import redxax.oxy.remotely.network.NetworkRuntimeConnectionState;
import redxax.oxy.remotely.network.NetworkRuntimeNodePresence;
import redxax.oxy.remotely.network.NetworkRuntimeNodeStatus;
import redxax.oxy.remotely.network.NetworkRuntimeSnapshot;
import redxax.oxy.remotely.network.NetworkTopologyHeat;
import redxax.oxy.remotely.network.RoutingGroup;
import redxax.oxy.remotely.network.RoutingStrategy;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.util.Identifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public class NetworkTopologyWidget extends AnimatedWidget {
    private static final int NODE_HEIGHT = 30;
    private static final int NODE_GAP = 16;
    private static final int ROW_GAP = 34;
    private static final int PADDING = 12;
    private static final int TREE_MARGIN = 14;
    private static final int MIN_NODE_WIDTH = 162;
    private static final int MAX_NODE_WIDTH = 230;
    private NetworkDefinition network;
    private final Map<String, NetworkMemberObservation> observations = new LinkedHashMap<>();
    private final List<NodeEntry> nodes = new ArrayList<>();
    private final Supplier<NetworkRuntimeSnapshot> runtimeSnapshot;
    private final Supplier<Map<String, Integer>> transferFailureHeat;
    private final Function<NetworkMember, String> memberName;
    private final Function<NetworkMember, ?> memberState;
    private final Function<NetworkMember, Identifier> memberIcon;
    private final Consumer<NetworkMember> onMemberSelected;
    private Consumer<NetworkMember> memberMenu;
    private Consumer<String> ruleEditor;
    private BiFunction<Integer, Integer, String> weightLabel = (weight, total) -> "Weight " + weight;
    private RoutingGroup trace;
    private final ReScreen screen;
    private NetworkTopologyHeat selectedHeat;
    private boolean layoutDirty = true;
    private int nodesX;
    private int nodesY;
    private int nodesWidth;
    private boolean childrenActive = true;

    public NetworkTopologyWidget(int x, int y, int width, int height, NetworkDefinition network, List<NetworkMemberObservation> observations, Supplier<NetworkRuntimeSnapshot> runtimeSnapshot, Consumer<NetworkMember> onMemberSelected) {
        this(null, x, y, width, height, network, observations, runtimeSnapshot, () -> NetworkTopologyHeat.STATUS,
                () -> Map.of(), NetworkMember::routeName, null, null, onMemberSelected);
    }

    public NetworkTopologyWidget(int x, int y, int width, int height, NetworkDefinition network, List<NetworkMemberObservation> observations, Supplier<NetworkRuntimeSnapshot> runtimeSnapshot, Supplier<NetworkTopologyHeat> heatMode, Supplier<Map<String, Integer>> transferFailureHeat, Consumer<NetworkMember> onMemberSelected) {
        this(null, x, y, width, height, network, observations, runtimeSnapshot, heatMode, transferFailureHeat,
                NetworkMember::routeName, null, null, onMemberSelected);
    }

    public NetworkTopologyWidget(int x, int y, int width, int height, NetworkDefinition network, List<NetworkMemberObservation> observations, Supplier<NetworkRuntimeSnapshot> runtimeSnapshot, Supplier<NetworkTopologyHeat> heatMode, Supplier<Map<String, Integer>> transferFailureHeat, Function<NetworkMember, String> memberName, Consumer<NetworkMember> onMemberSelected) {
        this(null, x, y, width, height, network, observations, runtimeSnapshot, heatMode, transferFailureHeat,
                memberName, null, null, onMemberSelected);
    }

    public NetworkTopologyWidget(ReScreen screen, int x, int y, int width, int height, NetworkDefinition network,
                                 List<NetworkMemberObservation> observations, Supplier<NetworkRuntimeSnapshot> runtimeSnapshot,
                                 Supplier<NetworkTopologyHeat> heatMode, Supplier<Map<String, Integer>> transferFailureHeat,
                                 Function<NetworkMember, String> memberName, Function<NetworkMember, ?> memberState,
                                 Function<NetworkMember, Identifier> memberIcon,
                                 Consumer<NetworkMember> onMemberSelected) {
        super(x, y, width, height, "");
        this.screen = screen;
        this.network = network;
        if (observations != null) {
            observations.forEach(observation -> this.observations.put(observation.nodeId(), observation));
        }
        this.runtimeSnapshot = runtimeSnapshot;
        this.transferFailureHeat = transferFailureHeat;
        this.memberName = memberName == null ? NetworkMember::routeName : memberName;
        this.memberState = memberState;
        this.memberIcon = memberIcon;
        this.onMemberSelected = onMemberSelected;
        NetworkTopologyHeat initialHeat = heatMode == null ? null : heatMode.get();
        selectedHeat = initialHeat == null ? NetworkTopologyHeat.STATUS : initialHeat;
        syncNodes();
        entranceAnimationEnabled = false;
        animateLayout = false;
        active = false;
        setHeight(preferredHeight(width, network.members().size()));
    }

    private NodeEntry node(NetworkMember member) {
        MountableButtonWidget button = new MountableButtonWidget.Builder(memberName.apply(member))
                .icon(memberIcon == null ? null : memberIcon.apply(member)).build();
        button.hintDelay = 0.12f;
        NodeEntry entry = new NodeEntry(member, button);
        button.setOnClick(() -> {
            if (onMemberSelected != null) onMemberSelected.accept(entry.member);
        });
        button.setSize(100, NODE_HEIGHT);
        button.entranceAnimationEnabled = false;
        button.setAnimateLayout(false);
        return entry;
    }

    public void applyNetwork(NetworkDefinition network, List<NetworkMemberObservation> observations) {
        NetworkDefinition previous = this.network;
        this.network = network;
        this.observations.clear();
        if (observations != null) {
            observations.forEach(observation -> this.observations.put(observation.nodeId(), observation));
        }
        if (previous.members().equals(network.members()) && previous.routingGroups().equals(network.routingGroups())) {
            for (NodeEntry node : nodes) {
                node.button.setName(memberName.apply(node.member));
                if (memberIcon != null) node.button.setIcon(memberIcon.apply(node.member));
                if (!previous.runtime().equals(network.runtime())) node.heat = null;
            }
            invalidatePaint();
            return;
        }
        syncNodes();
        setHeight(preferredHeight(getWidth(), network.members().size()));
    }

    public void setMemberMenu(Consumer<NetworkMember> menu) {
        memberMenu = menu;
        nodes.forEach(this::updateHint);
    }

    private void updateHint(NodeEntry node) {
        if (memberMenu == null) return;
        String action = node.member.isManaged() ? "Open Terminal • Right Click For Server Actions" : "Server Actions";
        if (trace != null && (node.member.isProxy() || node.route != null)) action = ruleHint(trace) + "\n" + action;
        node.button.setHint(action);
    }

    public void setRuleEditor(Consumer<String> editor, BiFunction<Integer, Integer, String> weightLabel) {
        ruleEditor = editor;
        this.weightLabel = weightLabel;
        if (trace != null) traceRule(trace);
    }

    public void addViewOptions(ContextMenuWidget.Builder menu) {
        menu.addSubmenu("Map View", "network.png", page -> {
            for (NetworkTopologyHeat view : NetworkTopologyHeat.values()) {
                String label = switch (view) {
                    case STATUS -> "Status";
                    case PLAYERS -> "Players";
                    case MSPT -> "Tick Time";
                    case MEMORY -> "Memory";
                    case TRANSFER_FAILURES -> "Failed Transfers";
                };
                Runnable select = () -> {
                    selectedHeat = view;
                    invalidatePaint();
                };
                if (selectedHeat == view) page.addIconItem(label, "checkmark.png", select, "Current View");
                else page.addItem(label, select, "Show " + label);
            }
        }, "Choose What Each Server Shows");
        menu.addSubmenu("Trace Join Rule", "merge.png", page -> {
            if (trace == null) page.addIconItem("All Servers", "checkmark.png", () -> traceRule(null), "Current View");
            else page.addItem("All Servers", () -> traceRule(null), "Clear The Route Trace");
            for (RoutingGroup rule : network.routingGroups()) {
                Runnable select = () -> traceRule(rule);
                if (rule.equals(trace)) page.addIconItem(ruleName(rule), "checkmark.png", select, ruleHint(rule));
                else page.addItem(ruleName(rule), select, ruleHint(rule));
            }
            if (ruleEditor != null && (trace != null || network.routingGroups().isEmpty())) {
                String id = trace == null ? "" : trace.id();
                page.addSeparator().addIconItem(trace == null ? "Add Join Rule" : "Edit Join Rule", trace == null ? "add.png" : "edit.png",
                        () -> ruleEditor.accept(id), trace == null ? "Choose Where Players Join" : ruleName(trace));
            }
        }, trace == null ? "Highlight A Rule And Its Fallbacks" : ruleHint(trace));
    }

    public void setMemberIcon(String nodeId, Identifier icon) {
        nodes.stream().filter(node -> node.member.nodeId().equals(nodeId)).findFirst().ifPresent(node -> node.button.setIcon(icon));
    }

    private void syncNodes() {
        Map<String, NodeEntry> existing = nodes.stream().collect(Collectors.toMap(node -> node.member.nodeId(), Function.identity(), (left, right) -> left, LinkedHashMap::new));
        List<NetworkMember> members = new ArrayList<>();
        NetworkMember proxy = network.proxyMember();
        if (proxy != null) {
            members.add(proxy);
        }
        network.members().stream().filter(member -> !member.isProxy()).forEach(members::add);
        nodes.clear();
        for (NetworkMember member : members) {
            NodeEntry entry = existing.get(member.nodeId());
            if (entry == null) {
                entry = node(member);
            } else {
                entry.member = member;
                entry.button.setName(memberName.apply(member));
                if (memberIcon != null) {
                    entry.button.setIcon(memberIcon.apply(member));
                }
            }
            entry.button.setActive(childrenActive);
            entry.heat = null;
            nodes.add(entry);
        }
        layoutDirty = true;
        traceRule(trace == null ? null : network.routingGroups().stream().filter(group -> group.id().equals(trace.id())).findFirst().orElse(null));
    }

    private String ruleName(RoutingGroup group) {
        return group.name().isBlank() ? group.id() : group.name();
    }

    private String ruleHint(RoutingGroup group) {
        String mode = switch (group.strategy()) {
            case ORDERED -> "In Order";
            case LEAST_PLAYERS -> "Fewest Players";
            case WEIGHTED -> "Weighted";
        };
        StringBuilder hint = new StringBuilder(ruleName(group)).append(" • ").append(mode);
        if (!group.forcedHosts().isEmpty()) hint.append("\nHosts • ").append(String.join(", ", group.forcedHosts()));
        if (!group.permission().isBlank()) hint.append("\nPermission • ").append(group.permission());
        return hint.toString();
    }

    private void traceRule(RoutingGroup group) {
        trace = group;
        Map<String, Route> paths = new LinkedHashMap<>();
        LinkedHashSet<String> visited = new LinkedHashSet<>();
        while (group != null && visited.add(group.id())) {
            int depth = visited.size() - 1;
            int position = 0;
            Map<String, Integer> weights = group.weights();
            int total = group.nodeIds().stream().mapToInt(id -> weights.getOrDefault(id, 1)).sum();
            for (String id : group.nodeIds()) {
                position++;
                String label = switch (group.strategy()) {
                    case ORDERED -> position == 1 ? "First Choice" : "Choice " + position;
                    case LEAST_PLAYERS -> "Fewest Players";
                    case WEIGHTED -> weightLabel.apply(weights.getOrDefault(id, 1), total);
                };
                paths.putIfAbsent(id, new Route(depth, position, group.strategy(), label));
            }
            String fallback = group.fallbackGroupId();
            group = fallback.isBlank() ? null : network.routingGroups().stream().filter(rule -> rule.id().equals(fallback)).findFirst().orElse(null);
        }
        for (NodeEntry node : nodes) {
            node.route = paths.get(node.member.nodeId());
            node.heat = null;
            updateHint(node);
        }
        invalidatePaint();
    }

    public static int preferredHeight(int width, int memberCount) {
        int servers = Math.max(0, memberCount - 1);
        int rows = (int) Math.ceil(servers / (double) columns(width));
        return PADDING * 2 + NODE_HEIGHT + rows * (NODE_HEIGHT + ROW_GAP);
    }

    @Override
    public void setWidth(int width) {
        boolean changed = width != getWidth();
        super.setWidth(width);
        setHeight(preferredHeight(width, network.members().size()));
        layoutDirty |= changed;
    }

    @Override
    public void setPosition(int x, int y) {
        boolean changed = x != getX() || y != getY();
        super.setPosition(x, y);
        layoutDirty |= changed;
    }

    private void layoutNodes() {
        int x = getX();
        int y = getY();
        int width = getWidth();
        if (!layoutDirty && nodesX == x && nodesY == y && nodesWidth == width) {
            return;
        }
        layoutDirty = false;
        nodesX = x;
        nodesY = y;
        nodesWidth = width;
        if (nodes.isEmpty()) return;
        int proxyY = y + PADDING;
        MountableButtonWidget proxy = nodes.getFirst().button;
        int contentWidth = Math.max(1, width - TREE_MARGIN * 2);
        int proxyWidth = Math.min(MAX_NODE_WIDTH, contentWidth);
        proxy.setPosition(x + (width - proxyWidth) / 2, proxyY);
        proxy.setSize(proxyWidth, NODE_HEIGHT);
        int backendCount = nodes.size() - 1;
        if (backendCount == 0) return;
        int columns = Math.min(columns(width), backendCount);
        int gridY = proxyY + NODE_HEIGHT + ROW_GAP;
        int rows = (int) Math.ceil(backendCount / (double) columns);
        for (int row = 0; row < rows; row++) {
            int firstIndex = 1 + row * columns;
            int count = Math.min(columns, nodes.size() - firstIndex);
            int nodeWidth = Math.min(MAX_NODE_WIDTH, Math.max(1, (contentWidth - (columns - 1) * NODE_GAP) / columns));
            int rowWidth = count * nodeWidth + Math.max(0, count - 1) * NODE_GAP;
            int rowX = getX() + (getWidth() - rowWidth) / 2;
            for (int column = 0; column < count; column++) {
                MountableButtonWidget server = nodes.get(firstIndex + column).button;
                server.setPosition(rowX + column * (nodeWidth + NODE_GAP), gridY + row * (NODE_HEIGHT + ROW_GAP));
                server.setSize(nodeWidth, NODE_HEIGHT);
            }
        }
    }

    @Override
    protected void drawContent(IDrawContext ctx, int mouseX, int mouseY) {
        layoutNodes();
        updateNodes();
        if (nodes.size() > 1) drawConnections(ctx, mouseX, mouseY);
        for (NodeEntry node : nodes) {
            if (node.route != null) drawRoute(ctx, node);
            node.button.render(ctx, mouseX, mouseY, 0f);
        }
    }

    private void drawConnections(IDrawContext ctx, int mouseX, int mouseY) {
        MountableButtonWidget proxy = nodes.getFirst().button;
        int center = proxy.getX() + proxy.getWidth() / 2;
        int start = proxy.getY() + NODE_HEIGHT;
        int firstFork = start + 12;
        int spine = nodes.get(1).button.getX() - 8;
        int normal = ThemeManager.getColor(ThemeColor.textDark);
        int emphasis = ThemeManager.getAccent("calm").getAccentColor();
        boolean hoverProxy = childrenActive && proxy.isMouseOver(mouseX, mouseY);
        NodeEntry hovered = null;
        for (int i = 1; i < nodes.size(); i++) {
            NodeEntry node = nodes.get(i);
            drawBranch(ctx, node, center, start, firstFork, spine, hoverProxy ? emphasis : normal);
            if (childrenActive && node.button.isMouseOver(mouseX, mouseY)) hovered = node;
        }
        if (trace != null) {
            for (NodeEntry node : nodes) {
                if (node.highlight) drawBranch(ctx, node, center, start, firstFork, spine, emphasis);
            }
        }
        if (hovered != null) drawBranch(ctx, hovered, center, start, firstFork, spine, emphasis);
    }

    private void drawBranch(IDrawContext ctx, NodeEntry node, int center, int start, int firstFork, int spine, int color) {
        int fork = node.button.getY() - ROW_GAP + 12;
        int branch = node.button.getX() + node.button.getWidth() / 2;
        ctx.fill(center, start, center + 1, firstFork + 1, color);
        int from = center;
        if (fork != firstFork) {
            ctx.fill(spine, firstFork, center + 1, firstFork + 1, color);
            ctx.fill(spine, firstFork, spine + 1, fork + 1, color);
            from = spine;
        }
        ctx.fill(Math.min(from, branch), fork, Math.max(from, branch) + 1, fork + 1, color);
        ctx.fill(branch, fork, branch + 1, node.button.getY() - (node.route == null ? 0 : 15), color);
    }

    private void drawRoute(IDrawContext ctx, NodeEntry node) {
        int center = node.button.getX() + node.button.getWidth() / 2;
        int color = node.highlight ? ThemeManager.getAccent("calm").getAccentColor() : ThemeManager.getColor(ThemeColor.text);
        if (node.labelRevision != TextRenderer.metricsRevision()) {
            node.labelWidth = TextRenderer.tr.getWidth(node.label);
            node.labelRevision = TextRenderer.metricsRevision();
        }
        ctx.drawText(node.label, center - node.labelWidth / 2, node.button.getY() - 12, color, false);
    }

    private void updateRoutes(NetworkRuntimeSnapshot runtime) {
        int depth = Integer.MAX_VALUE;
        int fewestPlayers = Integer.MAX_VALUE;
        NodeEntry first = null;
        if (runtime != null && runtime.connected() && !nodes.isEmpty() && isRuntimeActive(nodes.getFirst().member, nodes.getFirst().state)) {
            for (NodeEntry node : nodes) {
                if (node.route == null || !acceptsJoins(node) || node.route.depth() > depth) continue;
                if (first == null || node.route.depth() < depth) {
                    depth = node.route.depth();
                    first = node;
                    fewestPlayers = Integer.MAX_VALUE;
                }
                if (node.route.position() < first.route.position()) first = node;
                fewestPlayers = Math.min(fewestPlayers, node.presence.players());
            }
        }
        for (NodeEntry node : nodes) {
            if (node.member.isProxy()) continue;
            Route route = node.route;
            node.highlight = route != null && route.depth() == depth && acceptsJoins(node) && switch (route.strategy()) {
                case ORDERED -> node == first;
                case LEAST_PLAYERS -> node.presence.players() == fewestPlayers;
                case WEIGHTED -> true;
            };
            if (route == null) continue;
            String choice = route.label();
            if (node.highlight && route.strategy() == RoutingStrategy.ORDERED) choice = "First Available";
            else if (node.highlight && route.strategy() == RoutingStrategy.LEAST_PLAYERS) choice = "Lowest Count";
            else if (node.presence != null && node.presence.status() == NetworkRuntimeNodeStatus.ONLINE && isRuntimeActive(node.member, node.state) && !acceptsJoins(node)) choice = "Full";
            String label = route.depth() == 0 ? choice : "Fallback " + route.depth() + " • " + choice;
            if (!node.label.equals(label)) {
                node.label = label;
                node.labelRevision = -1;
            }
        }
    }

    private boolean acceptsJoins(NodeEntry node) {
        NetworkRuntimeNodePresence presence = node.presence;
        return presence != null && presence.status() == NetworkRuntimeNodeStatus.ONLINE && isRuntimeActive(node.member, node.state)
                && (presence.capacity() < 1 || presence.players() < presence.capacity());
    }

    private void updateNodes() {
        NetworkRuntimeSnapshot runtime = snapshot();
        NetworkRuntimeConnectionState connectionState = runtime == null ? null : runtime.state();
        long now = Clock.system().millis();
        long nextExpiry = Long.MAX_VALUE;
        boolean changed = false;
        for (NodeEntry node : nodes) {
            NetworkMember member = node.member;
            MountableButtonWidget button = node.button;
            String state = stateName(memberState == null ? null : memberState.apply(member));
            NetworkRuntimeNodePresence presence = livePresence(runtime, member, now).orElse(null);
            if (presence != null && presence.expiresAt() > now) nextExpiry = Math.min(nextExpiry, presence.expiresAt());
            if (selectedHeat != NetworkTopologyHeat.STATUS && presence != null && (presence.status() == NetworkRuntimeNodeStatus.OFFLINE || presence.status() == NetworkRuntimeNodeStatus.REVOKED)) presence = null;
            int failures = selectedHeat == NetworkTopologyHeat.TRANSFER_FAILURES ? transferFailures(member) : 0;
            if (node.heat != selectedHeat || !Objects.equals(node.state, state) || !Objects.equals(node.presence, presence)
                    || node.connectionState != connectionState || node.failures != failures) {
                changed = true;
                if (!member.isProxy()) button.setDescription((member.isManaged() ? "" : "External • ") + detail(member, state, presence, runtime, failures));
                button.setHiddenText(member.isProxy() ? "" : member.routeName());
                node.heat = selectedHeat;
                node.state = state;
                node.presence = presence;
                node.connectionState = connectionState;
                node.failures = failures;
            }
            button.setAccent(accent(member, state, presence, failures));
        }
        if (changed) {
            if (trace != null) updateRoutes(runtime);
            if (!nodes.isEmpty() && nodes.getFirst().member.isProxy()) updateProxy(nodes.getFirst(), runtime);
        }
        if (nextExpiry != Long.MAX_VALUE) FrameSchedule.deadline(nextExpiry);
    }

    private void updateProxy(NodeEntry proxy, NetworkRuntimeSnapshot runtime) {
        String role = trace == null ? "Proxy" : ruleName(trace);
        String description = detail(proxy.member, proxy.state, proxy.presence, runtime, proxy.failures);
        if ((selectedHeat == NetworkTopologyHeat.STATUS || selectedHeat == NetworkTopologyHeat.PLAYERS)
                && proxy.presence == null && runtime != null && runtime.connected() && isRuntimeActive(proxy.member, proxy.state)) {
            int players = 0;
            int reporting = 0;
            boolean complete = true;
            for (NodeEntry node : nodes) {
                if (node.member.isProxy() || !isRuntimeActive(node.member, node.state)) continue;
                if (node.presence == null || node.presence.status() == NetworkRuntimeNodeStatus.OFFLINE || node.presence.status() == NetworkRuntimeNodeStatus.REVOKED) {
                    complete = false;
                    break;
                }
                reporting++;
                players += node.presence.players();
            }
            if (complete && reporting > 0) description = "Running • " + players + (players == 1 ? " Player" : " Players");
        }
        proxy.button.setDescription(role + " • " + description);
    }

    private static int columns(int width) {
        return Math.clamp(Math.max(1, (width - TREE_MARGIN * 2 + NODE_GAP) / (MIN_NODE_WIDTH + NODE_GAP)), 1, 4);
    }

    private Accent accent(NetworkMember member, String state, NetworkRuntimeNodePresence presence, int failures) {
        if (state.equals("CRASHED")) return ThemeManager.getAccent("danger");
        if (!isRuntimeActive(member, state)) return ThemeManager.getDefaultAccent();
        boolean danger = switch (selectedHeat) {
            case STATUS -> {
                if (presence != null) yield presence.status() == NetworkRuntimeNodeStatus.REVOKED || presence.status() == NetworkRuntimeNodeStatus.OFFLINE;
                NetworkMemberObservation observation = observations.get(member.nodeId());
                yield observation != null && switch (observation.state()) {
                    case DEGRADED, INSECURE, UNREACHABLE -> true;
                    default -> false;
                };
            }
            case PLAYERS -> presence != null && presence.capacity() > 0 && presence.players() >= presence.capacity();
            case MSPT -> presence != null && presence.mspt() >= 50;
            case MEMORY -> presence != null && presence.heapMaximum() > 0 && presence.heapUsed() >= 0.9 * presence.heapMaximum();
            case TRANSFER_FAILURES -> failures >= 4;
        };
        return danger ? ThemeManager.getAccent("danger") : ThemeManager.getDefaultAccent();
    }

    private String detail(NetworkMember member, String state, NetworkRuntimeNodePresence presence, NetworkRuntimeSnapshot runtime, int failures) {
        if (selectedHeat == NetworkTopologyHeat.TRANSFER_FAILURES) {
            return failures + (failures == 1 ? " Failed Transfer" : " Failed Transfers") + " In 24 Hours";
        }
        if (!isRuntimeActive(member, state)) {
            return state.isBlank() ? "Unavailable" : titleCase(state);
        }
        if (presence == null) {
            if (selectedHeat != NetworkTopologyHeat.STATUS) return "No Live Data";
            if (member.resyncEnabled() && network.runtime().enabled()) {
                if (member.isProxy() && runtime != null && runtime.connected()) return "Running • ReSync Connected";
                String connection = runtime == null || runtime.connected() ? "Unavailable" : titleCase(runtime.state().name());
                return (member.isManaged() && !state.isBlank() ? titleCase(state) + " • " : "") + "ReSync " + connection;
            }
            return (member.isManaged() && !state.isBlank() ? titleCase(state) + " • " : "") + member.address() + ":" + member.port();
        }
        return switch (selectedHeat) {
            case STATUS -> presenceDetail(presence);
            case PLAYERS -> presence.capacity() > 0 ? presence.players() + "/" + presence.capacity() + " Players" : presence.players() + " Players";
            case MSPT -> presence.mspt() < 0 ? "Tick Time Unavailable" : String.format(Locale.ROOT, "%.1f ms Per Tick", presence.mspt());
            case MEMORY -> presence.heapMaximum() < 1 ? "Memory Unavailable" : Math.round((double) presence.heapUsed() / presence.heapMaximum() * 100) + "% Memory Used";
            case TRANSFER_FAILURES -> throw new IllegalStateException("Transfer Failure View Was Already Resolved");
        };
    }

    private String presenceDetail(NetworkRuntimeNodePresence presence) {
        if (presence.status() == NetworkRuntimeNodeStatus.OFFLINE || presence.status() == NetworkRuntimeNodeStatus.REVOKED) {
            return "ReSync " + titleCase(presence.status().name());
        }
        String players = presence.capacity() > 0 ? presence.players() + "/" + presence.capacity() + " Players" : presence.players() + (presence.players() == 1 ? " Player" : " Players");
        if (presence.status() != NetworkRuntimeNodeStatus.ONLINE) return titleCase(presence.status().name()) + " • " + players;
        return presence.tps() < 0 ? players : players + " • " + String.format(Locale.ROOT, "%.1f TPS", presence.tps());
    }

    private boolean isRuntimeActive(NetworkMember member, String state) {
        return memberState == null || !member.isManaged() || state.equals("RUNNING") || state.equals("SAVING") || state.equals("SAVED");
    }

    private static String stateName(Object state) {
        if (state == null) {
            return "";
        }
        return state instanceof Enum<?> value ? value.name().toUpperCase(Locale.ROOT) : String.valueOf(state).trim().toUpperCase(Locale.ROOT);
    }

    private Optional<NetworkRuntimeNodePresence> livePresence(NetworkRuntimeSnapshot runtime, NetworkMember member, long now) {
        return runtime == null ? Optional.empty() : runtime.liveNode(member.nodeId(), now);
    }

    private NetworkRuntimeSnapshot snapshot() {
        return runtimeSnapshot == null ? null : runtimeSnapshot.get();
    }

    private int transferFailures(NetworkMember member) {
        Map<String, Integer> heat = transferFailureHeat == null ? Map.of() : transferFailureHeat.get();
        return heat == null ? 0 : heat.getOrDefault(member.nodeId(), 0);
    }

    private String titleCase(String value) {
        String normalized = value == null ? "" : value.toLowerCase(Locale.ROOT).replace('_', ' ');
        StringBuilder result = new StringBuilder(normalized.length());
        boolean capitalize = true;
        for (char character : normalized.toCharArray()) {
            result.append(capitalize ? Character.toUpperCase(character) : character);
            capitalize = character == ' ';
        }
        return result.toString();
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (!isVisible() || !childrenActive) return super.mouseClicked(event);
        layoutNodes();
        if (event.button() == ReMouseButton.RIGHT && isMouseOver(event.x(), event.y())) {
            for (NodeEntry node : nodes) {
                if (memberMenu == null || !node.button.isMouseOver(event.x(), event.y())) continue;
                memberMenu.accept(node.member);
                return event.finish(true);
            }
            if (screen != null) {
                ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(screen);
                addViewOptions(menu);
                screen.showContextMenu(event.x(), event.y(), menu);
                return event.finish(true);
            }
        }
        if (event.button() != ReMouseButton.LEFT) return super.mouseClicked(event);
        for (int index = nodes.size() - 1; index >= 0; index--) {
            if (nodes.get(index).button.mouseClicked(event)) {
                return true;
            }
        }
        return super.mouseClicked(event);
    }

    @Override
    public void renderHintOverlay(IDrawContext context) {
        super.renderHintOverlay(context);
        nodes.forEach(node -> node.button.renderHintOverlay(context));
    }

    @Override
    public void setVisible(boolean visible) {
        super.setVisible(visible);
        nodes.forEach(node -> node.button.setVisible(visible));
    }

    @Override
    public void setActive(boolean active) {
        super.setActive(false);
        childrenActive = active;
        nodes.forEach(node -> node.button.setActive(active));
    }

    private record Route(int depth, int position, RoutingStrategy strategy, String label) {
    }

    private static final class NodeEntry {
        private NetworkMember member;
        private final MountableButtonWidget button;
        private Route route;
        private String label = "";
        private int labelWidth;
        private long labelRevision = -1;
        private boolean highlight;
        private NetworkTopologyHeat heat;
        private String state;
        private NetworkRuntimeNodePresence presence;
        private NetworkRuntimeConnectionState connectionState;
        private int failures;

        private NodeEntry(NetworkMember member, MountableButtonWidget button) {
            this.member = member;
            this.button = button;
        }
    }
}
