package redxax.oxy.remotely.web.platform;

import com.google.gson.JsonObject;
import restudio.rebase.backend.ResourceUsage;
import restudio.rebase.restudio.api.models.ServerModels;
import restudio.rebase.restudio.live.LiveSession;
import restudio.rebase.restudio.live.LiveStatistics;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.Clock;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

final class BrowserLiveMetrics implements AutoCloseable {
    private static final long SAMPLE_MILLIS = 15_000;
    private final Clock clock;
    private final Supplier<Async<LiveStatistics.Snapshot>> fallback;
    private final List<AutoCloseable> subscriptions = new ArrayList<>();
    private final LiveStatistics statistics = new LiveStatistics();
    private boolean restored;
    private long sampledAt;
    private long retryAt;
    private Throwable lastFailure;
    private Async<LiveStatistics.Snapshot> pending;
    private Async<LiveStatistics.Snapshot> source;
    private boolean closed;

    BrowserLiveMetrics(LiveSession session, Clock clock, Supplier<Async<LiveStatistics.Snapshot>> fallback) {
        Objects.requireNonNull(session);
        this.clock = Objects.requireNonNull(clock);
        this.fallback = Objects.requireNonNull(fallback);
        try {
            subscriptions.add(session.legacy("stats", this::acceptStats));
            subscriptions.add(session.legacy("status", this::acceptStatus));
            subscriptions.add(session.onState(connected -> {
                synchronized (this) {
                    if (closed) return;
                    if (!connected) {
                        sampledAt = clock.millis() - SAMPLE_MILLIS;
                        restored = false;
                    }
                }
                if (connected) session.sendLegacy("send stats", List.of());
            }));
            session.start();
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    Async<ResourceUsage> usage() {
        return read().thenApply(LiveStatistics.Snapshot::usage);
    }

    Async<ServerModels.ServerStats> resources() {
        return read().thenApply(LiveStatistics.Snapshot::resources);
    }

    private synchronized Async<LiveStatistics.Snapshot> read() {
        if (closed) return Async.failed(new Async.Cancellation());
        long now = clock.millis();
        LiveStatistics.Snapshot sample = statistics.snapshot();
        if (restored && sample != null && now - sampledAt < SAMPLE_MILLIS) return Async.completed(sample);
        if (pending != null) return view(pending);
        if (now < retryAt) return sample == null ? Async.failed(lastFailure == null
                ? new IllegalStateException("Server Statistics Are Unavailable") : lastFailure) : Async.completed(sample);
        retryAt = now + SAMPLE_MILLIS;
        long generation = statistics.revision();
        long stateGeneration = statistics.stateRevision();
        Async<LiveStatistics.Snapshot> result = Async.pending();
        pending = result;
        try {
            source = Objects.requireNonNull(fallback.get());
            source.whenComplete((value, failure) -> finish(result, generation, stateGeneration, value, failure));
        } catch (RuntimeException failure) {
            finish(result, generation, stateGeneration, null, failure);
        }
        return view(result);
    }

    private synchronized void finish(Async<LiveStatistics.Snapshot> request, long generation, long stateGeneration, LiveStatistics.Snapshot value, Throwable failure) {
        if (closed || pending != request) return;
        source = null;
        pending = null;
        LiveStatistics.Snapshot sample = statistics.snapshot();
        if (failure == null) {
            try {
                sample = statistics.merge(value, generation, stateGeneration);
                restored = true;
                sampledAt = clock.millis();
                lastFailure = null;
                request.complete(sample);
                return;
            } catch (RuntimeException invalid) {
                failure = invalid;
            }
        }
        lastFailure = failure;
        if (statistics.revision() != generation && sample != null) request.complete(sample);
        else request.fail(failure);
    }

    private synchronized void acceptStats(JsonObject message) {
        if (closed) return;
        try {
            if (statistics.acceptStats(message)) {
                sampledAt = clock.millis();
                lastFailure = null;
            }
        } catch (RuntimeException ignored) {
        }
    }

    private synchronized void acceptStatus(JsonObject message) {
        if (closed) return;
        try {
            statistics.acceptStatus(message);
        } catch (RuntimeException ignored) {
        }
    }

    private static <T> Async<T> view(Async<T> request) {
        Async<T> result = Async.pending();
        request.whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        subscriptions.forEach(BrowserLiveMetrics::release);
        subscriptions.clear();
        if (source != null) source.cancel();
        if (pending != null) pending.cancel();
        source = null;
        pending = null;
        statistics.clear();
    }

    private static void release(AutoCloseable subscription) {
        try {
            subscription.close();
        } catch (Exception ignored) {
        }
    }
}
