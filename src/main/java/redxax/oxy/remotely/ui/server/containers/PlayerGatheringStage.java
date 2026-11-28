package redxax.oxy.remotely.ui.server.containers;

import redxax.restudio.Remodel.minecraft.MinecraftFigures;
import redxax.restudio.Remodel.minecraft.MinecraftScene;
import restudio.rescreen.config.Config;
import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.theme.ThemeColor;
import restudio.rescreen.theme.ThemeManager;

import java.util.ArrayList;
import java.util.List;

final class PlayerGatheringStage {
    record FloorPoint(float x, float z) { }
    record FloorBounds(float minX, float minZ, float maxX, float maxZ) { }
    private record ScreenBounds(float left, float top, float right, float bottom) {
        float coveredBy(ScreenBounds box) {
            float area = (right - left) * (bottom - top);
            float width = Math.max(0, Math.min(right, box.right) - Math.max(left, box.left));
            float height = Math.max(0, Math.min(bottom, box.bottom) - Math.max(top, box.top));
            return area > 0 ? width * height / area : 0;
        }
    }
    private record ViewAngles(float yaw, float pitch, boolean fixed) {
        float yaw(float amount) { return fixed ? yaw : yaw * amount; }
        float pitch(float amount) { return fixed ? pitch : pitch * amount + 57 * (1 - amount); }
    }
    private record ZoomAnchor(float u, float v, FloorPoint floor) { }

    private static final float FOV = 48;
    private static final float VIEW_SPAN = 2 * (float) Math.tan(Math.toRadians(FOV / 2));
    private static final float MIN_DISTANCE = 2.6f;
    private static final float START_DISTANCE = 8;
    private static final float DEFAULT_PITCH = 26;
    private static final float FRAME_MARGIN = .12f;
    private static final float PORTRAIT_MARGIN = .17f;
    private static final float PORTRAIT_PITCH = 14;
    private static final int[] PORTRAIT_TURNS = {0, -16, 16, -31, 31, -46, 46, -59, 59};
    private static final int[] PORTRAIT_PITCHES = {14, 21, 28, 35};

    private MinecraftScene scene = new MinecraftScene();
    private List<MinecraftFigures> figures = List.of();
    private FloorBounds bounds = new FloorBounds(0, 0, 0, 0);
    private List<FloorPoint> framePoints = List.of();
    private float targetX;
    private float targetZ;
    private float targetDistance = START_DISTANCE;
    private float targetYaw;
    private float targetPitch;
    private float targetFrameHeight;
    private float cameraX;
    private float cameraZ;
    private float distance = START_DISTANCE;
    private float tiltX;
    private float tiltY;
    private float parallax = 1;
    private float orbitYaw;
    private float orbitPitch;
    private float frameHeight;
    private ZoomAnchor zoomAnchor;
    private boolean fitted;
    private boolean portrait;
    private boolean orbiting;
    private boolean panning;
    private int width;
    private int height;

    PlayerGatheringStage() {
        scene.grid(false);
        syncCamera();
    }

    float distance() { return distance; }
    boolean focusing() {
        if (!portrait) return false;
        float tolerance = .015f * targetDistance;
        return Math.abs(distance - targetDistance) > tolerance || Math.abs(cameraX - targetX) > tolerance
                || Math.abs(cameraZ - targetZ) > tolerance || Math.abs(frameHeight - targetFrameHeight) > tolerance
                || Math.abs(orbitPitch - targetPitch) > 1 || Math.abs(turnRemaining()) > 1;
    }
    MinecraftScene.Camera camera() { return scene.camera(); }
    float perspective() { return scene.perspective(); }
    float pixelScale() { return scene.pixelScale(); }
    void figureStyles(boolean focusedEquipment, MinecraftFigures.Style first, MinecraftFigures.Style second, MinecraftFigures.Style third, MinecraftFigures.Style fourth) {
        scene.figureStyles(focusedEquipment, first, second, third, fourth);
    }

    void viewport(int width, int height) {
        if (this.width == width && this.height == height) return;
        this.width = width;
        this.height = height;
        scene.viewport(width, height);
        if (fitted && width > 0 && height > 0) fit();
    }

    void bounds(PlayerCrowdLayout layout) {
        if (layout.size() <= 32) {
            List<FloorPoint> points = new ArrayList<>(layout.size());
            for (int index = 0; index < layout.size(); index++) points.add(new FloorPoint(layout.x(index), layout.z(index)));
            framePoints = List.copyOf(points);
        } else framePoints = List.of();
        bounds(layout.minX(), layout.minZ(), layout.maxX(), layout.maxZ());
    }

    private void bounds(float minX, float minZ, float maxX, float maxZ) {
        if (bounds.minX() == minX && bounds.minZ() == minZ && bounds.maxX() == maxX && bounds.maxZ() == maxZ) return;
        bounds = new FloorBounds(minX, minZ, maxX, maxZ);
        targetPosition(targetX, targetZ);
    }

    void fit() {
        fitted = true;
        portrait = false;
        orbiting = false;
        panning = false;
        zoomAnchor = null;
        targetYaw = targetPitch = targetFrameHeight = 0;
        float x = (bounds.minX() + bounds.maxX()) * .5f, z = (bounds.minZ() + bounds.maxZ()) * .5f;
        float far = fitDistance();
        if (!framePoints.isEmpty() && width > 0 && height > 0) {
            MinecraftScene.Camera frame = framePlayers(framePoints, x, z, far, FRAME_MARGIN, new ViewAngles(-8, DEFAULT_PITCH, false));
            targetFrameHeight = frame.y() - .95f * closeAmount(frame.distance());
            targetPosition(frame.x(), frame.z());
            targetDistance = frame.distance();
        } else {
            targetPosition(x, z);
            targetDistance = far;
        }
        FrameSchedule.animate();
    }

    private MinecraftScene.Camera framePlayers(List<FloorPoint> points, float x, float z, float far, float margin, ViewAngles angles) {
        MinecraftScene framing = new MinecraftScene();
        framing.viewport(width, height);
        MinecraftScene.Camera best = frameAt(framing, points, x, z, far, angles);
        float low = MIN_DISTANCE, high = far;
        for (int step = 0; step < 11; step++) {
            float distance = (low + high) * .5f;
            MinecraftScene.Camera candidate = frameAt(framing, points, x, z, distance, angles);
            ScreenBounds box = screenBounds(framing, points);
            if (box != null && box.left() >= width * margin && box.top() >= height * margin
                    && box.right() <= width * (1 - margin) && box.bottom() <= height * (1 - margin)) {
                best = candidate;
                high = distance;
            } else low = distance;
        }
        return best;
    }

    private MinecraftScene.Camera frameAt(MinecraftScene framing, List<FloorPoint> points, float x, float z, float distance, ViewAngles angles) {
        float close = closeAmount(distance);
        framing.camera(new MinecraftScene.Camera(angles.yaw(close), angles.pitch(close), distance, x, .95f * close, z, FOV));
        framing.perspective(.28f + .60f * close);
        for (int step = 0; step < 2; step++) {
            ScreenBounds box = screenBounds(framing, points);
            if (box == null) break;
            framing.pan((width - box.left() - box.right()) * .5f, (height - box.top() - box.bottom()) * .5f);
        }
        return framing.camera();
    }

    private static ScreenBounds screenBounds(MinecraftScene framing, List<FloorPoint> points) {
        float left = Float.POSITIVE_INFINITY, top = left;
        float right = Float.NEGATIVE_INFINITY, bottom = right;
        for (FloorPoint player : points) {
            for (int corner = 0; corner < 8; corner++) {
                MinecraftScene.Point point = framing.project(player.x() + ((corner & 1) == 0 ? -.53f : .53f),
                        (corner & 2) == 0 ? 0 : 1.87f, player.z() + ((corner & 4) == 0 ? -.36f : .36f));
                if (!point.visible()) return null;
                left = Math.min(left, point.x());
                top = Math.min(top, point.y());
                right = Math.max(right, point.x());
                bottom = Math.max(bottom, point.y());
            }
        }
        return new ScreenBounds(left, top, right, bottom);
    }

    void start(float x, float z) {
        fitted = false;
        portrait = false;
        orbiting = false;
        orbitYaw = orbitPitch = 0;
        frameHeight = 0;
        move(x, z, closeDistance());
    }

    void focus(PlayerCrowdLayout layout, int index, float bodyTurn) {
        fitted = false;
        portrait = true;
        orbiting = false;
        panning = false;
        zoomAnchor = null;
        float x = layout.x(index), z = layout.z(index);
        float front = bodyTurn - layout.yaw(index);
        float aspect = Math.max(1, width) / (float) Math.max(1, height);
        float far = Math.clamp(2.5f / (VIEW_SPAN * aspect), START_DISTANCE, MinecraftScene.Camera.MAX_DISTANCE);
        List<FloorPoint> subject = List.of(new FloorPoint(x, z));
        ViewAngles straight = new ViewAngles(front, PORTRAIT_PITCH, true);
        MinecraftScene.Camera frame = framePlayers(subject, x, z, far, PORTRAIT_MARGIN, straight);
        List<FloorPoint> nearby = layout.nearby(index, frame.distance() + 1.45f);
        if (!nearby.isEmpty()) {
            ViewAngles clear = portrait(x, z, frame.distance(), front, nearby);
            if (!clear.equals(straight)) frame = framePlayers(subject, x, z, far, PORTRAIT_MARGIN, clear);
        }
        float close = closeAmount(frame.distance());
        targetPosition(frame.x(), frame.z());
        targetYaw = (frame.yaw() + 8 * close) % 360;
        targetPitch = frame.pitch() - DEFAULT_PITCH * close - 57 * (1 - close);
        targetFrameHeight = frame.y() - .95f * close;
        targetDistance = frame.distance();
        FrameSchedule.animate();
    }

    void releaseFocus() {
        if (!portrait) return;
        portrait = false;
        targetPosition(cameraX, cameraZ);
        targetDistance = distance;
        targetYaw = orbitYaw;
        targetPitch = orbitPitch;
        targetFrameHeight = frameHeight;
        FrameSchedule.animate();
    }

    private ViewAngles portrait(float x, float z, float distance, float front, List<FloorPoint> nearby) {
        MinecraftScene framing = new MinecraftScene();
        framing.viewport(width, height);
        framing.perspective(.28f + .60f * closeAmount(distance));
        ScreenBounds center = new ScreenBounds(width * .13f, height * .11f, width * .87f, height * .9f);
        ViewAngles best = new ViewAngles(front, PORTRAIT_PITCH, true);
        float bestScore = Float.POSITIVE_INFINITY;
        for (int turn : PORTRAIT_TURNS) for (int pitch : PORTRAIT_PITCHES) {
            float yaw = front + turn;
            framing.camera(new MinecraftScene.Camera(yaw, pitch, distance, x, .95f, z, FOV));
            MinecraftScene.Point subject = framing.project(x, .95f, z);
            ScreenBounds body = profileBounds(framing, x, z, .95f, .53f, 0, 1.87f);
            ScreenBounds face = profileBounds(framing, x, z, 1.65f, .31f, 1.37f, 1.89f);
            float score = Math.abs(turn) * .009f + (pitch - PORTRAIT_PITCH) * .017f;
            for (FloorPoint neighbor : nearby) {
                MinecraftScene.Point point = framing.project(neighbor.x(), .95f, neighbor.z());
                float foreground = Math.clamp((subject.depth() - point.depth() + .2f) * 2, 0, 1);
                if (point.depth() < -.55f || foreground <= 0) continue;
                ScreenBounds player = profileBounds(framing, neighbor.x(), neighbor.z(), .95f, .61f, 0, 1.96f);
                score += foreground * (face.coveredBy(player) * 5 + body.coveredBy(player) * 2 + center.coveredBy(player) * .8f);
                if (score >= bestScore) break;
            }
            if (score < bestScore) {
                bestScore = score;
                best = new ViewAngles(yaw, pitch, true);
            }
        }
        return best;
    }

    private static ScreenBounds profileBounds(MinecraftScene scene, float x, float z, float y, float radius, float low, float high) {
        MinecraftScene.Point center = scene.project(x, y, z);
        MinecraftScene.Point feet = scene.project(x, low, z), head = scene.project(x, high, z);
        float units = scene.worldPerPixel(center.depth() - radius * .45f);
        float across = radius / units;
        float padding = radius * .19f / units;
        return new ScreenBounds(Math.min(center.x(), Math.min(feet.x(), head.x())) - across,
                Math.min(center.y(), Math.min(feet.y(), head.y())) - padding,
                Math.max(center.x(), Math.max(feet.x(), head.x())) + across,
                Math.max(center.y(), Math.max(feet.y(), head.y())) + padding);
    }

    void pan(float dx, float dy) {
        if (width <= 0 || height <= 0 || !Float.isFinite(dx) || !Float.isFinite(dy) || dx == 0 && dy == 0) return;
        if (!panning) {
            fitted = false;
            portrait = false;
            orbiting = false;
            panning = true;
            zoomAnchor = null;
            targetPosition(cameraX, cameraZ);
            targetDistance = distance;
            targetYaw = orbitYaw;
            targetPitch = orbitPitch;
            targetFrameHeight = frameHeight;
        }
        MinecraftScene.Camera view = scene.camera();
        float units = scene.worldPerPixel(view.distance());
        float right = -Math.clamp(dx, -width, width) * units;
        float back = -Math.clamp(dy, -height, height) * units / Math.max(.42f, (float) Math.sin(Math.toRadians(view.pitch())));
        double yaw = Math.toRadians(view.yaw());
        float cos = (float) Math.cos(yaw), sin = (float) Math.sin(yaw);
        targetPosition(targetX + right * cos - back * sin, targetZ + right * sin + back * cos);
        FrameSchedule.animate();
    }

    void zoom(float steps, float panelX, float panelY) {
        if (width <= 0 || height <= 0 || steps == 0 || !Float.isFinite(steps) || !Float.isFinite(panelX) || !Float.isFinite(panelY)) return;
        float maximum = Math.min(MinecraftScene.Camera.MAX_DISTANCE, Math.max(30, fitDistance() * 1.55f));
        float next = Math.clamp(targetDistance * (float) Math.exp(-steps * .12f), MIN_DISTANCE, maximum);
        if (next == targetDistance) return;
        float u = panelX / width, v = panelY / height;
        if (zoomAnchor == null || zoomAnchor.u() != u || zoomAnchor.v() != v) {
            FloorPoint anchor = zoomPoint(panelX, panelY);
            zoomAnchor = anchor == null ? null : new ZoomAnchor(u, v, anchor);
        }
        fitted = false;
        portrait = false;
        panning = false;
        targetPosition(cameraX, cameraZ);
        targetYaw = orbitYaw;
        targetPitch = orbitPitch;
        targetFrameHeight = frameHeight;
        targetDistance = next;
        FrameSchedule.animate();
    }

    void orbit(float dx, float dy, FloorPoint pivot) {
        if (!Float.isFinite(dx) || !Float.isFinite(dy) || dx == 0 && dy == 0) return;
        if (!orbiting) {
            fitted = false;
            portrait = false;
            orbiting = true;
            panning = false;
            zoomAnchor = null;
            if (pivot == null) targetPosition(cameraX, cameraZ);
            else targetPosition(pivot.x(), pivot.z());
            targetDistance = distance;
            targetYaw = orbitYaw;
            targetPitch = orbitPitch;
            targetFrameHeight = pivot == null ? frameHeight : 0;
        }
        targetYaw = (targetYaw + dx * .45f) % 360;
        float basePitch = basePitch(closeAmount(distance));
        targetPitch = Math.clamp(targetPitch + dy * .4f, 9 - basePitch, 82 - basePitch);
        FrameSchedule.animate();
    }

    void endOrbit() {
        if (!orbiting) return;
        orbiting = false;
        FrameSchedule.animate();
    }

    void advance(float delta, float pointerX, float pointerY) {
        float step = smoothing(delta, 10);
        float turn = smoothing(delta, 17);
        float previousDistance = distance;
        float ratio = targetDistance / distance;
        distance = Math.abs(ratio - 1) < .0003f || step == 1 ? targetDistance : distance * (float) Math.pow(ratio, step);
        float positionStep = Math.max(panning ? turn : step, 1 - distance / previousDistance);
        cameraX = limitX(ease(cameraX, targetX, positionStep));
        cameraZ = limitZ(ease(cameraZ, targetZ, positionStep));
        if (panning && cameraX == targetX && cameraZ == targetZ) panning = false;
        float yawDifference = turnRemaining();
        orbitYaw = turn == 1 || Math.abs(yawDifference) < .002f ? targetYaw : orbitYaw + yawDifference * turn;
        orbitPitch = ease(orbitPitch, targetPitch, turn);
        frameHeight = ease(frameHeight, targetFrameHeight, step);
        float parallaxTarget = orbiting || portrait ? 0 : 1;
        parallax = ease(parallax, parallaxTarget, smoothing(delta, 5));
        float tiltTargetX = Math.clamp(pointerX, -1, 1) * parallax, tiltTargetY = Math.clamp(pointerY, -1, 1) * parallax;
        tiltX = ease(tiltX, tiltTargetX, step);
        tiltY = ease(tiltY, tiltTargetY, step);
        syncCamera();
        if (zoomAnchor != null) {
            FloorPoint anchor = zoomAnchor.floor();
            FloorPoint moved = zoomPoint(zoomAnchor.u() * width, zoomAnchor.v() * height);
            if (moved != null) {
                float x = cameraX + anchor.x() - moved.x(), z = cameraZ + anchor.z() - moved.z();
                targetPosition(x, z);
                cameraX = targetX;
                cameraZ = targetZ;
                syncCamera();
                if (x != targetX || z != targetZ) zoomAnchor = null;
            }
            if (moved == null || distance == targetDistance) zoomAnchor = null;
        }
        if (moving() || parallax != parallaxTarget || tiltX != tiltTargetX || tiltY != tiltTargetY) FrameSchedule.animate();
    }

    private float turnRemaining() {
        float yaw = targetYaw - orbitYaw;
        return yaw - 360 * (float) Math.floor((yaw + 180) / 360);
    }

    private boolean moving() {
        return distance != targetDistance || cameraX != targetX || cameraZ != targetZ || orbitYaw != targetYaw
                || orbitPitch != targetPitch || frameHeight != targetFrameHeight;
    }

    private static float smoothing(float delta, float speed) {
        return Config.animationsEnabled ? 1 - (float) Math.exp(-speed * Math.clamp(delta, 0f, .1f)) : 1;
    }

    private static float ease(float current, float target, float step) {
        return Math.abs(current - target) < .002f ? target : current + (target - current) * step;
    }

    private void move(float x, float z, float nextDistance) {
        zoomAnchor = null;
        panning = false;
        distance = targetDistance = nextDistance;
        targetPosition(x, z);
        cameraX = targetX;
        cameraZ = targetZ;
        targetYaw = orbitYaw;
        targetPitch = orbitPitch;
        targetFrameHeight = frameHeight;
        syncCamera();
    }

    private void targetPosition(float x, float z) {
        targetX = limitX(x);
        targetZ = limitZ(z);
    }

    private float limitX(float x) { return Math.clamp(x, bounds.minX() - 5, bounds.maxX() + 5); }
    private float limitZ(float z) { return Math.clamp(z, bounds.minZ() - 5, bounds.maxZ() + 5); }

    private float closeDistance() {
        return height > 0 ? Math.clamp(height / 18f, MIN_DISTANCE, START_DISTANCE) : START_DISTANCE;
    }

    private float fitDistance() {
        float spanX = bounds.maxX() - bounds.minX();
        float spanZ = bounds.maxZ() - bounds.minZ();
        float aspect = Math.max(1, width) / (float) Math.max(1, height);
        float horizontal = (spanX + 3) / (VIEW_SPAN * aspect);
        float vertical = (spanZ * .86f + 3) / VIEW_SPAN;
        return Math.clamp(Math.max(horizontal, vertical) * 1.22f, START_DISTANCE, MinecraftScene.Camera.MAX_DISTANCE);
    }

    private void syncCamera() {
        float close = closeAmount(distance);
        scene.camera(camera(cameraX, cameraZ, distance, close));
        scene.perspective(.28f + .60f * close);
    }

    private MinecraftScene.Camera camera(float x, float z, float distance, float close) {
        float yaw = orbitYaw + (-8 + tiltX * 7) * close;
        float pitch = Math.clamp(orbitPitch + basePitch(close), 9, 82);
        return new MinecraftScene.Camera(yaw, pitch, distance, x, .95f * close + frameHeight, z, FOV);
    }

    private static float closeAmount(float distance) {
        return 1 - Math.clamp((float) Math.log(distance / START_DISTANCE) / 3, 0, 1);
    }

    private float basePitch(float close) {
        return (DEFAULT_PITCH + tiltY * 3) * close + 57 * (1 - close);
    }

    void render(IDrawContext draw, int x, int y, int width, int height, List<MinecraftFigures> figures, long nowNanos) {
        if (width <= 0 || height <= 0) return;
        viewport(width, height);
        if (this.figures != figures) {
            this.figures = figures;
            scene.figures(figures);
        }
        scene.time(nowNanos / 50_000_000d);
        scene.figureTime(Config.animationsEnabled ? (float) MinecraftFigures.presentationTicks(nowNanos) : -1);
        draw.fill(x, y, x + width, y + height, ThemeManager.getColor(ThemeColor.background));
        draw.drawMinecraftScene(scene, x, y, width, height);
    }

    MinecraftScene.Point project(float x, float y, float z) {
        return scene.project(x, y, z);
    }

    MinecraftScene.Ray ray(float x, float y) {
        return scene.ray(x, y);
    }

    FloorPoint floor(float x, float y) {
        return floor(x, y, Float.POSITIVE_INFINITY);
    }

    private FloorPoint zoomPoint(float x, float y) {
        return floor(x, y, 2 * distance + 1);
    }

    private FloorPoint floor(float x, float y, float reach) {
        if (width <= 0 || height <= 0) return null;
        MinecraftScene.Ray ray = ray(x, y);
        if (ray.dy() >= -.00001f) return null;
        float length = -ray.y() / ray.dy();
        return length < 0 || length > reach ? null : floorAlong(ray, length);
    }

    FloorBounds visibleFloor() {
        if (width <= 0 || height <= 0) return bounds;
        float spanX = bounds.maxX() - bounds.minX(), spanZ = bounds.maxZ() - bounds.minZ();
        float reach = distance + (float) Math.hypot(spanX, spanZ) + 30;
        float minX = Float.POSITIVE_INFINITY, minZ = minX, maxX = -minX, maxZ = -minX;
        float top = 2.4f;
        for (int corner = 0; corner < 4; corner++) {
            MinecraftScene.Ray ray = ray((corner & 1) == 0 ? 0 : width, (corner & 2) == 0 ? 0 : height);
            for (int plane = 0; plane < 2; plane++) {
                float t = Math.abs(ray.dy()) < .00001f ? reach : ((plane == 0 ? 0 : top) - ray.y()) / ray.dy();
                float length = t >= 0 ? Math.min(t, reach) : ray.dy() > 0 ? reach : 0;
                FloorPoint point = floorAlong(ray, length);
                minX = Math.min(minX, point.x());
                minZ = Math.min(minZ, point.z());
                maxX = Math.max(maxX, point.x());
                maxZ = Math.max(maxZ, point.z());
            }
        }
        return new FloorBounds(minX - 4, minZ - 4, maxX + 4, maxZ + 4);
    }

    private static FloorPoint floorAlong(MinecraftScene.Ray ray, float length) {
        return new FloorPoint(ray.x() + length * ray.dx(), ray.z() + length * ray.dz());
    }

    void clear() {
        orbiting = false;
        panning = false;
        if (figures.isEmpty()) {
            figureStyles(true, null, null, null, null);
            return;
        }
        figures = List.of();
        scene = new MinecraftScene();
        scene.grid(false);
        scene.viewport(width, height);
        syncCamera();
    }
}
