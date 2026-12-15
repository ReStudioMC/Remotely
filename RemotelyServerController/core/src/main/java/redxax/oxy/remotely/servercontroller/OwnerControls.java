package redxax.oxy.remotely.servercontroller;

import restudio.rebase.collaboration.CollaborationOwnerControls;
import restudio.rebase.collaboration.CollaborationOwnerControls.Envelope;
import restudio.rebase.collaboration.CollaborationOwnerControls.Reply;
import restudio.rebase.collaboration.OwnerControlsWire;
import restudio.rebase.collaboration.ServerCollaborationRuntime;
import restudio.rebase.controller.ControllerBinding;
import restudio.rebase.controller.ControllerOperation;
import restudio.rebase.process.ManagedControllerJournal;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

final class OwnerControls implements CollaborationOwnerControls.Handler {
    private static final String FEATURE = "collaboration";
    private final ServerCollaborationRuntime runtime;
    private final Supplier<ControllerBinding> binding;
    private final CollaborationOwnerControls.Authorizer authorizer;
    private final BooleanSupplier active;
    private final Clock clock;
    private final Executor worker;
    private final ManagedControllerJournal<Receipt> journal;
    private final Set<String> running = new HashSet<>();
    private Async<Void> drain;

    private record Receipt(String digest, String action, ControllerOperation.State state, long created) { }

    OwnerControls(ServerCollaborationRuntime runtime, Supplier<ControllerBinding> binding, CollaborationOwnerControls.Authorizer authorizer,
                  BooleanSupplier active, Clock clock, Executor worker, Path journalDirectory) throws IOException {
        this.runtime = runtime;
        this.binding = binding;
        this.authorizer = authorizer;
        this.active = active;
        this.clock = clock;
        this.worker = worker;
        journal = new ManagedControllerJournal<>(journalDirectory, Receipt.class, UnaryOperator.identity());
        long cutoff = clock.millis() - 7 * 24 * 60 * 60 * 1000L;
        for (String id : journal.ids()) {
            Receipt receipt = journal.read(id).orElse(null);
            if (receipt != null && receipt.created() < cutoff) journal.remove(id);
        }
    }

    @Override public Async<Reply> handle(Envelope envelope) {
        if (!active.getAsBoolean()) return Async.failed(new SecurityException("RemotelyLink Hosting Has Ended"));
        CollaborationOwnerControls.Authorizer current = value -> {
            if (!active.getAsBoolean()) return Async.failed(new SecurityException("RemotelyLink Hosting Has Ended"));
            return authorizer.require(value);
        };
        if (envelope.command() instanceof CollaborationOwnerControls.Snapshot && envelope.access() == CollaborationOwnerControls.Access.READ) {
            return runtime.ownerProjection(binding.get(), envelope, current).thenApply(value -> new Reply(null, value));
        }
        if (envelope.access() == CollaborationOwnerControls.Access.READ) {
            return runtime.ownerReceipt(binding.get(), envelope, current).thenCompose(ignored -> work(() -> read(envelope)));
        }
        return runtime.ownerProjection(binding.get(), envelope, current).thenCompose(ignored -> work(() -> admit(envelope, current)));
    }

    private synchronized Reply read(Envelope envelope) throws IOException {
        Receipt original = existing(envelope);
        if (original != null) return reply(envelope, original);
        if (envelope.executionExpiresAt() == null || clock.millis() < Long.parseLong(envelope.executionExpiresAt())) {
            throw new IOException("Original Owner Control Admission Is Still Pending");
        }
        Receipt rejected = new Receipt(envelope.digest(), action(envelope), ControllerOperation.State.EXPIRED, clock.millis());
        journal.write(envelope.request().id(), rejected);
        return reply(envelope, rejected);
    }

    private synchronized Reply admit(Envelope envelope, CollaborationOwnerControls.Authorizer current) throws IOException {
        Receipt original = existing(envelope);
        if (original != null) return reply(envelope, original);
        if (running.size() >= 32) throw new IOException("RemotelyLink Owner Controls Are Busy");
        String id = envelope.request().id();
        Receipt accepted = new Receipt(envelope.digest(), action(envelope), ControllerOperation.State.ACCEPTED, clock.millis());
        journal.write(id, accepted);
        running.add(id);
        Reply admission = reply(envelope, accepted);
        runtime.ownerCommand(binding.get(), envelope, current).whenComplete((value, failure) -> work(() -> {
            try {
                ControllerOperation.State outcome = failure == null ? ControllerOperation.State.SUCCEEDED : ControllerOperation.State.RECOVERY;
                journal.write(id, new Receipt(accepted.digest(), accepted.action(), outcome, accepted.created()));
            } finally {
                Async<Void> settled;
                synchronized (this) {
                    running.remove(id);
                    settled = running.isEmpty() ? drain : null;
                }
                if (settled != null) settled.complete(null);
            }
            return null;
        }));
        return admission;
    }

    private Receipt existing(Envelope envelope) throws IOException {
        if (!active.getAsBoolean() || Long.parseLong(envelope.expiresAt()) <= clock.millis() || !OwnerControlsWire.digest(envelope).equals(envelope.digest())) {
            throw new SecurityException("RemotelyLink Owner Access Changed");
        }
        Receipt existing = journal.read(envelope.request().id()).orElse(null);
        if (existing != null && !existing.digest().equals(envelope.digest())) throw new SecurityException("RemotelyLink Owner Request Identity Changed");
        return existing;
    }

    private Reply reply(Envelope envelope, Receipt receipt) {
        if (receipt.state() == ControllerOperation.State.EXPIRED) {
            CollaborationOwnerControls.Host host = envelope.host();
            var original = new CollaborationOwnerControls.Request(envelope.binding(), envelope.request(), host.sessionId(), host.generation(), host.revision(), envelope.command());
            return new Reply(null, null, new CollaborationOwnerControls.Rejected(original, "RemotelyLink Did Not Start The Action"));
        }
        ControllerOperation.State state = receipt.state();
        if (state == ControllerOperation.State.ACCEPTED && !running.contains(envelope.request().id())) state = ControllerOperation.State.RECOVERY;
        String revision = state == ControllerOperation.State.ACCEPTED ? "1" : "2";
        String detail = state == ControllerOperation.State.RECOVERY ? "The Owner Action Outcome Requires Review" : "";
        return new Reply(new ControllerOperation(envelope.request().id(), envelope.binding().scope(), FEATURE, receipt.action(), revision, state,
                state == ControllerOperation.State.SUCCEEDED ? 100 : 0, detail), null);
    }

    private static String action(Envelope envelope) {
        return switch (envelope.command()) {
            case CollaborationOwnerControls.Accept ignored -> "owner.accept";
            case CollaborationOwnerControls.Deny ignored -> "owner.deny";
            case CollaborationOwnerControls.Disconnect ignored -> "owner.disconnect";
            case CollaborationOwnerControls.Review ignored -> "owner.review";
            case CollaborationOwnerControls.Approve ignored -> "owner.approve";
            case CollaborationOwnerControls.RevokeAllowance ignored -> "owner.revoke-allowance";
            case CollaborationOwnerControls.Snapshot ignored -> throw new IllegalArgumentException("Owner Snapshot Is Read Only");
        };
    }

    synchronized Async<Void> retire() {
        if (drain == null) drain = running.isEmpty() ? Async.completed(null) : Async.pending();
        return drain;
    }

    private <T> Async<T> work(Work<T> task) {
        Async<T> result = Async.pending();
        try {
            worker.execute(() -> {
                try { result.complete(task.run()); }
                catch (Exception failure) { result.fail(failure); }
            });
        } catch (RuntimeException failure) { result.fail(failure); }
        return result;
    }

    @FunctionalInterface
    private interface Work<T> { T run() throws IOException; }
}
