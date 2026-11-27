package redxax.oxy.remotely.packcontent;

import redxax.oxy.remotely.DesktopRemotelyPaths;
import redxax.oxy.remotely.util.AsyncTools;
import redxax.oxy.remotely.util.TaskSchedulers;
import restudio.rebase.backend.FileSystemProvider;
import restudio.rebase.backend.RemoteFileSystemProvider;
import restudio.rebase.backend.RemotePath;
import restudio.rebase.instance.Instance;
import restudio.rescreen.platform.Async;
import restudio.rebase.platform.jvm.JvmRemoteFileSystemProvider;
import restudio.rebase.ui.screens.editor.FileEditorScreen;
import restudio.rebase.ui.screens.explorer.FileExplorerScreen;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.util.Notification;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class DesktopGlyphPreviewAccess implements GlyphPreviewAccess, AutoCloseable {
    private final Instance instance;
    private final FileSystemProvider fileSystem;
    private final Path workspaceRoot;
    private final DesktopRuntime runtime;
    private final NexoGlyphPreviewAccess access;

    public DesktopGlyphPreviewAccess(Instance instance, FileSystemProvider fileSystem, Path workspaceRoot) {
        this.instance = instance;
        this.fileSystem = fileSystem;
        this.workspaceRoot = workspaceRoot;
        RemoteFileSystemProvider remoteFiles = JvmRemoteFileSystemProvider.from(fileSystem);
        this.runtime = new DesktopRuntime();
        this.access = new NexoGlyphPreviewAccess(remoteFiles, RemotePath.of(workspaceRoot.toString()), runtime);
    }

    @Override
    public Async<Void> refresh() {
        return access.refresh(true);
    }

    @Override
    public List<Preview> resolveGlyphs(String text) {
        return access.resolveGlyphs(text);
    }

    @Override
    public long catalogRevision() {
        return access.catalogRevision();
    }

    @Override
    public Optional<Preview> resolveGlyph(String providerId, String glyphId, Integer index) {
        return access.resolveGlyph(providerId, glyphId, index);
    }

    @Override
    public Async<Image> loadImage(GlyphDefinition glyph) {
        return access.loadImage(glyph);
    }

    @Override
    public Async<Image> loadImage(GlyphDefinition glyph, Integer index) {
        return access.loadImage(glyph, index);
    }

    @Override
    public String sourceName(GlyphDefinition glyph) {
        return access.sourceName(glyph);
    }

    @Override
    public boolean openSource(GlyphDefinition glyph) {
        return access.openSource(glyph);
    }

    @Override
    public boolean openAsset(GlyphDefinition glyph) {
        return access.openAsset(glyph);
    }

    public GlyphPreviewRenderer renderer(String filePath, String language) {
        return new GlyphPreviewRenderer(access, filePath, language, runtime::frames);
    }

    @Override
    public void close() {
        access.close();
    }

    private final class DesktopRuntime implements NexoGlyphPreviewAccess.Runtime {
        private final Map<FrameKey, List<GlyphPreviewFrame>> loadedFrames = new HashMap<>();
        private final Map<FrameKey, Async<Image>> frameLoads = new HashMap<>();
        private final Map<Source, FreshSource> freshAssets = new HashMap<>();
        private Map<Source, String> sources;
        private volatile long generation;
        private volatile boolean closed;

        @Override
        public Async<Image> loadImage(GlyphDefinition glyph, Integer index) {
            FrameKey key = key(glyph, index);
            Async<Image> load;
            boolean start;
            synchronized (this) {
                if (closed || key == null || sources != null && !sources.containsKey(key.source())) return Async.completed(null);
                List<GlyphPreviewFrame> cached = loadedFrames.get(key);
                if (cached != null) return Async.completed(image(cached));
                load = frameLoads.get(key);
                start = load == null;
                if (start) {
                    load = Async.pending();
                    frameLoads.put(key, load);
                }
            }
            Async<Image> pending = load;
            if (start) {
                try {
                    AsyncTools.supply(TaskSchedulers.current(), () -> decode(key, pending, glyph))
                            .whenComplete((frames, failure) -> finishLoad(key, pending, frames, failure));
                } catch (RuntimeException failure) {
                    finishLoad(key, pending, null, failure);
                }
            }
            Async<Image> result = Async.pending();
            pending.whenComplete((value, failure) -> {
                if (failure == null) result.complete(value);
                else result.fail(failure);
            });
            return result;
        }

        private void finishLoad(FrameKey key, Async<Image> pending, List<DesktopGlyphFrameLoader.Frame> decoded, Throwable failure) {
            Async.Delivery delivery;
            synchronized (this) {
                if (!frameLoads.remove(key, pending)) return;
                if (failure == null) {
                    try {
                        List<GlyphPreviewFrame> frames = DesktopGlyphFrameLoader.register(decoded);
                        if (!frames.isEmpty()) loadedFrames.put(key, frames);
                        delivery = pending.completeLater(image(frames));
                    } catch (RuntimeException | Error registrationFailure) {
                        delivery = pending.failLater(registrationFailure);
                    }
                } else {
                    delivery = pending.failLater(failure);
                }
            }
            delivery.run();
        }

        @Override
        public synchronized List<GlyphPreviewFrame> frames(GlyphDefinition glyph, Integer index) {
            List<GlyphPreviewFrame> frames = loadedFrames.get(key(glyph, index));
            return frames == null ? List.of() : frames;
        }

        @Override
        public boolean tracksAssetVersions() {
            return true;
        }

        @Override
        public void catalogCommitted(Map<String, GlyphDefinition> glyphs, Map<String, String> versions, boolean explicit) {
            Map<Source, String> next = new HashMap<>();
            for (GlyphDefinition glyph : glyphs.values()) {
                Source source = source(glyph);
                if (source != null) next.put(source, versions.getOrDefault(source.path(), ""));
            }
            retire(next, false, explicit);
        }

        @Override
        public boolean openSource(RemotePath path) {
            if (path == null || closed) return false;
            long owner = generation;
            ScreenManager screens = ScreenManager.getInstance();
            Screen parent = screens.getCurrentScreen();
            Path target = Path.of(path.asString());
            screens.execute(() -> {
                if (!current(owner, parent)) return;
                FileEditorScreen.canOpen(fileSystem, target).thenAccept(can -> screens.execute(() -> {
                    if (!current(owner, parent)) return;
                    if (can) {
                        screens.setScreen(new FileEditorScreen(parent, instance, fileSystem,
                                workspaceRoot, target, DesktopRemotelyPaths.appDir().resolve("data")));
                    } else {
                        new Notification("Glyph Preview Could Not Open", target.getFileName().toString(), Notification.Type.ERROR);
                    }
                }));
            });
            return true;
        }

        @Override
        public boolean openAsset(RemotePath path) {
            if (path == null || closed) return false;
            long owner = generation;
            ScreenManager screens = ScreenManager.getInstance();
            Screen parent = screens.getCurrentScreen();
            Path target = Path.of(path.asString());
            Path directory = target.getParent() == null ? target : target.getParent();
            screens.execute(() -> {
                if (!current(owner, parent)) return;
                screens.setScreen(new FileExplorerScreen(parent, instance, directory,
                        DesktopRemotelyPaths.appDir().resolve("data"), false, fileSystem));
            });
            return true;
        }

        private boolean current(long owner, Screen parent) {
            return !closed && generation == owner && ScreenManager.getInstance().getCurrentScreen() == parent;
        }

        @Override
        public void close() {
            retire(Map.of(), true, false);
        }

        private void retire(Map<Source, String> activeSources, boolean closing, boolean explicit) {
            List<List<GlyphPreviewFrame>> retired = new ArrayList<>();
            List<Async<Image>> stale = new ArrayList<>();
            List<PackContentAssetCache.FreshAsset> retiredAssets = new ArrayList<>();
            synchronized (this) {
                if (closed || !closing && !explicit && !activeSources.containsValue("") && activeSources.equals(sources)) return;
                closed = closing;
                generation++;
                Map<Source, String> oldSources = sources;
                sources = activeSources;
                freshAssets.entrySet().removeIf(entry -> {
                    String next = activeSources.get(entry.getKey());
                    FreshSource current = entry.getValue();
                    if (!explicit && next != null && (next.isEmpty() || next.equals(current.version()))) return false;
                    retiredAssets.add(current.asset());
                    return true;
                });
                if (explicit) {
                    activeSources.forEach((source, version) -> {
                        if (version.isEmpty() || version.startsWith("file:")) {
                            PackContentAssetCache.FreshAsset fresh = PackContentAssetCache.get().freshAsset(fileSystem);
                            if (fresh != null) freshAssets.put(source, new FreshSource(version, fresh));
                        }
                    });
                }
                loadedFrames.entrySet().removeIf(entry -> {
                    if (sameVersion(entry.getKey().source(), oldSources, activeSources, explicit)) return false;
                    retired.add(entry.getValue());
                    return true;
                });
                frameLoads.entrySet().removeIf(entry -> {
                    if (sameVersion(entry.getKey().source(), oldSources, activeSources, explicit)) return false;
                    stale.add(entry.getValue());
                    return true;
                });
            }
            retiredAssets.forEach(PackContentAssetCache.FreshAsset::close);
            if (!retired.isEmpty()) ScreenManager.getInstance().execute(() -> retired.forEach(DesktopGlyphFrameLoader::release));
            stale.forEach(load -> load.complete(null));
        }

        private boolean sameVersion(Source source, Map<Source, String> before, Map<Source, String> after, boolean explicit) {
            String version = after.get(source);
            return version != null && !version.isEmpty() && before != null && version.equals(before.get(source))
                    && (!explicit || !version.startsWith("file:"));
        }

        private List<DesktopGlyphFrameLoader.Frame> decode(FrameKey key, Async<Image> pending, GlyphDefinition glyph) {
            FreshSource fresh;
            synchronized (this) {
                if (frameLoads.get(key) != pending) return List.of();
                fresh = freshAssets.get(key.source());
            }
            PackContentContext context = new PackContentContext(instance, fileSystem, workspaceRoot, workspaceRoot, Map.of());
            try {
                return new DesktopGlyphFrameLoader(context).decode(glyph.assetRef(), key.rows(), key.columns(), key.index(), fresh == null ? null : fresh.asset());
            } catch (Exception ignored) {
                return List.of();
            }
        }

        private Image image(List<GlyphPreviewFrame> frames) {
            if (frames == null || frames.isEmpty()) return null;
            GlyphPreviewFrame frame = frames.getFirst();
            return frame == null ? null : new Image(frame.image(), frame.width(), frame.height());
        }

        private FrameKey key(GlyphDefinition glyph, Integer index) {
            Source source = source(glyph);
            if (source == null) return null;
            if (source.gif()) return new FrameKey(source, 1, 1, 0);
            NexoGlyphCatalog.Grid grid = NexoGlyphCatalog.grid(glyph, index);
            int cellCount = Math.max(1, grid.rows() * grid.columns());
            int cell = Math.clamp(index == null ? 0 : index, 0, cellCount - 1);
            return new FrameKey(source, grid.rows(), grid.columns(), cell);
        }

        private Source source(GlyphDefinition glyph) {
            GlyphAssetRef asset = glyph == null ? null : glyph.assetRef();
            String path = asset == null ? "" : asset.logicalPath();
            return path.isBlank() ? null : new Source(path, asset.gif());
        }
    }

    private record Source(String path, boolean gif) {
    }

    private record FreshSource(String version, PackContentAssetCache.FreshAsset asset) {
    }

    private record FrameKey(Source source, int rows, int columns, int index) {
    }
}
