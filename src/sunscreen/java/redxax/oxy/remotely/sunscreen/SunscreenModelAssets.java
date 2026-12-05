package redxax.oxy.remotely.sunscreen;

import redxax.restudio.Remodel.graphics.ModelAssets;
import redxax.restudio.Remodel.graphics.ModelImage;
import redxax.restudio.Remodel.graphics.RenderPending;
import redxax.restudio.Remodel.graphics.RenderPlatform;
import redxax.restudio.Remodel.graphics.RenderUnavailable;
import redxax.restudio.Remodel.minecraft.MinecraftRenderAccess;
import redxax.restudio.Remodel.model.CapeInfo;
import restudio.rescreen.game.PlayerSkins;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SunscreenModelAssets implements ModelAssets, AutoCloseable {
    private static final Set<String> MODELS = Set.of("player.bbmodel", "player_slim.bbmodel", "elytra.bbmodel", "cape.bbmodel");
    private final Map<String, byte[]> bundled = new LinkedHashMap<>(16, .75f, true);
    private final Map<String, PlayerSkins.Entry> skins = new LinkedHashMap<>(16, .75f, true);
    private final ModelAssets images = RenderPlatform.assets();
    private final MinecraftRenderAccess access;
    private long size;

    SunscreenModelAssets(MinecraftRenderAccess access) { this.access = access; }

    @Override public synchronized byte[] read(String path) throws IOException {
        if (path == null || !(MODELS.contains(path) || path.startsWith("minecraft/entities/")
                && !path.contains("..") && !path.contains("\\") && (path.endsWith(".json") || path.endsWith(".bbmodel")))) {
            throw new FileNotFoundException("Model Resource Is Unavailable");
        }
        byte[] resident = bundled.get(path);
        if (resident != null) return resident.clone();
        try (InputStream in = SunscreenModelAssets.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new FileNotFoundException(path);
            byte[] data = in.readAllBytes();
            bundled.put(path, data);
            size += data.length;
            while (size > 16L * 1024 * 1024 || bundled.size() > 128) size -= bundled.remove(bundled.keySet().iterator().next()).length;
            return data.clone();
        }
    }

    @Override public ModelImage decode(byte[] bytes) throws IOException { return images.decode(bytes); }
    @Override public ModelImage image(Object value) { return images.image(value); }
    @Override public ModelImage image(Object value, long revision) { return images.image(value, revision); }

    @Override public ModelImage skin(String player) {
        String name = PlayerSkins.normalize(player);
        if (name.isEmpty()) return null;
        PlayerSkins.Entry entry = skins.computeIfAbsent(name, PlayerSkins::acquire);
        if (skins.size() > 128) skins.remove(skins.keySet().iterator().next()).close();
        var id = entry.image();
        if (id == null && !entry.settled()) throw new RenderPending();
        return id == null ? null : access.image(id);
    }

    @Override public List<CapeInfo> capes(String player) { throw new RenderUnavailable("Player Cape Data Is Unavailable"); }

    @Override public synchronized void close() {
        skins.values().forEach(PlayerSkins.Entry::close);
        skins.clear();
        bundled.clear();
        size = 0;
    }
}
