package redxax.oxy.remotely.session;

import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.session.TerminalSessionManager.TargetStamp;
import redxax.oxy.remotely.session.TerminalSessionManager.ViewLease;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.api.unified.internal.StandardOutputStateParser;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Presentation;
import restudio.rescreen.platform.TaskScheduler;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Consumer;

public final class TerminalObservation implements AutoCloseable {
    public record Admission(TargetStamp stamp, BooleanSupplier selection, BooleanSupplier current, Function<Runnable, AutoCloseable> invalidation, String reason) {
        public Admission {
            Objects.requireNonNull(selection);
            Objects.requireNonNull(current);
            Objects.requireNonNull(invalidation);
            reason = reason == null ? "" : reason;
        }

        public Admission(TargetStamp stamp, BooleanSupplier current, Function<Runnable, AutoCloseable> invalidation, String reason) {
            this(stamp, current, current, invalidation, reason);
        }

        public boolean selected() {
            try { return stamp != null && selection.getAsBoolean(); }
            catch (RuntimeException unavailable) { return false; }
        }

        public static Admission unavailable(String reason) {
            return new Admission(null, () -> false, ignored -> () -> { }, reason);
        }

        public boolean available() {
            try { return stamp != null && current.getAsBoolean(); }
            catch (RuntimeException unavailable) { return false; }
        }
    }

    public record View(long revision, int lineNumber, String line, ServerScreenHost.ServerState state, String failure) { }
    public record Status(String currentState, boolean suspended, boolean installing) { }
    private record LogLine(int number, String text, long lifecycle, String operation, ServerScreenHost.ServerState state) { }
    private record Prepared(StandardOutputStateParser parser, ServerScreenHost.TerminalDataStream stream, boolean local) { }

    private final TargetStamp stamp;
    private final Object target;
    private final Consumer<TerminalObservation> retire;
    private final List<TerminalSession> sessions = new ArrayList<>();
    private volatile Admission admission;
    private ServerScreenHost host;
    private RemotelyServerApi api;
    private StandardOutputStateParser parser;
    private boolean localParser;
    private BiConsumer<Integer, String> listener;
    private long lifecycleGeneration;
    private final Consumer<ServerScreenHost.ServerState> stateListener = ignored -> {
        synchronized (this) { lifecycleGeneration++; }
    };
    private boolean listenerAttached;
    private final ArrayDeque<LogLine> pendingLines = new ArrayDeque<>();
    private boolean prepared;
    private boolean preparing;
    private TaskScheduler scheduler;
    private TaskScheduler.ScheduledTask retry;
    private boolean draining;
    private ServerScreenHost.TerminalDataStream stream;
    private boolean dataSource;
    private boolean dataOpening;
    private long dataGeneration;
    private long nextData;
    private long dataDelay = 1_000;
    private AutoCloseable invalidation;
    private AutoCloseable output;
    private TerminalWidget selected;
    private long outputGeneration;
    private volatile boolean bound;
    private volatile boolean closed;
    private volatile long generation;
    private volatile View latest = new View(0, 0, "", ServerScreenHost.ServerState.UNKNOWN, "");
    private Async<String> retained;
    private long outputRevision;
    private long retainedRevision;
    private long nextResources;
    private Async<Status> status;
    private long nextStatus;
    private Async<ServerScreenHost.LocalStatus> localStatus;
    private long nextLocalStatus;

    TerminalObservation(TargetStamp stamp, Object target, Consumer<TerminalObservation> retire) {
        this.stamp = stamp;
        this.target = target;
        this.retire = retire;
    }

    synchronized void retain(TerminalSession session) { sessions.add(session); }
    synchronized boolean release(TerminalSession session) { sessions.remove(session); return sessions.isEmpty(); }
    public boolean bound() { return bound; }
    public boolean current() { return !closed && admission != null && admission.available(); }
    public TargetStamp stamp() { return stamp; }
    public long generation() { return generation; }
    public View latest() { return latest; }

    public void bind(ServerScreenHost host, RemotelyServerApi api, Admission admission, ViewLease lease) {
        if (!register(host, api, admission)) return;
        synchronized (this) {
            if (closed) return;
            scheduler = TaskSchedulers.current();
            retry = scheduler.scheduleAtFixedRate(() -> {
                try { tick(System.currentTimeMillis()); }
                catch (RuntimeException failure) {
                    synchronized (TerminalObservation.this) { if (!closed) recordDataFailure(failure); }
                }
            }, Duration.ofSeconds(1), Duration.ofSeconds(1));
        }
        prepare(lease);
    }

    private boolean register(ServerScreenHost host, RemotelyServerApi api, Admission admission) {
        synchronized (this) {
            if (closed) return false;
            if (!stamp.equals(admission.stamp()) || !admission.available()) throw new SecurityException("Terminal Target Authority Changed");
            if (bound) return false;
            bound = true;
            this.host = host;
            this.api = api;
            this.admission = admission;
        }
        AutoCloseable registration = admission.invalidation().apply(() -> {
            if (!current()) host.application().execute(() -> { if (!current()) retire.accept(this); });
        });
        boolean retired;
        synchronized (this) {
            retired = closed;
            if (!retired) invalidation = registration;
        }
        if (retired) { closeOwned(registration); return false; }
        if (!current()) { retire.accept(this); return false; }
        BiConsumer<Integer, String> receiving;
        synchronized (this) {
            if (!current()) return false;
            long expected = generation;
            listener = receiving = (number, line) -> receive(expected, number, line);
        }
        if (target != null) {
            host.addStateListener(target, stateListener);
            host.attachOutputParser(target, receiving);
            synchronized (this) {
                retired = closed;
                if (!retired) listenerAttached = true;
            }
            if (retired) {
                host.removeStateListener(target, stateListener);
                host.detachOutputParser(target, receiving);
                return false;
            }
        }
        return true;
    }

    private void prepare(ViewLease lease) {
        long expected;
        BiConsumer<Integer, String> receiving;
        synchronized (this) {
            if (closed || preparing || !lease.current()) return;
            preparing = true;
            expected = generation;
            receiving = listener;
        }
        Async.supplyAsync(() -> {
            if (!lease.current() || generation != expected) throw new SecurityException("Terminal View Is No Longer Current");
            StandardOutputStateParser parser = target == null ? null : host.standardParser(target);
            boolean local = parser != null && host.isLocal(target);
            var server = target == null ? null : host.serverView(target);
            ServerScreenHost.TerminalDataStream stream = server == null ? null : host.terminalDataStream(api, server);
            try {
                if (stream == null && target != null) stream = host.dataStream(target, receiving);
                if (stream != null && !stream.ownedSubscription()) throw new UnsupportedOperationException("Owned Terminal Data Subscription Is Unavailable");
                if (target != null) retainedOutput();
                if (!lease.current() || generation != expected) throw new SecurityException("Terminal View Is No Longer Current");
                return new Prepared(parser, stream, local);
            } catch (RuntimeException failure) {
                if (stream != null) stream.stop();
                throw failure;
            }
        }).whenComplete((value, failure) -> scheduler.execute(() -> {
            try {
                if (closed || generation != expected || !current() || !lease.current()) {
                    if (value != null && value.stream() != null) value.stream().stop();
                    return;
                }
                synchronized (this) {
                    if (failure != null) recordDataFailure(failure);
                    parser = value == null ? null : value.parser();
                    localParser = value != null && value.local();
                    prepared = failure == null && value != null;
                    dataSource = value != null && value.stream() != null;
                }
                if (dataSource) {
                    if (listenerAttached) {
                        host.detachOutputParser(target, listener);
                        listenerAttached = false;
                    }
                    refreshOutput();
                    startData(value.stream());
                }
                drain();
            } catch (RuntimeException problem) {
                synchronized (this) {
                    if (!closed && generation == expected) {
                        prepared = false;
                        recordDataFailure(problem);
                    }
                }
                if (value != null && value.stream() != null) value.stream().stop();
            } finally {
                synchronized (this) { if (generation == expected) preparing = false; }
            }
        }));
    }

    private void receive(long expected, Integer number, String line) {
        if (line == null) return;
        synchronized (this) {
            if (closed || generation != expected) return;
            pendingLines.addLast(new LogLine(number == null ? 0 : number, line, lifecycleGeneration, host.activeOperationId(target), host.state(target)));
            outputRevision++;
        }
        drain();
    }

    private void drain() {
        long expected;
        synchronized (this) {
            if (closed || !prepared || draining || pendingLines.isEmpty()) return;
            draining = true;
            expected = generation;
        }
        Async.supplyAsync(() -> {
            while (true) {
                LogLine line;
                StandardOutputStateParser selected;
                if (!current()) {
                    synchronized (this) { draining = false; }
                    return null;
                }
                synchronized (this) {
                    if (closed || generation != expected) {
                        draining = false;
                        return null;
                    }
                    line = pendingLines.pollFirst();
                    if (line == null) {
                        draining = false;
                        return null;
                    }
                    selected = parser;
                }
                ServerScreenHost.ServerState state;
                try { state = host.state(target); }
                catch (RuntimeException failure) { state = latest.state(); }
                if (!current()) {
                    synchronized (this) { draining = false; }
                    return null;
                }
                synchronized (this) {
                    if (closed || generation != expected) {
                        draining = false;
                        return null;
                    }
                    latest = new View(latest.revision() + 1, line.number(), line.text(), state, "");
                }
                if (selected != null) synchronized (selected) {
                    synchronized (this) {
                        if (current() && generation == expected && lifecycleGeneration == line.lifecycle()
                                && Objects.equals(line.operation(), host.activeOperationId(target)) && line.state() == host.state(target)
                                && (!localParser || line.state() == ServerScreenHost.ServerState.STARTING || line.state() == ServerScreenHost.ServerState.RUNNING)) {
                            selected.accept(line.number(), line.text());
                        }
                    }
                }
            }
        }).whenComplete((ignored, failure) -> {
            if (failure == null) return;
            synchronized (this) {
                draining = false;
                if (!closed && generation == expected) recordDataFailure(failure);
            }
            drain();
        });
    }

    public void tick(long now) {
        long expected;
        long request;
        ViewLease lease;
        synchronized (this) {
            if (!current() || preparing || now < nextData || sessions.isEmpty()) return;
            lease = prepared ? null : sessions.stream().map(TerminalSession::lease).filter(Objects::nonNull).filter(ViewLease::current).findFirst().orElse(null);
        }
        if (lease != null) { prepare(lease); return; }
        synchronized (this) {
            if (!prepared || !dataSource || !current() || stream != null || dataOpening || now < nextData || sessions.isEmpty()) return;
            dataOpening = true;
            expected = generation;
            request = ++dataGeneration;
        }
        Async.supplyAsync(() -> {
            ServerScreenHost.TerminalDataStream opened = host.terminalDataStream(api, host.serverView(target));
            if (opened == null && target != null) opened = host.dataStream(target, listener);
            if (opened == null) throw new IllegalStateException("Server Data Subscription Is Unavailable");
            if (!opened.ownedSubscription()) {
                opened.stop();
                throw new IllegalStateException("Server Data Subscription Is Unavailable");
            }
            return opened;
        }).whenComplete((opened, failure) -> scheduler.execute(() -> {
            synchronized (this) {
                if (closed || generation != expected || dataGeneration != request || !current()) {
                    if (opened != null) opened.stop();
                    return;
                }
                if (failure != null) {
                    dataOpening = false;
                    recordDataFailure(failure);
                    return;
                }
            }
            startData(opened);
        }));
    }

    private void startData(ServerScreenHost.TerminalDataStream opened) {
        long expected;
        boolean canceled;
        synchronized (this) {
            canceled = !current();
            if (!canceled) stream = opened;
            dataOpening = false;
            expected = ++dataGeneration;
        }
        if (canceled) { opened.stop(); return; }
        Async<Void> lifetime;
        try {
            lifetime = opened.stream((number, line) -> {
                synchronized (TerminalObservation.this) {
                    if (closed || stream != opened || dataGeneration != expected || line == null) return;
                    dataDelay = 1_000;
                    pendingLines.addLast(new LogLine(number == null ? 0 : number, line, lifecycleGeneration, host.activeOperationId(target), host.state(target)));
                    outputRevision++;
                }
                drain();
            });
        } catch (RuntimeException failure) { lifetime = Async.failed(failure); }
        lifetime.whenComplete((ignored, failure) -> {
            synchronized (TerminalObservation.this) {
                if (stream != opened || dataGeneration != expected) return;
                stream = null;
                dataGeneration++;
                recordDataFailure(failure);
            }
            try { opened.stop(); }
            finally { if (!current() && !closed) host.application().execute(() -> { if (!current()) retire.accept(this); }); }
        });
    }

    private void recordDataFailure(Throwable failure) {
        String reason = failure == null ? "Server Data Connection Ended" : failure.getMessage();
        if (reason == null || reason.isBlank()) reason = "Server Data Connection Ended";
        latest = new View(latest.revision() + 1, latest.lineNumber(), latest.line(), latest.state(), reason);
        nextData = System.currentTimeMillis() + dataDelay;
        dataDelay = Math.min(15_000, dataDelay * 2);
    }

    public synchronized void refreshOutput() {
        TerminalWidget next = !dataSource ? sessions.stream().map(TerminalSession::getTerminalWidget).filter(Objects::nonNull).findFirst().orElse(null) : null;
        if (next == selected) return;
        outputGeneration++;
        closeOwned(output);
        output = null;
        selected = next;
        if (next != null && current()) {
            long expected = outputGeneration;
            output = host.observeTerminalOutput(target, next, action -> {
                synchronized (TerminalObservation.this) {
                    if (current() && outputGeneration == expected && selected == next) action.run();
                }
            });
        }
    }

    public Async<Status> status() {
        Async<Status> result;
        synchronized (this) {
            if (!current()) return Async.failed(new SecurityException("Terminal Target Authority Changed"));
            long now = System.currentTimeMillis();
            if (status != null && (!status.isDone() || now < nextStatus)) return status;
            nextStatus = now + (Presentation.active() ? 2_000 : 5_000);
            status = result = Async.pending();
        }
        long expected = generation;
        Async<ServerModels.ServerStatus> request;
        try { request = host.serverStatus(api, host.serverView(target)); }
        catch (RuntimeException failure) { result.fail(failure); return result; }
        request.whenComplete((value, failure) -> {
            if (!current() || generation != expected) result.fail(new SecurityException("Terminal Target Authority Changed"));
            else if (failure != null) result.fail(failure);
            else if (value == null) result.complete(null);
            else {
                Status snapshot = new Status(value.currentState, value.suspended, value.installing);
                synchronized (TerminalObservation.this) {
                    if (current() && generation == expected) {
                        latest = new View(latest.revision() + 1, latest.lineNumber(), latest.line(), ServerScreenHost.ServerState.parse(snapshot.currentState()), latest.failure());
                    }
                }
                result.complete(snapshot);
            }
        });
        return result;
    }

    public Async<ServerScreenHost.LocalStatus> localStatus() {
        Async<ServerScreenHost.LocalStatus> result;
        synchronized (this) {
            if (!current()) return Async.failed(new SecurityException("Terminal Target Authority Changed"));
            long now = System.currentTimeMillis();
            if (localStatus != null && (!localStatus.isDone() || now < nextLocalStatus)) return localStatus;
            nextLocalStatus = now + 2_000;
            localStatus = result = Async.pending();
        }
        long expected = generation;
        Async<ServerScreenHost.LocalStatus> request;
        try { request = host.localStatus(target); }
        catch (RuntimeException failure) { result.fail(failure); return result; }
        request.whenComplete((value, failure) -> {
            if (!current() || generation != expected) result.fail(new SecurityException("Terminal Target Authority Changed"));
            else if (failure != null) result.fail(failure);
            else {
                if (value != null) value.apply(() -> {
                    synchronized (TerminalObservation.this) {
                        if (current() && generation == expected) {
                            latest = new View(latest.revision() + 1, latest.lineNumber(), latest.line(), ServerScreenHost.ServerState.parse(value.state()), latest.failure());
                        }
                    }
                });
                result.complete(value);
            }
        });
        return result;
    }

    public synchronized boolean resourcesDue(long now) {
        if (!current() || now < nextResources) return false;
        nextResources = now + 7_500;
        return true;
    }

    public Async<String> retainedOutput() {
        Async<String> result;
        synchronized (this) {
            if (!current()) return Async.failed(new SecurityException("Terminal Target Authority Changed"));
            if (retained != null && (!retained.isDone() || retainedRevision == outputRevision)) return retained;
            retainedRevision = outputRevision;
            retained = result = Async.pending();
        }
        long expected = generation;
        Async<String> request;
        try {
            var server = host.serverView(target);
            request = server == null ? Async.completed("") : host.retainedTerminalOutput(api, server);
        } catch (RuntimeException failure) { result.fail(failure); return result; }
        request.whenComplete((text, failure) -> {
            if (!current() || generation != expected) result.fail(new SecurityException("Terminal Target Authority Changed"));
            else if (failure != null) result.fail(failure);
            else result.complete(text == null ? "" : text);
        });
        return result;
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
            generation++;
            pendingLines.clear();
        }
        try {
            try { if (retry != null) retry.cancel(); }
            finally {
                try {
                    try { if (target != null && host != null) host.removeStateListener(target, stateListener); }
                    finally { closeOwned(output); }
                }
                finally {
                    try { if (listenerAttached && target != null && listener != null && host != null) host.detachOutputParser(target, listener); }
                    finally {
                        try { if (stream != null) stream.stop(); }
                        finally { closeOwned(invalidation); }
                    }
                }
            }
        } finally {
            retry = null;
            output = null;
            selected = null;
            stream = null;
            parser = null;
            listener = null;
            if (retained != null && !retained.isDone()) retained.fail(new SecurityException("Terminal Observation Retired"));
            if (status != null && !status.isDone()) status.fail(new SecurityException("Terminal Observation Retired"));
            if (localStatus != null && !localStatus.isDone()) localStatus.fail(new SecurityException("Terminal Observation Retired"));
        }
    }

    private static void closeOwned(AutoCloseable subscription) {
        if (subscription == null) return;
        try { subscription.close(); }
        catch (Exception failure) { throw new IllegalStateException("Terminal Subscription Could Not Be Closed", failure); }
    }
}
