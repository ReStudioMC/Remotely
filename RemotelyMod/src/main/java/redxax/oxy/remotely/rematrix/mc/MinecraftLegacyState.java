package redxax.oxy.remotely.rematrix.mc;

//#if MC < 1.21.5
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//$$ import org.lwjgl.opengl.GL11C;
//$$
//$$ public final class MinecraftLegacyState {
//$$     private static final ThreadLocal<MinecraftLegacyState> LOCAL = ThreadLocal.withInitial(MinecraftLegacyState::new);
//$$     private int x, y, width, height;
//$$     private float red, green, blue, alpha;
//$$     private double depth;
//$$     private boolean maskRed, maskGreen, maskBlue, maskAlpha;
//$$     private boolean scissorKnown, colorKnown, depthKnown, maskKnown;
//$$     public static void scissor(int x, int y, int width, int height) {
//$$         var state = LOCAL.get();
//$$         state.x = x; state.y = y; state.width = width; state.height = height; state.scissorKnown = true;
//$$     }
//$$     public static void color(float red, float green, float blue, float alpha) {
//$$         var state = LOCAL.get();
//$$         state.red = Math.max(0.0f, Math.min(1.0f, red)); state.green = Math.max(0.0f, Math.min(1.0f, green)); state.blue = Math.max(0.0f, Math.min(1.0f, blue)); state.alpha = Math.max(0.0f, Math.min(1.0f, alpha)); state.colorKnown = true;
//$$     }
//$$     public static void depth(double depth) {
//$$         var state = LOCAL.get();
//$$         state.depth = Math.max(0.0, Math.min(1.0, depth)); state.depthKnown = true;
//$$     }
//$$     public static void mask(boolean red, boolean green, boolean blue, boolean alpha) {
//$$         var state = LOCAL.get();
//$$         state.maskRed = red; state.maskGreen = green; state.maskBlue = blue; state.maskAlpha = alpha; state.maskKnown = true;
//$$     }
//$$     static void applyColor(float red, float green, float blue, float alpha) {
//$$         var state = LOCAL.get();
//$$         if (state.red != red || state.green != green || state.blue != blue || state.alpha != alpha) RenderSystem.clearColor(red, green, blue, alpha);
//$$     }
//$$     static void applyDepth(double depth) {
//$$         if (LOCAL.get().depth != depth) RenderSystem.clearDepth(depth);
//$$     }
//$$     static void applyMask(boolean red, boolean green, boolean blue, boolean alpha) {
//$$         var state = LOCAL.get();
//$$         if (state.maskRed != red || state.maskGreen != green || state.maskBlue != blue || state.maskAlpha != alpha) RenderSystem.colorMask(red, green, blue, alpha);
//$$     }
//$$     public static long readinessStamp() {
//$$         var state = LOCAL.get();
//$$         return (state.scissorKnown ? 1 : 0) | (state.colorKnown ? 2 : 0) | (state.depthKnown ? 4 : 0) | (state.maskKnown ? 8 : 0);
//$$     }
//$$     static Snapshot snapshot() {
//$$         var state = LOCAL.get();
//$$         if (!state.scissorKnown) {
//$$             int[] box = new int[4];
//$$             GL11C.glGetIntegerv(GL11C.GL_SCISSOR_BOX, box);
//$$             scissor(box[0], box[1], box[2], box[3]);
//$$         }
//$$         if (!state.colorKnown) {
//$$             float[] color = new float[4];
//$$             GL11C.glGetFloatv(GL11C.GL_COLOR_CLEAR_VALUE, color);
//$$             color(color[0], color[1], color[2], color[3]);
//$$         }
//$$         if (!state.depthKnown) depth(GL11C.glGetDouble(GL11C.GL_DEPTH_CLEAR_VALUE));
//$$         if (!state.maskKnown) {
//$$             int[] mask = new int[4];
//$$             GL11C.glGetIntegerv(GL11C.GL_COLOR_WRITEMASK, mask);
//$$             mask(mask[0] != 0, mask[1] != 0, mask[2] != 0, mask[3] != 0);
//$$         }
//$$         return new Snapshot(state.x, state.y, state.width, state.height, state.red, state.green, state.blue, state.alpha, state.depth, state.maskRed, state.maskGreen, state.maskBlue, state.maskAlpha);
//$$     }
//$$     static void beginLayer() {
//$$         Snapshot state = snapshot();
//$$         boolean write = GL11C.glGetBoolean(GL11C.GL_DEPTH_WRITEMASK);
//$$         try {
//$$             RenderSystem.depthMask(true);
//$$             applyDepth(1);
//#if MC >= 1.21.4
//$$             RenderSystem.clear(GL11C.GL_DEPTH_BUFFER_BIT);
//#else
//$$             RenderSystem.clear(GL11C.GL_DEPTH_BUFFER_BIT, false);
//#endif
//$$         } finally {
//$$             RenderSystem.depthMask(write);
//$$             applyDepth(state.depth());
//$$         }
//$$     }
//$$     record Snapshot(int x, int y, int width, int height, float red, float green, float blue, float alpha, double depth, boolean maskRed, boolean maskGreen, boolean maskBlue, boolean maskAlpha) { }
//$$ }
//#endif
