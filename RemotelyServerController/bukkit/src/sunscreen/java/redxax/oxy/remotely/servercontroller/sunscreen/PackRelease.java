package redxax.oxy.remotely.servercontroller.sunscreen;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.bukkit.plugin.java.JavaPlugin;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmHttpClients;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.util.JsonTreeParser;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

final class PackRelease {
    private static final String RELEASES = "/api/releases/remotely";
    private final URI origin;
    final byte[] sha1;
    final UUID id;
    private final String checksum;
    private CompletableFuture<URI> address;
    private long retryAt;

    PackRelease(JavaPlugin plugin, URI origin) {
        this.origin = origin;
        MessageDigest sha256 = digest("SHA-256");
        MessageDigest legacy = digest("SHA-1");
        try (InputStream archive = plugin.getResource("remotely/sunscreen-pack.zip")) {
            if (archive == null) throw new IllegalStateException("The Remotely Resource Pack Is Missing From The Plugin");
            byte[] buffer = new byte[16384];
            for (int count; (count = archive.read(buffer)) != -1;) {
                sha256.update(buffer, 0, count);
                legacy.update(buffer, 0, count);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        sha1 = legacy.digest();
        byte[] identity = sha256.digest();
        checksum = HexFormat.of().formatHex(identity);
        id = UUID.nameUUIDFromBytes(identity);
        String configured = System.getenv("REMOTELY_SUNSCREEN_PACK_URL");
        if (configured == null || configured.isBlank()) {
            try (InputStream resource = plugin.getResource("remotely/sunscreen-pack.url")) {
                configured = resource == null ? "" : new String(resource.readAllBytes(), StandardCharsets.UTF_8).strip();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
        if (!configured.isBlank()) {
            URI uri = URI.create(configured.strip());
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null
                    || uri.getRawUserInfo() != null || uri.getRawFragment() != null) throw new IllegalArgumentException("Invalid Remotely Resource Pack URL");
            address = CompletableFuture.completedFuture(uri);
        }
    }

    synchronized CompletableFuture<URI> address() {
        if (address != null && (!address.isCompletedExceptionally() || System.nanoTime() - retryAt < 0)) return address;
        retryAt = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        address = CompletableFuture.supplyAsync(this::find).thenCompose(lookup -> lookup);
        return address;
    }

    private CompletableFuture<URI> find() {
        Duration timeout = Duration.ofSeconds(10);
        var client = JvmHttpClients.shared(HttpClient.Redirect.NEVER, true, null, timeout);
        var transport = new JvmHttpTransport(client, 1024 * 1024);
        var request = HttpRequest.newBuilder(origin.resolve(RELEASES)).header("Accept", "application/json").timeout(timeout).GET().build();
        return JvmAsyncBridge.toFuture(transport.sendAsync(request)).thenApply(response -> {
            if (response.statusCode() != 200) throw new IllegalStateException("ReStudio Could Not Return The Resource Pack Releases");
            for (JsonElement entry : JsonTreeParser.parseStrict(response.body()).getAsJsonArray()) {
                JsonObject release = entry.getAsJsonObject();
                if (release.has("platform") && "sunscreen-pack".equals(release.get("platform").getAsString())
                        && release.has("checksum") && checksum.equalsIgnoreCase(release.get("checksum").getAsString())) {
                    UUID releaseId = UUID.fromString(release.get("id").getAsString());
                    return origin.resolve("/api/releases/" + releaseId + "/file");
                }
            }
            throw new IllegalStateException("This Remotely Resource Pack Has No Published Release. SHA-256 " + checksum);
        });
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
