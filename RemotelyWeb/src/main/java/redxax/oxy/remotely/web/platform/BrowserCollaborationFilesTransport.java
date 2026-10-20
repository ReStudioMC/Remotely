package redxax.oxy.remotely.web.platform;

import redxax.oxy.remotely.collaboration.HostedCollaborationFiles;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpTransport;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class BrowserCollaborationFilesTransport implements HostedCollaborationFiles.Transport, AutoCloseable {
    private static final int MAX_BODY_BYTES = 128 * 1024;
    private final HttpTransport transport;
    private final Set<Async<String>> pending = new LinkedHashSet<>();
    private boolean closed;

    public BrowserCollaborationFilesTransport(HttpTransport transport) {
        this.transport = Objects.requireNonNull(transport);
    }

    @Override
    public Async<String> request(String method, String path, String body) {
        if (closed || !BrowserLaunchSession.authenticated()) return Async.failed(new IllegalStateException("Browser Session Expired"));
        if (path == null || (!path.startsWith("/files/servers/") && !path.startsWith("/controls/servers/")) || path.length() > 4096
                || !List.of("GET", "POST", "PUT", "DELETE").contains(method)) {
            return Async.failed(new IllegalArgumentException("Shared Server Request Is Invalid"));
        }
        byte[] bytes = body == null ? null : body.getBytes(StandardCharsets.UTF_8);
        if (bytes != null && bytes.length > MAX_BODY_BYTES) return Async.failed(new IllegalArgumentException("Shared Server Request Is Too Large"));
        String authority = BrowserLaunchSession.authorityKey();
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(BrowserLaunchSession.backendOrigin() + "/api/remotely-web/collaboration" + path))
                .header("Accept", "application/json")
                .header("X-Remotely-Web-Ticket", BrowserLaunchSession.ticket())
                .timeout(Duration.ofSeconds(20));
        if (bytes != null) builder.header("Content-Type", "application/json");
        builder.method(method, bytes == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(bytes));
        Async<String> result = Async.pending();
        if (pending.size() >= 32) return Async.failed(new IllegalStateException("Shared Server Request Queue Is Full"));
        pending.add(result);
        result.whenComplete((value, failure) -> pending.remove(result));
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            var request = transport.sendStreaming(builder.build(), chunk -> {
                check(authority);
                if (output.size() + chunk.length > MAX_BODY_BYTES) throw new IllegalStateException("Shared Server Response Is Too Large");
                output.write(chunk, 0, chunk.length);
            });
            result.onCancel(request::cancel);
            request.whenComplete((response, failure) -> {
                if (result.isDone()) return;
                if (failure != null) { result.fail(failure); return; }
                try {
                    check(authority);
                    String value = output.toString(StandardCharsets.UTF_8);
                    int status = response.statusCode();
                    if (status < 200 || status >= 300) throw BrowserRemotelyServerApi.capabilityFailure(status, value);
                    result.complete(value);
                } catch (Throwable error) {
                    result.fail(error);
                }
            });
        } catch (Throwable failure) {
            result.fail(failure);
        }
        return result;
    }

    private void check(String authority) {
        if (closed || !BrowserLaunchSession.authenticated() || !authority.equals(BrowserLaunchSession.authorityKey())) {
            throw new IllegalStateException("Browser Session Expired");
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        List<Async<String>> requests = List.copyOf(pending);
        pending.clear();
        requests.forEach(Async::cancel);
    }
}
