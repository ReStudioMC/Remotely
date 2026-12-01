package redxax.oxy.remotely.web.platform;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import restudio.rescreen.platform.Async;
import restudio.rescreen.util.NotificationDetails;

import java.net.URI;
import java.util.Locale;

final class BrowserLocalNetworkAccess {
    private BrowserLocalNetworkAccess() { }

    static <T> Async<T> explain(URI endpoint, Throwable failure) {
        String host = endpoint.getHost().toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        boolean loopback = host.equals("localhost") || host.endsWith(".localhost") || host.equals("[::1]")
                || host.matches("127(?:\\.[0-9]{1,3}){3}");
        if (!socketFailure(failure) || !loopback && !privateHost(host)) return Async.failed(failure);
        Async<Boolean> permission = Async.pending();
        try {
            query(loopback, permission::complete);
        } catch (RuntimeException | LinkageError unavailable) {
            permission.complete(false);
        }
        return permission.thenCompose(blocked -> Async.failed(blocked ? new Blocked(failure) : failure));
    }

    private static boolean socketFailure(Throwable failure) {
        String message = failure.getMessage();
        return "WebSocket Connection Failed".equals(message) || "WebSocket Closed Before Opening".equals(message)
                || "Direct Controller Connection Timed Out".equals(message) || "Direct Controller Connection Closed".equals(message);
    }

    private static boolean privateHost(String host) {
        if (host.endsWith(".local") || host.endsWith(".ts.net") || host.startsWith("[fc") || host.startsWith("[fd")
                || host.matches("\\[fe[89ab][0-9a-f]:.*\\]")) return true;
        if (!host.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) return false;
        String[] parts = host.split("\\.");
        int first = Integer.parseInt(parts[0]);
        int second = Integer.parseInt(parts[1]);
        return first == 10 || first == 172 && second >= 16 && second <= 31 || first == 192 && second == 168
                || first == 169 && second == 254 || first == 100 && second >= 64 && second <= 127;
    }

    private static final class Blocked extends IllegalStateException implements NotificationDetails.Described {
        Blocked(Throwable cause) {
            super("Allow Local Network Access In This Site's Browser Settings, Then Retry The Controller", cause);
        }

        @Override public String notificationDescription() { return getMessage(); }
    }

    @JSFunctor
    private interface Result extends JSObject {
        void complete(boolean blocked);
    }

    @JSBody(params = {"loopback", "result"}, script = """
        const permissions = typeof navigator === 'undefined' ? null : navigator.permissions;
        if (!permissions || typeof permissions.query !== 'function') { result(false); return; }
        const name = loopback ? 'loopback-network' : 'local-network';
        let settled = false;
        const complete = blocked => {
            if (settled) return;
            settled = true;
            result(blocked);
        };
        const timeout = setTimeout(() => complete(false), 400);
        Promise.resolve().then(() => permissions.query({name: name})).then(status => {
            clearTimeout(timeout);
            complete(status && status.state === 'denied');
        }, () => {
            clearTimeout(timeout);
            complete(false);
        });
        """)
    private static native void query(boolean loopback, Result result);
}
