package redxax.oxy.remotely.web.platform;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.HostAvailability;
import redxax.oxy.remotely.agent.catalog.registry.AcpRegistryClient;
import redxax.oxy.remotely.agent.catalog.registry.AcpRegistryParser;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpHeaders;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpResponse;
import restudio.rescreen.platform.http.HttpTransport;

import java.util.List;
import java.util.Map;

public final class BrowserAcpRegistryTransport implements HttpTransport, AutoCloseable {
    private final HostAvailability supported;
    private Pending<?> current;
    private boolean closed;

    public BrowserAcpRegistryTransport() {
        String reason = missingCapability();
        supported = reason.isEmpty() ? HostAvailability.ready() : HostAvailability.unavailable(reason);
    }

    public synchronized HostAvailability availability() {
        return closed ? HostAvailability.unavailable("Registry Transport Is Closed") : supported;
    }

    @Override public <T> Async<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        if (handler == null) return Async.failed(new IllegalArgumentException("Registry Response Handler Is Required"));
        String etag;
        int timeout;
        try {
            etag = validate(request);
            long millis = request.timeout().orElse(AcpRegistryClient.TIMEOUT).toMillis();
            if (millis <= 0) throw new IllegalArgumentException("Registry Deadline Must Be Positive");
            timeout = (int) Math.min(millis, AcpRegistryClient.TIMEOUT.toMillis());
        } catch (RuntimeException failure) { return Async.failed(failure); }
        Pending<T> pending = new Pending<>(Async.pending(), handler);
        synchronized (this) {
            HostAvailability available = availability();
            if (!available.available()) return Async.failed(new IllegalStateException(available.reason()));
            if (current != null) return Async.failed(new IllegalStateException("A Registry Fetch Is Already Running"));
            current = pending;
        }
        pending.result.onCancel(() -> cancel(pending));
        try {
            RequestHandle handle = fetchRegistry(etag, timeout, event -> complete(pending, event));
            synchronized (this) {
                if (current == pending) pending.handle = handle;
                else abort(handle);
            }
        } catch (RuntimeException failure) { fail(pending, failure); }
        return pending.result;
    }

    @Override public Async<HttpResponse<Void>> sendStreaming(HttpRequest request, HttpResponse.ChunkConsumer consumer) {
        if (consumer == null) return Async.failed(new IllegalArgumentException("Registry Response Consumer Is Required"));
        return sendAsync(request, bytes -> { consumer.accept(bytes); return null; });
    }

    private static String validate(HttpRequest request) {
        if (request == null || !AcpRegistryClient.SOURCE.equals(request.uri().toString()) || !request.method().equals("GET")
                || request.bodyPublisher().isPresent()) throw new IllegalArgumentException("Only The Official Registry GET Endpoint Is Allowed");
        Map<String, List<String>> headers = request.headers().map();
        if (headers.size() > 2) throw new IllegalArgumentException("Registry Request Headers Are Not Allowed");
        String etag = "";
        for (Map.Entry<String, List<String>> header : headers.entrySet()) {
            if (header.getValue().size() != 1) throw new IllegalArgumentException("Registry Request Header Is Invalid");
            String value = header.getValue().getFirst();
            if (header.getKey().equalsIgnoreCase("Accept") && "application/json".equals(value)) continue;
            if (!header.getKey().equalsIgnoreCase("If-None-Match") || !validEtag(value)) {
                throw new IllegalArgumentException("Registry Request Header Is Not Allowed");
            }
            etag = value;
        }
        return etag;
    }

    private static boolean validEtag(String value) {
        if (value.length() > 256) return false;
        int start = value.startsWith("W/") ? 2 : 0;
        if (value.length() - start < 2 || value.charAt(start) != '"' || value.charAt(value.length() - 1) != '"') return false;
        for (int index = start + 1; index < value.length() - 1; index++) {
            char next = value.charAt(index);
            if (next < 33 || next > 126 || next == '"') return false;
        }
        return true;
    }

    private <T> void complete(Pending<T> pending, ResponseEvent event) {
        synchronized (this) {
            if (current != pending || closed || pending.result.isDone()) return;
            current = null;
            pending.handle = null;
        }
        try {
            String failure = message(event);
            if (!failure.isEmpty()) throw new IllegalStateException(failure.length() <= 512 ? failure : "Registry Fetch Failed");
            int status = status(event);
            if (status != 200 && status != 304) throw new IllegalStateException("Registry Returned HTTP " + status);
            HttpHeaders headers = HttpHeaders.empty();
            String contentType = checkedHeader(contentType(event), 128);
            String etag = checkedHeader(etag(event), 256);
            String contentLength = checkedHeader(contentLength(event), 24);
            if (!contentType.isEmpty()) headers = headers.with("Content-Type", contentType);
            if (!etag.isEmpty()) headers = headers.with("ETag", etag);
            if (!contentLength.isEmpty()) headers = headers.with("Content-Length", contentLength);
            String body = body(event);
            int maximumEncoded = ((AcpRegistryParser.MAX_BYTES + 2) / 3) * 4;
            if (body.length() > maximumEncoded || body.length() % 4 != 0) throw new IllegalStateException("Registry Response Exceeds Its Byte Limit");
            int padding = body.endsWith("==") ? 2 : body.endsWith("=") ? 1 : 0;
            if (body.length() / 4 * 3 - padding > AcpRegistryParser.MAX_BYTES) throw new IllegalStateException("Registry Response Exceeds Its Byte Limit");
            byte[] bytes = BrowserHttpTransport.decodeBase64(body);
            T value = pending.handler.apply(bytes);
            pending.result.complete(new HttpResponse<>(status, headers, value));
        } catch (Exception failure) { pending.result.fail(failure); }
    }

    private static String checkedHeader(String value, int maximum) {
        if (value.length() > maximum || value.chars().anyMatch(Character::isISOControl)) throw new IllegalStateException("Registry Response Header Is Invalid");
        return value;
    }

    private void fail(Pending<?> pending, Throwable failure) {
        RequestHandle handle;
        synchronized (this) {
            if (current != pending) return;
            current = null;
            handle = pending.handle;
            pending.handle = null;
        }
        abort(handle);
        pending.result.fail(failure);
    }

    private void cancel(Pending<?> pending) {
        RequestHandle handle;
        synchronized (this) {
            if (current != pending) return;
            current = null;
            handle = pending.handle;
            pending.handle = null;
        }
        abort(handle);
    }

    @Override public void close() {
        Pending<?> pending;
        synchronized (this) {
            if (closed) return;
            closed = true;
            pending = current;
            current = null;
        }
        if (pending != null) {
            abort(pending.handle);
            pending.handle = null;
            pending.result.fail(new IllegalStateException("Registry Transport Is Closed"));
        }
    }

    private static final class Pending<T> {
        private final Async<HttpResponse<T>> result;
        private final HttpResponse.BodyHandler<T> handler;
        private RequestHandle handle;
        private Pending(Async<HttpResponse<T>> result, HttpResponse.BodyHandler<T> handler) { this.result = result; this.handler = handler; }
    }

    private interface RequestHandle extends JSObject { }
    private interface ResponseEvent extends JSObject { }
    @JSFunctor private interface Callback extends JSObject { void accept(ResponseEvent event); }

    @JSBody(script = """
            if (typeof fetch !== 'function' || typeof Promise !== 'function' || typeof AbortController !== 'function' || typeof ReadableStream !== 'function'
                    || typeof ReadableStream.prototype.getReader !== 'function' || typeof Uint8Array !== 'function'
                    || typeof btoa !== 'function' || typeof setTimeout !== 'function' || typeof clearTimeout !== 'function'
                    || typeof performance === 'undefined' || typeof performance.now !== 'function') {
                return 'Registry Fetch Requires Streaming HTTP, Cancellation And A Deadline Clock';
            }
            return '';
            """)
    private static native String missingCapability();

    @JSBody(params = {"etag", "timeout", "callback"}, script = """
            var limit = 2097152;
            var endpoint = 'https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json';
            var controller = new AbortController();
            var reader = null;
            var bodyStream = null;
            var parts = [];
            var length = 0;
            var chunks = 0;
            var done = false;
            var deadline = performance.now() + timeout;
            var timer = 0;
            function release() {
                if (timer) clearTimeout(timer);
                timer = 0;
                parts = [];
                callback = null;
            }
            function stop(message, notify) {
                if (done) return;
                done = true;
                try { controller.abort(); } catch (ignored) {}
                if (reader) {
                    var active = reader;
                    reader = null;
                    try { active.cancel().catch(function() {}).then(function() { try { active.releaseLock(); } catch (ignored) {} }); } catch (ignored) {}
                } else if (bodyStream) {
                    try { bodyStream.cancel().catch(function() {}); } catch (ignored) {}
                }
                bodyStream = null;
                var deliver = callback;
                release();
                if (notify && deliver) deliver({message: message});
            }
            function current() {
                if (done) return false;
                if (performance.now() >= deadline) {
                    stop('Registry Fetch Timed Out', true);
                    return false;
                }
                return true;
            }
            function header(response, name, maximum) {
                var value = response.headers.get(name) || '';
                if (value.length > maximum) throw new Error('Registry Response Header Is Invalid');
                for (var index = 0; index < value.length; index++) {
                    var code = value.charCodeAt(index);
                    if (code < 32 || code >= 127 && code <= 159) throw new Error('Registry Response Header Is Invalid');
                }
                return value;
            }
            function success(status, headers, bytes) {
                if (!current()) return;
                var raw = '';
                for (var offset = 0; offset < bytes.length; offset += 32768) {
                    if (!current()) return;
                    raw += String.fromCharCode.apply(null, bytes.subarray(offset, Math.min(offset + 32768, bytes.length)));
                }
                var body = btoa(raw);
                if (!current()) return;
                done = true;
                if (reader) {
                    try { reader.releaseLock(); } catch (ignored) {}
                    reader = null;
                }
                bodyStream = null;
                var deliver = callback;
                release();
                deliver({status: status, body: body, contentType: headers.contentType, etag: headers.etag, contentLength: headers.contentLength});
            }
            timer = setTimeout(function() { stop('Registry Fetch Timed Out', true); }, timeout);
            var headers = {'Accept': 'application/json'};
            if (etag) headers['If-None-Match'] = etag;
            Promise.resolve().then(function() {
                if (!current()) return null;
                return fetch(endpoint, {method: 'GET', mode: 'cors', credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer',
                        cache: 'no-store', headers: headers, signal: controller.signal});
            }).then(function(response) {
                if (!response) return;
                bodyStream = response.body;
                if (!current()) {
                    if (response.body) response.body.cancel().catch(function() {});
                    return;
                }
                if (response.redirected || response.url !== endpoint || response.type === 'opaque' || response.type === 'opaqueredirect') {
                    throw new Error('Registry Response Endpoint Is Invalid');
                }
                if (response.status !== 200 && response.status !== 304) throw new Error('Registry Returned HTTP ' + response.status);
                var values = {contentType: header(response, 'content-type', 128), etag: header(response, 'etag', 256),
                        contentLength: header(response, 'content-length', 24)};
                if (values.contentLength && (!/^[0-9]{1,20}$/.test(values.contentLength) || Number(values.contentLength) > limit)) {
                    throw new Error('Registry Response Exceeds Its Byte Limit');
                }
                if (response.status === 304) {
                    if (response.body) response.body.cancel().catch(function() {});
                    success(304, values, new Uint8Array(0));
                    return;
                }
                if (!response.body || typeof response.body.getReader !== 'function') throw new Error('Registry Response Has No Readable Body');
                reader = response.body.getReader();
                function read() {
                    if (!current()) return Promise.resolve();
                    return reader.read().then(function(part) {
                        if (!current()) return;
                        if (part.done) {
                            var bytes = new Uint8Array(length);
                            var offset = 0;
                            parts.forEach(function(value) { bytes.set(value, offset); offset += value.length; });
                            success(200, values, bytes);
                            return;
                        }
                        if (!(part.value instanceof Uint8Array) || part.value.byteLength > limit - length || ++chunks > 4096) {
                            throw new Error('Registry Response Exceeds Its Byte Or Chunk Limit');
                        }
                        length += part.value.byteLength;
                        parts.push(new Uint8Array(part.value));
                        return read();
                    });
                }
                return read();
            }).catch(function(error) {
                var message = error && error.message || '';
                if (message.indexOf('Registry ') !== 0 || message.length > 128) {
                    message = 'Registry Fetch Failed. Browser Network, CORS Or Redirect Policy Blocked The Official Endpoint';
                }
                stop(message, true);
            });
            return {cancel: function() { stop('Registry Fetch Was Cancelled', false); }};
            """)
    private static native RequestHandle fetchRegistry(String etag, int timeout, Callback callback);

    @JSBody(params = {"handle"}, script = "if (handle && typeof handle.cancel === 'function') handle.cancel();")
    private static native void abort(RequestHandle handle);
    @JSBody(params = {"event"}, script = "return event && event.message || '';")
    private static native String message(ResponseEvent event);
    @JSBody(params = {"event"}, script = "return Number(event && event.status || 0);")
    private static native int status(ResponseEvent event);
    @JSBody(params = {"event"}, script = "return event && event.body || '';")
    private static native String body(ResponseEvent event);
    @JSBody(params = {"event"}, script = "return event && event.contentType || '';")
    private static native String contentType(ResponseEvent event);
    @JSBody(params = {"event"}, script = "return event && event.etag || '';")
    private static native String etag(ResponseEvent event);
    @JSBody(params = {"event"}, script = "return event && event.contentLength || '';")
    private static native String contentLength(ResponseEvent event);
}
