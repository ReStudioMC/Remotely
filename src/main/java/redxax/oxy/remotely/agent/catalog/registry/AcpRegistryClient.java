package redxax.oxy.remotely.agent.catalog.registry;

import redxax.oxy.remotely.agent.catalog.AgentDirectory.HostAvailability;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpResponse;
import restudio.rescreen.platform.http.HttpTransport;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

public final class AcpRegistryClient {
    public static final String SOURCE = "https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json";
    public static final Duration TIMEOUT = Duration.ofSeconds(20);
    public enum TransportPolicy { BOUNDED_CANCELLABLE_NO_REDIRECT, UNKNOWN }

    public record Response(boolean unchanged, String etag, byte[] bytes) {
        public Response { bytes = bytes.clone(); }
        @Override public byte[] bytes() { return bytes.clone(); }
    }

    private final HttpTransport transport;
    private final TaskScheduler scheduler;
    private final HostAvailability availability;

    public AcpRegistryClient(HttpTransport transport, TaskScheduler scheduler, HostAvailability availability, TransportPolicy policy) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        Objects.requireNonNull(availability, "availability");
        Objects.requireNonNull(policy, "policy");
        this.availability = policy == TransportPolicy.BOUNDED_CANCELLABLE_NO_REDIRECT ? availability
                : HostAvailability.unavailable("Registry Fetch Requires A Cancellable HTTP Transport With A Two MiB Response Limit And No Redirects");
    }

    public HostAvailability availability() { return availability; }

    public Async<Response> fetch(String etag) {
        if (!availability.available()) return Async.failed(new IllegalStateException(availability.reason()));
        if (!validEtag(etag)) return Async.failed(new IllegalArgumentException("Registry Validator Is Invalid"));
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(SOURCE)).timeout(TIMEOUT).GET().header("Accept", "application/json");
        if (!etag.isEmpty()) builder.header("If-None-Match", etag);
        Async<Response> result = Async.pending();
        Async<?>[] network = new Async<?>[1];
        TaskScheduler.ScheduledTask timer;
        try {
            timer = scheduler.schedule(() -> {
                result.fail(new IllegalStateException("Registry Fetch Timed Out"));
                synchronized (network) { if (network[0] != null) network[0].cancel(); }
            }, TIMEOUT);
        } catch (RuntimeException failure) {
            return Async.failed(new IllegalStateException("Registry Fetch Requires A Working Timeout Scheduler", failure));
        }
        result.onCancel(() -> {
            synchronized (network) { if (network[0] != null) network[0].cancel(); }
        });
        result.whenComplete((value, failure) -> timer.cancel());
        if (result.isDone()) return result;
        try {
            Async<HttpResponse<byte[]>> pending = transport.sendAsync(builder.build(), bytes -> {
                if (bytes == null) throw new IllegalArgumentException("Registry Response Is Missing");
                if (bytes.length > AcpRegistryParser.MAX_BYTES) throw new IllegalArgumentException("Registry Response Exceeds Its Byte Limit");
                return bytes;
            });
            synchronized (network) {
                network[0] = pending;
                if (result.isDone()) pending.cancel();
            }
            pending.whenComplete((response, failure) -> {
                if (result.isDone()) return;
                if (failure != null) {
                    result.fail(new IllegalStateException("Registry Fetch Failed. Check Network Access And Retry", failure));
                    return;
                }
                try {
                    if (response == null) throw new IllegalStateException("Registry Fetch Returned No Response");
                    if (response.statusCode() == 304) {
                        if (etag.isEmpty()) throw new IllegalStateException("Registry Returned An Unexpected Not Modified Response");
                        result.complete(new Response(true, etag, new byte[0]));
                        return;
                    }
                    if (response.statusCode() != 200) throw new IllegalStateException("Registry Returned HTTP " + response.statusCode());
                    String contentType = response.headers().firstValue("Content-Type").orElse("");
                    if (!contentType.isEmpty() && !contentType.toLowerCase(Locale.ROOT).split(";", 2)[0].strip().equals("application/json")) {
                        throw new IllegalStateException("Registry Did Not Return JSON");
                    }
                    String validator = response.headers().firstValue("ETag").orElse("");
                    if (!validEtag(validator)) throw new IllegalStateException("Registry Returned An Invalid Validator");
                    byte[] bytes = response.body();
                    if (bytes == null || bytes.length == 0 || bytes.length > AcpRegistryParser.MAX_BYTES) {
                        throw new IllegalStateException("Registry Response Is Empty Or Too Large");
                    }
                    result.complete(new Response(false, validator, bytes));
                } catch (RuntimeException rejected) {
                    result.fail(rejected);
                }
            });
        } catch (RuntimeException failure) {
            result.fail(failure);
        }
        return result;
    }

    private static boolean validEtag(String value) {
        if (value == null || value.length() > 256) return false;
        if (value.isEmpty()) return true;
        int start = value.startsWith("W/") ? 2 : 0;
        if (value.length() - start < 2 || value.charAt(start) != '"' || value.charAt(value.length() - 1) != '"') return false;
        for (int index = start + 1; index < value.length() - 1; index++) {
            char next = value.charAt(index);
            if (next < 33 || next > 126 || next == '"') return false;
        }
        return true;
    }
}
