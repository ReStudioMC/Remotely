package redxax.oxy.remotely.host.agents;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.Distribution;
import redxax.oxy.remotely.agent.catalog.AgentDirectory.DistributionKind;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class DesktopAgentPackages {
    private DesktopAgentPackages() { }

    static boolean unresolved(Distribution distribution) {
        return distribution.kind() == DistributionKind.NPX
                ? distribution.executable().matches("(?:@[a-z0-9_.-]+/)?[a-z0-9_.-]+")
                : distribution.kind() == DistributionKind.UVX && distribution.executable().matches("[A-Za-z0-9][A-Za-z0-9_.-]*");
    }

    static Distribution resolve(Distribution distribution, BooleanSupplier current) throws Exception {
        if (!unresolved(distribution)) return distribution;
        String name = distribution.executable();
        String source = distribution.kind() == DistributionKind.NPX
                ? "https://registry.npmjs.org/" + name.replace("/", "%2F") + "/latest"
                : "https://pypi.org/pypi/" + name + "/json";
        URI uri = URI.create(source);
        if (!current.getAsBoolean()) throw new IOException("Agent Setup Changed");
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20)).header("Accept", "application/json").GET().build();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()) {
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body(); var watchdog = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory())) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                watchdog.scheduleAtFixedRate(() -> {
                    if (!current.getAsBoolean() || System.nanoTime() >= deadline) {
                        try { body.close(); } catch (IOException ignored) { }
                    }
                }, 0, 100, TimeUnit.MILLISECONDS);
                if (response.statusCode() != 200 || !response.uri().equals(uri)) throw new IOException("Package Version Could Not Be Resolved");
                String type = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
                if (!type.startsWith("application/json")) throw new IOException("Package Registry Did Not Return JSON");
                byte[] bytes = body.readNBytes(1024 * 1024 + 1);
                if (bytes.length == 0 || bytes.length > 1024 * 1024) throw new IOException("Package Metadata Exceeds Its Limit");
                if (!current.getAsBoolean() || System.nanoTime() >= deadline) throw new IOException("Agent Setup Changed Or Timed Out");
                JsonObject metadata = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
                if (distribution.kind() == DistributionKind.UVX) metadata = metadata.getAsJsonObject("info");
                String actualName = metadata.get("name").getAsString();
                String version = metadata.get("version").getAsString();
                boolean same = distribution.kind() == DistributionKind.NPX ? name.equals(actualName) : normalize(name).equals(normalize(actualName));
                String pattern = distribution.kind() == DistributionKind.NPX ? "[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?"
                        : "[0-9]+(?:\\.[0-9]+)*(?:(?:a|b|rc)[0-9]+)?(?:\\.post[0-9]+)?(?:\\.dev[0-9]+)?";
                if (!same || version.length() > 128 || !version.matches(pattern)) throw new IOException("Package Registry Returned An Unsupported Identity");
                return new Distribution(distribution.id(), distribution.kind(), distribution.platform(), name + (distribution.kind() == DistributionKind.NPX ? "@" : "==") + version,
                        distribution.arguments(), distribution.archiveUrl(), distribution.sha256(), distribution.environment());
            }
        }
    }

    private static String normalize(String value) { return value.toLowerCase(Locale.ROOT).replaceAll("[-_.]+", "-"); }
}
