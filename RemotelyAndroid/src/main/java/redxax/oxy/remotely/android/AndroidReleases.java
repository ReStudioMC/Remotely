package redxax.oxy.remotely.android;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;
import restudio.rebase.update.ReVersionUtils;
import restudio.rebase.update.UpdateChannel;
import restudio.rebase.update.ReleaseInfo;
import restudio.rebase.util.VerifiedDelta;
import restudio.rebase.util.VerifiedDelta.Identity;

import javax.net.ssl.HttpsURLConnection;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

final class AndroidReleases {
    static final boolean SIGNED = !BuildConfig.STAGING_PUBLISHER.isEmpty();
    static final UpdateChannel CHANNEL = UpdateChannel.require(BuildConfig.RELEASE_CHANNEL);
    private static final boolean STAGING = CHANNEL == UpdateChannel.DEV;
    private static final String HOST = STAGING ? "dev.restudiomc.net" : "restudiomc.net";
    private static final String API = "https://" + HOST + "/api/releases/";
    private static final String PROJECT = STAGING ? "remotely-dev" : "remotely";
    private static final String PLATFORM = SIGNED ? "runtime-android" : "android";
    private static final long LIMIT = 512L << 20;
    private static final VerifiedDelta DELTA = new VerifiedDelta("RSDELTA1", LIMIT, 64L << 20);
    private static final Gson JSON = new Gson();
    private final Path installed;
    private final String certificate;
    private Identity base;
    private volatile Signed verified;

    private record Signed(String version, Identity target, String manifest, String signature) {}

    record Release(UUID id, String version, Identity target, String changes, long code) {}
    record Patch(Identity base, Identity patch, String url) {}
    private record Asset(String format, String baseSha256, long baseBytes, String sha256, long bytes, String url) {}

    AndroidReleases(Path installed, String certificate) {
        this.certificate = certificate;
        this.installed = installed;
    }

    Release latest() throws IOException {
        return select(metadata(API + CHANNEL.listing(PROJECT), 8 << 20, ReleaseInfo[].class));
    }

    Release select(ReleaseInfo[] catalog) throws IOException {
        Release latest = null;
        boolean ambiguous = false;
        for (ReleaseInfo row : catalog) {
            if (row == null || !row.isActive() || !PROJECT.equals(row.getProjectId())
                    || !CHANNEL.id().equals(row.getChannel()) || !PLATFORM.equals(row.getPlatform())) continue;
            Identity target = new Identity(row.getChecksum(), row.getFileSize());
            if (row.getId() == null || row.getVersion() == null || !row.getVersion().matches("[0-9][0-9A-Za-z.+-]{0,95}")
                    || row.getFileName() == null || !row.getFileName().toLowerCase(Locale.ROOT).endsWith(".apk")
                    || !target.valid() || target.bytes() > LIMIT) throw new IOException("Invalid APK Listing");
            long code = SIGNED ? signedCode(row, target, latest) : 0;
            if (SIGNED && code == 0) continue;
            int order = latest == null ? 1 : SIGNED ? Long.compare(code, latest.code()) : ReVersionUtils.compare(row.getVersion(), latest.version(), "remotely");
            if (order > 0) {
                latest = new Release(row.getId(), row.getVersion(), target, row.getChangelog(), code);
                ambiguous = false;
            } else if (order == 0 && !latest.id().equals(row.getId())) ambiguous = true;
        }
        if (ambiguous) throw new IOException("Conflicting APK Listings");
        return latest;
    }

    private long signedCode(ReleaseInfo row, Identity target, Release latest) throws IOException {
        String version = row.getVersion();
        if (!version.matches("[0-9]+\\.[0-9]+\\.[0-9]+-" + CHANNEL.id() + "\\.[1-9][0-9]{0,9}") || !"application.apk".equals(row.getFileName())
                || row.runtimeManifest() == null || row.runtimeManifest().length() > 16384
                || row.runtimeSignature() == null || row.runtimeSignature().length() != 88) throw new IOException("Invalid Signed APK");
        long code = Long.parseLong(version.substring(version.lastIndexOf('.') + 1));
        if (latest != null && code < latest.code()) return 0;
        var signed = new Signed(version, target, row.runtimeManifest(), row.runtimeSignature());
        if (signed.equals(verified)) return code;
        byte[] manifest = Base64.getDecoder().decode(row.runtimeManifest());
        String text = new String(manifest, StandardCharsets.UTF_8);
        if (!text.contains("\nhostContract=" + certificate + "\n")) return 0;
        String expected = "schema=1\nproduct=remotely\nchannel=" + CHANNEL.id() + "\ntarget=android\nhostContract=" + certificate
                + "\nversion=" + version + "\nsequence=" + code + "\npackage=redxax.oxy.remotely.android\nsize=" + row.getFileSize()
                + "\nsha256=" + row.getChecksum() + "\n";
        if (code <= 44 || code > 2100000000 || !text.startsWith(expected) || !text.substring(expected.length()).matches("build=[0-9a-f]{64}\\n")) {
            throw new IOException("Signed APK Identity Mismatch");
        }
        var verifier = new Ed25519Signer();
        verifier.init(false, new Ed25519PublicKeyParameters(Base64.getDecoder().decode(BuildConfig.STAGING_PUBLISHER), 0));
        verifier.update(manifest, 0, manifest.length);
        if (!verifier.verifySignature(Base64.getDecoder().decode(row.runtimeSignature()))) throw new IOException("Invalid Signed APK Signature");
        verified = signed;
        return code;
    }

    boolean matchesInstalled(Release release) throws IOException {
        return release.target().bytes() == Files.size(installed) && release.target().sha256().equalsIgnoreCase(base().sha256());
    }

    private Identity base() throws IOException {
        long size = Files.size(installed);
        if (base == null || base.bytes() != size) base = new Identity(VerifiedDelta.fingerprint(installed, size), size);
        return base;
    }

    Patch patch(Release release) throws InterruptedIOException {
        try {
            JsonElement[] items = metadata(API + release.id() + "/deltas", 256 << 10, JsonElement[].class);
            if (items.length == 0 || items.length > 128) return null;
            long size = Files.size(installed);
            Patch best = null;
            for (JsonElement item : items) {
                Asset asset;
                try {
                    asset = JSON.fromJson(item, Asset.class);
                } catch (RuntimeException invalid) {
                    continue;
                }
                if (asset == null || !"ranges-gzip-v1".equals(asset.format()) || asset.baseBytes() != size) continue;
                Identity from = new Identity(asset.baseSha256(), size);
                Identity delta = new Identity(asset.sha256(), asset.bytes());
                if (!DELTA.accepts(from, delta, release.target().bytes()) || best != null && best.patch().bytes() <= delta.bytes()) continue;
                if (base().sha256().equalsIgnoreCase(from.sha256())) best = new Patch(base, delta, asset.url());
            }
            return best;
        } catch (IOException | RuntimeException ignored) {
            running();
            return null;
        }
    }

    void reconstruct(Release release, Patch patch, Path apk) throws IOException {
        Path file = Files.createTempFile(apk.getParent(), "update-", ".delta");
        try {
            download(patch.url(), patch.patch().bytes(), file);
            DELTA.apply(installed, file, apk, patch.base(), patch.patch(), release.target());
        } finally {
            Files.deleteIfExists(file);
        }
    }

    void full(Release release, Path apk) throws IOException {
        String url = metadata(API + release.id() + "/download", 64 << 10, JsonObject.class).get("url").getAsString();
        download(url, release.target().bytes(), apk);
        if (!release.target().sha256().equalsIgnoreCase(VerifiedDelta.fingerprint(apk, release.target().bytes()))) {
            throw new IOException("APK Checksum Mismatch");
        }
    }

    private static <T> T metadata(String url, int limit, Class<T> type) throws IOException {
        HttpsURLConnection connection = open(url);
        try (InputStream input = connection.getInputStream()) {
            byte[] data = input.readNBytes(limit + 1);
            if (data.length > limit) throw new IOException("Release Metadata Too Large");
            return JSON.fromJson(new String(data, StandardCharsets.UTF_8), type);
        } finally {
            connection.disconnect();
        }
    }

    private static void download(String url, long bytes, Path file) throws IOException {
        HttpsURLConnection connection = open(url);
        try (InputStream input = connection.getInputStream(); OutputStream output = Files.newOutputStream(file)) {
            byte[] buffer = new byte[65536];
            while (bytes > 0) {
                running();
                int count = input.read(buffer, 0, (int) Math.min(bytes, buffer.length));
                if (count < 1) throw new IOException("Incomplete APK Download");
                output.write(buffer, 0, count);
                bytes -= count;
            }
            if (input.read() != -1) throw new IOException("APK Size Mismatch");
        } finally {
            connection.disconnect();
        }
    }

    private static HttpsURLConnection open(String url) throws IOException {
        running();
        URI uri = URI.create(url);
        String host = uri.getHost();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getRawUserInfo() != null || uri.getFragment() != null
                || uri.getPort() != -1 && uri.getPort() != 443 || host == null
                || !(host.equalsIgnoreCase(HOST) || !STAGING && host.matches("(?i)[a-f0-9]{32}\\.r2\\.cloudflarestorage\\.com"))) {
            throw new IOException("Invalid Download Address");
        }
        HttpsURLConnection connection = (HttpsURLConnection) uri.toURL().openConnection();
        connection.setUseCaches(false);
        connection.setRequestProperty("Cache-Control", "no-cache");
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(20000);
        try {
            if (connection.getResponseCode() != 200) throw new IOException("Release Unavailable");
            return connection;
        } catch (IOException error) {
            connection.disconnect();
            throw error;
        }
    }

    static void running() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
    }
}
