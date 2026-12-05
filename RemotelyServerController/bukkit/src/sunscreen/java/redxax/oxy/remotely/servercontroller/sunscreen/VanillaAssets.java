package redxax.oxy.remotely.servercontroller.sunscreen;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipFile;

final class VanillaAssets implements AutoCloseable {
    static final String VERSION = "26.3";
    private static final String SHA1 = "e877b6a07acd633fb3bb475002175cec036e7b87";
    private static final int SIZE = 41483720;
    private static final URI CLIENT = URI.create("https://piston-data.mojang.com/v1/objects/" + SHA1 + "/client.jar");
    private final Path cache;
    private final Logger log;
    private volatile NavigableMap<String, byte[]> entries;
    private Thread loader;
    private boolean closed;
    private long failedAt;

    VanillaAssets(JavaPlugin plugin, Path state) {
        cache = state.resolve("assets").resolve(SHA1 + ".jar");
        log = plugin.getLogger();
    }

    long revision() { return entries == null ? 0 : 1; }

    byte[] read(String path) {
        NavigableMap<String, byte[]> current = snapshot();
        byte[] bytes = current == null ? null : current.get(relative(path));
        return bytes == null ? null : bytes.clone();
    }

    List<String> list(String prefix, String suffix) {
        NavigableMap<String, byte[]> current = snapshot();
        if (current == null) return List.of();
        String key = relative(prefix);
        List<String> found = new ArrayList<>();
        for (String name : current.tailMap(key, true).keySet()) {
            if (!name.startsWith(key)) break;
            if (suffix == null || name.endsWith(suffix)) found.add(name);
        }
        return List.copyOf(found);
    }

    private static String relative(String path) {
        if (path == null) return "";
        return path.startsWith("assets/") ? path.substring(7) : path;
    }

    private NavigableMap<String, byte[]> snapshot() {
        NavigableMap<String, byte[]> current = entries;
        if (current == null) start();
        return current;
    }

    private synchronized void start() {
        if (closed || entries != null || loader != null || failedAt != 0 && System.nanoTime() - failedAt < TimeUnit.MINUTES.toNanos(1)) return;
        loader = Thread.ofVirtual().name("Remotely Minecraft Assets").start(this::load);
    }

    private void load() {
        try {
            if (!verified(cache)) download();
            TreeMap<String, byte[]> result = new TreeMap<>();
            try (ZipFile jar = new ZipFile(cache.toFile())) {
                var files = jar.entries();
                while (files.hasMoreElements()) {
                    var file = files.nextElement();
                    if (file.isDirectory() || !file.getName().startsWith("assets/minecraft/")) continue;
                    try (InputStream input = jar.getInputStream(file)) {
                        result.put(file.getName().substring(7), input.readAllBytes());
                    }
                }
            }
            synchronized (this) { if (!closed) entries = Collections.unmodifiableNavigableMap(result); }
        } catch (IOException | RuntimeException e) {
            synchronized (this) {
                failedAt = System.nanoTime();
                if (!closed) log.log(Level.WARNING, "Could not load Minecraft " + VERSION + " rendering assets", e);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (this) { loader = null; }
        }
    }

    private void download() throws IOException, InterruptedException {
        Files.createDirectories(cache.getParent());
        Path temporary = Files.createTempFile(cache.getParent(), "client-", ".part");
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()) {
            var request = HttpRequest.newBuilder(CLIENT).timeout(Duration.ofSeconds(120)).GET().build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofFile(temporary));
            if (response.statusCode() != 200 || !verified(temporary)) throw new IOException("Minecraft client archive verification failed (HTTP " + response.statusCode() + ")");
            Files.move(temporary, cache, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static boolean verified(Path file) throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) != SIZE) return false;
        MessageDigest hash;
        try { hash = MessageDigest.getInstance("SHA-1"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        try (var input = new DigestInputStream(Files.newInputStream(file), hash)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        return SHA1.equals(HexFormat.of().formatHex(hash.digest()));
    }

    @Override public synchronized void close() {
        closed = true;
        entries = null;
        if (loader != null) loader.interrupt();
    }
}
