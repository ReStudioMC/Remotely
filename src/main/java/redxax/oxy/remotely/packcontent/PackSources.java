package redxax.oxy.remotely.packcontent;

import restudio.rebase.backend.RemotePath;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import redxax.restudio.Remodel.minecraft.MinecraftFont;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

public final class PackSources {
    public interface Files {
        Async<Boolean> exists(RemotePath path);
        Async<String> read(RemotePath path);
        default Async<List<File>> list(RemotePath path) { return Async.completed(List.of()); }
    }

    public record File(RemotePath path, boolean directory) {}

    @FunctionalInterface
    public interface Text {
        String resolve(String value, MinecraftFont font);
        default List<PackContentDiagnostic> diagnostics() { return List.of(); }
    }

    @FunctionalInterface
    public interface Provider {
        Async<Source> discover(Files files, RemotePath workspace);
        default Async<List<Source>> fallback(Files files, RemotePath workspace) { return Async.completed(List.of()); }
        default Async<Text> text(Files files, RemotePath workspace) { return Async.completed(null); }
    }

    public record Source(List<RemotePath> folders, List<RemotePath> archives) {
        public Source {
            folders = List.copyOf(folders);
            archives = List.copyOf(archives);
            if (folders.size() > 16 || archives.size() > 8) throw new IllegalArgumentException("Too Many Pack Sources");
        }

        Source within(RemotePath workspace) {
            if (folders.stream().anyMatch(path -> !path.startsWith(workspace)) || archives.stream().anyMatch(path -> !path.startsWith(workspace))) {
                throw new IllegalArgumentException("Pack Source Is Outside The Server Folder");
            }
            return new Source(folders.stream().distinct().toList(), archives.stream().filter(PackSources::isArchive).distinct().toList());
        }
    }

    static boolean isArchive(RemotePath path) {
        return path.fileName().toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    public record Entry(String id, Provider provider, long registration) {}
    public record Snapshot(long revision, List<Entry> providers) {}

    private static final Map<String, Entry> PROVIDERS = new LinkedHashMap<>();
    private static long revision;

    static {
        register("itemsadder", (files, workspace) -> {
            RemotePath root = workspace.resolve("plugins/ItemsAdder");
            return files.exists(root).thenApply(found -> found
                ? new Source(List.of(root.resolve("output/generated/assets")), List.of(root.resolve("output/generated.zip")))
                : new Source(List.of(), List.of()));
        });
        register("nexo", new NexoPackSource());
    }

    private PackSources() {}

    public static synchronized AutoCloseable register(String id, Provider provider) {
        if (id == null || id.length() > 64 || !id.matches("[a-z0-9_.-]+")) throw new IllegalArgumentException("Invalid Pack Provider");
        Objects.requireNonNull(provider, "provider");
        if (PROVIDERS.size() >= 16 || PROVIDERS.containsKey(id)) throw new IllegalArgumentException("Pack Provider Is Already Registered Or Capacity Was Reached");
        Entry entry = new Entry(id, provider, ++revision);
        PROVIDERS.put(id, entry);
        FrameSchedule.request();
        return () -> {
            synchronized (PackSources.class) {
                if (PROVIDERS.remove(id, entry)) { revision++; FrameSchedule.request(); }
            }
        };
    }

    public static synchronized long revision() { return revision; }

    public static synchronized Snapshot snapshot() {
        return new Snapshot(revision, List.copyOf(PROVIDERS.values()));
    }
}
