package redxax.oxy.remotely.flow.ui;

import com.google.gson.JsonObject;
import restudio.rebase.update.ReVersionUtils;
import restudio.rebase.update.UpdateChannel;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.http.HttpRequest;
import restudio.rescreen.platform.http.HttpTransport;
import restudio.rescreen.util.JsonTreeParser;

import java.net.URI;
import java.time.Duration;

public record ReSyncRelease(String id, String version, String fileName, String checksum, String changelog) {
    public static Async<ReSyncRelease> latest(HttpTransport transport, String api, String channel) {
        UpdateChannel selected = UpdateChannel.require(channel);
        URI uri = URI.create(api + "/releases/resync/latest?platform=universal&channel=" + selected.id());
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8)).GET().build();
        return transport.sendAsync(request).thenCompose(response -> {
            int status = response.statusCode();
            if (status != 200 && status != 400 && status != 404) return Async.completed(null);
            JsonObject row = JsonTreeParser.parse(response.body()).getAsJsonObject();
            if (status != 200) {
                if (selected.preview() && field(row, "message").equals("No release found for resync (" + channel + "/universal)")) {
                    return latest(transport, api, UpdateChannel.STABLE.id());
                }
                return Async.completed(null);
            }
            UpdateChannel actual = UpdateChannel.require(field(row, "channel"));
            if (actual != selected && !(selected.preview() && actual == UpdateChannel.STABLE)
                    || !actual.visibility().equals(field(row, "visibility"))
                    || !"resync".equals(field(row, "projectId")) || !"universal".equals(field(row, "platform"))) {
                return Async.completed(null);
            }
            ReSyncRelease release = new ReSyncRelease(field(row, "id"), field(row, "version"), field(row, "fileName"),
                    field(row, "checksum"), field(row, "changelog"));
            return Async.completed(release.version.isBlank() || !release.id.matches("[A-Za-z0-9-]+")
                    || !release.checksum.matches("[A-Fa-f0-9]{64}") ? null : release);
        });
    }

    private static String field(JsonObject row, String name) {
        return row.has(name) && row.get(name).isJsonPrimitive() ? row.get(name).getAsString() : "";
    }

    public static boolean newer(String latest, String installed) {
        return latest != null && !latest.isBlank() && !"N/A".equalsIgnoreCase(latest) && installed != null && !installed.isBlank() && !"N/A".equalsIgnoreCase(installed)
                && ReVersionUtils.isNewer(latest, installed, "resync");
    }
}
