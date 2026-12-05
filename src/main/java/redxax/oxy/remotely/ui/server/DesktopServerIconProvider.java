package redxax.oxy.remotely.ui.server;

import restudio.rebase.restudio.api.models.ServerModels;

import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.BrowserSafeState;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.api.RebaseApiFactory;
import restudio.rebase.backend.BackendConfig;
import restudio.rebase.backend.impl.LocalHostFileSystem;
import restudio.rebase.hosting.RemoteHost;
import restudio.rebase.instance.Instance;
import restudio.rebase.instance.InstanceManager;
import restudio.rebase.platform.jvm.JvmAsyncBridge;
import restudio.rebase.platform.jvm.JvmFileAccess;
import restudio.rescreen.config.AppStoragePaths;
import restudio.rescreen.platform.Async;
import restudio.rescreen.platform.TaskScheduler;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.ImportedIconLibrary;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;
import restudio.rescreen.util.ResourceManager;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static redxax.oxy.remotely.util.DevUtil.devPrint;

public final class DesktopServerIconProvider implements ServerIconProvider, AutoCloseable {
    private static final Set<String> SOFTWARE_ICONS = Set.of("vanilla", "fabric", "forge", "neoforge", "paper", "purpur", "quilt", "spigot", "bukkit", "leaf", "velocity", "waterfall");
    private static final Map<Path, AssetOwner> OWNERS = new HashMap<>();
    private final Path cacheDir;
    private final Path customizationDir;
    private final Path ownerKey;
    private final AssetOwner assets;
    private final Map<String, Identifier> defaultIconIds = BrowserSafeState.map();

    public DesktopServerIconProvider(Path applicationDir) {
        this.cacheDir = applicationDir == null ? null : AppStoragePaths.cache(applicationDir).resolve("icons");
        this.customizationDir = applicationDir == null ? null : AppStoragePaths.data(applicationDir).resolve("icon-selections");
        this.ownerKey = applicationDir == null ? null : applicationDir.toAbsolutePath().normalize();
        synchronized (OWNERS) {
            this.assets = ownerKey == null ? new AssetOwner() : OWNERS.computeIfAbsent(ownerKey, ignored -> new AssetOwner());
        }
        if (this.cacheDir != null) this.cacheDir.toFile().mkdirs();
    }

    @Override
    public void setDefaultIcons(Map<String, Identifier> icons) {
        defaultIconIds.clear();
        if (icons != null) {
            defaultIconIds.putAll(icons);
        }
    }

    @Override
    public Identifier getIconId(Object server) {
        if (server instanceof ServerModels.ClientServerView view && "COLLABORATION".equals(view.backendType)) return ServerIconProvider.logical().getQuickIconId(server);
        return getIconId(asInstance(server));
    }

    private Identifier getIconId(Instance instance) {
        if (instance == null || cacheDir == null) return getDefaultIconId(instance);
        while (true) {
            IconLoad load;
            synchronized (assets) {
                if (assets.closed) return getDefaultIconId(instance);
                IconSource source = iconSource(instance);
                Optional<Identifier> cached = assets.icons.get(source.key());
                if (cached != null) return cached.orElseGet(() -> getDefaultIconId(instance));
                load = assets.loads.get(source.key());
                if (load == null || load.generation != assets.generation(source.key()) || !load.source.equals(source)) {
                    load = new IconLoad(source, assets.generation(source.key()));
                    assets.loads.put(source.key(), load);
                }
            }
            loadIcon(instance, load);
            load.completion.join();
        }
    }

    @Override
    public Identifier getQuickIconId(Object server) {
        if (server instanceof ServerModels.ClientServerView view && "COLLABORATION".equals(view.backendType)) return ServerIconProvider.logical().getQuickIconId(server);
        return getQuickIconId(asInstance(server));
    }

    private Identifier getQuickIconId(Instance instance) {
        if (instance == null) {
            return getDefaultIconId(null);
        }
        synchronized (assets) {
            if (assets.closed) return getDefaultIconId(instance);
            Optional<Identifier> cached = assets.icons.get(getInstanceUniqueId(instance));
            return cached == null ? getDefaultIconId(instance) : cached.orElseGet(() -> getDefaultIconId(instance));
        }
    }

    @Override
    public Customization getCustomization(Object server) {
        Instance instance = asInstance(server);
        if (instance == null || customizationDir == null) return ServerIconProvider.super.getCustomization(server);
        String key = getInstanceUniqueId(instance);
        long libraryRevision = ImportedIconLibrary.revision();
        synchronized (assets) {
            if (!assets.closed) {
                Optional<StoredCustomization> selected = assets.selections.get(key);
                if (selected == null) {
                    selected = Optional.ofNullable(loadCustomization(instance));
                    assets.selections.put(key, selected);
                }
                if (selected.isPresent()) {
                    StoredCustomization stored = selected.get();
                    if (stored.libraryId().isBlank()) return new Customization(stored.image(), stored.tint(), stored.image(), "", "");
                    CachedCustomization cached = assets.customizations.get(key);
                    if (cached == null || cached.libraryRevision() != libraryRevision) {
                        ImportedIconLibrary.Entry imported = ImportedIconLibrary.find(stored.libraryId());
                        Identifier image = imported == null ? null : ScreenManager.getInstance().imageAssets().registerRemoteImage(imported.source());
                        cached = new CachedCustomization(libraryRevision, image == null ? null
                                : new Customization(image, stored.tint(), image, imported.source(), imported.id()));
                        assets.customizations.put(key, cached);
                    }
                    if (cached.value() != null) return cached.value();
                }
            }
        }
        return ServerIconProvider.super.getCustomization(server);
    }

    @Override
    public Identifier getLogicalIconId(String software, String loader) {
        return getDefaultIconId(software, loader);
    }

    @Override
    public void loadIconIdAsync(Object server, Consumer<Identifier> onLoaded) {
        if (onLoaded == null) return;
        Instance instance = asInstance(server);
        if (instance == null || cacheDir == null) {
            ScreenManager.getInstance().execute(() -> onLoaded.accept(getQuickIconId(server)));
            return;
        }
        IconSource source;
        long generation;
        IconLoad load = null;
        boolean start = false;
        synchronized (assets) {
            source = iconSource(instance);
            generation = assets.generation(source.key());
            if (!assets.closed && !assets.icons.containsKey(source.key())) {
                load = assets.loads.get(source.key());
                start = load == null || load.generation != generation || !load.source.equals(source);
                if (start) {
                    load = new IconLoad(source, generation);
                    assets.loads.put(source.key(), load);
                }
            }
        }
        if (load == null) {
            deliverIcon(instance, source, generation, onLoaded, null);
            return;
        }
        IconLoad pending = load;
        pending.completion.whenComplete((ignored, failure) -> deliverIcon(instance, source, generation, onLoaded, failure));
        if (start) {
            AsyncTools.run(TaskSchedulers.current(), () -> loadIcon(instance, pending)).whenComplete((ignored, failure) -> {
                if (failure != null) {
                    synchronized (assets) {
                        if (pending.started) return;
                        assets.loads.remove(pending.source.key(), pending);
                    }
                    devPrint("Failed to load icon: " + failure.getMessage());
                    pending.completion.fail(failure);
                }
            });
        }
    }

    private void deliverIcon(Instance instance, IconSource source, long generation, Consumer<Identifier> onLoaded, Throwable failure) {
        ScreenManager.getInstance().execute(() -> {
            Identifier current = null;
            boolean retry = false;
            synchronized (assets) {
                if (assets.closed) {
                    current = getDefaultIconId(instance);
                } else if (!source.equals(iconSource(instance)) || generation != assets.generation(source.key())) {
                    retry = true;
                } else {
                    Optional<Identifier> cached = assets.icons.get(source.key());
                    if (cached != null) current = cached.orElseGet(() -> getDefaultIconId(instance));
                    else if (failure != null) current = getDefaultIconId(instance);
                    else retry = true;
                }
            }
            if (retry) loadIconIdAsync(instance, onLoaded);
            else onLoaded.accept(current);
        });
    }

    private void loadIcon(Instance instance, IconLoad load) {
        try {
            boolean active;
            synchronized (assets) {
                active = activeLoad(instance, load) && !assets.icons.containsKey(load.source.key());
                if (active) {
                    if (load.started) return;
                    load.started = true;
                }
            }
            if (active) {
                BufferedImage image = loadFromCache(load.source.key());
                if (image == null && load.source.local()) {
                    image = loadFromInstance(instance, load.source);
                    if (image != null) saveToCache(instance, image, load.source.key(), load.generation);
                }
                synchronized (assets) {
                    if (activeLoad(instance, load) && !assets.icons.containsKey(load.source.key())) {
                        if (image == null) assets.icons.put(load.source.key(), Optional.empty());
                        else cacheIcon(load.source.key(), image);
                    }
                }
            }
            synchronized (assets) {
                assets.loads.remove(load.source.key(), load);
            }
            load.completion.complete(null);
        } catch (Throwable failure) {
            failLoad(load, failure);
        }
    }

    private boolean activeLoad(Instance instance, IconLoad load) {
        return !assets.closed && assets.loads.get(load.source.key()) == load
                && load.generation == assets.generation(load.source.key()) && load.source.equals(iconSource(instance));
    }

    private void failLoad(IconLoad load, Throwable failure) {
        synchronized (assets) {
            assets.loads.remove(load.source.key(), load);
        }
        devPrint("Failed to load icon: " + failure.getMessage());
        load.completion.fail(failure);
    }

    @Override
    public void loadRemoteIconAsync(Object server, Runnable onComplete) {
        Instance instance = asInstance(server);
        if (instance == null || cacheDir == null) {
            if (onComplete != null) {
                ScreenManager.getInstance().execute(onComplete);
            }
            return;
        }
        TaskScheduler scheduler = TaskSchedulers.current();
        RemoteIcon load;
        synchronized (assets) {
            IconSource source = iconSource(instance);
            if (assets.closed || source.local() || assets.remoteIconsLoaded.containsKey(source.key())) return;
            load = new RemoteIcon(source, assets.generation(source.key()));
            assets.remoteIconsLoaded.put(source.key(), load);
        }
        Async<Boolean> work = AsyncTools.supply(scheduler, () -> prepareRemoteIcon(instance, load)).thenCompose(directory -> directory == null
                ? Async.completed(false) : loadRemoteIcon(instance, load, directory, 0, scheduler));
        work.whenComplete((loaded, failure) -> finishRemoteIcon(instance, load, Boolean.TRUE.equals(loaded), failure, scheduler, onComplete));
        load.completion.onCancel(work::cancel);
    }

    private Path prepareRemoteIcon(Instance instance, RemoteIcon load) {
        if (!remoteIconCurrent(instance, load, load.generation)) return null;
        Path directory;
        try {
            directory = Files.createTempDirectory("icon_load");
        } catch (IOException failure) {
            throw new IllegalStateException("Could Not Prepare Server Icon", failure);
        }
        synchronized (load) {
            if (!load.retired) {
                load.directory = directory;
                return directory;
            }
        }
        deleteDirectoryQuietly(directory);
        return null;
    }

    private Async<Boolean> loadRemoteIcon(Instance instance, RemoteIcon load, Path directory, int candidate, TaskScheduler scheduler) {
        if (!remoteIconCurrent(instance, load, load.generation)) return Async.completed(false);
        String name = candidate == 0 ? "icon.png" : "server-icon.png";
        Async<Void> download;
        try {
            download = JvmAsyncBridge.fromFuture(RebaseApiFactory.get(instance).download(List.of(Path.of(load.source.path(), name)), directory));
        } catch (Exception failure) {
            download = Async.failed(failure);
        }
        return download.handle((ignored, failure) -> failure == null).thenCompose(downloaded -> AsyncTools.supply(scheduler, () -> {
            if (!downloaded || !remoteIconCurrent(instance, load, load.generation)) return false;
            Path path = directory.resolve(name);
            if (!Files.exists(path)) return false;
            try {
                BufferedImage icon = ImageIO.read(path.toFile());
                return icon != null && saveToCache(instance, icon, load.source.key(), load.generation);
            } catch (Exception failure) {
                return false;
            }
        })).thenCompose(loaded -> loaded || candidate == 1
                ? Async.completed(loaded) : loadRemoteIcon(instance, load, directory, 1, scheduler));
    }

    private boolean remoteIconCurrent(Instance instance, RemoteIcon load, long generation) {
        synchronized (assets) {
            return !assets.closed && !load.completion.isCancelled() && assets.remoteIconsLoaded.get(load.source.key()) == load
                    && generation == assets.generation(load.source.key()) && load.source.equals(iconSource(instance));
        }
    }

    private void finishRemoteIcon(Instance instance, RemoteIcon load, boolean loaded, Throwable failure, TaskScheduler scheduler, Runnable onComplete) {
        Path directory;
        synchronized (load) {
            load.retired = true;
            directory = load.directory;
            load.directory = null;
        }
        synchronized (assets) {
            if (!loaded) assets.remoteIconsLoaded.remove(load.source.key(), load);
        }
        Async<Void> retirement = directory == null ? Async.completed(null) : AsyncTools.run(scheduler, () -> deleteDirectoryQuietly(directory))
                .exceptionallyCompose(rejected -> Async.supplyAsync(() -> { deleteDirectoryQuietly(directory); return null; }));
        retirement.whenComplete((ignored, cleanupFailure) -> {
            Throwable problem = failure != null ? failure : cleanupFailure;
            if (problem == null) load.completion.complete(null);
            else load.completion.fail(problem);
            if (loaded && onComplete != null) ScreenManager.getInstance().execute(() -> {
                if (remoteIconCurrent(instance, load, load.generation + 1)) onComplete.run();
            });
        });
    }

    @Override
    public Optional<?> resolveIconPath(Object server, boolean loadRemote, Runnable onLoaded) {
        return resolveIconPath(asInstance(server), loadRemote, onLoaded);
    }

    private Optional<Path> resolveIconPath(Instance instance, boolean loadRemote, Runnable onLoaded) {
        if (instance == null || cacheDir == null) {
            return Optional.empty();
        }
        Optional<Path> resolved;
        synchronized (assets) {
            if (assets.closed) return Optional.empty();
            while (true) {
                String key = getInstanceUniqueId(instance);
                resolved = assets.paths.get(key);
                if (resolved == null) {
                    resolved = resolveCachedIconPath(key);
                    if (!key.equals(getInstanceUniqueId(instance))) continue;
                    assets.paths.put(key, resolved);
                }
                break;
            }
        }
        if (resolved.isPresent()) return resolved;
        if (loadRemote) {
            if (iconSource(instance).local()) loadIconIdAsync(instance, ignored -> { if (onLoaded != null) onLoaded.run(); });
            else loadRemoteIconAsync(instance, onLoaded);
        }
        return Optional.empty();
    }

    @Override
    public Async<Void> customizeIcon(Object server, Object remoteHost, Identifier iconId, Runnable onComplete) {
        return customizeIcon(asInstance(server), remoteHost instanceof RemoteHost host ? host : null, iconId, onComplete);
    }

    @Override
    public Async<Void> customizeIcon(Object server, Object remoteHost, Customization customization, Runnable onComplete) {
        if (customization == null || customization.rendered() == null) {
            return Async.failed(new IllegalArgumentException("Server Icon Is Unavailable"));
        }
        Instance instance = asInstance(server);
        RemoteHost host = remoteHost instanceof RemoteHost value ? value : null;
        return customizeIcon(instance, host, customization.rendered(), null).thenApply(ignored -> {
            try {
                saveCustomization(instance, customization);
            } catch (IOException exception) {
                throw new IllegalStateException("Could Not Save Icon Selection", exception);
            }
            if (onComplete != null) onComplete.run();
            return null;
        });
    }

    private Async<Void> customizeIcon(Instance instance, RemoteHost remoteHost, Identifier iconId, Runnable onComplete) {
        if (instance == null || cacheDir == null) {
            showErrorNotification("Icon Unavailable", "Server Icons Are Unavailable");
            return Async.failed(new IllegalStateException("Server Icons Are Unavailable"));
        }
        BufferedImage replacement;
        try {
            replacement = renderIcon(iconId);
        } catch (IllegalArgumentException failure) {
            showErrorNotification("Icon Could Not Load", "Choose Another Icon And Try Again");
            return Async.failed(failure);
        }
        IconSource source = iconSource(instance);
        Async<Void> result = Async.pending();
        JvmAsyncBridge.fromFuture(JvmFileAccess.<Void>work(() -> {
            publishIcon(instance, source, replacement);
            RemoteIcon previous;
            synchronized (assets) { previous = assets.remoteIconsLoaded.remove(source.key()); }
            if (previous != null) previous.completion.cancel();
            if (!saveToCache(instance, replacement, source.key(), null)) throw new IOException("Server Icon View Changed");
            return null;
        })).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            if (failure == null) {
                showSuccessNotification("Icon Updated", "Custom Icon Set");
                result.complete(null);
            } else {
                showErrorNotification("Icon Save Failed", "Check Server File Access And Try Again", failure);
                result.fail(failure);
            }
            if (onComplete != null && (failure == null || !source.local())) onComplete.run();
        }));
        return result;
    }

    @Override
    public void clearCache(Object server) {
        clearCache(asInstance(server));
    }

    private void clearCache(Instance instance) {
        if (instance == null) {
            return;
        }
        RemoteIcon previous = null;
        try {
            synchronized (assets) {
                String key = getInstanceUniqueId(instance);
                File cacheFile = getCachePath(key);
                if (cacheFile != null) Files.deleteIfExists(cacheFile.toPath());
                assets.invalidate(key);
                previous = assets.remoteIconsLoaded.remove(key);
            }
        } catch (Exception exception) {
            devPrint("Failed to clear cache: " + exception.getMessage());
        }
        if (previous != null) previous.completion.cancel();
    }

    @Override
    public void clearAllRemoteTracking() {
        List<RemoteIcon> pending;
        synchronized (assets) {
            Set<String> keys = new HashSet<>(assets.generations.keySet());
            keys.addAll(assets.icons.keySet());
            keys.addAll(assets.paths.keySet());
            keys.addAll(assets.loads.keySet());
            keys.addAll(assets.remoteIconsLoaded.keySet());
            keys.forEach(assets::invalidate);
            pending = List.copyOf(assets.remoteIconsLoaded.values());
            assets.remoteIconsLoaded.clear();
            assets.selections.clear();
            assets.customizations.clear();
        }
        pending.forEach(load -> load.completion.cancel());
    }

    @Override
    public void close() {
        List<IconLoad> pending;
        List<RemoteIcon> downloads;
        synchronized (OWNERS) {
            synchronized (assets) {
                if (assets.closed) return;
                assets.closed = true;
                assets.icons.values().forEach(value -> value.ifPresent(DesktopServerIconProvider::releaseImageId));
                assets.icons.clear();
                assets.paths.clear();
                assets.selections.clear();
                assets.customizations.clear();
                assets.generations.clear();
                assets.keys.clear();
                downloads = List.copyOf(assets.remoteIconsLoaded.values());
                assets.remoteIconsLoaded.clear();
                pending = List.copyOf(assets.loads.values());
                assets.loads.clear();
            }
            if (ownerKey != null && OWNERS.get(ownerKey) == assets) OWNERS.remove(ownerKey);
        }
        downloads.forEach(load -> load.completion.cancel());
        pending.forEach(load -> load.completion.complete(null));
    }

    private File getCachePath(Instance instance) {
        return getCachePath(getInstanceUniqueId(instance));
    }

    private File getCachePath(String key) {
        return cacheDir == null ? null : new File(cacheDir.toFile(), key + ".png");
    }

    public static byte[] encodeIcon(Identifier id) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            if (!ImageIO.write(renderIcon(id), "png", output)) throw new IOException("Could Not Encode Server Icon");
            return output.toByteArray();
        } catch (IOException failure) {
            throw new IllegalStateException("Could Not Encode Server Icon", failure);
        }
    }

    private static BufferedImage renderIcon(Identifier id) {
        ResourceManager resources = ResourceManager.getInstance();
        BufferedImage source = resources.resolveImageNow(id);
        if (source == null || source == resources.getMissingTexture()) throw new IllegalArgumentException("Failed To Resolve Icon");
        int sourceWidth = source.getWidth();
        int sourceHeight = source.getHeight();
        int size = Math.min(sourceWidth, sourceHeight);
        BufferedImage icon = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = icon.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            int left = (sourceWidth - size) / 2;
            int top = (sourceHeight - size) / 2;
            graphics.drawImage(source, 0, 0, 64, 64, left, top, left + size, top + size, null);
        } finally {
            graphics.dispose();
        }
        return icon;
    }

    private Path getCustomizationPath(Instance instance) {
        return customizationDir == null || instance == null
                ? null
                : customizationDir.resolve(getInstanceUniqueId(instance) + ".properties");
    }

    private StoredCustomization loadCustomization(Instance instance) {
        Path path = getCustomizationPath(instance);
        if (path == null || !Files.isRegularFile(path)) return null;
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(path)) {
            properties.load(input);
            Identifier image = new Identifier(
                    properties.getProperty("namespace", ""),
                    properties.getProperty("path", ""),
                    Identifier.Type.valueOf(properties.getProperty("type", "ICON")));
            int tint = Integer.parseInt(properties.getProperty("tint", Integer.toString(ORIGINAL_TINT)));
            return new StoredCustomization(image, tint, properties.getProperty("libraryId", ""));
        } catch (IOException | IllegalArgumentException | SecurityException ignored) {
            return null;
        }
    }

    private void saveCustomization(Instance instance, Customization customization) throws IOException {
        Path path = getCustomizationPath(instance);
        if (path == null) throw new IOException("Server icon selection is unavailable");
        Properties properties = new Properties();
        properties.setProperty("namespace", customization.image().namespace());
        properties.setProperty("path", customization.image().path());
        properties.setProperty("type", customization.image().type().name());
        properties.setProperty("tint", Integer.toString(customization.tint()));
        properties.setProperty("libraryId", customization.libraryId());
        synchronized (assets) {
            if (assets.closed) throw new IOException("Server icon selection is unavailable");
            Files.createDirectories(path.getParent());
            Path temporary = Files.createTempFile(path.getParent(), ".server-icon-selection-", ".properties");
            try {
                try (OutputStream output = Files.newOutputStream(temporary)) {
                    properties.store(output, null);
                }
                try {
                    Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
            String key = getInstanceUniqueId(instance);
            assets.selections.remove(key);
            assets.customizations.remove(key);
            assets.generations.merge(key, 1L, Long::sum);
        }
    }

    private Optional<Path> resolveCachedIconPath(String key) {
        try {
            File cacheFile = getCachePath(key);
            if (cacheFile != null && cacheFile.exists() && cacheFile.isFile()) {
                return Optional.of(cacheFile.toPath());
            }
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    private String getInstanceUniqueId(Instance instance) {
        return iconSource(instance).key();
    }

    private IconSource iconSource(Instance instance) {
        BackendConfig config = instance == null ? null : instance.getBackendConfig();
        String type = config == null ? null : config.type;
        String backendType = type == null ? "local" : type.toLowerCase(Locale.ROOT);
        Map<String, String> credentials = config != null && config.credentials != null ? config.credentials : Collections.emptyMap();
        String identity = switch (backendType) {
            case "restudio" -> credentials.getOrDefault("identifier", "unknown");
            case "ptero", "calagopus", "crafty" -> credentials.getOrDefault("hostId", credentials.getOrDefault("host", "unknown")) + "|" + credentials.getOrDefault("identifier", "unknown");
            case "local" -> "local";
            default -> credentials.getOrDefault("host", credentials.getOrDefault("hostId", "unknown"));
        };
        String path = instance == null ? null : instance.getPath();
        if (path == null) path = "";
        String stamp = backendType + "|" + identity + "|" + path;
        String instanceId = instance == null ? "" : instance.getInstanceId();
        synchronized (assets) {
            KeySnapshot cached = assets.keys.get(instanceId);
            String key;
            if (cached != null && cached.stamp().equals(stamp)) key = cached.key();
            else {
                key = backendType + "_" + stableHash(identity + "|" + path);
                if (!assets.closed) assets.keys.put(instanceId, new KeySnapshot(stamp, key));
            }
            return new IconSource(key, stamp, path, config == null || "LOCAL".equalsIgnoreCase(type));
        }
    }

    private String stableHash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder();
            for (int i = 0; i < Math.min(12, bytes.length); i++) {
                result.append(String.format("%02x", bytes[i]));
            }
            return result.toString();
        } catch (Exception exception) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private BufferedImage loadFromCache(String key) {
        try {
            File cacheFile = getCachePath(key);
            if (cacheFile != null && cacheFile.exists()) {
                BufferedImage icon = ImageIO.read(cacheFile);
                if (icon != null) return icon;
            }
        } catch (IOException exception) {
            devPrint("Failed to load from cache: " + exception.getMessage());
        }
        return null;
    }

    private BufferedImage loadFromInstance(Instance instance, IconSource source) {
        Path stage = null;
        try {
            Path root = Path.of(source.path());
            InstanceManager manager;
            try { manager = InstanceManager.getInstance(); }
            catch (IllegalStateException uninitialized) { manager = null; }
            Instance.Binding binding = manager == null ? null : manager.localExternalOpenTarget(root);
            if (binding != null && binding.owner() != instance) return null;
            boolean device = binding == null;
            if (!device) stage = JvmFileAccess.stage();
            for (String name : List.of("icon.png", "server-icon.png")) {
                if (!source.equals(iconSource(instance))) return null;
                try {
                    Path path = root.resolve(name);
                    BufferedImage icon;
                    if (device) {
                        LocalHostFileSystem files = LocalHostFileSystem.device();
                        var selected = files.inspect(path);
                        if (!selected.regular()) continue;
                        try (InputStream input = files.openBytes(path, selected.bytes())) { icon = ImageIO.read(input); }
                    } else {
                        RebaseApiFactory.get(instance).download(List.of(path), stage).join();
                        icon = ImageIO.read(stage.resolve(name).toFile());
                    }
                    if (icon != null) return icon;
                } catch (Exception failure) {
                    devPrint("Failed to load server icon: " + failure.getMessage());
                }
            }
        } catch (IOException failure) {
            devPrint("Could not prepare server icon storage: " + failure.getMessage());
        } finally {
            if (stage != null) JvmFileAccess.cleanupStage(stage);
        }
        return null;
    }

    private boolean saveToCache(Instance instance, BufferedImage icon, String expectedKey, Long expectedGeneration) throws IOException {
        String key;
        File cacheFile;
        synchronized (assets) {
            key = getInstanceUniqueId(instance);
            if (assets.closed || expectedKey != null && !expectedKey.equals(key)
                    || expectedGeneration != null && expectedGeneration != assets.generation(key)) return false;
            cacheFile = getCachePath(key);
        }
        Path temporary = null;
        try {
            if (cacheFile != null) {
                Files.createDirectories(cacheFile.toPath().getParent());
                temporary = Files.createTempFile(cacheFile.toPath().getParent(), ".server-icon-", ".png");
                if (!ImageIO.write(icon, "png", temporary.toFile())) throw new IOException("Could Not Encode Server Icon");
            }
            synchronized (assets) {
                if (assets.closed || !key.equals(getInstanceUniqueId(instance))
                        || expectedGeneration != null && expectedGeneration != assets.generation(key)) return false;
                if (temporary != null) {
                    Path target = cacheFile.toPath();
                    try {
                        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException ignored) {
                        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                    assets.paths.put(key, Optional.of(target));
                }
                assets.generations.merge(key, 1L, Long::sum);
                cacheIcon(key, icon);
                return true;
            }
        } finally {
            if (temporary != null) Files.deleteIfExists(temporary);
        }
    }

    private Identifier getDefaultIconId(Instance instance) {
        if (instance == null) {
            return getDefaultIconId("", "");
        }
        String software = instance.getServerSoftwareType();
        String loader = instance.getModLoader() == null ? "unknown" : instance.getModLoader().name();
        return getDefaultIconId(software, loader);
    }

    private Identifier getDefaultIconId(String software, String loader) {
        String normalizedSoftware = software == null ? "" : software.trim().toLowerCase(Locale.ROOT);
        String normalizedLoader = loader == null ? "" : loader.trim().toLowerCase(Locale.ROOT);
        String key = normalizedSoftware.isBlank() ? normalizedLoader : normalizedSoftware;
        Identifier configured = defaultIconIds.get(key);
        if (configured != null) {
            return configured;
        }
        if (SOFTWARE_ICONS.contains(key)) {
            return Identifier.icon(key + ".png");
        }
        return defaultIconIds.getOrDefault("unknown", Identifier.icon("unknown.png"));
    }

    private Identifier cacheIcon(String key, BufferedImage icon) {
        Optional<Identifier> previous = assets.icons.remove(key);
        if (previous != null) previous.ifPresent(DesktopServerIconProvider::releaseImageId);
        String assetKey = ownerKey == null ? key : stableHash(ownerKey.toString()) + "-" + key;
        Identifier id = ResourceManager.getInstance().registerImage(Identifier.generatedImage("remotely", "server-icons/instance/" + safeIconKey(assetKey)), icon);
        assets.icons.put(key, Optional.of(id));
        return id;
    }

    private String safeIconKey(String value) {
        return value == null || value.isBlank() ? "unknown" : value.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static void releaseImageId(Identifier id) {
        if (id != null) {
            ResourceManager.getInstance().releaseImage(id);
        }
    }

    private void publishIcon(Instance instance, IconSource source, BufferedImage icon) throws IOException {
        Path stage = JvmFileAccess.stage();
        try {
            Path iconFile = stage.resolve("icon.png");
            if (!ImageIO.write(icon, "png", iconFile.toFile())) throw new IOException("Could Not Encode Server Icon");
            List<Path> icons = List.of(iconFile);
            if (!source.local()) icons = List.of(iconFile, Files.copy(iconFile, stage.resolve("server-icon.png")));
            if (!source.equals(iconSource(instance))) throw new IOException("Server Icon Destination Changed");
            RebaseApiFactory.get(instance).upload(icons, Path.of(source.path())).join();
        } finally {
            JvmFileAccess.cleanupStage(stage);
        }
    }

    private void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private void showSuccessNotification(String title, String message) {
        ScreenManager.getInstance().execute(() -> new Notification(title, message, Notification.Type.SUCCESS));
    }

    private void showErrorNotification(String title, String message) {
        ScreenManager.getInstance().execute(() -> new Notification(title, message, Notification.Type.ERROR));
    }

    private void showErrorNotification(String title, String message, Throwable failure) {
        ScreenManager.getInstance().execute(() -> Notification.error(title, message, failure));
    }

    private static Instance asInstance(Object server) {
        return server instanceof Instance instance ? instance : null;
    }

    private record StoredCustomization(Identifier image, int tint, String libraryId) {
    }

    private record CachedCustomization(long libraryRevision, Customization value) {
    }

    private record KeySnapshot(String stamp, String key) {
    }

    private record IconSource(String key, String stamp, String path, boolean local) {
    }

    private static final class IconLoad {
        private final IconSource source;
        private final long generation;
        private final Async<Void> completion = Async.pending();
        private boolean started;

        private IconLoad(IconSource source, long generation) {
            this.source = source;
            this.generation = generation;
        }
    }

    private static final class RemoteIcon {
        private final IconSource source;
        private final long generation;
        private final Async<Void> completion = Async.pending();
        private Path directory;
        private boolean retired;

        private RemoteIcon(IconSource source, long generation) {
            this.source = source;
            this.generation = generation;
        }
    }

    private static final class AssetOwner {
        private final Map<String, Optional<Identifier>> icons = new HashMap<>();
        private final Map<String, IconLoad> loads = new HashMap<>();
        private final Map<String, Optional<Path>> paths = new HashMap<>();
        private final Map<String, Optional<StoredCustomization>> selections = new HashMap<>();
        private final Map<String, CachedCustomization> customizations = new HashMap<>();
        private final Map<String, Long> generations = new HashMap<>();
        private final Map<String, KeySnapshot> keys = new HashMap<>();
        private final Map<String, RemoteIcon> remoteIconsLoaded = new HashMap<>();
        private boolean closed;

        private long generation(String key) {
            return generations.getOrDefault(key, 0L);
        }

        private void invalidate(String key) {
            generations.merge(key, 1L, Long::sum);
            Optional<Identifier> previous = icons.remove(key);
            if (previous != null) previous.ifPresent(DesktopServerIconProvider::releaseImageId);
            paths.remove(key);
        }
    }
}
