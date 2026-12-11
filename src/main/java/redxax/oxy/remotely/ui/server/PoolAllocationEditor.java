package redxax.oxy.remotely.ui.server;

import restudio.rebase.resource.ResourcePoolModels;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

final class PoolAllocationEditor {
    enum Resource {
        RAM, CPU, DISK, BACKUP
    }

    record Change(String serverId, String revision, BigInteger ram, BigInteger cpu, BigInteger disk, boolean reduction) {
        List<Resource> missing() {
            List<Resource> missing = new ArrayList<>();
            if (ram.signum() <= 0) missing.add(Resource.RAM);
            if (cpu.signum() <= 0) missing.add(Resource.CPU);
            if (disk.signum() <= 0) missing.add(Resource.DISK);
            return List.copyOf(missing);
        }
    }

    private static final class Proposal {
        private ResourcePoolModels.Allocation allocation;
        private BigInteger desiredRam;
        private BigInteger desiredCpu;
        private BigInteger desiredDisk;
        private BigInteger reservedRam;
        private BigInteger reservedCpu;
        private BigInteger reservedDisk;
        private BigInteger retainedBackup;
        private BigInteger ram;
        private BigInteger cpu;
        private BigInteger disk;
        private boolean busy;
        private boolean submitted;
        private String sentRevision;

        private Proposal(ResourcePoolModels.Allocation allocation) {
            this.allocation = allocation;
            readAllocation();
            reset();
        }

        private boolean sameAuthority(ResourcePoolModels.Allocation next) {
            return allocation.revision().equals(next.revision()) && allocation.serverState() == next.serverState() && allocation.nodeId().equals(next.nodeId())
                    && allocation.desired().equals(next.desired()) && allocation.retained().equals(next.retained());
        }

        private void accept(ResourcePoolModels.Allocation next) {
            if (allocation.equals(next)) return;
            allocation = next;
            readAllocation();
        }

        private void readAllocation() {
            desiredRam = number(allocation.desired().ramMiB());
            desiredCpu = number(allocation.desired().cpuQuotaPercent());
            desiredDisk = number(allocation.retained().diskMiB());
            reservedRam = number(allocation.reserved().ramMiB());
            reservedCpu = number(allocation.reserved().cpuQuotaPercent());
            reservedDisk = desiredDisk;
            retainedBackup = number(allocation.retained().backupMiB());
        }

        private void reset() {
            ram = desiredRam;
            cpu = desiredCpu;
            disk = desiredDisk;
            busy = false;
            submitted = false;
            sentRevision = null;
        }

        private BigInteger value(Resource resource) {
            return switch (resource) {
                case RAM -> ram;
                case CPU -> cpu;
                case DISK -> disk;
                case BACKUP -> retainedBackup;
            };
        }

        private BigInteger desired(Resource resource) {
            return switch (resource) {
                case RAM -> desiredRam;
                case CPU -> desiredCpu;
                case DISK -> desiredDisk;
                case BACKUP -> retainedBackup;
            };
        }

        private BigInteger reserved(Resource resource) {
            return switch (resource) {
                case RAM -> reservedRam;
                case CPU -> reservedCpu;
                case DISK -> reservedDisk;
                case BACKUP -> retainedBackup;
            };
        }

        private BigInteger delta(Resource resource) {
            return resource == Resource.BACKUP || value(resource).equals(desired(resource))
                    && allocation.state() != ResourcePoolModels.AllocationState.PENDING ? BigInteger.ZERO
                    : value(resource).subtract(reserved(resource));
        }

        private boolean changed() {
            return !ram.equals(desiredRam) || !cpu.equals(desiredCpu) || !disk.equals(desiredDisk);
        }
    }

    private ResourcePoolController.PoolView view;
    private final Map<String, Proposal> proposals = new HashMap<>();
    private final Set<String> changedServers = new HashSet<>();
    private final EnumMap<Resource, BigInteger> availableValues = new EnumMap<>(Resource.class);
    private final EnumMap<Resource, BigInteger> deficits = new EnumMap<>(Resource.class);
    private final EnumMap<Resource, BigInteger> totalValues = new EnumMap<>(Resource.class);
    private final EnumMap<Resource, BigInteger> otherValues = new EnumMap<>(Resource.class);
    private final EnumMap<Resource, BigInteger> increases = new EnumMap<>(Resource.class);
    private final EnumMap<Resource, BigInteger> releases = new EnumMap<>(Resource.class);
    private ResourcePoolModels.Allocation selected;
    private BigInteger heldRam = BigInteger.ZERO;
    private BigInteger heldCpu = BigInteger.ZERO;
    private BigInteger heldDisk = BigInteger.ZERO;
    private boolean locked;

    void accept(ResourcePoolController.PoolView next) {
        Objects.requireNonNull(next, "next");
        if (view != null && !view.pool().id().equals(next.pool().id())) throw new IllegalArgumentException("Resource Pool Changed");
        ResourcePoolModels.Balance balance = next.pool().balance();
        if (view == null || !view.pool().balance().equals(balance)) {
            for (Resource resource : Resource.values()) {
                BigInteger available = number(resourceValue(balance.available(), resource));
                BigInteger committed = number(resourceValue(balance.committed(), resource));
                BigInteger entitled = number(resourceValue(balance.entitled(), resource));
                availableValues.put(resource, available);
                deficits.put(resource, number(resourceValue(balance.deficit(), resource)).max(committed.subtract(entitled)));
                totalValues.put(resource, entitled.max(committed.add(available)));
            }
        }
        view = next;
        Map<String, Proposal> current = new HashMap<>();
        for (ResourcePoolModels.Allocation allocation : next.allocations()) {
            Proposal proposal = proposals.get(allocation.serverId());
            if (proposal == null || !proposal.sameAuthority(allocation)) proposal = new Proposal(allocation);
            else proposal.accept(allocation);
            current.put(allocation.serverId(), proposal);
        }
        proposals.clear();
        proposals.putAll(current);
        selected = selected == null ? null : next.allocations().stream()
                .filter(allocation -> allocation.serverId().equals(selected.serverId())).findFirst().orElse(null);
        if (selected == null && !next.allocations().isEmpty()) {
            selected = next.allocations().stream()
                    .filter(allocation -> allocation.state() == ResourcePoolModels.AllocationState.ACTIVE)
                    .findFirst().orElse(next.allocations().getFirst());
        }
        for (Resource resource : Resource.values()) {
            BigInteger visible = next.allocations().stream().map(allocation -> proposals.get(allocation.serverId()).reserved(resource))
                    .reduce(BigInteger.ZERO, BigInteger::add);
            otherValues.put(resource, number(resourceValue(balance.committed(), resource))
                    .subtract(visible).max(BigInteger.ZERO));
        }
        updateTotals();
    }

    void select(String serverId) {
        if (view == null) return;
        Proposal proposal = proposals.get(serverId);
        if (proposal != null) selected = proposal.allocation;
    }

    ResourcePoolController.PoolView view() {
        return view;
    }

    ResourcePoolModels.Allocation selected() {
        return selected;
    }

    private Proposal current() {
        return selected == null ? null : proposals.get(selected.serverId());
    }

    BigInteger value(Resource resource) {
        Proposal proposal = current();
        return proposal == null ? BigInteger.ZERO : proposal.value(resource);
    }

    BigInteger originalValue(String serverId, Resource resource) {
        Proposal proposal = proposals.get(serverId);
        return proposal == null ? BigInteger.ZERO : proposal.desired(resource);
    }

    BigInteger minimum(Resource resource) {
        Proposal proposal = current();
        return proposal != null && proposal.allocation.state() == ResourcePoolModels.AllocationState.DISABLED
                && proposal.desired(resource).signum() == 0 ? BigInteger.ZERO : BigInteger.ONE;
    }

    BigInteger limit(Resource resource) {
        Proposal proposal = current();
        if (proposal == null) return BigInteger.ZERO;
        BigInteger held = held(resource);
        BigInteger otherIncreases = increases.getOrDefault(resource, BigInteger.ZERO)
                .subtract(proposal.delta(resource).max(BigInteger.ZERO));
        BigInteger otherReleases = releases.getOrDefault(resource, BigInteger.ZERO)
                .subtract(proposal.delta(resource).negate().max(BigInteger.ZERO));
        return proposal.reserved(resource).add(available(resource).subtract(held)
                .subtract(otherIncreases).add(otherReleases).max(BigInteger.ZERO));
    }

    private BigInteger applyLimit(Resource resource, Proposal proposal) {
        return proposal.reserved(resource).add(available(resource).subtract(held(resource))
                .max(BigInteger.ZERO));
    }

    private BigInteger held(Resource resource) {
        return switch (resource) {
            case RAM -> heldRam;
            case CPU -> heldCpu;
            case DISK -> heldDisk;
            case BACKUP -> BigInteger.ZERO;
        };
    }

    void hold(BigInteger ram, BigInteger cpu, BigInteger disk) {
        heldRam = Objects.requireNonNull(ram, "ram").max(BigInteger.ZERO);
        heldCpu = Objects.requireNonNull(cpu, "cpu").max(BigInteger.ZERO);
        heldDisk = Objects.requireNonNull(disk, "disk").max(BigInteger.ZERO);
    }

    BigInteger total(Resource resource) {
        return totalValues.getOrDefault(resource, BigInteger.ZERO);
    }

    BigInteger available(Resource resource) {
        return availableValues.getOrDefault(resource, BigInteger.ZERO);
    }

    BigInteger availableAfterChanges(Resource resource) {
        return balanceAfterChanges(resource).max(BigInteger.ZERO);
    }

    BigInteger deficitAfterChanges(Resource resource) {
        return balanceAfterChanges(resource).negate().max(BigInteger.ZERO);
    }

    private BigInteger balanceAfterChanges(Resource resource) {
        return available(resource).add(releases.getOrDefault(resource, BigInteger.ZERO))
                .subtract(deficits.getOrDefault(resource, BigInteger.ZERO)).subtract(increases.getOrDefault(resource, BigInteger.ZERO));
    }

    BigInteger reserved(Resource resource) {
        Proposal proposal = current();
        return proposal == null ? BigInteger.ZERO : proposal.reserved(resource);
    }

    BigInteger allocation(ResourcePoolModels.Allocation allocation, Resource resource) {
        Proposal proposal = proposals.get(allocation.serverId());
        if (proposal != null) return proposal.delta(resource).signum() == 0
                ? proposal.reserved(resource) : proposal.value(resource);
        return number(switch (resource) {
            case RAM -> allocation.reserved().ramMiB();
            case CPU -> allocation.reserved().cpuQuotaPercent();
            case DISK -> allocation.retained().diskMiB();
            case BACKUP -> allocation.retained().backupMiB();
        });
    }

    BigInteger other(Resource resource) {
        return otherValues.getOrDefault(resource, BigInteger.ZERO);
    }

    BigInteger pendingRelease(Resource resource) {
        BigInteger plannedTransfer = increases.getOrDefault(resource, BigInteger.ZERO).add(held(resource))
                .subtract(available(resource)).max(BigInteger.ZERO);
        return releases.getOrDefault(resource, BigInteger.ZERO).subtract(plannedTransfer).max(BigInteger.ZERO);
    }

    BigInteger previewAvailable(Resource resource) {
        return available(resource).subtract(increases.getOrDefault(resource, BigInteger.ZERO)).max(BigInteger.ZERO);
    }

    boolean editable() {
        return editable(current());
    }

    private boolean editable(Proposal proposal) {
        return proposal != null && !locked && !proposal.busy && !proposal.submitted && proposal.allocation.editable();
    }

    boolean propose(Resource resource, BigInteger next) {
        if (!editable() || resource == Resource.BACKUP) return false;
        BigInteger maximum = limit(resource);
        if (maximum.signum() <= 0) return false;
        preview(current(), resource, next.max(minimum(resource)).min(maximum));
        return true;
    }

    boolean canTransfer(Resource resource, String leftId, String rightId) {
        return canTransfer(resource, proposals.get(leftId), proposals.get(rightId));
    }

    BigInteger transfer(Resource resource, String leftId, String rightId, BigInteger delta) {
        Proposal left = proposals.get(leftId);
        Proposal right = proposals.get(rightId);
        if (!canTransfer(resource, left, right)) return BigInteger.ZERO;
        BigInteger leftValue = left.value(resource);
        BigInteger rightValue = right.value(resource);
        BigInteger movement = delta.max(BigInteger.ONE.subtract(leftValue)).min(rightValue.subtract(BigInteger.ONE));
        if (movement.signum() != 0) {
            preview(left, resource, leftValue.add(movement));
            preview(right, resource, rightValue.subtract(movement));
        }
        return movement;
    }

    private boolean canTransfer(Resource resource, Proposal left, Proposal right) {
        return resource != Resource.BACKUP && left != right
                && transferable(left, resource) && transferable(right, resource)
                && (left.value(resource).compareTo(BigInteger.ONE) > 0 || right.value(resource).compareTo(BigInteger.ONE) > 0);
    }

    private boolean transferable(Proposal proposal, Resource resource) {
        return editable(proposal) && proposal.allocation.state() == ResourcePoolModels.AllocationState.ACTIVE
                && proposal.desired(resource).equals(proposal.reserved(resource))
                && proposal.ram.signum() > 0 && proposal.cpu.signum() > 0 && proposal.disk.signum() > 0;
    }

    private void preview(Proposal proposal, Resource resource, BigInteger value) {
        if (value.equals(proposal.value(resource))) return;
        BigInteger oldDelta = proposal.delta(resource);
        switch (resource) {
            case RAM -> proposal.ram = value;
            case CPU -> proposal.cpu = value;
            case DISK -> proposal.disk = value;
            case BACKUP -> throw new IllegalArgumentException("Backup Allocation Cannot Be Edited");
        }
        adjustTotal(resource, oldDelta, proposal.delta(resource));
        if (proposal.changed()) changedServers.add(proposal.allocation.serverId());
        else changedServers.remove(proposal.allocation.serverId());
    }

    void reset() {
        Proposal proposal = current();
        if (proposal == null || locked || proposal.busy || proposal.submitted) return;
        proposal.reset();
        updateTotals();
    }

    void discardAll() {
        if (locked) return;
        proposals.values().stream().filter(proposal -> !proposal.busy && !proposal.submitted).forEach(Proposal::reset);
        updateTotals();
    }

    void lock(boolean value) {
        locked = value;
    }

    boolean locked() {
        return locked;
    }

    List<Change> changes() {
        List<Change> changes = new ArrayList<>(changedServers.size());
        for (String id : changedServers) {
            Proposal proposal = proposals.get(id);
            boolean reduction = proposal.ram.compareTo(proposal.reservedRam) <= 0
                    && proposal.cpu.compareTo(proposal.reservedCpu) <= 0
                    && proposal.disk.compareTo(proposal.reservedDisk) <= 0;
            changes.add(new Change(id, proposal.allocation.revision(), proposal.ram, proposal.cpu, proposal.disk, reduction));
        }
        changes.sort(Comparator.comparing(Change::reduction).reversed().thenComparing(Change::serverId));
        return List.copyOf(changes);
    }

    boolean matches(Change change) {
        Proposal proposal = proposals.get(change.serverId());
        return proposal != null && proposal.allocation.revision().equals(change.revision())
                && proposal.ram.equals(change.ram()) && proposal.cpu.equals(change.cpu()) && proposal.disk.equals(change.disk());
    }

    boolean pending(Change change, UUID requestId) {
        ResourcePoolModels.Operation operation = ownedOperation(change, requestId);
        if (operation == null || operation.state() != ResourcePoolModels.OperationState.PENDING
                && operation.state() != ResourcePoolModels.OperationState.SETTLED) return false;
        ResourcePoolModels.Allocation allocation = proposals.get(change.serverId()).allocation;
        return allocation.state() == ResourcePoolModels.AllocationState.PENDING
                && requestId.equals(allocation.currentRequestId()) && allocation.reserved().equals(operation.reserved());
    }

    boolean unknown(Change change, UUID requestId) {
        ResourcePoolModels.Operation operation = ownedOperation(change, requestId);
        return operation != null && operation.state() == ResourcePoolModels.OperationState.UNKNOWN;
    }

    private ResourcePoolModels.Operation ownedOperation(Change change, UUID requestId) {
        Proposal proposal = proposals.get(change.serverId());
        if (proposal == null || requestId == null) return null;
        ResourcePoolModels.Allocation allocation = proposal.allocation;
        ResourcePoolModels.Progress progress = view.progress().get(requestId);
        if (progress == null || allocation.currentRequestId() != null
                && !requestId.equals(allocation.currentRequestId())) return null;
        ResourcePoolModels.Operation operation = progress.operation();
        boolean owned = operation.requestId().equals(requestId) && operation.serverId().equals(change.serverId())
                && operation.action() == ResourcePoolModels.Action.ASSIGN
                && allocation.nodeId().equals(operation.nodeId())
                && allocation.revision().equals(operation.allocationRevision())
                && !allocation.revision().equals(change.revision())
                && allocation.desired().equals(operation.desired())
                && number(operation.desired().ramMiB()).equals(change.ram())
                && number(operation.desired().cpuQuotaPercent()).equals(change.cpu())
                && number(operation.retained().diskMiB()).equals(change.disk())
                && allocation.retained().backupMiB().equals(operation.retained().backupMiB())
                && number(allocation.retained().diskMiB()).compareTo(change.disk()) >= 0;
        return owned ? operation : null;
    }

    boolean applied(Change change) {
        Proposal proposal = proposals.get(change.serverId());
        return proposal != null && !proposal.allocation.revision().equals(change.revision())
                && proposal.desiredRam.equals(change.ram()) && proposal.desiredCpu.equals(change.cpu())
                && proposal.desiredDisk.equals(change.disk());
    }

    boolean reductionSettled(Change change) {
        if (!change.reduction() || !applied(change)) return false;
        ResourcePoolModels.Allocation allocation = proposals.get(change.serverId()).allocation;
        return (allocation.state() == ResourcePoolModels.AllocationState.ACTIVE
                || allocation.state() == ResourcePoolModels.AllocationState.DISABLED)
                && number(allocation.reserved().ramMiB()).compareTo(change.ram()) <= 0
                && number(allocation.reserved().cpuQuotaPercent()).compareTo(change.cpu()) <= 0
                && number(allocation.effective().ramMiB()).compareTo(change.ram()) <= 0
                && number(allocation.effective().cpuQuotaPercent()).compareTo(change.cpu()) <= 0
                && number(allocation.retained().diskMiB()).compareTo(change.disk()) <= 0;
    }

    boolean changed() {
        return selected != null && changed(selected.serverId());
    }

    boolean changed(String serverId) {
        return changedServers.contains(serverId);
    }

    int changeCount() {
        return changedServers.size();
    }

    boolean hasChanges() {
        return !changedServers.isEmpty();
    }

    boolean hasPending() {
        return proposals.values().stream().anyMatch(proposal -> proposal.busy || proposal.submitted);
    }

    boolean canApply() {
        return selected != null && canApply(selected.serverId());
    }

    boolean canApply(String serverId) {
        Proposal proposal = proposals.get(serverId);
        return proposal != null && proposal.changed() && !hasPending()
                && proposal.allocation.editable()
                && proposal.ram.signum() > 0 && proposal.cpu.signum() > 0 && proposal.disk.signum() > 0
                && !waitingForCapacity(proposal);
    }

    boolean independentCapacity() {
        if (view == null) return false;
        for (Resource resource : List.of(Resource.RAM, Resource.CPU, Resource.DISK)) {
            if (increases.getOrDefault(resource, BigInteger.ZERO).add(held(resource)).compareTo(available(resource)) > 0) return false;
        }
        return true;
    }

    boolean waitingForCapacity(String serverId) {
        Proposal proposal = proposals.get(serverId);
        return proposal != null && proposal.changed() && waitingForCapacity(proposal);
    }

    private boolean waitingForCapacity(Proposal proposal) {
        return proposal.ram.compareTo(applyLimit(Resource.RAM, proposal)) > 0
                || proposal.cpu.compareTo(applyLimit(Resource.CPU, proposal)) > 0
                || proposal.disk.compareTo(applyLimit(Resource.DISK, proposal)) > 0;
    }

    boolean busy() {
        Proposal proposal = current();
        return proposal != null && proposal.busy;
    }

    boolean submitted() {
        Proposal proposal = current();
        return proposal != null && proposal.submitted;
    }

    boolean busy(String serverId) {
        Proposal proposal = proposals.get(serverId);
        return proposal != null && proposal.busy;
    }

    boolean submitted(String serverId) {
        Proposal proposal = proposals.get(serverId);
        return proposal != null && proposal.submitted;
    }

    boolean begin() {
        return selected != null && begin(selected.serverId());
    }

    boolean begin(String serverId) {
        if (!canApply(serverId)) return false;
        return markBusy(serverId);
    }

    boolean beginReduction(String serverId) {
        Proposal proposal = proposals.get(serverId);
        if (proposal == null || proposal.busy || proposal.submitted || !proposal.changed()
                || proposal.ram.signum() <= 0 || proposal.cpu.signum() <= 0
                || proposal.disk.signum() <= 0 || waitingForCapacity(proposal)
                || proposal.ram.compareTo(proposal.reservedRam) > 0
                || proposal.cpu.compareTo(proposal.reservedCpu) > 0
                || proposal.disk.compareTo(proposal.reservedDisk) > 0
                || !proposal.allocation.editable()) return false;
        return markBusy(serverId);
    }

    boolean beginIndependent(String serverId) {
        Proposal proposal = proposals.get(serverId);
        if (proposal == null || !independentCapacity() || proposal.busy || proposal.submitted || !proposal.changed()
                || proposal.ram.signum() <= 0 || proposal.cpu.signum() <= 0 || proposal.disk.signum() <= 0
                || waitingForCapacity(proposal)
                || !proposal.allocation.editable()) return false;
        return markBusy(serverId);
    }

    private boolean markBusy(String serverId) {
        Proposal proposal = proposals.get(serverId);
        proposal.busy = true;
        proposal.sentRevision = proposal.allocation.revision();
        return true;
    }

    ResourcePoolModels.Allocation allocation(String serverId) {
        Proposal proposal = proposals.get(serverId);
        return proposal == null ? null : proposal.allocation;
    }

    void finish(String serverId, boolean success) {
        Proposal proposal = proposals.get(serverId);
        if (proposal == null || proposal.sentRevision == null) return;
        proposal.busy = false;
        proposal.submitted = success && proposal.allocation.revision().equals(proposal.sentRevision);
        proposal.sentRevision = null;
    }

    void finish(boolean success) {
        if (selected != null) finish(selected.serverId(), success);
    }

    private void updateTotals() {
        changedServers.clear();
        proposals.forEach((id, proposal) -> {
            if (proposal.changed()) changedServers.add(id);
        });
        for (Resource resource : Resource.values()) {
            BigInteger increase = BigInteger.ZERO;
            BigInteger release = BigInteger.ZERO;
            for (Proposal proposal : proposals.values()) {
                BigInteger delta = proposal.delta(resource);
                increase = increase.add(delta.max(BigInteger.ZERO));
                release = release.add(delta.negate().max(BigInteger.ZERO));
            }
            increases.put(resource, increase);
            releases.put(resource, release);
        }
    }

    private void adjustTotal(Resource resource, BigInteger before, BigInteger after) {
        increases.put(resource, increases.getOrDefault(resource, BigInteger.ZERO)
                .subtract(before.max(BigInteger.ZERO)).add(after.max(BigInteger.ZERO)));
        releases.put(resource, releases.getOrDefault(resource, BigInteger.ZERO)
                .subtract(before.negate().max(BigInteger.ZERO)).add(after.negate().max(BigInteger.ZERO)));
    }

    static BigInteger number(String value) {
        return new BigInteger(value);
    }

    private static String resourceValue(ResourcePoolModels.Resources resources, Resource resource) {
        return switch (resource) {
            case RAM -> resources.ramMiB();
            case CPU -> resources.cpuQuotaPercent();
            case DISK -> resources.diskMiB();
            case BACKUP -> resources.backupMiB();
        };
    }
}
