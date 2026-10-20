package redxax.oxy.remotely.web.platform;

import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpResponse;
import restudio.rebase.restudio.community.ReStudioCommunityHttpTransport.Response;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rebase.restudio.community.ReStudioCommunityHttpTransport;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.BooleanSupplier;

final class RemotelyCommunityHttpTransport implements ReStudioCommunityHttpTransport {
    private final HttpTransport transport;

    RemotelyCommunityHttpTransport(HttpTransport transport) {
        this.transport = transport;
    }

    @Override
    public Async<Response> send(String method, String path, byte[] body, String contentType) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(BrowserLaunchSession.apiBaseUrl() + path))
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(20));
        if (contentType != null && !contentType.isBlank()) builder.header("Content-Type", contentType);
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        return transport.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> new Response(response.statusCode(), response.body()));
    }

    @Override
    public Async<Response> collaborationDrainRequest(String path, byte[] body, String hostProof) {
        if (!(transport instanceof BrowserHttpTransport browser)) {
            return Async.failed(new UnsupportedOperationException("Collaboration Drain Transport Is Unavailable"));
        }
        if (path == null || path.length() > 192 || !path.matches("/remotely-web/collaboration/live/sessions/"
                + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/participants/"
                + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/drain")) {
            return Async.failed(new IllegalArgumentException("Collaboration Drain Path Is Invalid"));
        }
        if (hostProof == null || hostProof.isEmpty() || hostProof.length() > 4096) {
            return Async.failed(new IllegalArgumentException("Collaboration Drain Proof Is Invalid"));
        }
        for (int index = 0; index < hostProof.length(); index++) {
            char value = hostProof.charAt(index);
            if (value <= 32 || value >= 127) {
                return Async.failed(new IllegalArgumentException("Collaboration Drain Proof Is Invalid"));
            }
        }
        if (body == null || body.length > 65536 || new String(body, StandardCharsets.UTF_8).contains(hostProof)) {
            return Async.failed(new IllegalArgumentException("Collaboration Drain Body Is Invalid"));
        }
        String authority = BrowserLaunchSession.authorityKey();
        String subject = BrowserLaunchSession.metadata().subjectId();
        String origin = BrowserLaunchSession.backendOrigin();
        BooleanSupplier current = () -> BrowserLaunchSession.authenticated()
                && !authority.isBlank() && authority.equals(BrowserLaunchSession.authorityKey())
                && !subject.isBlank() && subject.equals(BrowserLaunchSession.metadata().subjectId())
                && !origin.isBlank() && origin.equals(BrowserLaunchSession.backendOrigin());
        if (!current.getAsBoolean()) {
            return Async.failed(new IllegalStateException("Collaboration Drain Account Changed"));
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(origin + "/api" + path))
                    .header("Accept", "application/json")
                    .header("Content-Type", "application/json")
                    .header("X-Remotely-Web-Ticket", BrowserLaunchSession.ticket())
                    .header("X-ReStudio-Collaboration-Host-Proof", hostProof)
                    .timeout(Duration.ofSeconds(20))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            return browser.sendWithoutRedirect(request, current).thenApply(response -> {
                if (!current.getAsBoolean()) throw new IllegalStateException("Collaboration Drain Account Changed");
                String value = response.body() == null ? "" : response.body();
                if (value.contains(hostProof)) throw new IllegalStateException("Collaboration Drain Response Is Invalid");
                return new Response(response.statusCode(), value);
            }).exceptionallyCompose(failure -> Async.failed(failure instanceof Async.Cancellation ? failure
                    : new IllegalStateException("Collaboration Drain Request Failed")));
        } catch (Throwable failure) {
            return Async.failed(new IllegalStateException("Collaboration Drain Request Failed"));
        }
    }

    @Override
    public Async<byte[]> download(String path) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(BrowserLaunchSession.apiBaseUrl() + path)).timeout(Duration.ofSeconds(30)).GET().build();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        return transport.sendStreaming(request, bytes -> {
            if (output.size() + bytes.length > 8 * 1024 * 1024) throw new IllegalStateException("File Exceeds 8 MiB");
            output.write(bytes, 0, bytes.length);
        }).thenApply(response -> {
            if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IllegalStateException("File Download Failed: " + response.statusCode());
            return output.toByteArray();
        });
    }

    @Override
    public Async<Boolean> refresh() {
        return BrowserLaunchSession.renewAsync().thenApply(metadata -> metadata != null && !metadata.ticket().isBlank());
    }
}
