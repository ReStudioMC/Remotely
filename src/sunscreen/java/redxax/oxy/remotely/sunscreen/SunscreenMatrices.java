package redxax.oxy.remotely.sunscreen;

import org.joml.Matrix4f;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Clip;
import redxax.oxy.remotely.sunscreen.api.SunscreenFrame.Geometry;
import restudio.rescreen.platform.ClipRect;
import restudio.rescreen.platform.IMatrixStack;

import java.util.ArrayDeque;

final class SunscreenMatrices implements IMatrixStack {
    private final ArrayDeque<Matrix4f> stack = new ArrayDeque<>();
    private Matrix4f matrix = new Matrix4f();

    @Override
    public void push() {
        stack.push(new Matrix4f(matrix));
    }

    void pushIdentity() {
        stack.push(matrix);
        matrix = new Matrix4f();
    }

    @Override
    public void pop() {
        matrix = stack.pop();
    }

    @Override
    public void translate(float x, float y, float z) {
        matrix.translate(x, y, z);
    }

    @Override
    public void scale(float x, float y, float z) {
        matrix.scale(x, y, z);
    }

    @Override
    public void rotate(float angle, float x, float y, float z) {
        float length = (float) Math.sqrt(x * x + y * y + z * z);
        if (length > 0) matrix.rotate((float) Math.toRadians(angle), x / length, y / length, z / length);
    }

    @Override
    public void multiply(float angle) {
        matrix.rotateZ((float) Math.toRadians(angle));
    }

    Geometry quad(float x, float y, float width, float height, float skew) {
        return new Geometry(matrix.m00() * x + matrix.m10() * y + matrix.m30(), matrix.m01() * x + matrix.m11() * y + matrix.m31(),
                matrix.m00() * width, matrix.m01() * width, matrix.m00() * skew + matrix.m10() * height, matrix.m01() * skew + matrix.m11() * height);
    }

    ClipRect localBounds(Clip clip) {
        return new ClipRect(clip.left(), clip.top(), clip.right(), clip.bottom())
                .inverseTransform(matrix.m00(), matrix.m01(), matrix.m10(), matrix.m11(), matrix.m30(), matrix.m31());
    }
}
