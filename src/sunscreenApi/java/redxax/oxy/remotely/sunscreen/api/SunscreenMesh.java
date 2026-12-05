package redxax.oxy.remotely.sunscreen.api;

import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Clip;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Geometry;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Op;

import java.util.ArrayList;
import java.util.List;

public record SunscreenMesh(Clip clip, List<Batch> batches, float opacity) implements Op {
    public SunscreenMesh { batches = List.copyOf(batches); }
    public SunscreenMesh(Clip clip, List<Batch> batches) { this(clip, batches, 1); }

    public record Batch(List<Vertex> vertices, List<Integer> indices, Clip clip, Texture texture, State state, Orbit orbit) {
        public Batch {
            vertices = List.copyOf(vertices);
            indices = List.copyOf(indices);
        }
        public Batch(List<Vertex> vertices, List<Integer> indices, Clip clip, Texture texture, State state) {
            this(vertices, indices, clip, texture, state, null);
        }
    }

    public record Orbit(float centerX, float centerY, float focalX, float focalY, float anchorX, float anchorY, float distance,
                        float depthScale, float depthOffset, boolean cull) {
        Orbit placed(Geometry pose) {
            if (pose.edgeXY() != 0 || pose.edgeYX() != 0 || pose.edgeXX() <= 0 || pose.edgeYY() <= 0) return null;
            return new Orbit(pose.x() + pose.edgeXX() * centerX, pose.y() + pose.edgeYY() * centerY,
                    pose.edgeXX() * focalX, pose.edgeYY() * focalY, pose.x() + pose.edgeXX() * anchorX, pose.y() + pose.edgeYY() * anchorY,
                    distance, depthScale, depthOffset, cull);
        }
    }

    public record Vertex(float x, float y, float depth, float inverseW, float u, float v, int color, int emission) {
        public Vertex(float x, float y, float depth, float inverseW, float u, float v, int color) { this(x, y, depth, inverseW, u, v, color, 0); }
    }
    public record Texture(int page, int x, int y, int width, int height, boolean linear, boolean repeatU, boolean repeatV, boolean mask) {
        public Texture(int page, int x, int y, int width, int height, boolean linear, boolean repeatU, boolean repeatV) {
            this(page, x, y, width, height, linear, repeatU, repeatV, false);
        }
    }
    public record State(int depthFunction, boolean depthWrite, int alphaFunction, float alphaReference,
                        int sourceBlend, int destBlend, int sourceAlphaBlend, int destAlphaBlend) { }

    public SunscreenMesh placed(Geometry pose, Clip bounds, float parentOpacity) {
        Clip outer = place(clip, pose, bounds);
        float alpha = Math.clamp(opacity * parentOpacity, 0, 1);
        if (pose.x() == 0 && pose.y() == 0 && pose.edgeXX() == 1 && pose.edgeYY() == 1
                && pose.edgeXY() == 0 && pose.edgeYX() == 0) return new SunscreenMesh(outer, batches, alpha);
        List<Batch> placed = new ArrayList<>(batches.size());
        for (Batch batch : batches) {
            List<Vertex> vertices = new ArrayList<>(batch.vertices.size());
            for (Vertex v : batch.vertices) {
                vertices.add(new Vertex(pose.x() + pose.edgeXX() * v.x + pose.edgeYX() * v.y,
                        pose.y() + pose.edgeXY() * v.x + pose.edgeYY() * v.y, v.depth, v.inverseW,
                        v.u, v.v, v.color, v.emission));
            }
            placed.add(new Batch(vertices, batch.indices, place(batch.clip, pose, outer), batch.texture, batch.state,
                    batch.orbit == null ? null : batch.orbit.placed(pose)));
        }
        return new SunscreenMesh(outer, placed, alpha);
    }

    private static Clip place(Clip clip, Geometry g, Clip bounds) {
        float x = g.x() + g.edgeXX() * clip.left() + g.edgeYX() * clip.top();
        float y = g.y() + g.edgeXY() * clip.left() + g.edgeYY() * clip.top();
        float w = clip.right() - clip.left(), h = clip.bottom() - clip.top();
        return new Clip(Math.max(bounds.left(), x + Math.min(0, g.edgeXX() * w) + Math.min(0, g.edgeYX() * h)),
                Math.max(bounds.top(), y + Math.min(0, g.edgeXY() * w) + Math.min(0, g.edgeYY() * h)),
                Math.min(bounds.right(), x + Math.max(0, g.edgeXX() * w) + Math.max(0, g.edgeYX() * h)),
                Math.min(bounds.bottom(), y + Math.max(0, g.edgeXY() * w) + Math.max(0, g.edgeYY() * h)));
    }
}
