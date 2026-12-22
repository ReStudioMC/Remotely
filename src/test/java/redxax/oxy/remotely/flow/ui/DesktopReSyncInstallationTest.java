package redxax.oxy.remotely.flow.ui;

import com.sun.net.httpserver.HttpServer;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmHttpTransport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import restudio.rebase.IRebaseManager;
import restudio.rebase.Rebase;
import restudio.rebase.cache.CacheManager;
import restudio.rebase.resource.InstanceResourceManager;
import restudio.rebase.resource.ResourceMetadataManager;
import restudio.rebase.resource.ResourceStateManager;
import restudio.rebase.backend.BackendFactory;
import restudio.rebase.backend.impl.LocalBackend;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.feature.NetworkTransferFeature;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;
import java.util.concurrent.CompletableFuture;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DesktopReSyncInstallationTest {
    @TempDir
    Path directory;

    @Test
    void previewClientsUseLegacyStableOnlyWhenTheRequestedReSyncReleaseIsMissing() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/releases/resync/latest", exchange -> {
            String channel = exchange.getRequestURI().getQuery().split("channel=")[1];
            boolean missing = channel.equals("beta") || channel.equals("dev");
            String body = missing ? """
                    {"message":"No release found for resync (%s/universal)"}
                    """.formatted(channel) : """
                    {"projectId":"resync","id":"release-id","version":"1.3.0","channel":"%s","visibility":"PUBLIC",
                     "platform":"universal","checksum":"%s"}
                    """.formatted(channel, "a".repeat(64));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(missing ? 400 : 200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        try {
            var transport = new JvmHttpTransport();
            String api = "http://127.0.0.1:" + server.getAddress().getPort();
            var fallback = JvmAsyncBridge.toFuture(ReSyncRelease.latest(transport, api, NetworkReSync.BETA.channel())).join();
            assertEquals("1.3.0", fallback.version());
            assertFalse(ReSyncRelease.newer(fallback.version(), "1.4.0.16"));
            assertFalse(ReSyncRelease.newer("1.4.0-beta.16", "1.4.0.16"));
            assertTrue(ReSyncRelease.newer("1.4.0-beta.17", "1.4.0.16"));
            assertNull(JvmAsyncBridge.toFuture(ReSyncRelease.latest(transport, api, NetworkReSync.DEV.channel())).join());
            assertNull(JvmAsyncBridge.toFuture(ReSyncRelease.latest(transport, api, NetworkReSync.ALPHA.channel())).join());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void corruptDownloadsAndFailedPublicationPreserveTheOldPluginAndItsSettings() throws Exception {
        BackendFactory.register("LOCAL", LocalBackend::new);
        Instance instance = new Instance("Test", "1.21", directory.toString());
        FileSystemProvider files = instance.getBackend().getFileSystem();
        var instances = InstanceManager.class.getDeclaredField("instance");
        instances.setAccessible(true);
        Object previousInstances = instances.get(null);
        var global = Rebase.class.getDeclaredField("manager");
        global.setAccessible(true);
        Object previous = global.get(null);
        InstanceResourceManager inventory = new InstanceResourceManager(new ResourceMetadataManager(directory),
            new CacheManager(directory), List.of(), new ResourceStateManager());
        try {
            instances.set(null, null);
            InstanceManager.initialize(directory, directory.resolve("instances"));
            global.set(null, Proxy.newProxyInstance(IRebaseManager.class.getClassLoader(), new Class<?>[]{IRebaseManager.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getResourceManager" -> inventory;
                    case "getInstanceManager" -> InstanceManager.getInstance();
                    case "isServerEnvironment" -> true;
                    default -> null;
                }));
            Path plugins = Files.createDirectories(directory.resolve("plugins"));
            Path target = plugins.resolve("ReSync.jar");
            byte[] old = "Previous Plugin".getBytes();
            Files.write(target, old);
            Path config = Files.createDirectories(plugins.resolve("ReSync")).resolve("config.properties");
            Files.writeString(config, "api-key=existing\nport=12445\n");
            byte[] settings = Files.readAllBytes(config);
            Path releaseFile = directory.resolve("release.jar");
            try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(releaseFile))) {
                for (String name : new String[]{"plugin.yml", "velocity-plugin.json"}) {
                    jar.putNextEntry(new JarEntry(name));
                    jar.write("valid".getBytes());
                    jar.closeEntry();
                }
            }
            byte[] release = Files.readAllBytes(releaseFile);
            DesktopReSyncProvisioningService service = new DesktopReSyncProvisioningService();
            ReSyncRelease metadata = new ReSyncRelease("release-id", "1.3.0", "ReSync.jar",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(release)), "");
            NetworkTransferFeature corrupt = transfer(old);
            assertThrows(IOException.class, () -> service.installVerified(instance, files, corrupt, plugins, metadata));
            assertArrayEquals(old, Files.readAllBytes(target));
            FileSystemProvider interrupted = (FileSystemProvider) Proxy.newProxyInstance(FileSystemProvider.class.getClassLoader(), new Class<?>[]{FileSystemProvider.class}, (object, method, arguments) -> {
                if (method.getName().equals("rename") && arguments[0].toString().endsWith("ReSync.jar") && arguments[1].equals(target)) {
                    return CompletableFuture.failedFuture(new IOException("Publish Interrupted"));
                }
                try { return method.invoke(files, arguments); }
                catch (InvocationTargetException failure) { throw failure.getCause(); }
            });
            assertThrows(ExecutionException.class, () -> service.installVerified(instance, interrupted, transfer(release), plugins, metadata));
            assertArrayEquals(old, Files.readAllBytes(target));
            assertArrayEquals(settings, Files.readAllBytes(config));
            assertFalse(Files.exists(plugins.resolve(".resync-install.properties")));
            CompletableFuture<Void> delayed = new CompletableFuture<>();
            AtomicReference<Path> backup = new AtomicReference<>();
            FileSystemProvider slow = (FileSystemProvider) Proxy.newProxyInstance(FileSystemProvider.class.getClassLoader(), new Class<?>[]{FileSystemProvider.class}, (object, method, arguments) -> {
                if (method.getName().equals("rename") && arguments[0].equals(target)) {
                    backup.set((Path) arguments[1]);
                    return delayed;
                }
                try { return method.invoke(files, arguments); }
                catch (InvocationTargetException failure) { throw failure.getCause(); }
            });
            DesktopReSyncProvisioningService bounded = new DesktopReSyncProvisioningService(Duration.ofMillis(100));
            assertThrows(IOException.class, () -> bounded.installVerified(instance, slow, transfer(release), plugins, metadata));
            assertArrayEquals(old, Files.readAllBytes(target));
            assertTrue(Files.exists(plugins.resolve(".resync-install.properties")));
            assertThrows(IOException.class, () -> service.installVerified(instance, files, transfer(release), plugins, metadata));
            files.rename(target, backup.get()).get();
            delayed.complete(null);
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (Files.exists(plugins.resolve(".resync-install.properties")) && System.nanoTime() < deadline) Thread.sleep(10);
            assertFalse(Files.exists(plugins.resolve(".resync-install.properties")));
            assertArrayEquals(release, Files.readAllBytes(target));
            assertArrayEquals(settings, Files.readAllBytes(config));
        } finally {
            global.set(null, previous);
            instances.set(null, previousInstances);
            instance.closeBackend();
        }
    }

    private NetworkTransferFeature transfer(byte[] bytes) {
        return new NetworkTransferFeature() {
            @Override
            public CompletableFuture<Void> downloadFile(String url, Path destination, BiConsumer<Long, Long> progress) {
                try { Files.write(destination, bytes); return CompletableFuture.completedFuture(null); }
                catch (IOException failure) { return CompletableFuture.failedFuture(failure); }
            }
        };
    }
}
