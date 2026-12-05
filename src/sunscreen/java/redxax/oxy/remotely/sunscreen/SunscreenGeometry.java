package redxax.oxy.remotely.sunscreen;

import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Clip;
import redxax.oxy.remotely.sunscreen.api.SunscreenMesh;
import redxax.oxy.remotely.sunscreen.api.SunscreenMesh.Batch;
import redxax.oxy.remotely.sunscreen.api.SunscreenMesh.Orbit;
import redxax.oxy.remotely.sunscreen.api.SunscreenMesh.State;
import redxax.oxy.remotely.sunscreen.api.SunscreenMesh.Texture;
import redxax.oxy.remotely.sunscreen.api.SunscreenMesh.Vertex;
import redxax.restudio.Remodel.graphics.ModelCommand;
import redxax.restudio.Remodel.graphics.ModelCommand.Draw;
import redxax.restudio.Remodel.graphics.ModelCommand.Material;
import redxax.restudio.Remodel.graphics.ModelCommand.Mesh;
import redxax.restudio.Remodel.graphics.ModelCommand.Rect;
import redxax.restudio.Remodel.graphics.ModelCommand.Vector;
import redxax.restudio.Remodel.graphics.ModelFrame;
import redxax.restudio.Remodel.graphics.ModelInstances;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

import static redxax.restudio.Remodel.graphics.GL11.*;

final class SunscreenGeometry {
    private final SunscreenAssets assets;
    private final LinkedHashMap<Long, Projected> projections = new LinkedHashMap<>(32, .75f, true);
    private int retainedPoints;

    private record Projected(Matrix4f model, Matrix4f projection, Matrix4f uv, Material material, Texture texture, Point[] points) {
        boolean matches(Pipeline pipe, Texture current) {
            return model.equals(pipe.model) && projection.equals(pipe.projection) && uv.equals(pipe.transform)
                    && material.equals(pipe.mat) && Objects.equals(texture, current);
        }
    }

    SunscreenGeometry(SunscreenAssets assets) { this.assets = assets; }

    void submit(ModelFrame frame, float x, float y, float width, float height, SunscreenModels.Orbit orbit, Consumer<SunscreenMesh> target) {
        Output output = new Output(frame, new Clip(x, y, x + width, y + height), orbit, target);
        for (ModelCommand command : frame.commands()) {
            if (command instanceof ModelCommand.Clear clear && clear.depthWrite() && (clear.mask() & GL_DEPTH_BUFFER_BIT) != 0) output.flush();
            else if (command instanceof Draw draw) draw(output, draw);
        }
        output.flush();
    }

    private void draw(Output out, Draw draw) {
        Material material = draw.material();
        Rect viewport = draw.viewport();
        Clip clip = material.enabled().contains(GL_SCISSOR_TEST) ? out.clip(draw.scissor()) : out.full;
        if (clip.right() <= clip.left() || clip.bottom() <= clip.top() || viewport.width() == 0 || viewport.height() == 0) return;
        boolean instances = material.textureEnvironment() == ModelInstances.MATERIAL;
        boolean blend = material.enabled().contains(GL_BLEND);
        boolean depth = material.enabled().contains(GL_DEPTH_TEST);
        State state = new State(depth ? material.depthFunction() : 519, depth && material.depthWrite(),
                instances ? GL_GREATER : material.enabled().contains(GL_ALPHA_TEST) ? material.alphaFunction() : 519,
                instances ? 0.1f : material.alphaReference(), blend ? material.sourceBlend() : GL_ONE,
                blend ? material.destinationBlend() : GL_ZERO, blend ? material.sourceAlphaBlend() : GL_ONE, blend ? material.destinationAlphaBlend() : GL_ZERO);
        Texture texture = null;
        if (!instances && material.enabled().contains(GL_TEXTURE_2D) && draw.texture() != null) {
            var captured = draw.texture();
            var sampler = material.sampler();
            texture = texture(assets.texture(captured, 0, 0, captured.width(), captured.height()), sampler.magFilter() == GL_LINEAR,
                    sampler.wrapS() == GL_REPEAT, sampler.wrapT() == GL_REPEAT, false);
        }
        Mesh mesh = draw.mesh();
        Pipeline pipe = new Pipeline(out, draw, state, clip);
        Point[] points = points(draw, pipe, texture, instances);
        switch (mesh.primitive()) {
            case Mesh.TRIANGLES -> { for (int i = 2; i < points.length; i += 3) pipe.triangle(points[i - 2], points[i - 1], points[i]); }
            case Mesh.TRIANGLE_STRIP -> { for (int i = 2; i < points.length; i++) pipe.triangle(points[i - 2 + (i & 1)], points[i - 1 - (i & 1)], points[i]); }
            case Mesh.TRIANGLE_FAN -> { for (int i = 2; i < points.length; i++) pipe.triangle(points[0], points[i - 1], points[i]); }
            case Mesh.LINES -> { for (int i = 1; i < points.length; i += 2) pipe.line(points[i - 1], points[i]); }
            case Mesh.LINE_LOOP, Mesh.LINE_STRIP -> {
                for (int i = 1; i < points.length; i++) pipe.line(points[i - 1], points[i]);
                if (mesh.primitive() == Mesh.LINE_LOOP && points.length > 1) pipe.line(points[points.length - 1], points[0]);
            }
            case Mesh.POINTS -> { for (Point point : points) pipe.point(point); }
            default -> throw new IllegalStateException("Unknown Model Primitive");
        }
    }

    private Point[] points(Draw draw, Pipeline pipe, Texture texture, boolean instances) {
        Mesh mesh = draw.mesh();
        Projected resident = instances ? null : projections.get(mesh.identity());
        if (resident != null && resident.matches(pipe, texture)) return resident.points;
        SunscreenFigures figures = instances ? new SunscreenFigures(assets, draw) : null;
        FloatBuffer source = mesh.vertices();
        Point[] points = new Point[mesh.vertexCount()];
        for (int i = 0; i < points.length; i++) {
            int offset = i * Mesh.STRIDE;
            Source value = figures == null ? pipe.read(source, offset, texture) : figures.read(source, offset, pipe.model);
            if (value != null) points[i] = pipe.project(value);
        }
        if (!instances && points.length <= 32768) {
            if (resident != null) retainedPoints -= resident.points.length;
            projections.put(mesh.identity(), new Projected(pipe.model, pipe.projection, pipe.transform, pipe.mat, texture, points));
            retainedPoints += points.length;
            while (projections.size() > 256 || retainedPoints > 32768) retainedPoints -= projections.pollFirstEntry().getValue().points.length;
        }
        return points;
    }

    static Texture texture(SunscreenAssets.Region region, boolean linear, boolean repeatU, boolean repeatV, boolean mask) {
        return new Texture(region.page(), region.x(), region.y(), region.width(), region.height(), linear, repeatU, repeatV, mask);
    }

    record Source(float x, float y, float z, float u, float v, int front, int back, int emission, Texture texture) { }

    private record Point(Vector4f pos, float u, float v, int front, int back, int emission, Texture texture, int outside) {
        static Point of(Vector4f pos, float u, float v, int front, int back, int emission, Texture texture) {
            int mask = 0;
            for (int plane = 0; plane < 6; plane++) if (plane(pos, plane) < 0) mask |= 1 << plane;
            return new Point(pos, u, v, front, back, emission, texture, mask);
        }
        Point lerp(Point b, float t) {
            return of(pos.lerp(b.pos, t, new Vector4f()), u + (b.u - u) * t, v + (b.v - v) * t,
                    mix(front, b.front, t), mix(back, b.back, t), mix(emission, b.emission, t), texture);
        }
        static float plane(Vector4f p, int plane) {
            return switch (plane) {
                case 0 -> p.w + p.x;
                case 1 -> p.w - p.x;
                case 2 -> p.w + p.y;
                case 3 -> p.w - p.y;
                case 4 -> p.w + p.z;
                default -> p.w - p.z;
            };
        }
    }

    private static final class Pipeline {
        private final Output out;
        private final State state;
        private final Clip clip;
        private final Rect viewport;
        private final Material mat;
        private final Matrix4f model, projection, transform;
        private final Matrix3f normals;
        private final boolean lighting, normalize, cull;
        private final Orbit orbit;

        Pipeline(Output out, Draw draw, State state, Clip clip) {
            this.out = out;
            this.state = state;
            this.clip = clip;
            viewport = draw.viewport();
            mat = draw.material();
            model = matrix(draw.model());
            projection = matrix(draw.projection());
            transform = matrix(draw.textureMatrix());
            lighting = mat.enabled().contains(GL_LIGHTING);
            normalize = mat.enabled().contains(GL_NORMALIZE);
            cull = mat.enabled().contains(GL_CULL_FACE);
            normals = lighting ? model.normal(new Matrix3f()) : null;
            SunscreenModels.Orbit control = out.control;
            orbit = control != null && control.available() && projection.m23() == -1 && projection.m33() == 0
                    ? new Orbit(out.full.left() + (viewport.x() + viewport.width() * .5f) * out.scaleX,
                            out.full.bottom() - (viewport.y() + viewport.height() * .5f) * out.scaleY,
                            viewport.width() * .5f * projection.m00() * out.scaleX, viewport.height() * .5f * projection.m11() * out.scaleY,
                            control.anchorX, control.anchorY, control.distance(), projection.m22(), projection.m32(), cull)
                    : null;
        }

        private static Matrix4f matrix(ModelCommand.Matrix matrix) {
            return new Matrix4f(matrix.get(0, 0), matrix.get(0, 1), matrix.get(0, 2), matrix.get(0, 3),
                    matrix.get(1, 0), matrix.get(1, 1), matrix.get(1, 2), matrix.get(1, 3),
                    matrix.get(2, 0), matrix.get(2, 1), matrix.get(2, 2), matrix.get(2, 3),
                    matrix.get(3, 0), matrix.get(3, 1), matrix.get(3, 2), matrix.get(3, 3));
        }

        Source read(FloatBuffer data, int offset, Texture texture) {
            int inherited = (int) data.get(offset + Mesh.INHERIT);
            float x = data.get(offset), y = data.get(offset + 1), z = data.get(offset + 2);
            boolean constColor = (inherited & Mesh.INHERIT_COLOR) != 0, constUv = (inherited & Mesh.INHERIT_TEXCOORD) != 0;
            Vector color = constColor ? mat.color() : new Vector(data.get(offset + 8), data.get(offset + 9), data.get(offset + 10), data.get(offset + 11));
            int front = argb(color.x(), color.y(), color.z(), color.w()), back = front;
            if (lighting) {
                boolean constant = (inherited & Mesh.INHERIT_NORMAL) != 0;
                Vector3f normal = constant ? new Vector3f(mat.normal().x(), mat.normal().y(), mat.normal().z()) :
                        new Vector3f(data.get(offset + 3), data.get(offset + 4), data.get(offset + 5));
                normals.transform(normal);
                if (normalize && normal.lengthSquared() > 0) normal.normalize();
                Vector3f eye = model.transformPosition(x, y, z, new Vector3f());
                front = shade(normal, eye, color, true);
                back = mat.twoSide() ? shade(normal.negate(), eye, color, false) : front;
            }
            if (texture != null && mat.textureEnvironment() == 7681) { front = -1; back = -1; }
            float u = constUv ? mat.texCoord().x() : data.get(offset + 6);
            float v = constUv ? mat.texCoord().y() : data.get(offset + 7);
            return new Source(x, y, z, transform.m00() * u + transform.m10() * v + transform.m30(),
                    transform.m01() * u + transform.m11() * v + transform.m31(), front, back, 0, texture);
        }

        int shade(Vector3f n, Vector3f eye, Vector color, boolean front) {
            var surface = mat.surface();
            boolean track = mat.enabled().contains(GL_COLOR_MATERIAL) && (mat.colorFace() == GL_FRONT_AND_BACK || mat.colorFace() == (front ? 1028 : 1029));
            int mode = track ? mat.colorMode() : 0;
            Vector a = mode == GL_AMBIENT || mode == GL_AMBIENT_AND_DIFFUSE ? color : surface.ambient();
            Vector d = mode == GL_DIFFUSE || mode == GL_AMBIENT_AND_DIFFUSE ? color : surface.diffuse();
            Vector s = mode == GL_SPECULAR ? color : surface.specular();
            Vector e = mode == GL_EMISSION ? color : surface.emission();
            float red = e.x() + a.x() * mat.ambient().x(), green = e.y() + a.y() * mat.ambient().y(), blue = e.z() + a.z() * mat.ambient().z();
            Vector3f viewer = mat.localViewer() && eye.lengthSquared() > 0 ? new Vector3f(eye).negate().normalize() : new Vector3f(0, 0, 1);
            for (var light : mat.lights()) {
                if (!light.enabled()) continue;
                Vector p = light.position();
                Vector3f dir = new Vector3f(p.x(), p.y(), p.z());
                if (p.w() != 0) dir.div(p.w()).sub(eye);
                if (dir.lengthSquared() > 0) dir.normalize();
                float diffuse = Math.max(0, n.dot(dir));
                dir.add(viewer);
                float shine = diffuse > 0 && dir.lengthSquared() > 0 ? (float) Math.pow(Math.max(0, n.dot(dir.normalize())), surface.shininess()) : 0;
                red += a.x() * light.ambient().x() + diffuse * d.x() * light.diffuse().x() + shine * s.x() * light.specular().x();
                green += a.y() * light.ambient().y() + diffuse * d.y() * light.diffuse().y() + shine * s.y() * light.specular().y();
                blue += a.z() * light.ambient().z() + diffuse * d.z() * light.diffuse().z() + shine * s.z() * light.specular().z();
            }
            return argb(red, green, blue, d.w());
        }

        Point project(Source src) {
            Vector4f position = new Vector4f(src.x, src.y, src.z, 1);
            model.transform(position);
            projection.transform(position);
            return Point.of(position, src.u, src.v, src.front, src.back, src.emission, src.texture);
        }

        Vertex vertex(Point p, boolean front) {
            float inverse = 1 / p.pos.w;
            return new Vertex(out.full.left() + (viewport.x() + (p.pos.x * inverse + 1) * viewport.width() * .5f) * out.scaleX,
                    out.full.bottom() - (viewport.y() + (p.pos.y * inverse + 1) * viewport.height() * .5f) * out.scaleY,
                    Math.clamp((p.pos.z * inverse + 1) * .5f, 0, 1), inverse, p.u, p.v, front ? p.front : p.back, p.emission);
        }

        void triangle(Point a, Point b, Point c) {
            if (orbit != null && a != null && b != null && c != null && Math.min(a.pos.w, Math.min(b.pos.w, c.pos.w)) > 0) {
                emit(a, b, c);
                return;
            }
            if (a == null || b == null || c == null || (a.outside & b.outside & c.outside) != 0) return;
            int mask = a.outside | b.outside | c.outside;
            if (mask == 0) { emit(a, b, c); return; }
            List<Point> polygon = List.of(a, b, c);
            for (int plane = 0; plane < 6 && !polygon.isEmpty(); plane++) {
                if ((mask & 1 << plane) == 0) continue;
                List<Point> clipped = new ArrayList<>(polygon.size()+1);
                Point previous = polygon.getLast();
                float before = Point.plane(previous.pos, plane);
                for (Point current : polygon) {
                    float distance = Point.plane(current.pos, plane);
                    if ((distance < 0) != (before < 0)) clipped.add(previous.lerp(current, before / (before - distance)));
                    if (distance >= 0) clipped.add(current);
                    previous = current;
                    before = distance;
                }
                polygon = clipped;
            }
            for (int i = 2; i < polygon.size(); i++) emit(polygon.getFirst(), polygon.get(i - 1), polygon.get(i));
        }

        void emit(Point a, Point b, Point c) {
            if (a.pos.w <= 0 || b.pos.w <= 0 || c.pos.w <= 0) return;
            Vertex va = vertex(a, true), vb = vertex(b, true), vc = vertex(c, true);
            float area = (vb.x() - va.x()) * (vc.y() - va.y()) - (vb.y() - va.y()) * (vc.x() - va.x());
            if (orbit == null && (area == 0 || area > 0 && cull)) return;
            if (area > 0 && mat.twoSide()) { va = vertex(a, false); vb = vertex(b, false); vc = vertex(c, false); }
            out.triangle(va, vb, vc, clip, a.texture, state, orbit);
        }

        void line(Point a, Point b) {
            if (a == null || b == null || (a.outside & b.outside) != 0) return;
            for (int plane = 0; plane < 6; plane++) {
                float da = Point.plane(a.pos, plane), db = Point.plane(b.pos, plane);
                if (da < 0 && db < 0) return;
                if (da < 0) a = a.lerp(b, da / (da - db));
                else if (db < 0) b = a.lerp(b, da / (da - db));
            }
            if (a.pos.w <= 0 || b.pos.w <= 0) return;
            Vertex va = vertex(a, true), vb = vertex(b, true);
            float dx = vb.x() - va.x(), dy = vb.y() - va.y(), len = (float) Math.hypot(dx, dy);
            if (len <= 0) { point(a); return; }
            float x = -dy / (2 * len), y = dx / (2 * len);
            Vertex a1 = offset(va, x, y), a2 = offset(va, -x, -y), b1 = offset(vb, x, y), b2 = offset(vb, -x, -y);
            out.triangle(a1, a2, b2, clip, a.texture, state, null);
            out.triangle(a1, b2, b1, clip, a.texture, state, null);
        }

        void point(Point p) {
            if (p == null || p.outside != 0 || p.pos.w <= 0) return;
            Vertex v = vertex(p, true), a = offset(v, -.5f, -.5f), b = offset(v, .5f, -.5f), c = offset(v, .5f, .5f), d = offset(v, -.5f, .5f);
            out.triangle(a, b, c, clip, p.texture, state, null);
            out.triangle(a, c, d, clip, p.texture, state, null);
        }

        static Vertex offset(Vertex v, float x, float y) {
            return new Vertex(v.x() + x, v.y() + y, v.depth(), v.inverseW(), v.u(), v.v(), v.color(), v.emission());
        }
    }

    static int argb(float r, float g, float b, float a) { return channel(a) << 24 | channel(r) << 16 | channel(g) << 8 | channel(b); }
    private static int channel(float value) { return Math.clamp(Math.round(value * 255), 0, 255); }
    private static int mix(int a, int b, float t) {
        int result = 0;
        for (int shift = 0; shift < 32; shift += 8) {
            int first = a >>> shift & 255, second = b >>> shift & 255;
            result |= Math.round(first + (second - first) * t) << shift;
        }
        return result;
    }

    private static final class Output {
        private final Clip full;
        private final float scaleX, scaleY;
        private final SunscreenModels.Orbit control;
        private final Consumer<SunscreenMesh> target;
        private final List<Batch> batches = new ArrayList<>();
        private final Map<Vertex, Integer> lookup = new HashMap<>();
        private final List<Vertex> vertices = new ArrayList<>();
        private final List<Integer> indices = new ArrayList<>();
        private Clip clip;
        private Texture texture;
        private State state;
        private Orbit orbit;

        Output(ModelFrame frame, Clip full, SunscreenModels.Orbit control, Consumer<SunscreenMesh> target) {
            this.full = full;
            this.target = target;
            this.control = control;
            scaleX = (full.right() - full.left()) / frame.viewport().width();
            scaleY = (full.bottom() - full.top()) / frame.viewport().height();
        }
        Clip clip(Rect r) {
            return new Clip(full.left() + r.x() * scaleX, full.bottom() - (r.y() + r.height()) * scaleY,
                    full.left() + (r.x() + r.width()) * scaleX, full.bottom() - r.y() * scaleY);
        }
        void triangle(Vertex a, Vertex b, Vertex c, Clip nextClip, Texture nextTexture, State nextState, Orbit nextOrbit) {
            if (!nextClip.equals(clip) || !Objects.equals(nextTexture, texture) || !nextState.equals(state) || !Objects.equals(nextOrbit, orbit)) {
                seal();
                clip = nextClip;
                texture = nextTexture;
                state = nextState;
                orbit = nextOrbit;
            }
            add(a); add(b); add(c);
        }
        void add(Vertex v) {
            Integer id = lookup.get(v);
            if (id == null) { id = vertices.size(); vertices.add(v); lookup.put(v, id); }
            indices.add(id);
        }
        void seal() {
            if (indices.isEmpty()) return;
            batches.add(new Batch(vertices, indices, clip, texture, state, orbit));
            lookup.clear(); vertices.clear(); indices.clear();
        }
        void flush() {
            seal();
            if (batches.isEmpty()) return;
            target.accept(new SunscreenMesh(full, batches));
            batches.clear();
        }
    }
}
