package redxax.oxy.remotely.network;

import redxax.oxy.remotely.network.config.NetworkConfigurationAdapters;
import redxax.oxy.remotely.network.config.DesktopStructuredDocumentParser;

import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.ServerBackend;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.loaders.ModLoader;
import restudio.rebase.service.VelocityDefaults;
import restudio.rebase.util.Executors;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

public final class NetworkBootstrap {
    private static final long LEGACY_DOWNLOAD_SECONDS = 120;

    private NetworkBootstrap() {
    }

    public static CompletableFuture<Void> initialize(Instance instance) {
        if (instance.getModLoader() != ModLoader.VELOCITY) return CompletableFuture.completedFuture(null);
        ServerBackend backend = instance.getBackend();
        if (backend == null || backend.getFileSystem() == null || !backend.getFileSystem().supportsAtomicWrites()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Proxy Configuration Access Is Unavailable"));
        }
        FileSystemProvider files = backend.getFileSystem();
        Path config = Path.of(instance.getPath(), VelocityDefaults.CONFIG_PATH);
        return files.exists(config).thenCompose(exists -> {
            if (exists) return CompletableFuture.completedFuture(null);
            return installedDefault(instance, files)
                    .thenCompose(content -> files.exists(config).thenCompose(created -> created
                            ? CompletableFuture.completedFuture(null) : files.writeAtomic(config, content)));
        });
    }

    private static CompletableFuture<String> installedDefault(Instance instance, FileSystemProvider files) {
        Path jar = instance.resolveServerJarPath();
        if (instance.getBackendConfig() == null || "LOCAL".equalsIgnoreCase(instance.getBackendConfig().type)) {
            return CompletableFuture.supplyAsync(() -> readDefault(jar), Executors.IO);
        }
        return CompletableFuture.supplyAsync(() -> {
            try { return Files.createTempDirectory("remotely-proxy-config-"); }
            catch (IOException failure) { throw new CompletionException(failure); }
        }, Executors.IO).thenCompose(temporary -> {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LEGACY_DOWNLOAD_SECONDS);
            CompletableFuture<Void> transfer;
            try {
                transfer = files.download(List.of(jar), temporary, (downloaded, total) -> {
                    if (downloaded > VelocityDefaults.MAX_JAR_BYTES || total > VelocityDefaults.MAX_JAR_BYTES) {
                        throw new IllegalStateException("Proxy Software Is Too Large");
                    }
                }, () -> System.nanoTime() - deadline >= 0);
            } catch (RuntimeException failure) {
                transfer = CompletableFuture.failedFuture(failure);
            }
            return transfer.thenApplyAsync(ignored -> readDefault(temporary.resolve(jar.getFileName())), Executors.IO)
                    .whenCompleteAsync((content, failure) -> removeTemporary(temporary), Executors.IO)
                    .copy().completeOnTimeout(null, LEGACY_DOWNLOAD_SECONDS, TimeUnit.SECONDS)
                    .thenApply(content -> {
                        if (content == null) throw new IllegalStateException("Timed Out Reading Proxy Defaults. Update The SSH Controller And Try Again");
                        return content;
                    });
        });
    }

    private static String readDefault(Path jar) {
        try {
            String text = VelocityDefaults.read(jar);
            if (!new NetworkConfigurationAdapters(new DesktopStructuredDocumentParser()).get(ConfigurationFormat.TOML).contains(text, "config-version")) {
                throw new IOException("Installed Proxy Configuration Version Is Missing");
            }
            return text;
        } catch (IOException failure) {
            throw new CompletionException(failure);
        }
    }

    private static void removeTemporary(Path temporary) {
        try (var children = Files.list(temporary)) {
            for (Path child : children.toList()) Files.deleteIfExists(child);
        } catch (IOException ignored) {
        }
        try { Files.deleteIfExists(temporary); } catch (IOException ignored) {
        }
    }
}
