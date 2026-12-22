package redxax.oxy.remotely.ui.widgets.management;

import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Block;
import redxax.oxy.remotely.data.flow.player.PlayerSceneUpdate.Target;
import redxax.restudio.Remodel.minecraft.MinecraftFluid;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import redxax.restudio.Remodel.minecraft.MinecraftScene.Fluid;
import restudio.rescreen.platform.Async;
import restudio.rescreen.render.FrameSchedule;
import restudio.resync.protocol.PlayerSceneView;
import restudio.resync.protocol.PlayerSections;
import restudio.resync.protocol.PlayerSections.State;

import java.util.List;

import static redxax.oxy.remotely.ui.widgets.management.PlayerTerrainMesh.index;

final class PlayerTerrain implements MinecraftScene.Tile.Lighting {
    private final int ox, oy, oz;
    private PlayerSections source;
    private PlayerTerrainMesh mesh;
    private Async<PlayerTerrainMesh> job;
    private int nearX = Integer.MIN_VALUE, nearY, nearZ;
    private int hitX, hitY, hitZ;

    PlayerTerrain(int ox, int oy, int oz) {
        this.ox = ox;
        this.oy = oy;
        this.oz = oz;
    }

    void update(PlayerSections sections) {
        source = sections;
        if (job != null || mesh != null && mesh.source == sections) return;
        PlayerTerrainMesh previous = mesh;
        job = Async.supplyAsync(() -> new PlayerTerrainMesh(sections, previous, ox, oy, oz));
        job.whenComplete((result, error) -> FrameSchedule.request());
    }

    void close() {
        if (job != null) job.cancel();
    }

    PlayerTerrainMesh mesh() { return mesh; }

    List<Block> advance(float x, float y, float z) {
        if (job != null && job.isDone()) {
            var result = job;
            job = null;
            if (result.failure() != null) throw new IllegalStateException("Could Not Prepare Player Sections", result.failure());
            PlayerTerrainMesh previous = mesh;
            mesh = result.value();
            if (previous == null || nearX == Integer.MIN_VALUE || !mesh.sameNearby(previous, nearX, nearY, nearZ)) nearX = Integer.MIN_VALUE;
            if (mesh.source != source) update(source);
        }
        if (mesh == null) return null;
        int bx = ox + Math.round(x), by = oy + Math.round(y), bz = oz + Math.round(z);
        if (Math.abs((long) nearX - bx) <= 2 && Math.abs(nearY - by) <= 2 && Math.abs(nearZ - bz) <= 2) return null;
        nearX = bx;
        nearY = by;
        nearZ = bz;
        return mesh.nearby(bx, by, bz);
    }

    private State state(int x, int y, int z) {
        var section = source.section(x >> 4, y >> 4, z >> 4);
        return section == null ? null : section.state(index(x, y, z));
    }

    @Override public int sample(int localX, int localY, int localZ) {
        int x = localX + ox, y = localY + oy, z = localZ + oz;
        var section = source.section(x >> 4, y >> 4, z >> 4);
        if (section == null) return UNKNOWN;
        int i = index(x, y, z);
        return section.state(i).opaque() ? BLOCKED : section.light(i);
    }

    Block exposed(int x, int y, int z, int face, int light) {
        var section = source.section(x >> 4, y >> 4, z >> 4);
        if (section == null) return null;
        int cell = index(x, y, z);
        State state = section.state(cell);
        if (state.air() || !state.solid() || !state.collision() || state.name().equals("minecraft:barrier")) return null;
        return new Block(x, y, z, state.name(), section.biome(cell), face, light);
    }

    boolean solid(int x, int y, int z) {
        State state = state(x + ox, y + oy, z + oz);
        return state != null && state.solid() && state.collision();
    }

    void environment(MinecraftScene scene, double x, double y, double z) {
        int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
        int light = sample(bx, by, bz);
        if (light >= 0) {
            boolean enclosed = light < 16 && sample(bx + 2, by, bz) < 16 && sample(bx - 2, by, bz) < 16
                    && sample(bx, by, bz + 2) < 16 && sample(bx, by, bz - 2) < 16;
            scene.sky(source.sky() && !enclosed);
        }
        State eye = state(bx + ox, by + oy, bz + oz);
        String fluid = eye == null ? null : MinecraftFluid.medium(eye.name());
        if (fluid != null && y - by >= MinecraftFluid.height(eye.name())) {
            State above = state(bx + ox, by + oy + 1, bz + oz);
            if (above == null || !fluid.equals(MinecraftFluid.medium(above.name()))) fluid = null;
        }
        scene.eyeFluid(fluid == null ? Fluid.NONE : fluid.equals("minecraft:lava") ? Fluid.LAVA : Fluid.WATER);
    }

    float clearance(float x, float y, float z, float yaw, float pitch, float desired) {
        double heading = Math.toRadians(yaw), tilt = Math.toRadians(pitch);
        double dx = -Math.sin(heading) * Math.cos(tilt), dy = Math.sin(tilt), dz = Math.cos(heading) * Math.cos(tilt);
        double hit = desired + .25;
        for (int corner = 0; corner < 8; corner++) {
            double sx = ox + (double) x + ((corner & 1) == 0 ? -.1 : .1);
            double sy = oy + (double) y + ((corner & 2) == 0 ? -.1 : .1);
            double sz = oz + (double) z + ((corner & 4) == 0 ? -.1 : .1);
            hit = Math.min(hit, trace(sx, sy, sz, dx, dy, dz, hit, null));
        }
        return hit >= desired + .05 ? PlayerSceneView.MAX_DISTANCE : (float) Math.max(.102, hit - .05);
    }

    Target target(double x, double y, double z, float yaw, float pitch, Target fallback, PlayerBlockPreview edits) {
        if (source.reach() <= 0) return null;
        double heading = Math.toRadians(yaw), tilt = Math.toRadians(pitch);
        double dx = Math.sin(heading) * Math.cos(tilt), dy = -Math.sin(tilt), dz = -Math.cos(heading) * Math.cos(tilt);
        double distance = trace(ox + x, oy + y, oz + z, dx, dy, dz, source.reach(), edits);
        if (!Double.isFinite(distance)) return null;
        if (fallback != null && Math.floor(fallback.x() + fallback.width() / 2) == hitX && Math.floor(fallback.y() + fallback.height() / 2) == hitY
                && Math.floor(fallback.z() + fallback.depth() / 2) == hitZ) return fallback;
        State cell = state(hitX, hitY, hitZ);
        if (cell == null || !cell.solid() && !PlayerBlockPreview.cube(cell.name())) return null;
        return new Target(hitX, hitY, hitZ, 1, 1, 1);
    }

    private double trace(double x, double y, double z, double dx, double dy, double dz, double far, PlayerBlockPreview edits) {
        int bx = (int) Math.floor(x), by = (int) Math.floor(y), bz = (int) Math.floor(z);
        int sx = dx > 0 ? 1 : -1, sy = dy > 0 ? 1 : -1, sz = dz > 0 ? 1 : -1;
        double ix = Math.abs(1 / dx), iy = Math.abs(1 / dy), iz = Math.abs(1 / dz);
        double tx = dx == 0 ? Double.POSITIVE_INFINITY : (dx > 0 ? bx + 1 - x : x - bx) * ix;
        double ty = dy == 0 ? Double.POSITIVE_INFINITY : (dy > 0 ? by + 1 - y : y - by) * iy;
        double tz = dz == 0 ? Double.POSITIVE_INFINITY : (dz > 0 ? bz + 1 - z : z - bz) * iz;
        double near = 0;
        while (near <= far) {
            State cell = state(bx, by, bz);
            if (cell == null) return Double.POSITIVE_INFINITY;
            if (!cell.air() && MinecraftFluid.id(cell.name()) == null && (edits == null ? cell.collision() : !edits.removed(bx, by, bz))) {
                hitX = bx;
                hitY = by;
                hitZ = bz;
                return near;
            }
            if (tx <= ty && tx <= tz) {
                near = tx;
                tx += ix;
                bx += sx;
            } else if (ty <= tz) {
                near = ty;
                ty += iy;
                by += sy;
            } else {
                near = tz;
                tz += iz;
                bz += sz;
            }
        }
        return Double.POSITIVE_INFINITY;
    }
}
