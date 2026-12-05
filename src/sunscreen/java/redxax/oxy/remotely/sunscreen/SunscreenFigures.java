package redxax.oxy.remotely.sunscreen;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import redxax.oxy.remotely.sunscreen.SunscreenGeometry.Source;
import redxax.oxy.remotely.sunscreen.api.SunscreenMesh.Texture;
import redxax.restudio.Remodel.graphics.ModelCommand;
import redxax.restudio.Remodel.graphics.ModelCommand.Draw;
import redxax.restudio.Remodel.graphics.ModelCommand.Matrix;
import redxax.restudio.Remodel.graphics.ModelInstances;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.Map;

final class SunscreenFigures {
    private final SunscreenAssets assets;
    private final ModelCommand.Texture atlas;
    private final Matrix placement;
    private final ByteBuffer pixels;
    private final Map<Integer, Texture> tiles = new HashMap<>();

    SunscreenFigures(SunscreenAssets assets, Draw draw) {
        this.assets = assets;
        atlas = draw.texture();
        pixels = atlas.pixels();
        placement = draw.textureMatrix();
    }

    Source read(FloatBuffer mesh, int offset, Matrix4f model) {
        int address = (int) mesh.get(offset + 6);
        boolean item = address >= 64;
        int row = (int) (mesh.get(offset + 7) * ModelInstances.ROWS) + (int) placement.get(3, 1);
        if (item) row = byteAt(row * 4) * 256 + byteAt(row * 4 + 1);
        int start = row * ModelInstances.ROW_BYTES, body = start + 12;
        int layer = item ? 0 : address / 8, part = item ? 2 + (address & 1) : address & 7;
        int tile = layer > 0 && layer < 5 ? body + 4 * layer : body;
        int side = item ? 64 : byteAt(tile + 2) * 8;
        if (side == 0 || byteAt(body + 2) == 0 || layer >= 5 && side < 64 || byteAt(start + 3) == 0) return null;
        int tileX = item ? (int) placement.get(2, 0) * 8 : byteAt(tile) * 8;
        int tileY = item ? (int) placement.get(2, 1) * 8 : byteAt(tile + 1) * 8;
        int flags = byteAt(body + 3), scaleCode = byteAt(start + 3);
        float scale = Math.scalb(1 + (scaleCode & 15) / 16f, (scaleCode >> 4) - 8);
        float cos = (byteAt(start + 7) - 128) / 127f, sin = (byteAt(start + 11) - 128) / 127f;
        Vector3f p = new Vector3f(mesh.get(offset), mesh.get(offset + 1), mesh.get(offset + 2));
        boolean arm = part == 2 || part == 3;
        if ((flags & 1) != 0 && arm) {
            if (item) p.x += part == 2 ? .028125f : -.028125f;
            else p.x = Math.signum(p.x) * (.225f + (Math.abs(p.x) - .225f) * .75f);
        }
        if (layer > 0) {
            float inflate = layer > 4 ? (part == 0 ? .5f : .25f) : layer == 4 ? .9f : layer == 3 ? .45f : 1;
            float cx = (part == 2 ? -6 : part == 3 ? 6 : part == 4 ? -2 : part == 5 ? 2 : 0) * .05625f;
            float cy = (part == 0 ? 28 : part < 4 ? 18 : 6) * .05625f;
            p.add(Math.signum(p.x - cx) * inflate * .05625f, Math.signum(p.y - cy) * inflate * .05625f, Math.signum(p.z) * inflate * .05625f);
        }
        float flag = mesh.get(offset + 10);
        Vector3f n = normal(item, address, flag);
        if (arm) {
            float phase = byteAt(start + 27) >> 1;
            float time = placement.get(2, 3) < 0 ? 0 : placement.get(2, 3) + 11 * phase;
            float hand = part == 2 ? 1 : -1;
            boolean held = (flags & (part == 2 ? 32 : 64)) != 0;
            float pitch = (held ? -.314159f * placement.get(1, 2) : 0) + (float) Math.sin(time * .067f) * .05f * hand;
            float roll = ((float) Math.cos(time * .09f) + 1) * .05f * hand;
            float shoulder = part == 2 ? -.28125f : .28125f;
            p.sub(0, 1.2375f, 0).rotateX(pitch).sub(shoulder, 0, 0).rotateZ(roll).add(shoulder, 1.2375f, 0);
            n.rotateX(pitch).rotateZ(roll);
        }
        if (part == 0) {
            float yaw = (float) Math.toRadians((64 - (byteAt(start + 19) >> 1)) * 2), pitch = (float) Math.toRadians((byteAt(start + 23) >> 1) - 64);
            p.sub(0, 1.35f, 0).rotateX(pitch).add(0, 1.35f, 0).rotateY(yaw);
            n.rotateX(pitch).rotateY(yaw);
        }
        float x = coordinate(start) + (cos * p.x + sin * p.z) * scale;
        float y = coordinate(start + 4) + p.y * scale;
        float z = coordinate(start + 8) + (cos * p.z - sin * p.x) * scale;
        float u = mesh.get(offset + 8), v = mesh.get(offset + 9);
        if (item) { u = Math.clamp(u, .25f / 64, 63.75f / 64); v = Math.clamp(v, .25f / 64, 63.75f / 64); }
        boolean mask = placement.get(0, 3) > .5f;
        int id = tileX << 20 | tileY << 8 | side;
        Texture texture = tiles.computeIfAbsent(id, key -> SunscreenGeometry.texture(assets.texture(atlas, tileX, tileY, side, side), false, false, false, mask));
        float r = placement.get(3, 0), g = placement.get(2, 2), b = placement.get(3, 2);
        int emission = 0;
        if (!mask) {
            model.transformDirection(cos * n.x + sin * n.z, n.y, cos * n.z - sin * n.x, n).normalize();
            float diffuse = Math.max(0, (.2f * n.x + n.y + n.z) / (float) Math.sqrt(2.04))
                    + Math.max(0, (-.2f * n.x + n.y) / (float) Math.sqrt(1.04));
            float block = ((flags >> 1) & 15) / 15f;
            block /= 4 - 3 * block;
            float light = .4f + .6f * diffuse;
            r = (r + (1 - r) * block) * light;
            g = (g + (1 - g) * block * (.72f + .25f * block)) * light;
            b = (b + (1 - b) * block * (.43f + .42f * block)) * light;
            if (item && flag < .5f) r = g = b = 1;
            boolean shiny = item ? ((int) placement.get(1, 3) & 2) != 0 : layer > 0 && layer < 5 && (byteAt(tile + 3) & 1) != 0;
            if (shiny) emission = glint(mesh.get(offset + 8), mesh.get(offset + 9), item);
        }
        int tint = SunscreenGeometry.argb(r, g, b, placement.get(3, 3));
        return new Source(x, y, z, u, v, tint, tint, emission, texture);
    }

    private Vector3f normal(boolean item, int address, float face) {
        if (item) {
            int code = (address - 64) / 2;
            float x = (code % 64) / 31.5f - 1, y = (code / 64) / 31.5f - 1, z = 1 - Math.abs(x) - Math.abs(y);
            if (z < 0) {
                float old = x;
                x = (1 - Math.abs(y)) * (x < 0 ? -1 : 1);
                y = (1 - Math.abs(old)) * (y < 0 ? -1 : 1);
            }
            return new Vector3f(x, y, z);
        }
        return switch (Math.round(face * 5)) {
            case 0 -> new Vector3f(0, 0, 1);
            case 1 -> new Vector3f(0, 0, -1);
            case 2 -> new Vector3f(-1, 0, 0);
            case 3 -> new Vector3f(1, 0, 0);
            case 4 -> new Vector3f(0, 1, 0);
            default -> new Vector3f(0, -1, 0);
        };
    }

    private int glint(float u, float v, boolean item) {
        u *= item ? .25f : .16f;
        v *= item ? .25f : .32f;
        float a = .984808f * u - .173648f * v + placement.get(0, 1), b = .173648f * u + .984808f * v + placement.get(0, 2);
        int x = (item ? (int) (placement.get(1, 3) / 4) : 0) + (int) ((a - Math.floor(a)) * 64);
        int y = (int) placement.get(1, 0) + (int) ((b - Math.floor(b)) * 64);
        int offset = (y * atlas.width() + x) * 4;
        if (byteAt(offset + 3) < 26) return 0;
        float r = byteAt(offset) / 255f, g = byteAt(offset + 1) / 255f, blue = byteAt(offset + 2) / 255f;
        return SunscreenGeometry.argb(r * r * .5625f, g * g * .5625f, blue * blue * .5625f, 0);
    }

    private float coordinate(int offset) {
        return Float.intBitsToFloat(byteAt(offset) << 24 | byteAt(offset + 1) << 16 | byteAt(offset + 2) << 8);
    }

    private int byteAt(int index) { return pixels.get(index) & 255; }
}
