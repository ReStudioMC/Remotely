package redxax.oxy.remotely.ui.server;

import restudio.rebase.resource.ResourcePoolModels;
import restudio.rebase.storage.StorageBreakdownController;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.input.ReMouseButton;
import restudio.rescreen.platform.input.ReMouseEvent;
import restudio.rescreen.theme.Accent;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.ui.MouseCursor;
import restudio.rescreen.ui.widgets.ResourceBarWidget;
import restudio.rescreen.util.Identifier;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

final class ResourceAllocationBarWidget extends ResourceBarWidget implements StorageBreakdownController.StorageBar {
    private static final int DIVIDER_RADIUS = 7;
    private static final Identifier RAM_ICON = Identifier.image("textures/icons/ram.png");
    private static final Identifier CPU_ICON = Identifier.image("textures/icons/cpu.png");
    private static final Identifier DISK_ICON = Identifier.image("textures/icons/disk.png");

    record HoveredServer(String serverId, Accent accent) {}

    record StoragePart(String name, long bytes) {}

    private record Divider(ResourcePoolModels.Allocation left, ResourcePoolModels.Allocation right) {}

    private record DividerHit(Divider divider, double distance) {}

    private record ServerDrag(Divider divider, AmountDrag position) {}

    private final PoolAllocationEditor editor;
    private final PoolCreationPreview creation;
    private NetworkPoolBudget network;
    private BooleanSupplier editable = () -> true;
    private final PoolAllocationEditor.Resource resource;
    private List<StoragePart> storageParts;
    private BigInteger storageCapacity;
    private List<ResourcePoolModels.Allocation> allocations;
    private Set<String> editableServers = Set.of();
    private ResourcePoolController.PoolView accentView;
    private Map<String, Integer> accentIndexes = Map.of();
    private final Function<String, String> names;
    private Runnable onChange = () -> {};
    private Consumer<HoveredServer> onHover = ignored -> {};
    private Consumer<String> onServerClick = ignored -> {};
    private BiConsumer<String, String> onServerEdit = (left, right) -> {};
    private HoveredSegment lastHover;
    private HoveredServer lastHoveredServer;
    private boolean dragging;
    private boolean editableDivider;
    private ServerDrag serverDrag;
    private AmountDrag creationDrag;
    private int creationIndex = -1;
    private int freeIndex = -1;
    private String creationHint = "";
    private String pressedServer;
    private double pressX;
    private double pressY;
    private String draggedPreviewId;
    private BigInteger dragBase = BigInteger.ZERO;
    private BigInteger dragStartValue = BigInteger.ZERO;
    private double dragStartX;

    private static final class AmountDrag {
        private final BigDecimal capacity;
        private final BigDecimal width;
        private boolean fine;
        private double lastX;
        private double anchorX;
        private BigInteger anchorValue;

        private AmountDrag(BigInteger capacity, int width, double mouseX, BigInteger value, boolean fine) {
            this.capacity = new BigDecimal(capacity);
            this.width = BigDecimal.valueOf(width);
            this.fine = fine;
            lastX = mouseX;
            anchor(mouseX, value);
        }

        private BigInteger amount(double mouseX, boolean fine, BigInteger current) {
            if (this.fine != fine) {
                anchor(lastX, current);
                this.fine = fine;
            }
            lastX = mouseX;
            double distance = mouseX - anchorX;
            BigInteger change = fine ? BigInteger.valueOf(Math.round(distance))
                    : capacity.multiply(BigDecimal.valueOf(distance)).divide(width, 0, RoundingMode.HALF_UP).toBigInteger();
            return anchorValue.add(change);
        }

        private void anchor(double mouseX, BigInteger value) {
            anchorX = mouseX;
            anchorValue = value;
        }
    }

    ResourceAllocationBarWidget(PoolAllocationEditor editor, PoolAllocationEditor.Resource resource,
                                List<ResourcePoolModels.Allocation> allocations, Function<String, String> names) {
        super(title(resource), icon(resource), unit(resource));
        this.editor = editor;
        this.creation = null;
        this.resource = resource;
        this.storageParts = null;
        this.storageCapacity = null;
        this.allocations = ordered(allocations);
        updateEditableServers();
        this.names = names;
        initializeHover();
        refresh();
    }

    ResourceAllocationBarWidget(PoolCreationPreview creation, PoolAllocationEditor.Resource resource,
                                Function<String, String> names) {
        this(creation, null, resource, names);
    }

    ResourceAllocationBarWidget(PoolCreationPreview creation, PoolAllocationEditor editor,
                                PoolAllocationEditor.Resource resource, Function<String, String> names) {
        super(title(resource), icon(resource), unit(resource));
        this.editor = editor;
        this.creation = creation;
        this.resource = resource;
        this.storageParts = null;
        this.storageCapacity = null;
        this.allocations = ordered(creation.view().allocations());
        updateEditableServers();
        this.names = names;
        initializeHover();
        refresh();
    }

    ResourceAllocationBarWidget(PoolAllocationEditor.Resource resource, Function<String, String> names) {
        super(title(resource), icon(resource), unit(resource));
        editor = null;
        creation = null;
        this.resource = resource;
        allocations = List.of();
        this.names = names;
        initializeHover();
    }

    void setNetwork(NetworkPoolBudget budget) {
        if (network != budget) {
            stopDrag();
            network = budget;
        }
        refresh();
    }

    void editable(BooleanSupplier value) {
        editable = value;
    }

    ResourceAllocationBarWidget(String title, List<StoragePart> parts, BigInteger capacityBytes) {
        super(title, DISK_ICON, " bytes");
        editor = null;
        creation = null;
        resource = PoolAllocationEditor.Resource.DISK;
        storageParts = List.copyOf(parts);
        storageCapacity = capacityBytes.max(BigInteger.ZERO);
        allocations = List.of();
        names = ignored -> "";
        setAmountFormatter(ResourceAllocationBarWidget::storageSize);
        initializeHover();
        setHint(title + " Storage");
        refresh();
    }

    @Override
    public void updateStorage(List<StorageBreakdownController.StoragePart> values, BigInteger capacityBytes) {
        List<StoragePart> next = values.stream().map(value -> new StoragePart(value.name(), value.bytes())).toList();
        BigInteger capacity = capacityBytes.max(BigInteger.ZERO);
        if (next.equals(storageParts) && capacity.equals(storageCapacity)) return;
        storageParts = next;
        storageCapacity = capacity;
        refresh();
    }

    private static String title(PoolAllocationEditor.Resource resource) {
        return switch (resource) {
            case RAM -> "RAM";
            case CPU -> "CPU";
            case DISK -> "Disk";
            case BACKUP -> "Backup Storage";
        };
    }

    private static String unit(PoolAllocationEditor.Resource resource) {
        return resource == PoolAllocationEditor.Resource.CPU ? "%" : " MiB";
    }

    private static Identifier icon(PoolAllocationEditor.Resource resource) {
        return switch (resource) {
            case RAM -> RAM_ICON;
            case CPU -> CPU_ICON;
            case DISK, BACKUP -> DISK_ICON;
        };
    }

    private static BigInteger allocationAmount(ResourcePoolModels.Allocation allocation, PoolAllocationEditor.Resource resource) {
        return PoolAllocationEditor.number(switch (resource) {
            case RAM -> allocation.reserved().ramMiB();
            case CPU -> allocation.reserved().cpuQuotaPercent();
            case DISK -> allocation.retained().diskMiB();
            case BACKUP -> allocation.retained().backupMiB();
        });
    }

    private static List<ResourcePoolModels.Allocation> ordered(List<ResourcePoolModels.Allocation> values) {
        return values.stream().sorted(Comparator.comparingInt(ResourceAllocationBarWidget::order)
                .thenComparing(ResourcePoolModels.Allocation::serverId)).toList();
    }

    private static int order(ResourcePoolModels.Allocation allocation) {
        return allocation.state() == ResourcePoolModels.AllocationState.DISABLED ? 1 : 0;
    }

    void refresh() {
        if (storageParts != null) {
            refreshStorage();
            return;
        }
        if (network != null) {
            refreshNetwork();
            return;
        }
        if (creation == null && editor == null) {
            setSegments(List.of(), BigInteger.ONE);
            return;
        }
        List<Segment> next = new ArrayList<>(allocations.size() + 3);
        ResourcePoolController.PoolView view = creation == null ? editor.view() : creation.view();
        if (accentView != view) {
            if (creation != null && dragging) stopDrag();
            Map<String, Integer> nextIndexes = new HashMap<>();
            view.allocations().stream().map(ResourcePoolModels.Allocation::serverId).sorted()
                    .forEach(serverId -> nextIndexes.put(serverId, nextIndexes.size()));
            accentIndexes = Map.copyOf(nextIndexes);
            accentView = view;
        }
        Map<String, Integer> accentIndexes = this.accentIndexes;
        int draftIndex = accentIndexes.size();
        BigInteger used = BigInteger.ZERO;
        boolean restartRelease = false;
        Set<String> shownServers = new HashSet<>();
        for (int i = 0; i < allocations.size(); i++) {
            ResourcePoolModels.Allocation allocation = allocations.get(i);
            shownServers.add(allocation.serverId());
            BigInteger amount = (editor == null ? allocationAmount(allocation, resource)
                    : editor.allocation(allocation, resource)).max(BigInteger.ZERO);
            boolean restartRequired = resource == PoolAllocationEditor.Resource.RAM
                    && (allocation.state() == ResourcePoolModels.AllocationState.PENDING
                    && PoolAllocationEditor.number(allocation.desired().ramMiB())
                    .compareTo(PoolAllocationEditor.number(allocation.effective().ramMiB())) < 0
                    || editor != null && editor.changed(allocation.serverId()) && amount.compareTo(
                    PoolAllocationEditor.number(allocation.effective().ramMiB())) < 0);
            restartRelease |= restartRequired;
            String status = switch (allocation.state()) {
                case ACTIVE -> "Active";
                case DISABLED -> resource == PoolAllocationEditor.Resource.DISK || resource == PoolAllocationEditor.Resource.BACKUP
                        ? "Disabled • Storage Retained" : "Disabled";
                case PENDING -> "Change Pending";
                case DISABLE_PENDING -> "Disabling";
            };
            if (allocation.serverState() != ResourcePoolModels.ServerState.ACTIVE) {
                status = ResourcePoolController.lifecycleMessage(allocation);
            } else if (poolChart() && allocation.editable() && !amount.equals(allocationAmount(allocation, resource))) {
                status = "Preview";
            }
            next.add(serverPart(allocation.serverId(), names.apply(allocation.serverId()), amount,
                    accentIndexes.getOrDefault(allocation.serverId(), i), status,
                    allocation.state() == ResourcePoolModels.AllocationState.DISABLED, restartRequired));
            used = used.add(amount);
        }
        BigInteger shownDrafts = BigInteger.ZERO;
        List<ResourcePoolModels.Draft> drafts = creation == null ? editor.view().drafts() : creation.view().drafts();
        for (ResourcePoolModels.Draft draft : drafts) {
            if (draft.reserved() == null || !shownServers.add(draft.serverId())
                    || draft.state() == ResourcePoolModels.DraftState.ABANDONED) continue;
            BigInteger amount = PoolAllocationEditor.number(switch (resource) {
                case RAM -> draft.reserved().ramMiB();
                case CPU -> draft.reserved().cpuQuotaPercent();
                case DISK -> draft.retained().diskMiB();
                case BACKUP -> draft.retained().backupMiB();
            }).max(BigInteger.ZERO);
            if (amount.signum() == 0) continue;
            Integer existingIndex = accentIndexes.get(draft.serverId());
            next.add(serverPart(draft.serverId(), draft.metadata().name(), amount,
                    existingIndex == null ? draftIndex++ : existingIndex,
                    "Server Draft", false, false));
            shownDrafts = shownDrafts.add(amount);
        }
        used = used.add(shownDrafts);
        BigInteger other = creation == null ? editor.other(resource) : creation.other(resource);
        other = other.subtract(shownDrafts).max(BigInteger.ZERO);
        used = used.add(other);
        next.add(new Segment("other", "Other Servers", other,
                Style.theme(ThemeColor.elementHoverBackground, ThemeColor.innerBorder, ThemeColor.inClickableBackground, ThemeColor.globalOuterBorder),
                "", false, false, ""));
        BigInteger pendingRelease = editor == null ? BigInteger.ZERO : editor.pendingRelease(resource);
        if (creation == null && pendingRelease.signum() > 0) {
            next.add(releasePart(pendingRelease, restartRelease));
            used = used.add(pendingRelease);
        }
        if (creation != null) {
            BigInteger available = creation.available(resource);
            BigInteger allocated = creation.allocated(resource);
            BigInteger planned = creation.plannedReservation(resource);
            BigInteger waiting = planned.subtract(allocated);
            BigInteger runtime = creation.value(resource);
            BigInteger setup = creation.installerMinimum(resource);
            BigInteger planLimit = creation.planningAvailable(resource);
            String amounts = "New Server " + title(resource) + " " + planned + unit(resource) + " • " + available + unit(resource) + " Available Now";
            if (planLimit.compareTo(available) > 0) amounts += " • " + planLimit + unit(resource) + " Projected Free";
            String requirement = "Setup Needs " + setup + unit(resource);
            creationHint = creation.canPlan(resource) ? amounts : amounts + " • " + requirement;
            String status = !creation.canPlan(resource) ? requirement : planned.compareTo(runtime) > 0 ? "Runtime " + runtime + unit(resource) : "Preview";
            String drag = planLimit.compareTo(creationMinimum()) > 0 ? "Drag Right Divider To Adjust • Shift Drag For Fine Steps" : "";
            creationIndex = next.size();
            next.add(new Segment("new-server", "New Server", allocated, Style.namedAccent("nice"), status,
                    false, false, waiting.signum() > 0 ? "" : drag));
            if (waiting.signum() > 0) {
                creationIndex = next.size();
                next.add(new Segment("planned-server", allocated.signum() == 0 ? "New Server" : "Planned", waiting, Style.namedAccent("warning"),
                        "Pending Release", false, restartRelease, drag));
            }
            used = used.add(planned);
            pendingRelease = pendingRelease.subtract(waiting).max(BigInteger.ZERO);
        }
        BigInteger free = creation == null ? editor.previewAvailable(resource) : creation.free(resource);
        freeIndex = next.size();
        next.add(freePart(free, creation == null || free.signum() == 0 ? "" : "Click To Allocate"));
        used = used.add(free);
        if (creation != null) {
            BigInteger futureFree = creation.planningFree(resource).subtract(free).max(BigInteger.ZERO);
            if (futureFree.signum() > 0) {
                freeIndex = next.size();
                next.add(new Segment("future-free", "Projected Free", futureFree, releaseStyle(),
                        "Pending Release", false, restartRelease, "Click To Allocate"));
                used = used.add(futureFree);
            }
            BigInteger remainingRelease = pendingRelease.subtract(futureFree).max(BigInteger.ZERO);
            if (remainingRelease.signum() > 0) {
                next.add(releasePart(remainingRelease, restartRelease));
                used = used.add(remainingRelease);
            }
        }
        BigInteger scale = (creation == null ? editor.total(resource) : creation.total(resource)).max(used).max(BigInteger.ONE);
        BigInteger unavailable = scale.subtract(used).max(BigInteger.ZERO);
        next.add(unavailablePart(unavailable));
        if (poolChart()) addPoolHints(next);
        setSegments(next, scale);
    }

    private void refreshNetwork() {
        List<Segment> next = new ArrayList<>(network.previews().size() + 3);
        BigInteger used = network.committed(resource).add(network.used(resource));
        next.add(new Segment("other", "Other Servers", network.committed(resource),
                Style.theme(ThemeColor.elementHoverBackground, ThemeColor.innerBorder, ThemeColor.inClickableBackground, ThemeColor.globalOuterBorder),
                "", false, false, ""));
        int index = 0;
        for (Map.Entry<String, PoolCreationPreview> entry : network.previews().entrySet()) {
            next.add(new Segment("preview:" + entry.getKey(), names.apply(entry.getKey()), entry.getValue().reserved(resource),
                    Style.accent(index++), "Preview", false, false, "Drag Divider To Allocate"));
        }
        BigInteger free = network.free(resource);
        BigInteger scale = network.total(resource).max(used.add(free)).max(BigInteger.ONE);
        next.add(freePart(free, ""));
        next.add(unavailablePart(scale.subtract(used).subtract(free).max(BigInteger.ZERO)));
        setSegments(next, scale);
    }

    private static Segment freePart(BigInteger amount, String hint) {
        return new Segment("free", "Free", amount,
                Style.theme(ThemeColor.inClickableBackground, ThemeColor.inClickableBorder, ThemeColor.inClickableBackground, ThemeColor.globalOuterBorder),
                "Available Now", false, false, hint);
    }

    private Segment releasePart(BigInteger amount, boolean restartRequired) {
        boolean planned = creation != null && editor.hasChanges() && !editor.locked();
        String name = creation == null ? "Pending Release" : planned ? "To Be Released" : "Release Pending";
        String status = planned ? "Apply Server Changes To Start The Release" : "Existing Allocation Awaiting Release";
        return new Segment("pending-release", name, amount, releaseStyle(), status, false, restartRequired, "");
    }

    private static Style releaseStyle() {
        return Style.theme(ThemeColor.elementHoverBackground, ThemeColor.elementHoverBorder, ThemeColor.elementBackground, ThemeColor.globalOuterBorder);
    }

    private static Segment unavailablePart(BigInteger amount) {
        return new Segment("unavailable", "Unavailable", amount,
                Style.theme(ThemeColor.innerBackground, ThemeColor.innerBorder, ThemeColor.innerBackground, ThemeColor.globalOuterBorder),
                "Not Available", false, false, "");
    }

    private void refreshStorage() {
        List<Segment> next = new ArrayList<>(storageParts.size() + 1);
        Map<String, Integer> occurrences = new HashMap<>();
        BigInteger used = BigInteger.ZERO;
        for (int index = 0; index < storageParts.size(); index++) {
            StoragePart item = storageParts.get(index);
            if (item.bytes() < 0) continue;
            int occurrence = occurrences.merge(item.name(), 1, Integer::sum);
            String key = occurrence == 1 ? "storage:" + item.name() : "storage-repeat:" + item.name().length() + ":" + item.name() + ":" + occurrence;
            Segment colored = new Segment(key, item.name(), BigInteger.valueOf(item.bytes()), Style.accent(index), "", false, false, "");
            next.add(colored);
            used = used.add(colored.amount());
        }
        if (storageCapacity.compareTo(used) > 0) {
            next.add(new Segment("unused", "Unused Allocation", storageCapacity.subtract(used),
                    Style.theme(ThemeColor.inClickableBackground, ThemeColor.inClickableBorder, ThemeColor.inClickableBackground, ThemeColor.globalOuterBorder),
                    "", false, false, ""));
        }
        setSegments(next, storageCapacity.max(used).max(BigInteger.ONE));
    }

    void setAllocations(List<ResourcePoolModels.Allocation> next) {
        allocations = ordered(next);
        updateEditableServers();
        refresh();
        if (poolChart() && serverDrag != null && !dividerStillMatches(serverDrag.divider())) stopDrag();
    }

    private void updateEditableServers() {
        editableServers = allocations.stream()
                .filter(ResourcePoolModels.Allocation::editable)
                .map(ResourcePoolModels.Allocation::serverId).collect(Collectors.toUnmodifiableSet());
    }

    private Segment serverPart(String serverId, String name, BigInteger amount, int index, String status, boolean disabled, boolean restartRequired) {
        String key = serverId == null ? "storage:" + name : "server:" + serverId;
        String hint = creation != null && editor != null && serverId != null && editableServers.contains(serverId) ? "Drag Divider To Preview" : "";
        return new Segment(key, name, amount, Style.accent(index), status, disabled, restartRequired, hint);
    }

    private boolean poolChart() {
        return editor != null && creation == null;
    }

    private void addPoolHints(List<Segment> parts) {
        editableDivider = false;
        Segment right = null;
        for (int index = parts.size() - 1; index >= 0; index--) {
            Segment part = parts.get(index);
            if (part.amount().signum() == 0) continue;
            String id = serverId(part);
            if (id != null && editor.allocation(id) != null) {
                Divider divider = divider(part, right);
                editableDivider |= divider != null;
                String hint = divider == null ? "Click To Open Server"
                        : divider.right() == null ? "Click To Open Server • Drag Right Edge To Adjust"
                        : "Click To Open Server • Drag Right Divider To Move Resources To Or From " + right.name();
                parts.set(index, new Segment(part.key(), part.name(), part.amount(), part.style(), part.status(),
                        part.disabled(), part.restartRequired(), hint));
            }
            right = part;
        }
    }

    boolean hasEditableDivider() {
        return editableDivider;
    }

    private static String serverId(Segment segment) {
        return segment.key().startsWith("server:") ? segment.key().substring("server:".length()) : null;
    }

    private void initializeHover() {
        setOnHover(hover -> {
            if (creation != null && hover == null) setHint(creationHint);
            if (lastHover != hover) {
                lastHover = hover;
                String serverId = hover == null ? null : serverId(hover.segment());
                lastHoveredServer = serverId == null ? null : new HoveredServer(serverId, hover.accent());
            }
            onHover.accept(lastHoveredServer);
        });
    }

    void onChange(Runnable action) {
        onChange = action == null ? () -> {} : action;
    }

    void onHover(Consumer<HoveredServer> action) {
        onHover = action == null ? ignored -> {} : action;
    }

    void onServerClick(Consumer<String> action) {
        onServerClick = action == null ? ignored -> {} : action;
    }

    void onServerEdit(BiConsumer<String, String> action) {
        onServerEdit = action == null ? (left, right) -> {} : action;
    }

    @Override
    public void updateInteraction(IDrawContext context, int mouseX, int mouseY) {
        if (poolChart()) setCursorHoverReactive(editable.getAsBoolean() && serverAt(mouseX, mouseY) != null);
        super.updateInteraction(context, mouseX, mouseY);
        if ((poolChart() || creation != null) && editable.getAsBoolean()
                && (serverDrag != null || creationDrag != null
                || isHovered() && (creationHandleDistance(mouseX) < DIVIDER_RADIUS || serverDivider(mouseX) != null))) {
            MouseCursor.reportResizeMode(MouseCursor.ResizeMode.HORIZONTAL, getPriority());
        }
    }

    @Override
    public boolean mouseClicked(ReMouseEvent event) {
        if (event.button() != ReMouseButton.LEFT || !isMouseOver(event.x(), event.y())) {
            return super.mouseClicked(event);
        }
        if (!editable.getAsBoolean()) return super.mouseClicked(event);
        if (network != null) return startNetworkDrag(event.x()) ? event.finish(true) : super.mouseClicked(event);
        DividerHit divider = serverDivider(event.x());
        if (poolChart()) {
            pressedServer = serverAt(event.x(), event.y());
            pressX = event.x();
            pressY = event.y();
            if (divider != null) startServerDrag(divider.divider(), event.x(), event.modifiers().shift());
            return event.finish(divider != null || pressedServer != null || super.mouseClicked(event));
        }
        double creationDistance = creationHandleDistance(event.x());
        if (creationDistance < DIVIDER_RADIUS && (divider == null || creationDistance <= divider.distance())) {
            startCreationDrag(event.x(), event.modifiers().shift(), false);
            return event.finish(true);
        }
        if (divider != null) {
            startServerDrag(divider.divider(), event.x(), event.modifiers().shift());
            return event.finish(true);
        }
        if (creation != null && creation.planningFree(resource).signum() > 0 && creation.canPlan(resource)
                && chartWidth() > 0 && event.x() >= boundaryAt(creationIndex) && event.x() < boundaryAt(freeIndex)) {
            startCreationDrag(event.x(), event.modifiers().shift(), !event.modifiers().shift());
            return event.finish(true);
        }
        return super.mouseClicked(event);
    }

    private BigInteger creationMinimum() {
        return PoolCreationPreview.minimum(resource).max(creation.installerMinimum(resource));
    }

    private int chartWidth() {
        return getX() + getWidth() - 1 - chartLeft();
    }

    private double creationHandleDistance(double mouseX) {
        if (creation == null || creationIndex < 0 || chartWidth() <= 0 || mouseX < chartLeft()
                || creation.planningAvailable(resource).compareTo(creationMinimum()) <= 0) return Double.POSITIVE_INFINITY;
        return Math.abs(mouseX - boundaryAt(creationIndex));
    }

    private void startCreationDrag(double mouseX, boolean fine, boolean seek) {
        double anchor = seek ? boundaryAt(creationIndex) : mouseX;
        creationDrag = new AmountDrag(capacity(), chartWidth(), anchor, creation.plannedReservation(resource), fine);
        dragging = true;
        if (seek) moveCreationBoundary(mouseX, false);
    }

    private boolean startNetworkDrag(double mouseX) {
        int bestIndex = -1;
        double nearest = 7;
        List<Segment> parts = segments();
        for (int i = 0; i < parts.size(); i++) {
            Segment part = parts.get(i);
            if (!part.key().startsWith("preview:") || part.amount().signum() <= 0) continue;
            double distance = Math.abs(mouseX - boundaryAt(i));
            if (distance < nearest) {
                nearest = distance;
                bestIndex = i;
            }
        }
        if (bestIndex < 0) return false;
        String id = parts.get(bestIndex).key().substring("preview:".length());
        PoolCreationPreview preview = network.previews().get(id);
        if (preview == null) return false;
        draggedPreviewId = id;
        dragBase = parts.subList(0, bestIndex).stream().map(Segment::amount).reduce(BigInteger.ZERO, BigInteger::add);
        dragStartValue = preview.value(resource);
        dragStartX = mouseX;
        dragging = true;
        setImmediate(true);
        return true;
    }

    private void startServerDrag(Divider divider, double mouseX, boolean fine) {
        BigInteger amount;
        if (divider.right() != null) {
            amount = editor.allocation(divider.left(), resource);
        } else {
            ResourcePoolModels.Allocation selected = editor.selected();
            editor.select(divider.left().serverId());
            amount = editor.value(resource);
            if (selected != null) editor.select(selected.serverId());
        }
        serverDrag = new ServerDrag(divider, new AmountDrag(capacity(), chartWidth(), mouseX, amount, fine));
        dragging = true;
    }

    private boolean dividerStillMatches(Divider started) {
        List<Segment> parts = segments();
        Segment right = null;
        for (int index = parts.size() - 1; index >= 0; index--) {
            Segment part = parts.get(index);
            if (part.amount().signum() == 0) continue;
            if (started.left().serverId().equals(serverId(part))) {
                Divider current = divider(part, right);
                return current != null && sameRevision(started.left(), current.left()) && sameRevision(started.right(), current.right());
            }
            right = part;
        }
        return false;
    }

    private DividerHit serverDivider(double mouseX) {
        int left = chartLeft();
        if (editor == null || editor.locked() || mouseX < left || chartWidth() <= 0) return null;
        Divider target = null;
        Segment right = null;
        double nearest = DIVIDER_RADIUS;
        List<Segment> parts = segments();
        for (int i = parts.size() - 1; i >= 0; i--) {
            Segment part = parts.get(i);
            if (part.amount().signum() == 0) continue;
            int end = boundaryAt(i);
            int start = i == 0 ? left : boundaryAt(i - 1);
            double distance = Math.abs(mouseX - end);
            if (end > start && distance < nearest) {
                Divider candidate = divider(part, right);
                if (candidate != null || poolChart()) {
                    nearest = distance;
                    target = candidate;
                }
            }
            right = part;
        }
        return target == null ? null : new DividerHit(target, nearest);
    }

    private Divider divider(Segment left, Segment right) {
        String id = serverId(left);
        if (id == null || editor.locked() || !editableServers.contains(id) || editor.busy(id) || editor.submitted(id)) return null;
        ResourcePoolModels.Allocation allocation = editor.allocation(id);
        if (allocation == null || !allocation.editable()) return null;
        if (!poolChart()) return new Divider(allocation, null);
        if (allocation.state() != ResourcePoolModels.AllocationState.ACTIVE) return null;
        if (right == null || right.key().equals("free") || right.key().equals("pending-release") || right.key().equals("unavailable")) {
            boolean adjustable = left.amount().compareTo(BigInteger.ONE) > 0
                    || editor.previewAvailable(resource).signum() > 0 || editor.pendingRelease(resource).signum() > 0;
            return adjustable ? new Divider(allocation, null) : null;
        }
        String adjacent = serverId(right);
        return adjacent != null && editor.canTransfer(resource, id, adjacent) ? new Divider(allocation, editor.allocation(adjacent)) : null;
    }

    private String serverAt(double mouseX, double mouseY) {
        HoveredSegment hovered = segmentAt(mouseX, mouseY);
        String id = hovered == null ? null : serverId(hovered.segment());
        return id != null && editor.allocation(id) != null ? id : null;
    }

    @Override
    public boolean mouseDragged(ReMouseEvent event) {
        if (event.button() != ReMouseButton.LEFT || !editable.getAsBoolean()) return super.mouseDragged(event);
        if (pressedServer != null) {
            double horizontalThreshold = dragging ? .5 : 4;
            if (Math.abs(event.x() - pressX) < horizontalThreshold && Math.abs(event.y() - pressY) < 4) return event.finish(true);
            pressedServer = null;
        }
        if (!dragging) return super.mouseDragged(event);
        moveBoundary(event.x(), event.modifiers().shift());
        return event.finish(true);
    }

    @Override
    public boolean mouseReleased(ReMouseEvent event) {
        if (event.button() != ReMouseButton.LEFT || !dragging && pressedServer == null) return super.mouseReleased(event);
        releaseGesture(event.x(), event.y());
        return event.finish(true);
    }

    @Override
    public void onRelease(double mouseX, double mouseY) {
        releaseGesture(mouseX, mouseY);
        super.onRelease(mouseX, mouseY);
    }

    private void releaseGesture(double mouseX, double mouseY) {
        String serverId = pressedServer;
        double horizontalThreshold = dragging ? .5 : 4;
        stopDrag();
        if (serverId != null && isVisible() && editable.getAsBoolean() && Math.abs(mouseX - pressX) < horizontalThreshold
                && Math.abs(mouseY - pressY) < 4 && serverId.equals(serverAt(mouseX, mouseY))) onServerClick.accept(serverId);
    }

    @Override
    public void cleanup() {
        stopDrag();
        super.cleanup();
    }

    private void stopDrag() {
        dragging = false;
        setImmediate(false);
        serverDrag = null;
        creationDrag = null;
        draggedPreviewId = null;
        pressedServer = null;
    }

    private void moveBoundary(double mouseX, boolean fine) {
        if (serverDrag != null) {
            moveServerBoundary(serverDrag, mouseX, fine);
            return;
        }
        if (creationDrag != null) {
            moveCreationBoundary(mouseX, fine);
            return;
        }
        int left = chartLeft();
        int span = Math.max(1, getX() + getWidth() - 1 - left);
        BigInteger amount = fine ? dragStartValue.add(BigInteger.valueOf(Math.round(mouseX - dragStartX)))
                : new BigDecimal(capacity()).multiply(BigDecimal.valueOf(Math.clamp(mouseX - left, 0, span)))
                .divide(BigDecimal.valueOf(span), 0, RoundingMode.HALF_UP).toBigInteger().subtract(dragBase);
        if (draggedPreviewId != null && network != null) {
            PoolCreationPreview preview = network.previews().get(draggedPreviewId);
            if (preview == null) return;
            BigInteger previous = preview.value(resource);
            BigInteger bounded = amount.max(PoolCreationPreview.minimum(resource)).min(preview.editLimit(resource));
            if (preview.set(resource, bounded) && !previous.equals(preview.value(resource))) {
                refresh();
                onChange.run();
            }
        }
    }

    private void moveCreationBoundary(double mouseX, boolean fine) {
        BigInteger limit = creation.planningAvailable(resource);
        BigInteger floor = creationMinimum();
        if (limit.compareTo(floor) < 0) {
            stopDrag();
            return;
        }
        BigInteger previous = creation.plannedReservation(resource);
        BigInteger amount = creationDrag.amount(mouseX, fine, previous);
        BigInteger bounded = amount.max(floor).min(limit);
        if (!bounded.equals(amount)) creationDrag.anchor(mouseX, bounded);
        if (!bounded.equals(previous)) {
            setImmediate(true);
            if (creation.set(resource, bounded)) onChange.run();
        }
    }

    private void moveServerBoundary(ServerDrag drag, double mouseX, boolean fine) {
        ResourcePoolModels.Allocation left = drag.divider().left();
        ResourcePoolModels.Allocation right = drag.divider().right();
        if (!canContinue(left) || right != null && (!canContinue(right) || !editor.canTransfer(resource, left.serverId(), right.serverId()))) {
            stopDrag();
            return;
        }
        if (right != null) {
            BigInteger previous = editor.allocation(left, resource);
            BigInteger amount = drag.position().amount(mouseX, fine, previous);
            BigInteger movement = editor.transfer(resource, left.serverId(), right.serverId(), amount.subtract(previous));
            serverMoved(drag, mouseX, previous, amount, previous.add(movement));
            return;
        }
        ResourcePoolModels.Allocation selected = editor.selected();
        editor.select(left.serverId());
        BigInteger previous = editor.value(resource);
        BigInteger amount = drag.position().amount(mouseX, fine, previous);
        BigInteger accepted = !amount.equals(previous) && editor.propose(resource, amount) ? editor.value(resource) : previous;
        if ((poolChart() || previous.equals(accepted)) && selected != null) editor.select(selected.serverId());
        serverMoved(drag, mouseX, previous, amount, accepted);
    }

    private boolean canContinue(ResourcePoolModels.Allocation started) {
        String id = started.serverId();
        ResourcePoolModels.Allocation current = editor.allocation(id);
        return sameRevision(started, current) && current.editable() && !editor.locked() && !editor.busy(id) && !editor.submitted(id);
    }

    private static boolean sameRevision(ResourcePoolModels.Allocation first, ResourcePoolModels.Allocation second) {
        return first == second || first != null && second != null && first.serverId().equals(second.serverId())
                && first.revision().equals(second.revision()) && first.state() == second.state();
    }

    private void serverMoved(ServerDrag drag, double mouseX, BigInteger previous, BigInteger amount, BigInteger accepted) {
        if (!amount.equals(accepted)) drag.position().anchor(mouseX, accepted);
        if (!previous.equals(accepted)) {
            setImmediate(true);
            ResourcePoolModels.Allocation right = drag.divider().right();
            onServerEdit.accept(drag.divider().left().serverId(), right == null ? null : right.serverId());
            if (!poolChart()) onChange.run();
        }
    }

    static String storageSize(BigInteger bytes) {
        BigInteger gib = BigInteger.valueOf(1024L * 1024 * 1024);
        BigInteger mib = BigInteger.valueOf(1024L * 1024);
        if (bytes.compareTo(gib) >= 0) return new BigDecimal(bytes).divide(new BigDecimal(gib), 2, RoundingMode.HALF_UP) + " GiB";
        if (bytes.compareTo(mib) >= 0) return new BigDecimal(bytes).divide(new BigDecimal(mib), 2, RoundingMode.HALF_UP) + " MiB";
        if (bytes.compareTo(BigInteger.valueOf(1024)) >= 0) {
            return new BigDecimal(bytes).divide(BigDecimal.valueOf(1024), 2, RoundingMode.HALF_UP) + " KiB";
        }
        return bytes + " bytes";
    }
}
