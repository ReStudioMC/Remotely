package redxax.oxy.remotely.servers.sync;

import redxax.oxy.remotely.ui.settings.controllers.ServerContentSyncProvider;
import restudio.rebase.util.UserDataPaths;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.ResourceManager;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public final class DesktopRelaunchedInstanceDiscovery implements AutoCloseable {
    private static final long CACHE_TTL_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final int ICON_SIZE = 64;

    public record DiscoveredInstance(ServerContentSyncProvider.InstanceOption option, String modLoaderRaw, String modLoaderVersion) {
        public DiscoveredInstance {
            Objects.requireNonNull(option, "option");
            modLoaderRaw = modLoaderRaw == null ? "" : modLoaderRaw.trim();
            modLoaderVersion = modLoaderVersion == null ? "" : modLoaderVersion.trim();
        }

        public Identifier icon() {
            return option.icon();
        }
    }

    private record IconStamp(FileTime modified, long size, Object fileKey) {
        static IconStamp of(BasicFileAttributes attributes) {
            return new IconStamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
        }
    }

    private record InstanceIcon(IconStamp stamp, Identifier id) { }

    private final List<Path> scanRoots;
    private final Object cacheLock = new Object();
    private final Map<Path, InstanceIcon> icons = new HashMap<>();
    private List<ServerContentSyncProvider.InstanceOption> cachedInstances = List.of();
    private List<DiscoveredInstance> cachedDetails = List.of();
    private long cachedAtNanos;
    private boolean hasCache;
    private boolean closed;

    public DesktopRelaunchedInstanceDiscovery() {
        this(defaultRoots());
    }

    public DesktopRelaunchedInstanceDiscovery(List<Path> scanRoots) {
        this.scanRoots = scanRoots == null ? defaultRoots() : List.copyOf(scanRoots);
    }

    public List<ServerContentSyncProvider.InstanceOption> discover() {
        long now = System.nanoTime();
        synchronized (cacheLock) {
            if (hasCache && now - cachedAtNanos < CACHE_TTL_NANOS) {
                return cachedInstances;
            }
        }
        return refresh();
    }

    public synchronized List<ServerContentSyncProvider.InstanceOption> refresh() {
        if (closed) return List.of();
        Set<Path> seenInstances = new LinkedHashSet<>();
        List<DiscoveredInstance> discovered = scan(seenInstances);
        icons.entrySet().removeIf(entry -> {
            if (seenInstances.contains(entry.getKey())) return false;
            ResourceManager.getInstance().releaseImage(entry.getValue().id());
            return true;
        });
        List<ServerContentSyncProvider.InstanceOption> options = discovered.stream()
                .map(DiscoveredInstance::option)
                .toList();
        long now = System.nanoTime();
        synchronized (cacheLock) {
            cachedDetails = discovered;
            cachedInstances = options;
            cachedAtNanos = now;
            hasCache = true;
        }
        return options;
    }

    @Override
    public synchronized void close() {
        closed = true;
        icons.values().forEach(icon -> ResourceManager.getInstance().releaseImage(icon.id()));
        icons.clear();
        synchronized (cacheLock) {
            cachedInstances = List.of();
            cachedDetails = List.of();
            hasCache = false;
        }
    }

    public Optional<ServerContentSyncProvider.InstanceOption> find(String idOrPath) {
        return findDetails(idOrPath).map(DiscoveredInstance::option);
    }

    public Optional<DiscoveredInstance> findCachedDetails(String id) {
        synchronized (cacheLock) {
            return cachedDetails.stream().filter(entry -> entry.option().id().equals(id)).findFirst();
        }
    }

    public Optional<DiscoveredInstance> findDetails(String idOrPath) {
        if (idOrPath == null || idOrPath.isBlank()) {
            return Optional.empty();
        }
        Optional<DiscoveredInstance> cached = matchDetails(discoverDetails(), idOrPath);
        if (cached.isPresent()) {
            return cached;
        }
        refresh();
        synchronized (cacheLock) {
            return matchDetails(cachedDetails, idOrPath);
        }
    }

    private List<DiscoveredInstance> discoverDetails() {
        long now = System.nanoTime();
        synchronized (cacheLock) {
            if (hasCache && now - cachedAtNanos < CACHE_TTL_NANOS) {
                return cachedDetails;
            }
        }
        refresh();
        synchronized (cacheLock) {
            return cachedDetails;
        }
    }

    private Optional<DiscoveredInstance> matchDetails(List<DiscoveredInstance> entries, String idOrPath) {
        String target = idOrPath.trim();
        for (DiscoveredInstance entry : entries) {
            ServerContentSyncProvider.InstanceOption option = entry.option();
            if (option.id().equals(target) || option.path().equals(target)) {
                return Optional.of(entry);
            }
        }
        Path normalizedTarget = tryCanonical(target);
        if (normalizedTarget == null) return Optional.empty();
        for (DiscoveredInstance entry : entries) {
            if (normalizedTarget.equals(tryCanonical(entry.option().path()))) {
                return Optional.of(entry);
            }
        }
        return Optional.empty();
    }

    private List<DiscoveredInstance> scan(Set<Path> seenInstances) {
        Set<Path> uniqueRoots = new LinkedHashSet<>();
        for (Path root : scanRoots) {
            if (root == null) {
                continue;
            }
            Path canonical = canonicalPath(root);
            if (canonical != null) {
                uniqueRoots.add(canonical);
            }
        }

        List<DiscoveredInstance> results = new ArrayList<>();
        for (Path root : uniqueRoots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> children = Files.list(root)) {
                for (Path entry : children.toList()) {
                    if (!Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(entry)) {
                        continue;
                    }
                    Path propertiesFile = entry.resolve("instance.properties");
                    if (!Files.isRegularFile(propertiesFile, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    parseInstance(entry, propertiesFile, seenInstances).ifPresent(results::add);
                }
            } catch (IOException failure) {
                ReLog.logger(LogTypes.FILESYSTEM)
                        .source(LogSource.application("Remotely"))
                        .component(DesktopRelaunchedInstanceDiscovery.class)
                        .operation("Discover Relaunched Instances")
                        .warn("Could Not Scan Relaunched Instances Folder", failure);
            }
        }

        results.sort(Comparator.comparing(
                        (DiscoveredInstance entry) -> entry.option().name().toLowerCase(Locale.ROOT))
                .thenComparing(entry -> entry.option().path()));
        return List.copyOf(results);
    }

    private Optional<DiscoveredInstance> parseInstance(Path entryDir, Path propertiesFile, Set<Path> seenInstances) {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(propertiesFile, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException | IllegalArgumentException failure) {
            ReLog.logger(LogTypes.FILESYSTEM)
                    .source(LogSource.application("Remotely"))
                    .component(DesktopRelaunchedInstanceDiscovery.class)
                    .operation("Read Relaunched Instance")
                    .warn("Could Not Read Relaunched Instance Properties", failure);
            return Optional.empty();
        }

        if (isTrue(properties.getProperty("isServer")) || isTrue(properties.getProperty("isTemporary"))) {
            return Optional.empty();
        }

        Path instanceDir = resolveInstanceDirectory(entryDir, properties.getProperty("path"));
        Path dedupeKey = canonicalPath(instanceDir);
        if (dedupeKey == null || !seenInstances.add(dedupeKey)) {
            return Optional.empty();
        }

        String resolvedPath = instanceDir.toAbsolutePath().normalize().toString();
        String fallbackName = instanceDir.getFileName() == null ? resolvedPath : instanceDir.getFileName().toString();
        String name = firstNonBlank(properties.getProperty("name"), fallbackName);
        String id = firstNonBlank(properties.getProperty("instanceId"), resolvedPath);
        String minecraftVersion = firstNonBlank(properties.getProperty("version"), properties.getProperty("versionId"), "");
        String modLoaderRaw = firstNonBlank(properties.getProperty("modLoader"), "VANILLA").toUpperCase(Locale.ROOT);
        String modLoaderVersion = firstNonBlank(properties.getProperty("modLoaderVersion"), "");
        String loader = formatLoader(modLoaderRaw);

        Identifier customIcon = loadIcon(dedupeKey);
        ServerContentSyncProvider.InstanceOption option = new ServerContentSyncProvider.InstanceOption(
                id, name, resolvedPath, minecraftVersion, loader,
                customIcon != null ? customIcon : loaderIcon(modLoaderRaw), customIcon != null);
        return Optional.of(new DiscoveredInstance(option, modLoaderRaw, modLoaderVersion));
    }

    private Identifier loadIcon(Path instanceDir) {
        Path path = instanceDir.resolve("instance.png");
        InstanceIcon previous = icons.get(instanceDir);
        ResourceManager resources = ResourceManager.getInstance();
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isRegularFile()) {
                IconStamp stamp = IconStamp.of(attributes);
                if (previous != null && previous.stamp().equals(stamp)) return previous.id();
                BufferedImage image = ImageIO.read(path.toFile());
                if (image != null && stamp.equals(IconStamp.of(Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)))) {
                    BufferedImage thumbnail = fitIcon(image);
                    Identifier icon = previous != null && previous.id() != null
                            ? resources.updateImage(previous.id(), thumbnail)
                            : resources.registerImage(thumbnail);
                    icons.put(instanceDir, new InstanceIcon(stamp, icon));
                    return icon;
                }
                icons.put(instanceDir, new InstanceIcon(stamp, null));
            } else {
                icons.remove(instanceDir);
            }
        } catch (IOException | RuntimeException ignored) {
            icons.remove(instanceDir);
        }
        if (previous != null) resources.releaseImage(previous.id());
        return null;
    }

    private static BufferedImage fitIcon(BufferedImage image) {
        if (image.getWidth() == ICON_SIZE && image.getHeight() == ICON_SIZE) return image;
        double scale = (double) ICON_SIZE / Math.max(image.getWidth(), image.getHeight());
        int width = Math.max(1, (int) Math.round(image.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(image.getHeight() * scale));
        BufferedImage fitted = new BufferedImage(ICON_SIZE, ICON_SIZE, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = fitted.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(image, (ICON_SIZE - width) / 2, (ICON_SIZE - height) / 2, width, height, null);
        } finally {
            graphics.dispose();
        }
        return fitted;
    }

    private static Identifier loaderIcon(String loader) {
        return switch (loader) {
            case "VANILLA" -> Identifier.icon("vanilla.png");
            case "FABRIC", "QUILT" -> Identifier.icon("fabric.png");
            case "FORGE" -> Identifier.icon("forge.png");
            case "NEOFORGE" -> Identifier.icon("neoforge.png");
            default -> ServerContentSyncProvider.RELAUNCHED_ICON;
        };
    }

    private static Path resolveInstanceDirectory(Path entryDir, String configuredPath) {
        if (configuredPath != null && !configuredPath.isBlank()) {
            try {
                Path candidate = Path.of(configuredPath.trim()).toAbsolutePath().normalize();
                if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(candidate)) {
                    return candidate;
                }
            } catch (InvalidPathException ignored) {
            }
        }
        return entryDir.toAbsolutePath().normalize();
    }

    private static List<Path> defaultRoots() {
        List<Path> roots = new ArrayList<>(2);
        roots.add(UserDataPaths.instancesDir("relaunched"));
        String home = System.getProperty("user.home");
        if (home != null && !home.isBlank()) {
            roots.add(Path.of(home, ".relaunched", "instances"));
        }
        return List.copyOf(roots);
    }

    private static Path canonicalPath(Path path) {
        if (path == null) {
            return null;
        }
        try {
            if (Files.exists(path)) {
                return path.toRealPath();
            }
        } catch (IOException ignored) {
        }
        return path.toAbsolutePath().normalize();
    }

    private static Path tryCanonical(String rawPath) {
        try {
            return canonicalPath(Path.of(rawPath));
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    private static boolean isTrue(String value) {
        return value != null && Boolean.parseBoolean(value.trim());
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String formatLoader(String rawLoader) {
        if (rawLoader == null || rawLoader.isBlank()) {
            return "Vanilla";
        }
        String normalized = rawLoader.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "VANILLA" -> "Vanilla";
            case "FABRIC" -> "Fabric";
            case "FORGE" -> "Forge";
            case "NEOFORGE" -> "NeoForge";
            case "QUILT" -> "Quilt";
            default -> {
                String lower = normalized.toLowerCase(Locale.ROOT);
                yield Character.toUpperCase(lower.charAt(0)) + lower.substring(1);
            }
        };
    }

    static boolean sameInstance(String left, String right) {
        return Objects.equals(tryCanonical(left), tryCanonical(right));
    }
}
