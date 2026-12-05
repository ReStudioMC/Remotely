package redxax.oxy.remotely.web.platform;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Uint8Array;
import restudio.rescreen.platform.Async;

import java.io.IOException;

final class BrowserSshAssets {
    static Async<byte[]> download(String location, int exact, int limit, String integrity) {
        Async<byte[]> result = Async.pending();
        JSObject operation = fetchAsset(location, exact, limit, integrity, (bytes, failed) -> {
            if (failed) {
                result.fail(new IOException("The Verified Controller Download Failed"));
                return;
            }
            byte[] data = new byte[bytes.getLength()];
            for (int index = 0; index < data.length; index++) data[index] = (byte) bytes.get(index);
            result.complete(data);
        });
        return result.onCancel(() -> abort(operation));
    }

    @JSBody(params = {"location", "exact", "limit", "integrity", "done"}, script = """
            var controller = new AbortController();
            Promise.resolve().then(function() {
                var url = new URL(location, new URL('.', document.baseURI));
                const published = location.startsWith('https://');
                const trusted = function(candidate) {
                    if (candidate.protocol !== 'https:' || candidate.username || candidate.password || candidate.hash || candidate.port) return false;
                    if (url.hostname === 'dev.restudiomc.net') return candidate.hostname === url.hostname;
                    return url.hostname === 'restudiomc.net' && (candidate.hostname === url.hostname
                        || /^[a-f0-9]{32}[.]r2[.]cloudflarestorage[.]com$/.test(candidate.hostname));
                };
                if (published ? !trusted(url) : url.origin !== window.location.origin) throw new Error();
                return fetch(url, {
                    signal: controller.signal, redirect: published ? 'follow' : 'error', mode: published ? 'cors' : 'same-origin', credentials: 'omit',
                    cache: integrity ? 'default' : 'no-store', integrity: integrity
                }).then(function(response) {
                    if (published && !trusted(new URL(response.url))) throw new Error();
                    return response;
                });
            }).then(function(response) {
                if (!response.ok || !response.body) throw new Error();
                var reader = response.body.getReader();
                var data = new Uint8Array(limit);
                var offset = 0;
                function read() {
                    return reader.read().then(function(next) {
                        if (next.done) {
                            if (offset < 1 || (exact && offset !== exact)) throw new Error();
                            return data.subarray(0, offset);
                        }
                        if (next.value.length > limit - offset) {
                            return reader.cancel().then(function() { throw new Error(); });
                        }
                        data.set(next.value, offset);
                        offset += next.value.length;
                        return read();
                    });
                }
                return read();
            }).then(function(data) { done(data, false); }, function() { done(null, true); });
            return controller;
            """)
    private static native JSObject fetchAsset(String location, int exact, int limit, String integrity, Downloaded done);

    @JSBody(params = "operation", script = "operation.abort();")
    private static native void abort(JSObject operation);

    @JSFunctor
    private interface Downloaded extends JSObject {
        void complete(Uint8Array bytes, boolean failed);
    }

}
