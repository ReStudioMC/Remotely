package redxax.oxy.remotely.packcontent;

import redxax.oxy.remotely.util.BrowserSafeState;

import redxax.oxy.remotely.DesktopRemotelyPaths;
import restudio.rebase.backend.FileSystemProvider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public final class PackContentAssetCache {
    private static final PackContentAssetCache INSTANCE = new PackContentAssetCache();
    private final Map<String, Path> localPaths = BrowserSafeState.map();
    private final Path cacheRoot = DesktopRemotelyPaths.appDir().resolve("cache").resolve("pack-content").resolve("assets");

    private PackContentAssetCache() {
    }

    public static PackContentAssetCache get() {
        return INSTANCE;
    }

    public Path localPath(PackContentContext context, Path path) throws Exception {
        if (context == null || context.fileSystem() == null || path == null) {
            return null;
        }
        if (isLocalProvider(context.fileSystem()) && Files.exists(path)) {
            return path;
        }
        String version = version(context.fileSystem(), path);
        String key = instanceKey(context) + "|" + providerKey(context.fileSystem()) + "|" + path.toString() + "|" + version;
        Path cached = localPaths.get(key);
        if (cached != null && Files.exists(cached)) {
            return cached;
        }
        Files.createDirectories(cacheRoot);
        Path target = cacheRoot.resolve(hash(key) + extension(path));
        if (!Files.exists(target)) {
            Path tempDir = Files.createTempDirectory(cacheRoot, "download-");
            try {
                Path downloaded = download(context, path, tempDir);
                if (downloaded == null) return null;
                Files.move(downloaded, target, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                deleteQuietly(tempDir);
            }
        }
        localPaths.put(key, target);
        return target;
    }

    private Path download(PackContentContext context, Path path, Path directory) throws Exception {
        context.fileSystem().download(List.of(path), directory).join();
        Path downloaded = directory.resolve(path.getFileName().toString());
        if (Files.exists(downloaded)) return downloaded;
        try (var files = Files.list(directory)) {
            return files.filter(Files::isRegularFile).findFirst().orElse(null);
        }
    }

    FreshAsset freshAsset(FileSystemProvider provider) {
        return isLocalProvider(provider) ? null : new FreshAsset();
    }

    final class FreshAsset implements AutoCloseable {
        private CompletableFuture<Path> download;
        private Path directory;
        private int readers;
        private boolean closed;

        <T> T read(PackContentContext context, Path path, AssetReader<T> reader) throws Exception {
            CompletableFuture<Path> pending;
            boolean start;
            synchronized (this) {
                if (closed) return reader.read(null);
                start = download == null;
                if (start) download = new CompletableFuture<>();
                pending = download;
                readers++;
            }
            try {
                if (start) fetch(context, path, pending);
                return reader.read(pending.join());
            } finally {
                synchronized (this) {
                    readers--;
                    if (closed && readers == 0) deleteQuietly(directory);
                }
            }
        }

        private void fetch(PackContentContext context, Path path, CompletableFuture<Path> pending) {
            Path temp = null;
            try {
                Files.createDirectories(cacheRoot);
                temp = Files.createTempDirectory(cacheRoot, "refresh-");
                Path downloaded = PackContentAssetCache.this.download(context, path, temp);
                if (downloaded == null) throw new IOException("Asset Download Is Missing");
                synchronized (this) {
                    directory = temp;
                }
                pending.complete(downloaded);
            } catch (Throwable failure) {
                deleteQuietly(temp);
                synchronized (this) {
                    download = null;
                }
                pending.completeExceptionally(failure);
            }
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (readers == 0) deleteQuietly(directory);
        }
    }

    @FunctionalInterface
    interface AssetReader<T> {
        T read(Path path) throws Exception;
    }

    private String version(FileSystemProvider provider, Path path) {
        Path parent = path.getParent();
        if (parent == null || path.getFileName() == null) {
            return String.valueOf(System.currentTimeMillis());
        }
        try {
            for (FileSystemProvider.FileEntry entry : provider.ls(parent).join()) {
                if (entry.path != null && entry.path.getFileName() != null && entry.path.getFileName().equals(path.getFileName())) {
                    String sha1 = entry.metadata.get("sha1");
                    String murmur2 = entry.metadata.get("murmur2");
                    String modified = entry.metadata.get("modifiedEpoch");
                    String size = entry.metadata.get("sizeBytes");
                    String displaySize = entry.size != null ? entry.size : "";
                    if (sha1 != null && !sha1.isBlank()) {
                        return "sha1:" + sha1;
                    }
                    if (murmur2 != null && !murmur2.isBlank()) {
                        return "murmur2:" + murmur2;
                    }
                    if (modified != null || size != null) {
                        return "meta:" + String.valueOf(modified) + ":" + String.valueOf(size);
                    }
                    return "entry:" + displaySize;
                }
            }
        } catch (Exception ignored) {
        }
        return "fresh:" + (System.currentTimeMillis() / 2500L);
    }

    private String providerKey(FileSystemProvider provider) {
        StringBuilder key = new StringBuilder();
        for (String name : List.of("type", "host", "hostId", "user", "port", "serverId")) {
            String value = provider.getMetadata(name);
            if (value != null && !value.isBlank()) {
                key.append(name).append('=').append(value).append(';');
            }
        }
        if (key.isEmpty()) {
            key.append(provider.getClass().getName());
        }
        return key.toString();
    }

    private String instanceKey(PackContentContext context) {
        return context.instance() != null && context.instance().getInstanceId() != null ? context.instance().getInstanceId() : "local";
    }

    private boolean isLocalProvider(FileSystemProvider provider) {
        String type = provider.getMetadata("type");
        return type == null || "LOCAL".equalsIgnoreCase(type);
    }

    private String extension(Path path) {
        String name = path.getFileName() != null ? path.getFileName().toString() : "";
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            return name.substring(dot);
        }
        return ".asset";
    }

    private String hash(String value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private void deleteQuietly(Path path) {
        try {
            if (path != null && Files.isDirectory(path)) {
                try (var files = Files.list(path)) {
                    files.forEach(this::deleteQuietly);
                }
                Files.deleteIfExists(path);
            } else if (path != null) {
                Files.deleteIfExists(path);
            }
        } catch (Exception ignored) {
        }
    }
}
