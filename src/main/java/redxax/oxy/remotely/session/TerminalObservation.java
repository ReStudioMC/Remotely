package redxax.oxy.remotely.session;

import redxax.oxy.remotely.RemotelyServerApi;
import redxax.oxy.remotely.session.TerminalSessionManager.TargetStamp;
import redxax.oxy.remotely.ui.server.ServerScreenHost;
import restudio.rebase.api.unified.internal.StandardOutputStateParser;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.ui.widgets.TerminalWidget;
import restudio.rescreen.platform.Async;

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

    private final TargetStamp stamp;
    private final Object target;
    private final Consumer<TerminalObservation> retire;
    private final List<TerminalSession> sessions = new ArrayList<>();
    private volatile Admission admission;
    private ServerScreenHost host;
    private RemotelyServerApi api;
    private StandardOutputStateParser parser;
    private BiConsumer<Integer, String> listener;
    private boolean listenerAttached;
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

    public void bind(ServerScreenHost host, RemotelyServerApi api, Admission admission) {
        synchronized (this) {
            if (closed) return;
            if (!stamp.equals(admission.stamp()) || !admission.available()) throw new SecurityException("Terminal Target Authority Changed");
            if (bound) return;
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
        if (retired) { closeOwned(registration); return; }
        if (!current()) { retire.accept(this); return; }
        StandardOutputStateParser preparedParser = target == null ? null : host.standardParser(target);
        BiConsumer<Integer, String> preparedListener;
        synchronized (this) {
            if (!current()) return;
            long expected = generation;
            parser = preparedParser;
            preparedListener = (number, line) -> {
                synchronized (TerminalObservation.this) {
                    if (!current() || generation != expected || line == null) return;
                    outputRevision++;
                    latest = new View(latest.revision() + 1, number == null ? 0 : number, line, host.state(target), "");
                }
                if (preparedParser != null) synchronized (preparedParser) {
                    if (current() && generation == expected) preparedParser.accept(number, line);
                }
            };
            listener = preparedListener;
        }
        var server = target == null ? null : host.serverView(target);
        ServerScreenHost.TerminalDataStream opened = server == null ? null : host.terminalDataStream(api, server);
        if (opened == null && target != null) opened = host.dataStream(target, preparedListener);
        if (opened == null) {
            synchronized (this) {
                if (current() && target != null) {
                    host.attachOutputParser(target, preparedListener);
                    listenerAttached = true;
                }
            }
            return;
        }
        if (!opened.ownedSubscription()) throw new UnsupportedOperationException("Owned Terminal Data Subscription Is Unavailable");
        synchronized (this) { dataSource = true; }
        startData(opened);
    }

    public void tick(long now) {
        synchronized (this) {
            if (!dataSource || !current() || stream != null || dataOpening || now < nextData || sessions.isEmpty()) return;
            dataOpening = true;
        }
        try {
            ServerScreenHost.TerminalDataStream opened = host.terminalDataStream(api, host.serverView(target));
            if (opened == null || !opened.ownedSubscription()) throw new IllegalStateException("Server Data Subscription Is Unavailable");
            startData(opened);
        } catch (RuntimeException failure) {
            synchronized (this) { dataOpening = false; recordDataFailure(failure); }
        }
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
                BiConsumer<Integer, String> receiving;
                synchronized (TerminalObservation.this) {
                    if (!current() || stream != opened || dataGeneration != expected) return;
                    dataDelay = 1_000;
                    receiving = listener;
                }
                if (receiving != null) receiving.accept(number, line);
            });
        } catch (RuntimeException failure) { lifetime = Async.failed(failure); }
        lifetime.whenComplete((ignored, failure) -> {
            synchronized (TerminalObservation.this) {
                if (stream != opened || dataGeneration != expected) return;
                stream = null;
                dataGeneration++;
                recordDataFailure(failure);
            }
            opened.stop();
            if (!current() && !closed) host.application().execute(() -> { if (!current()) retire.accept(this); });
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
            nextStatus = now + 2_000;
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
                synchronized (TerminalObservation.this) {
                    if (current() && generation == expected && value != null && value.current()) {
                        latest = new View(latest.revision() + 1, latest.lineNumber(), latest.line(), ServerScreenHost.ServerState.parse(value.state()), latest.failure());
                    }
                }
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
        }
        try {
            try { closeOwned(output); }
            finally {
                try { if (listenerAttached && target != null && listener != null && host != null) host.detachOutputParser(target, listener); }
                finally {
                    try { if (stream != null) stream.stop(); }
                    finally { closeOwned(invalidation); }
                }
            }
        } finally {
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
