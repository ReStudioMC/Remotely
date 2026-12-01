package redxax.oxy.remotely.web.platform;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Uint8Array;
import restudio.rescreen.platform.Async;

import java.net.URI;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Consumer;

final class BrowserSshSetup implements AutoCloseable {
    private static final int CHUNK_BYTES = 32 * 1024;
    private static final int MAX_UPLOAD_BYTES = 256 * 1024 * 1024;
    private final Async<Void> ready = Async.pending();
    private final Consumer<String> fingerprint;
    private JSObject worker;
    private String offer;
    private int stepId;
    private Async<Output> execution;
    private Async<Void> transfer;
    private byte[] bytes;
    private int offset;

    private BrowserSshSetup(Consumer<String> fingerprint) {
        this.fingerprint = fingerprint;
        ready.onCancel(this::close);
    }

    static BrowserSshSetup open(URI origin, UUID attemptId, String endpoint, String ticket, String username, byte[] password,
                                byte[] key, byte[] passphrase, Consumer<String> fingerprint) {
        BrowserSshSetup setup = new BrowserSshSetup(fingerprint);
        try {
            if (!validEndpoint(origin, attemptId, endpoint) || ticket == null || !ticket.matches("[A-Za-z0-9_-]{32,256}")
                    || username == null || username.isBlank() || username.length() > 512
                    || password.length > 4096 || key.length > 128 * 1024 || passphrase.length > 4096
                    || (password.length == 0) == (key.length == 0) || password.length > 0 && passphrase.length > 0) {
                setup.fail("SSH Setup Configuration Is Invalid");
                return setup;
            }
            Uint8Array passwordBytes = browserBytes(password, 0, password.length);
            Uint8Array keyBytes = browserBytes(key, 0, key.length);
            Uint8Array passphraseBytes = browserBytes(passphrase, 0, passphrase.length);
            setup.worker = create(endpoint, ticket, username, passwordBytes, keyBytes, passphraseBytes, setup::message);
            if (setup.worker == null) setup.fail("Browser SSH Engine Could Not Start");
        } catch (RuntimeException failure) {
            setup.fail("Browser SSH Setup Could Not Start");
        } finally {
            Arrays.fill(password, (byte) 0);
            Arrays.fill(key, (byte) 0);
            Arrays.fill(passphrase, (byte) 0);
        }
        return setup;
    }

    private static boolean validEndpoint(URI origin, UUID attemptId, String value) {
        if (origin == null || attemptId == null || value == null || !"https".equalsIgnoreCase(origin.getScheme())) return false;
        URI endpoint = URI.create(value);
        int originPort = origin.getPort() == -1 ? 443 : origin.getPort();
        int targetPort = endpoint.getPort() == -1 ? 443 : endpoint.getPort();
        return "wss".equalsIgnoreCase(endpoint.getScheme()) && endpoint.getHost() != null
                && endpoint.getHost().equalsIgnoreCase(origin.getHost()) && originPort == targetPort
                && endpoint.getUserInfo() == null && endpoint.getRawQuery() == null && endpoint.getRawFragment() == null
                && ("/ws/remotely-web/ssh-setup/" + attemptId).equals(endpoint.getRawPath());
    }

    Async<Void> authenticated() {
        return ready;
    }

    boolean confirm(String value) {
        if (worker == null || offer == null || !offer.equals(value)) return false;
        offer = null;
        if (confirm(worker, value)) return true;
        fail("SSH Host Fingerprint Could Not Be Confirmed");
        return false;
    }

    Async<Output> execute(String command, long timeoutMillis) {
        return execute(command, timeoutMillis, new byte[0]);
    }

    Async<Output> execute(String command, long timeoutMillis, byte[] secretInput) {
        try {
            return executeWithInput(command, timeoutMillis, secretInput);
        } finally {
            Arrays.fill(secretInput, (byte) 0);
        }
    }

    private Async<Output> executeWithInput(String command, long timeoutMillis, byte[] secretInput) {
        if (!idle()) return Async.failed(new IllegalStateException("SSH Setup Is Unavailable"));
        if (command == null || command.isBlank() || command.length() > 64 * 1024 || timeoutMillis < 1 || timeoutMillis > 245_000
                || secretInput.length > 4096) {
            return Async.failed(new IllegalArgumentException("SSH Setup Command Is Invalid"));
        }
        Async<Output> result = Async.<Output>pending().onCancel(this::close);
        execution = result;
        Uint8Array input = browserBytes(secretInput, 0, secretInput.length);
        if (!execute(worker, ++stepId, command, (int) timeoutMillis, input)) fail("SSH Setup Command Could Not Start");
        return result;
    }

    Async<Void> upload(String remotePath, byte[] verifiedBytes, boolean createExclusive) {
        if (!idle()) return Async.failed(new IllegalStateException("SSH Setup Is Unavailable"));
        if (!createExclusive || remotePath == null || remotePath.isBlank() || remotePath.length() > 4096
                || verifiedBytes == null || verifiedBytes.length == 0 || verifiedBytes.length > MAX_UPLOAD_BYTES) {
            return Async.failed(new IllegalArgumentException("SSH Setup Upload Is Invalid"));
        }
        Async<Void> result = Async.<Void>pending().onCancel(this::close);
        transfer = result;
        bytes = verifiedBytes;
        offset = 0;
        if (!upload(worker, ++stepId, remotePath, bytes.length)) fail("SSH Setup Upload Could Not Start");
        return result;
    }

    private boolean idle() {
        return worker != null && ready.isDone() && ready.failure() == null && execution == null && transfer == null;
    }

    private void message(String type, String message, int id, int exit, String stdout, String stderr) {
        if (worker == null) return;
        switch (type) {
            case "setup-fingerprint" -> {
                if (!message.matches("SHA256:[A-Za-z0-9+/]{43}") || ready.isDone() || offer != null) {
                    fail("SSH Host Fingerprint Is Invalid");
                    return;
                }
                offer = message;
                fingerprint.accept(message);
            }
            case "setup-ready" -> ready.complete(null);
            case "setup-exec-done" -> {
                if (id != stepId || execution == null) return;
                Async<Output> result = execution;
                execution = null;
                result.complete(new Output(exit, stdout, stderr));
            }
            case "setup-upload-next" -> {
                if (id != stepId || transfer == null) return;
                if (offset == bytes.length) {
                    if (!finish(worker, id)) fail("SSH Setup Upload Could Not Finish");
                } else {
                    int length = Math.min(CHUNK_BYTES, bytes.length - offset);
                    Uint8Array values = browserBytes(bytes, offset, length);
                    offset += length;
                    if (!chunk(worker, id, values)) fail("SSH Setup Upload Was Interrupted");
                }
            }
            case "setup-upload-done" -> {
                if (id != stepId || transfer == null) return;
                Async<Void> result = transfer;
                transfer = null;
                bytes = null;
                result.complete(null);
            }
            case "error" -> fail(message.isBlank() ? "SSH Setup Connection Failed" : message);
            default -> { }
        }
    }

    private static Uint8Array browserBytes(byte[] source, int offset, int length) {
        Uint8Array result = Uint8Array.create(length);
        for (int index = 0; index < length; index++) result.set(index, (short) (source[offset + index] & 0xff));
        return result;
    }

    private void fail(String message) {
        reject(new IllegalStateException(message));
    }

    void reject(RuntimeException failure) {
        if (worker != null) {
            stop(worker);
            worker = null;
        }
        offer = null;
        bytes = null;
        Async<Output> running = execution;
        Async<Void> uploading = transfer;
        execution = null;
        transfer = null;
        ready.fail(failure);
        if (running != null) running.fail(failure);
        if (uploading != null) uploading.fail(failure);
    }

    @Override
    public void close() {
        fail("SSH Setup Closed");
    }

    record Output(int exit, String stdout, String stderr) { }

    @JSFunctor
    interface Message extends JSObject {
        void receive(String type, String message, int id, int exit, String stdout, String stderr);
    }

    @JSBody(params = {"endpoint", "ticket", "username", "password", "key", "passphrase", "receive"}, script = """
            const state = {};
            const clear = function() {
                if (!password) return;
                if (password.byteLength) password.fill(0);
                if (key.byteLength) key.fill(0);
                if (passphrase.byteLength) passphrase.fill(0);
                password = key = passphrase = null;
                ticket = '';
            };
            state.clear = clear;
            try {
                const worker = new Worker(new URL('ssh/restudio-ssh-worker.js', document.baseURI), {name: 'SSH Host Setup'});
                state.worker = worker;
                let boot = window.setTimeout(function() {
                    receive('error', 'Browser SSH Engine Start Expired', 0, 0, '', '');
                }, 15000);
                state.cancelBoot = function() { window.clearTimeout(boot); };
                worker.onmessage = function(event) {
                    const value = event.data || {};
                    if (value.type === 'engine-ready' && password) {
                        state.cancelBoot();
                        try {
                            worker.postMessage({type: 'setup-open', endpoint: endpoint, ticket: ticket, username: username,
                                password: password, key: key, passphrase: passphrase}, [password.buffer, key.buffer, passphrase.buffer]);
                        } catch (error) {
                            receive('error', 'Browser SSH Setup Could Not Start', 0, 0, '', '');
                        }
                        clear();
                        return;
                    }
                    receive(String(value.type || ''), String(value.message || ''), Number(value.id || 0),
                        Number(value.exit || 0), String(value.stdout || ''), String(value.stderr || ''));
                };
                worker.onerror = function(event) {
                    event.preventDefault();
                    receive('error', 'Browser SSH Engine Failed', 0, 0, '', '');
                };
                return state;
            } catch (error) {
                clear();
                return null;
            }
            """)
    private static native JSObject create(String endpoint, String ticket, String username, Uint8Array password, Uint8Array key,
                                           Uint8Array passphrase, Message receive);

    @JSBody(params = {"state", "fingerprint"}, script = """
            try { state.worker.postMessage({type: 'setup-confirm', fingerprint: fingerprint}); return true; }
            catch (error) { return false; }
            """)
    private static native boolean confirm(JSObject state, String fingerprint);

    @JSBody(params = {"state", "id", "command", "timeout", "input"}, script = """
            try {
                state.worker.postMessage({type: 'setup-step', kind: 'exec', id: id, command: command, timeout: timeout, input: input}, [input.buffer]);
                return true;
            } catch (error) {
                input.fill(0);
                return false;
            }
            """)
    private static native boolean execute(JSObject state, int id, String command, int timeout, Uint8Array input);

    @JSBody(params = {"state", "id", "path", "size"}, script = """
            try { state.worker.postMessage({type: 'setup-step', kind: 'upload', id: id, path: path, size: size}); return true; }
            catch (error) { return false; }
            """)
    private static native boolean upload(JSObject state, int id, String path, int size);

    @JSBody(params = {"state", "id", "data"}, script = """
            try { state.worker.postMessage({type: 'setup-step', kind: 'chunk', id: id, data: data}, [data.buffer]); return true; }
            catch (error) { return false; }
            """)
    private static native boolean chunk(JSObject state, int id, Uint8Array data);

    @JSBody(params = {"state", "id"}, script = """
            try { state.worker.postMessage({type: 'setup-step', kind: 'finish', id: id}); return true; }
            catch (error) { return false; }
            """)
    private static native boolean finish(JSObject state, int id);

    @JSBody(params = "state", script = """
            state.cancelBoot();
            state.clear();
            state.worker.onmessage = null;
            state.worker.onerror = null;
            state.worker.terminate();
            """)
    private static native void stop(JSObject state);
}
