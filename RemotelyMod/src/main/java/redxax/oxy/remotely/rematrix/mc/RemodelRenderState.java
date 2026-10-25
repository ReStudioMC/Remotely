package redxax.oxy.remotely.rematrix.mc;

//#if MC >= 1.21.6
import net.minecraft.client.gui.navigation.ScreenRectangle;
//#if MC >= 26.1
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
//#else
//$$ import net.minecraft.client.gui.render.state.pip.PictureInPictureRenderState;
//#endif
import org.joml.Matrix3x2f;
import redxax.oxy.remotely.rematrix.mc.MinecraftModelBackend.Submission;

public final class RemodelRenderState implements PictureInPictureRenderState, AutoCloseable {
    final MinecraftModelBackend backend;
    final Submission submission;
    private final Matrix3x2f transform;
    private final ScreenRectangle scissor;
    private final ScreenRectangle bounds;
    private final int x, y, width, height;
    public RemodelRenderState(MinecraftModelBackend backend, Submission submission, Matrix3x2f pose, ScreenRectangle scissor, int x, int y, int width, int height) {
        this.backend = backend;
        this.submission = submission;
        this.transform = new Matrix3x2f(pose);
        this.scissor = scissor == null ? null : new ScreenRectangle(scissor.left(), scissor.top(), scissor.width(), scissor.height());
        this.x = x; this.y = y; this.width = width; this.height = height;
        ScreenRectangle rectangle = new ScreenRectangle(x, y, width, height).transformMaxBounds(transform);
        bounds = this.scissor == null ? rectangle : rectangle.intersection(this.scissor);
    }
    @Override public int x0() { return x; }
    @Override public int y0() { return y; }
    @Override public int x1() { return x + width; }
    @Override public int y1() { return y + height; }
    @Override public float scale() { return 1; }
    @Override public Matrix3x2f pose() { return new Matrix3x2f(transform); }
    @Override public ScreenRectangle scissorArea() { return scissor; }
    @Override public ScreenRectangle bounds() { return bounds; }
    @Override public void close() { submission.close(); }
}
//#endif
