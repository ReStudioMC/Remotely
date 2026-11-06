package redxax.oxy.remotely.android;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.RemotelyCapabilityException;
import redxax.oxy.remotely.RemotelyServerApi;
import restudio.rebase.restudio.AuthStateListener;
import restudio.rebase.restudio.ReStudio;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rebase.restudio.SessionState;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpResponse;
import restudio.rescreen.platform.http.HttpTransport;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.function.BiFunction;

public final class AndroidHostedAccess implements AutoCloseable {
    private static final String COOKIE = "__Host-RemotelyWebLaunch";
    private static final int MAX_BODY = 256 * 1024;
    private final HttpTransport transport;
    private final Supplier<String> authority;
    private final ReStudio studio;
    private final String originOverride;
    private final Gson gson = new Gson();
    private final Object lock = new Object();
    private final Set<Async<?>> calls = new HashSet<>();
    private final AuthStateListener listener = new AuthStateListener() {
        @Override public void onLogin(String email) { changed(false); }
        @Override public void onLogout() { changed(true); }
        @Override public void onSessionExpired() { changed(true); }
        @Override public void onSessionStateChanged(SessionState state) { changed(false); }
    };
    private Stamp owner;
    private Projection resident;
    private Flight flight;
    private long generation;
    private volatile boolean closed;

    public AndroidHostedAccess(HttpTransport transport, Supplier<String> authority, ReStudio studio) {
        this(transport, authority, studio, null);
    }

    public AndroidHostedAccess(HttpTransport transport, Supplier<String> authority, ReStudio studio, String origin) {
        this.transport = Objects.requireNonNull(transport, "transport");
        this.authority = Objects.requireNonNull(authority, "authority");
        this.studio = Objects.requireNonNull(studio, "studio");
        originOverride = origin == null ? null : origin(origin);
        studio.addListener(listener);
    }

    public Async<RemotelyServerApi.ServerCapabilities> capabilities(String serverId) {
        if (serverId == null || serverId.isBlank() || serverId.length() > 256 || serverId.chars().anyMatch(value -> value < 32 || value == 127)) {
            return Async.failed(new IllegalArgumentException("Server Identity Is Invalid"));
        }
        return withProjection((stamp, selected) -> inventory(stamp, selected, serverId));
    }

    public Async<String> catalog(String path) {
        if (path == null || !path.startsWith("/catalog/")) return Async.failed(new IllegalArgumentException("Catalog Path Is Invalid"));
        return request("GET", path, null);
    }

    public Async<String> request(String method, String path, JsonObject body) {
        if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE").contains(method) || path == null || path.length() > 4096
                || !(path.startsWith("/catalog/") || path.startsWith("/servers/") || path.startsWith("/jobs/"))
                || path.contains("..") || path.contains("#") || path.chars().anyMatch(value -> value < 32 || value == 127)) {
            return Async.failed(new IllegalArgumentException("Hosted Request Is Invalid"));
        }
        String content = body == null ? null : body.toString();
        if (content != null && content.length() > MAX_BODY) return Async.failed(new IllegalArgumentException("Hosted Request Is Too Large"));
        return withProjection((stamp, selected) -> {
            Capture captured = capture();
            requireCurrent(stamp);
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(stamp.endpoint + "/remotely-web" + path)).timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/json").header("Authorization", "Bearer " + captured.bearer)
                    .header("Origin", stamp.origin).header("X-Remotely-Web-Ticket", selected.ticket);
            if (content != null) request.header("Content-Type", "application/json");
            request.method(method, content == null ? null : HttpRequest.BodyPublishers.ofString(content));
            return transport.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
                requireCurrent(stamp);
                if (response.statusCode() < 200 || response.statusCode() >= 300) throw failure(response);
                if (response.body() != null && response.body().length() > 4 * 1024 * 1024) throw new IllegalStateException("Hosted Response Is Too Large");
                return response.body();
            });
        });
    }

    public <T> Async<HttpResponse<T>> proxy(String provider, HttpRequest source, HttpResponse.BodyHandler<T> handler) {
        if (handler == null) return Async.failed(new IllegalArgumentException("Resource Provider Response Handler Is Required"));
        return withProjection((stamp, selected) -> {
            HttpRequest request = providerRequest(stamp, selected, provider, source);
            return transport.sendAsync(request, handler).thenApply(response -> { requireCurrent(stamp); return response; });
        });
    }

    public Async<HttpResponse<Void>> proxyStreaming(String provider, HttpRequest source, HttpResponse.ChunkConsumer consumer) {
        if (consumer == null) return Async.failed(new IllegalArgumentException("Resource Provider Consumer Is Required"));
        return withProjection((stamp, selected) -> transport.sendStreaming(providerRequest(stamp, selected, provider, source), bytes -> {
            requireCurrent(stamp);
            consumer.accept(bytes);
        }).thenApply(response -> { requireCurrent(stamp); return response; }));
    }

    private HttpRequest providerRequest(Stamp stamp, Projection selected, String provider, HttpRequest source) {
        if (provider == null || !provider.matches("[A-Za-z0-9_-]{1,64}") || source == null
                || !"https".equalsIgnoreCase(source.uri().getScheme()) || source.uri().getUserInfo() != null || source.uri().getFragment() != null) {
            throw new IllegalArgumentException("Resource Provider Request Is Invalid");
        }
        Capture captured = capture();
        requireCurrent(stamp);
        String path = "/remotely-web/resource-providers/" + URLEncoder.encode(provider, StandardCharsets.UTF_8)
                + "/proxy?target=" + URLEncoder.encode(source.uri().toString(), StandardCharsets.UTF_8);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(stamp.endpoint + path)).timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + captured.bearer).header("Origin", stamp.origin)
                .header("X-Remotely-Web-Ticket", selected.ticket);
        for (String header : List.of("Accept", "Content-Type")) source.headers().firstValue(header).ifPresent(value -> request.header(header, value));
        return request.method(source.method(), source.bodyPublisher().orElse(null)).build();
    }

    private <T> Async<T> withProjection(BiFunction<Stamp, Projection, Async<T>> operation) {
        Async<T> result = Async.pending();
        synchronized (lock) {
            if (closed) return Async.failed(new IllegalStateException("Hosted Access Is Closed"));
            if (calls.size() >= 128) return Async.failed(new IllegalStateException("Hosted Capability Queue Is Full"));
            calls.add(result);
        }
        result.whenComplete((value, failure) -> { synchronized (lock) { calls.remove(result); } });
        try {
            String expectedAuthority = authority.get();
            UUID expectedSession = studio.getSessionId();
            String expectedSubject = studio.getUserId();
            ReStudioEnvironment expectedEnvironment = studio.getEnvironment();
            String expectedEndpoint = studio.getApi().getBaseUrl();
            Async<T> work = observe(studio.validateSession()).thenCompose(ready -> {
                if (!Boolean.TRUE.equals(ready)) return Async.failed(new IllegalStateException("Sign In To ReStudio"));
                Capture captured = capture();
                if (!Objects.equals(expectedSession, captured.stamp.session) || !Objects.equals(expectedSubject, captured.stamp.subject)
                        || expectedEnvironment != studio.getEnvironment() || !expectedEndpoint.equals(captured.stamp.endpoint)
                        || expectedAuthority != null && !expectedAuthority.isBlank() && !expectedAuthority.equals(captured.stamp.authority)) {
                    return Async.failed(new Async.Cancellation());
                }
                adopt(captured.stamp);
                return projection(captured.stamp).thenCompose(selected -> operation.apply(captured.stamp, selected).exceptionallyCompose(failure -> {
                    if (failure instanceof RemotelyCapabilityException rejected && (rejected.status() == 401 || "remotely_web_session_expired".equals(rejected.code()))) {
                        synchronized (lock) { if (resident == selected) resident = null; }
                    }
                    return Async.failed(failure);
                }));
            });
            result.onCancel(work::cancel);
            work.whenComplete((value, failure) -> {
                if (failure == null) result.complete(value);
                else result.fail(failure);
            });
        } catch (Throwable failure) {
            result.fail(failure);
        }
        return result;
    }

    private Async<Projection> projection(Stamp stamp) {
        requireCurrent(stamp);
        Flight selected;
        synchronized (lock) {
            requireOwner(stamp);
            if (resident != null && resident.stamp.equals(stamp) && resident.deadline - System.nanoTime() > 0) return Async.completed(resident);
            if (flight != null) return observe(flight.result);
            selected = new Flight(stamp, generation);
            flight = selected;
        }
        try {
            Async<Projection> work = request(stamp, "/remotely-web/launch", true, null, null)
                    .thenCompose(response -> request(stamp, "/remotely-web/browser/session", true, launchCookie(response), null))
                    .thenApply(response -> decodeProjection(stamp, response));
            boolean cancelled;
            synchronized (lock) {
                selected.work = work;
                cancelled = flight != selected || closed;
            }
            if (cancelled) work.cancel();
            work.whenComplete((value, failure) -> complete(selected, value, failure));
        } catch (Throwable failure) {
            complete(selected, null, failure);
        }
        return observe(selected.result);
    }

    private void complete(Flight selected, Projection value, Throwable failure) {
        Throwable outcome = failure;
        if (outcome == null) {
            try { requireCurrent(selected.stamp); }
            catch (Throwable stale) { outcome = stale; }
        }
        synchronized (lock) {
            if (flight != selected || selected.generation != generation || closed) outcome = new Async.Cancellation();
            else {
                flight = null;
                if (outcome == null) resident = value;
            }
        }
        if (outcome == null) selected.result.complete(value);
        else selected.result.fail(outcome);
    }

    private Async<RemotelyServerApi.ServerCapabilities> inventory(Stamp stamp, Projection selected, String serverId) {
        requireCurrent(stamp);
        String path = "/remotely-web/capabilities/servers/" + URLEncoder.encode(serverId, StandardCharsets.UTF_8).replace("+", "%20") + "/capabilities";
        return request(stamp, path, false, null, selected.ticket).thenApply(response -> {
            requireCurrent(stamp);
            JsonObject body = object(response.body());
            if (!serverId.equals(text(body, "serverId")) || !body.has("actions") || !body.get("actions").isJsonObject()
                    || body.getAsJsonObject("actions").size() > 512 || !body.has("reSync") || !body.get("reSync").isJsonObject()) {
                throw new IllegalStateException("Hosted Capability Inventory Is Invalid");
            }
            RemotelyServerApi.ServerCapabilities value = gson.fromJson(body, RemotelyServerApi.ServerCapabilities.class);
            if (value == null || !serverId.equals(value.serverId())) throw new IllegalStateException("Hosted Capability Inventory Is Invalid");
            requireCurrent(stamp);
            return value;
        }).exceptionallyCompose(failure -> {
            if (failure instanceof RemotelyCapabilityException rejected && (rejected.status() == 401 || "remotely_web_session_expired".equals(rejected.code()))) {
                synchronized (lock) { if (resident == selected) resident = null; }
            }
            return Async.failed(failure);
        });
    }

    private Async<HttpResponse<String>> request(Stamp stamp, String path, boolean post, String cookie, String ticket) {
        Capture current = capture();
        if (!stamp.equals(current.stamp)) return Async.failed(new Async.Cancellation());
        synchronized (lock) { requireOwner(stamp); }
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(stamp.endpoint + path)).timeout(Duration.ofSeconds(20))
                .header("Accept", "application/json").header("Authorization", "Bearer " + current.bearer).header("Origin", stamp.origin);
        if (cookie != null) request.header("Cookie", COOKIE + "=" + cookie);
        if (ticket != null) request.header("X-Remotely-Web-Ticket", ticket);
        if (post) request.POST(HttpRequest.BodyPublishers.noBody());
        else request.GET();
        requireCurrent(stamp);
        return transport.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString()).thenApply(response -> {
            requireCurrent(stamp);
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw failure(response);
            if (response.body() != null && response.body().length() > MAX_BODY) throw new IllegalStateException("Hosted Capability Response Is Too Large");
            return response;
        });
    }

    private Projection decodeProjection(Stamp stamp, HttpResponse<String> response) {
        JsonObject value = object(response.body());
        String ticket = text(value, "ticket");
        String node = text(value, "nodeId");
        if (ticket.isEmpty() || ticket.length() > 16384 || ticket.chars().anyMatch(character -> character <= 32 || character >= 127)
                || node.isBlank() || node.length() > 256 || !"remotely-web-browser-connection".equals(text(value, "audience"))
                || !value.has("account") || !value.get("account").isJsonObject()
                || !stamp.subject.equals(text(value.getAsJsonObject("account"), "id"))
                || !value.has("scopes") || !value.get("scopes").isJsonArray() || value.getAsJsonArray("scopes").size() > 16) {
            throw new IllegalStateException("Hosted Capability Projection Is Invalid");
        }
        Set<String> scopes = new HashSet<>();
        for (JsonElement entry : value.getAsJsonArray("scopes")) {
            if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString() || !entry.getAsString().matches("[a-z0-9][a-z0-9._:-]{0,127}")) {
                throw new IllegalStateException("Hosted Capability Projection Scopes Are Invalid");
            }
            scopes.add(entry.getAsString());
        }
        if (!scopes.contains("remotely.session") || !scopes.contains("remotely.server.read")) throw new IllegalStateException("Hosted Capability Projection Does Not Allow Server Reads");
        long lifetime;
        try { lifetime = Duration.between(Instant.now(), Instant.parse(text(value, "expiresAt"))).toNanos(); }
        catch (RuntimeException failure) { throw new IllegalStateException("Hosted Capability Projection Expiry Is Invalid"); }
        if (lifetime <= Duration.ofSeconds(10).toNanos() || lifetime > Duration.ofMinutes(5).toNanos()) {
            throw new IllegalStateException("Hosted Capability Projection Expiry Is Invalid");
        }
        return new Projection(stamp, ticket, node, Set.copyOf(scopes), System.nanoTime() + lifetime - Duration.ofSeconds(10).toNanos());
    }

    private String launchCookie(HttpResponse<String> response) {
        String selected = null;
        List<String> cookies = response.headers().map().getOrDefault("Set-Cookie", List.of());
        if (cookies.size() > 32) throw new IllegalStateException("Hosted Launch Cookies Are Invalid");
        for (String header : cookies) {
            if (header == null || header.length() > 32768) throw new IllegalStateException("Hosted Launch Cookie Is Invalid");
            String[] fields = header.split(";");
            int separator = fields[0].indexOf('=');
            if (separator < 0 || !COOKIE.equals(fields[0].substring(0, separator).trim())) continue;
            if (selected != null) throw new IllegalStateException("Hosted Launch Cookie Is Ambiguous");
            String cookie = fields[0].substring(separator + 1).trim();
            boolean secure = false;
            boolean privateCookie = false;
            boolean root = false;
            for (int index = 1; index < fields.length; index++) {
                String field = fields[index].trim().toLowerCase(Locale.ROOT);
                if (field.equals("secure")) secure = true;
                if (field.equals("httponly")) privateCookie = true;
                if (field.equals("path=/")) root = true;
                if (field.startsWith("domain=")) throw new IllegalStateException("Hosted Launch Cookie Must Be Host Scoped");
            }
            if (!secure || !privateCookie || !root || cookie.isEmpty() || cookie.length() > 16384
                    || cookie.chars().anyMatch(value -> value <= 32 || value >= 127 || value == ',' || value == '"' || value == '\\')) {
                throw new IllegalStateException("Hosted Launch Cookie Is Invalid");
            }
            selected = cookie;
        }
        if (selected == null) throw new IllegalStateException("Hosted Launch Cookie Was Not Issued");
        return selected;
    }

    private Capture capture() {
        if (closed) throw new IllegalStateException("Hosted Access Is Closed");
        String committed = authority.get();
        ReStudio.Authority current = studio.authority();
        ReStudioEnvironment environment = studio.getEnvironment();
        String endpoint = studio.getApi().getBaseUrl();
        String bearer = studio.getSessionToken();
        if (committed == null || committed.isBlank() || current == null || bearer == null || bearer.isBlank()) throw new IllegalStateException("Sign In To ReStudio");
        if (environment == ReStudioEnvironment.LOCAL || !endpoint.equals(environment.apiUrl()) || !endpoint.startsWith("https://")) {
            throw new IllegalStateException("Hosted Capabilities Require A Configured Secure ReStudio Endpoint");
        }
        String origin = originOverride == null ? environment.middlewareUrl() : originOverride;
        Stamp stamp = new Stamp(committed, endpoint, origin, current.userId(), current.sessionId());
        ReStudio.Authority confirmed = studio.authority();
        if (!committed.equals(authority.get()) || confirmed == null || !current.userId().equals(confirmed.userId())
                || !current.sessionId().equals(confirmed.sessionId()) || environment != studio.getEnvironment()
                || !endpoint.equals(studio.getApi().getBaseUrl()) || !bearer.equals(studio.getSessionToken())) throw new Async.Cancellation();
        return new Capture(stamp, bearer);
    }

    private void requireCurrent(Stamp stamp) {
        if (!stamp.equals(capture().stamp)) throw new Async.Cancellation();
    }

    private void requireOwner(Stamp stamp) {
        if (closed || !stamp.equals(owner)) throw new Async.Cancellation();
    }

    private void changed(boolean force) {
        Stamp next = null;
        if (!force) {
            try { next = capture().stamp; }
            catch (RuntimeException ignored) { }
        }
        adopt(next);
    }

    private void adopt(Stamp stamp) {
        Flight previous;
        synchronized (lock) {
            if (Objects.equals(owner, stamp)) return;
            owner = stamp;
            resident = null;
            previous = flight;
            flight = null;
            generation++;
        }
        cancel(previous);
    }

    @Override
    public void close() {
        ArrayList<Async<?>> pending;
        Flight previous;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            owner = null;
            resident = null;
            previous = flight;
            flight = null;
            generation++;
            pending = new ArrayList<>(calls);
        }
        studio.removeListener(listener);
        cancel(previous);
        pending.forEach(Async::cancel);
    }

    private static void cancel(Flight flight) {
        if (flight == null) return;
        flight.result.cancel();
        Async<?> work = flight.work;
        if (work != null) work.cancel();
    }

    private static String origin(String supplied) {
        if (supplied.isBlank() || supplied.length() > 512) throw new IllegalArgumentException("Hosted Origin Is Invalid");
        URI uri = URI.create(supplied);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                || uri.getFragment() != null || uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath())
                || uri.getPort() != -1 && uri.getPort() != 443) throw new IllegalArgumentException("Hosted Origin Is Invalid");
        return "https://" + uri.getHost().toLowerCase(Locale.ROOT);
    }

    private static JsonObject object(String body) {
        if (body == null || body.length() > MAX_BODY) throw new IllegalStateException("Hosted Capability Response Is Invalid");
        JsonElement value = JsonParser.parseString(body);
        if (!value.isJsonObject()) throw new IllegalStateException("Hosted Capability Response Is Invalid");
        return value.getAsJsonObject();
    }

    private static String text(JsonObject value, String key) {
        JsonElement entry = value.get(key);
        return entry != null && entry.isJsonPrimitive() && entry.getAsJsonPrimitive().isString() ? entry.getAsString() : "";
    }

    private static RemotelyCapabilityException failure(HttpResponse<String> response) {
        if (response.statusCode() >= 300 && response.statusCode() < 400) {
            return new RemotelyCapabilityException(response.statusCode(), "hosted_redirect_denied", "Hosted Capability Redirect Is Not Allowed");
        }
        String message = "Hosted Capability Request Failed (" + response.statusCode() + ")";
        String code = "";
        try {
            JsonObject value = object(response.body());
            code = text(value, "code");
            for (String key : List.of("message", "detail", "error")) {
                String detail = text(value, key);
                if (!detail.isBlank() && detail.length() <= 1024) {
                    message = detail;
                    break;
                }
            }
        } catch (RuntimeException ignored) { }
        return new RemotelyCapabilityException(response.statusCode(), code, message);
    }

    private static <T> Async<T> observe(Async<T> shared) {
        Async<T> result = Async.pending();
        shared.whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    private static <T> Async<T> observe(CompletableFuture<T> shared) {
        Async<T> result = Async.pending();
        shared.whenComplete((value, failure) -> {
            if (failure == null) result.complete(value);
            else result.fail(failure);
        });
        return result;
    }

    private record Stamp(String authority, String endpoint, String origin, String subject, UUID session) { }
    private record Capture(Stamp stamp, String bearer) {
        @Override public String toString() { return "HostedCapture[stamp=" + stamp + "]"; }
    }
    private record Projection(Stamp stamp, String ticket, String node, Set<String> scopes, long deadline) {
        @Override public String toString() { return "HostedProjection[node=" + node + ", scopes=" + scopes.size() + "]"; }
    }
    private static final class Flight {
        private final Stamp stamp;
        private final long generation;
        private final Async<Projection> result = Async.pending();
        private volatile Async<Projection> work;
        private Flight(Stamp stamp, long generation) { this.stamp = stamp; this.generation = generation; }
    }
}
