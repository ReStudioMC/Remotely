package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Block;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Camera;
import restudio.rebase.ui.worldmap.WorldMapRenderer;
import restudio.rebase.ui.worldmap.WorldMapSession;
import restudio.rebase.worldmap.WorldSurfaceChunk;

import java.util.Collection;

final class PlayerPreviewSurface {
    private static final String PLAINS = "minecraft:plains";
    private WorldMapRenderer renderer;
    private String biome = PLAINS;
    private long revision = Long.MIN_VALUE;
    private int x, y, z;
    private boolean changed = true;

    void session(WorldMapSession session) {
        WorldMapRenderer next = session == null ? null : session.renderer();
        if (next == renderer) return;
        renderer = next;
        revision = Long.MIN_VALUE;
    }

    void clear() {
        revision = Long.MIN_VALUE;
        biome = PLAINS;
        changed = true;
    }

    void invalidate() { changed = true; }
    String biome() { return biome; }

    void update(String world, int ox, int oy, int oz, Camera camera, Collection<Block> blocks) {
        long next = renderer == null ? -1 : renderer.surfaceRevision(world);
        int bx = ox + (int) Math.floor(camera.x()), by = oy + (int) Math.floor(camera.y()), bz = oz + (int) Math.floor(camera.z());
        if (!changed && revision == next && x == bx && y == by && z == bz) return;
        changed = false;
        revision = next;
        x = bx;
        y = by;
        z = bz;
        WorldSurfaceChunk center = next < 0 ? null : renderer.residentChunk(x >> 4, z >> 4);
        biome = center != null && center.state().hasTerrain() ? center.column((z & 15) * 16 + (x & 15)).biomeId() : null;
        if (biome != null) return;
        biome = PLAINS;
        int nearest = Integer.MAX_VALUE;
        for (Block block : blocks) {
            if (block.biome() == null) continue;
            int distance = Math.abs(block.x() - x) + Math.abs(block.y() - y) + Math.abs(block.z() - z);
            if (distance < nearest) {
                nearest = distance;
                biome = block.biome();
            }
        }
    }
}
