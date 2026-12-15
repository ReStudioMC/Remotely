package redxax.oxy.remotely.web.platform;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpEndpointPolicy;
import restudio.rescreen.platform.http.HttpHeaders;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpResponse;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rescreen.platform.browser.BrowserFile;

import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

public final class BrowserHttpTransport implements HttpTransport {
    private static final char[] BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final int BASE64_CHUNK_BYTES = 192 * 1024;
    private static final int MAX_PENDING_REQUESTS = 64;
    private static final Object REGISTRY_LOCK = new Object();
    private static final Map<Integer, Pending<?>> PENDING = Collections.synchronizedMap(new HashMap<>());
    private static final Map<Integer, FileUploadPending> FILE_UPLOADS = Collections.synchronizedMap(new HashMap<>());
    private static final Map<Integer, BiConsumer<Long, Long>> UPLOAD_PROGRESS = Collections.synchronizedMap(new HashMap<>());
    private static final Map<Integer, StreamingPending> STREAMING = Collections.synchronizedMap(new HashMap<>());
    private static int nextRequestId = 1;
    private final Set<Integer> ownedRequests = new HashSet<>();
    private final HttpEndpointPolicy endpointPolicy;

    public interface StreamConsumer extends HttpResponse.ChunkConsumer {
        Async<Void> start(int statusCode, String contentLength);
        Async<Void> chunk(byte[] bytes);
        @Override default void accept(byte[] bytes) { throw new UnsupportedOperationException("Use The Asynchronous Stream Consumer"); }
    }

    public BrowserHttpTransport() {
        this(new BrowserHttpPolicy());
    }

    public BrowserHttpTransport(HttpEndpointPolicy endpointPolicy) {
        this.endpointPolicy = endpointPolicy == null ? new BrowserHttpPolicy() : endpointPolicy;
    }

    @Override
    public <T> Async<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> bodyHandler) {
        return sendAsync(request, bodyHandler, null);
    }

    <T> Async<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> bodyHandler,
                                         BiConsumer<Long, Long> uploadProgress) {
        return sendAsync(request, bodyHandler, uploadProgress, false, () -> true);
    }

    Async<HttpResponse<String>> sendWithoutRedirect(HttpRequest request, BooleanSupplier current) {
        if (current == null) return Async.failed(new IllegalArgumentException("Browser Request Authority Is Required"));
        return sendAsync(request, HttpResponse.BodyHandlers.ofString(), null, true, current);
    }

    private <T> Async<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> bodyHandler,
                                               BiConsumer<Long, Long> uploadProgress, boolean noRedirect,
                                               BooleanSupplier current) {
        Async<HttpResponse<T>> future = Async.pending();
        if (request == null || bodyHandler == null) {
            future.fail(new IllegalArgumentException("HTTP request and body handler are required"));
            return future;
        }
        if (!endpointPolicy.permits(request.uri())) {
            future.fail(new IllegalArgumentException("Browser HTTP Endpoint Is Not Allowed"));
            return future;
        }
        int requestId = nextId();
        Pending<T> pending = new Pending<>(this, future, bodyHandler);
        if (!reservePending(requestId, pending)) {
            future.fail(new IllegalStateException("Browser HTTP Request Budget Is Busy"));
            return future;
        }
        ownedRequests.add(requestId);
        if (uploadProgress != null) UPLOAD_PROGRESS.put(requestId, uploadProgress);
        future.onCancel(() -> {
            PENDING.remove(requestId);
            UPLOAD_PROGRESS.remove(requestId);
            ownedRequests.remove(requestId);
            abort(requestId);
        });
        byte[] serializedBody;
        try {
            serializedBody = requestBody(request);
        } catch (Throwable failure) {
            PENDING.remove(requestId);
            UPLOAD_PROGRESS.remove(requestId);
            ownedRequests.remove(requestId);
            future.fail(failure);
            return future;
        }
        String wireHeaders = headersJson(request.uri(), request.headers().map());
        Async<String> body = encodeBody(serializedBody);
        future.onCancel(body::cancel);
        body.whenComplete((encoded, failure) -> {
            if (PENDING.get(requestId) != pending) return;
            if (failure != null) {
                PENDING.remove(requestId);
                UPLOAD_PROGRESS.remove(requestId);
                ownedRequests.remove(requestId);
                future.fail(failure);
                return;
            }
            long timeout = request.timeout().map(Duration::toMillis).orElse(30_000L);
            try {
                if (uploadProgress == null) {
                    fetchBrowser(requestId, request.uri().toString(), request.method(), wireHeaders,
                            encoded, timeout, noRedirect, endpointPolicy.permitsCredentials(request.uri()), current::getAsBoolean, callback(requestId));
                } else {
                    fetchBrowserUpload(requestId, request.uri().toString(), request.method(), wireHeaders,
                            encoded, timeout, callback(requestId));
                }
            } catch (Throwable requestFailure) {
                PENDING.remove(requestId);
                UPLOAD_PROGRESS.remove(requestId);
                ownedRequests.remove(requestId);
                future.fail(requestFailure);
            }
        });
        return future;
    }

    Async<HttpResponse<Void>> sendBrowserFile(HttpRequest request, BrowserFile file, BiConsumer<Long, Long> progress) {
        Async<HttpResponse<Void>> future = Async.pending();
        if (request == null || file == null || file.selectionId() <= 0 || file.fileIndex() < 0) {
            future.fail(new IllegalArgumentException("Browser File Handle Is Unavailable"));
            return future;
        }
        if (!endpointPolicy.permits(request.uri())) {
            future.fail(new IllegalArgumentException("Browser HTTP Endpoint Is Not Allowed"));
            return future;
        }
        int requestId = nextId();
        FileUploadPending pending = new FileUploadPending(this, future, progress);
        if (!reserveUpload(requestId, pending)) {
            future.fail(new IllegalStateException("Browser HTTP Request Budget Is Busy"));
            return future;
        }
        ownedRequests.add(requestId);
        future.onCancel(() -> {
            FILE_UPLOADS.remove(requestId);
            ownedRequests.remove(requestId);
            abort(requestId);
        });
        long timeout = request.timeout().map(Duration::toMillis).orElse(30_000L);
        try {
            fetchBrowserFile(requestId, request.uri().toString(), request.method(), headersJson(request.uri(), request.headers().map()),
                    file.selectionId(), file.fileIndex(), timeout, callback(requestId));
        } catch (Throwable failure) {
            FILE_UPLOADS.remove(requestId);
            ownedRequests.remove(requestId);
            future.fail(failure);
        }
        return future;
    }

    @Override
    public Async<HttpResponse<Void>> sendStreaming(HttpRequest request, HttpResponse.ChunkConsumer consumer) {
        if (request == null || consumer == null) {
            return Async.failed(new IllegalArgumentException("HTTP chunk consumer is required"));
        }
        if (!endpointPolicy.permits(request.uri())) {
            return Async.failed(new IllegalArgumentException("Browser HTTP Endpoint Is Not Allowed"));
        }
        Async<HttpResponse<Void>> result = Async.pending();
        int requestId = nextId();
        StreamingPending pending = new StreamingPending(this, result, consumer);
        if (!reserveStreaming(requestId, pending)) {
            result.fail(new IllegalStateException("Browser HTTP Request Budget Is Busy"));
            return result;
        }
        ownedRequests.add(requestId);
        result.onCancel(() -> {
            STREAMING.remove(requestId);
            ownedRequests.remove(requestId);
            abort(requestId);
        });
        String body;
        try {
            byte[] serializedBody = requestBody(request);
            body = serializedBody == null ? null : encodeBase64(serializedBody);
        } catch (Throwable failure) {
            STREAMING.remove(requestId);
            ownedRequests.remove(requestId);
            result.fail(failure);
            return result;
        }
        long timeout = request.timeout().map(Duration::toMillis).orElse(30_000L);
        try {
            fetchStreaming(requestId, request.uri().toString(), request.method(), headersJson(request.uri(), request.headers().map()), body,
                    timeout, callback(requestId));
        } catch (Throwable failure) {
            STREAMING.remove(requestId);
            ownedRequests.remove(requestId);
            result.fail(failure);
        }
        return result;
    }

    public static void streamStart(int requestId, int statusCode, String contentLength, String location, String contentType) {
        streamStart(requestId, statusCode, contentLength, location, contentType, null, null, null);
    }

    public static void streamStart(int requestId, int statusCode, String contentLength, String location, String contentType,
                                   String retryAfter, String rateLimitReset, String rateLimitResetAfter) {
        streamStart(requestId, statusCode, contentLength, location, contentType, retryAfter, rateLimitReset, rateLimitResetAfter, "");
    }

    private static void streamStart(int requestId, int statusCode, String contentLength, String location, String contentType,
                                    String retryAfter, String rateLimitReset, String rateLimitResetAfter, String capabilityHeaders) {
        StreamingPending pending = STREAMING.get(requestId);
        if (pending == null) return;
        pending.statusCode = statusCode;
        pending.headers = responseHeaders(contentLength, location, contentType, retryAfter, rateLimitReset, rateLimitResetAfter);
        if (capabilityHeaders != null && !capabilityHeaders.isEmpty()) {
            for (var header : BrowserJson.object(capabilityHeaders).entrySet()) {
                pending.headers = pending.headers.with(header.getKey(), header.getValue().getAsString());
            }
        }
        try {
            Async<Void> admitted = pending.consumer instanceof StreamConsumer consumer ? consumer.start(statusCode, contentLength) : Async.completed(null);
            admitted.whenComplete((ignored, failure) -> streamAcknowledged(requestId, pending, failure));
        } catch (Throwable failure) { streamAcknowledged(requestId, pending, failure); }
    }

    public static void streamChunk(int requestId, String body) {
        StreamingPending pending = STREAMING.get(requestId);
        if (pending == null) return;
        try {
            byte[] bytes = decodeBase64(body);
            Async<Void> admitted;
            if (pending.consumer instanceof StreamConsumer consumer) admitted = consumer.chunk(bytes);
            else { pending.consumer.accept(bytes); admitted = Async.completed(null); }
            admitted.whenComplete((ignored, failure) -> streamAcknowledged(requestId, pending, failure));
        } catch (Throwable failure) { streamAcknowledged(requestId, pending, failure); }
    }

    private static void streamAcknowledged(int requestId, StreamingPending pending, Throwable failure) {
        if (STREAMING.get(requestId) != pending) return;
        if (failure == null) acknowledgeStream(requestId, true, "");
        else {
            acknowledgeStream(requestId, false, failure.getMessage() == null ? "Browser Stream Failed" : failure.getMessage());
            STREAMING.remove(requestId);
            pending.owner.ownedRequests.remove(requestId);
            abort(requestId);
            pending.future.fail(failure);
        }
    }

    public static void streamComplete(int requestId) {
        StreamingPending pending = STREAMING.remove(requestId);
        if (pending != null) {
            pending.owner.ownedRequests.remove(requestId);
            pending.future.complete(new HttpResponse<>(pending.statusCode, pending.headers, null));
        }
    }

    public static void complete(int requestId, String body, int statusCode, String contentLength, String location, String contentType) {
        complete(requestId, body, statusCode, contentLength, location, contentType, null, null, null);
    }

    public static void complete(int requestId, String body, int statusCode, String contentLength, String location, String contentType,
                                String retryAfter, String rateLimitReset, String rateLimitResetAfter) {
        Pending<?> pending = PENDING.remove(requestId);
        if (pending == null) {
            return;
        }
        UPLOAD_PROGRESS.remove(requestId);
        pending.owner.ownedRequests.remove(requestId);
        try {
            HttpHeaders headers = responseHeaders(contentLength, location, contentType, retryAfter, rateLimitReset, rateLimitResetAfter);
            byte[] bytes = decodeBase64(body);
            completePending(pending, statusCode, headers, bytes);
        } catch (Exception exception) {
            pending.future.fail(exception);
        }
    }

    public static void complete(int requestId, String body, int statusCode, String contentLength, String location, String contentType, String ignored) {
        complete(requestId, body, statusCode, contentLength, location, contentType);
    }

    public static void progress(int requestId, long loaded, long total) {
        FileUploadPending pending = FILE_UPLOADS.get(requestId);
        BiConsumer<Long, Long> callback = pending == null ? UPLOAD_PROGRESS.get(requestId) : pending.progress;
        if (callback != null) callback.accept(Math.max(0L, loaded), Math.max(0L, total));
    }

    public static void completeFileUpload(int requestId, int statusCode, String contentLength, String location, String contentType) {
        completeFileUpload(requestId, statusCode, contentLength, location, contentType, null, null, null);
    }

    public static void completeFileUpload(int requestId, int statusCode, String contentLength, String location, String contentType,
                                          String retryAfter, String rateLimitReset, String rateLimitResetAfter) {
        FileUploadPending pending = FILE_UPLOADS.remove(requestId);
        if (pending == null) return;
        pending.owner.ownedRequests.remove(requestId);
        HttpHeaders headers = responseHeaders(contentLength, location, contentType, retryAfter, rateLimitReset, rateLimitResetAfter);
        pending.future.complete(new HttpResponse<>(statusCode, headers, null));
    }

    public static void fail(int requestId, String message) {
        UPLOAD_PROGRESS.remove(requestId);
        Pending<?> pending = PENDING.remove(requestId);
        if (pending != null) {
            pending.owner.ownedRequests.remove(requestId);
            pending.future.fail(new IllegalStateException(message == null ? "Browser request failed" : message));
            return;
        }
        StreamingPending streaming = STREAMING.remove(requestId);
        if (streaming != null) {
            streaming.owner.ownedRequests.remove(requestId);
            streaming.future.fail(new IllegalStateException(message == null ? "Browser request failed" : message));
            return;
        }
        FileUploadPending upload = FILE_UPLOADS.remove(requestId);
        if (upload != null) {
            upload.owner.ownedRequests.remove(requestId);
            upload.future.fail(new IllegalStateException(message == null ? "Browser request failed" : message));
        }
    }

    public void cancelAll() {
        for (Integer requestId : Set.copyOf(ownedRequests)) {
            Pending<?> pending = PENDING.remove(requestId);
            StreamingPending streaming = STREAMING.remove(requestId);
            FileUploadPending upload = FILE_UPLOADS.remove(requestId);
            UPLOAD_PROGRESS.remove(requestId);
            ownedRequests.remove(requestId);
            abort(requestId);
            if (pending != null) {
                pending.future.fail(new IllegalStateException("Browser Runtime Closed"));
            }
            if (streaming != null) {
                streaming.future.fail(new IllegalStateException("Browser Runtime Closed"));
            }
            if (upload != null) {
                upload.future.fail(new IllegalStateException("Browser Runtime Closed"));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> void completePending(Pending<?> pending, int statusCode, HttpHeaders headers, byte[] bytes) throws Exception {
        Pending<T> typed = (Pending<T>) pending;
        T body = typed.bodyHandler.apply(bytes);
        typed.future.complete(new HttpResponse<>(statusCode, headers, body));
    }

    private static int nextId() {
        int requestId = nextRequestId++;
        if (requestId <= 0) {
            nextRequestId = 2;
            requestId = 1;
        }
        return requestId;
    }

    private static boolean reservePending(int requestId, Pending<?> pending) {
        synchronized (REGISTRY_LOCK) {
            if (pendingRequestCount() >= MAX_PENDING_REQUESTS) return false;
            PENDING.put(requestId, pending);
            return true;
        }
    }

    private static boolean reserveUpload(int requestId, FileUploadPending pending) {
        synchronized (REGISTRY_LOCK) {
            if (pendingRequestCount() >= MAX_PENDING_REQUESTS) return false;
            FILE_UPLOADS.put(requestId, pending);
            return true;
        }
    }

    private static boolean reserveStreaming(int requestId, StreamingPending pending) {
        synchronized (REGISTRY_LOCK) {
            if (pendingRequestCount() >= MAX_PENDING_REQUESTS) return false;
            STREAMING.put(requestId, pending);
            return true;
        }
    }

    private static int pendingRequestCount() {
        return PENDING.size() + FILE_UPLOADS.size() + STREAMING.size();
    }

    private String headersJson(URI uri, Map<String, List<String>> headers) {
        StringBuilder json = new StringBuilder("{");
        boolean first = true;
        String token = BrowserLaunchSession.impersonationToken();
        if (endpointPolicy.permitsCredentials(uri) && uri.getPath().startsWith("/api/") && !uri.getPath().startsWith("/api/auth/")
                && !token.isBlank() && !containsHeader(headers, "Authorization")) {
            json.append("\"Authorization\":\"Bearer ").append(escapeJson(token)).append('"');
            first = false;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (isBrowserForbiddenHeader(entry.getKey())) {
                continue;
            }
            for (String value : entry.getValue()) {
                if (!first) {
                    json.append(',');
                }
                first = false;
                json.append('"').append(escapeJson(entry.getKey())).append('"').append(':');
                json.append('"').append(escapeJson(value)).append('"');
            }
        }
        if (endpointPolicy.permitsCredentials(uri) && !containsHeader(headers, "X-Remotely-Web-Ticket")) {
            String ticket = BrowserLaunchSession.ticket();
            if (ticket != null && !ticket.isBlank()) {
                if (!first) {
                    json.append(',');
                }
                json.append('"').append("X-Remotely-Web-Ticket").append('"').append(':');
                json.append('"').append(escapeJson(ticket)).append('"');
            }
        }
        return json.append('}').toString();
    }

    private static boolean containsHeader(Map<String, List<String>> headers, String name) {
        return headers.keySet().stream().anyMatch(value -> value != null && value.equalsIgnoreCase(name));
    }

    private static boolean isBrowserForbiddenHeader(String name) {
        return "Authorization".equalsIgnoreCase(name)
                || "X-Api-Key".equalsIgnoreCase(name)
                || "User-Agent".equalsIgnoreCase(name)
                || "Content-Length".equalsIgnoreCase(name)
                || "Host".equalsIgnoreCase(name)
                || "Origin".equalsIgnoreCase(name)
                || "Referer".equalsIgnoreCase(name);
    }

    private static String escapeJson(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder escaped = new StringBuilder(value.length());
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '\\' -> escaped.append("\\\\");
                case '"' -> escaped.append("\\\"");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> escaped.append(character);
            }
        }
        return escaped.toString();
    }

    static String encodeBase64(byte[] bytes) {
        StringBuilder result = new StringBuilder((bytes.length + 2) / 3 * 4);
        appendBase64(bytes, 0, bytes.length, result);
        return result.toString();
    }

    private static byte[] requestBody(HttpRequest request) {
        if (request == null) return null;
        return request.bodyPublisher().map(HttpRequest.BodyPublisher::bytes).orElse(null);
    }

    private static Async<String> encodeBody(byte[] bytes) {
        return bytes == null ? Async.completed(null) : encodeBase64Async(bytes);
    }

    private static Async<String> encodeBase64Async(byte[] bytes) {
        Async<String> result = Async.pending();
        encodeBase64Chunk(bytes, 0, new StringBuilder((bytes.length + 2) / 3 * 4), result);
        return result;
    }

    private static void encodeBase64Chunk(byte[] bytes, int offset, StringBuilder result, Async<String> future) {
        if (future.isDone()) return;
        Async<Void> turn;
        try {
            turn = Async.supplyAsync(() -> null);
        } catch (Throwable failure) {
            future.fail(failure);
            return;
        }
        future.onCancel(turn::cancel);
        turn.whenComplete((ignored, failure) -> {
            if (future.isDone()) return;
            if (failure != null) {
                future.fail(failure);
                return;
            }
            try {
                int end = Math.min(offset + BASE64_CHUNK_BYTES, bytes.length);
                appendBase64(bytes, offset, end, result);
                if (end >= bytes.length) future.complete(result.toString());
                else encodeBase64Chunk(bytes, end, result, future);
            } catch (Throwable encodingFailure) {
                future.fail(encodingFailure);
            }
        });
    }

    private static void appendBase64(byte[] bytes, int start, int end, StringBuilder result) {
        for (int index = start; index < end; index += 3) {
            int first = bytes[index] & 0xff;
            int second = index + 1 < end ? bytes[index + 1] & 0xff : 0;
            int third = index + 2 < end ? bytes[index + 2] & 0xff : 0;
            result.append(BASE64_ALPHABET[first >>> 2]);
            result.append(BASE64_ALPHABET[((first & 3) << 4) | (second >>> 4)]);
            result.append(index + 1 < end ? BASE64_ALPHABET[((second & 15) << 2) | (third >>> 6)] : '=');
            result.append(index + 2 < end ? BASE64_ALPHABET[third & 63] : '=');
        }
    }

    static byte[] decodeBase64(String value) {
        if (value == null || value.isEmpty()) {
            return new byte[0];
        }
        int padding = value.endsWith("==") ? 2 : value.endsWith("=") ? 1 : 0;
        int length = value.length() / 4 * 3 - padding;
        byte[] result = new byte[length];
        int resultIndex = 0;
        for (int index = 0; index < value.length(); index += 4) {
            int first = base64Value(value.charAt(index));
            int second = base64Value(value.charAt(index + 1));
            int third = value.charAt(index + 2) == '=' ? 0 : base64Value(value.charAt(index + 2));
            int fourth = value.charAt(index + 3) == '=' ? 0 : base64Value(value.charAt(index + 3));
            if (resultIndex < result.length) {
                result[resultIndex++] = (byte) ((first << 2) | (second >>> 4));
            }
            if (resultIndex < result.length) {
                result[resultIndex++] = (byte) ((second << 4) | (third >>> 2));
            }
            if (resultIndex < result.length) {
                result[resultIndex++] = (byte) ((third << 6) | fourth);
            }
        }
        return result;
    }

    private static int base64Value(char value) {
        if (value >= 'A' && value <= 'Z') return value - 'A';
        if (value >= 'a' && value <= 'z') return value - 'a' + 26;
        if (value >= '0' && value <= '9') return value - '0' + 52;
        if (value == '+') return 62;
        if (value == '/') return 63;
        throw new IllegalArgumentException("Invalid Base64 response");
    }

    private static BrowserCallback callback(int requestId) {
        return event -> dispatch(requestId, event);
    }

    private static void dispatch(int requestId, BrowserResponseEvent event) {
        if (event == null) return;
        switch (eventType(event)) {
            case "complete" -> complete(requestId, eventBody(event), eventStatus(event), eventContentLength(event), eventLocation(event),
                    eventContentType(event), eventRetryAfter(event), eventRateLimitReset(event), eventRateLimitResetAfter(event));
            case "complete-file" -> completeFileUpload(requestId, eventStatus(event), eventContentLength(event), eventLocation(event),
                    eventContentType(event), eventRetryAfter(event), eventRateLimitReset(event), eventRateLimitResetAfter(event));
            case "fail" -> fail(requestId, eventMessage(event));
            case "progress" -> progressValue(requestId, eventLoaded(event), eventTotal(event));
            case "stream-start" -> streamStart(requestId, eventStatus(event), eventContentLength(event), eventLocation(event), eventContentType(event),
                    eventRetryAfter(event), eventRateLimitReset(event), eventRateLimitResetAfter(event));
            case "stream-chunk" -> streamChunk(requestId, eventBody(event));
            case "stream-complete" -> streamComplete(requestId);
            default -> {
            }
        }
    }

    private static void progressValue(int requestId, String loaded, String total) {
        progress(requestId, parseByteValue(loaded), parseByteValue(total));
    }

    private static long parseByteValue(String value) {
        if (value == null || value.isBlank()) return 0L;
        try {
            return Math.max(0L, Long.parseLong(value.strip()));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static HttpHeaders responseHeaders(String contentLength, String location, String contentType,
                                               String retryAfter, String rateLimitReset, String rateLimitResetAfter) {
        HttpHeaders headers = HttpHeaders.empty();
        if (contentLength != null && !contentLength.isEmpty()) headers = headers.with("Content-Length", contentLength);
        if (location != null && !location.isEmpty()) headers = headers.with("Location", location);
        if (contentType != null && !contentType.isEmpty()) headers = headers.with("Content-Type", contentType);
        if (retryAfter != null && !retryAfter.isEmpty()) headers = headers.with("Retry-After", retryAfter);
        if (rateLimitReset != null && !rateLimitReset.isEmpty()) headers = headers.with("RateLimit-Reset", rateLimitReset);
        if (rateLimitResetAfter != null && !rateLimitResetAfter.isEmpty()) {
            headers = headers.with("X-RateLimit-Reset-After", rateLimitResetAfter);
        }
        return headers;
    }

    @JSBody(params = {"event"}, script = "return event && event.type || '';" )
    private static native String eventType(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return event && event.body || '';" )
    private static native String eventBody(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return Number(event && event.status || 0);" )
    private static native int eventStatus(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return event && event.contentLength || '';" )
    private static native String eventContentLength(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return event && event.location || '';" )
    private static native String eventLocation(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return event && event.contentType || '';" )
    private static native String eventContentType(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return event && event.message || '';" )
    private static native String eventMessage(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return !event || event.loaded === undefined || event.loaded === null ? '0' : String(event.loaded);" )
    private static native String eventLoaded(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return !event || event.total === undefined || event.total === null ? '0' : String(event.total);" )
    private static native String eventTotal(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return event && event.retryAfter || '';" )
    private static native String eventRetryAfter(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return event && event.rateLimitReset || '';" )
    private static native String eventRateLimitReset(BrowserResponseEvent event);

    @JSBody(params = {"event"}, script = "return event && event.rateLimitResetAfter || '';" )
    private static native String eventRateLimitResetAfter(BrowserResponseEvent event);

    @JSBody(params = "event", script = "return event.capabilityHeaders || '';")
    private static native String eventCapabilityHeaders(BrowserResponseEvent event);

    @JSBody(params = {"requestId", "url", "method", "headersJson", "selectionId", "fileIndex", "timeout", "callback"}, script = """
            var controllers = window.__remotelyFetchControllers || (window.__remotelyFetchControllers = {});
            var key = String(requestId);
            var target = new URL(url, window.location.href);
            var backendValue = window.__remotelyBackendOrigin || 'https://restudiomc.net';
            var backend = '';
            try { backend = new URL(backendValue, window.location.href).origin; } catch (error) { backend = ''; }
            var selections = window.__reScreenFileSelections;
            var files = selections && selections[String(selectionId)];
            var file = files && files[fileIndex];
            if (!file) {
                callback({type: 'fail', message: 'Browser file handle is unavailable'});
            } else {
                var xhr = new XMLHttpRequest();
                controllers[key] = xhr;
                xhr.open(method, target.toString(), true);
                xhr.withCredentials = target.origin === backend;
                if (timeout > 0) xhr.timeout = Number(timeout);
                var headers = {};
                try { headers = JSON.parse(headersJson || '{}'); } catch (error) { headers = {}; }
                Object.keys(headers).forEach(function(name) { try { xhr.setRequestHeader(name, headers[name]); } catch (error) {} });
                xhr.upload.onprogress = function(event) {
                    var total = event.lengthComputable ? event.total : Number(file.size || 0);
                    var byteValue = function(value) {
                        var numeric = Number(value);
                        return Number.isFinite(numeric) && numeric > 0 ? BigInt(Math.floor(numeric)) : BigInt(0);
                    };
                    callback({type: 'progress', loaded: byteValue(event.loaded), total: byteValue(total)});
                };
                var finished = false;
                var finish = function() {
                    if (finished) return false;
                    finished = true;
                    if (controllers[key] === xhr) delete controllers[key];
                    return true;
                };
                xhr.onload = function() {
                    if (!finish()) return;
                    callback({type: 'complete-file', status: xhr.status, contentLength: xhr.getResponseHeader('content-length') || '', location: xhr.getResponseHeader('location') || '', contentType: xhr.getResponseHeader('content-type') || '', retryAfter: xhr.getResponseHeader('retry-after') || '', rateLimitReset: xhr.getResponseHeader('ratelimit-reset') || xhr.getResponseHeader('x-ratelimit-reset') || xhr.getResponseHeader('x-rate-limit-reset') || '', rateLimitResetAfter: xhr.getResponseHeader('x-ratelimit-reset-after') || xhr.getResponseHeader('x-rate-limit-reset-after') || ''});
                };
                xhr.onerror = function() { if (finish()) callback({type: 'fail', message: 'Browser file upload failed'}); };
                xhr.ontimeout = function() { if (finish()) callback({type: 'fail', message: 'Browser file upload timed out'}); };
                xhr.onabort = function() { if (finish()) callback({type: 'fail', message: 'Browser file upload cancelled'}); };
                xhr.send(file);
            }
            """)
    private static native void fetchBrowserFile(int requestId, String url, String method, String headersJson,
                                                int selectionId, int fileIndex, long timeout, BrowserCallback callback);

    @JSBody(params = {"requestId", "url", "method", "headersJson", "body", "timeout", "callback"}, script = """
            var controllers = window.__remotelyFetchControllers || (window.__remotelyFetchControllers = {});
            var key = String(requestId);
            var target = new URL(url, window.location.href);
            var backendValue = window.__remotelyBackendOrigin || 'https://restudiomc.net';
            var backend = '';
            try { backend = new URL(backendValue, window.location.href).origin; } catch (error) { backend = ''; }
            var xhr = new XMLHttpRequest();
            controllers[key] = xhr;
            xhr.open(method, target.toString(), true);
            xhr.withCredentials = target.origin === backend;
            xhr.responseType = 'arraybuffer';
            if (timeout > 0) xhr.timeout = Number(timeout);
            var headers = {};
            try { headers = JSON.parse(headersJson || '{}'); } catch (error) { headers = {}; }
            Object.keys(headers).forEach(function(name) { try { xhr.setRequestHeader(name, headers[name]); } catch (error) {} });
            xhr.upload.onprogress = function(event) {
                var total = event.lengthComputable ? event.total : 0;
                callback({type: 'progress', loaded: String(Math.max(0, Math.floor(Number(event.loaded || 0)))), total: String(Math.max(0, Math.floor(Number(total || 0))))});
            };
            var finished = false;
            var finish = function() {
                if (finished) return false;
                finished = true;
                if (controllers[key] === xhr) delete controllers[key];
                return true;
            };
            xhr.onload = function() {
                if (!finish()) return;
                var bytes = new Uint8Array(xhr.response || new ArrayBuffer(0));
                var raw = '';
                var chunk = 32768;
                for (var index = 0; index < bytes.length; index += chunk) raw += String.fromCharCode.apply(null, bytes.subarray(index, Math.min(index + chunk, bytes.length)));
                callback({type: 'complete', body: btoa(raw), status: xhr.status, contentLength: xhr.getResponseHeader('content-length') || '', location: xhr.getResponseHeader('location') || '', contentType: xhr.getResponseHeader('content-type') || '', retryAfter: xhr.getResponseHeader('retry-after') || '', rateLimitReset: xhr.getResponseHeader('ratelimit-reset') || xhr.getResponseHeader('x-ratelimit-reset') || xhr.getResponseHeader('x-rate-limit-reset') || '', rateLimitResetAfter: xhr.getResponseHeader('x-ratelimit-reset-after') || xhr.getResponseHeader('x-rate-limit-reset-after') || ''});
            };
            xhr.onerror = function() { if (finish()) callback({type: 'fail', message: 'Browser upload failed'}); };
            xhr.ontimeout = function() { if (finish()) callback({type: 'fail', message: 'Browser upload timed out'}); };
            xhr.onabort = function() { if (finish()) callback({type: 'fail', message: 'Browser upload cancelled'}); };
            try {
                var raw = atob(body || '');
                var bytes = new Uint8Array(raw.length);
                for (var index = 0; index < raw.length; index++) bytes[index] = raw.charCodeAt(index);
                xhr.send(bytes);
            } catch (error) {
                if (finish()) callback({type: 'fail', message: String(error && (error.message || error))});
            }
            """)
    private static native void fetchBrowserUpload(int requestId, String url, String method, String headersJson, String body, long timeout,
                                                  BrowserCallback callback);

    @JSBody(params = {"requestId", "url", "method", "headersJson", "body", "timeout", "noRedirect", "allowCredentials", "permitted", "callback"}, script = """
            var controllers = window.__remotelyFetchControllers || (window.__remotelyFetchControllers = {});
            var key = String(requestId);
            var target = new URL(url, window.location.href);
            var backendValue = window.__remotelyBackendOrigin || 'https://restudiomc.net';
            var backend = '';
            try { backend = new URL(backendValue, window.location.href).origin; } catch (error) { backend = ''; }
            var hosted = target.origin === backend && target.pathname.startsWith('/api/remotely-web/capabilities/');
            var options = {method: method, headers: JSON.parse(headersJson || '{}'), credentials: allowCredentials && target.origin === backend ? 'include' : 'omit',
                redirect: noRedirect || hosted || target.origin === backend && !allowCredentials ? 'error' : 'follow'};
            var controller = typeof AbortController === 'undefined' ? null : new AbortController();
            if (controller) {
                options.signal = controller.signal;
                controllers[key] = controller;
            }
            if (noRedirect && !controller) throw new Error('Browser Drain Transport Is Unavailable');
            var timer = 0;
            if (timeout > 0) timer = window.setTimeout(function() {
                if (controller) {
                    controller.abort();
                }
                finish();
                callback({type: 'fail', message: 'Browser request timed out'});
            }, Number(timeout));
            function finish() {
                if (timer) window.clearTimeout(timer);
                if (controllers[key] === controller) delete controllers[key];
            }
            function decodeBody() {
                if (body === null || body === undefined) return Promise.resolve();
                var parts = [];
                var offset = 0;
                var chunkSize = 262144;
                return new Promise(function(resolve, reject) {
                    function next() {
                        if (controller && controller.signal.aborted) {
                            reject(new Error('Browser request cancelled'));
                            return;
                        }
                        try {
                            var end = Math.min(offset + chunkSize, body.length);
                            var raw = atob(body.substring(offset, end));
                            var bytes = new Uint8Array(raw.length);
                            for (var index = 0; index < raw.length; index++) bytes[index] = raw.charCodeAt(index);
                            parts.push(bytes);
                            offset = end;
                            if (offset >= body.length) {
                                options.body = new Blob(parts);
                                resolve();
                            } else {
                                window.setTimeout(next, 0);
                            }
                        } catch (error) {
                            reject(error);
                        }
                    }
                    window.setTimeout(next, 0);
                });
            }
            function readBody(response) {
                if (!noRedirect) return response.arrayBuffer().then(function(buffer) { return new Uint8Array(buffer); });
                if (!response.body) return Promise.resolve(new Uint8Array(0));
                if (typeof response.body.getReader !== 'function') throw new Error('Browser Drain Transport Is Unavailable');
                var reader = response.body.getReader();
                var limit = method === "GET" && target.pathname === "/api/user/data" ? 1048576 : 65536;
                var parts = [];
                var length = 0;
                function next() {
                    return reader.read().then(function(part) {
                        if (part.done) {
                            var bytes = new Uint8Array(length);
                            var offset = 0;
                            parts.forEach(function(value) { bytes.set(value, offset); offset += value.length; });
                            return bytes;
                        }
                        length += part.value.length;
                        if (length > limit) {
                            reader.cancel().catch(function() {});
                            controller.abort();
                            throw new Error('Browser Drain Response Is Too Large');
                        }
                        parts.push(part.value);
                        return next();
                    });
                }
                return next();
            }
            decodeBody().then(function() {
                if (!permitted()) throw new Error('Browser Request Authority Changed');
                return fetch(target.toString(), options);
            }).then(function(response) {
                return readBody(response).then(function(bytes) {
                    var raw = '';
                    var chunk = 32768;
                    for (var index = 0; index < bytes.length; index += chunk) raw += String.fromCharCode.apply(null, bytes.subarray(index, Math.min(index + chunk, bytes.length)));
                    finish();
                    callback({type: 'complete', body: btoa(raw), status: response.status, contentLength: response.headers.get('content-length') || '', location: response.headers.get('location') || '', contentType: response.headers.get('content-type') || '', retryAfter: response.headers.get('retry-after') || '', rateLimitReset: response.headers.get('ratelimit-reset') || response.headers.get('x-ratelimit-reset') || response.headers.get('x-rate-limit-reset') || '', rateLimitResetAfter: response.headers.get('x-ratelimit-reset-after') || response.headers.get('x-rate-limit-reset-after') || ''});
                });
            }).catch(function(error) {
                finish();
                callback({type: 'fail', message: noRedirect ? 'Collaboration Drain Request Failed' : String(error && (error.message || error))});
            });
            """)
    private static native void fetchBrowser(int requestId, String url, String method, String headersJson, String body, long timeout,
                                            boolean noRedirect, boolean allowCredentials, BrowserPermit permitted, BrowserCallback callback);

    @JSBody(params = {"requestId", "url", "method", "headersJson", "body", "timeout", "callback"}, script = """
            var controllers = window.__remotelyFetchControllers || (window.__remotelyFetchControllers = {});
            var key = String(requestId);
            var target = new URL(url, window.location.href);
            var backendValue = window.__remotelyBackendOrigin || 'https://restudiomc.net';
            var backend = '';
            try { backend = new URL(backendValue, window.location.href).origin; } catch (error) { backend = ''; }
            var headers = JSON.parse(headersJson || '{}');
            var authenticated = target.origin === backend || Object.keys(headers).some(function(name) {
                var key = name.toLowerCase();
                return key === 'authorization' || key === 'x-remotely-web-ticket';
            });
            var options = {method: method, headers: headers, credentials: target.origin === backend ? 'include' : 'omit',
                redirect: authenticated ? 'error' : 'follow'};
            if (body !== null && body !== undefined) {
                var bodyRaw = atob(body);
                var bodyBytes = new Uint8Array(bodyRaw.length);
                for (var bodyIndex = 0; bodyIndex < bodyRaw.length; bodyIndex++) bodyBytes[bodyIndex] = bodyRaw.charCodeAt(bodyIndex);
                options.body = bodyBytes;
            }
            var controller = typeof AbortController === 'undefined' ? null : new AbortController();
            if (controller) {
                options.signal = controller.signal;
                controllers[key] = controller;
            }
            function encode(bytes) {
                var raw = '';
                var chunk = 32768;
                for (var index = 0; index < bytes.length; index += chunk) raw += String.fromCharCode.apply(null, bytes.subarray(index, Math.min(index + chunk, bytes.length)));
                return btoa(raw);
            }
            function deliver(event) {
                return new Promise(function(resolve,reject) {
                    if (!controller || controller.signal.aborted) { reject(new Error('Browser Stream Cancelled')); return; }
                    var aborting=function() { controller.remotelyResume=null; reject(new Error('Browser Stream Cancelled')); };
                    controller.signal.addEventListener('abort',aborting,{once:true});
                    controller.remotelyResume=function(ok,message) {
                        controller.signal.removeEventListener('abort',aborting);
                        controller.remotelyResume=null;
                        if (ok) resolve(); else reject(new Error(message || 'Browser Stream Failed'));
                    };
                    callback(event);
                });
            }
            function chunks(bytes,offset) {
                if (offset>=bytes.length) return Promise.resolve();
                return deliver({type:'stream-chunk',body:encode(bytes.subarray(offset,Math.min(bytes.length,offset+65536)))})
                    .then(function() { return chunks(bytes,offset+65536); });
            }
            function finish() {
                if (timer) window.clearTimeout(timer);
                if (controllers[key] === controller) delete controllers[key];
                callback({type: 'stream-complete'});
            }
            var timer = 0;
            if (timeout > 0) timer = window.setTimeout(function() {
                if (controller) {
                    controller.abort();
                }
                if (controllers[key] === controller) delete controllers[key];
                callback({type: 'fail', message: 'Browser request timed out'});
            }, Number(timeout));
            Promise.resolve().then(function() { return fetch(target.toString(), options); }).then(function(response) {
                var capabilityHeaders = {};
                response.headers.forEach(function(value, name) {
                    if (name.startsWith('x-capability-') || name.startsWith('x-world-')) capabilityHeaders[name] = value;
                });
                return deliver({type: 'stream-start', capabilityHeaders: JSON.stringify(capabilityHeaders), status: response.status, contentLength: response.headers.get('content-length') || '', location: response.headers.get('location') || '', contentType: response.headers.get('content-type') || '', retryAfter: response.headers.get('retry-after') || '', rateLimitReset: response.headers.get('ratelimit-reset') || response.headers.get('x-ratelimit-reset') || response.headers.get('x-rate-limit-reset') || '', rateLimitResetAfter: response.headers.get('x-ratelimit-reset-after') || response.headers.get('x-rate-limit-reset-after') || ''}).then(function() {
                var reader = response.body && response.body.getReader ? response.body.getReader() : null;
                if (!reader) {
                    if (response.headers.get('content-length')==='0') return null;
                    throw new Error('Browser Streaming Download Is Unavailable');
                }
                function pump() {
                    return reader.read().then(function(part) {
                        if (part.done) return null;
                        return chunks(part.value,0).then(pump);
                    });
                }
                return pump();
                });
            }).then(function() {
                finish();
            }).catch(function(error) {
                if (timer) window.clearTimeout(timer);
                if (controllers[key] === controller) delete controllers[key];
                callback({type: 'fail', message: String(error && (error.message || error))});
            });
            """)
    private static native void fetchStreaming(int requestId, String url, String method, String headersJson, String body, long timeout,
                                               BrowserCallback callback);

    @JSBody(params = {"requestId", "ok", "message"}, script = "const owners=window.__remotelyFetchControllers; const owner=owners && owners[String(requestId)]; if (owner && owner.remotelyResume) owner.remotelyResume(ok,message);")
    private static native void acknowledgeStream(int requestId, boolean ok, String message);

    @JSBody(params = {"requestId"}, script = "var controllers = window.__remotelyFetchControllers; if (controllers) { var key = String(requestId); var controller = controllers[key]; if (controller) controller.abort(); delete controllers[key]; }")
    private static native void abort(int requestId);

    private record Pending<T>(BrowserHttpTransport owner, Async<HttpResponse<T>> future, HttpResponse.BodyHandler<T> bodyHandler) {
    }

    @JSFunctor
    private interface BrowserPermit extends JSObject {
        boolean allowed();
    }

    @JSFunctor
    public interface BrowserCallback extends JSObject {
        void accept(BrowserResponseEvent event);
    }

    public interface BrowserResponseEvent extends JSObject {
    }

    private static final class FileUploadPending {
        private final BrowserHttpTransport owner;
        private final Async<HttpResponse<Void>> future;
        private final BiConsumer<Long, Long> progress;

        private FileUploadPending(BrowserHttpTransport owner, Async<HttpResponse<Void>> future, BiConsumer<Long, Long> progress) {
            this.owner = owner;
            this.future = future;
            this.progress = progress;
        }
    }

    private static final class StreamingPending {
        private final BrowserHttpTransport owner;
        private final Async<HttpResponse<Void>> future;
        private final HttpResponse.ChunkConsumer consumer;
        private int statusCode;
        private HttpHeaders headers = HttpHeaders.empty();

        private StreamingPending(BrowserHttpTransport owner, Async<HttpResponse<Void>> future, HttpResponse.ChunkConsumer consumer) {
            this.owner = owner;
            this.future = future;
            this.consumer = consumer;
        }
    }
}
