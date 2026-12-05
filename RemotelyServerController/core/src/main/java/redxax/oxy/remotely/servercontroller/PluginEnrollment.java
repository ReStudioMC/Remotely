package redxax.oxy.remotely.servercontroller;

import com.google.gson.JsonObject;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import restudio.rebase.resource.provider.ResourceCompatibilityTokens;
import restudio.rebase.util.CredentialsManager;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpRequest.BodyPublishers;
import restudio.rescreen.util.JsonTreeParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class PluginEnrollment {
    private static final String PATH = "/api/controller-device/plugin-enrollments";
    private static final String STORE = "remotely-minecraft-plugin-enrollment";
    private final String slot;
    private final URI origin;
    private final JvmHttpTransport http;
    private final JsonObject metadata = new JsonObject();

    PluginEnrollment(String slot, URI origin, HttpClient client, String name, String loader, String version) {
        this.slot = slot;
        this.origin = origin;
        http = new JvmHttpTransport(client, 64 * 1024);
        metadata.addProperty("name", name);
        metadata.addProperty("loader", ResourceCompatibilityTokens.isPlugin(loader) ? "bukkit" : loader);
        metadata.addProperty("version", version);
    }

    record Attempt(String id, String code, String token, Instant expiresAt) {
        Attempt {
            if (!UUID.fromString(id).toString().equals(id) || !code.matches("[A-Za-z0-9_-]{4,128}")
                    || !token.matches("[A-Za-z0-9_-]{32,512}")) throw new IllegalArgumentException("Invalid RemotelyLink Enrollment");
        }
        @Override public String toString() { return "RemotelyLink Enrollment"; }
    }

    CompletableFuture<Attempt> create() {
        return post(PATH, null, metadata).thenApply(PluginEnrollment::attempt);
    }

    CompletableFuture<JsonObject> poll(Attempt attempt) {
        return post(PATH + "/" + attempt.id() + "/poll", attempt.token(), new JsonObject());
    }

    Attempt restore() {
        String saved = CredentialsManager.getPasswordFresh(STORE, slot);
        if (saved == null) return null;
        if (saved.length() > 4096) throw new IllegalStateException("Stored RemotelyLink Enrollment Is Invalid");
        return attempt(JsonTreeParser.parseStrict(saved).getAsJsonObject());
    }

    void save(Attempt attempt) {
        JsonObject value = new JsonObject();
        value.addProperty("enrollmentId", attempt.id());
        value.addProperty("code", attempt.code());
        value.addProperty("pollToken", attempt.token());
        value.addProperty("expiresAt", attempt.expiresAt().toString());
        CredentialsManager.setPassword(STORE, slot, value.toString());
    }

    void clear() { CredentialsManager.deletePassword(STORE, slot); }

    static String field(JsonObject value, String name) {
        var element = value.get(name);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Invalid RemotelyLink Enrollment Response");
        }
        return element.getAsString();
    }

    private static Attempt attempt(JsonObject source) {
        return new Attempt(field(source, "enrollmentId"), field(source, "code"), field(source, "pollToken"),
                Instant.parse(field(source, "expiresAt")));
    }

    private CompletableFuture<JsonObject> post(String path, String token, JsonObject request) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .POST(BodyPublishers.ofString(request.toString()));
        if (token != null) builder.header("X-ReStudio-Enrollment-Token", token);
        return JvmAsyncBridge.toFuture(http.sendAsync(builder.build())).thenApply(reply -> {
            int status = reply.statusCode();
            if (token != null && (status == 404 || status == 410)) throw new Expired();
            if (status / 100 != 2) throw new IllegalStateException("ReStudio Rejected RemotelyLink Enrollment");
            return JsonTreeParser.parseStrict(reply.body()).getAsJsonObject();
        });
    }

    static final class Expired extends RuntimeException { }
}
