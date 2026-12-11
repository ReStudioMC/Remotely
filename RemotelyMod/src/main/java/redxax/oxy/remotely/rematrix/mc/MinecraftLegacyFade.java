package redxax.oxy.remotely.rematrix.mc;

//#if MC >= 1.20.1 && MC < 1.21.6
//$$ import com.mojang.blaze3d.pipeline.RenderTarget;
//#if MC >= 1.21.5
//$$ import com.mojang.blaze3d.opengl.GlTexture;
//$$ import com.mojang.blaze3d.systems.RenderSystem;
//#endif
//$$ import org.joml.Matrix3x2f;
//$$ import restudio.rescreen.platform.FadeMask;
//$$ import java.util.ArrayList;
//$$ import java.util.List;
//$$ import static org.lwjgl.opengl.GL33C.*;
//$$
//$$ public final class MinecraftLegacyFade {
//$$     private static final List<Snapshot> SNAPSHOTS = new ArrayList<>();
//$$     private static int depth;
//$$     private static int program;
//$$     private static int vao;
//$$     private static int localX, localY, size, widths, strengths;
//#if MC >= 1.21.5
//$$     private static int framebuffer;
//#endif
//$$
//$$     static void render(RenderTarget target, Matrix3x2f pose, FadeMask mask, Runnable flush, Runnable content) {
//$$         if (pose.determinant() == 0) {
//$$             content.run();
//$$             return;
//$$         }
//$$         flush.run();
//$$         if (depth == SNAPSHOTS.size()) SNAPSHOTS.add(new Snapshot());
//$$         Snapshot snapshot = SNAPSHOTS.get(depth++);
//$$         try {
//$$             if (!snapshot.readClip(target)) {
//$$                 content.run();
//$$                 return;
//$$             }
//$$             snapshot.capture(target);
//$$             content.run();
//$$             flush.run();
//$$             snapshot.restore(target, pose, mask);
//$$         } finally {
//$$             depth--;
//$$         }
//$$     }
//$$
//$$     private static int framebuffer(RenderTarget target) {
//#if MC >= 1.21.5
//$$         if (framebuffer == 0) framebuffer = glGenFramebuffers();
//$$         glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer);
//$$         glFramebufferTexture2D(GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, ((GlTexture) target.getColorTexture()).glId(), 0);
//$$         return framebuffer;
//#else
//$$         return target.frameBufferId;
//#endif
//$$     }
//$$
//$$     private static void init() {
//$$         if (program != 0) return;
//$$         int vertex = shader(GL_VERTEX_SHADER, """
//$$             #version 150
//$$             void main() {
//$$                 vec2 p = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
//$$                 gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
//$$             }
//$$             """);
//$$         int fragment = 0;
//$$         int linked = glCreateProgram();
//$$         try {
//$$             fragment = shader(GL_FRAGMENT_SHADER, """
//$$                 #version 150
//$$                 uniform sampler2D Backdrop;
//$$                 uniform vec3 LocalX, LocalY;
//$$                 uniform vec2 Size;
//$$                 uniform vec4 Widths, Strengths;
//$$                 out vec4 color;
//$$                 void main() {
//$$                     vec3 pixel = vec3(gl_FragCoord.xy, 1.0);
//$$                     vec2 p = vec2(dot(LocalX, pixel), dot(LocalY, pixel));
//$$                     vec4 distance = vec4(p.x, Size.x - p.x, p.y, Size.y - p.y);
//$$                     if (min(min(distance.x, distance.y), min(distance.z, distance.w)) < 0.0) discard;
//$$                     vec4 coverage = 1.0 - Strengths * clamp(1.0 - distance / max(Widths, 0.0001), 0.0, 1.0);
//$$                     float alpha = 1.0 - coverage.x * coverage.y * coverage.z * coverage.w;
//$$                     if (alpha <= 0.0) discard;
//$$                     color = vec4(texelFetch(Backdrop, ivec2(pixel.xy), 0).rgb, alpha);
//$$                 }
//$$                 """);
//$$             glAttachShader(linked, vertex);
//$$             glAttachShader(linked, fragment);
//$$             glLinkProgram(linked);
//$$             if (glGetProgrami(linked, GL_LINK_STATUS) == GL_FALSE) throw new IllegalStateException(glGetProgramInfoLog(linked));
//$$             vao = glGenVertexArrays();
//$$             localX = glGetUniformLocation(linked, "LocalX");
//$$             localY = glGetUniformLocation(linked, "LocalY");
//$$             size = glGetUniformLocation(linked, "Size");
//$$             widths = glGetUniformLocation(linked, "Widths");
//$$             strengths = glGetUniformLocation(linked, "Strengths");
//$$             program = linked;
//$$         } finally {
//$$             glDeleteShader(vertex);
//$$             if (fragment != 0) glDeleteShader(fragment);
//$$             if (program != linked) glDeleteProgram(linked);
//$$         }
//$$     }
//$$
//$$     private static int shader(int type, String source) {
//$$         int shader = glCreateShader(type);
//$$         glShaderSource(shader, source);
//$$         glCompileShader(shader);
//$$         if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
//$$             String failure = glGetShaderInfoLog(shader);
//$$             glDeleteShader(shader);
//$$             throw new IllegalStateException(failure);
//$$         }
//$$         return shader;
//$$     }
//$$
//$$     public static void close() {
//$$         for (Snapshot snapshot : SNAPSHOTS) glDeleteTextures(snapshot.texture);
//$$         SNAPSHOTS.clear();
//$$         if (program != 0) glDeleteProgram(program);
//$$         if (vao != 0) glDeleteVertexArrays(vao);
//$$         program = vao = 0;
//#if MC >= 1.21.5
//$$         if (framebuffer != 0) glDeleteFramebuffers(framebuffer);
//$$         framebuffer = 0;
//#endif
//$$     }
//$$
//$$     private static final class Snapshot {
//$$         private final int[] clip = new int[4];
//$$         private int texture, width, height;
//$$
//$$         boolean readClip(RenderTarget target) {
//#if MC >= 1.21.5
//$$             var scissor = RenderSystem.SCISSOR_STATE;
//$$             if (!scissor.isEnabled()) return false;
//$$             clip[0] = scissor.getX();
//$$             clip[1] = scissor.getY();
//$$             clip[2] = scissor.getWidth();
//$$             clip[3] = scissor.getHeight();
//#else
//$$             if (!glIsEnabled(GL_SCISSOR_TEST)) return false;
//$$             glGetIntegerv(GL_SCISSOR_BOX, clip);
//#endif
//$$             int right = Math.min(target.width, clip[0] + clip[2]);
//$$             int top = Math.min(target.height, clip[1] + clip[3]);
//$$             clip[0] = Math.max(0, clip[0]);
//$$             clip[1] = Math.max(0, clip[1]);
//$$             clip[2] = right - clip[0];
//$$             clip[3] = top - clip[1];
//$$             return clip[2] > 0 && clip[3] > 0;
//$$         }
//$$
//$$         void capture(RenderTarget target) {
//$$             int previousRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
//$$             int previousDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
//$$             int previousTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
//$$             try {
//$$                 glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer(target));
//$$                 if (texture == 0) texture = glGenTextures();
//$$                 glBindTexture(GL_TEXTURE_2D, texture);
//$$                 if (width != target.width || height != target.height) {
//$$                     width = target.width;
//$$                     height = target.height;
//$$                     glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
//$$                     glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
//$$                     glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
//$$                 }
//$$                 glCopyTexSubImage2D(GL_TEXTURE_2D, 0, clip[0], clip[1], clip[0], clip[1], clip[2], clip[3]);
//$$             } finally {
//$$                 glBindTexture(GL_TEXTURE_2D, previousTexture);
//$$                 glBindFramebuffer(GL_READ_FRAMEBUFFER, previousRead);
//$$                 glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previousDraw);
//$$             }
//$$         }
//$$
//$$         void restore(RenderTarget target, Matrix3x2f pose, FadeMask mask) {
//$$             init();
//$$             int previousProgram = glGetInteger(GL_CURRENT_PROGRAM);
//$$             int previousVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
//$$             int previousDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
//$$             int previousActive = glGetInteger(GL_ACTIVE_TEXTURE);
//$$             boolean depthTest = glIsEnabled(GL_DEPTH_TEST);
//$$             boolean blend = glIsEnabled(GL_BLEND);
//$$             boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
//$$             boolean cull = glIsEnabled(GL_CULL_FACE);
//$$             int source = glGetInteger(GL_BLEND_SRC_RGB), destination = glGetInteger(GL_BLEND_DST_RGB);
//$$             int sourceAlpha = glGetInteger(GL_BLEND_SRC_ALPHA), destinationAlpha = glGetInteger(GL_BLEND_DST_ALPHA);
//$$             int equation = glGetInteger(GL_BLEND_EQUATION_RGB), alphaEquation = glGetInteger(GL_BLEND_EQUATION_ALPHA);
//$$             int[] viewport = new int[4], previousClip = new int[4];
//$$             glGetIntegerv(GL_VIEWPORT, viewport);
//$$             glGetIntegerv(GL_SCISSOR_BOX, previousClip);
//$$             glActiveTexture(GL_TEXTURE0);
//$$             int previousTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
//$$             int previousSampler = glGetInteger(GL_SAMPLER_BINDING);
//$$             try {
//$$                 glBindFramebuffer(GL_DRAW_FRAMEBUFFER, framebuffer(target));
//$$                 glViewport(0, 0, width, height);
//$$                 glEnable(GL_SCISSOR_TEST);
//$$                 glScissor(clip[0], clip[1], clip[2], clip[3]);
//$$                 glDisable(GL_CULL_FACE);
//$$                 glDisable(GL_DEPTH_TEST);
//$$                 glEnable(GL_BLEND);
//$$                 glBlendEquation(GL_FUNC_ADD);
//$$                 glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO, GL_ONE);
//$$                 glBindVertexArray(vao);
//$$                 glBindSampler(0, 0);
//$$                 glBindTexture(GL_TEXTURE_2D, texture);
//$$                 glUseProgram(program);
//$$                 pose.invert();
//$$                 glUniform3f(localX, pose.m00(), -pose.m10(), pose.m10() * height + pose.m20() - mask.x());
//$$                 glUniform3f(localY, pose.m01(), -pose.m11(), pose.m11() * height + pose.m21() - mask.y());
//$$                 glUniform2f(size, mask.width(), mask.height());
//$$                 glUniform4f(widths, mask.left(), mask.right(), mask.top(), mask.bottom());
//$$                 glUniform4f(strengths, mask.leftStrength(), mask.rightStrength(), mask.topStrength(), mask.bottomStrength());
//$$                 glDrawArrays(GL_TRIANGLES, 0, 3);
//$$             } finally {
//$$                 glUseProgram(previousProgram);
//$$                 glBindVertexArray(previousVao);
//$$                 glBindSampler(0, previousSampler);
//$$                 glBindTexture(GL_TEXTURE_2D, previousTexture);
//$$                 glActiveTexture(previousActive);
//$$                 glBindFramebuffer(GL_DRAW_FRAMEBUFFER, previousDraw);
//$$                 glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
//$$                 glScissor(previousClip[0], previousClip[1], previousClip[2], previousClip[3]);
//$$                 glBlendEquationSeparate(equation, alphaEquation);
//$$                 glBlendFuncSeparate(source, destination, sourceAlpha, destinationAlpha);
//$$                 setEnabled(GL_DEPTH_TEST, depthTest);
//$$                 setEnabled(GL_BLEND, blend);
//$$                 setEnabled(GL_SCISSOR_TEST, scissor);
//$$                 setEnabled(GL_CULL_FACE, cull);
//$$             }
//$$         }
//$$     }
//$$
//$$     private static void setEnabled(int capability, boolean enabled) {
//$$         if (enabled) glEnable(capability); else glDisable(capability);
//$$     }
//$$ }
//#endif
