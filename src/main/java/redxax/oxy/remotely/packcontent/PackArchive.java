package redxax.oxy.remotely.packcontent;

import redxax.restudio.Remodel.minecraft.MinecraftPack;
import redxax.restudio.Remodel.minecraft.MinecraftPackAsset;
import restudio.rescreen.util.JsonTreeParser;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class PackArchive {
    static final int MAX_BYTES = MinecraftPack.MAX_BYTES;
    private final MinecraftPack pack;

    private PackArchive(MinecraftPack pack) { this.pack = pack; }

    static PackArchive read(byte[] bytes, String version) throws IOException {
        int format = switch (version == null ? "" : version) {
            case "1.21", "1.21.1" -> 34;
            case "1.21.2", "1.21.3" -> 42;
            case "1.21.4" -> 46;
            case "1.21.5" -> 55;
            case "1.21.6" -> 63;
            case "1.21.7", "1.21.8" -> 64;
            case "1.21.9", "1.21.10" -> 69;
            case "1.21.11" -> 75;
            case "26.1", "26.1.1", "26.1.2" -> 84;
            case "26.2" -> 88;
            case "26.3" -> 97;
            case "26.4" -> 104;
            default -> 0;
        };
        return new PackArchive(format == 0 ? MinecraftPack.read(bytes) : MinecraftPack.read(bytes, data -> overlays(data, format)));
    }

    private static List<String> overlays(byte[] data, int format) {
        Map<String, Object> metadata = MinecraftPackAsset.prepare("minecraft/pack.mcmeta", data, JsonTreeParser::parseStrict).json();
        if (!(metadata.get("overlays") instanceof Map<?, ?> overlays) || !(overlays.get("entries") instanceof List<?> entries)) return List.of();
        List<String> folders = new ArrayList<>();
        for (Object value : entries) {
            if (!(value instanceof Map<?, ?> entry) || !(entry.get("directory") instanceof String folder)) continue;
            Object formats = entry.get("formats");
            int low = 0, high = 0;
            if (formats instanceof Number number) low = high = number.intValue();
            else if (formats instanceof List<?> range && range.size() == 2) {
                low = major(range.getFirst(), 0);
                high = major(range.getLast(), 0);
            } else if (formats instanceof Map<?, ?> range) {
                low = major(range.get("min_inclusive"), 0);
                high = major(range.get("max_inclusive"), 0);
            }
            if (format >= major(entry.get("min_format"), low) && format <= major(entry.get("max_format"), high)) folders.add(folder);
        }
        return folders;
    }

    private static int major(Object value, int fallback) {
        if (value instanceof List<?> parts && !parts.isEmpty()) value = parts.getFirst();
        return value instanceof Number number ? number.intValue() : fallback;
    }

    int size() { return pack.size(); }
    boolean contains(String path) { return pack.contains(path); }
    Set<String> paths() { return pack.paths(); }
    byte[] asset(String path) throws IOException { return pack.asset(path); }
}
