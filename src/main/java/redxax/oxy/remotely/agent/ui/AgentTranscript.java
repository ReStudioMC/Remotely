package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.host.ApplicationHostRegistry;
import restudio.rescreen.text.rich.GameAssetSprites;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentUpdate;
import redxax.oxy.remotely.data.player.model.PlayerHead;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.FadeMask;
import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffPlugin;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReScrollEvent;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.DirectScroll;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.core.IControlledScroll;
import restudio.rescreen.ui.core.ScrollController;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.core.WidgetCleanup;
import restudio.rescreen.ui.core.WidgetComposite;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.rescreen.ScrollbarController;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedChevron;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.MarkdownWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.text.EditableTarget;
import restudio.rescreen.util.ClipboardUtils;
import restudio.rescreen.util.Identifier;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AgentTranscript extends AnimatedWidget implements WidgetComposite, WidgetCleanup, IControlledScroll {
    private static final Pattern TOKEN = Pattern.compile("@\\{([^{}|]+)\\|[^{}]+\\}");
    private final ScrollController scroll = new ScrollController();
    private final ScrollbarController scrollbar = new ScrollbarController(scroll);
    private final Map<String, Item> residents = new LinkedHashMap<>();
    private final List<Segment> segments = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();
    private final TreeSet<Row> pending = new TreeSet<>(Comparator.comparingInt((Row row) -> row.segment.start).thenComparingInt(row -> row.order));
    private final Set<String> released = new HashSet<>();
    private final Consumer<String> links;
    private final ReScreen screen;
    private final BooleanSupplier authorized;
    private Function<String, String> capabilities = id -> "";
    private AgentEmbeds embeds = AgentEmbeds.CARDS;
    private List<AgentUpdate> admitted = List.of();
    private Builder builder;
    private AgentThread owner;
    private List<Item> visible = List.of();
    private List<Widget> children = List.of();
    private String conversation = "";
    private boolean follow = true;
    private boolean inspecting;
    private boolean running = true;
    private boolean pendingSnap = true;
    private float pendingShift;
    private int laidWidth = -1;
    private int laidX;
    private int laidY;
    private int laidHeight = -1;
    private int contentHeight;
    private int statusTop;
    private String status = "";
    private final MarkdownWidget statusLabel;
    private float workingPhase;
    private int workingColor;
    private long activeTurn;
    private long startedAt;
    private long endedAt;
    private long elapsedSecond = -1;

    AgentTranscript(ReScreen screen, Consumer<String> links, BooleanSupplier authorized) {
        super(0, 0, 260, 300, "");
        this.links = links;
        this.screen = screen;
        this.authorized = authorized;
        statusLabel = markdownBody();
        statusLabel.setActive(false);
        statusLabel.setVisible(false);
        setAnimateElevation(false);
        setAnimateLayout(false);
        setEnableHoverColors(false);
        setCursorHoverReactive(false);
        transparent = true;
    }

    @Override public ScrollController scrollController() { return scroll; }
    @Override public Collection<? extends Widget> getChildWidgets() { return children; }
    boolean following() { return follow; }
    boolean empty() { return rows.isEmpty() && (builder == null || builder.done); }
    boolean matches(String id, List<AgentUpdate> value) { return conversation.equals(id) && admitted == value; }
    void capabilities(Function<String, String> value) { capabilities = value == null ? id -> "" : value; }
    void embeds(AgentEmbeds value) { embeds = value == null ? AgentEmbeds.CARDS : value; }
    void latest() { inspecting = false; follow = true; scroll.setTarget(scroll.maximum()); }
    void activity(String value, long turnId, long startedAt, long endedAt) {
        if (status.equals(value) && activeTurn == turnId && this.startedAt == startedAt && this.endedAt == endedAt) return;
        if (!status.equals(value)) workingPhase = 0;
        status = value;
        activeTurn = turnId;
        this.startedAt = startedAt;
        this.endedAt = endedAt;
        elapsedSecond = -1;
        refreshActivity();
    }
    private String activityLabel() {
        if (status.isEmpty() || startedAt <= 0) return status;
        long end = endedAt > 0 ? endedAt : System.currentTimeMillis();
        String label = "Working " + duration(Math.max(0, end - startedAt));
        return status.startsWith("Working") ? label : label + " · " + status;
    }
    private Activity latestActivityItem() { return segments.isEmpty() ? null : segments.getLast().activity; }
    private boolean latestActivity() {
        Activity activity = latestActivityItem();
        return activity != null && activity.latest;
    }
    private void refreshActivity() {
        statusLabel.setWidth(Math.max(1, getWidth() - 15));
        statusLabel.setText(activityLabel());
        statusLabel.setVisible(!status.isEmpty() && !latestActivity());
        Activity activity = latestActivityItem();
        if (activity != null && activity.latest) activity.refresh();
    }
    void running(boolean value) {
        if (running == value) return;
        running = value;
        Activity activity = latestActivityItem();
        if (activity != null && activity.latest) activity.refresh();
    }
    void setViewportHeight(int height) { setHeight(Math.max(1, height)); }

    void history(AgentThread owner, String id, List<AgentUpdate> history) {
        if (this.owner == owner && conversation.equals(id) && admitted == history) {
            buildRows();
            return;
        }
        boolean switched = this.owner != owner || !conversation.equals(id);
        boolean animateNew = !switched && !admitted.isEmpty();
        if (switched) {
            residents.values().forEach(Item::cleanup);
            residents.clear();
            released.clear();
            segments.clear();
            rows.clear();
            pending.clear();
            visible = List.of();
            children = List.of();
            inspecting = false;
            follow = true;
            pendingSnap = true;
            pendingShift = 0;
            scroll.snap(0);
        }
        int from = switched ? 0 : firstChange(admitted, history);
        int oldSize = admitted.size();
        this.owner = owner;
        conversation = id;
        admitted = history;
        if (!switched && from == oldSize && from == history.size()) {
            buildRows();
            return;
        }
        if (!switched && builder != null && !builder.staged && !builder.done && from >= builder.position) {
            builder.remaining = Math.max(0, builder.remaining + (history.size() - oldSize) * 24);
            buildRows();
            return;
        }
        int index = segments.size() - 1;
        while (index >= 0 && segments.get(index).start > from) index--;
        int drop = Math.max(0, index);
        int restart = index < 0 ? 0 : segments.get(index).start;
        int rowStart = index < 0 ? 0 : segments.get(index).rowStart;
        int oldEnd = rows.isEmpty() ? 0 : rows.getLast().top + rows.getLast().extent + gap(rows.getLast());
        int oldStart = rowStart < rows.size() ? rows.get(rowStart).top : oldEnd;
        int estimate = switched ? history.size() * 24 : oldEnd - oldStart + (builder == null || builder.done ? 0 : builder.estimate())
                + Math.max(0, history.size() - oldSize) * 24;
        boolean staged = !switched && !rows.isEmpty();
        if (!staged) {
            while (segments.size() > drop) released.addAll(segments.removeLast().retained);
            for (int i = rowStart; i < rows.size(); i++) pending.remove(rows.get(i));
            rows.subList(rowStart, rows.size()).clear();
            visible = List.of();
            children = List.of();
            Activity previous = latestActivityItem();
            if (previous != null && previous.latest) {
                previous.latest = false;
                previous.refresh();
            }
        }
        builder = new Builder(restart, animateNew, estimate, drop, rowStart, staged);
        statusLabel.setVisible(!status.isEmpty() && !latestActivity());
        buildRows();
    }

    private void buildRows() {
        if (builder == null || builder.done && pending.isEmpty() && released.isEmpty()) return;
        long started = System.nanoTime();
        boolean made = false;
        do {
            updateExtent();
            if (!builder.done) {
                builder.step();
            } else {
                Row row = nextPending();
                if (row == null) {
                    if (released.isEmpty()) break;
                    Iterator<String> keys = released.iterator();
                    String key = keys.next();
                    keys.remove();
                    Item item = residents.remove(key);
                    if (item != null) item.cleanup();
                } else if (row.group == null) {
                    if (row.segment.parser == null) row.segment.parser = new Parser(row.segment);
                    if (row.segment.parser.step()) made |= materializeVisible();
                } else {
                    materialize(row);
                    made = true;
                }
            }
        } while (System.nanoTime() - started < 4_000_000L);
        if (!made && builder.done) materializeVisible();
        updateExtent();
    }

    private Row nextPending() {
        if (pending.isEmpty()) return null;
        int viewport = Math.max(1, getHeight());
        float origin = follow ? Math.max(0, contentHeight - viewport) : scroll.offset() + pendingShift;
        int index = firstVisible(follow ? origin + viewport - 1 : origin);
        if (index >= rows.size()) return pending.last();
        Row anchor = rows.get(index);
        Row before = follow ? pending.floor(anchor) : pending.lower(anchor);
        Row after = follow ? pending.higher(anchor) : pending.ceiling(anchor);
        if (before == null) return after;
        if (after == null) return before;
        float leftDistance = Math.max(0, origin - before.top - before.extent);
        float rightDistance = Math.max(0, after.top - origin - viewport);
        if (leftDistance == rightDistance) return follow ? before : after;
        return leftDistance < rightDistance ? before : after;
    }

    private boolean materializeVisible() {
        int viewport = Math.max(1, getHeight());
        float origin = follow ? Math.max(0, contentHeight - viewport) : scroll.offset() + pendingShift;
        int first = firstVisible(origin);
        int last = Math.min(rows.size() - 1, firstVisible(origin + viewport - 1));
        for (int index = follow ? last : first; follow ? index >= first : index <= last; index += follow ? -1 : 1) {
            Row row = rows.get(index);
            if (row.group != null && pending.contains(row)
                    && row.top + row.extent > origin && row.top < origin + viewport) {
                materialize(row);
                return true;
            }
        }
        return false;
    }

    private void materialize(Row row) {
        Group group = row.group;
        Item item = residents.get(row.key);
        if (group.role.equals("Activity")) {
            Activity activity = item instanceof Activity existing ? existing : new Activity();
            activity.content(group, row.segment == segments.getLast());
            row.segment.activity = activity;
            item = activity;
        } else {
            Message message = item instanceof Message existing ? existing : new Message(group.role, row.animate);
            message.progress = false;
            message.content(group.text.toString(), group.blocks);
            item = message;
        }
        residents.put(row.key, item);
        row.item = item;
        row.estimateWidth = -1;
        row.estimate(Math.max(1, getWidth() - 10));
        pending.remove(row);
        statusLabel.setVisible(!status.isEmpty() && !latestActivity());
    }

    private static int firstChange(List<AgentUpdate> before, List<AgentUpdate> after) {
        int limit = Math.min(before.size(), after.size());
        int index = 0;
        while (index < limit && before.get(index) == after.get(index)) index++;
        return index;
    }

    private final class Builder {
        private final boolean animate;
        private final boolean staged;
        private final int segmentStart;
        private final int rowStart;
        private final List<Segment> built = new ArrayList<>();
        private int parsing;
        private Segment segment;
        private String turn = "opening";
        private String role = "";
        private String message = "";
        private boolean turnOpen;
        private boolean done;
        private int position;
        private int remaining;

        private Builder(int position, boolean animate, int estimate, int segmentStart, int rowStart, boolean staged) {
            this.position = position;
            this.animate = animate;
            this.staged = staged;
            this.segmentStart = segmentStart;
            this.rowStart = rowStart;
            remaining = Math.max(0, estimate);
        }

        private int estimate() { return staged ? 0 : remaining; }

        private void commit() {
            int anchorIndex = firstVisible(scroll.offset() + pendingShift);
            Row anchor = !follow && anchorIndex < rows.size() ? rows.get(anchorIndex) : null;
            Activity previous = latestActivityItem();
            for (int index = rowStart; index < rows.size(); index++) pending.remove(rows.get(index));
            rows.subList(rowStart, rows.size()).clear();
            for (int index = segmentStart; index < segments.size(); index++) released.addAll(segments.get(index).retained);
            segments.subList(segmentStart, segments.size()).clear();
            segments.addAll(built);
            int top = rows.isEmpty() ? 0 : rows.getLast().top + rows.getLast().extent + gap(rows.getLast());
            for (Segment next : built) {
                next.staged = false;
                next.rowStart = rows.size();
                for (Row row : next.stagedRows) {
                    row.item = residents.get(row.key);
                    row.extent = row.item != null && row.item.measuredWidth >= 0 ? row.item.getHeight() : row.estimate(Math.max(1, getWidth() - 10));
                    row.top = top;
                    top += row.extent + gap(row);
                    if (row.item instanceof Activity activity) next.activity = activity;
                    rows.add(row);
                    pending.add(row);
                    if (anchor != null && row.key.equals(anchor.key)) pendingShift += row.top - anchor.top;
                }
                released.removeAll(next.retained);
                next.stagedRows = List.of();
            }
            Activity latest = latestActivityItem();
            if (previous != null && previous != latest) {
                previous.latest = false;
                previous.refresh();
            }
            if (latest != null) {
                latest.latest = true;
                latest.refresh();
            }
            statusLabel.setVisible(!status.isEmpty() && !latestActivity());
            done = true;
        }

        private void step() {
            if (position >= admitted.size()) {
                if (!staged) done = true;
                else if (parsing < built.size()) {
                    Segment next = built.get(parsing);
                    if (next.parser == null) next.parser = new Parser(next);
                    if (next.parser.step()) parsing++;
                } else commit();
                return;
            }
            AgentUpdate update = admitted.get(position);
            String type = update.type();
            String stamped = update.turnId() == 0 ? "" : update.generation() + ":turn:" + update.turnId();
            boolean legacyStart = stamped.isEmpty() && type.equals("user_message_chunk") && (!turnOpen || !role.equals("You"));
            if ((!stamped.isEmpty() && !turn.equals(stamped)) || legacyStart) {
                turn = stamped.isEmpty() ? update.generation() + ":legacy:" + update.sequence() : stamped;
                role = "";
                turnOpen = true;
                segment = null;
            }
            if (segment == null) {
                segment = new Segment(position, rows.size(), turn, animate);
                segment.staged = staged;
                Row row = new Row(segment, "", null, 0, animate);
                row.top = rows.isEmpty() ? 0 : rows.getLast().top + rows.getLast().extent + gap(rows.getLast());
                segment.placeholder = row;
                if (staged) built.add(segment);
                else {
                    segments.add(segment);
                    rows.add(row);
                    pending.add(row);
                }
            }
            position++;
            segment.end = position;
            segment.hint += 24;
            segment.placeholder.extent = segment.hint;
            remaining = Math.max(0, remaining - 24);
            if (type.equals("prompt_result") || type.equals("prompt_error")) {
                role = "";
                turnOpen = false;
                if (!type.equals("prompt_error") || update.text().isEmpty()) return;
            }
            boolean tool = !update.toolCallId().isEmpty();
            boolean progress = type.equals("agent_thought_chunk");
            boolean assistant = type.equals("agent_message_chunk");
            String streamRole = progress ? "Progress" : assistant ? "Assistant" : "";
            if (!streamRole.isEmpty() && update.text().isBlank()
                    && (!role.equals(streamRole) || !message.equals(update.payload().messageId()))) return;
            if ((tool || progress || assistant && !message.equals(update.payload().messageId())) && role.equals("Assistant")) role = "";
            if (tool) {
                role = "";
                return;
            }
            String next = switch (type) {
                case "user_message_chunk" -> "You";
                case "agent_message_chunk" -> "Assistant";
                case "agent_thought_chunk" -> "Progress";
                case "prompt_error", "truncation" -> "Notice";
                default -> "";
            };
            boolean attached = next.equals("You") && !update.payload().content().isEmpty();
            if (next.isEmpty() || update.text().isEmpty() && !attached) return;
            if (!role.equals(next) || !message.equals(update.payload().messageId())) {
                role = next;
                message = update.payload().messageId();
            }
        }
    }

    private final class Parser {
        private final Segment segment;
        private final Map<String, StringBuilder> whitespace = new LinkedHashMap<>();
        private final List<Row> found = new ArrayList<>();
        private Iterator<Map.Entry<String, Group>> emitting;
        private Group current;
        private Group working;
        private String currentKey = "";
        private String currentMessage = "";
        private final String turn;
        private int ordinal;
        private int position;

        private Parser(Segment segment) {
            this.segment = segment;
            turn = segment.turn;
            position = segment.start;
        }

        private boolean step() {
            if (emitting != null) {
                if (emitting.hasNext()) {
                    Map.Entry<String, Group> entry = emitting.next();
                    Row row = new Row(segment, entry.getKey(), entry.getValue(), found.size(), segment.animate);
                    row.extent = row.estimate(Math.max(1, getWidth() - 10));
                    found.add(row);
                    return false;
                }
                publish(segment, found);
                segment.parser = null;
                return true;
            }
            if (position >= segment.end) {
                emitting = segment.groups.entrySet().iterator();
                return false;
            }
            AgentUpdate update = admitted.get(position++);
            String type = update.type();
            if (type.equals("prompt_result") || type.equals("prompt_error")) {
                if (working != null) {
                    working.settled = true;
                    working.elapsedMillis = update.elapsedMillis();
                    working.outcome = type.equals("prompt_error") ? switch (update.status()) {
                        case "startup_cancelled" -> "Cancelled";
                        case "startup_failed" -> "Could Not Start";
                        default -> "Interrupted";
                    } : switch (update.status()) {
                        case "end_turn" -> "Worked";
                        case "cancelled" -> "Stopped";
                        case "refusal" -> "Declined";
                        default -> "Paused";
                    };
                }
                current = null;
                if (!type.equals("prompt_error") || update.text().isEmpty()) return false;
            }
            boolean tool = !update.toolCallId().isEmpty();
            boolean progress = type.equals("agent_thought_chunk");
            boolean assistant = type.equals("agent_message_chunk");
            String streamRole = progress ? "Progress" : assistant ? "Assistant" : "";
            String streamKey = streamRole + ":" + update.payload().messageId();
            if (!streamRole.isEmpty() && update.text().isBlank()
                    && (current == null || !current.role.equals(streamRole) || !currentMessage.equals(update.payload().messageId()))) {
                whitespace.computeIfAbsent(streamKey, ignored -> new StringBuilder()).append(update.text());
                return false;
            }
            if (tool || progress || assistant || type.equals("user_message_chunk")) {
                if (working == null) {
                    String key = turn + ":activity";
                    working = new Group("Activity");
                    working.turnId = update.turnId();
                    segment.groups.put(key, working);
                    segment.retained.add(key);
                    released.remove(key);
                }
                if ((tool || progress || assistant && current != null && !currentMessage.equals(update.payload().messageId()))
                        && current != null && current.role.equals("Assistant")) {
                    segment.groups.remove(currentKey);
                    working.entries.put(currentKey, current);
                    current = null;
                }
            }
            if (tool) {
                String key = turn + ":tool:" + update.toolCallId();
                working.tools.compute(key, (ignored, previous) -> Tool.merge(previous, update));
                working.entries.computeIfAbsent(key, ignored -> new Group("Tool"));
                current = null;
                return false;
            }
            String role = switch (type) {
                case "user_message_chunk" -> "You";
                case "agent_message_chunk" -> "Assistant";
                case "agent_thought_chunk" -> "Progress";
                case "prompt_error", "truncation" -> "Notice";
                default -> "";
            };
            boolean attached = role.equals("You") && !update.payload().content().isEmpty();
            if (role.isEmpty() || update.text().isEmpty() && !attached) return false;
            if (current == null || !current.role.equals(role) || !currentMessage.equals(update.payload().messageId())) {
                currentKey = turn + ":" + role + ":" + ordinal++ + ":" + update.payload().messageId();
                current = new Group(role);
                StringBuilder prefix = whitespace.remove(streamKey);
                if (prefix != null) current.text.append(prefix);
                segment.retained.add(currentKey);
                released.remove(currentKey);
                currentMessage = update.payload().messageId();
                if (progress) working.entries.put(currentKey, current);
                else if (role.equals("You")) {
                    segment.groups.remove(turn + ":activity");
                    segment.groups.put(currentKey, current);
                    segment.groups.put(turn + ":activity", working);
                } else segment.groups.put(currentKey, current);
            }
            current.text.append(update.text());
            if (attached) current.blocks.addAll(update.payload().content());
            return false;
        }
    }

    private void publish(Segment segment, List<Row> found) {
        if (segment.staged) {
            segment.stagedRows = List.copyOf(found);
            return;
        }
        int start = segment.rowStart;
        Row placeholder = segment.placeholder;
        float oldOffset = scroll.offset() + pendingShift;
        float fraction = placeholder.extent == 0 ? 0 : Math.clamp((oldOffset - placeholder.top) / placeholder.extent, 0f, 1f);
        pending.remove(placeholder);
        rows.remove(start);
        rows.addAll(start, found);
        pending.addAll(found);
        int delta = found.size() - 1;
        int segmentIndex = segments.indexOf(segment);
        for (int i = segmentIndex + 1; i < segments.size(); i++) segments.get(i).rowStart += delta;
        int top = placeholder.top;
        for (int i = start; i < rows.size(); i++) {
            Row row = rows.get(i);
            row.top = top;
            top += row.extent + gap(row);
        }
        updateExtent();
        if (!follow) {
            int height = 0;
            for (Row row : found) height += row.extent + gap(row);
            int shift = oldOffset >= placeholder.top + placeholder.extent + gap(placeholder) ? height - placeholder.extent - gap(placeholder)
                    : oldOffset >= placeholder.top ? Math.round(fraction * height) - Math.round(oldOffset - placeholder.top) : 0;
            pendingShift += shift;
        }
    }

    String markdown() {
        StringBuilder result = new StringBuilder();
        rows.forEach(row -> { if (row.item != null) result.append(row.item.markdown()).append("\n\n"); });
        return AgentContent.copyText(result.toString());
    }

    private final class Segment {
        private final int start;
        private final String turn;
        private final boolean animate;
        private final Map<String, Group> groups = new LinkedHashMap<>();
        private final Set<String> retained = new LinkedHashSet<>();
        private Activity activity;
        private Parser parser;
        private boolean staged;
        private List<Row> stagedRows = List.of();
        private Row placeholder;
        private int rowStart;
        private int end;
        private int hint;
        private Segment(int start, int rowStart, String turn, boolean animate) {
            this.start = start;
            this.rowStart = rowStart;
            this.turn = turn;
            this.animate = animate;
        }
    }

    private final class Row {
        private final Segment segment;
        private final String key;
        private final Group group;
        private final int order;
        private final boolean animate;
        private Item item;
        private int top;
        private int extent;
        private int estimateWidth = -1;
        private int estimated;

        private Row(Segment segment, String key, Group group, int order, boolean animate) {
            this.segment = segment;
            this.key = key;
            this.group = group;
            this.order = order;
            this.animate = animate;
        }

        private int estimate(int width) {
            if (group == null) return segment.hint;
            if (estimateWidth == width) return estimated;
            estimateWidth = width;
            if (item != null) {
                estimated = item.estimate(width);
            } else if (group.role.equals("Activity")) {
                estimated = group.outcome.equals("Worked") ? 18 : 22 + group.entries.size() * 22;
            } else {
                int columns = Math.max(1, (group.role.equals("You") ? Math.min(560, width * 4 / 5) : width) / 6);
                estimated = Math.max(18, (1 + group.text.length() / columns) * 11 + (group.blocks.isEmpty() ? 0 : 22)
                        + (group.role.equals("You") ? 8 : 0));
            }
            return estimated;
        }
    }

    private static final class Group {
        private final String role;
        private final StringBuilder text = new StringBuilder();
        private final List<AgentUpdate.Block> blocks = new ArrayList<>();
        private final Map<String, Tool> tools = new LinkedHashMap<>();
        private final Map<String, Group> entries = new LinkedHashMap<>();
        private boolean settled;
        private long turnId;
        private long elapsedMillis;
        private String outcome = "";
        private Group(String role) { this.role = role; }
    }

    private record Tool(String title, String status, AgentUpdate.Payload payload, boolean truncated) {
        private static Tool merge(Tool previous, AgentUpdate update) {
            AgentUpdate.Payload next = update.payload();
            String title = next.title().isEmpty() ? update.text() : next.title();
            if (previous == null) return new Tool(title, update.status(), next, update.truncated());
            AgentUpdate.Payload old = previous.payload;
            AgentUpdate.Payload merged = new AgentUpdate.Payload(
                    next.title().isEmpty() ? old.title() : next.title(), next.kind().isEmpty() ? old.kind() : next.kind(),
                    next.toolName().isEmpty() ? old.toolName() : next.toolName(), next.messageId().isEmpty() ? old.messageId() : next.messageId(),
                    next.content().isEmpty() ? old.content() : next.content(), next.locations().isEmpty() ? old.locations() : next.locations(),
                    next.input() instanceof AgentUpdate.NullValue ? old.input() : next.input(),
                    next.output() instanceof AgentUpdate.NullValue ? old.output() : next.output(), next.structured(), next.size());
            return new Tool(title.isBlank() ? previous.title : title, update.status().isBlank() ? previous.status : update.status(), merged, previous.truncated || update.truncated());
        }
    }

    private int gap(Row row) { return row.group == null ? 0 : row.group.role.equals("Activity") ? 6 : 12; }
    private int gap(Item item) { return item instanceof Message message && message.role.equals("Assistant") ? 12 : 4; }

    private int firstVisible(float y) {
        int low = 0;
        int high = rows.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            Row row = rows.get(middle);
            if (row.top + row.extent + gap(row) <= y) low = middle + 1;
            else high = middle;
        }
        return low;
    }

    private void updateExtent() {
        int total = rows.isEmpty() ? 0 : rows.getLast().top + rows.getLast().extent + gap(rows.getLast());
        if (builder != null && !builder.done) total += builder.estimate();
        statusTop = total;
        contentHeight = total + (statusLabel.isVisible() ? statusLabel.getHeight() + 12 : 4) + 4;
    }

    private void layoutItems(boolean tickItems) {
        int width = Math.max(1, getWidth() - 10);
        int viewport = Math.max(1, getHeight());
        boolean resized = width != laidWidth;
        if (resized) {
            laidWidth = width;
            if (follow) pendingSnap = true;
        }
        Row anchor = null;
        int anchorTop = 0;
        float anchorOffset = scroll.offset() + pendingShift;
        float anchorTarget = scroll.target() + pendingShift;
        pendingShift = 0;
        if (!follow && !rows.isEmpty()) {
            int first = firstVisible(anchorOffset);
            if (first < rows.size()) {
                anchor = rows.get(first);
                anchorTop = anchor.top;
                if (resized && anchor.item instanceof Message message) message.remember(anchorOffset - anchor.top - 4);
            }
        }
        int estimatedTotal = 0;
        for (Row row : rows) {
            if (row.item == null || row.item.measuredWidth < 0) row.extent = row.estimate(width);
            row.top = estimatedTotal;
            estimatedTotal += row.extent + gap(row);
        }
        updateExtent();
        boolean changed = false;
        for (int pass = 0; pass < 3; pass++) {
            float origin = follow ? Math.max(0, contentHeight - viewport) : anchorOffset;
            float windowTop = origin - viewport;
            float windowBottom = origin + viewport * 2f;
            boolean measured = false;
            for (int index = firstVisible(Math.max(0, windowTop)); index < rows.size(); index++) {
                Row row = rows.get(index);
                if (row.top > windowBottom) break;
                Item item = row.item;
                if (item == null) continue;
                int before = row.extent;
                boolean fresh = item.measuredWidth != width || item.stale;
                item.setWidth(width);
                item.setPosition(getX() + 4, getY() + 4 + row.top - Math.round(follow ? scroll.offset() : anchorOffset));
                if (tickItems) item.advance();
                item.position();
                item.measuredWidth = width;
                item.stale = false;
                row.extent = item.getHeight();
                if (before != row.extent || fresh) measured = true;
            }
            int total = 0;
            for (Row row : rows) {
                if (row.item == null || row.item.measuredWidth < 0) row.extent = row.estimate(width);
                row.top = total;
                total += row.extent + gap(row);
            }
            statusLabel.setWidth(Math.max(1, getWidth() - 15));
            updateExtent();
            changed |= measured;
            if (!measured) break;
        }
        scroll.setExtent(contentHeight, viewport);
        if (follow) {
            if (pendingSnap) {
                scroll.snap(scroll.maximum());
                Row next = nextPending();
                float origin = Math.max(0, contentHeight - viewport);
                if (!changed && (builder == null || builder.done && (next == null || next.top >= origin + viewport
                        || next.top + next.extent <= origin))) pendingSnap = false;
            } else scroll.setTarget(scroll.maximum());
        } else if (anchor != null) {
            float shift = anchor.top - anchorTop;
            if (anchor.item instanceof Message message) shift += message.readingShift();
            scroll.setOffset(anchorOffset + shift);
            scroll.setTarget(anchorTarget + shift);
        }
        float offset = scroll.offset();
        List<Item> shown = new ArrayList<>();
        int base = getY() - Math.round(offset) + 4;
        for (int index = firstVisible(offset); index < rows.size(); index++) {
            Row row = rows.get(index);
            if (row.top > offset + viewport) break;
            Item item = row.item;
            if (item == null) continue;
            item.setPosition(getX() + 4, base + row.top);
            item.position();
            item.clip();
            shown.add(item);
        }
        statusLabel.setPosition(getX() + 7, base + statusTop + 5);
        if (!shown.equals(visible)) {
            visible = List.copyOf(shown);
            children = List.copyOf(shown);
        }
        laidX = getX();
        laidY = getY();
        laidHeight = getHeight();
    }

    @Override protected void prepareContent(int mouseX, int mouseY) {
        if (laidX != getX() || laidY != getY() || laidWidth != Math.max(1, getWidth() - 10) || laidHeight != getHeight()) layoutItems(false);
    }

    @Override protected void prepareChildren(IDrawContext context, int mouseX, int mouseY, float delta) {
        super.prepareChildren(context, mouseX, mouseY, delta);
        layoutItems(false);
        commitPaintChildren(children);
    }

    @Override public void tick() {
        super.tick();
        if (!status.isEmpty() && startedAt > 0) {
            long second = Math.max(0, (endedAt > 0 ? endedAt : System.currentTimeMillis()) - startedAt) / 1000;
            if (elapsedSecond != second) { elapsedSecond = second; refreshActivity(); }
        }
        int statusColor = ThemeManager.getColor(ThemeColor.textDark);
        if (!status.isEmpty() && startedAt > 0 && endedAt == 0) {
            workingPhase += Math.max(0, Config.deltaTime) * 4;
            if (workingPhase > Math.PI * 2) workingPhase -= (float) (Math.PI * 2);
            float progress = Config.animationsEnabled ? 0.35f + 0.65f * (float) ((Math.sin(workingPhase) + 1) / 2) : 1f;
            int normal = ThemeManager.getColor(ThemeColor.text);
            int red = Math.round((statusColor >>> 16 & 255) * (1 - progress) + (normal >>> 16 & 255) * progress);
            int green = Math.round((statusColor >>> 8 & 255) * (1 - progress) + (normal >>> 8 & 255) * progress);
            int blue = Math.round((statusColor & 255) * (1 - progress) + (normal & 255) * progress);
            statusColor = statusColor & 0xFF000000 | red << 16 | green << 8 | blue;
        }
        statusLabel.setTextColor(statusColor);
        workingColor = statusColor;
        statusLabel.advance();
        scroll.tick(Config.animationsEnabled, Config.globalScrollSpeed, Config.deltaTime);
        layoutItems(true);
    }

    @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
        if (!admitted.isEmpty() && !authorized.getAsBoolean()) return;
        int fade = Math.min(16, getHeight() / 2);
        FadeMask mask = new FadeMask(getX(), getY(), getWidth(), getHeight(), 0, 0, fade, fade,
                0f, 0f, scroll.startFade(4), scroll.endFade(4), ThemeManager.getColor(ThemeColor.innerBackground));
        context.renderFaded(mask, () -> {
            for (Item message : visible) message.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (statusLabel.isVisible()) statusLabel.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
        });
        scrollbar.render(context, mouseX, mouseY, contentHeight, scroll.offset(), getX() + getWidth() - 3, getY(), 2, getHeight());
    }

    @Override public void renderHintOverlay(IDrawContext context) {
        if (!admitted.isEmpty() && !authorized.getAsBoolean()) return;
        for (Item item : visible) item.renderHintOverlay(context);
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        if (!isMouseOver(event.x(), event.y()) || !admitted.isEmpty() && !authorized.getAsBoolean()) return false;
        for (Item item : visible) if (item instanceof Message message) {
            message.readingAnchor = null;
            message.readingBody = null;
        }
        if (event.verticalAmount() != 0) {
            inspecting = false;
            follow = false;
            pendingSnap = false;
        }
        if (event.isDirect()) scroll.snap(DirectScroll.apply(scroll.target(), event.verticalAmount(), scroll.maximum()).offset());
        else scroll.move(-(float) event.verticalAmount() * 22);
        if (event.verticalAmount() < 0 && scroll.maximum() - scroll.target() <= 2) follow = true;
        return true;
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (!isMouseOver(event.x(), event.y()) || !admitted.isEmpty() && !authorized.getAsBoolean()) return false;
        if (scrollbar.handleMousePressed((int) event.x(), (int) event.y(), contentHeight, scroll.offset(), getX() + getWidth() - 3, getY(), 2, getHeight())) {
            for (Item item : visible) if (item instanceof Message message) {
                message.readingAnchor = null;
                message.readingBody = null;
            }
            inspecting = false;
            follow = false;
            pendingSnap = false;
            scroll.setTarget(scrollbar.getPendingOffset());
            return true;
        }
        for (Item message : visible) if (message.isMouseOver(event.x(), event.y()) && Widget.dispatchMouseClicked(message, event)) return true;
        return false;
    }

    @Override public boolean mouseDragged(ReMouseEvent event) {
        for (Item item : visible) if (item.mouseDragged(event)) return true;
        if (!scrollbar.isDragging() || !admitted.isEmpty() && !authorized.getAsBoolean()) return false;
        scrollbar.handleMouseDragged((int) event.y(), contentHeight, getHeight());
        scroll.setTarget(scrollbar.getPendingOffset());
        return true;
    }

    @Override public boolean mouseReleased(ReMouseEvent event) {
        boolean handled = scrollbar.handleMouseReleased();
        if (handled && !inspecting && scroll.maximum() - scroll.target() <= 2) follow = true;
        for (Item item : visible) handled |= item.mouseReleased(event);
        return handled;
    }

    @Override public void cleanup() {
        residents.values().forEach(Item::cleanup);
        residents.clear();
        segments.clear();
        rows.clear();
        pending.clear();
        released.clear();
        builder = null;
        owner = null;
        visible = List.of();
        children = List.of();
        statusLabel.cleanup();
    }

    private abstract class Item extends AnimatedWidget implements WidgetComposite, WidgetCleanup {
        private int measuredWidth = -1;
        private boolean stale;

        Item() {
            super(0, 0, 250, 18, "");
            setAnimateLayout(false);
            setAnimateElevation(false);
            setEnableHoverColors(false);
            setCursorHoverReactive(false);
            transparent = true;
            entranceAnimationEnabled = false;
        }

        abstract void position();
        abstract String markdown();
        abstract int estimate(int width);

        @Override public void renderHintOverlay(IDrawContext context) {
            for (Widget child : getChildWidgets()) {
                if (child instanceof AnimatedWidget animated && animated.isVisible()) animated.renderHintOverlay(context);
            }
        }

        void invalidate() {
            stale = true;
            invalidatePaint();
        }

        boolean shown() {
            return getY() + getHeight() > AgentTranscript.this.getY() && getY() < AgentTranscript.this.getY() + AgentTranscript.this.getHeight();
        }

        void clip() {
            int left = AgentTranscript.this.getX();
            int top = AgentTranscript.this.getY();
            int right = left + AgentTranscript.this.getWidth();
            int bottom = top + AgentTranscript.this.getHeight();
            if (AgentTranscript.this.hasScissorRegion) {
                left = Math.max(left, AgentTranscript.this.scissorX1);
                top = Math.max(top, AgentTranscript.this.scissorY1);
                right = Math.min(right, AgentTranscript.this.scissorX2);
                bottom = Math.min(bottom, AgentTranscript.this.scissorY2);
            }
            clip(left, top, right, bottom);
        }

        void clip(int left, int top, int right, int bottom) {
            setScissorRegion(left, top, right, bottom);
            for (Widget child : getChildWidgets()) if (child instanceof AnimatedWidget animated) {
                animated.setScissorRegion(left, top, right, bottom);
                if (animated instanceof Disclosure disclosure) disclosure.clip(left, top, right, bottom);
            }
        }
    }

    private final class Message extends Item {
        private static final int PAD_X = 6;
        private static final int PAD_Y = 4;
        private final String role;
        private final MarkdownWidget body;
        private final AnimatedButton surface;
        private List<IconButton> chips = List.of();
        private List<Widget> widgets;
        private final List<MarkdownWidget> pool = new ArrayList<>();
        private final Map<String, AgentEmbeds.Slot> slots = new LinkedHashMap<>();
        private List<AnimatedWidget> sequence = List.of();
        private String text = "";
        private String display = "";
        private List<AgentUpdate.Block> attachments = List.of();
        private boolean loaded = true;
        private int estimateWidth = -1;
        private int estimated;
        private int bubbleX;
        private int bubbleWidth;
        private boolean progress;
        private MarkdownWidget readingBody;
        private MarkdownWidget.TextAnchor readingAnchor;
        private float readingY;

        Message(String role, boolean animate) {
            this.role = role;
            body = markdownBody();
            surface = new AnimatedButton.Builder().label("").flat(false).roundedCorners(false).size(1, 1)
                    .entranceAnimation(false).animateLayout(false).animateElevation(false).build();
            surface.setActive(true);
            surface.setEnableHoverColors(false);
            surface.setCursorHoverReactive(false);
            surface.setClickableSurface(false);
            surface.setVisible(role.equals("You"));
            widgets = List.of(surface, body);
            entranceAnimationEnabled = animate;
            entranceAnimationStrength = 0.15f;
            entranceAnimationSpeed = 3.5f;
            entranceAnimationDelayCalculated = true;
            entranceAnimationStarted = true;
        }

        void text(String value) { content(value, List.of()); }

        void content(String value, List<AgentUpdate.Block> blocks) {
            List<AgentUpdate.Block> next = List.copyOf(blocks);
            if (text.equals(value) && attachments.equals(next)) return;
            text = value;
            readingAnchor = null;
            readingBody = null;
            if (!attachments.equals(next)) {
                attachments = next;
                rebuildChips();
            }
            String visibleText = value;
            for (AgentUpdate.Block block : attachments) if (block.type().equals("mention")) visibleText = visibleText.replace(block.text() + " ", "").replace(block.text(), "");
            String readable = TOKEN.matcher(visibleText).replaceAll("@$1");
            display = role.equals("You") ? readable.strip() : readable;
            loaded = false;
            estimateWidth = -1;
            invalidate();
        }

        private void remember(float y) {
            if (readingAnchor != null) return;
            for (AnimatedWidget part : sequence) {
                if (!(part instanceof MarkdownWidget markdown)) continue;
                float local = y - (markdown.getY() - getY());
                if (local < 0 || local >= markdown.getHeight()) continue;
                MarkdownWidget.TextAnchor anchor = markdown.captureTextAnchor(local);
                if (anchor != null) {
                    readingBody = markdown;
                    readingAnchor = anchor;
                    readingY = y;
                }
                return;
            }
        }

        private float readingShift() {
            if (readingAnchor == null) return 0;
            Float y = readingBody.textAnchorY(readingAnchor, AgentTranscript.this.getHeight());
            if (y == null) {
                if (!readingBody.isContentBuilding()) {
                    readingAnchor = null;
                    readingBody = null;
                }
                return 0;
            }
            float next = readingBody.getY() - getY() + y;
            float shift = next - readingY;
            readingY = next;
            if (!readingBody.isContentBuilding()) {
                readingAnchor = null;
                readingBody = null;
            }
            return shift;
        }

        private void load() {
            if (loaded) return;
            loaded = true;
            if (role.equals("You") || display.indexOf(':') < 0) {
                String formatted = AgentContent.formatMarkdown(display);
                body.setTextIncrementally(role.equals("Notice") ? "**Notice**\n\n" + formatted : formatted, Runnable::run, this::invalidate);
                body.setVisible(!display.isBlank());
                arrange(List.of(body), Map.of());
                return;
            }
            List<AnimatedWidget> next = new ArrayList<>();
            Map<String, AgentEmbeds.Slot> kept = new LinkedHashMap<>();
            Map<String, Integer> seen = new LinkedHashMap<>();
            int bodies = 0;
            for (AgentEmbed.Part part : AgentEmbed.split(display)) {
                if (part instanceof AgentEmbed.Text value) {
                    MarkdownWidget target = bodies == 0 ? body : bodies - 1 < pool.size() ? pool.get(bodies - 1) : null;
                    if (target == null) {
                        target = markdownBody();
                        pool.add(target);
                    }
                    bodies++;
                    String formatted = AgentContent.formatMarkdown(value.markdown());
                    target.setTextIncrementally(next.isEmpty() && role.equals("Notice") ? "**Notice**\n\n" + formatted : formatted, Runnable::run, this::invalidate);
                    target.setVisible(true);
                    next.add(target);
                } else if (part instanceof AgentEmbed.Embed value) {
                    String key = value.embed().key();
                    int occurrence = seen.merge(key, 1, Integer::sum);
                    String slotKey = key + "#" + occurrence;
                    AgentEmbeds.Slot slot = slots.remove(slotKey);
                    if (slot == null) slot = embeds.create(screen, value.embed());
                    kept.put(slotKey, slot);
                    next.add(slot);
                }
            }
            if (bodies == 0) body.setVisible(false);
            arrange(next, kept);
        }

        private void arrange(List<AnimatedWidget> next, Map<String, AgentEmbeds.Slot> kept) {
            slots.values().forEach(slot -> WidgetCleanup.cleanup(slot));
            slots.clear();
            slots.putAll(kept);
            sequence = List.copyOf(next);
            List<Widget> nextWidgets = new ArrayList<>(List.of(surface));
            nextWidgets.addAll(chips);
            nextWidgets.addAll(sequence);
            if (!sequence.contains(body)) nextWidgets.add(body);
            widgets = List.copyOf(nextWidgets);
        }

        private void rebuildChips() {
            chips.forEach(chip -> WidgetCleanup.cleanup(chip));
            List<IconButton> next = new ArrayList<>();
            for (AgentUpdate.Block block : attachments) {
                if (block.type().equals("mention")) {
                    Matcher matcher = TOKEN.matcher(block.text());
                    String label = matcher.matches() ? matcher.group(1) : block.text();
                    next.add(chip(label, mentionIcon(block.mimeType()), label));
                } else if (block.type().equals("attachment")) {
                    next.add(chip(block.text(), block.mimeType().startsWith("image/") ? "image.png" : "file.png", block.text() + "\n" + block.mimeType()));
                }
            }
            chips = List.copyOf(next);
            List<Widget> nextWidgets = new ArrayList<>(List.of(surface));
            nextWidgets.addAll(chips);
            nextWidgets.addAll(sequence.isEmpty() ? List.of(body) : sequence);
            widgets = List.copyOf(nextWidgets);
        }

        @Override String markdown() { return "### " + role + "\n\n" + display; }

        @Override int estimate(int width) {
            if (estimateWidth == width) return estimated;
            int columns = Math.max(1, (role.equals("You") ? Math.min(560, width * 4 / 5) : width) / 6);
            int lines = 0;
            for (String line : display.split("\n", -1)) lines += 1 + line.length() / columns;
            estimateWidth = width;
            estimated = Math.max(18, lines * 11 + (chips.isEmpty() ? 0 : 22) + (role.equals("You") ? PAD_Y * 2 : 0) + slots.size() * 36);
            return estimated;
        }

        private void height(int value) {
            for (AnimatedWidget part : sequence) if (part instanceof MarkdownWidget markdown && markdown.isContentBuilding()) {
                setHeight(Math.max(getHeight(), value));
                return;
            }
            setHeight(value);
        }

        @Override void position() {
            load();
            boolean user = role.equals("You");
            if (!user && (sequence.size() > 1 || !slots.isEmpty())) {
                int width = Math.max(1, getWidth());
                int y = getY();
                for (int index = 0; index < sequence.size(); index++) {
                    AnimatedWidget part = sequence.get(index);
                    if (index > 0) {
                        AnimatedWidget previous = sequence.get(index - 1);
                        y += part instanceof AgentEmbeds.Slot && previous instanceof MarkdownWidget ? 0
                                : previous instanceof AgentEmbeds.Slot && part instanceof MarkdownWidget ? 10 : 4;
                    }
                    if (part instanceof AgentEmbeds.Slot slot) {
                        slot.place(getX(), y, width);
                        y += slot.getHeight();
                    } else if (part instanceof MarkdownWidget markdown) {
                        if (markdown.getWidth() != width) {
                            markdown.setWidth(width);
                            markdown.tick();
                        }
                        markdown.setPosition(getX(), y);
                        y += markdown.getHeight();
                    }
                }
                height(Math.max(12, y - getY()));
                return;
            }
            int limit = Math.max(1, user ? Math.min(560, getWidth() * 4 / 5) : getWidth());
            int padding = user ? Math.min(PAD_X, Math.max(0, (limit - 1) / 2)) : 0;
            int inner = Math.max(1, limit - padding * 2);
            if (body.getWidth() != inner) {
                body.setWidth(inner);
                body.tick();
            }
            int line = 0;
            int lineWidth = 0;
            int widest = 0;
            for (IconButton chip : chips) {
                int chipWidth = Math.min(inner, chipWidth(chip));
                if (lineWidth > 0 && lineWidth + 4 + chipWidth > inner) { line++; lineWidth = 0; }
                lineWidth += (lineWidth > 0 ? 4 : 0) + chipWidth;
                widest = Math.max(widest, lineWidth);
            }
            int chipsHeight = chips.isEmpty() ? 0 : (line + 1) * 22 - 4;
            int textWidth = body.isVisible() ? Math.max(1, body.getContentWidth()) : 0;
            bubbleWidth = user ? Math.min(limit, Math.max(widest, textWidth) + padding * 2) : limit;
            bubbleX = user ? getX() + getWidth() - bubbleWidth : getX();
            int top = getY() + (user ? PAD_Y : 0);
            int x = bubbleX + padding;
            int y = top;
            for (IconButton chip : chips) {
                int chipWidth = Math.min(inner, chipWidth(chip));
                if (x > bubbleX + padding && x + chipWidth > bubbleX + padding + inner) { x = bubbleX + padding; y += 22; }
                chip.setPosition(x, y);
                chip.setWidth(chipWidth);
                x += chipWidth + 4;
            }
            int textTop = top + (chips.isEmpty() ? 0 : chipsHeight + (body.isVisible() ? 4 : 0));
            body.setPosition(bubbleX + padding, textTop);
            surface.setPosition(bubbleX, getY());
            int bottom = body.isVisible() ? body.getY() + body.getHeight() - (user ? 4 : 0) : textTop;
            height(Math.max(user ? 18 : 12, bottom - getY() + (user ? PAD_Y : 0)));
            surface.setSize(bubbleWidth, getHeight());
        }

        @Override public void tick() {
            super.tick();
            int color = ThemeManager.getColor(progress ? ThemeColor.textDark : ThemeColor.text);
            body.setTextColor(color);
            body.advance();
            for (AnimatedWidget part : sequence) {
                if (part == body) continue;
                if (part instanceof MarkdownWidget markdown) markdown.setTextColor(color);
                part.advance();
            }
            surface.advance();
            for (IconButton chip : chips) chip.advance();
        }

        @Override public Collection<? extends Widget> getChildWidgets() { return widgets; }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            if (surface.isVisible()) surface.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            for (IconButton chip : chips) chip.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (sequence.size() <= 1 && slots.isEmpty()) {
                if (body.isVisible()) body.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
                return;
            }
            for (AnimatedWidget part : sequence) if (part.isVisible()) part.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
        }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!isMouseOver(event.x(), event.y()) || !authorized.getAsBoolean()) return false;
            for (AnimatedWidget part : sequence) {
                if (event.button() == ReMouseButton.RIGHT) continue;
                if (part.isVisible() && part.isMouseOver(event.x(), event.y()) && Widget.dispatchMouseClicked(part, event)) return true;
            }
            if (event.button() == ReMouseButton.RIGHT) {
                String stamp = text;
                String copied = AgentContent.copyText(display);
                String owner = conversation;
                List<String> blocks = codeBlocks(AgentContent.formatMarkdown(display));
                ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(screen).addItem("Copy", () -> {
                    if (current(owner, stamp)) ClipboardUtils.setClipboard(copied);
                }, "Copy Message");
                if (blocks.size() == 1) {
                    menu.addItem("Copy Code", () -> {
                        if (current(owner, stamp)) ClipboardUtils.setClipboard(blocks.getFirst());
                    }, "Copy Code");
                } else if (!blocks.isEmpty()) {
                    menu.addSubmenu("Copy Code", "copy.png", code -> {
                        for (int index = 0; index < blocks.size(); index++) {
                            String block = blocks.get(index);
                            code.addItem("Code Block " + (index + 1), () -> {
                                if (current(owner, stamp)) ClipboardUtils.setClipboard(block);
                            }, "Copy Code");
                        }
                    }, "Choose A Code Block To Copy");
                }
                screen.showContextMenu(event.x(), event.y(), menu);
                return true;
            }
            return false;
        }

        @Override public boolean mouseReleased(ReMouseEvent event) {
            boolean handled = false;
            for (AgentEmbeds.Slot slot : slots.values()) handled |= slot.mouseReleased(event);
            return handled;
        }

        @Override public boolean mouseDragged(ReMouseEvent event) {
            if (!authorized.getAsBoolean()) return false;
            for (AgentEmbeds.Slot slot : slots.values()) if (slot.mouseDragged(event)) return true;
            return false;
        }

        private boolean current(String owner, String stamp) {
            return authorized.getAsBoolean() && conversation.equals(owner) && residents.containsValue(this) && text.equals(stamp);
        }

        @Override public void cleanup() {
            body.cleanup();
            pool.forEach(MarkdownWidget::cleanup);
            slots.values().forEach(slot -> WidgetCleanup.cleanup(slot));
            slots.clear();
            chips.forEach(chip -> WidgetCleanup.cleanup(chip));
        }
    }

    private final class Activity extends Item {
        private boolean expanded = true;
        private final Disclosure toggle = new Disclosure(() -> {
            if (authorized.getAsBoolean()) {
                inspecting = true;
                follow = false;
                pendingSnap = false;
                expanded = !expanded;
                invalidate();
            }
        });
        private final Map<String, ToolRow> tools = new LinkedHashMap<>();
        private List<Item> rows = List.of();
        private final List<Widget> collapsed = List.of(toggle);
        private List<Widget> widgets = collapsed;
        private float revealed;
        private int detailHeight;
        private String summary = "";
        private String details = "";
        private Map<String, Tool> values = Map.of();
        private boolean recordedSettled;
        private boolean latest;
        private String outcome = "";
        private long turnId;
        private long elapsedMillis;

        void content(Group group, boolean latest) {
            if (group.outcome.equals("Worked") && !outcome.equals("Worked")) expanded = false;
            values = group.tools;
            long failed = values.values().stream().filter(tool -> tool.status.equals("failed")).count();
            details = (values.isEmpty() ? "" : " · " + values.size() + (values.size() == 1 ? " Action" : " Actions"))
                    + (failed > 0 ? " · " + failed + " Failed" : "");
            recordedSettled = group.settled;
            turnId = group.turnId;
            elapsedMillis = group.elapsedMillis;
            outcome = group.outcome;
            this.latest = latest;
            tools.keySet().removeIf(key -> {
                if (values.containsKey(key)) return false;
                tools.get(key).cleanup();
                return true;
            });
            List<Item> next = new ArrayList<>();
            group.entries.forEach((key, entry) -> {
                if (entry.role.equals("Tool")) {
                    ToolRow row = tools.computeIfAbsent(key, ignored -> new ToolRow());
                    next.add(row);
                } else {
                    Item retained = residents.get(key);
                    Message message = retained instanceof Message existing ? existing : new Message(entry.role, false);
                    if (expanded && retained != null && retained.measuredWidth >= 0 && !message.progress) {
                        revealed += message.getHeight() + gap(message);
                        detailHeight += message.getHeight() + gap(message);
                        setHeight(18 + Math.round(revealed));
                    }
                    message.progress = true;
                    message.entranceAnimationEnabled = false;
                    message.text(entry.text.toString());
                    residents.put(key, message);
                    next.add(message);
                }
            });
            if (!rows.equals(next)) {
                rows = List.copyOf(next);
                List<Widget> nextWidgets = new ArrayList<>();
                nextWidgets.add(toggle);
                nextWidgets.addAll(rows);
                widgets = List.copyOf(nextWidgets);
            }
            refresh();
        }

        void refresh() {
            boolean settled = recordedSettled || !latest || !running;
            tools.forEach((key, row) -> row.value(values.get(key), settled));
            long elapsed = elapsedMillis;
            if (latest && turnId == activeTurn && startedAt > 0 && endedAt > 0) elapsed = Math.max(1, endedAt - startedAt);
            String label = settled ? (elapsed > 0 ? "Worked For " + duration(elapsed) : outcome.isEmpty() ? "Interrupted" : outcome) : activityLabel();
            if (label.isEmpty()) label = "Working";
            if (settled && elapsed > 0 && !outcome.isEmpty() && !outcome.equals("Worked")) label += " · " + outcome;
            summary = label + details;
        }

        @Override String markdown() {
            StringBuilder result = new StringBuilder("### Working\n\n");
            rows.forEach(row -> result.append(row.markdown()).append("\n\n"));
            return result.toString();
        }

        @Override int estimate(int width) { return expanded ? 22 + rows.size() * 22 : 18; }

        @Override void position() {
            toggle.label(summary, null, expanded);
            toggle.setPosition(getX(), getY());
            toggle.setWidth(getWidth());
            toggle.position();
            int top = getY() + 22;
            for (Item row : rows) {
                row.setPosition(getX() + 10, top);
                if ((expanded || revealed > 0) && row.shown()) {
                    row.setWidth(Math.max(1, getWidth() - 10));
                    row.position();
                }
                top += row.getHeight() + gap(row);
            }
            detailHeight = Math.max(0, top - getY() - 18);
            setHeight(18 + Math.round(revealed));
        }

        @Override public void tick() {
            super.tick();
            toggle.advance();
            if (expanded || revealed > 0) for (Item row : rows) if (row.shown()) row.advance();
            float target = expanded ? detailHeight : 0;
            revealed += (target - revealed) * (Config.animationsEnabled ? Math.min(1, Config.globalExpandSpeed * Config.deltaTime) : 1);
            if (Math.abs(target - revealed) < 0.5f) revealed = target;
        }

        @Override public boolean needsSettlement() {
            return super.needsSettlement() || Math.abs((expanded ? detailHeight : 0) - revealed) > 0;
        }

        @Override void clip(int left, int top, int right, int bottom) {
            super.clip(left, top, right, bottom);
            int visibleBottom = revealed < detailHeight ? Math.min(bottom, getY() + getHeight()) : bottom;
            for (Item row : rows) row.clip(left, Math.max(top, getY() + 20), right, visibleBottom);
        }

        @Override public Collection<? extends Widget> getChildWidgets() { return expanded ? widgets : collapsed; }
        @Override public Collection<? extends Widget> getPaintChildren() { return expanded || revealed > 0 ? widgets : collapsed; }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            toggle.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (revealed <= 0) return;
            boolean clipping = revealed < detailHeight;
            if (clipping) {
                context.pushScissorState();
                context.enableScissor(getX(), getY() + 20, getX() + getWidth(), getY() + getHeight());
            }
            for (Item row : rows) if (row.shown()) row.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (clipping) context.popScissorState();
        }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!isMouseOver(event.x(), event.y()) || !authorized.getAsBoolean()) return false;
            if (Widget.dispatchMouseClicked(toggle, event)) return true;
            if (!expanded) return false;
            for (Item row : rows) if (row.isMouseOver(event.x(), event.y()) && Widget.dispatchMouseClicked(row, event)) return true;
            return false;
        }

        @Override public boolean mouseDragged(ReMouseEvent event) {
            for (Item row : rows) if (row.mouseDragged(event)) return true;
            return false;
        }

        @Override public boolean mouseReleased(ReMouseEvent event) {
            boolean handled = false;
            for (Item row : rows) handled |= row.mouseReleased(event);
            return handled;
        }
        @Override public void cleanup() { tools.values().forEach(ToolRow::cleanup); tools.clear(); }
    }

    private final class ToolRow extends Item {
        private boolean expanded;
        private final Disclosure toggle = new Disclosure(() -> {
            if (authorized.getAsBoolean()) {
                inspecting = true;
                follow = false;
                pendingSnap = false;
                expanded = !expanded;
                invalidate();
            }
        });
        private Tool value;
        private Tool rendered;
        private AgentToolFace face;
        private Identifier faceIcon;
        private PlayerHead head;
        private Function<String, String> faceSource;
        private AgentContent.Display display;
        private AgentContent.Display bodyDisplay;
        private String bodyText;
        private boolean bodyWrap;
        private String changes = "";
        private final Map<Integer, DiffPlugin.LineType> diffLines = new LinkedHashMap<>();
        private final CodeEditorWidget body = toolBody(() -> current(conversation, value));
        private final List<Widget> collapsed = List.of(toggle);
        private final List<Widget> widgets = List.of(toggle, body);
        private boolean settled;
        private float revealed;
        private int detailHeight;

        private ToolRow() { body.registerPlugin(new DiffPlugin(diffLines)); }

        void value(Tool next, boolean settled) {
            this.settled = settled;
            if (next.equals(value) && faceSource == capabilities) return;
            face = null;
            value = next;
            if (display == null || !display.matches(next.payload, next.truncated)) {
                display = null;
            }
            rendered = value;
        }

        private void prepareDisplay() {
            if (display != null) return;
            display = AgentContent.prepare(value.payload, value.truncated);
            diffLines.clear();
            changes = "";
            if (display.diff() != null) {
                diffLines.putAll(display.diff().lines());
                long added = diffLines.values().stream().filter(type -> type == DiffPlugin.LineType.ADD).count();
                long removed = diffLines.values().stream().filter(type -> type == DiffPlugin.LineType.REMOVE).count();
                changes = " · +" + added + " -" + removed;
            }
        }

        private void prepareFace() {
            if (face != null && faceSource == capabilities) return;
            face = AgentToolFace.of(value.payload, value.title, capabilities);
            faceSource = capabilities;
            faceIcon = Identifier.icon(face.icon());
            toggle.hint(face.hint());
            if (!face.player().isBlank()) {
                if (head == null) head = new PlayerHead();
                head.update(face.player(), null);
            }
        }

        @Override String markdown() {
            prepareFace();
            prepareDisplay();
            String fence = "```";
            while (display.text().contains(fence)) fence += "`";
            return "**" + face.name() + "** " + value.status + "\n\n" + fence + "\n" + display.text() + "\n" + fence;
        }

        @Override int estimate(int width) { return 18; }

        @Override void position() {
            prepareFace();
            prepareDisplay();
            String state = value.status.isBlank() || value.status.equals("completed") ? ""
                    : " · " + (settled && (value.status.equals("pending") || value.status.equals("in_progress")) ? "No Final Status" : statusLabel(value.status));
            toggle.label(face.name() + changes + state, head != null && !face.player().isBlank() ? head.image() : faceIcon, expanded);
            toggle.setPosition(getX(), getY());
            toggle.setWidth(getWidth());
            toggle.position();
            if (display.text().isBlank()) {
                detailHeight = 0;
                revealed = 0;
            } else if (expanded || revealed > 0) {
                if (bodyDisplay != display) {
                    boolean wrap = display.diff() == null;
                    if (bodyText == null || bodyWrap != wrap) body.setWordWrap(wrap);
                    if (!display.text().equals(bodyText)) body.setText(display.text());
                    bodyText = display.text();
                    bodyWrap = wrap;
                    bodyDisplay = display;
                }
                int top = getY() + 24;
                int width = Math.max(1, getWidth() - 16);
                body.setPosition(getX() + 8, top);
                if (body.getWidth() != width) body.setWidth(width);
                body.setHeight(Math.max(26, body.getTotalContentHeight() + 14));
                detailHeight = body.getHeight() + 10;
            }
            setHeight(18 + Math.round(revealed));
        }

        @Override public void tick() {
            super.tick();
            toggle.advance();
            if (expanded || revealed > 0) {
                body.advance();
            }
            float target = expanded ? detailHeight : 0;
            revealed += (target - revealed) * (Config.animationsEnabled ? Math.min(1, Config.globalExpandSpeed * Config.deltaTime) : 1);
            if (Math.abs(target - revealed) < 0.5f) revealed = target;
        }

        @Override public boolean needsSettlement() {
            return super.needsSettlement() || Math.abs((expanded ? detailHeight : 0) - revealed) > 0;
        }

        @Override void clip(int left, int top, int right, int bottom) {
            super.clip(left, top, right, bottom);
            int bodyTop = Math.max(top, getY() + 20);
            int bodyBottom = revealed < detailHeight ? Math.min(bottom, getY() + getHeight()) : bottom;
            body.setScissorRegion(left, bodyTop, right, bodyBottom);
        }
        @Override public Collection<? extends Widget> getChildWidgets() { return expanded && detailHeight > 0 ? widgets : collapsed; }
        @Override public Collection<? extends Widget> getPaintChildren() { return (expanded || revealed > 0) && detailHeight > 0 ? widgets : collapsed; }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            toggle.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (revealed <= 0) return;
            boolean clipping = revealed < detailHeight;
            if (clipping) {
                context.pushScissorState();
                context.enableScissor(getX(), getY() + 20, getX() + getWidth(), getY() + getHeight());
            }
            body.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (clipping) context.popScissorState();
        }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!isMouseOver(event.x(), event.y()) || !authorized.getAsBoolean()) return false;
            if (Widget.dispatchMouseClicked(toggle, event)) return true;
            if (event.button() == ReMouseButton.RIGHT) {
                Tool stamp = value;
                String owner = conversation;
                String output = display.text();
                boolean selection = expanded && body.isMouseOver(event.x(), event.y());
                ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(screen)
                        .addItem("Copy", () -> {
                            if (!available(owner, stamp)) return;
                            if (selection && expanded) copySelection();
                            else ClipboardUtils.setClipboard(output);
                        }, "Copy Selection Or Output")
                        .addItem("Copy Code", () -> { if (available(owner, stamp)) ClipboardUtils.setClipboard(output); }, "Copy Output");
                screen.showContextMenu(event.x(), event.y(), menu);
                return true;
            }
            if (!expanded || detailHeight == 0 || event.y() < getY() + 20 || !body.isMouseOver(event.x(), event.y())) return false;
            boolean handled = Widget.dispatchMouseClicked(body, event);
            if (handled && event.button() == ReMouseButton.LEFT) screen.setFocusedWidget(body);
            return handled;
        }

        private void copySelection() {
            EditableTarget.State selection = body.editableState();
            ClipboardUtils.setClipboard(selection.selectionStart() == selection.selectionEnd() ? selection.value()
                    : selection.value().substring(selection.selectionStart(), selection.selectionEnd()));
        }

        private boolean current(String owner, Tool stamp) {
            return expanded && available(owner, stamp);
        }

        private boolean available(String owner, Tool stamp) {
            return authorized.getAsBoolean() && conversation.equals(owner) && value == stamp && rendered == stamp
                    && AgentTranscript.this.visible.stream().anyMatch(item -> item instanceof Activity activity && activity.expanded && activity.tools.containsValue(this));
        }

        @Override public boolean mouseDragged(ReMouseEvent event) {
            if (!current(conversation, value)) return false;
            return body.mouseDragged(event);
        }

        @Override public boolean mouseReleased(ReMouseEvent event) { return body.mouseReleased(event); }
        @Override public void cleanup() {
            body.setFocused(false);
            if (head != null) head.close();
            head = null;
        }
    }

    private final class Disclosure extends AnimatedWidget implements WidgetComposite {
        private final AnimatedChevron chevron = new AnimatedChevron(0, 0, 12, 18);
        private final IconButton label;
        private final Runnable callback;
        private final List<Widget> widgets;
        private Identifier icon;

        private Disclosure(Runnable callback) {
            super(0, 0, 180, 18, "");
            this.callback = callback;
            label = action(callback);
            widgets = List.of(chevron, label);
            setAnimateLayout(false);
            setAnimateElevation(false);
            setEnableHoverColors(false);
            entranceAnimationEnabled = false;
            transparent = true;
        }

        private void label(String text, Identifier icon, boolean expanded) {
            if (!label.getMessage().equals(text)) label.setMessage(text);
            if (!Objects.equals(this.icon, icon)) {
                this.icon = icon;
                label.setIcon(icon);
            }
            chevron.expanded(expanded);
        }

        private void hint(String value) { label.setHint(value); }

        private void clip(int left, int top, int right, int bottom) {
            chevron.setScissorRegion(left, top, right, bottom);
            label.setScissorRegion(left, top, right, bottom);
        }

        private void position() {
            chevron.setPosition(getX(), getY());
            label.setPosition(getX() + 12, getY());
            label.setWidth(Math.max(1, getWidth() - 12));
            if (hasScissorRegion) {
                chevron.setScissorRegion(scissorX1, scissorY1, scissorX2, scissorY2);
                label.setScissorRegion(scissorX1, scissorY1, scissorX2, scissorY2);
            }
        }

        @Override public Collection<? extends Widget> getChildWidgets() { return widgets; }
        @Override public void tick() {
            super.tick();
            position();
            chevron.advance();
            label.advance();
        }

        @Override public void renderHintOverlay(IDrawContext context) {
            label.renderHintOverlay(context);
        }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            chevron.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            label.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
        }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (event.button() != ReMouseButton.LEFT || !isMouseOver(event.x(), event.y()) || !authorized.getAsBoolean()) return false;
            callback.run();
            return event.finish(true);
        }
    }

    private static String duration(long millis) {
        long seconds = Math.max(0, millis) / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;
        return hours > 0 ? hours + "h " + minutes % 60 + "m" : minutes > 0 ? minutes + "m " + seconds % 60 + "s" : seconds + "s";
    }

    private static String statusLabel(String value) {
        return switch (value) {
            case "pending" -> "Queued";
            case "in_progress" -> "Working";
            case "completed" -> "Done";
            case "failed" -> "Failed";
            case "cancelled" -> "Stopped";
            default -> value.replace('_', ' ');
        };
    }

    private static String mentionIcon(String kind) {
        return switch (kind) {
            case "file" -> "file.png";
            case "folder" -> "folder.png";
            case "player" -> "steve.png";
            case "resync" -> "ReSync.png";
            case "server", "instance" -> "server.png";
            default -> "link.png";
        };
    }

    private static int chipWidth(IconButton chip) { return TextRenderer.cachedWidth(chip.getMessage()) + 22; }

    private static IconButton chip(String label, String icon, String hint) {
        IconButton chip = new IconButton.Builder().label(label).imagePath(icon).iconSize(16).size(TextRenderer.cachedWidth(label) + 22, 18)
                .animateLayout(false).animateElevation(false).roundedCorners(false).entranceAnimation(false).build();
        chip.setHint(hint);
        chip.setClickableSurface(false);
        chip.setCursorHoverReactive(false);
        chip.setCollaborationEnabled(false);
        return chip;
    }

    private static CodeEditorWidget toolBody(BooleanSupplier current) {
        CodeEditorWidget body = new CodeEditorWidget(0, 0, 230, 120) {
            @Override public boolean keyPressed(ReKeyEvent event) { return current.getAsBoolean() && super.keyPressed(event); }
            @Override public boolean mouseScrolled(ReScrollEvent event) { return false; }
        };
        body.setReadOnly(true);
        body.setMonospace(true);
        body.setWordWrap(true);
        body.setAutoScrollEnabled(false);
        body.setShowLineNumbers(false);
        body.setShowSearchNavigation(false);
        body.setShowCursorLineHighlight(false);
        body.setShowSearchMatchHighlight(false);
        body.setEnableHoverColors(false);
        body.setCursorHoverReactive(false);
        body.entranceAnimationEnabled = false;
        body.setAnimateLayout(false);
        return body;
    }

    private MarkdownWidget markdownBody() {
        MarkdownWidget body = new MarkdownWidget("", 0, 0, 230, 0);
        body.setMediaEnabled(false);
        body.setRichSprites(() -> GameAssetSprites.of(ApplicationHostRegistry.gameAssets()));
        body.setFlatInlineCode(true);
        body.setLinkHandler(url -> { if (authorized.getAsBoolean()) links.accept(url); });
        body.setHeadingSeparatorsVisible(false);
        body.entranceAnimationEnabled = false;
        body.setAnimateLayout(false);
        body.setEnableHoverColors(false);
        body.setCursorHoverReactive(false);
        return body;
    }

    private IconButton action(Runnable callback) {
        IconButton button = new IconButton(0, 0, 164, 18, "", (Identifier) null) {
            { centered = false; transparent = true; roundedCorners = false; iconSize = 16; }
            @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
                if (getMessage().startsWith("Working")) textColor = workingColor;
                super.drawContent(context, mouseX, mouseY);
            }
        };
        button.setOnClick(callback);
        button.setAnimateLayout(false);
        button.setAnimateElevation(false);
        button.setCollaborationEnabled(false);
        button.entranceAnimationEnabled = false;
        return button;
    }

    private static List<String> codeBlocks(String value) {
        List<String> result = new ArrayList<>();
        String fence = "";
        StringBuilder block = null;
        for (String line : value.split("\n", -1)) {
            String stripped = line.stripLeading();
            if (block == null && (stripped.startsWith("```") || stripped.startsWith("~~~"))) {
                char marker = stripped.charAt(0);
                int length = 0;
                while (length < stripped.length() && stripped.charAt(length) == marker) length++;
                fence = stripped.substring(0, length);
                block = new StringBuilder();
            } else if (block != null && stripped.startsWith(fence) && stripped.substring(fence.length()).isBlank()) {
                result.add(block.toString());
                block = null;
            } else if (block != null) {
                if (!block.isEmpty()) block.append('\n');
                block.append(line);
            }
        }
        if (block != null && !block.isEmpty()) result.add(block.toString());
        return List.copyOf(result);
    }
}
