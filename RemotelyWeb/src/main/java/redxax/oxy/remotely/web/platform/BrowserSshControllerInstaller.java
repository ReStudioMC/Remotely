package redxax.oxy.remotely.web.platform;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;
import org.teavm.jso.typedarrays.Uint8Array;
import restudio.rebase.controller.ControllerSshProtocol;
import restudio.rebase.controller.ControllerSshProtocol.Identity;
import restudio.rebase.controller.ControllerSshProtocol.Platform;
import restudio.rescreen.platform.Async;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static restudio.rebase.controller.ControllerSshProtocol.object;
import static restudio.rebase.controller.ControllerSshProtocol.string;

final class BrowserSshControllerInstaller {
    private static final int MAX_BINARY = 128 * 1024 * 1024;
    private static final int MAX_MANIFEST = 4 * 1024 * 1024;
    private final BrowserSshSetup ssh;
    private final String attempt;
    private final String environment;
    private String script;
    private Release release;
    private boolean attachExisting;
    private boolean ready;

    BrowserSshControllerInstaller(BrowserSshSetup ssh, UUID attempt, String environment) {
        if (!"PRODUCTION".equals(environment) && !"DEVELOPMENT".equals(environment)) throw new IllegalArgumentException("Controller Setup Environment Is Invalid");
        this.ssh = ssh;
        this.attempt = attempt.toString();
        this.environment = environment;
    }

    Async<Installed> install() {
        return execute(ControllerSshProtocol.UNIX_PROBE, ControllerSshProtocol.PROBE_TIMEOUT_MILLIS)
                .thenApply(output -> checked(() -> ControllerSshProtocol.unixPlatform(output)))
                .thenCompose(this::resolve)
                .thenCompose(selected -> {
                    release = selected;
                    return download("controller/install/unix.sh", 0, ControllerSshProtocol.MAX_SCRIPT, "");
                })
                .thenCompose(source -> {
                    script = new String(source, StandardCharsets.UTF_8).replace("\r\n", "\n");
                    return action("prepare").thenApply(output -> checked(() -> stage(output)));
                })
                .thenCompose(folder -> upload(release.bootstrap, folder + "/installer-" + release.identity.bootstrapSha256())
                        .thenCompose(ignored -> action("discover-setup"))
                        .thenApply(output -> checked(() -> existing(output)))
                        .exceptionallyCompose(failure -> discardAfterInspectionFailure(failure))
                        .thenCompose(existing -> existing ? Async.completed(true) : install(folder).thenApply(ignored -> false)))
                .thenApply(existing -> {
                    attachExisting = existing;
                    ready = true;
                    return new Installed(existing);
                });
    }

    Async<SetupProof> setupProof() {
        if (!ready) return Async.failed(new IOException("The Controller Is Not Ready For Direct Access"));
        return action("setup-proof").thenApply(output -> checked(() -> {
            JsonObject result = object(output);
            String device = string(result, "deviceId");
            String key = string(result, "publicKey");
            if (!UUID.fromString(device).toString().equals(device) || !key.matches("[A-Za-z0-9_-]{59}")) {
                throw new IOException("Controller Setup Identity Is Invalid");
            }
            return new SetupProof(device, key);
        }));
    }

    Async<Direct> configureDirect(String ticket, boolean approveDefaultRoot) {
        if (!ready) return Async.failed(new IOException("The Controller Is Not Ready For Direct Access"));
        if (ticket == null || !ticket.matches("[A-Za-z0-9_-]{32,256}")) return Async.failed(new IOException("Controller Enrollment Ticket Is Invalid"));
        String mode = approveDefaultRoot ? "configure-direct-enroll-root" : "configure-direct-enroll";
        Async<String> action = execute(command(mode), ticket.getBytes(StandardCharsets.UTF_8));
        Async<Direct> configured = action.thenApply(output -> checked(() -> {
            JsonObject result = object(output);
            String device = string(result, "deviceId");
            String deviceRevision = string(result, "deviceRevision");
            String endpoint = string(result, "endpoint");
            String endpointRevision = string(result, "endpointRevision");
            URI address = URI.create(endpoint);
            if (!UUID.fromString(device).toString().equals(device) || !positiveRevision(deviceRevision) || !positiveRevision(endpointRevision)
                    || !"wss".equals(address.getScheme()) || address.getHost() == null || address.getRawUserInfo() != null
                    || !"/controller/direct".equals(address.getRawPath()) || address.getRawQuery() != null || address.getRawFragment() != null) {
                throw new IOException("Direct Controller Registration Is Invalid");
            }
            return new Direct(device, deviceRevision, endpoint, endpointRevision);
        }));
        return attachExisting ? configured.handle((result, failure) -> action("discard-setup").handle((ignored, cleanup) -> {
            if (failure != null) throw new IllegalStateException(failure.getMessage(), failure);
            if (cleanup != null) throw new IllegalStateException(cleanup.getMessage(), cleanup);
            return result;
        })).thenCompose(result -> result) : configured;
    }

    private static boolean positiveRevision(String value) {
        return value.matches("[1-9][0-9]{0,18}") && Long.parseLong(value) > 0;
    }

    private static boolean existing(String output) throws IOException {
        JsonObject discovery = available(object(output));
        return switch (string(discovery, "state")) {
            case "READY" -> {
                if (!"SSH_INDEPENDENT".equals(string(discovery, "lifetime")) || !ControllerSshProtocol.compatible(discovery)) {
                    throw new IOException("The Existing Controller Requires Desktop Setup");
                }
                yield true;
            }
            case "ABSENT", "SETUP_PENDING" -> false;
            default -> throw new IOException("The Existing Controller Needs Host Recovery");
        };
    }

    private Async<Boolean> discardAfterInspectionFailure(Throwable failure) {
        return action("discard-setup").handle((ignored, cleanup) -> {
            throw new IllegalStateException(failure.getMessage(), failure);
        });
    }

    private Async<String> install(String folder) {
        Identity identity = release.identity;
        return ssh.upload(folder + "/manifest.json", release.manifest, true)
                .thenCompose(ignored -> action("plan"))
                .thenApply(output -> checked(() -> {
                    if (!ControllerSshProtocol.planned(available(object(output)), identity.manifestSha256())) {
                        throw new IOException("Controller JAR Staging Was Not Confirmed");
                    }
                    return output;
                }))
                .thenCompose(ignored -> upload(release.payload, folder + "/files/controller.jar"))
                .thenCompose(ignored -> action("install-files"))
                .thenCompose(output -> checked(() -> {
                    ControllerSshProtocol.installed(available(object(output)), identity);
                    return action("launch-setup");
                }))
                .thenApply(output -> checked(() -> {
                    ControllerSshProtocol.launched(available(object(output)), identity);
                    return output;
                }));
    }

    private Async<Release> resolve(Platform platform) {
        if (!"linux".equals(platform.os())) return Async.failed(new IOException("Browser SSH Setup Supports Linux Hosts"));
        return download("restudio/controller/build.properties", 0, 8192, "")
                .thenApply(bytes -> checked(() -> releaseBuild(bytes)))
                .thenCompose(build -> download("restudio/controller/releases.json", 0, 262144, "")
                        .thenApply(data -> checked(() -> findRelease(platform, parse(data), build))))
                .thenCompose(entry -> download(entry.manifest).thenApply(manifest -> checked(() -> {
                    JsonObject value = parse(manifest);
                    ControllerSshProtocol.verifyManifestIdentity(value, entry.release, entry.build, platform.os(), platform.arch());
                    JsonObject bootstrap = value.getAsJsonObject("bootstrap");
                    JsonObject payload = value.getAsJsonObject("payload");
                    if (!"jar".equals(string(payload, "format")) || payload.getAsJsonArray("files").size() != 1
                            || !"controller.jar".equals(string(payload.getAsJsonArray("files").get(0).getAsJsonObject(), "path"))) {
                        throw new IOException("The Controller Package Is Unavailable For Browser Setup");
                    }
                    Asset executable = asset(bootstrap, "url", "sha256", "bytes", MAX_BINARY);
                    Asset jar = asset(payload, "url", "sha256", "bytes", MAX_BINARY);
                    if (!entry.artifactSha256.equals(jar.hash)) throw new IOException("Controller Service Does Not Match This Application");
                    return new Release(new Identity(platform.os(), platform.arch(), entry.release, entry.build, entry.manifest.hash,
                            executable.hash, executable.bytes), manifest, executable, jar);
                })));
    }

    private static Entry findRelease(Platform platform, JsonObject catalog, Build build) throws IOException {
        if (catalog.get("schemaVersion").getAsInt() != 1) throw new IOException("The Controller Release Catalog Is Unsupported");
        Entry match = null;
        for (JsonElement candidate : catalog.getAsJsonArray("artifacts")) {
            JsonObject entry = candidate.getAsJsonObject();
            JsonObject target = entry.getAsJsonObject("target");
            if (!platform.os().equals(string(target, "os")) || !platform.arch().equals(string(target, "arch"))) continue;
            if (match != null) throw new IOException("The Controller Release Catalog Is Ambiguous");
            String buildId = string(entry, "buildId");
            if (!buildId.equals(build.id)) throw new IOException("Controller Release Does Not Match This Application");
            match = new Entry(string(entry, "releaseId"), buildId, build.artifactSha256, asset(entry, "manifestUrl", "manifestSha256", "manifestBytes", MAX_MANIFEST));
        }
        if (match == null) throw new IOException("The Controller Package Is Unavailable For This Architecture");
        return match;
    }

    private static Build releaseBuild(byte[] bytes) throws IOException {
        String id = "";
        String artifact = "";
        for (String line : new String(bytes, StandardCharsets.UTF_8).split("\\r?\\n")) {
            if (line.startsWith("buildId=")) id = line.substring("buildId=".length());
            if (line.startsWith("artifactSha256=")) artifact = line.substring("artifactSha256=".length());
        }
        if (!id.matches("[A-Za-z0-9._-]{1,128}") || !artifact.matches("[0-9a-f]{64}")) {
            throw new IOException("Controller Release Identity Is Unavailable");
        }
        return new Build(id, artifact);
    }

    private static Asset asset(JsonObject object, String urlKey, String hashKey, String bytesKey, int limit) throws IOException {
        String location = string(object, urlKey);
        String hash = string(object, hashKey);
        long count = object.getAsJsonPrimitive(bytesKey).getAsBigDecimal().longValueExact();
        if (!location.matches("resource:/restudio/controller/packages/[A-Za-z0-9._/-]+") || location.contains("/../")
                || location.contains("/./") || location.contains("//") || location.endsWith("/..") || location.endsWith("/.")
                || !hash.matches("[0-9a-f]{64}") || count < 1 || count > limit) {
            throw new IOException("The Controller Release Artifact Is Invalid");
        }
        return new Asset(location.substring("resource:/".length()), hash, (int) count);
    }

    private static JsonObject parse(byte[] bytes) {
        return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private String stage(String output) throws IOException {
        Identity identity = release.identity;
        if (output.startsWith("{")) available(object(output));
        String folder = ControllerSshProtocol.stagingPath(new Platform(identity.os(), identity.arch()), output);
        if (!folder.endsWith("/.restudio/controller-staging/" + attempt) || folder.contains("/../") || folder.contains("/./") || folder.contains("//")) {
            throw new IOException("The Controller Staging Folder Changed");
        }
        return folder;
    }

    private Async<String> action(String mode) {
        return execute(command(mode), ControllerSshProtocol.COMMAND_TIMEOUT_MILLIS);
    }

    private String command(String mode) {
        return ControllerSshProtocol.command(script, mode, attempt, release.identity, "", "", 0, "", 0, environment);
    }

    private Async<String> execute(String command, byte[] ticket) {
        return ssh.execute(command, ControllerSshProtocol.COMMAND_TIMEOUT_MILLIS, ticket).thenCompose(BrowserSshControllerInstaller::output);
    }

    private Async<String> execute(String command, int timeout) {
        return ssh.execute(command, timeout).thenCompose(BrowserSshControllerInstaller::output);
    }

    private static Async<String> output(BrowserSshSetup.Output result) {
        if (result.exit() == 0) return Async.completed(result.stdout().strip());
        String detail = result.stderr().strip();
        if (detail.isBlank()) detail = "The SSH Host Refused Controller Setup";
        String firstLine = detail.split("[\\r\\n]", 2)[0];
        return Async.failed(new IOException(firstLine.substring(0, Math.min(512, firstLine.length()))));
    }

    private Async<Void> upload(Asset asset, String target) {
        return download(asset).thenCompose(content -> ssh.upload(target, content, true));
    }

    private static Async<byte[]> download(Asset asset) {
        byte[] digest = new byte[32];
        for (int index = 0; index < digest.length; index++) {
            digest[index] = (byte) Integer.parseInt(asset.hash.substring(index * 2, index * 2 + 2), 16);
        }
        return download(asset.location, asset.bytes, asset.bytes, "sha256-" + Base64.getEncoder().encodeToString(digest));
    }

    private static Async<byte[]> download(String location, int exact, int limit, String integrity) {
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

    private static JsonObject available(JsonObject result) throws IOException {
        if ("UNAVAILABLE".equals(string(result, "state"))) throw new IOException(string(result, "detail"));
        return result;
    }

    private static <T> T checked(Checked<T> body) {
        try {
            return body.get();
        } catch (IOException failure) {
            throw new IllegalStateException(failure.getMessage(), failure);
        }
    }

    @JSBody(params = {"location", "exact", "limit", "integrity", "done"}, script = """
            var controller = new AbortController();
            Promise.resolve().then(function() {
                var url = new URL(location, new URL('.', document.baseURI));
                if (url.origin !== window.location.origin) throw new Error();
                return fetch(url, {
                    signal: controller.signal, redirect: 'error', mode: 'same-origin', credentials: 'omit',
                    cache: integrity ? 'default' : 'no-store', integrity: integrity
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

    @FunctionalInterface
    private interface Checked<T> {
        T get() throws IOException;
    }

    private record Asset(String location, String hash, int bytes) {
    }

    private record Build(String id, String artifactSha256) {
    }

    private record Entry(String release, String build, String artifactSha256, Asset manifest) {
    }

    private record Release(Identity identity, byte[] manifest, Asset bootstrap, Asset payload) {
    }

    record Installed(boolean existing) {
    }

    record Direct(String deviceId, String deviceRevision, String endpoint, String endpointRevision) {
    }

    record SetupProof(String deviceId, String publicKey) {
    }
}
