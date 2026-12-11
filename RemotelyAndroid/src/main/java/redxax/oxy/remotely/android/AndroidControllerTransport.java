package redxax.oxy.remotely.android;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.ssh.SshHostSetup.Endpoint;
import restudio.rebase.backend.ServerExecutionActions;
import restudio.rebase.controller.ControllerCall;
import restudio.rebase.controller.ControllerCatalogue;
import restudio.rebase.controller.ControllerCodecs;
import restudio.rebase.controller.ControllerInvocationResult;
import restudio.rebase.controller.ControllerInvoke;
import restudio.rebase.controller.ControllerNativeRecovery;
import restudio.rebase.controller.ControllerRejected;
import restudio.rebase.controller.ControllerTransport;
import restudio.rebase.controller.ControllerWireCodecs;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpTransport;

import java.net.URI;
import java.time.Duration;
import java.util.function.BooleanSupplier;

final class AndroidControllerTransport implements ControllerTransport {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final ControllerCodecs CODECS = codecs();

    private final HttpTransport http;
    private final int localPort;
    private final Endpoint endpoint;
    private final BooleanSupplier active;

    AndroidControllerTransport(HttpTransport http, int localPort, Endpoint endpoint, BooleanSupplier active) {
        this.http = http;
        this.localPort = localPort;
        this.endpoint = endpoint;
        this.active = active;
    }

    private static ControllerCodecs codecs() {
        ControllerCodecs.Builder builder = new ControllerCodecs.Builder();
        ControllerWireCodecs.register(builder);
        return builder.build();
    }

    @Override public <T> Async<T> get(String path, Class<T> response) { return request(path, null, response); }
    @Override public <Q, T> Async<T> post(String path, Q body, Class<T> response) { return request(path, body, response); }
    @Override public <Q, T> Async<T> read(String path, Q body, Class<T> response) { return request(path, body, response); }
    @Override public boolean supportsNativeRecovery() { return true; }

    private <T> Async<T> request(String path, Object body, Class<T> type) {
        if (!active.getAsBoolean()) return Async.failed(new Async.Cancellation());
        if (!validPath(path)) return Async.failed(new IllegalArgumentException("Invalid Controller Route"));
        boolean launch = body instanceof ControllerCall<?> envelope && envelope.input() instanceof ControllerInvoke operation && ServerExecutionActions.launch(operation);
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + localPort + path))
                .header("Authorization", "Bearer " + endpoint.token()).timeout(Duration.ofSeconds(launch ? ServerExecutionActions.LAUNCH_SECONDS : 30));
        if (body != null) {
            String encoded = body instanceof ControllerCall<?> call && call.input() instanceof ControllerInvoke invocation
                    ? ControllerWireCodecs.call(CODECS.require(ControllerInvoke.class))
                    .encode(new ControllerCall<>(call.request(), call.binding(), call.revision(), invocation)).toString()
                    : JSON.toJson(body);
            request.header("Content-Type", "application/json; charset=utf-8").POST(HttpRequest.BodyPublishers.ofString(encoded));
        }
        return http.sendAsync(request.build()).thenCompose(response -> {
            if (!active.getAsBoolean()) throw new Async.Cancellation();
            if (!endpoint.serviceId().equals(response.headers().firstValue("X-ReStudio-Controller-Id").orElse(""))
                    || !endpoint.epoch().equals(response.headers().firstValue("X-ReStudio-Controller-Epoch").orElse(""))) {
                throw new SecurityException("The SSH Controller Identity Changed");
            }
            int status = response.statusCode();
            if (status == 404 && ControllerNativeRecovery.PATH.equals(path)) return Async.failed(new ControllerNativeRecovery.Unsupported());
            if (status < 200 || status >= 300) return Async.failed(rejection(status, response.body()));
            return Async.completed(type == ControllerCatalogue.class || type == ControllerInvocationResult.class
                    ? CODECS.require(type).decode(JsonParser.parseString(response.body()))
                    : JSON.fromJson(response.body(), type));
        });
    }

    private static Exception rejection(int status, String body) {
        String fallback = "Controller Request Was Rejected (" + status + ")";
        JsonObject response = new JsonObject();
        if (body.length() <= 4096 && (status == 409 || status == 422)) {
            try { response = JsonParser.parseString(body).getAsJsonObject(); }
            catch (RuntimeException invalid) { }
        }
        String detail = text(response, "error", fallback);
        if (status == 409) return new ControllerTransport.Refused(detail, null);
        return status == 422 ? new ControllerRejected(detail, "CATALOGUE_CHANGED".equals(text(response, "code", ""))) : new IllegalStateException(detail);
    }

    private static boolean validPath(String path) {
        if (path == null || !path.startsWith("/controller")) return false;
        int length = path.length();
        if (length == 11) return true;
        int index = 11;
        while (index < length) {
            if (path.charAt(index) != '/') return false;
            index++;
            int start = index;
            while (index < length && path.charAt(index) != '/') {
                char ch = path.charAt(index);
                if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
                        || ch == '.' || ch == '_' || ch == '-')) return false;
                index++;
            }
            if (index == start) return false;
        }
        return true;
    }

    private static String text(JsonObject response, String name, String fallback) {
        var value = response.get(name);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return fallback;
        String text = value.getAsString().strip();
        return text.isEmpty() || text.length() > 512 || text.chars().anyMatch(Character::isISOControl) ? fallback : text;
    }
}
