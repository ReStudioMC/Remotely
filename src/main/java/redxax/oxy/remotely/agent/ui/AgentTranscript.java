package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.host.ApplicationHostRegistry;
import restudio.rescreen.text.rich.GameAssetSprites;
import restudio.rebase.agent.AgentThread;
import restudio.rebase.agent.AgentUpdate;
import redxax.oxy.remotely.data.player.model.PlayerHead;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.ui.motion.AnimatedValue;
import restudio.rescreen.ui.motion.MotionChannel;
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
import restudio.rescreen.util.Notification;

import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
    private final Consumer<String> images;
    private final AgentGallery gallery;
    private final ReScreen screen;
    private final BooleanSupplier authorized;
    private Function<String, String> capabilities = id -> "";
    private AgentEmbeds embeds = AgentEmbeds.CARDS;
    private final AgentHistoryWindow historyWindow = new AgentHistoryWindow();
    private List<AgentUpdate> admitted = List.of();
    private Builder builder;
    private AgentThread owner;
    private List<Item> visible = List.of();
    private List<Widget> children = List.of();
    private String conversation = "";
    private String workspace = "";
    private boolean follow = true;
    private boolean inspecting;
    private boolean running = true;
    private boolean pendingSnap = true;
    private float pendingShift;
    private int laidWidth = -1;
    private int laidX;
    private int laidY;
    private int laidHeight = -1;
    private float contentHeight;
    private float statusTop;
    private String status = "";
    private final MarkdownWidget statusLabel;
    private float workingPhase;
    private int workingColor;
    private long activeTurn;
    private long startedAt;
    private long endedAt;
    private long elapsedSecond = -1;

    AgentTranscript(ReScreen screen, AgentGallery gallery, Consumer<String> links, Consumer<String> images, BooleanSupplier authorized) {
        super(0, 0, 260, 300, "");
        this.gallery = gallery;
        this.images = images;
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
    boolean empty() { return rows.isEmpty() && (builder == null || builder.done) && !historyWindow.hasOlder(); }
    boolean matches(String id, List<AgentUpdate> value) { return conversation.equals(id) && historyWindow.matches(value); }
    void capabilities(Function<String, String> value) { capabilities = value == null ? id -> "" : value; }
    void embeds(AgentEmbeds value) { embeds = value == null ? AgentEmbeds.CARDS : value; }
    void latest() {
        inspecting = false;
        follow = true;
        if (!historyWindow.live()) {
            historyWindow.latest();
            pendingSnap = true;
        }
        scroll.setTarget(scroll.maximum());
    }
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
        statusLabel.setVisible(historyWindow.live() && !status.isEmpty() && !latestActivity());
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

    void history(AgentThread owner, String id, AgentThread.Transcript projection) {
        boolean switched = this.owner != owner || !conversation.equals(id);
        boolean readable = owner != null && projection != null && owner.transcriptCurrent(projection);
        if (switched || !readable) historyWindow.reset();
        if (!readable) workspace = "";
        else if (switched || !historyWindow.matches(projection.updates())) workspace = AgentLocalFile.workspace(owner);
        if (readable) {
            historyWindow.accept(projection.updates(), projection.hasEarlier(), switched || follow);
            try {
                historyWindow.poll();
                if (!switched && follow && admitted == historyWindow.updates() && builder != null && builder.done
                        && pending.isEmpty() && contentHeight < getHeight()) historyWindow.fill(owner);
            }
            catch (RuntimeException failure) { Notification.error("Could Not Load Conversation History", failure); }
        }
        List<AgentUpdate> history = historyWindow.updates();
        if (!switched && admitted == history) {
            buildRows();
            return;
        }
        boolean animateNew = !switched && !admitted.isEmpty() && follow;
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
        float oldEnd = rows.isEmpty() ? 0 : rows.getLast().top + rows.getLast().extent + gap(rows.getLast());
        float oldStart = rowStart < rows.size() ? rows.get(rowStart).top : oldEnd;
        int estimate = switched ? history.size() * 24 : Math.round(oldEnd - oldStart) + (builder == null || builder.done ? 0 : builder.estimate())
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
        statusLabel.setVisible(historyWindow.live() && !status.isEmpty() && !latestActivity());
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
            activity.content(group, historyWindow.live() && row.segment == segments.getLast());
            row.segment.activity = activity;
            item = activity;
        } else {
            Message message = item instanceof Message existing ? existing : new Message(group.role, row.animate);
            message.content(group.text.toString(), group.blocks, null);
            item = message;
        }
        residents.put(row.key, item);
        row.item = item;
        row.estimateWidth = -1;
        row.estimate(Math.max(1, getWidth() - 10));
        pending.remove(row);
        statusLabel.setVisible(historyWindow.live() && !status.isEmpty() && !latestActivity());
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
        private boolean userChunk;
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
            float top = rows.isEmpty() ? 0 : rows.getLast().top + rows.getLast().extent + gap(rows.getLast());
            for (Segment next : built) {
                next.staged = false;
                next.rowStart = rows.size();
                for (Row row : next.stagedRows) {
                    row.item = residents.get(row.key);
                    row.extent = row.item != null && row.item.measuredWidth >= 0 ? row.item.extent() : row.estimate(Math.max(1, getWidth() - 10));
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
                latest.latest = historyWindow.live();
                latest.refresh();
            }
            statusLabel.setVisible(historyWindow.live() && !status.isEmpty() && !latestActivity());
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
            boolean legacyStart = stamped.isEmpty() && type.equals("user_message_chunk") && !userChunk;
            if ((!stamped.isEmpty() && !turn.equals(stamped)) || legacyStart) {
                turn = stamped.isEmpty() ? update.generation() + ":legacy:" + update.sequence() : stamped;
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
            userChunk = type.equals("user_message_chunk");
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
                    boolean complete = type.equals("prompt_result") && (update.status().equals("end_turn") || update.status().equals("refusal"));
                    if (complete && current != null && current.role.equals("Assistant") && (!current.text.toString().isBlank() || !current.blocks.isEmpty())) {
                        working.entries.remove(currentKey);
                        segment.groups.put(currentKey, current);
                        working.answered = true;
                    }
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
            }
            if (tool) {
                String key = turn + ":tool:" + update.toolCallId();
                if (working.entries.putIfAbsent(key, new Group("Tool")) == null) current = null;
                working.tools.compute(key, (ignored, previous) -> Tool.merge(previous, update));
                return false;
            }
            if (type.equals("plan")) current = null;
            String role = switch (type) {
                case "user_message_chunk" -> "You";
                case "agent_message_chunk" -> "Assistant";
                case "agent_thought_chunk" -> "Progress";
                case "prompt_error", "truncation" -> "Notice";
                default -> "";
            };
            List<AgentUpdate.Block> content = update.payload().content();
            boolean media = assistant && content.size() == 1 && (content.getFirst().type().equals("image") || content.getFirst().type().equals("resource_link"));
            boolean attached = (role.equals("You") || media) && !content.isEmpty();
            if (role.isEmpty() || update.text().isEmpty() && !attached) return false;
            if (current == null || !current.role.equals(role) || !currentMessage.equals(update.payload().messageId())) {
                currentKey = turn + ":" + role + ":" + update.sequence() + ":" + update.payload().messageId();
                current = new Group(role);
                StringBuilder prefix = whitespace.remove(streamKey);
                if (prefix != null) current.text.append(prefix);
                segment.retained.add(currentKey);
                released.remove(currentKey);
                currentMessage = update.payload().messageId();
                if (progress || assistant) working.entries.put(currentKey, current);
                else if (role.equals("You")) {
                    segment.groups.remove(turn + ":activity");
                    segment.groups.put(currentKey, current);
                    segment.groups.put(turn + ":activity", working);
                } else segment.groups.put(currentKey, current);
            }
            if (!media || !update.text().equals("Agent Content: " + content.getFirst().type())) current.text.append(update.text());
            if (attached) current.blocks.addAll(content);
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
        float top = placeholder.top;
        for (int i = start; i < rows.size(); i++) {
            Row row = rows.get(i);
            row.top = top;
            top += row.extent + gap(row);
        }
        updateExtent();
        if (!follow) {
            float height = 0;
            for (Row row : found) height += row.extent + gap(row);
            float shift = oldOffset >= placeholder.top + placeholder.extent + gap(placeholder) ? height - placeholder.extent - gap(placeholder)
                    : oldOffset >= placeholder.top ? fraction * height - (oldOffset - placeholder.top) : 0;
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
        private float top;
        private float extent;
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
                estimated = group.answered ? 18 : 22 + group.entries.size() * 22;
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
        private boolean answered;
        private long turnId;
        private long elapsedMillis;
        private String outcome = "";
        private Group(String role) { this.role = role; }
    }

    private record Tool(String title, String status, AgentUpdate.Payload payload, boolean truncated, long elapsedMillis) {
        private static Tool merge(Tool previous, AgentUpdate update) {
            AgentUpdate.Payload next = update.payload();
            String title = next.title().isEmpty() ? update.text() : next.title();
            if (previous == null) return new Tool(title, update.status(), next, update.truncated(), update.elapsedMillis());
            AgentUpdate.Payload old = previous.payload;
            AgentUpdate.Payload merged = new AgentUpdate.Payload(
                    next.title().isEmpty() ? old.title() : next.title(), next.kind().isEmpty() ? old.kind() : next.kind(),
                    next.toolName().isEmpty() ? old.toolName() : next.toolName(), next.messageId().isEmpty() ? old.messageId() : next.messageId(),
                    next.content().isEmpty() ? old.content() : next.content(), next.locations().isEmpty() ? old.locations() : next.locations(),
                    next.input() instanceof AgentUpdate.NullValue ? old.input() : next.input(),
                    next.output() instanceof AgentUpdate.NullValue ? old.output() : next.output(), next.structured(), next.size());
            return new Tool(title.isBlank() ? previous.title : title, update.status().isBlank() ? previous.status : update.status(), merged, previous.truncated || update.truncated(),
                    Math.max(previous.elapsedMillis, update.elapsedMillis()));
        }
    }

    private int gap(Row row) { return row.group == null ? 0 : row.group.role.equals("Activity") ? 8 : 12; }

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
        float total = rows.isEmpty() ? 0 : rows.getLast().top + rows.getLast().extent + gap(rows.getLast());
        if (builder != null && !builder.done) total += builder.estimate();
        statusTop = total;
        contentHeight = total + (statusLabel.isVisible() ? statusLabel.getHeight() + 12 : 4) + 4;
    }

    private static void place(AnimatedWidget widget, int x, float y) {
        int position = Math.round(y);
        widget.setPosition(x, position);
        widget.setRenderPositionAdjustment(0f, y - position);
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
        float anchorTop = 0;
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
        float estimatedTotal = 0;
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
                float before = row.extent;
                boolean fresh = item.measuredWidth != width || item.stale;
                item.setWidth(width);
                place(item, getX() + 4, getY() + 4 + row.top - (follow ? scroll.offset() : anchorOffset));
                if (tickItems) item.advance();
                item.position();
                item.measuredWidth = width;
                item.stale = false;
                row.extent = item.extent();
                if (before != row.extent || fresh) measured = true;
            }
            float total = 0;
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
            if (anchor.item instanceof Activity activity) shift += activity.readingShift();
            scroll.setOffset(anchorOffset + shift);
            scroll.setTarget(anchorTarget + shift);
        }
        float offset = scroll.offset();
        List<Item> shown = new ArrayList<>();
        float base = getY() - offset + 4;
        for (int index = firstVisible(offset); index < rows.size(); index++) {
            Row row = rows.get(index);
            if (row.top > offset + viewport) break;
            Item item = row.item;
            if (item == null) continue;
            place(item, getX() + 4, base + row.top);
            item.position();
            item.clip();
            shown.add(item);
        }
        place(statusLabel, getX() + 7, base + statusTop + 5);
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
            statusColor = brighten(statusColor, progress);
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
        scrollbar.render(context, mouseX, mouseY, Math.round(contentHeight), scroll.offset(), getX() + getWidth() - 3, getY(), 2, getHeight());
    }

    @Override public void renderHintOverlay(IDrawContext context) {
        if (!admitted.isEmpty() && !authorized.getAsBoolean()) return;
        for (Item item : visible) item.renderHintOverlay(context);
    }

    @Override public boolean mouseScrolled(ReScrollEvent event) {
        if (!isMouseOver(event.x(), event.y()) || !admitted.isEmpty() && !authorized.getAsBoolean()) return false;
        for (Item item : visible) if (item instanceof Activity activity && item.isMouseOver(event.x(), event.y()) && activity.mouseScrolled(event)) return true;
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
        if (event.verticalAmount() != 0) loadNearEdge(event.verticalAmount() > 0);
        if (historyWindow.live() && event.verticalAmount() < 0 && scroll.maximum() - scroll.target() <= 2) follow = true;
        return true;
    }

    private void loadNearEdge(boolean older) {
        float distance = older ? scroll.target() : scroll.maximum() - scroll.target();
        if (distance > Math.max(48, getHeight() / 2) || historyWindow.loading() || !authorized.getAsBoolean()) return;
        try { historyWindow.request(owner, older); }
        catch (RuntimeException failure) { Notification.error("Could Not Load Conversation History", failure); }
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (!isMouseOver(event.x(), event.y()) || !admitted.isEmpty() && !authorized.getAsBoolean()) return false;
        if (scrollbar.handleMousePressed((int) event.x(), (int) event.y(), Math.round(contentHeight), scroll.offset(), getX() + getWidth() - 3, getY(), 2, getHeight())) {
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
        scrollbar.handleMouseDragged((int) event.y(), Math.round(contentHeight), getHeight());
        scroll.setTarget(scrollbar.getPendingOffset());
        return true;
    }

    @Override public boolean mouseReleased(ReMouseEvent event) {
        boolean handled = scrollbar.handleMouseReleased();
        if (handled) loadNearEdge(scroll.target() < scroll.maximum() / 2);
        if (handled && historyWindow.live() && !inspecting && scroll.maximum() - scroll.target() <= 2) follow = true;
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
        historyWindow.reset();
        admitted = List.of();
        owner = null;
        visible = List.of();
        children = List.of();
        statusLabel.cleanup();
    }

    private abstract class Item extends AnimatedWidget implements WidgetComposite, WidgetCleanup {
        private int measuredWidth = -1;
        private boolean stale;
        private float heightRemainder;

        final void measure(float height) {
            int rounded = Math.round(height);
            heightRemainder = height - rounded;
            setHeight(rounded);
        }

        final float extent() { return getHeight() + heightRemainder; }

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
        private Activity activity;
        private final List<AgentGallery.Thumbnail> photos = new ArrayList<>();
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
        private MarkdownWidget readingBody;
        private MarkdownWidget.TextAnchor readingAnchor;
        private float readingY;
        private final AnimatedValue reflow = AnimatedValue.exponential(MotionChannel.LAYOUT, 0, 0.4f);
        private int layoutWidth = -1;
        private boolean resizing;
        private boolean stepped;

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

        void content(String value, List<AgentUpdate.Block> blocks, Activity activity) {
            this.activity = activity;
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
            nextWidgets.addAll(photos);
            nextWidgets.addAll(sequence);
            if (!sequence.contains(body)) nextWidgets.add(body);
            widgets = List.copyOf(nextWidgets);
        }

        private void rebuildChips() {
            chips.forEach(chip -> WidgetCleanup.cleanup(chip));
            photos.forEach(AgentGallery.Thumbnail::cleanup);
            photos.clear();
            List<IconButton> next = new ArrayList<>();
            for (AgentUpdate.Block block : attachments) {
                if (block.type().equals("mention")) {
                    Matcher matcher = TOKEN.matcher(block.text());
                    String label = matcher.matches() ? matcher.group(1) : block.text();
                    next.add(chip(label, mentionIcon(block.mimeType()), label));
                } else if (block.type().equals("image") || block.type().equals("resource_link")) {
                    AgentContent.Resource media = AgentContent.media(block);
                    if (media == null) {
                        next.add(chip("Image Unavailable", "image.png", "Image Data Is Missing"));
                        continue;
                    }
                    AnimatedWidget preview = resource(media, () -> authorized.getAsBoolean() && attachments.contains(block), () -> activity == null || activity.expanded);
                    if (preview instanceof AgentGallery.Thumbnail photo) photos.add(photo);
                    else if (preview instanceof IconButton link) next.add(link);
                } else if (block.type().equals("attachment")) {
                    boolean image = block.mimeType().startsWith("image/");
                    if (image && !block.uri().isBlank()) {
                        AgentThread thread = AgentTranscript.this.owner;
                        photos.add(gallery.thumbnail(block.text(), block.mimeType(), () -> thread.image(block)
                                .thenCompose(file -> Async.supplyAsync(() -> Base64.getDecoder().decode(file.data()))),
                                () -> AgentTranscript.this.owner == thread && authorized.getAsBoolean() && attachments.contains(block), () -> activity == null || activity.expanded));
                    } else next.add(chip(block.text(), image ? "image.png" : "file.png", block.text() + "\n" + block.mimeType()
                            + (image ? "\nThis Image Was Not Saved" : "")));
                }
            }
            chips = List.copyOf(next);
            List<Widget> nextWidgets = new ArrayList<>(List.of(surface));
            nextWidgets.addAll(chips);
            nextWidgets.addAll(photos);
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
            estimated = Math.max(18, lines * 11 + (chips.isEmpty() ? 0 : 22) + (photos.isEmpty() ? 0 : 104) + (role.equals("You") ? PAD_Y * 2 : 0) + slots.size() * 36);
            return estimated;
        }

        private void height(int value) {
            if (layoutWidth != getWidth()) {
                if (layoutWidth >= 0 && !resizing) {
                    reflow.snap(extent());
                    resizing = true;
                }
                layoutWidth = getWidth();
            }
            for (AnimatedWidget part : sequence) if (part instanceof MarkdownWidget markdown && markdown.isContentBuilding()) {
                if (!resizing) measure(Math.max(getHeight(), value));
                return;
            }
            if (!resizing || !Config.animationsEnabled) {
                resizing = false;
                measure(value);
            } else if (!stepped) {
                stepped = true;
                measure(Math.max(1, reflow.step(value, Config.globalExpandSpeed, Config.deltaTime, true)));
                resizing = !reflow.settled(value);
            }
        }

        @Override void position() {
            load();
            boolean user = role.equals("You");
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
            int photoWidth = photos.isEmpty() ? 0 : Math.clamp((inner + 4) / photos.size() - 4, 1, 180);
            int photoHeight = 0;
            int photoSpan = 0;
            for (AgentGallery.Thumbnail photo : photos) {
                photo.fit(photoWidth, 120);
                photoHeight = Math.max(photoHeight, photo.getHeight());
                photoSpan += (photoSpan > 0 ? 4 : 0) + photo.getWidth();
            }
            widest = Math.max(widest, photoSpan);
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
            int textTop = top + chipsHeight;
            if (!photos.isEmpty()) {
                if (!chips.isEmpty()) textTop += 4;
                int left = bubbleX + padding;
                for (AgentGallery.Thumbnail photo : photos) {
                    photo.setPosition(left, textTop);
                    left += photo.getWidth() + 4;
                }
                textTop += photoHeight;
            }
            if (body.isVisible() && textTop > top) textTop += 4;
            if (!user && (sequence.size() > 1 || !slots.isEmpty())) {
                int width = Math.max(1, getWidth());
                int partY = textTop;
                for (int index = 0; index < sequence.size(); index++) {
                    AnimatedWidget part = sequence.get(index);
                    if (index > 0) {
                        AnimatedWidget previous = sequence.get(index - 1);
                        partY += part instanceof AgentEmbeds.Slot && previous instanceof MarkdownWidget ? 0
                                : previous instanceof AgentEmbeds.Slot && part instanceof MarkdownWidget ? 10 : 4;
                    }
                    if (part instanceof AgentEmbeds.Slot slot) {
                        slot.place(getX(), partY, width);
                        partY += slot.getHeight();
                    } else if (part instanceof MarkdownWidget markdown) {
                        if (markdown.getWidth() != width) {
                            markdown.setWidth(width);
                            markdown.tick();
                        }
                        markdown.setPosition(getX(), partY);
                        partY += markdown.getHeight();
                    }
                }
                height(Math.max(12, partY - getY()));
                return;
            }
            body.setPosition(bubbleX + padding, textTop);
            surface.setPosition(bubbleX, getY());
            int bottom = body.isVisible() ? body.getY() + body.getHeight() - (user ? 4 : 0) : textTop;
            height(Math.max(user ? 18 : 12, bottom - getY() + (user ? PAD_Y : 0)));
            surface.setSize(bubbleWidth, getHeight());
            surface.setRenderSizeAdjustment(0f, extent() - getHeight());
        }

        @Override public void tick() {
            super.tick();
            stepped = false;
            int color = ThemeManager.getColor(role.equals("Progress") ? ThemeColor.textDark : ThemeColor.text);
            body.setTextColor(color);
            body.advance();
            for (AnimatedWidget part : sequence) {
                if (part == body) continue;
                if (part instanceof MarkdownWidget markdown) markdown.setTextColor(color);
                part.advance();
            }
            surface.advance();
            for (IconButton chip : chips) chip.advance();
            for (AgentGallery.Thumbnail photo : photos) photo.advance();
        }

        @Override public boolean needsSettlement() { return resizing || super.needsSettlement(); }

        @Override void clip(int left, int top, int right, int bottom) {
            super.clip(left, top, right, resizing ? Math.min(bottom, getY() + getHeight()) : bottom);
        }

        @Override public Collection<? extends Widget> getChildWidgets() { return widgets; }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            if (surface.isVisible()) surface.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (resizing) {
                context.pushScissorState();
                context.enableScissor(getX(), getY(), getX() + getWidth(), getY() + extent() - (surface.isVisible() ? PAD_Y : 0));
            }
            for (IconButton chip : chips) chip.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            for (AgentGallery.Thumbnail photo : photos) photo.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (sequence.size() <= 1 && slots.isEmpty()) {
                if (body.isVisible()) body.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            } else for (AnimatedWidget part : sequence) if (part.isVisible()) part.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (resizing) context.popScissorState();
        }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!isMouseOver(event.x(), event.y()) || !authorized.getAsBoolean()) return false;
            for (IconButton chip : chips) if (chip.isMouseOver(event.x(), event.y()) && Widget.dispatchMouseClicked(chip, event)) return true;
            for (AgentGallery.Thumbnail photo : photos) if (photo.isMouseOver(event.x(), event.y()) && Widget.dispatchMouseClicked(photo, event)) return true;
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
            photos.forEach(AgentGallery.Thumbnail::cleanup);
            photos.clear();
        }
    }

    private abstract class Fold extends Item {
        final Disclosure toggle = new Disclosure(this::toggle);
        private final List<Widget> collapsed = List.of(toggle);
        private List<Widget> widgets = collapsed;
        List<Item> entries = List.of();
        boolean expanded;
        boolean touched;
        String summary = "";
        Identifier icon;
        private final int indent;
        private final int spacing;
        private float detailHeight;

        Fold(int indent, int spacing, boolean expanded) {
            this.indent = indent;
            this.spacing = spacing;
            this.expanded = expanded;
            toggle.snap(expanded);
        }

        private void toggle() {
            if (!authorized.getAsBoolean() || entries.isEmpty()) return;
            inspecting = true;
            follow = false;
            pendingSnap = false;
            touched = true;
            expanded = !expanded;
            toggle.expanded = expanded;
            invalidate();
        }

        void children(List<? extends Item> next) {
            if (entries.equals(next)) return;
            entries = List.copyOf(next);
            List<Widget> content = new ArrayList<>(entries.size() + 1);
            content.add(toggle);
            content.addAll(entries);
            widgets = List.copyOf(content);
            invalidate();
        }

        @Override String markdown() {
            StringBuilder result = new StringBuilder();
            for (Item row : entries) result.append(row.markdown()).append("\n\n");
            return result.toString().stripTrailing();
        }

        @Override int estimate(int width) {
            if (!expanded) return 18;
            int height = 18;
            for (Item row : entries) height += spacing + row.estimate(Math.max(1, width - indent));
            return height;
        }

        @Override void position() {
            toggle.expandable = !entries.isEmpty();
            toggle.label(summary, icon, expanded);
            toggle.setPosition(getX(), getY());
            toggle.setWidth(getWidth());
            toggle.position();
            if (expanded || toggle.motion.value() > 0) {
                float top = 18;
                int width = Math.max(1, getWidth() - indent);
                for (Item row : entries) {
                    top += spacing;
                    place(row, getX() + indent, getY() + top);
                    if (row.shown()) {
                        row.setWidth(width);
                        row.position();
                        row.measuredWidth = width;
                    } else if (row.measuredWidth != width) row.measure(row.estimate(width));
                    top += row.extent();
                }
                detailHeight = top - 18;
                if (!touched) toggle.snap(expanded);
            }
            measure(18 + toggle.motion.value() * detailHeight);
        }

        @Override public void tick() {
            super.tick();
            toggle.advance();
            if (expanded || toggle.motion.value() > 0) for (Item row : entries) if (row.shown()) row.advance();
        }

        @Override public boolean needsSettlement() {
            return super.needsSettlement() || !toggle.motion.settled(expanded ? 1f : 0f);
        }

        @Override void clip(int left, int top, int right, int bottom) {
            setScissorRegion(left, top, right, bottom);
            toggle.setScissorRegion(left, top, right, bottom);
            toggle.clip(left, top, right, bottom);
            if (!expanded && toggle.motion.value() <= 0) return;
            int visibleBottom = Math.min(bottom, getY() + getHeight());
            for (Item row : entries) if (row.shown()) row.clip(left, Math.max(top, getY() + 18), right, visibleBottom);
        }

        @Override public Collection<? extends Widget> getChildWidgets() { return expanded ? widgets : collapsed; }
        @Override public Collection<? extends Widget> getPaintChildren() { return expanded || toggle.motion.value() > 0 ? widgets : collapsed; }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            toggle.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (toggle.motion.value() <= 0) return;
            boolean clipping = toggle.motion.value() < 1;
            if (clipping) {
                context.pushScissorState();
                context.enableScissor(getX(), getY() + 18, getX() + getWidth(), getY() + extent());
            }
            if (indent > 0) {
                int x = getX() + 5;
                context.drawLine(x + 0.5f, getY() + 18 + spacing, x + 0.5f, getY() + 18 + detailHeight, ThemeManager.getColor(ThemeColor.elementBorder), 1f);
            }
            for (Item row : entries) if (row.shown()) row.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (clipping) context.popScissorState();
        }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!isMouseOver(event.x(), event.y()) || !authorized.getAsBoolean()) return false;
            if (Widget.dispatchMouseClicked(toggle, event)) return true;
            if (expanded) for (Item row : entries) if (row.isMouseOver(event.x(), event.y()) && Widget.dispatchMouseClicked(row, event)) return true;
            return false;
        }

        @Override public boolean mouseScrolled(ReScrollEvent event) {
            if (expanded) for (Item row : entries) if (row.isMouseOver(event.x(), event.y()) && row.mouseScrolled(event)) return true;
            return false;
        }

        @Override public boolean mouseDragged(ReMouseEvent event) {
            if (expanded) for (Item row : entries) if (row.mouseDragged(event)) return true;
            return false;
        }

        @Override public boolean mouseReleased(ReMouseEvent event) {
            boolean handled = false;
            if (expanded) for (Item row : entries) handled |= row.mouseReleased(event);
            return handled;
        }
    }

    private final class Activity extends Fold {
        private final Map<String, ToolRow> tools = new LinkedHashMap<>();
        private final Map<String, ToolGroup> groups = new LinkedHashMap<>();
        private Map<String, Tool> values = Map.of();
        private boolean recordedSettled;
        private boolean latest;
        private String outcome = "";
        private long turnId;
        private long elapsedMillis;
        private int failures;
        private Item readingItem;
        private int readingOffset;

        Activity() { super(0, 7, true); }

        private int readingShift() {
            if (readingItem == null) return 0;
            int shift = readingItem.getY() - getY() - readingOffset;
            readingItem = null;
            return shift;
        }

        void content(Group group, boolean latest) {
            if (group.answered && !recordedSettled && !touched && !(inspecting && this.latest)) {
                expanded = false;
                toggle.snap(false);
            }
            values = group.tools;
            failures = (int) values.values().stream().filter(tool -> tool.status.equals("failed")).count();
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
            List<String> run = new ArrayList<>();
            Set<String> used = new HashSet<>();
            group.entries.forEach((key, entry) -> {
                if (entry.role.equals("Tool")) {
                    tools.computeIfAbsent(key, ignored -> new ToolRow());
                    run.add(key);
                    return;
                }
                appendTools(run, next, used);
                Message message = residents.get(key) instanceof Message existing ? existing : new Message(entry.role, false);
                message.content(entry.text.toString(), entry.blocks, this);
                residents.put(key, message);
                next.add(message);
            });
            appendTools(run, next, used);
            groups.keySet().retainAll(used);
            if (!follow && expanded && !entries.equals(next) && getY() <= AgentTranscript.this.getY() && shown()) {
                for (Item item : entries) if (item.shown() && next.contains(item)) {
                    readingItem = item;
                    readingOffset = item.getY() - getY();
                    break;
                }
            } else readingItem = null;
            children(next);
            refresh();
        }

        private void appendTools(List<String> run, List<Item> next, Set<String> used) {
            if (run.isEmpty()) return;
            String first = run.getFirst();
            if (run.size() == 1) next.add(tools.get(first));
            else {
                used.add(first);
                ToolGroup group = groups.computeIfAbsent(first, ignored -> new ToolGroup(tools.get(first).expanded));
                group.content(run, tools, values);
                next.add(group);
            }
            run.clear();
        }

        void refresh() {
            boolean settled = recordedSettled || !latest || !running;
            tools.forEach((key, row) -> row.value(values.get(key), settled));
            long elapsed = elapsedMillis;
            if (latest && turnId == activeTurn && startedAt > 0 && endedAt > 0) elapsed = Math.max(1, endedAt - startedAt);
            String label = settled ? (elapsed > 0 ? "Worked For " + duration(elapsed) : outcome.isEmpty() ? (historyWindow.live() ? "Interrupted" : "Continued Below") : outcome) : activityLabel();
            if (label.isEmpty()) label = "Working";
            if (settled && elapsed > 0 && !outcome.isEmpty() && !outcome.equals("Worked")) label += " · " + outcome;
            summary = failures == 0 ? label : label + " · " + failures + " Failed";
            toggle.working = !settled;
        }

        @Override String markdown() { return "### " + summary + "\n\n" + super.markdown(); }
        @Override public void cleanup() { tools.values().forEach(ToolRow::cleanup); tools.clear(); groups.clear(); }
    }

    private final class ToolGroup extends Fold {
        ToolGroup(boolean expanded) { super(16, 2, expanded); }

        void content(List<String> keys, Map<String, ToolRow> tools, Map<String, Tool> values) {
            List<ToolRow> next = new ArrayList<>(keys.size());
            Set<ToolKind> kinds = new LinkedHashSet<>();
            int failed = 0;
            boolean active = false;
            for (String key : keys) {
                Tool tool = values.get(key);
                kinds.add(ToolKind.of(tool));
                if (tool.status.equals("failed")) failed++;
                if (tool.status.equals("pending") || tool.status.equals("in_progress")) active = true;
                next.add(tools.get(key));
            }
            children(next);
            ToolKind first = kinds.iterator().next();
            icon = first.icon;
            StringBuilder label = new StringBuilder();
            int count = 0;
            for (ToolKind kind : kinds) {
                if (count++ == 3) {
                    label.append(" +").append(kinds.size() - 3);
                    break;
                }
                if (!label.isEmpty()) label.append(", ");
                label.append(active ? kind.present : kind.past);
            }
            if (failed > 0) label.append(" · ").append(failed).append(" Failed");
            summary = label.toString();
        }

        @Override public void cleanup() {}
    }

    private enum ToolKind {
        SERVER("Using ReStudio Tools", "Used ReStudio Tools", "restudio.png"),
        RESYNC("Using ReSync", "Used ReSync", "ReSync.png"),
        SHELL("Running Commands", "Ran Commands", "terminal.png"),
        EDIT("Editing Files", "Edited Files", "edit.png"),
        READ("Reading Files", "Read Files", "file.png"),
        WEB("Searching The Web", "Searched The Web", "search.png"),
        SEARCH("Searching Files", "Searched Files", "search.png"),
        OTHER("Using Tools", "Used Tools", "settings.png");

        final String present;
        final String past;
        final Identifier icon;

        ToolKind(String present, String past, String icon) {
            this.present = present;
            this.past = past;
            this.icon = Identifier.icon(icon);
        }

        static ToolKind of(Tool tool) {
            String server = AgentToolFace.server(tool.payload);
            if (!server.isBlank() && !server.equalsIgnoreCase("ReStudio")) return OTHER;
            String name = (tool.payload.toolName() + " " + tool.title).toLowerCase(Locale.ROOT).replace('_', '.');
            if (name.contains("resync.")) return RESYNC;
            if (!server.isBlank() || name.contains("mcp.restudio.") || name.contains("capabilities.") || name.contains("actions.")) return SERVER;
            if (AgentToolFace.shell(tool.payload)) return SHELL;
            if (name.startsWith(" web search") || name.contains("web.search") || name.contains("web search:") || name.contains("open page:")) return WEB;
            return switch (tool.payload.kind()) {
                case "read" -> READ;
                case "edit", "delete", "move" -> EDIT;
                case "search" -> SEARCH;
                case "fetch" -> WEB;
                default -> OTHER;
            };
        }
    }

    private boolean visibleTool(ToolRow tool) {
        for (Item item : visible) if (item instanceof Activity activity && activity.expanded) {
            for (Item row : activity.entries) {
                if (row == tool || row instanceof ToolGroup group && group.expanded && group.entries.contains(tool)) return true;
            }
        }
        return false;
    }

    private final class ToolRow extends Item {
        private CodeEditorWidget body;
        private final List<AnimatedWidget> resources = new ArrayList<>();
        private AgentContent.Display mounted;
        private boolean toggled;
        private boolean expanded;
        private final Disclosure toggle = new Disclosure(this::toggleDetails);

        private void toggleDetails() {
            if (authorized.getAsBoolean() && display != null && toggle.expandable) {
                toggled = true;
                inspecting = true;
                follow = false;
                pendingSnap = false;
                expanded = !expanded;
                toggle.expanded = expanded;
                if (!expanded && body != null && screen.getFocusedWidget() == body) screen.setFocusedWidget(null);
                invalidate();
            }
        }

        private Tool value;
        private Tool rendered;
        private AgentToolFace face;
        private Identifier faceIcon;
        private PlayerHead head;
        private Function<String, String> faceSource;
        private AgentContent.Display display;
        private AgentContent.Display bodyDisplay;
        private String bodyText;
        private String detailText;
        private String heading;
        private String changes = "";
        private final Map<Integer, DiffPlugin.LineType> diffLines = new LinkedHashMap<>();
        private final List<Widget> collapsed = List.of(toggle);
        private List<Widget> widgets = collapsed;
        private boolean settled;
        private float detailHeight;

        void value(Tool next, boolean settled) {
            this.settled = settled;
            if (next.equals(value) && faceSource == capabilities) return;
            face = null;
            value = next;
            if (display == null || !display.matches(next.payload, next.truncated)) {
                display = null;
                changes = "";
            }
            rendered = value;
        }

        private void prepareDisplay() {
            if (display != null) return;
            display = AgentContent.prepare(value.payload, value.truncated);
            String command = display.command();
            String output = display.text();
            heading = display.heading().equals("Result") ? "" : display.heading();
            detailText = output;
            if (!command.isBlank()) {
                heading = "Shell";
                detailText = "$ " + command + (output.isBlank() ? "" : "\n\n" + output);
            }
            toggle.expandable = !detailText.isBlank() || !display.resources().isEmpty();
            if (!toggled && detailText.isBlank() && display.resources().stream().anyMatch(resource -> resource.mime().startsWith("image/") || imageLink(resource.uri()))) {
                expanded = true;
                toggle.snap(true);
            }
            diffLines.clear();
            changes = "";
            if (display.diff() != null) {
                int offset = command.isBlank() ? 0 : (int) command.chars().filter(c -> c == '\n').count() + 2;
                display.diff().lines().forEach((line, type) -> diffLines.put(offset + line, type));
                long added = diffLines.values().stream().filter(type -> type == DiffPlugin.LineType.ADD).count();
                long removed = diffLines.values().stream().filter(type -> type == DiffPlugin.LineType.REMOVE).count();
                changes = " · +" + added + " -" + removed;
            }
        }

        private void mountDetails() {
            if (mounted == display) return;
            resources.forEach(WidgetCleanup::cleanup);
            resources.clear();
            List<Widget> children = new ArrayList<>(collapsed);
            if (!detailText.isBlank()) {
                if (body == null) {
                    body = toolBody(() -> current(conversation, value));
                    body.registerPlugin(new DiffPlugin(diffLines));
                }
                children.add(body);
            } else if (body != null) {
                if (screen.getFocusedWidget() == body) screen.setFocusedWidget(null);
                body.setFocused(false);
                body = null;
                bodyDisplay = null;
                bodyText = null;
            }
            AgentContent.Display captured = display;
            BooleanSupplier valid = () -> display == captured && authorized.getAsBoolean();
            BooleanSupplier interactive = () -> expanded && visibleTool(this);
            for (AgentContent.Resource resource : display.resources()) resources.add(resource(resource, valid, interactive));
            children.addAll(resources);
            widgets = List.copyOf(children);
            mounted = display;
        }

        private void prepareFace() {
            if (face != null && faceSource == capabilities) return;
            face = AgentToolFace.of(value.payload, value.title, capabilities);
            faceSource = capabilities;
            faceIcon = Identifier.icon(face.icon());
            if (!face.player().isBlank()) {
                if (head == null) head = new PlayerHead();
                head.update(face.player(), null);
            }
        }

        @Override String markdown() {
            prepareFace();
            prepareDisplay();
            if (detailText.isBlank()) return "**" + face.name() + "** " + value.status;
            String fence = "```";
            while (detailText.contains(fence)) fence += "`";
            return "**" + face.name() + "** " + value.status + "\n\n" + fence + "\n" + detailText + "\n" + fence;
        }

        @Override int estimate(int width) { return 18; }

        @Override void position() {
            prepareFace();
            prepareDisplay();
            if (!toggle.expandable && (expanded || toggle.motion.value() > 0)) {
                expanded = false;
                toggle.snap(false);
                detailHeight = 0;
                if (body != null && screen.getFocusedWidget() == body) screen.setFocusedWidget(null);
            }
            boolean unresolved = value.status.isBlank() || value.status.equals("pending") || value.status.equals("in_progress");
            boolean failed = value.status.equals("failed") || display.heading().equals("Error");
            String state = failed ? "Failed" : settled && unresolved ? "No Final Status" : value.status.isBlank() ? "Working" : AgentToolFace.statusLabel(value.status);
            long elapsed = value.elapsedMillis;
            String time = elapsed <= 0 ? "" : " · " + (elapsed < 1000 ? elapsed + " ms" : duration(elapsed));
            String prefix = failed || unresolved && settled ? state + " · " : "";
            String suffix = prefix.isEmpty() && (!toggle.expandable || unresolved) ? " · " + state : "";
            if (!toggle.expandable) suffix += time;
            toggle.label(prefix + face.name() + changes + suffix, head != null && !face.player().isBlank() ? head.image() : faceIcon, expanded);
            toggle.setPosition(getX(), getY());
            toggle.setWidth(getWidth());
            toggle.position();
            if (expanded || toggle.motion.value() > 0) {
                mountDetails();
                int width = Math.max(1, getWidth() - 12);
                int limit = Math.clamp(AgentTranscript.this.getHeight() / 2, 60, 260);
                int y = getY() + 21;
                if (body != null) {
                    body.setHeader(heading);
                    body.setFooter(state + time + (value.truncated ? " · Partial Output" : ""), failed ? ThemeColor.terminalError : ThemeColor.textDark);
                    if (bodyDisplay != display) {
                        body.setWordWrap(display.diff() == null && display.command().isBlank());
                        if (!detailText.equals(bodyText)) {
                            var selection = bodyText != null && body.hasActiveSelection() && detailText.startsWith(bodyText) ? body.getSelectionRange() : null;
                            body.setText(detailText);
                            if (selection != null) body.setSelection(selection.startLine(), selection.startCol(), selection.endLine(), selection.endCol());
                            bodyText = detailText;
                        }
                        AgentContent.applySyntax(body, display, diffLines);
                        bodyDisplay = display;
                        body.invalidatePaint();
                    }
                    body.setPosition(getX() + 8, getY() + 21);
                    if (body.getWidth() != width) body.setWidth(width);
                    int height = body.getBarHeight() + Math.clamp(body.getTotalContentHeight() + 12, 24, limit);
                    if (body.getHeight() != height) body.setHeight(height);
                    y += height + 6;
                }
                for (AnimatedWidget resource : resources) {
                    resource.setPosition(getX() + 8, y);
                    if (resource instanceof IconButton link) resource.setSize(Math.min(width, chipWidth(link)), 18);
                    else if (resource instanceof AgentGallery.Thumbnail photo) photo.fit(width, limit);
                    y += resource.getHeight() + 6;
                }
                detailHeight = y - getY() - 19;
            }
            measure(18 + toggle.motion.value() * detailHeight);
        }

        @Override public void tick() {
            super.tick();
            toggle.advance();
            if (expanded || toggle.motion.value() > 0) {
                if (body != null) body.advance();
                for (AnimatedWidget resource : resources) resource.advance();
            }
        }

        @Override public boolean needsSettlement() {
            return super.needsSettlement() || !toggle.motion.settled(expanded ? 1f : 0f);
        }

        @Override void clip(int left, int top, int right, int bottom) {
            super.clip(left, top, right, bottom);
            if (!expanded && toggle.motion.value() <= 0) return;
            int bodyTop = Math.max(top, getY() + 20);
            int bodyBottom = Math.min(bottom, getY() + getHeight());
            if (body != null) body.setScissorRegion(left, bodyTop, right, bodyBottom);
            for (AnimatedWidget resource : resources) resource.setScissorRegion(left, bodyTop, right, bodyBottom);
        }
        @Override public Collection<? extends Widget> getChildWidgets() { return expanded && detailHeight > 0 ? widgets : collapsed; }
        @Override public Collection<? extends Widget> getPaintChildren() { return (expanded || toggle.motion.value() > 0) && detailHeight > 0 ? widgets : collapsed; }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            toggle.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (toggle.motion.value() <= 0 || display != mounted) return;
            boolean clipping = toggle.motion.value() < 1;
            if (clipping) {
                context.pushScissorState();
                context.enableScissor(getX(), getY() + 20, getX() + getWidth(), getY() + extent());
            }
            if (body != null) body.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            for (AnimatedWidget resource : resources) resource.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (clipping) context.popScissorState();
        }

        @Override public boolean mouseScrolled(ReScrollEvent event) {
            return body != null && expanded && isMouseOver(event.x(), event.y()) && body.mouseScrolled(event);
        }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!isMouseOver(event.x(), event.y()) || !authorized.getAsBoolean()) return false;
            if (Widget.dispatchMouseClicked(toggle, event)) return true;
            if (event.button() == ReMouseButton.RIGHT) {
                Tool stamp = value;
                String owner = conversation;
                prepareFace();
                prepareDisplay();
                AgentContent.Display captured = display;
                String output = detailText.isBlank() ? face.name() : detailText;
                boolean selection = expanded && body != null && body.hasActiveSelection() && body.isMouseOver(event.x(), event.y());
                ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(screen)
                        .addItem("Copy", () -> {
                            if (!available(owner, stamp)) return;
                            if (selection && expanded) copySelection();
                            else ClipboardUtils.setClipboard(output);
                        }, "Copy Selection Or Details");
                if (!captured.command().isBlank()) menu.addItem("Copy Command", () -> {
                    if (available(owner, stamp)) ClipboardUtils.setClipboard(captured.command());
                }, "Copy The Full Command");
                if (!captured.text().isBlank()) menu.addItem("Copy Output", () -> {
                    if (available(owner, stamp)) ClipboardUtils.setClipboard(captured.text());
                }, "Copy Only The Output");
                if (stamp.truncated || !stamp.payload.content().isEmpty() || !(stamp.payload.input() instanceof AgentUpdate.NullValue)
                        || !(stamp.payload.output() instanceof AgentUpdate.NullValue)) {
                    menu.addItem("Copy Raw", () -> {
                        if (available(owner, stamp)) ClipboardUtils.setClipboard(captured.raw());
                    }, "Copy The Redacted Tool Data");
                }
                screen.showContextMenu(event.x(), event.y(), menu);
                return true;
            }
            if (!expanded || detailHeight == 0 || event.y() < getY() + 20 || display != mounted) return false;
            for (AnimatedWidget resource : resources) if (resource.isMouseOver(event.x(), event.y()) && Widget.dispatchMouseClicked(resource, event)) return true;
            if (body == null || !body.isMouseOver(event.x(), event.y())) return false;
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
                    && visibleTool(this);
        }

        @Override public boolean mouseDragged(ReMouseEvent event) {
            if (body == null || !current(conversation, value)) return false;
            return body.mouseDragged(event);
        }

        @Override public boolean mouseReleased(ReMouseEvent event) { return body != null && body.mouseReleased(event); }
        @Override public void cleanup() {
            if (body != null) {
                if (screen.getFocusedWidget() == body) screen.setFocusedWidget(null);
                body.setFocused(false);
            }
            resources.forEach(WidgetCleanup::cleanup);
            resources.clear();
            if (head != null) head.close();
            head = null;
        }
    }

    private static int brighten(int base, float amount) {
        float progress = Math.clamp(amount, 0f, 1f);
        int normal = ThemeManager.getColor(ThemeColor.text);
        int red = Math.round((base >>> 16 & 255) * (1 - progress) + (normal >>> 16 & 255) * progress);
        int green = Math.round((base >>> 8 & 255) * (1 - progress) + (normal >>> 8 & 255) * progress);
        int blue = Math.round((base & 255) * (1 - progress) + (normal & 255) * progress);
        return base & 0xFF000000 | red << 16 | green << 8 | blue;
    }

    private final class Disclosure extends AnimatedWidget implements WidgetComposite {
        private final AnimatedValue motion = AnimatedValue.linear(MotionChannel.EXPAND, 0f);
        private final AnimatedValue hover = AnimatedValue.linear(MotionChannel.HOVER, 0f);
        private float hoverTarget;
        private final IconButton label;
        private final Runnable callback;
        private final List<Widget> widgets;
        private Identifier icon;
        private boolean expanded;
        private boolean expandable = true;
        private boolean working;
        private float angle;

        private Disclosure(Runnable callback) {
            super(0, 0, 180, 18, "");
            this.callback = callback;
            label = new IconButton(0, 0, 164, 18, "", (Identifier) null) {
                { centered = false; transparent = true; roundedCorners = false; iconSize = 12; iconPadding = 2; }
                @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
                    textColor = Disclosure.this.color();
                    super.drawContent(context, mouseX, mouseY);
                }
            };
            label.setOnClick(callback);
            label.setTextShadow(false);
            label.setAnimateLayout(false);
            label.setAnimateElevation(false);
            label.setCollaborationEnabled(false);
            label.entranceAnimationEnabled = false;
            widgets = List.of(label);
            setAnimateLayout(false);
            setAnimateElevation(false);
            setEnableHoverColors(false);
            entranceAnimationEnabled = false;
            transparent = true;
        }

        @Override protected void advanceContent(int mouseX, int mouseY) {
            hoverTarget = expandable && isMouseOver(mouseX, mouseY) ? 1f : 0f;
            float previous = hover.value();
            if (hover.stepUnit(hoverTarget, Config.globalMovementSpeed, Config.deltaTime, Config.animationsEnabled) != previous) {
                label.invalidatePaint();
                invalidatePaint();
            }
        }

        private int color() {
            return brighten(working && workingColor != 0 ? workingColor : ThemeManager.getColor(ThemeColor.textDark), hover.value());
        }

        private void snap(boolean expanded) {
            this.expanded = expanded;
            motion.snap(expanded ? 1f : 0f);
            angle = expanded ? 90f : 0f;
        }

        private void label(String text, Identifier icon, boolean expanded) {
            if (!label.getMessage().equals(text)) label.setMessage(text);
            if (!Objects.equals(this.icon, icon)) {
                this.icon = icon;
                label.setIcon(icon);
            }
            this.expanded = expanded;
        }

        private void clip(int left, int top, int right, int bottom) {
            label.setScissorRegion(left, top, right, bottom);
        }

        private void position() {
            int natural = TextRenderer.cachedWidth(label.getMessage()) + (icon == null ? 4 : 18);
            label.setPosition(getX(), getY());
            label.setWidth(Math.max(1, Math.min(natural, getWidth() - (expandable ? 11 : 0))));
            if (hasScissorRegion) clip(scissorX1, scissorY1, scissorX2, scissorY2);
        }

        @Override public Collection<? extends Widget> getChildWidgets() { return widgets; }
        @Override public void tick() {
            super.tick();
            angle = 90f * motion.stepUnit(expanded ? 1f : 0f, Config.globalExpandSpeed, Config.deltaTime, Config.animationsEnabled);
            label.advance();
        }

        @Override public boolean needsSettlement() { return super.needsSettlement() || !motion.settled(expanded ? 1f : 0f) || !hover.settled(hoverTarget); }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            label.renderPrepared(context, mouseX, mouseY, Config.deltaTime);
            if (expandable && getWidth() >= 12) AnimatedChevron.draw(context, getX() + label.getWidth() + 2,
                    getY() + (getHeight() - ITextRenderer.fontHeight) / 2 + 1, color(), angle);
        }

        @Override public boolean mouseClicked(ReMouseEvent event) {
            if (!expandable || event.button() != ReMouseButton.LEFT || !isMouseOver(event.x(), event.y()) || !authorized.getAsBoolean()) return false;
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
            @Override public boolean mouseScrolled(ReScrollEvent event) {
                if (!isMouseOver(event.x(), event.y()) || !current.getAsBoolean()) return false;
                if (event.isDirect()) return super.mouseScrolled(event);
                ScrollController vertical = scrollController();
                ScrollController horizontal = horizontalScrollController();
                float beforeY = vertical.target();
                float beforeX = horizontal.target();
                return super.mouseScrolled(event) && (beforeY != vertical.target() || beforeX != horizontal.target());
            }
        };
        body.setReadOnly(true);
        body.setRainbowBracketsEnabled(false);
        body.setMonospace(true);
        body.setWordWrap(true);
        body.setAutoScrollEnabled(false);
        body.setContentFade(true);
        body.setRoundedCorners(false);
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

    private AnimatedWidget resource(AgentContent.Resource resource, BooleanSupplier valid, BooleanSupplier interactive) {
        if (!resource.data().isEmpty()) {
            return gallery.thumbnail(resource.name(), resource.mime(), () -> Async.supplyAsync(() -> Base64.getDecoder().decode(resource.data())), valid, interactive);
        }
        AgentLocalFile file = AgentLocalFile.resolve(resource.uri(), workspace);
        boolean image = resource.mime().startsWith("image/") || imageLink(resource.uri());
        if (file != null && (file.image() || image)) {
            return gallery.thumbnail(file.name(), file.image() ? file.mime() : resource.mime(), file::bytes, valid, interactive);
        }
        String icon = file != null ? file.icon() : image ? "image.png" : "link.png";
        IconButton button = chip(file == null ? resource.name() : file.name(), icon, resource.uri());
        button.setClickableSurface(true);
        button.setCursorHoverReactive(true);
        button.setOnClick(() -> {
            if (valid.getAsBoolean() && interactive.getAsBoolean()) (image ? images : links).accept(resource.uri());
        });
        return button;
    }

    private static boolean imageLink(String url) {
        return !AgentLocalFile.mime(url.split("[?#]", 2)[0]).isEmpty();
    }

    private MarkdownWidget markdownBody() {
        MarkdownWidget body = new MarkdownWidget("", 0, 0, 230, 0);
        body.setMediaEnabled(false);
        body.setRichSprites(() -> GameAssetSprites.of(ApplicationHostRegistry.gameAssets()));
        body.setFlatInlineCode(true);
        body.setFlatTables(true);
        body.setLinkIcon(url -> {
            AgentLocalFile file = AgentLocalFile.resolve(url, workspace);
            if (file != null) return Identifier.icon(file.icon());
            return imageLink(url) ? Identifier.icon("image.png") : null;
        });
        body.setLinkHandler(url -> { if (authorized.getAsBoolean()) links.accept(url); });
        body.setMediaLinkHandler(url -> { if (authorized.getAsBoolean()) images.accept(url); });
        body.setHeadingSeparatorsVisible(false);
        body.entranceAnimationEnabled = false;
        body.setAnimateLayout(false);
        body.setEnableHoverColors(false);
        body.setCursorHoverReactive(false);
        return body;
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
