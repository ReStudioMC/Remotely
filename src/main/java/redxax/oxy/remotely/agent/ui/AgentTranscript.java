package redxax.oxy.remotely.agent.ui;

import redxax.oxy.remotely.host.ApplicationHostRegistry;
import restudio.rescreen.text.rich.GameAssetSprites;
import redxax.oxy.remotely.agent.AgentUpdate;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AgentTranscript extends AnimatedWidget implements WidgetComposite, WidgetCleanup, IControlledScroll {
    private static final Pattern TOKEN = Pattern.compile("@\\{([^{}|]+)\\|[^{}]+}");
    private final ScrollController scroll = new ScrollController();
    private final ScrollbarController scrollbar = new ScrollbarController();
    private final Map<String, Item> residents = new LinkedHashMap<>();
    private final List<Segment> segments = new ArrayList<>();
    private final Consumer<String> links;
    private final ReScreen screen;
    private final BooleanSupplier authorized;
    private Function<String, String> capabilities = id -> "";
    private AgentEmbeds embeds = AgentEmbeds.CARDS;
    private List<AgentUpdate> admitted = List.of();
    private List<Item> items = List.of();
    private List<Item> visible = List.of();
    private List<Widget> children = List.of();
    private String conversation = "";
    private boolean follow = true;
    private boolean inspecting;
    private boolean running = true;
    private boolean pendingSnap = true;
    private int laidWidth = -1;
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
    boolean empty() { return items.isEmpty(); }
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
    private List<Item> latestItems() { return segments.isEmpty() ? List.of() : segments.getLast().items; }
    private boolean latestActivity() { return latestItems().stream().anyMatch(item -> item instanceof Activity activity && activity.latest); }
    private void refreshActivity() {
        statusLabel.setWidth(Math.max(1, getWidth() - 15));
        statusLabel.setText(activityLabel());
        statusLabel.setVisible(!status.isEmpty() && !latestActivity());
        for (Item item : latestItems()) if (item instanceof Activity activity && activity.latest) activity.refresh();
    }
    void running(boolean value) {
        if (running == value) return;
        running = value;
        for (Item item : latestItems()) if (item instanceof Activity activity && activity.latest) activity.refresh();
    }
    void setViewportHeight(int height) { setHeight(Math.max(1, height)); }

    void history(String id, List<AgentUpdate> history) {
        if (conversation.equals(id) && admitted == history) return;
        boolean switched = !conversation.equals(id);
        boolean animateNew = !switched && !admitted.isEmpty();
        if (switched) {
            residents.values().forEach(Item::cleanup);
            residents.clear();
            segments.clear();
            items = List.of();
            visible = List.of();
            children = List.of();
            inspecting = false;
            follow = true;
            pendingSnap = true;
            scroll.snap(0);
        }
        int from = switched ? 0 : firstChange(admitted, history);
        conversation = id;
        admitted = history;
        int index = segments.size() - 1;
        while (index >= 0 && segments.get(index).start > from) index--;
        int drop = Math.max(0, index);
        int restart = index < 0 ? 0 : segments.get(index).start;
        Set<String> released = new HashSet<>();
        while (segments.size() > drop) released.addAll(segments.removeLast().retained);
        Segment previous = segments.isEmpty() ? null : segments.getLast();
        List<Segment> scanned = scan(history, restart);
        segments.addAll(scanned);
        String lastTurn = segments.isEmpty() ? "" : segments.getLast().turn;
        if (previous != null && !scanned.isEmpty()) {
            for (Item item : previous.items) if (item instanceof Activity activity && activity.latest) { activity.latest = false; activity.refresh(); }
        }
        for (Segment segment : scanned) {
            segment.groups.forEach((key, group) -> {
                Item item = residents.get(key);
                if (group.role.equals("Activity")) {
                    Activity activity = item instanceof Activity existing ? existing : new Activity();
                    activity.content(group, key.equals(lastTurn + ":activity"));
                    item = activity;
                } else {
                    Message message = item instanceof Message existing ? existing : new Message(group.role, animateNew);
                    message.progress = false;
                    message.content(group.text.toString(), group.blocks);
                    item = message;
                }
                residents.put(key, item);
                segment.items.add(item);
            });
        }
        Set<String> retained = new HashSet<>();
        for (Segment segment : scanned) retained.addAll(segment.retained);
        for (String key : released) {
            if (retained.contains(key)) continue;
            Item removed = residents.remove(key);
            if (removed != null) removed.cleanup();
        }
        List<Item> next = new ArrayList<>();
        for (Segment segment : segments) next.addAll(segment.items);
        items = List.copyOf(next);
        statusLabel.setVisible(!status.isEmpty() && !latestActivity());
        layoutItems(false);
    }

    private static int firstChange(List<AgentUpdate> before, List<AgentUpdate> after) {
        int limit = Math.min(before.size(), after.size());
        int index = 0;
        while (index < limit && before.get(index) == after.get(index)) index++;
        return index;
    }

    private List<Segment> scan(List<AgentUpdate> history, int restart) {
        List<Segment> result = new ArrayList<>();
        Map<String, StringBuilder> whitespace = new LinkedHashMap<>();
        Segment segment = null;
        Group current = null;
        Group working = null;
        String currentKey = "";
        String currentMessage = "";
        String turn = "opening";
        boolean turnOpen = false;
        int ordinal = 0;
        for (int position = restart; position < history.size(); position++) {
            AgentUpdate update = history.get(position);
            String type = update.type();
            String stamped = update.turnId() == 0 ? "" : update.generation() + ":turn:" + update.turnId();
            boolean legacyStart = stamped.isEmpty() && type.equals("user_message_chunk") && (!turnOpen || current == null || !current.role.equals("You"));
            if ((!stamped.isEmpty() && !turn.equals(stamped)) || legacyStart) {
                turn = stamped.isEmpty() ? update.generation() + ":legacy:" + update.sequence() : stamped;
                current = null;
                working = null;
                turnOpen = true;
                ordinal = 0;
                whitespace.clear();
                segment = new Segment(position, turn);
                result.add(segment);
            }
            if (segment == null) {
                segment = new Segment(position, turn);
                result.add(segment);
            }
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
                turnOpen = false;
                if (!type.equals("prompt_error") || update.text().isEmpty()) continue;
            }
            boolean tool = !update.toolCallId().isEmpty();
            boolean progress = type.equals("agent_thought_chunk");
            boolean assistant = type.equals("agent_message_chunk");
            String streamRole = progress ? "Progress" : assistant ? "Assistant" : "";
            String streamKey = streamRole + ":" + update.payload().messageId();
            if (!streamRole.isEmpty() && update.text().isBlank()
                    && (current == null || !current.role.equals(streamRole) || !currentMessage.equals(update.payload().messageId()))) {
                whitespace.computeIfAbsent(streamKey, ignored -> new StringBuilder()).append(update.text());
                continue;
            }
            if (tool || progress || assistant || type.equals("user_message_chunk")) {
                if (working == null) {
                    String key = turn + ":activity";
                    working = new Group("Activity");
                    working.turnId = update.turnId();
                    segment.groups.put(key, working);
                    segment.retained.add(key);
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
                continue;
            }
            String role = switch (type) {
                case "user_message_chunk" -> "You";
                case "agent_message_chunk" -> "Assistant";
                case "agent_thought_chunk" -> "Progress";
                case "prompt_error", "truncation" -> "Notice";
                default -> "";
            };
            boolean attached = role.equals("You") && !update.payload().content().isEmpty();
            if (role.isEmpty() || update.text().isEmpty() && !attached) continue;
            if (current == null || !current.role.equals(role) || !currentMessage.equals(update.payload().messageId())) {
                currentKey = turn + ":" + role + ":" + ordinal++ + ":" + update.payload().messageId();
                current = new Group(role);
                StringBuilder prefix = whitespace.remove(streamKey);
                if (prefix != null) current.text.append(prefix);
                segment.retained.add(currentKey);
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
        }
        return result;
    }

    String markdown() {
        StringBuilder result = new StringBuilder();
        items.forEach(message -> result.append(message.markdown()).append("\n\n"));
        return AgentContent.copyText(result.toString());
    }

    private static final class Segment {
        private final int start;
        private final String turn;
        private final Map<String, Group> groups = new LinkedHashMap<>();
        private final Set<String> retained = new LinkedHashSet<>();
        private final List<Item> items = new ArrayList<>();
        private Segment(int start, String turn) { this.start = start; this.turn = turn; }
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

    private static int gap(Item item) { return item instanceof Activity ? 6 : 12; }

    private int firstVisible(float y) {
        int low = 0;
        int high = items.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            Item item = items.get(middle);
            if (item.top + item.extent + gap(item) <= y) low = middle + 1;
            else high = middle;
        }
        return low;
    }

    private void layoutItems(boolean tickItems) {
        int width = Math.max(1, getWidth() - 10);
        int viewport = Math.max(1, getHeight());
        if (width != laidWidth) {
            laidWidth = width;
            if (follow) pendingSnap = true;
        }
        Item anchor = null;
        int anchorTop = 0;
        if (!follow && !items.isEmpty()) {
            int first = firstVisible(scroll.offset());
            if (first < items.size()) {
                anchor = items.get(first);
                anchorTop = anchor.top;
            }
        }
        boolean changed = false;
        for (int pass = 0; pass < 3; pass++) {
            float origin = follow ? Math.max(0, contentHeight - viewport) : scroll.offset();
            float windowTop = origin - viewport;
            float windowBottom = origin + viewport * 2f;
            boolean measured = false;
            for (int index = firstVisible(Math.max(0, windowTop)); index < items.size(); index++) {
                Item item = items.get(index);
                if (item.top > windowBottom) break;
                if (pass == 0 && tickItems) item.tick();
                int before = item.extent;
                boolean fresh = item.measuredWidth != width || item.stale;
                item.setWidth(width);
                item.position();
                item.measuredWidth = width;
                item.stale = false;
                item.extent = item.getHeight();
                if (before != item.extent || fresh) measured = true;
            }
            int total = 0;
            for (Item item : items) {
                if (item.measuredWidth < 0) item.extent = item.estimate(width);
                item.top = total;
                total += item.extent + gap(item);
            }
            statusTop = total;
            statusLabel.setWidth(Math.max(1, getWidth() - 15));
            total += statusLabel.isVisible() ? statusLabel.getHeight() + 12 : 4;
            contentHeight = total + 4;
            scroll.setExtent(contentHeight, viewport);
            changed |= measured;
            if (!measured) break;
        }
        if (follow) {
            if (pendingSnap) {
                scroll.snap(scroll.maximum());
                if (!changed) pendingSnap = false;
            } else scroll.setTarget(scroll.maximum());
        } else if (anchor != null && anchor.top != anchorTop) {
            int shift = anchor.top - anchorTop;
            scroll.setOffset(scroll.offset() + shift);
            scroll.setTarget(scroll.target() + shift);
        }
        float offset = scroll.offset();
        List<Item> shown = new ArrayList<>();
        int base = getY() - Math.round(offset) + 4;
        for (int index = firstVisible(offset); index < items.size(); index++) {
            Item item = items.get(index);
            if (item.top > offset + viewport) break;
            item.setPosition(getX() + 4, base + item.top);
            item.position();
            item.clip();
            shown.add(item);
        }
        statusLabel.setPosition(getX() + 7, base + statusTop + 5);
        if (!shown.equals(visible)) {
            visible = List.copyOf(shown);
            children = List.copyOf(shown);
        }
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
        statusLabel.tick();
        scroll.tick(Config.animationsEnabled, Config.globalScrollSpeed, Config.deltaTime);
        layoutItems(true);
        if (!follow && !inspecting && scroll.maximum() - scroll.target() <= 2 && !scrollbar.isDragging()) follow = true;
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
        if (event.verticalAmount() != 0) inspecting = false;
        if (event.verticalAmount() > 0) { follow = false; pendingSnap = false; }
        if (event.isDirect()) scroll.snap(DirectScroll.apply(scroll.target(), event.verticalAmount(), scroll.maximum()).offset());
        else scroll.move(-(float) event.verticalAmount() * 22);
        return true;
    }

    @Override public boolean mouseClicked(ReMouseEvent event) {
        if (!isMouseOver(event.x(), event.y()) || !admitted.isEmpty() && !authorized.getAsBoolean()) return false;
        if (scrollbar.handleMousePressed((int) event.x(), (int) event.y(), contentHeight, scroll.offset(), getX() + getWidth() - 3, getY(), 2, getHeight())) {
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
        for (Item item : visible) handled |= item.mouseReleased(event);
        return handled;
    }

    @Override public void cleanup() {
        residents.values().forEach(Item::cleanup);
        residents.clear();
        segments.clear();
        items = List.of();
        visible = List.of();
        children = List.of();
        statusLabel.cleanup();
    }

    private abstract class Item extends AnimatedWidget implements WidgetComposite, WidgetCleanup {
        private int top;
        private int extent = 18;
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

        private void load() {
            if (loaded) return;
            loaded = true;
            if (role.equals("You") || display.indexOf(':') < 0) {
                String formatted = AgentContent.formatMarkdown(display);
                body.setText(role.equals("Notice") ? "**Notice**\n\n" + formatted : formatted);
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
                    target.setText(next.isEmpty() && role.equals("Notice") ? "**Notice**\n\n" + formatted : formatted);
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
                setHeight(Math.max(12, y - getY()));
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
            setHeight(Math.max(user ? 18 : 12, bottom - getY() + (user ? PAD_Y : 0)));
            surface.setSize(bubbleWidth, getHeight());
        }

        @Override public void tick() {
            super.tick();
            int color = ThemeManager.getColor(progress ? ThemeColor.textDark : ThemeColor.text);
            body.setTextColor(color);
            body.tick();
            for (AnimatedWidget part : sequence) {
                if (part == body) continue;
                if (part instanceof MarkdownWidget markdown) markdown.setTextColor(color);
                part.tick();
            }
            surface.tick();
            for (IconButton chip : chips) chip.tick();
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
                for (int index = 0; index < blocks.size(); index++) {
                    String block = blocks.get(index);
                    menu.addItem(blocks.size() == 1 ? "Copy Code" : "Copy Code " + (index + 1), () -> {
                        if (current(owner, stamp)) ClipboardUtils.setClipboard(block);
                    }, "Copy Code");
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
                row.setWidth(Math.max(1, getWidth() - 10));
                if (expanded || revealed > 0) row.position();
                top += row.getHeight() + 4;
            }
            detailHeight = Math.max(0, top - getY() - 18);
            setHeight(18 + Math.round(revealed));
        }

        @Override public void tick() {
            super.tick();
            toggle.tick();
            if (expanded || revealed > 0) for (Item row : rows) if (row.shown()) row.tick();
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
            if (!next.equals(value) || face == null || faceSource != capabilities) {
                face = AgentToolFace.of(next.payload, next.title, capabilities);
                faceSource = capabilities;
                faceIcon = Identifier.icon(face.icon());
                toggle.hint(face.hint());
                if (!face.player().isBlank()) {
                    if (head == null) head = new PlayerHead(ScreenManager.getInstance().imageAssets(), 32);
                    head.update(face.player(), null);
                }
            }
            value = next;
            if (display == null || !display.matches(next.payload, next.truncated)) {
                display = AgentContent.prepare(next.payload, next.truncated);
                diffLines.clear();
                changes = "";
                if (display.diff() != null) {
                    diffLines.putAll(display.diff().lines());
                    long added = diffLines.values().stream().filter(type -> type == DiffPlugin.LineType.ADD).count();
                    long removed = diffLines.values().stream().filter(type -> type == DiffPlugin.LineType.REMOVE).count();
                    changes = " · +" + added + " -" + removed;
                }
                body.setWordWrap(display.diff() == null);
                body.setText(display.text());
            }
            rendered = value;
        }

        @Override String markdown() {
            String fence = "```";
            while (display.text().contains(fence)) fence += "`";
            return "**" + face.name() + "** " + value.status + "\n\n" + fence + "\n" + display.text() + "\n" + fence;
        }

        @Override int estimate(int width) { return 18; }

        @Override void position() {
            String state = value.status.isBlank() || value.status.equals("completed") ? ""
                    : " · " + (settled && (value.status.equals("pending") || value.status.equals("in_progress")) ? "No Final Status" : statusLabel(value.status));
            toggle.label(face.name() + changes + state, head != null && !face.player().isBlank() ? head.image() : faceIcon, expanded);
            toggle.setPosition(getX(), getY());
            toggle.setWidth(getWidth());
            toggle.position();
            int top = getY() + 24;
            int width = Math.max(1, getWidth() - 16);
            body.setPosition(getX() + 8, top);
            if (body.getWidth() != width) body.setWidth(width);
            body.setHeight(Math.max(26, body.getTotalContentHeight() + 14));
            detailHeight = body.getHeight() + 10;
            setHeight(18 + Math.round(revealed));
        }

        @Override public void tick() {
            super.tick();
            toggle.tick();
            if (expanded || revealed > 0) {
                body.tick();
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
            if (!expanded || event.y() < getY() + 20 || !body.isMouseOver(event.x(), event.y())) return false;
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
            chevron.tick();
            label.tick();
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
