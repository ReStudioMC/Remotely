package redxax.oxy.remotely.servercontroller;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import restudio.rebase.controller.ControllerPatch;
import restudio.rebase.restudio.ReStudioEnvironment;
import restudio.rebase.util.VerifiedDelta;
import restudio.rebase.util.VerifiedDelta.Identity;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

final class LinkReleases {
    static final long JAR_LIMIT = ControllerPatch.JAR_LIMIT;
    static final long PATCH_LIMIT = ControllerPatch.PATCH_LIMIT;
    static final int RECEIPT_LIMIT = 16384;
    static final VerifiedDelta DELTA = ControllerPatch.DECODER;
    private static final int LIST_LIMIT = 2 * 1024 * 1024;
    private static final int CATALOG_LIMIT = 256 * 1024;
    private static final Pattern SHA256 = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern SEMVER = Pattern.compile("[0-9]{1,9}\\.[0-9]{1,9}\\.[0-9]{1,9}");
    private static final Pattern R2_HOST = Pattern.compile("[a-f0-9]{32}\\.r2\\.cloudflarestorage\\.com", Pattern.CASE_INSENSITIVE);
    private final Source source;
    private final PublicKey key;

    LinkReleases(Source source) throws IOException {
        this.source = source;
        try {
            key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(resourceBytes(source.key, 256)));
        } catch (GeneralSecurityException invalid) {
            throw new IOException("RemotelyLink Release Verification Key Is Invalid", invalid);
        }
    }

    enum Source {
        PRODUCTION("production", ReStudioEnvironment.PRODUCTION.middlewareUrl(), "/remotely/link-public.der"),
        STAGING("staging", ReStudioEnvironment.DEVELOPMENT.middlewareUrl(), "/remotely/link-staging-public.der");

        private final String cache;
        private final URI origin;
        private final String key;

        Source(String cache, String origin, String key) {
            this.cache = cache;
            this.origin = URI.create(origin);
            this.key = key;
        }

        String cache() { return cache; }
        URI origin() { return origin; }

        static Source select(URI candidate) {
            if (!secure(candidate) || candidate.getRawQuery() != null
                    || !(candidate.getRawPath().isEmpty() || candidate.getRawPath().equals("/"))) return null;
            for (Source source : values()) {
                if (source.origin.getHost().equalsIgnoreCase(candidate.getHost())) return source;
            }
            return null;
        }

        boolean accepts(String channel) {
            return "dev".equals(channel) || this == PRODUCTION && "beta".equals(channel);
        }

        boolean trusted(URI candidate) {
            return secure(candidate) && (origin.getHost().equalsIgnoreCase(candidate.getHost())
                    || this == PRODUCTION && R2_HOST.matcher(candidate.getHost()).matches());
        }

        URI artifact(Identity identity, String name) {
            return origin.resolve("/remotely-web/controller-packages/" + identity.sha256() + "/" + name);
        }

        private static boolean secure(URI candidate) {
            return candidate != null && "https".equalsIgnoreCase(candidate.getScheme()) && candidate.getHost() != null
                    && candidate.getRawUserInfo() == null && candidate.getRawFragment() == null
                    && (candidate.getPort() == -1 || candidate.getPort() == 443);
        }
    }

    record Release(Version version, Identity artifact, Patch patch, byte[] receipt) { }
    record Patch(Identity base, Identity artifact) { }

    record Version(String name, int major, int minor, int patch) implements Comparable<Version> {
        static Version parse(String value) {
            if (!SEMVER.matcher(value).matches()) return null;
            String[] parts = value.split("\\.");
            return new Version(value, Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        }

        @Override public int compareTo(Version other) {
            int order = Integer.compare(major, other.major);
            if (order == 0) order = Integer.compare(minor, other.minor);
            if (order == 0) order = Integer.compare(patch, other.patch);
            return order;
        }
    }

    Release latest(LinkDownloads downloads, Release accepted, boolean acceptedCached) throws IOException {
        JsonElement list = json(downloads.read("/api/releases/controller", LIST_LIMIT));
        if (!list.isJsonArray()) throw new IOException("RemotelyLink Release Listing Is Invalid");
        Version latest = null;
        JsonObject selected = null;
        boolean ambiguous = false;
        for (JsonElement entry : list.getAsJsonArray()) {
            if (!entry.isJsonObject()) continue;
            JsonObject row = entry.getAsJsonObject();
            if (!"controller".equals(string(row, "projectId")) || !source.accepts(string(row, "channel"))
                    || !"universal".equals(string(row, "platform")) || !"PUBLIC".equals(string(row, "visibility"))) continue;
            Version version = Version.parse(string(row, "version"));
            if (version == null) continue;
            int order = latest == null ? 1 : version.compareTo(latest);
            if (order > 0) {
                selected = row;
                latest = version;
                ambiguous = false;
            } else if (order == 0) {
                ambiguous = true;
            }
        }
        if (latest == null) return null;
        if (ambiguous) throw new IOException("RemotelyLink Release Listing Is Ambiguous");
        int order = accepted == null ? 1 : latest.compareTo(accepted.version());
        if (order < 0 || order == 0 && acceptedCached) return null;

        String releaseId = string(selected, "id");
        try {
            if (!UUID.fromString(releaseId).toString().equals(releaseId)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException invalid) {
            throw new IOException("RemotelyLink Release ID Is Invalid", invalid);
        }
        String sha256 = hash(string(selected, "checksum"));
        long length = size(selected, "fileSize", CATALOG_LIMIT);
        byte[] bytes = downloads.read("/api/releases/" + releaseId + "/file", length);
        if (bytes.length != length || !HexFormat.of().formatHex(digest().digest(bytes)).equals(sha256)) {
            throw new IOException("RemotelyLink Release Catalog Identity Changed");
        }
        JsonObject catalog = object(json(bytes));
        if (size(catalog, "schemaVersion", 1) != 1 || !latest.name().equals(string(catalog, "version")) || !string(selected, "channel").equals(string(catalog, "channel"))) {
            throw new IOException("RemotelyLink Release Catalog Version Changed");
        }
        if (!catalog.has("linkRuntime")) return null;
        Release release = verify(object(catalog.get("linkRuntime")));
        if (!release.version().name().equals(latest.name()) || order == 0 && !release.artifact().equals(accepted.artifact())) {
            throw new IOException("RemotelyLink Signed Runtime Version Changed");
        }
        return release;
    }

    Release receipt(byte[] bytes) throws IOException {
        return verify(object(json(bytes)));
    }

    private Release verify(JsonObject envelope) throws IOException {
        String encodedPayload = string(envelope, "payload");
        String encodedSignature = string(envelope, "signature");
        if (encodedPayload.isEmpty() || encodedPayload.length() > 8192 || encodedSignature.length() != 88) {
            throw new IOException("RemotelyLink Runtime Signature Envelope Is Invalid");
        }
        byte[] payload;
        try {
            payload = Base64.getDecoder().decode(encodedPayload);
            byte[] signature = Base64.getDecoder().decode(encodedSignature);
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(payload);
            if (signature.length != 64 || !verifier.verify(signature)) throw new IOException("RemotelyLink Runtime Signature Is Invalid");
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new IOException("RemotelyLink Runtime Signature Is Invalid", invalid);
        }
        JsonObject row = object(json(payload));
        Version version = Version.parse(string(row, "version"));
        if (size(row, "schemaVersion", 1) != 1 || size(row, "api", 1) != 1 || version == null
                || !source.origin().toString().equals(string(row, "origin"))) throw new IOException("RemotelyLink Signed Runtime Is Incompatible");
        Identity artifact = identity(row, "sha256", "bytes", JAR_LIMIT);
        JsonObject receipt = new JsonObject();
        receipt.addProperty("payload", encodedPayload);
        receipt.addProperty("signature", encodedSignature);
        return new Release(version, artifact, patch(row.get("delta"), artifact), receipt.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static Patch patch(JsonElement element, Identity artifact) {
        if (element == null || !element.isJsonObject()) return null;
        JsonObject row = element.getAsJsonObject();
        if (!ControllerPatch.FORMAT.equals(string(row, "format"))) return null;
        try {
            Identity base = identity(row, "baseSha256", "baseBytes", JAR_LIMIT);
            Identity patch = identity(row, "sha256", "bytes", PATCH_LIMIT);
            if (!base.equals(artifact) && DELTA.accepts(base, patch, artifact.bytes())) return new Patch(base, patch);
        } catch (IOException invalid) {
            return null;
        }
        return null;
    }

    private static Identity identity(JsonObject object, String sha256, String bytes, long limit) throws IOException {
        return new Identity(hash(string(object, sha256)), size(object, bytes, limit));
    }

    static String hash(String value) throws IOException {
        if (!SHA256.matcher(value).matches()) throw new IOException("RemotelyLink Runtime Digest Is Invalid");
        return value;
    }

    private static long size(JsonObject object, String name, long limit) throws IOException {
        var element = object.get(name);
        if (element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()) {
            try {
                long value = Long.parseLong(element.getAsString());
                if (value > 0 && value <= limit) return value;
            } catch (NumberFormatException invalid) {
                throw new IOException("RemotelyLink Release Size Or Version Is Invalid", invalid);
            }
        }
        throw new IOException("RemotelyLink Release Size Or Version Is Invalid");
    }

    private static String string(JsonObject object, String name) {
        var element = object.get(name);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString() ? element.getAsString() : "";
    }

    private static JsonObject object(JsonElement value) throws IOException {
        if (value == null || !value.isJsonObject()) throw new IOException("RemotelyLink Release Metadata Is Invalid");
        return value.getAsJsonObject();
    }

    private static JsonElement json(byte[] bytes) throws IOException {
        try {
            return JsonParser.parseString(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        } catch (RuntimeException invalid) {
            throw new IOException("RemotelyLink Release Metadata Is Invalid", invalid);
        }
    }

    static byte[] resourceBytes(String name, int limit) throws IOException {
        try (InputStream input = resource(name)) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("RemotelyLink Resource Exceeded Its Size Limit");
            return bytes;
        }
    }

    static InputStream resource(String name) throws IOException {
        InputStream input = LinkReleases.class.getResourceAsStream(name);
        if (input == null) throw new IOException("RemotelyLink Resource Is Missing " + name);
        return input;
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException unsupported) {
            throw new IllegalStateException("SHA-256 Is Unavailable", unsupported);
        }
    }
}
