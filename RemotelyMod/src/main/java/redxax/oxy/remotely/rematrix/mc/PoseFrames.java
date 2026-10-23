package redxax.oxy.remotely.rematrix.mc;

import org.joml.Matrix3x2f;

import java.util.ArrayDeque;
import java.util.Deque;

final class PoseFrames {
    private static final ThreadLocal<Deque<Matrix3x2f>> FREE = ThreadLocal.withInitial(ArrayDeque::new);
    private final Matrix3x2f pose;
    private final Deque<Matrix3x2f> frames = new ArrayDeque<>();

    PoseFrames(Matrix3x2f pose) {
        this.pose = pose;
    }

    void push() {
        Matrix3x2f saved = FREE.get().pollLast();
        if (saved == null) saved = new Matrix3x2f(pose);
        else saved.set(pose);
        frames.push(saved);
    }

    void pop() {
        if (frames.isEmpty()) throw new IllegalStateException("No Saved Pose");
        Matrix3x2f saved = frames.pop();
        pose.set(saved);
        Deque<Matrix3x2f> free = FREE.get();
        if (free.size() < 256) free.addLast(saved);
    }
}
