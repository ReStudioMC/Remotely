package redxax.oxy.remotely.web.platform;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import restudio.rebase.backend.feature.RewindFeature;
import restudio.rebase.rewind.RewindClient;
import restudio.rebase.rewind.HostedRewindEndpoint;
import restudio.rebase.rewind.RewindFeatures;
import restudio.rebase.rewind.RewindOperations;
import restudio.rescreen.config.ConfigStore;
import restudio.rescreen.platform.Async;

import java.util.Objects;

public final class BrowserRewindTransport implements AutoCloseable {
    private final BrowserRemotelyServerApi api;
    private final BrowserRemotelyConfigStore config;
    private final RewindOperations.Registry operations;
    private final Runnable authorityListener = this::rotate;
    private final Runnable expiryListener = this::retire;
    private RewindFeatures.Registration registration;
    private boolean closed;
    private Owner current;

    private BrowserRewindTransport(BrowserRemotelyServerApi api, ConfigStore config) {
        this.api = Objects.requireNonNull(api, "api");
        if (!(Objects.requireNonNull(config, "config") instanceof BrowserRemotelyConfigStore storage)) {
            throw new IllegalArgumentException("Rewind Operation Storage Is Unavailable");
        }
        this.config = storage;
        operations = storage.rewindOperations();
        rotate();
    }

    public static BrowserRewindTransport install(BrowserRemotelyServerApi api, ConfigStore config) {
        BrowserRewindTransport transport = new BrowserRewindTransport(api, config);
        BrowserLaunchSession.addAuthStateListener(transport.authorityListener);
        BrowserLaunchSession.addTicketListener(transport.authorityListener);
        BrowserLaunchSession.addSessionExpiryListener(transport.expiryListener);
        transport.registration = RewindFeatures.install(transport::forInstance, transport::forServer, BrowserRewindTransport::operationId);
        return transport;
    }

    private RewindFeature forInstance(Object target) {
        rotate();
        Owner owner = current;
        if (!(target instanceof BrowserServerConfigurationTarget server) || !"RESTUDIO".equalsIgnoreCase(server.backendType())
                || server.id().isBlank() || owner == null || owner.authority.demo()) return RewindFeatures.unavailable();
        String id = server.id();
        return new RewindClient(endpoint(owner, id),
                () -> owner.active() && "RESTUDIO".equalsIgnoreCase(server.backendType()) && id.equals(server.id()), operations(owner, id));
    }

    private RewindFeature forServer(String serverId) {
        rotate();
        Owner owner = current;
        return owner != null && !owner.authority.demo()
                ? new RewindClient(endpoint(owner, serverId), owner::active, operations(owner, serverId)) : RewindFeatures.unavailable();
    }

    private HostedRewindEndpoint endpoint(Owner owner, String serverId) {
        return new HostedRewindEndpoint(api.hostedCapabilities(owner.authority.subjectId(), serverId, owner::active), api::invalidateBrowserReadCache);
    }

    private void rotate() {
        if (closed) return;
        if (current != null && current.active()) return;
        retire();
        if (BrowserLaunchSession.authenticated() && !api.session().subjectId().isBlank()) current = new Owner(api.session());
    }

    private void retire() {
        if (current != null) current.retired = true;
        current = null;
    }

    private RewindOperations operations(Owner owner, String serverId) {
        String key = RewindOperations.storageKey(api.rewindEnvironment(), owner.authority.subjectId(), serverId);
        return operations.resolve(key, () -> new Store(config, key));
    }

    static final class Store implements RewindOperations.Store {
        private final BrowserRemotelyConfigStore config;
        private final String key;

        Store(BrowserRemotelyConfigStore config, String key) {
            this.config = config;
            this.key = key;
        }

        public Async<String> load() {
            return Async.supplyAsync(() -> config.readRewind(key));
        }

        public Async<Void> save(String expected, String value) {
            Async<Void> result = Async.pending();
            Throwable[] failure = new Throwable[1];
            try {
                withLock(config.rewindStorageKey(key), () -> {
                    if (result.isDone()) return false;
                    try {
                        String saved = config.readRewind(key);
                        if (!saved.equals(expected)) throw new IllegalStateException("Rewind Operation Changed. Refresh And Recover It");
                        config.writeRewind(key, value);
                        if (!config.readRewind(key).equals(value)) throw new IllegalStateException("Rewind Operation Could Not Be Verified");
                        return true;
                    } catch (Throwable error) {
                        failure[0] = error;
                        return false;
                    }
                }, message -> {
                    if (failure[0] != null) result.fail(failure[0]);
                    else if (message != null) result.fail(new IllegalStateException(message));
                    else result.complete(null);
                });
            } catch (Throwable error) {
                result.fail(new IllegalStateException("Rewind Operation Storage Is Unavailable. Allow Browser Storage And Retry", error));
            }
            return result;
        }
    }

    @JSFunctor
    private interface LockedWrite extends JSObject {
        boolean run();
    }

    @JSFunctor
    private interface LockCallback extends JSObject {
        void complete(String failure);
    }

    @JSBody(params = {"key", "write", "callback"}, script = """
            var done = false;
            var timer = 0;
            var deadline = Date.now() + 2000;
            function finish(message) {
                if (done) return;
                done = true;
                if (timer) window.clearTimeout(timer);
                callback(message);
            }
            try {
                if (!window.isSecureContext || !window.navigator || !window.navigator.locks
                        || typeof window.navigator.locks.request !== 'function') {
                    finish('Safe Rewind Storage Is Unavailable. Use A Secure Browser With Storage Enabled');
                    return;
                }
                timer = window.setTimeout(function() {
                    finish('Rewind Operation Lock Timed Out. Retry Shortly');
                }, 2000);
                window.navigator.locks.request(key, {mode: 'exclusive', ifAvailable: true}, function(lock) {
                    if (done || Date.now() >= deadline) return 'Rewind Operation Lock Timed Out. Retry Shortly';
                    if (!lock) return 'Rewind Is Saving In Another Tab. Retry Shortly';
                    try {
                        return write() ? null : 'Rewind Operation Was Not Saved. Refresh And Recover It';
                    } catch (error) {
                        return 'Rewind Operation Storage Failed. Allow Browser Storage And Retry';
                    }
                }).then(finish, function() {
                    finish('Rewind Operation Lock Failed. Use A Secure Browser With Storage Enabled');
                });
            } catch (error) {
                finish('Rewind Operation Lock Failed. Use A Secure Browser With Storage Enabled');
            }
            """)
    private static native void withLock(String key, LockedWrite write, LockCallback callback);

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        retire();
        BrowserLaunchSession.removeAuthStateListener(authorityListener);
        BrowserLaunchSession.removeTicketListener(authorityListener);
        BrowserLaunchSession.removeSessionExpiryListener(expiryListener);
        if (registration != null) registration.close();
        registration = null;
    }

    private final class Owner {
        private final BrowserLaunchSession.Metadata authority;
        private boolean retired;

        private Owner(BrowserLaunchSession.Metadata authority) {
            this.authority = authority;
        }

        private boolean active() {
            if (closed || retired || current != this || !BrowserLaunchSession.authenticated() || !authority.sameAuthority(api.session())) {
                retired = true;
                return false;
            }
            return true;
        }

    }

    @JSBody(script = "if (!window.crypto || !window.crypto.getRandomValues) throw new Error('Secure Browser Entropy Is Unavailable'); var b = new Uint8Array(16); window.crypto.getRandomValues(b); b[6] = (b[6] & 15) | 64; b[8] = (b[8] & 63) | 128; var s = Array.from(b, function(v) { return v.toString(16).padStart(2, '0'); }).join(''); return s.slice(0,8)+'-'+s.slice(8,12)+'-'+s.slice(12,16)+'-'+s.slice(16,20)+'-'+s.slice(20);")
    private static native String operationId();
}
