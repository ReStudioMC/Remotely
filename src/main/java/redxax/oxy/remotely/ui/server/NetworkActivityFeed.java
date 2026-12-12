package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.network.NetworkDefinition;
import redxax.oxy.remotely.network.NetworkJob;
import redxax.oxy.remotely.network.NetworkJobStatus;
import redxax.oxy.remotely.network.NetworkJobType;
import redxax.oxy.remotely.network.NetworkLifecycleAction;
import redxax.oxy.remotely.network.NetworkLifecycleJob;
import redxax.oxy.remotely.network.NetworkLifecycleOperation;
import redxax.oxy.remotely.network.NetworkLifecyclePlanner;
import redxax.oxy.remotely.network.NetworkLifecycleStatus;
import redxax.oxy.remotely.network.NetworkLifecycleStep;
import redxax.oxy.remotely.network.NetworkLifecycleStepStatus;
import redxax.oxy.remotely.network.NetworkMember;
import redxax.oxy.remotely.network.NetworkRuntimeNodePresence;
import redxax.oxy.remotely.network.NetworkRuntimeNodeStatus;
import redxax.oxy.remotely.network.NetworkRuntimeSnapshot;
import restudio.rescreen.platform.Clock;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.rescreen.PanelContent;
import restudio.rescreen.ui.rescreen.PanelSection;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.util.Identifier;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

final class NetworkActivityFeed {
    private static final int LIMIT = 8;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final Comparator<Event> NEWEST = Comparator.comparingLong(Event::time).reversed();
    private final PanelSection section = new PanelSection("Recent Activity", true);
    private final AnimatedWidget startOrder = PanelContent.caption("", 180);
    private final NetworkLifecyclePlanner planner = new NetworkLifecyclePlanner();
    private final Supplier<List<MountableButtonWidget>> historyRows;
    private final Runnable reveal;
    private boolean showingHistory;
    private final Consumer<NetworkMember> serverMenu;
    private final Map<String, NetworkMember> members = new HashMap<>();
    private final Map<String, Observation> previous = new HashMap<>();
    private final List<Event> live = new ArrayList<>();
    private final List<Event> saved = new ArrayList<>();
    private final List<IconButton> buttons = new ArrayList<>();
    private final List<PanelContent.Entry> rows = new ArrayList<>();
    private boolean showingOrder;
    private Event created;
    private List<Event> visible = List.of();
    private List<NetworkLifecycleJob> lastLifecycle = List.of();
    private List<NetworkJob> lastJobs = List.of();
    private NetworkDefinition lastNetwork;

    NetworkActivityFeed(Supplier<List<MountableButtonWidget>> historyRows, Consumer<NetworkMember> serverMenu, Runnable reveal) {
        this.historyRows = historyRows;
        this.reveal = reveal;
        this.serverMenu = serverMenu;
        rows.add(new PanelContent.Entry(startOrder));
        for (int i = 0; i < LIMIT; i++) {
            int index = i;
            IconButton button = new IconButton.Builder().size(180, 18).iconSize(12).iconPadding(3).transparent(true).animateElevation(false)
                    .hintDelay(0.15f).entranceAnimation(false).onClick(() -> open(visible.get(index))).build();
            buttons.add(button);
            rows.add(new PanelContent.Entry(button));
        }
        section.setVisible(false);
    }

    AnimatedWidget widget() {
        return section;
    }

    boolean showingHistory() {
        return showingHistory;
    }

    void openHistory() {
        if (!showingHistory) renderHistory();
        if (section.isCollapsed) section.collapse(false);
        reveal.run();
    }

    void closeHistory() {
        if (!showingHistory) return;
        renderActivity();
        if (section.isCollapsed) section.collapse(false);
        reveal.run();
    }

    private void renderHistory() {
        List<MountableButtonWidget> operations = historyRows.get();
        if (operations.isEmpty()) {
            renderActivity();
            return;
        }
        List<PanelContent.Entry> entries = new ArrayList<>(operations.size());
        for (MountableButtonWidget operation : operations) {
            operation.setHeight(30);
            entries.add(new PanelContent.Entry(operation));
        }
        operations.getFirst().addMountedWidget(new SquareButtonWidget.Builder().identifier(Identifier.icon("goback.png"))
                .size(18, 18).animateElevation(false).hint("Back To Activity").hintDelay(0.15f).onClick(this::closeHistory).build());
        showingHistory = true;
        section.setTitle("Recent Operations");
        section.setEntries(entries);
        section.setVisible(true);
    }

    private void renderActivity() {
        showingHistory = false;
        section.setTitle("Recent Activity");
        section.setEntries(rows.subList(showingOrder ? 0 : 1, visible.size() + 1));
        section.setVisible(showingOrder || !visible.isEmpty());
    }

    boolean sync(NetworkDefinition network, List<NetworkLifecycleJob> lifecycle, List<NetworkJob> jobs, NetworkRuntimeSnapshot runtime,
                 Function<NetworkMember, String> displayName, Function<NetworkMember, String> memberState) {
        boolean reset = lastNetwork == null || !network.networkId().equals(lastNetwork.networkId());
        if (reset) {
            live.clear();
            previous.clear();
        }
        boolean membership = reset || !network.members().equals(lastNetwork.members());
        if (membership) {
            members.clear();
            for (NetworkMember member : network.members()) members.put(member.nodeId(), member);
            previous.keySet().retainAll(members.keySet());
            live.removeIf(event -> !members.containsKey(event.node()));
        }
        long now = Clock.system().millis();
        boolean revised = membership || network.revision() != lastNetwork.revision();
        if (revised) updateStartOrder(network, displayName);
        boolean historyChanged = revised || !lastLifecycle.equals(lifecycle) || !lastJobs.equals(jobs);
        if (historyChanged) {
            saved.clear();
            for (NetworkLifecycleJob job : lifecycle) {
                if (!network.networkId().equals(job.networkId()) || job.status() == NetworkLifecycleStatus.READY) continue;
                if (job.status() == NetworkLifecycleStatus.INTERRUPTED && !job.canResume(network, lifecycle)) continue;
                if (job.status() == NetworkLifecycleStatus.RUNNING && !job.matches(network)) continue;
                addSteps(job, displayName);
            }
            for (NetworkJob job : jobs) {
                if (network.networkId().equals(job.networkId()) && job.status().isTerminal() && job.type() != NetworkJobType.LIFECYCLE) addJob(job);
            }
            NetworkMember proxy = network.proxyMember();
            created = saved.isEmpty() && proxy != null && network.createdAt() > 0 && network.createdAt() <= now
                    ? new Event(network.createdAt(), proxy.nodeId(), "", "Network Created", "Open Proxy Actions", "network.png", false) : null;
            if (created != null) saved.add(created);
            lastNetwork = network;
            lastLifecycle = lifecycle;
            lastJobs = jobs;
        }
        boolean changed = historyChanged;
        boolean stopped = !startOrder.getMessage().isEmpty();
        for (NetworkMember member : network.members()) {
            String state = memberState.apply(member);
            if (member.isManaged() && !"STOPPED".equals(state) && !"OFFLINE".equals(state)) stopped = false;
            if ("SAVING".equals(state) || "SAVED".equals(state)) state = "RUNNING";
            NetworkRuntimeNodePresence presence = member.isProxy() || runtime == null ? null : runtime.liveNode(member.nodeId(), now).orElse(null);
            Observation current = new Observation(state, presence == null ? null : presence.status(), presence == null ? 0 : presence.players());
            Observation before = previous.put(member.nodeId(), current);
            if (before == null || before.equals(current)) continue;
            changed |= observe(member.nodeId(), displayName.apply(member), before, current, now);
        }
        boolean resize = (changed || stopped != showingOrder) && publish(stopped);
        if (!showingHistory) return resize;
        if (historyChanged) renderHistory();
        return historyChanged;
    }

    private void updateStartOrder(NetworkDefinition network, Function<NetworkMember, String> displayName) {
        StringBuilder order = new StringBuilder();
        if (network.proxyMember() != null) {
            boolean parallel = false;
            for (NetworkLifecycleStep step : planner.plan(network, NetworkLifecycleOperation.START)) {
                if (step.action() != NetworkLifecycleAction.START) {
                    parallel = false;
                    continue;
                }
                if (!order.isEmpty()) order.append(parallel ? " + " : " → ");
                order.append(displayName.apply(members.get(step.nodeId())));
                parallel = true;
            }
        }
        String label = order.isEmpty() ? "" : "Start Order   " + order;
        startOrder.setText(label);
        startOrder.setHint(label);
    }

    private boolean observe(String node, String name, Observation before, Observation current, long now) {
        boolean changed = false;
        if (known(current.state()) && known(before.state()) && !current.state().equals(before.state())) {
            boolean crashed = current.state().equals("CRASHED");
            add(live, new Event(now, node, current.state(), name + " • " + title(current.state()), title(before.state()) + " → " + title(current.state()),
                    "terminal.png", crashed));
            changed = true;
        }
        if (current.status() == null || before.status() == null) return changed;
        if (current.status() != before.status()) {
            String admission = switch (current.status()) {
                case ONLINE -> "Accepting Players";
                case DRAINING -> "Draining";
                case MAINTENANCE -> "Maintenance Enabled";
                case OFFLINE -> "ReSync Offline";
                case REVOKED -> "ReSync Access Revoked";
            };
            add(live, new Event(now, node, current.status().name(), name + " • " + admission, "", "terminal.png", false));
            changed = true;
        }
        if (current.reporting() && before.reporting() && before.players() != current.players()) {
            int players = current.players();
            String label = name + " • " + before.players() + " → " + players + (players == 1 ? " Player" : " Players");
            add(live, new Event(now, node, "", label, "", "people.png", false));
            changed = true;
        }
        return changed;
    }

    private void addSteps(NetworkLifecycleJob job, Function<NetworkMember, String> displayName) {
        boolean failedStep = false;
        for (NetworkLifecycleStep step : job.steps()) {
            boolean failed = step.status() == NetworkLifecycleStepStatus.FAILED;
            if (!failed && step.status() != NetworkLifecycleStepStatus.SUCCEEDED) continue;
            failedStep |= failed;
            NetworkMember member = members.get(step.nodeId());
            String name = member == null ? step.routeName() : displayName.apply(member);
            if (name.isBlank()) name = "Server";
            String result = failed ? title(step.action().name()) + " Failed" : switch (step.action()) {
                case START -> "Started";
                case STOP -> "Stopped";
                case DRAIN -> "Drained";
                case CAPACITY_GATE -> "Capacity Check Passed";
                case MAINTENANCE -> "Maintenance Enabled";
                case HEALTH_GATE -> "Health Check Passed";
                case RESUME -> "Accepting Players";
            };
            String transition = failed ? "" : switch (step.action()) {
                case START -> "RUNNING";
                case STOP -> "STOPPED";
                case DRAIN -> "DRAINING";
                case RESUME -> "ONLINE";
                case MAINTENANCE -> "MAINTENANCE";
                default -> "";
            };
            add(saved, new Event(step.completedAt() > 0 ? step.completedAt() : job.updatedAt(), step.nodeId(), transition,
                    name + " • " + result, step.message(), "terminal.png", failed));
        }
        if (!failedStep && job.status() == NetworkLifecycleStatus.FAILED) {
            add(saved, new Event(job.updatedAt(), "", "", title(job.operation().name()) + " Failed", job.message(), "report.png", true));
        }
    }

    private void addJob(NetworkJob job) {
        String action = switch (job.type()) {
            case QUICK_CREATE -> "Create Network";
            case RECONCILE -> "Repair Network";
            case ATTACH -> "Add Server";
            case ROUTING -> "Update Join Rules";
            case REALMS -> "Update Shared Data";
            case ROTATE_SECRET -> "Refresh Connection Security";
            case DETACH -> "Remove Server";
            case DELETE -> "Dissolve Network";
            case ADOPT -> "Connect Existing Network";
            case LIFECYCLE -> "Update Network";
        };
        boolean failed = job.status() == NetworkJobStatus.FAILED || job.status() == NetworkJobStatus.BLOCKED;
        String result = job.status() == NetworkJobStatus.SUCCEEDED ? "Complete" : title(job.status().name());
        add(saved, new Event(job.updatedAt(), "", "", action + " • " + result, job.message(), failed ? "report.png" : "settings.png", failed));
    }

    private static void add(List<Event> events, Event event) {
        int position = 0;
        while (position < events.size() && events.get(position).time() > event.time()) position++;
        if (position == LIMIT) return;
        events.add(position, event);
        if (events.size() > LIMIT) events.removeLast();
    }

    private boolean publish(boolean stopped) {
        List<Event> next = new ArrayList<>(saved);
        for (Event event : live) {
            if (!event.transition().isEmpty() && saved.stream().anyMatch(event::sameChange)) continue;
            next.add(event);
        }
        next.sort(NEWEST);
        if (next.size() > LIMIT) next.subList(LIMIT, next.size()).clear();
        if (next.equals(visible) && stopped == showingOrder) return false;
        boolean resize = visible.size() != next.size() || stopped != showingOrder;
        showingOrder = stopped;
        visible = List.copyOf(next);
        for (int i = 0; i < visible.size(); i++) {
            Event event = visible.get(i);
            IconButton button = buttons.get(i);
            button.setLabelParts(List.of(new IconButton.LabelPart(TIME.format(Instant.ofEpochMilli(event.time())) + "   ", true),
                    new IconButton.LabelPart(event.label(), false)));
            String hint = event.label() + (event.detail().isBlank() ? "" : "\n" + event.detail());
            if (!event.equals(created)) hint += live.contains(event) ? "\nServer Actions" : "\nRecent Operations";
            button.setHint(hint);
            button.setIcon(Identifier.icon(event.icon()));
            button.setAccent(event.failed() ? ThemeManager.getAccent("danger") : ThemeManager.getDefaultAccent());
        }
        if (resize && !showingHistory) renderActivity();
        return resize;
    }

    private void open(Event event) {
        NetworkMember member = members.get(event.node());
        if (member != null && (event.equals(created) || live.contains(event))) serverMenu.accept(member);
        else openHistory();
    }

    private static boolean known(String state) {
        return state != null && !state.isBlank() && !state.equals("UNKNOWN");
    }

    private static String title(String value) {
        StringBuilder text = new StringBuilder();
        for (String part : value.toLowerCase(Locale.ROOT).split("_")) {
            if (part.isBlank()) continue;
            if (!text.isEmpty()) text.append(' ');
            text.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return text.toString();
    }

    private record Observation(String state, NetworkRuntimeNodeStatus status, int players) {
        boolean reporting() {
            return status != NetworkRuntimeNodeStatus.OFFLINE && status != NetworkRuntimeNodeStatus.REVOKED;
        }
    }

    private record Event(long time, String node, String transition, String label, String detail, String icon, boolean failed) {
        boolean sameChange(Event other) {
            return node.equals(other.node) && transition.equals(other.transition) && Math.abs(time - other.time) <= 10_000;
        }
    }
}
