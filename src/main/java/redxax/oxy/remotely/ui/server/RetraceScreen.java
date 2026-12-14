package redxax.oxy.remotely.ui.server;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import redxax.restudio.Remodel.minecraft.MinecraftGameItems;
import redxax.restudio.Remodel.minecraft.MinecraftRenderItem;
import redxax.oxy.remotely.data.flow.FlowManager;
import redxax.oxy.remotely.data.flow.ReSyncFlowClient;
import redxax.oxy.remotely.ui.widgets.management.PlayerHeadButton;
import redxax.oxy.remotely.ui.widgets.management.ReplayScreen;
import restudio.rebase.minecraft.nbt.NbtDocument;
import restudio.rebase.minecraft.nbt.NbtTag;
import restudio.rescreen.game.tooltip.MinecraftTextComponent;
import restudio.rescreen.game.tooltip.MinecraftTextComponents;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.DropDownWidget;
import restudio.rescreen.ui.widgets.IconButton;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.RowWidget;
import restudio.rescreen.ui.widgets.SliderWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.TitledRowWidget;
import restudio.rescreen.ui.widgets.VirtualizedListWidget;
import restudio.rescreen.util.JsonTreeParser;
import restudio.rescreen.util.Notification;
import restudio.resync.protocol.Retrace;
import restudio.resync.protocol.Retrace.Action;
import restudio.resync.protocol.Retrace.Bounds;
import restudio.resync.protocol.Retrace.Change;
import restudio.resync.protocol.Retrace.Compare;
import restudio.resync.protocol.Retrace.Coverage;
import restudio.resync.protocol.Retrace.Cut;
import restudio.resync.protocol.Retrace.Dimension;
import restudio.resync.protocol.Retrace.Entry;
import restudio.resync.protocol.Retrace.Filter;
import restudio.resync.protocol.Retrace.ItemTransfer;
import restudio.resync.protocol.Retrace.Read;
import restudio.resync.protocol.Retrace.Receipt;
import restudio.resync.protocol.Retrace.Repair;
import restudio.resync.protocol.Retrace.Reply;
import restudio.resync.protocol.Retrace.Request;
import restudio.resync.protocol.Retrace.Status;
import restudio.resync.protocol.RetraceSection;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static restudio.rescreen.config.Config.shadow;
import static restudio.rescreen.render.TextRenderer.tr;

final class RetraceScreen {
    private static final int PAGE_SIZE = 64;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MMM d, uuuu h:mm a", Locale.ENGLISH).withZone(ZoneId.systemDefault());

    private final HistoryMap owner;
    private final Container rows;
    private final FlowManager manager;
    private final ReSyncFlowClient flow;
    private final int x, z;
    private final Runnable back;
    private final int generation;
    private final Set<Action> access;
    private final ArrayDeque<PanelPage> previous = new ArrayDeque<>();
    private Runnable surface;
    private int epoch;
    private boolean disposed;
    private boolean busy;
    private boolean editing;
    private View view;
    private View repairOrigin;
    private Comparison comparison;
    private Action settled;
    private Request activitySelection;
    private ItemSelectorWidget picker;

    private record PanelPage(Runnable draw, float offset, boolean editing) {}
    private record View(Request request, Reply reply, List<Long> previous) {}
    private record Comparison(Cut source, Cut earlier, Cut later, Filter filter, Moment from, Moment until) {}

    RetraceScreen(HistoryMap owner, Container rows, FlowManager manager, ReSyncFlowClient flow, String world, int x, int z, Runnable back) {
        this.owner = owner;
        this.rows = rows;
        this.manager = manager;
        this.flow = flow;
        this.x = x;
        this.z = z;
        this.back = back;
        generation = flow.collaborationGeneration();
        access = flow.retraceActions();
    }

    private boolean admitted() {
        return !disposed && hasAuthority();
    }

    private boolean hasAuthority() {
        return manager.existingFlowClient(flow.getServerId()) == flow && generation == flow.collaborationGeneration()
            && flow.retraceActions().containsAll(access) && access.contains(Action.DISCOVER);
    }

    void inspect(Request request) {
        if (request.action() != Action.DISCOVER) load(request);
    }

    void inspectActivity(Request request) {
        activitySelection = request;
        inspect(request);
    }

    void dispose() {
        if (picker != null) picker.hide();
        disposed = true;
        epoch++;
        busy = false;
        surface = null;
        previous.clear();
    }

    boolean dismissDialog() {
        if (picker != null) {
            picker.hide();
            return true;
        }
        if (owner.getFocusedDescendant() instanceof DropDownWidget<?> dropdown && dropdown.isExpanded()) {
            dropdown.setFocused(false);
            return true;
        }
        return false;
    }

    boolean back() {
        if (picker != null) {
            picker.hide();
            return true;
        }
        if (previous.isEmpty()) return false;
        epoch++;
        busy = false;
        PanelPage page = previous.removeLast();
        surface = page.draw;
        editing = page.editing;
        paint(surface);
        rows.setScrollOffset(page.offset);
        return true;
    }

    private void remember(float offset) {
        if (surface != null) previous.addLast(new PanelPage(surface, offset, editing));
    }

    private void openPage(Runnable page) {
        if (!editing) remember(rows.getCurrentScrollOffset());
        showPage(page);
    }

    private void showPage(Runnable page) {
        surface = page;
        editing = false;
        paint(page);
    }

    private void paint(Runnable page) {
        clearRows();
        rows.beginBatchAdd();
        try {
            page.run();
        } finally {
            rows.endBatchAdd();
        }
    }

    private void load(Request request) {
        load(request, List.of(), true);
    }

    private void load(Request request, List<Long> previous, boolean addToHistory) {
        float offset = rows.getCurrentScrollOffset();
        send(request, reply -> {
            View result = new View(request, reply, previous);
            Runnable page = () -> {
                view = result;
                populate();
            };
            if (addToHistory && !editing) remember(offset);
            showPage(page);
        });
    }

    private void send(Request request, Consumer<Reply> done) {
        if (busy || !admitted()) return;
        if (!supports(request.action())) {
            new Notification("This History Action Is Unavailable", Notification.Type.ERROR);
            return;
        }
        String server = flow.getServerId();
        if (request.params() instanceof Repair && request.action() != Action.RECEIPT && !manager.beginRepair(server, request)) {
            new Notification("Check The Pending Repair Before Starting Another", Notification.Type.ERROR);
            return;
        }
        Request pending = manager.pendingRepair(server);
        float offset = rows.getCurrentScrollOffset();
        busy = true;
        int token = ++epoch;
        paint(() -> notice("Loading History", title(request.action())));
        flow.retrace(request).whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
            boolean repairSettled = pending != null && pending.params().equals(request.params()) && failure == null
                && (reply.status() == Status.OK && reply.entries().stream().anyMatch(entry -> entry instanceof Receipt receipt && receipt.applied())
                || reply.status() == Status.FAILED || reply.status() == Status.CONFLICT || reply.status() == Status.INVALID
                || reply.status() == Status.STALE && request.action() != Action.RECEIPT);
            if (repairSettled && hasAuthority()) manager.settleRepair(server, pending);
            if (token != epoch || !admitted()) return;
            busy = false;
            if (repairSettled) settled = pending.action();
            if (failure != null || reply.status() != Status.OK) {
                remember(offset);
                showPage(() -> {
                    notice(failure == null ? failureTitle(request.action(), reply.status()) : "History Request Failed",
                        failure == null ? reply.message() : "Could Not Reach The History Service");
                    recovery();
                    toolbar(button(previous.isEmpty() ? "Back To History" : "Back", () -> {
                        if (!back()) back.run();
                    }));
                });
                return;
            }
            done.accept(reply);
        }));
    }

    private static String failureTitle(Action action, Status status) {
        if (action == Action.PREVIEW && status == Status.CONFLICT) return "Repair Could Not Be Previewed";
        if (action == Action.RESOLVE && status == Status.MISSING) return "No Recorded History At That Time";
        return switch (status) {
            case DENIED -> "History Access Denied";
            case STALE -> "This History Selection Has Expired";
            case BUSY -> "History Is Busy";
            case CONFLICT -> "The World Changed";
            default -> "History Unavailable";
        };
    }

    private void populate() {
        var current = view.request;
        var page = view.reply;
        notice(title(current.action()), current.cut().dimension() + " • " + area(current.bounds()));
        if (isInvestigation(current.action())) {
            Filter filter = current.params() instanceof Filter selection ? selection : compareFilter(current);
            String summary = current.action() == Action.COMPARE
                ? (filter.from() == Long.MIN_VALUE ? "First Recording" : when(filter.from())) + " → "
                    + (filter.until() == Long.MAX_VALUE ? "Latest Recording" : when(filter.until()))
                : filterSummary(filter);
            if (!summary.isBlank()) rows.addWidget(new WrappedText(summary, null));
        }
        selectionActions(current, page);
        addViews(current);
        recovery();
        if (!coverageTitle(page.coverage()).isEmpty()) notice(coverageTitle(page.coverage()), coverageDetail(page.coverage()));
        for (Entry entry : page.entries()) {
            if (entry instanceof Receipt receipt) repairReceipt(receipt);
            if (entry instanceof Change change) change(change);
            if (entry instanceof Retrace.Setting setting) policy(setting.policy());
            if (entry instanceof Retrace.Capability capability) notice(title(capability.action()), capability.available() ? "Available" : capability.detail());
            if (entry instanceof Retrace.Mark marker) {
                notice("Replay Clip Saved", marker.marker().label());
                field("Player UUID", marker.marker().player().toString());
            }
        }
        if (page.entries().isEmpty()) empty(current, page);
        pagination();
    }

    private void selectionActions(Request current, Reply page) {
        if (current.params() instanceof Filter filter) {
            if (isInvestigation(current.action())) {
                var edit = button("Edit Filters", () -> query(current, filter));
                if (supports(Action.PREVIEW) && page.coverage() == Coverage.COMPLETE && !page.entries().isEmpty()) {
                    toolbar(edit, button("Preview Repair", () -> {
                        repairOrigin = view;
                        Filter selection = current.action() == Action.TRANSFERS ? transfers(filter) : filter;
                        load(new Request(Action.PREVIEW, current.cut(), current.bounds(), 0, Retrace.MAX_ENTRIES, selection));
                    }));
                } else toolbar(edit);
            } else if (current.action() == Action.PREVIEW) {
                toolbar(button("Back To Changes", this::returnToChanges));
            }
        } else if (current.action() == Action.COMPARE) {
            toolbar(button("Edit Selection", () -> query(current, compareFilter(current))));
        } else if (current.params() instanceof Repair && repairOrigin != null && repairOrigin.request.cut().equals(current.cut())
                && repairOrigin.request.bounds().equals(current.bounds())) {
            toolbar(button("Back To Changes", this::returnToChanges));
        }
    }

    private void returnToChanges() {
        if (repairOrigin != null) {
            view = repairOrigin;
            repairOrigin = null;
            View result = view;
            showPage(() -> {
                view = result;
                populate();
            });
        } else if (view.request.params() instanceof Filter filter) {
            var request = view.request;
            load(new Request(Action.INSPECT, request.cut(), request.bounds(), 0, PAGE_SIZE, filter));
        }
    }

    private static boolean isInvestigation(Action action) {
        return action == Action.INSPECT || action == Action.TRANSFERS || action == Action.COMPARE;
    }

    private void pagination() {
        var current = view;
        if (!current.previous.isEmpty()) {
            int position = current.previous.size() - 1;
            var previous = button("Previous Page", () -> load(at(current.request, current.previous.get(position)), current.previous.subList(0, position), false));
            if (current.reply.next() == 0) toolbar(previous);
            else toolbar(previous, button("Next Page", () -> next(current)));
        } else if (current.reply.next() != 0) toolbar(button("Next Page", () -> next(current)));
    }

    private void next(View current) {
        var previous = new ArrayList<>(current.previous);
        previous.add(current.request.after());
        load(at(current.request, current.reply.next()), List.copyOf(previous), false);
    }

    private static Request at(Request request, long cursor) {
        return new Request(request.action(), request.cut(), request.bounds(), cursor, request.limit(), request.params());
    }

    private void empty(Request request, Reply page) {
        if (isInvestigation(request.action()) && page.coverage() != Coverage.UNSEEN && page.coverage() != Coverage.HIDDEN) {
            if (page.next() != 0) notice("More History Is Available", "Open The Next Page For More Results");
            else if (request.after() == 0) notice("No Matching Changes", "Try A Wider Area Or Broader Filters");
            else notice("End Of Results", "Go Back To Review The Previous Page");
        }
    }

    private static String coverageTitle(Coverage coverage) {
        return switch (coverage) {
            case GAP -> "History Has Gaps";
            case UNSEEN -> "This Area Has No Recorded History";
            case HIDDEN -> "Some History Requires More Access";
            case STALE -> "Recorded History Is Outdated";
            default -> "";
        };
    }

    private static String coverageDetail(Coverage coverage) {
        return switch (coverage) {
            case GAP -> "Some Changes In This Selection Could Not Be Verified";
            case UNSEEN -> "Try Another Area Or Time";
            case HIDDEN -> "Showing The Changes You Can Access";
            case STALE -> "Open A New Selection";
            default -> "";
        };
    }

    private static Filter defaultFilter(long first) {
        return new Filter(first, Long.MIN_VALUE, Long.MAX_VALUE, 0, null, null, null);
    }

    private static Filter transfers(Filter filter) {
        return new Filter(filter.first(), filter.from(), filter.until(), filter.actor(), Retrace.ITEM_TRANSFER, filter.cause(), filter.transfer(), filter.actorId());
    }

    private Filter compareFilter(Request request) {
        if (comparison != null && request.params() instanceof Compare compare && compare.other().equals(comparison.earlier)
                && request.cut().equals(comparison.later)) return comparison.filter;
        return defaultFilter(0);
    }

    void transfers(Dimension dimension, Bounds selected, Filter filter) {
        if (busy || !admitted() || dimension == null || !supports(Action.TRANSFERS)) return;
        Bounds bounds = selected == null ? around(dimension.scope(), 8) : selected;
        load(new Request(Action.TRANSFERS, dimension.cut(), bounds, 0, PAGE_SIZE, transfers(filter)));
    }

    void compare(Dimension dimension, Bounds selected) {
        if (busy || !admitted() || dimension == null || !supports(Action.COMPARE) || !supports(Action.RESOLVE)) return;
        compareSelection(dimension.cut(), selected == null ? around(dimension.scope(), 8) : selected,
            dimension.earliest(), FIRST, LATEST);
    }

    private Bounds around(Bounds scope, int radius) {
        int cx = Math.clamp(x, scope.minX(), scope.maxX());
        int cz = Math.clamp(z, scope.minZ(), scope.maxZ());
        return new Bounds(Math.max(scope.minX(), cx - radius), scope.minY(), Math.max(scope.minZ(), cz - radius),
            Math.min(scope.maxX(), cx + radius), scope.maxY(), Math.min(scope.maxZ(), cz + radius));
    }

    void tools(Dimension current) {
        if (busy || !admitted()) return;
        openPage(() -> {
            view = null;
            if (current != null) {
                Bounds area = around(current.scope(), 0);
                Filter filter = defaultFilter(current.earliest());
                if (supports(Action.INSPECT)) tool("Search History", "search.png",
                    () -> query(new Request(Action.INSPECT, current.cut(), area, 0, PAGE_SIZE, filter), filter));
                if (supports(Action.TRANSFERS)) tool("Find Item Transfers", "item.png", () -> transfers(current, null, defaultFilter(current.earliest())));
                if (supports(Action.COMPARE) && supports(Action.RESOLVE)) {
                    tool("Compare Times", "history.png", () -> compare(current, null));
                }
            }
            if (ReplayScreen.canFind(flow)) tool("Saved Recordings", "video.png", owner::openRecordings);
            if (current != null) {
                if (supports(Action.GET_POLICY)) tool("Replay Capture Settings", "settings.png",
                    () -> load(new Request(Action.GET_POLICY, current.cut(), current.scope(), 0, 1, new Read())));
                if (supports(Action.MARK)) tool("Save Replay Clip", "video.png", () -> marker(current));
                if (supports(Action.CAPABILITIES)) tool("Available History Actions", "info.png",
                    () -> load(new Request(Action.CAPABILITIES, current.cut(), current.scope(), 0, PAGE_SIZE, new Read())));
            }
            recovery();
        });
    }

    private void addViews(Request current) {
        if (!isInvestigation(current.action())) return;
        Cut cut = current.cut();
        Bounds area = current.bounds();
        Cut other = current.params() instanceof Compare compare ? compare.other() : null;
        Change focus = null;
        for (Entry entry : view.reply.entries()) {
            if (!(entry instanceof Change change) || !area.contains(change.x(), change.y(), change.z())) continue;
            if (focus == null || change.action() == Retrace.BLOCK_CHANGE) focus = change;
            if (change.action() == Retrace.BLOCK_CHANGE) break;
        }
        int x = focus == null ? midpoint(area.minX(), area.maxX()) : focus.x();
        int z = focus == null ? midpoint(area.minZ(), area.maxZ()) : focus.z();
        if (supports(Action.SURFACE)) tool(other == null ? "Open Historical Map" : "Compare Historical Maps", "map.png",
            () -> ScreenManager.getInstance().navigate(owner, new RetraceMap(owner, flow, cut, other, x, z, this::admitted)));
        Filter filter = current.params() instanceof Filter active ? active : null;
        boolean transfers = current.action() == Action.TRANSFERS || filter != null && Integer.valueOf(Retrace.ITEM_TRANSFER).equals(filter.action());
        if (supports(Action.SECTION) && supports(Action.RESOLVE) && transfers && focus != null) {
            Change transfer = focus;
            tool("View Transfer In 3D", "block.png", () -> owner.at(transfer, cut, true));
        }
        if (supports(Action.SECTION) && !transfers) tool("View Changes In 3D", "block.png", () -> {
            RetraceScene scene;
            if (other != null) scene = new RetraceScene(owner, flow, cut, other, area, this::admitted);
            else if (at(current, 0).equals(activitySelection)) {
                scene = RetraceScene.activity(owner, flow, cut, area, filter, this::admitted);
            } else scene = new RetraceScene(owner, flow, cut, area, filter, this::admitted);
            ScreenManager.getInstance().navigate(owner, scene);
        });
    }

    private void recovery() {
        Request pending = manager.pendingRepair(flow.getServerId());
        if (pending == null || !supports(Action.RECEIPT)) return;
        tool("Check Pending Repair", "history.png",
            () -> load(new Request(Action.RECEIPT, pending.cut(), pending.bounds(), 0, 1, pending.params())));
        if (supports(pending.action())) tool("Retry Pending Repair", "reload.png", () -> show(() -> {
            notice("Retry Pending Repair", "");
            field("Action", title(pending.action()));
            field("World", pending.cut().dimension());
            field("Area", area(pending.bounds()));
            submit("Retry Repair", () -> {
                if (pending.equals(manager.pendingRepair(flow.getServerId()))) load(pending);
            }, true);
        }));
    }

    private void query(Request request, Filter original) {
        if (request.action() == Action.COMPARE) {
            Compare cuts = (Compare) request.params();
            boolean same = comparison != null && request.cut().equals(comparison.later) && cuts.other().equals(comparison.earlier);
            compareSelection(same ? comparison.source : request.cut(), request.bounds(), original.first(),
                same ? comparison.from : FIRST, same ? comparison.until : LATEST);
            return;
        }
        var times = new Moment[]{Moment.time(original.from(), FIRST), Moment.time(original.until(), LATEST)};
        UUID[] actor = {original.actorId()};
        Integer[] action = {original.action()}, cause = {original.cause()};
        var events = new RecordedEvents(request.cut(), request.bounds(), original.first());
        show(() -> {
            notice(request.action() == Action.TRANSFERS ? "Transfer Filters" : "History Filters", area(request.bounds()));
            playerField("Player", actor[0], true, value -> actor[0] = value);
            momentField("From", times, 0, events, new Moment("All Earlier Times", 0, Long.MIN_VALUE));
            momentField("Until", times, 1, events, new Moment("All Later Times", 0, Long.MAX_VALUE));
            if (request.action() != Action.TRANSFERS) {
                List<Integer> actions = supports(Action.TRANSFERS) || Integer.valueOf(Retrace.ITEM_TRANSFER).equals(action[0])
                    ? List.of(0, Retrace.BLOCK_CHANGE, Retrace.ITEM_TRANSFER, Retrace.COVERAGE_GAP)
                    : List.of(0, Retrace.BLOCK_CHANGE, Retrace.COVERAGE_GAP);
                dropdown("Action", actions, action[0] == null ? 0 : action[0], option -> option == 0 ? "Any Action" : Retrace.actionName(option),
                    option -> action[0] = option == 0 ? null : option);
            }
            dropdown("Cause", List.of(-1, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10), cause[0] == null ? -1 : cause[0],
                option -> option == -1 ? "Any Cause" : Retrace.causeName(option), option -> cause[0] = option == -1 ? null : option);
            submit("Show Changes", () -> {
                if (times[0].time > times[1].time) {
                    new Notification("Choose An Earlier Start", Notification.Type.ERROR);
                    return;
                }
                long legacyActor = actor[0] == null && original.actorId() == null ? original.actor() : 0;
                Filter selection = new Filter(original.first(), times[0].time, times[1].time, legacyActor,
                    action[0], cause[0], original.transfer(), actor[0]);
                load(new Request(request.action(), request.cut(), request.bounds(), 0, PAGE_SIZE, selection));
            }, false);
        });
    }

    private record Moment(String label, long sequence, long time) {
        private static Moment time(long value, Moment fallback) {
            return value == fallback.time ? fallback : new Moment(when(value), 0, value);
        }
    }

    private static final Moment FIRST = new Moment("First Recording", 0, Long.MIN_VALUE);
    private static final Moment LATEST = new Moment("Latest Recording", 0, Long.MAX_VALUE);

    private void compareSelection(Cut cut, Bounds bounds, long first, Moment from, Moment until) {
        Moment[] times = {from, until};
        var events = new RecordedEvents(cut, bounds, first);
        show(() -> {
            notice("Compare Times", cut.dimension() + " · " + area(bounds));
            momentField("Earlier", times, 0, events, FIRST);
            momentField("Later", times, 1, events, LATEST);
            submit("Compare", () -> compare(events, times[0], times[1]), false);
        });
    }

    private void momentField(String label, Moment[] times, int index, RecordedEvents events, Moment fallback) {
        String title = times[index].time == fallback.time ? fallback.label : times[index].label;
        formField(label, "", button(title, () -> {
            remember(rows.getCurrentScrollOffset());
            var picker = new EventPicker(label, events, fallback, chosen -> times[index] = chosen);
            showPage(picker);
            picker.fetch(List.of(0L));
        }));
    }

    private void compare(RecordedEvents events, Moment from, Moment until) {
        if (from.time > until.time || from.sequence > 0 && until.sequence > 0 && from.sequence >= until.sequence
                || events.cut.sequence() == 0) {
            new Notification("Choose An Earlier And A Later Recording", Notification.Type.ERROR);
            return;
        }
        resolveMoment(events, from, earlier -> resolveMoment(events, until, later -> {
            if (earlier.sequence() >= later.sequence()) {
                paint(surface);
                new Notification("Choose Changes Recorded At Different Times", Notification.Type.ERROR);
                return;
            }
            Filter range = new Filter(events.first, from.time, until.time, 0, null, null, null);
            comparison = new Comparison(events.cut, earlier, later, range, from, until);
            load(new Request(Action.COMPARE, later, events.bounds, 0, PAGE_SIZE, new Compare(earlier)));
        }));
    }

    private void resolveMoment(RecordedEvents events, Moment moment, Consumer<Cut> done) {
        if (moment.time == Long.MAX_VALUE) {
            done.accept(events.cut);
            return;
        }
        long sequence = moment.time == Long.MIN_VALUE ? Math.max(1, events.first) : moment.sequence;
        resolve(events.cut, events.bounds, sequence, moment.time, done);
    }

    private void resolve(Cut cut, Bounds bounds, long sequence, long time, Consumer<Cut> done) {
        Filter selector = new Filter(sequence, Long.MIN_VALUE, time, 0, null, null, null);
        send(new Request(Action.RESOLVE, cut, bounds, 0, 1, selector), reply -> {
            if (reply.entries().size() == 1 && reply.entries().getFirst() instanceof Dimension dimension) done.accept(dimension.cut());
            else {
                paint(surface);
                new Notification("No Recorded History At That Time", Notification.Type.ERROR);
            }
        });
    }

    private static final class RecordedEvents {
        final Cut cut;
        final Bounds bounds;
        final long first;
        final Map<Long, Reply> pages = new LinkedHashMap<>();

        RecordedEvents(Cut cut, Bounds bounds, long first) {
            this.cut = cut;
            this.bounds = bounds;
            this.first = first;
        }

        void store(long cursor, Reply reply) {
            if (pages.size() == 8) pages.remove(pages.keySet().iterator().next());
            pages.put(cursor, reply);
        }
    }

    static List<Entry> playerEvents(Reply reply) {
        if (reply.action() == Action.PLAYER_ACTIVITY) return reply.entries();
        return reply.entries().stream()
            .filter(entry -> entry instanceof Change change && change.actorId() != null && !change.actorId().equals(reply.cut().authority())
                && change.coverage() == Coverage.COMPLETE && (change.action() == Retrace.BLOCK_CHANGE || change.action() == Retrace.ITEM_TRANSFER)).toList();
    }

    private final class EventPicker implements Runnable {
        private final String label;
        private final RecordedEvents events;
        private final Moment fallback;
        private final Consumer<Moment> select;
        private List<Long> cursors = List.of(0L);
        private AnimatedButton newer;
        private AnimatedButton older;
        private VirtualizedListWidget list;
        private TextInputWidget search;
        private IconButton status;
        private Reply page;
        private List<EventRow> choices = List.of();
        private boolean loading;

        private record EventRow(Change change, String key, String terms) {}

        EventPicker(String label, RecordedEvents events, Moment fallback, Consumer<Moment> select) {
            this.label = label;
            this.events = events;
            this.fallback = fallback;
            this.select = select;
        }

        @Override public void run() {
            notice(label, "");
            toolbar(button(fallback.label, () -> choose(fallback)));
            newer = button("Newer", () -> fetch(cursors.subList(0, cursors.size() - 1)));
            older = button("Older", () -> {
                var previous = new ArrayList<>(cursors);
                previous.add(page.next());
                fetch(previous);
            });
            toolbar(newer, older);
            list = new VirtualizedListWidget(29, 3, 2, rows.scrollController());
            search = new TextInputWidget.Builder().placeholder("Search Recorded Changes").maxLength(100)
                .entranceAnimation(false).onChange(this::filter).build();
            rows.addWidget(search);
            status = new IconButton.Builder().label("Loading Recorded Changes").size(18, 19).autoWidthOnTextChange(true)
                .animateElevation(false).enableHoverColors(false).entranceAnimation(false).build();
            rows.addWidget(status);
            rows.addWidget(list);
            loadChoices();
            updateButtons();
            filter("");
        }

        void fetch(List<Long> path) {
            loading = true;
            updateButtons();
            filter(search.getText());
            long cursor = path.getLast();
            Reply cached = events.pages.get(cursor);
            if (cached != null) {
                display(cached, path);
                return;
            }
            readEvents(path, cursor, 0);
        }

        private void readEvents(List<Long> path, long cursor, int skipped) {
            Action action = supports(Action.PLAYER_ACTIVITY) ? Action.PLAYER_ACTIVITY : supports(Action.ACTIVITY) ? Action.ACTIVITY : Action.INSPECT;
            flow.retrace(new Request(action, events.cut, events.bounds, cursor, PAGE_SIZE, defaultFilter(events.first)))
                .whenComplete((reply, failure) -> ScreenManager.getInstance().execute(() -> {
                    if (surface != this || !admitted()) return;
                    if (failure != null || reply.status() != Status.OK) {
                        loading = false;
                        updateButtons();
                        status.setMessage("Could Not Load Recorded Changes");
                        new Notification("Could Not Load Recorded Changes", Notification.Type.ERROR);
                        return;
                    }
                    if (reply.next() != 0 && skipped < 12 && playerEvents(reply).isEmpty()) {
                        readEvents(path, reply.next(), skipped + 1);
                        return;
                    }
                    events.store(path.getLast(), reply);
                    display(reply, path);
                }));
        }

        private void display(Reply reply, List<Long> path) {
            page = reply;
            cursors = List.copyOf(path);
            loading = false;
            list.removeItems(choices.stream().map(EventRow::key).toList());
            loadChoices();
            filter(search.getText());
            updateButtons();
        }

        private void updateButtons() {
            boolean recentFirst = supports(Action.PLAYER_ACTIVITY) || supports(Action.ACTIVITY);
            newer.setMessage(recentFirst ? "Newer" : "Previous");
            older.setMessage(recentFirst ? "Older" : "Next");
            newer.setActive(!loading && cursors.size() > 1);
            older.setActive(!loading && page != null && page.next() != 0);
        }

        private void filter(String query) {
            String text = query.strip().toLowerCase(Locale.ROOT);
            boolean any = false;
            for (EventRow choice : choices) {
                boolean matches = choice.terms.contains(text);
                any |= matches;
                list.setItemVisible(choice.key, matches);
            }
            status.setMessage(loading ? "Loading Recorded Changes" : any ? "" : "No Matching Changes On This Page");
            status.setVisible(loading || !any);
        }

        private void loadChoices() {
            choices = page == null ? List.of() : playerEvents(page).stream().map(entry -> (Change) entry)
                .map(change -> new EventRow(change, Long.toString(change.sequence()), eventText(change).toLowerCase(Locale.ROOT))).toList();
            list.appendItems(choices.stream().map(choice -> new VirtualizedListWidget.RetainedItem(choice.key, choice.change.sequence(),
                29, () -> eventRow(choice.change), widget -> {})).toList());
        }

        private String eventText(Change change) {
            return headline(change) + " " + when(change.time()) + " " + actorName(change.actorId(), "")
                + " " + coords(change.x(), change.y(), change.z());
        }

        private AnimatedWidget eventRow(Change change) {
            String detail = when(change.time());
            String actor = actorName(change.actorId(), "");
            if (!actor.isBlank()) detail += " · " + actor;
            var model = HistoryItemIcon.resolve(flow.getServerId(), changeModel(change));
            var row = new MountableButtonWidget.Builder(headline(change)).description(detail)
                .entranceAnimation(false).richText(false).onClick(() ->
                    choose(new Moment(when(change.time()), change.sequence(), change.time())));
            if (model != null) row.addWidget(HistoryItemIcon.framed(model));
            var widget = row.build();
            widget.setHeight(29);
            widget.setHint(eventText(change));
            return widget;
        }

        private void choose(Moment moment) {
            if (!admitted() || surface != this) return;
            select.accept(moment);
            back();
        }
    }

    private record PlayerChoice(UUID id, String label) {}

    private List<PlayerChoice> roster(UUID selected) {
        var names = new LinkedHashMap<UUID, String>();
        String server = flow.getServerId();
        var roster = manager.getPlayerRoster(server);
        var dossiers = roster == null ? manager.getOnlinePlayersForServer(server) : roster.getDossiers();
        for (var player : dossiers) {
            if (player == null || player.getPlayerId() == null || player.getPlayerName() == null || player.getPlayerName().isBlank()) continue;
            try { names.put(UUID.fromString(player.getPlayerId()), player.getPlayerName()); }
            catch (IllegalArgumentException invalid) {}
        }
        if (view != null) {
            for (Entry entry : view.reply.entries()) {
                if (entry instanceof Change change && change.actorId() != null) {
                    names.putIfAbsent(change.actorId(), actorName(change.actorId(), "Recorded Player"));
                }
            }
        }
        if (selected != null) names.putIfAbsent(selected, actorName(selected, "Recorded Player"));
        return names.entrySet().stream().map(entry -> new PlayerChoice(entry.getKey(), entry.getValue()))
            .sorted(Comparator.comparing(PlayerChoice::label, String.CASE_INSENSITIVE_ORDER).thenComparing(PlayerChoice::id)).toList();
    }

    private void playerField(String label, UUID value, boolean all, Consumer<UUID> selected) {
        AnimatedButton[] anchor = new AnimatedButton[1];
        String title = value == null ? all ? "All Players" : "Choose A Player" : actorName(value, "Recorded Player");
        anchor[0] = button(title, () -> {
            var options = new ItemSelectorWidget.Builder(owner).size(245, 220).entryHeight(22).searchPlaceholder("Search Players")
                .emptyMessage("No Matching Players").onClose(this::removePicker);
            if (all) options.addItem("All Players", () -> {
                selected.accept(null);
                anchor[0].setMessage("All Players");
            });
            for (PlayerChoice choice : roster(value)) {
                var face = new PlayerHeadButton(choice.label, List.of(), () -> {
                    if (picker == null || !admitted()) return;
                    picker.hide();
                    selected.accept(choice.id);
                    anchor[0].setMessage(choice.label);
                });
                face.setHead(choice.label, choice.id);
                face.setHeight(22);
                options.addCustomEntry(face, choice.label);
            }
            if (picker != null) picker.hide();
            picker = options.build();
            owner.addDrawableChild(picker);
            picker.show(anchor[0].getX(), anchor[0].getY() + anchor[0].getHeight());
        });
        formField(label, "", anchor[0]);
    }

    private void removePicker() {
        if (picker == null) return;
        owner.remove(picker);
        picker = null;
    }

    private String actorName(UUID id, String fallback) {
        String name = owner.knownName(id);
        return name.isBlank() ? fallback : name;
    }

    static MinecraftRenderItem changeModel(Change change) {
        if (change.item() != null) return MinecraftGameItems.of(change.item().identity(), change.item().amount());
        if (change.action() != Retrace.BLOCK_CHANGE) return null;
        if (change.cause() == 2) return blockModel(material(change.before()));
        var after = blockModel(material(change.after()));
        return after == null ? blockModel(material(change.before())) : after;
    }

    private static MinecraftRenderItem blockModel(String id) {
        return switch (id) {
            case "minecraft:air", "minecraft:cave_air", "minecraft:void_air", "air", "cave_air", "void_air" -> null;
            default -> MinecraftGameItems.of(id, 1);
        };
    }

    private void change(Change change) {
        Cut source = view.request.cut();
        String actor = actorName(change.actorId(), "Unknown Actor");
        String summary = summary(change, source, id -> actorName(id, ""));
        String detail = summary.isBlank() ? actor + " • " + coords(change.x(), change.y(), change.z()) : summary;
        MinecraftRenderItem model = HistoryItemIcon.resolve(flow.getServerId(), changeModel(change));
        rows.addWidget(itemCard(headline(change), detail, model, change.action() == Retrace.COVERAGE_GAP ? "info.png" : null, () -> {
            if (!admitted()) return;
            owner.locate(change.x(), change.z());
            evidence(source, change);
        }));
    }

    void evidence(Cut source, Change change) {
        if (!admitted() || busy) return;
        var evidence = new Evidence(source, change);
        openPage(evidence);
        evidence.loadComponents();
    }

    private final class Evidence implements Runnable {
        private final Cut source;
        private final Change change;
        private final BlockState before;
        private final BlockState after;
        private final TransferEnd from;
        private final TransferEnd to;
        private final MinecraftRenderItem baseItem;
        private final Runnable technical = this::technicalTransfer;
        private final SlotCounts counts;
        private TransferItem recordedItem;
        private HistoryTransferSlot.Material fromBlock;
        private HistoryTransferSlot.Material toBlock;

        private Evidence(Cut source, Change change) {
            this.source = source;
            this.change = change;
            ItemTransfer item = change.item();
            before = item == null ? blockState(change.before()) : null;
            after = item == null ? blockState(change.after()) : null;
            from = item == null ? null : transferEnd(item.source(), item.sourceSlot());
            to = item == null ? null : transferEnd(item.destination(), item.destinationSlot());
            baseItem = item == null ? null : MinecraftGameItems.of(item.identity(), item.amount());
            counts = item == null ? null : SlotCounts.read(change.before(), change.after());
        }

        @Override public void run() {
            if (change.item() != null) {
                transfer();
                return;
            }
            notice(headline(change), source.dimension() + " • " + coords(change.x(), change.y(), change.z()) + "\n" + when(change.time()));
            if (change.action() != Retrace.COVERAGE_GAP) blockEvidence(before, after);
            actorCard();
            linkedEvidence();
            tool("Record Details", "info.png", () -> openPage(() -> {
                field("Record", recordFacts());
                field("Before", change.before());
                field("After", change.after());
            }));
        }

        private void transfer() {
            ItemTransfer item = change.item();
            MinecraftRenderItem model = HistoryItemIcon.resolve(flow.getServerId(), recordedItem == null ? baseItem : recordedItem.icon);
            String itemName = blockName(item.identity());
            String customName = model == null || model.name() == null ? "" : itemText(model.name());
            String label = item.amount() + " × " + (customName.isBlank() ? itemName : customName);
            String enchantments = recordedItem == null ? "" : String.join(" · ", recordedItem.enchantments);
            var title = itemCard(label, "", model, null, null);
            title.setHint(enchantments.isBlank() ? label : label + "\n" + String.join("\n", recordedItem.enchantments));
            rows.addWidget(title);
            actorCard();
            rows.addWidget(new WrappedText(when(change.time()), null));
            Function<UUID, String> names = id -> actorName(id, "");
            renderTransferEnd("From", from, fromBlock, names, model, counts == null ? -1 : counts.fromBefore, counts == null ? -1 : counts.fromAfter);
            renderTransferEnd("To", to, toBlock, names, model, counts == null ? -1 : counts.toBefore, counts == null ? -1 : counts.toAfter);
            if (!enchantments.isBlank()) rows.addWidget(new WrappedText(enchantments, null));
            if (canPreviewTransfer()) tool("Preview Transfer Rollback", "Rewind.png", this::previewTransfer);
            linkedEvidence();
            tool("Record Details", "info.png", () -> openPage(technical));
        }

        private void actorCard() {
            UUID id = change.actorId();
            if (id == null) return;
            String name = actorName(id, "");
            var face = new PlayerHeadButton(name.isBlank() ? "Unknown Player" : name, List.of(), () -> {
                if (!busy && admitted()) owner.openPlayer(change);
            });
            face.setHead(name, id);
            face.setHint("Open Player");
            face.setHeight(22);
            rows.addWidget(face);
        }

        private void renderTransferEnd(String direction, TransferEnd end, HistoryTransferSlot.Material type, Function<UUID, String> names,
                                       MinecraftRenderItem item, int before, int after) {
            String count = before < 0 || after < 0 ? "" : " · " + before + " → " + after;
            if (type == null) rows.addWidget(new WrappedText(direction + "  " + end.describe(source, names, true) + count, null));
            else {
                String world = end.world == source.incarnation() ? source.dimension() + " · " : "";
                String detail = world + coords(end.x, end.y, end.z) + " · " + type.slotName(end.slot) + count;
                var location = itemCard(direction + "  " + blockName(type.id()), detail, blockModel(type.id()), null, null);
                location.setHint(detail);
                rows.addWidget(location);
            }
            var preview = type == null || item == null || after < 0 ? null : HistoryTransferSlot.create(type, end.slot, item, after);
            if (preview != null) rows.addWidget(preview);
        }

        private boolean canPreviewTransfer() {
            UUID actor = change.actorId();
            return actor != null && change.cause() == 9 && change.transfer() != 0 && change.coverage() == Coverage.COMPLETE
                && supports(Action.PREVIEW) && supports(Action.TRANSFERS)
                && (actor.equals(from.player) && to.world != null || actor.equals(to.player) && from.world != null)
                && manager.pendingRepair(flow.getServerId()) == null
                && (view == null || view.request.action() != Action.PREVIEW);
        }

        private void previewTransfer() {
            repairOrigin = null;
            Filter filter = new Filter(change.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, 0,
                Retrace.ITEM_TRANSFER, change.cause(), change.transfer(), change.actorId());
            Bounds point = new Bounds(change.x(), change.y(), change.z(), change.x(), change.y(), change.z());
            load(new Request(Action.PREVIEW, source, point, 0, Retrace.MAX_ENTRIES, filter));
        }

        private record EvidenceAction(String label, String hint, String icon, Runnable open) {}

        private void linkedEvidence() {
            var actions = new ArrayList<EvidenceAction>();
            if (change.action() != Retrace.COVERAGE_GAP) {
                if (supports(Action.RESOLVE) && supports(Action.SURFACE)) {
                    actions.add(new EvidenceAction("Map", "Map At Change", "map.png", () -> owner.at(change, source, false)));
                }
                if (supports(Action.RESOLVE) && supports(Action.SECTION)) {
                    actions.add(new EvidenceAction("3D View", "View This Change In 3D", "block.png", () -> owner.at(change, source, true)));
                }
                if (change.actorId() != null && ReplayScreen.canFind(flow)) {
                    actions.add(new EvidenceAction("Replay", "Replay At Change", "video.png", () -> owner.replay(change, source)));
                }
                if (supports(Action.INSPECT)) actions.add(new EvidenceAction("History", "History At This Block", "history.png", () -> {
                    Bounds point = new Bounds(change.x(), change.y(), change.z(), change.x(), change.y(), change.z());
                    load(new Request(Action.INSPECT, source, point, 0, PAGE_SIZE, defaultFilter(0)));
                }));
            }
            for (int i = 0; i < actions.size(); i += 3) {
                var row = new TitledRowWidget.Builder().gap(4);
                for (EvidenceAction action : actions.subList(i, Math.min(i + 3, actions.size()))) {
                    row.addWidget(new IconButton.Builder().label(action.label).hint(action.hint).imagePath(action.icon)
                        .size(20, 20).autoWidthOnTextChange(true).entranceAnimation(false).onClick(() -> {
                            if (!busy && admitted()) action.open.run();
                        }).build());
                }
                rows.addWidget(row.build());
            }
        }

        private String recordFacts() {
            var facts = new ArrayList<String>();
            facts.add(Retrace.actionName(change.action()) + " • " + Retrace.causeName(change.cause()));
            if (!change.confidence().isBlank()) facts.add("Attribution  " + words(change.confidence()));
            facts.add("Coverage  " + words(change.coverage().name()));
            if (change.impact() != null) {
                var impact = change.impact();
                facts.add((impact.supported() ? "Repair Supported" : impact.reason()) + " • Cost " + impact.cost());
                facts.add("Repair Group  " + impact.group());
            }
            if (change.actorId() != null) facts.add("Player UUID  " + change.actorId());
            facts.add("Recorded Sequence  " + change.sequence() + " • World Tick  " + change.tick());
            return String.join("\n", facts);
        }

        private void technicalTransfer() {
            ItemTransfer item = change.item();
            notice("Record Details", "");
            String endpoints = "Source  " + item.source() + " • Slot Index " + item.sourceSlot()
                + "\nDestination  " + item.destination() + " • Slot Index " + item.destinationSlot();
            field("Transfer", (change.transfer() == 0 ? "" : "Transfer ID  " + change.transfer() + "\n") + endpoints
                + "\nBefore  " + change.before() + "\nAfter  " + change.after());
            field("Record", recordFacts());
            field("Item Components", recordedItem == null ? "Reading Recorded Components" : recordedItem.components);
            tool("Copy Recorded Item Data", "clipboard.png", () -> copy(item.components()));
        }

        private void loadComponents() {
            ItemTransfer item = change.item();
            if (item == null) return;
            Async.supplyAsync(() -> itemComponents(item)).whenComplete((result, failure) ->
                ScreenManager.getInstance().execute(() -> {
                    if (!admitted()) return;
                    recordedItem = failure == null ? result
                        : new TransferItem(baseItem, List.of(), "Could Not Read The Recorded Item Components");
                    refresh();
                }));
            loadContainerTypes();
        }

        private void loadContainerTypes() {
            if (!supports(Action.RESOLVE) || !supports(Action.SECTION) || !from.inWorld(source) && !to.inWorld(source)) return;
            Bounds point = new Bounds(change.x(), change.y(), change.z(), change.x(), change.y(), change.z());
            Filter sequence = new Filter(change.sequence(), Long.MIN_VALUE, Long.MAX_VALUE, 0, null, null, null);
            flow.retrace(new Request(Action.RESOLVE, source, point, 0, 1, sequence)).whenComplete((reply, failure) ->
                ScreenManager.getInstance().execute(() -> {
                    if (!admitted() || failure != null || reply.status() != Status.OK || reply.entries().isEmpty()
                            || !(reply.entries().getFirst() instanceof Dimension moment)) return;
                    var sections = new LinkedHashMap<Section, Async<RetraceSection>>();
                    readContainer(sections, moment.cut(), from, material -> fromBlock = material);
                    readContainer(sections, moment.cut(), to, material -> toBlock = material);
                }));
        }

        private record Section(int x, int y, int z) {}

        private void readContainer(Map<Section, Async<RetraceSection>> sections, Cut at, TransferEnd end,
                                   Consumer<HistoryTransferSlot.Material> publish) {
            if (!end.inWorld(at)) return;
            Section key = new Section(end.x >> 4, end.y >> 4, end.z >> 4);
            sections.computeIfAbsent(key, cell -> new RetraceProjection(flow, at, Action.SECTION, cell.x, cell.y, cell.z,
                RetraceScreen.this::admitted).section()).whenComplete((section, failure) -> {
                    if (failure != null || section == null) return;
                    int index = (end.y & 15) << 8 | (end.z & 15) << 4 | end.x & 15;
                    var material = HistoryTransferSlot.Material.read(section.block(index));
                    if (material == null) return;
                    ScreenManager.getInstance().execute(() -> {
                        if (!admitted()) return;
                        publish.accept(material);
                        refresh();
                    });
                });
        }

        private void refresh() {
            if ((surface == this || surface == technical) && !busy) {
                float offset = rows.getCurrentScrollOffset();
                paint(surface);
                rows.setScrollOffset(offset);
            }
        }
    }

    private void blockEvidence(BlockState before, BlockState after) {
        var sides = new TitledRowWidget.Builder().gap(4).minFieldWidth(150)
            .addField("Before", blockPreview(before)).addField("After", blockPreview(after));
        rows.addWidget(sides.build());
        if (before.sign != null || after.sign != null) {
            if (before.sign != null) {
                field("Front Before", faceText(before.sign.front));
                field("Back Before", faceText(before.sign.back));
            }
            if (after.sign != null) {
                field("Front After", faceText(after.sign.front));
                field("Back After", faceText(after.sign.back));
            }
            return;
        }
        for (String key : keys(before.properties, after.properties)) {
            String old = before.properties.get(key);
            String next = after.properties.get(key);
            if (!Objects.equals(old, next)) field(key, transition(old, next));
        }
    }

    private MountableButtonWidget blockPreview(BlockState state) {
        var preview = itemCard(state.name, "", HistoryItemIcon.resolve(flow.getServerId(), blockModel(state.material)), null, null);
        preview.setHint(state.name);
        return preview;
    }

    private record Face(List<String> lines, String color, boolean glowing) {}
    private record Sign(Face front, Face back) {}
    private record BlockState(String name, String material, Map<String, String> properties, Sign sign) {}

    private record TransferEnd(UUID player, Long world, int x, int y, int z, int slot) {
        private boolean inWorld(Cut cut) {
            return world != null && world == cut.incarnation();
        }

        private String describe(Cut cut, Function<UUID, String> names, boolean detailed) {
            if (player != null) {
                String name = names.apply(player);
                String inventory = name == null || name.isBlank() ? "Player Inventory" : name + "’s Inventory";
                if (!detailed || slot < 0) return inventory;
                if (slot < 9) return inventory + " · Hotbar Slot " + (slot + 1);
                if (slot < 36) return inventory + " · Main Slot " + (slot - 8);
                return inventory + " · Slot " + ((long) slot + 1);
            }
            if (world == null) return "Unknown Inventory";
            String position = coords(x, y, z);
            if (!detailed) return "Container (" + position + ")";
            String location = world == cut.incarnation() ? cut.dimension() + " · " + position : position;
            return "Container · " + location + (slot >= 0 ? " · Slot " + ((long) slot + 1) : "");
        }
    }

    private record SlotCounts(int fromBefore, int toBefore, int fromAfter, int toAfter) {
        private static SlotCounts read(String before, String after) {
            if (!before.startsWith("slots:") || !after.startsWith("slots:")) return null;
            String[] from = before.substring(6).split(",", -1);
            String[] to = after.substring(6).split(",", -1);
            if (from.length != 2 || to.length != 2) return null;
            try {
                return new SlotCounts(Integer.parseInt(from[0]), Integer.parseInt(from[1]), Integer.parseInt(to[0]), Integer.parseInt(to[1]));
            } catch (NumberFormatException invalid) {
                return null;
            }
        }
    }

    private static TransferEnd transferEnd(String key, int slot) {
        String[] parts = key.split(":", -1);
        try {
            if (parts.length == 2 && parts[0].equals("player")) {
                return new TransferEnd(UUID.fromString(parts[1]), null, 0, 0, 0, slot);
            }
            if (parts.length == 5 && parts[0].equals("block")) {
                return new TransferEnd(null, Long.parseLong(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]),
                    Integer.parseInt(parts[4]), slot);
            }
        } catch (IllegalArgumentException invalid) {
        }
        return new TransferEnd(null, null, 0, 0, 0, slot);
    }

    static String transferLocation(Change change, Cut cut, boolean source, Function<UUID, String> names) {
        var item = change.item();
        TransferEnd end = source ? transferEnd(item.source(), item.sourceSlot()) : transferEnd(item.destination(), item.destinationSlot());
        return end.describe(cut, names, true);
    }

    static String summary(Change change, Cut cut, Function<UUID, String> names) {
        ItemTransfer item = change.item();
        if (item != null) return transferEnd(item.source(), item.sourceSlot()).describe(cut, names, false)
            + " → " + transferEnd(item.destination(), item.destinationSlot()).describe(cut, names, false);
        if (change.action() != Retrace.BLOCK_CHANGE || change.before().equals(change.after())) return "";
        BlockState before = blockState(change.before());
        BlockState after = blockState(change.after());
        if (before.sign != null && after.sign != null) {
            String front = faceDiff("Front", before.sign.front, after.sign.front);
            String back = faceDiff("Back", before.sign.back, after.sign.back);
            return front.isBlank() ? back : back.isBlank() ? front : front + " • " + back;
        }
        if (before.sign != null || after.sign != null) {
            Sign sign = after.sign == null ? before.sign : after.sign;
            return Stream.concat(sign.front.lines.stream(), sign.back.lines.stream())
                .filter(line -> !line.isBlank()).findFirst().orElse("");
        }
        if (!before.name.equals(after.name)) return "";
        for (String key : keys(before.properties, after.properties)) {
            String old = before.properties.get(key);
            String next = after.properties.get(key);
            if (!Objects.equals(old, next)) return key + "  " + transition(old, next);
        }
        return "";
    }

    static String headline(Change change) {
        if (change.action() == Retrace.COVERAGE_GAP) return "Recording Gap";
        if (change.item() != null) return "Moved " + change.item().amount() + " × " + blockName(change.item().identity());
        if (change.action() == Retrace.ITEM_TRANSFER) return "Item Transfer";
        String before = blockName(change.before());
        String after = blockName(change.after());
        if (change.cause() == 1) return "Placed " + after;
        if (change.cause() == 2) return "Broke " + before;
        if (before.equals("Sign") && after.equals("Sign")) return "Edited Sign";
        return before.equals(after) ? "Updated " + after : before + " → " + after;
    }

    static String blockName(String state) {
        if (state == null || state.isBlank()) return "Unknown Block";
        String id = material(state);
        if (id.startsWith("minecraft:")) id = id.substring("minecraft:".length());
        return words(id.replace(':', ' '));
    }

    static String material(String state) {
        int data = state.indexOf(" {");
        String id = data < 0 ? state : state.substring(0, data);
        if (data >= 0) id = id.substring(id.lastIndexOf(' ') + 1);
        int properties = id.indexOf('[');
        return properties < 0 ? id : id.substring(0, properties);
    }

    private static BlockState blockState(String value) {
        String name = blockName(value);
        String material = material(value);
        int json = value.indexOf(" {");
        if (json >= 0) {
            try {
                JsonObject data = JsonTreeParser.parseStrict(value.substring(json + 1)).getAsJsonObject();
                if (name.equals("Sign") && data.has("front") && data.has("back")) {
                    return new BlockState(name, material, Map.of(), new Sign(face(data.getAsJsonObject("front")), face(data.getAsJsonObject("back"))));
                }
                var properties = new LinkedHashMap<String, String>();
                data.entrySet().forEach(entry -> properties.put(words(entry.getKey()), jsonText(entry.getValue())));
                return new BlockState(name, material, properties, null);
            } catch (RuntimeException invalid) {
                return new BlockState(name, material, Map.of("Recorded State", value), null);
            }
        }
        var properties = new LinkedHashMap<String, String>();
        int start = value.indexOf('[');
        if (start >= 0 && value.endsWith("]")) {
            for (String property : value.substring(start + 1, value.length() - 1).split(",")) {
                int equals = property.indexOf('=');
                if (equals > 0) properties.put(words(property.substring(0, equals)), property.substring(equals + 1));
            }
        }
        return new BlockState(name, material, properties, null);
    }

    private static Set<String> keys(Map<String, String> before, Map<String, String> after) {
        var keys = new LinkedHashSet<>(before.keySet());
        keys.addAll(after.keySet());
        return keys;
    }

    private static Face face(JsonObject data) {
        var lines = new ArrayList<String>();
        for (JsonElement line : data.getAsJsonArray("lines")) lines.add(line.getAsString());
        return new Face(List.copyOf(lines), data.get("color").getAsString(), data.get("glowing").getAsBoolean());
    }

    private static String faceText(Face face) {
        return face.lines.stream().map(RetraceScreen::shown).collect(Collectors.joining("\n"))
            + "\n" + words(face.color) + (face.glowing ? " • Glowing" : "");
    }

    private static String faceDiff(String side, Face before, Face after) {
        for (int i = 0; i < Math.max(before.lines.size(), after.lines.size()); i++) {
            String old = i < before.lines.size() ? before.lines.get(i) : "";
            String next = i < after.lines.size() ? after.lines.get(i) : "";
            if (!old.equals(next)) return side + " Line " + (i + 1) + "  " + transition(old, next);
        }
        if (!before.color.equals(after.color)) return side + " Color  " + transition(before.color, after.color);
        if (before.glowing != after.glowing) return side + " Glow  " + (after.glowing ? "Off → On" : "On → Off");
        return "";
    }

    private static String shown(String text) {
        return text.isBlank() ? "(Blank)" : text;
    }

    private static String transition(String before, String after) {
        return (before == null ? "(Absent)" : shown(before)) + " → " + (after == null ? "(Absent)" : shown(after));
    }

    private static String jsonText(JsonElement value) {
        if (value.isJsonNull()) return "";
        if (value.isJsonPrimitive()) return value.getAsString();
        if (value.isJsonArray()) {
            var text = new ArrayList<String>();
            for (JsonElement element : value.getAsJsonArray()) text.add(jsonText(element));
            return String.join("\n", text);
        }
        var text = new ArrayList<String>();
        value.getAsJsonObject().entrySet().forEach(entry -> text.add(words(entry.getKey()) + "  " + jsonText(entry.getValue())));
        return String.join("\n", text);
    }

    private record TransferItem(MinecraftRenderItem icon, List<String> enchantments, String components) {}

    private static TransferItem itemComponents(ItemTransfer item) {
        var fallback = new TransferItem(MinecraftGameItems.of(item.identity(), item.amount()), List.of(), "No Recorded Components");
        if (item.components().isBlank()) return fallback;
        byte[] bytes = Base64.getDecoder().decode(item.components());
        try (InputStream input = bytes.length > 1 && (bytes[0] & 255) == 31 && (bytes[1] & 255) == 139
                ? new GZIPInputStream(new ByteArrayInputStream(bytes)) : new ByteArrayInputStream(bytes)) {
            int limit = 1024 * 1024;
            byte[] data = input.readNBytes(limit + 1);
            if (data.length > limit) return new TransferItem(fallback.icon, List.of(), "Item Components Are Too Large To Display");
            NbtTag root = NbtDocument.read(new ByteArrayInputStream(data)).root();
            if (!(root instanceof NbtTag.Compound compound)) return fallback;
            for (NbtTag.Entry entry : compound.entries()) {
                if (!(entry.tag() instanceof NbtTag.Compound values)
                        || (!entry.name().equals("components") && !entry.name().equals("tag"))) continue;
                var contents = nbtMap(values);
                var tag = entry.name().equals("components") ? Map.<String, Object>of("components", contents) : contents;
                var enchantments = new LinkedHashMap<String, Integer>();
                for (String key : List.of("minecraft:enchantments", "minecraft:stored_enchantments", "enchantments",
                        "stored_enchantments", "Enchantments", "StoredEnchantments")) {
                    collectEnchantments(contents.get(key), enchantments);
                }
                List<String> labels = enchantments.entrySet().stream()
                    .map(level -> blockName(level.getKey()) + " " + enchantmentLevel(level.getValue())).toList();
                return new TransferItem(MinecraftGameItems.fromTag(item.identity(), item.amount(), tag), labels, nbtText(values, ""));
            }
            return fallback;
        } catch (IOException malformed) {
            return new TransferItem(fallback.icon, List.of(), "Could Not Read The Recorded Item Components");
        }
    }

    private static void collectEnchantments(Object value, Map<String, Integer> enchantments) {
        if (value instanceof Map<?, ?> map) {
            Map<?, ?> levels = map.get("levels") instanceof Map<?, ?> wrapped ? wrapped : map;
            levels.forEach((key, level) -> {
                if (!"show_in_tooltip".equals(key) && level instanceof Number number && number.intValue() > 0) {
                    enchantments.put(String.valueOf(key), number.intValue());
                }
            });
        } else if (value instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> level && level.get("id") instanceof String id
                        && level.get("lvl") instanceof Number number && number.intValue() > 0) enchantments.put(id, number.intValue());
            }
        }
    }

    private static String enchantmentLevel(int level) {
        return level <= 10 ? List.of("", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X").get(level) : Integer.toString(level);
    }

    private static Map<String, Object> nbtMap(NbtTag.Compound values) {
        var map = new LinkedHashMap<String, Object>();
        values.entries().forEach(entry -> map.put(entry.name(), nbtValue(entry.tag())));
        return map;
    }

    private static Object nbtValue(NbtTag tag) {
        return switch (tag) {
            case NbtTag.Scalar scalar -> scalar.value();
            case NbtTag.Compound compound -> nbtMap(compound);
            case NbtTag.ListTag list -> list.elements().stream().map(RetraceScreen::nbtValue).toList();
            case NbtTag.ByteArray array -> array.values();
            case NbtTag.IntArray array -> array.values();
            case NbtTag.LongArray array -> array.values();
        };
    }

    private static String nbtText(NbtTag tag, String indent) {
        return switch (tag) {
            case NbtTag.Scalar scalar -> scalar.value() instanceof String value ? itemText(value) : String.valueOf(scalar.value());
            case NbtTag.Compound compound -> {
                var text = new ArrayList<String>();
                for (NbtTag.Entry entry : compound.entries()) {
                    String label = blockName(entry.name().replaceAll("([a-z])([A-Z])", "$1 $2"));
                    NbtTag child = entry.tag();
                    String value = nbtText(child, indent + "  ");
                    text.add(indent + label + (child instanceof NbtTag.Compound || child instanceof NbtTag.ListTag ? "\n" : "  ") + value);
                }
                yield text.isEmpty() ? indent + "None" : String.join("\n", text);
            }
            case NbtTag.ListTag list -> {
                var text = new ArrayList<String>();
                for (NbtTag child : list.elements()) {
                    String value = nbtText(child, indent + "  ");
                    text.add(indent + "• " + (child instanceof NbtTag.Compound || child instanceof NbtTag.ListTag ? "\n" : "") + value);
                }
                yield text.isEmpty() ? indent + "None" : String.join("\n", text);
            }
            case NbtTag.ByteArray array -> Arrays.toString(array.values());
            case NbtTag.IntArray array -> Arrays.toString(array.values());
            case NbtTag.LongArray array -> Arrays.toString(array.values());
        };
    }

    private static String itemText(String text) {
        String value = text.strip();
        if (value.startsWith("{") && (value.contains("\"text\"") || value.contains("\"translate\""))
                || value.startsWith("[") && value.contains("\"text\"") || value.startsWith("\"") && value.endsWith("\"")) {
            MinecraftTextComponent component = MinecraftTextComponents.fromJson(value);
            String plain = componentText(component);
            return plain.isBlank() ? text : plain;
        }
        return text;
    }

    private static String componentText(MinecraftTextComponent component) {
        StringBuilder text = new StringBuilder(Objects.toString(component.text(),
            Objects.toString(component.fallback(), Objects.toString(component.translate(), ""))));
        for (MinecraftTextComponent part : component.with()) text.append(' ').append(componentText(part));
        for (MinecraftTextComponent part : component.extra()) text.append(componentText(part));
        return text.toString();
    }

    static String when(long timestamp) {
        return TIME.format(Instant.ofEpochMilli(timestamp));
    }

    private static String dates(Filter filter) {
        boolean from = filter.from() != Long.MIN_VALUE;
        boolean until = filter.until() != Long.MAX_VALUE;
        if (from && until) return when(filter.from()) + " To " + when(filter.until());
        if (from) return "From " + when(filter.from());
        if (until) return "Until " + when(filter.until());
        return "All Recorded Times";
    }

    private String filterSummary(Filter filter) {
        var labels = new ArrayList<String>();
        if (filter.actorId() != null || filter.actor() != 0) labels.add(actorName(filter.actorId(), "Selected Player"));
        if (filter.action() != null) labels.add(Retrace.actionName(filter.action()));
        if (filter.cause() != null) labels.add(Retrace.causeName(filter.cause()));
        if (filter.transfer() != null) labels.add("Selected Transfer");
        if (filter.from() != Long.MIN_VALUE || filter.until() != Long.MAX_VALUE) labels.add(dates(filter));
        return String.join(" • ", labels);
    }

    private void repairReceipt(Receipt receipt) {
        Request current = view.request;
        Reply page = view.reply;
        boolean preview = current.action() == Action.PREVIEW;
        Action applied = current.action() == Action.RECEIPT ? settled : current.action();
        String label = preview ? "Repair Preview" : !receipt.applied() ? "Repair Receipt"
            : applied == Action.UNDO ? "Repair Undone" : applied == Action.REDO ? "Repair Redone" : "Repair Applied";
        String detail = locations(receipt.affected());
        if (receipt.conflicts() != 0) detail += " • " + receipt.conflicts() + " Conflicts";
        else if (preview) detail += " • No Conflicts";
        notice(label, detail);
        tool("Receipt Details", "info.png", () -> openPage(() -> {
            notice("Receipt Details", "");
            field("Operation ID", receipt.operation().toString());
            field("Revision", Long.toString(receipt.revision()));
        }));
        if (page.coverage() != Coverage.COMPLETE || receipt.conflicts() != 0 || page.next() != 0
                || current.after() != 0 || manager.pendingRepair(flow.getServerId()) != null) return;
        if (preview && receipt.affected() > 0) repairButton(Action.EXECUTE, receipt);
        else if (receipt.applied() && (current.action() == Action.UNDO || current.action() == Action.RECEIPT && settled == Action.UNDO)) {
            repairButton(Action.REDO, receipt);
        } else if (receipt.applied()) repairButton(Action.UNDO, receipt);
    }

    private void repairButton(Action action, Receipt receipt) {
        if (!supports(action)) return;
        View selection = view;
        String label = title(action);
        toolbar(button(label, () -> show(() -> {
            Request request = selection.request;
            notice(label, "");
            field("World", request.cut().dimension());
            field("Area", area(request.bounds()));
            if (request.params() instanceof Filter filter) {
                field("Recorded Times", dates(filter));
                if (filter.actorId() != null || filter.actor() != 0) field("Player", actorName(filter.actorId(), "Selected Player"));
                if (filter.action() != null) field("Action", Retrace.actionName(filter.action()));
                if (filter.cause() != null) field("Cause", Retrace.causeName(filter.cause()));
                if (filter.transfer() != null) field("Scope", "Selected Transfer");
            }
            field("Locations To Change", Integer.toString(receipt.affected()));
            submit("Confirm " + label, () -> {
                if (view != selection || busy || manager.pendingRepair(flow.getServerId()) != null) return;
                load(new Request(action, request.cut(), request.bounds(), 0, 1, new Repair(receipt.operation(), receipt.revision(), UUID.randomUUID())));
            }, true);
        })));
    }

    private static String locations(int count) {
        return count + (count == 1 ? " Location" : " Locations");
    }

    private String names(Iterable<UUID> ids) {
        var names = new ArrayList<String>();
        for (UUID id : ids) names.add(actorName(id, "Recorded Player"));
        return String.join(", ", names);
    }

    private void policy(Retrace.Policy p) {
        notice(p.enabled() ? "Automatic Capture On" : "Automatic Capture Off", p.seconds() + " Seconds • " + p.radius() + " Chunk Radius");
        field("Included Players", p.players().isEmpty() ? "None" : names(p.players()));
        field("Excluded Players", p.excluded().isEmpty() ? "None" : names(p.excluded()));
        field("Storage Limit", mebibytes(p.bytes()) + " MiB");
        if (!supports(Action.POLICY)) return;
        toolbar(button("Edit Capture", () -> {
            int[] radius = {p.radius()};
            String[] fields = {Integer.toString(p.seconds()), mebibytes(p.bytes())};
            var included = new LinkedHashSet<>(p.players());
            var excluded = new LinkedHashSet<>(p.excluded());
            boolean[] flags = {p.enabled(), p.rolling(), p.deaths(), p.reports(), p.markers()};
            String[] labels = {"Enabled", "Rolling Window", "On Death", "On Report", "Operator Markers"};
            Runnable edit = () -> {
                notice("Automatic Replay Capture", "");
                for (int i = 0; i < flags.length; i++) {
                    int index = i;
                    dropdown(labels[i], List.of(false, true), flags[i], value -> value ? "On" : "Off", value -> flags[index] = value);
                }
                policyPlayers("Included Players", "Choose Players To Record", included);
                policyPlayers("Excluded Players", "None", excluded);
                dropdown("Radius", List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10), radius[0],
                    value -> value == 0 ? "Current Chunk" : value == 1 ? "1 Chunk" : value + " Chunks", value -> radius[0] = value);
                limit("Duration In Seconds", 5, 3600, fields[0], v -> fields[0] = v);
                limit("Storage In MiB", 1, 2048, fields[1], v -> fields[1] = v);
                submit("Save", () -> {
                    if (flags[0] && included.isEmpty()) {
                        new Notification("Choose At Least One Player To Record", Notification.Type.ERROR);
                        return;
                    }
                    try {
                        int seconds = Integer.parseInt(fields[0]);
                        double size = Double.parseDouble(fields[1]);
                        if (!Double.isFinite(size) || size < 1 || size > 2048 || seconds < 5 || seconds > 3600) throw new IllegalArgumentException();
                        var next = new Retrace.Policy(flags[0], radius[0], seconds, Math.round(size * 1048576),
                            List.copyOf(included), List.copyOf(excluded), flags[1], flags[2], flags[3], flags[4]);
                        load(new Request(Action.POLICY, view.request.cut(), view.request.bounds(), 0, 1, next));
                    } catch (IllegalArgumentException invalid) {
                        new Notification("Check Capture Limits", Notification.Type.ERROR);
                    }
                }, false);
            };
            show(edit);
        }));
    }

    private static String mebibytes(long bytes) {
        return bytes % 1048576 == 0 ? Long.toString(bytes / 1048576) : Double.toString(bytes / 1048576.0);
    }

    private void limit(String label, int min, int max, String value, Consumer<String> changed) {
        var slider = new SliderWidget.Builder().min(min).max(max).step(1).size(100, 18).build();
        var number = new TextInputWidget.Builder().text(value).numericOnly(true).size(55, 18).entranceAnimation(false).onChange(text -> {
            changed.accept(text);
            try { slider.setValue(Double.parseDouble(text)); } catch (NumberFormatException ignored) {}
        }).build();
        try { slider.setValue(Double.parseDouble(value)); } catch (NumberFormatException ignored) { slider.setValue(min); }
        slider.onChange = () -> {
            String selected = Integer.toString((int) slider.getValue());
            number.setText(selected);
            changed.accept(selected);
        };
        var row = new RowWidget.Builder().padding(4).size(160, 18).addWidget(slider, number).build();
        row.setFixedWidth(number, () -> 55);
        formField(label, "", row);
    }

    private void policyPlayers(String title, String empty, Set<UUID> players) {
        notice(title, players.isEmpty() ? empty : names(players));
        playerField("Add Player", null, false, id -> {
            if (players.add(id)) paint(surface);
        });
        if (!players.isEmpty()) {
            List<PlayerChoice> choices = players.stream().map(id -> new PlayerChoice(id, actorName(id, "Recorded Player"))).toList();
            dropdown("Remove Player", choices, null, PlayerChoice::label, choice -> {
                if (choice == null) return;
                ScreenManager.getInstance().execute(() -> {
                    if (admitted() && editing && players.remove(choice.id)) paint(surface);
                });
            });
        }
    }

    private void marker(Dimension source) {
        UUID[] player = {null};
        String[] reason = {""};
        boolean[] report = {false};
        show(() -> {
            notice("Save Replay Clip", "");
            playerField("Player", player[0], false, id -> player[0] = id);
            input("Reason (Optional)", reason[0], text -> reason[0] = text.trim());
            dropdown("Trigger", List.of(false, true), report[0], v -> v ? "Report" : "Marker", v -> report[0] = v);
            submit("Save Clip", () -> {
                try {
                    if (player[0] == null) throw new IllegalArgumentException();
                    String label = reason[0].isBlank() ? "World History Clip" : reason[0];
                    var marker = new Retrace.Marker(player[0], (report[0] ? "Report: " : "Marker: ") + label);
                    load(new Request(Action.MARK, source.cut(), source.scope(), 0, 1, marker));
                } catch (IllegalArgumentException invalid) {
                    new Notification("Choose A Player To Record", Notification.Type.ERROR);
                }
            }, false);
        });
    }

    private void copy(String text) {
        ScreenManager.getInstance().getClipboardHandler().setClipboard(text);
        new Notification("Copied", Notification.Type.SUCCESS);
    }

    private boolean supports(Action action) {
        return access.contains(action);
    }

    private static String title(Action action) {
        return switch (action) {
            case DISCOVER -> "World History";
            case INSPECT -> "Block And Item History";
            case TRANSFERS -> "Item Transfers";
            case COMPARE -> "Compare Times";
            case RESOLVE -> "Find Recorded Time";
            case PREVIEW -> "Preview Repair";
            case EXECUTE -> "Apply Repair";
            case UNDO -> "Undo Repair";
            case REDO -> "Redo Repair";
            case RECEIPT -> "Check Repair";
            case POLICY, GET_POLICY -> "Replay Capture Settings";
            case MARK -> "Save Replay Clip";
            case CAPABILITIES -> "Available History Actions";
            default -> words(action.name());
        };
    }

    private static String words(String text) {
        StringBuilder label = new StringBuilder(text.length());
        for (String word : text.split("[_ ]+")) {
            if (word.isEmpty()) continue;
            if (!label.isEmpty()) label.append(' ');
            label.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1).toLowerCase(Locale.ROOT));
        }
        return label.toString();
    }

    private static String area(Bounds b) {
        if (b.minX() == b.maxX() && b.minZ() == b.maxZ() && b.minY() == b.maxY()) {
            return "Block " + coords(b.minX(), b.minY(), b.minZ());
        }
        if (b.minX() == b.maxX() && b.minZ() == b.maxZ()) {
            return "X " + b.minX() + " • Z " + b.minZ() + " • Y " + b.minY() + " To " + b.maxY();
        }
        return coords(b.minX(), b.minY(), b.minZ()) + " To " + coords(b.maxX(), b.maxY(), b.maxZ());
    }

    private static String coords(int x, int y, int z) {
        return x + " " + y + " " + z;
    }

    private static int midpoint(int min, int max) {
        return (int) (min + ((long) max - min) / 2);
    }

    private AnimatedButton button(String label, Runnable run) {
        return new AnimatedButton.Builder().label(label).hint(label).size(140, 20).entranceAnimation(false).onClick(() -> {
            if (!busy && admitted()) run.run();
        }).build();
    }

    private void toolbar(AnimatedButton... buttons) {
        rows.addWidget(new TitledRowWidget.Builder().gap(4).addWidget(buttons).build());
    }

    private void notice(String label, String detail) {
        card(label, "", null, null);
        if (!detail.isBlank()) rows.addWidget(new WrappedText(detail, null));
    }

    private void card(String label, String detail, String icon, Runnable run) {
        rows.addWidget(itemCard(label, detail, null, icon, run));
    }

    private MountableButtonWidget itemCard(String label, String detail, MinecraftRenderItem model, String icon, Runnable run) {
        var builder = new MountableButtonWidget.Builder(label).description(detail).iconPath(icon)
            .richText(false).entranceAnimation(false);
        if (model != null) builder.addWidget(HistoryItemIcon.framed(model));
        if (run != null) builder.onClick(run);
        var row = builder.build();
        row.setHeight(detail.isBlank() ? model == null ? 22 : 26 : 29);
        if (run == null) row.setClickableSurface(false);
        return row;
    }

    private void clearRows() {
        rows.clearWidgets();
        rows.resetScroll();
    }

    private void field(String label, String value) {
        String text = value.isBlank() ? "Unavailable" : value;
        rows.addWidget(new TitledRowWidget.Builder().title(label).padding(2).build());
        rows.addWidget(new WrappedText(text, value.isBlank() ? null : () -> copy(value)));
    }

    private void tool(String label, String icon, Runnable run) {
        rows.addWidget(new IconButton.Builder().label(label).imagePath(icon).hint(label).size(22, 22)
            .autoWidthOnTextChange(true).entranceAnimation(false).onClick(() -> {
                if (!busy && admitted()) run.run();
            }).build());
    }

    private void show(Runnable form) {
        if (!editing) remember(rows.getCurrentScrollOffset());
        surface = form;
        editing = true;
        paint(form);
    }

    private void formField(String label, String description, AnimatedWidget field) {
        rows.addWidget(new TitledRowWidget.Builder().padding(3).addField(label, description, field).build());
    }

    private void input(String label, String value, Consumer<String> changed) {
        input(label, "", value, changed);
    }

    private void input(String label, String description, String value, Consumer<String> changed) {
        formField(label, description, new TextInputWidget.Builder().text(value).placeholder(description).onChange(changed)
            .entranceAnimation(false).build());
    }

    private <T> void dropdown(String label, List<T> options, T selected, Function<T, String> display, Consumer<T> changed) {
        formField(label, "", new DropDownWidget.Builder<>(options).displayFunction(display).selectedItem(selected)
            .onSelectionChanged(changed).size(160, 20).entranceAnimation(false).build());
    }

    private void submit(String label, Runnable run, boolean destructive) {
        AnimatedButton button = button(label, run);
        button.setAccent(ThemeManager.getAccent(destructive ? "danger" : "nice"));
        toolbar(button);
    }

    private static final class WrappedText extends AnimatedButton {
        private static final int LINE_HEIGHT = ITextRenderer.fontHeight + 3;
        private final String text;
        private List<String> lines = List.of();
        private int wrapWidth;
        private long metrics = -1;

        private WrappedText(String text, Runnable copy) {
            super(0, 0, 160, 18, "");
            this.text = text;
            action = copy;
            transparent = copy == null;
            active = copy != null;
            animateElevation = false;
            entranceAnimationEnabled = false;
            setHint(copy == null ? "" : "Copy Value");
            wrap(getWidth());
        }

        @Override public void setWidth(int width) {
            super.setWidth(width);
            wrap(width);
        }

        private void wrap(int width) {
            int available = Math.max(1, width - 8);
            long revision = TextRenderer.metricsRevision();
            if (wrapWidth == available && metrics == revision) return;
            wrapWidth = available;
            metrics = revision;
            var result = new ArrayList<String>();
            for (String line : text.split("\\R", -1)) {
                int start = 0;
                int end = 0;
                int space = -1;
                while (end < line.length()) {
                    int next = end + Character.charCount(line.codePointAt(end));
                    if (end > start && tr.getWidth(line.substring(start, next)) > available) {
                        int split = space > start ? space : end;
                        result.add(line.substring(start, split));
                        start = split;
                        while (start < line.length() && line.charAt(start) == ' ') start++;
                        end = start;
                        space = -1;
                    } else {
                        if (line.charAt(end) == ' ') space = end;
                        end = next;
                    }
                }
                result.add(line.substring(start));
            }
            lines = List.copyOf(result);
            setHeight(lines.size() * LINE_HEIGHT + 5);
        }

        @Override protected void drawContent(IDrawContext context, int mouseX, int mouseY) {
            int y = getY() + 3;
            for (String line : lines) {
                context.drawText(line, getX() + 4, y, textColor, shadow);
                y += LINE_HEIGHT;
            }
        }
    }
}
