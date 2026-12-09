package redxax.oxy.remotely.rematrix.mc;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
//#if MC >= 26.3
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
//#if MC26_4 >= 6
//$$ import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
//#endif
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
//#elseif MC >= 1.21.5
//$$ import com.mojang.blaze3d.buffers.GpuBuffer;
//$$ import com.mojang.blaze3d.systems.CommandEncoder;
//$$ import com.mojang.blaze3d.systems.RenderPass;
//$$ import com.mojang.blaze3d.textures.AddressMode;
//$$ import com.mojang.blaze3d.textures.FilterMode;
//$$ import com.mojang.blaze3d.textures.GpuTexture;
//#if MC >= 1.21.6
//$$ import com.mojang.blaze3d.textures.GpuTextureView;
//$$ import com.mojang.blaze3d.buffers.GpuBufferSlice;
//#endif
//#if MC >= 1.21.11
//$$ import com.mojang.blaze3d.textures.GpuSampler;
//#endif
//#if MC >= 26.2
//$$ import com.mojang.blaze3d.GpuFormat;
//#else
//$$ import com.mojang.blaze3d.textures.TextureFormat;
//#endif
//#if MC < 1.21.6
//$$ import com.mojang.blaze3d.buffers.BufferType;
//$$ import com.mojang.blaze3d.buffers.BufferUsage;
//#endif
//#else
//$$ import com.mojang.blaze3d.platform.GlStateManager;
//$$ import com.mojang.blaze3d.pipeline.RenderTarget;
//$$ import com.mojang.blaze3d.vertex.VertexBuffer;
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//$$ import net.minecraft.client.renderer.texture.DynamicTexture;
//#if MC >= 1.21.1
//$$ import com.mojang.blaze3d.vertex.ByteBufferBuilder;
//$$ import com.mojang.blaze3d.vertex.MeshData;
//#if MC >= 1.21.4
//$$ import com.mojang.blaze3d.buffers.BufferUsage;
//#endif
//#else
//$$ import com.mojang.blaze3d.vertex.BufferBuilder;
//$$ import com.mojang.blaze3d.vertex.Tesselator;
//#endif
//#endif
import net.minecraft.client.Minecraft;
//#if MC < 1.21.6
//$$ import net.minecraft.client.gui.GuiGraphics;
//$$ import org.joml.Matrix4f;
//#endif
import org.joml.Vector4f;
//#if MC26_4 >= 2
//$$ import org.joml.Vector4fc;
//#endif
import redxax.restudio.Remodel.graphics.CaptureException;
import redxax.restudio.Remodel.graphics.GL11;
import redxax.restudio.Remodel.graphics.ModelCommand;
import redxax.restudio.Remodel.graphics.ModelFrame;
import redxax.restudio.Remodel.graphics.ModelViewport;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

public final class MinecraftModelBackend implements AutoCloseable {
    //#if MC26_4 >= 6
    //$$ static final RenderPassLayout MODEL_PASS = RenderPassLayout.simple("Remodel", GpuFormat.RGBA8_UNORM, 1, GpuFormat.D32_FLOAT);
    //#endif
    private static final long RESOURCE_LIMIT = 128L * 1024 * 1024;
    private static final long TARGET_LIMIT = 128L * 1024 * 1024;
    private static final long SUBMISSION_LIMIT = 32L * 1024 * 1024;
    private static final int TARGET_COUNT = 64;
    private static final int RESOURCE_COUNT = 4096;
    private static final int PAGE_SIZE = 1024;
    private final MinecraftModelShader shaders = new MinecraftModelShader();
    private final Map<Stamp, Geometry> meshes = new LinkedHashMap<>(128, 0.75f, true);
    private final Map<Stamp, Texture> textures = new LinkedHashMap<>(128, 0.75f, true);
    //#if MC >= 1.21.11
    private final Map<ModelCommand.Sampler, GpuSampler> samplers = new LinkedHashMap<>();
    //#endif
    private final List<Target> targets = new ArrayList<>();
    private final List<Lease> leases = new ArrayList<>();
    private final List<Submission> submissions = new ArrayList<>();
    //#if MC >= 1.21.6 && MC26_4 <= 1
    private final Map<Size, Scratch> scratchTargets = new LinkedHashMap<>();
    private record Size(int width, int height) { }
    //#endif
    private Texture white;
    //#if MC < 1.21.6
    //$$ private Geometry quad;
    //#endif
    private long resourceBytes;
    private long targetBytes;
    private long submissionBytes;
    private long generation;
    private long frameNumber;
    private boolean closed;
    private record Stamp(long identity, long revision, long generation) {
        Stamp(ModelCommand.Resource resource) { this(resource.identity(), resource.revision(), resource.generation()); }
    }
    public long generation() { return generation; }
    public long readinessStamp() {
        //#if MC < 1.21.5
        //$$ return MinecraftLegacyState.readinessStamp();
        //#else
        return 0;
        //#endif
    }
    public Submission prepare(ModelFrame frame) {
        Throwable failure = null;
        Submission prepared = null;
        try {
        requireOpen();
        //#if MC < 1.21.5
        //$$ try (MinecraftModelState state = new MinecraftModelState()) {
        //$$ RenderSystem.activeTexture(33984);
        //$$ prepared = prepareFrame(frame);
        //$$ }
        //#else
        prepared = prepareFrame(frame);
        //#endif
        } catch (RuntimeException | Error thrown) {
            failure = thrown;
            closeOnFailure(prepared, thrown);
            if (prepared != null) prepared.allocation.rollback();
            throw thrown;
        } finally {
            if (failure != null) closeOnFailure(frame, failure);
            else {
                try { frame.close(); }
                catch (RuntimeException | Error thrown) {
                    closeOnFailure(prepared, thrown);
                    if (prepared != null) prepared.allocation.rollback();
                    throw thrown;
                }
            }
        }
        return prepared;
    }
    private Submission prepareFrame(ModelFrame frame) {
        if (frame.viewport().generation() != generation) throw new CaptureException(CaptureException.Reason.GENERATION, "Model Frame Is From An Earlier Context");
        int draws = 0, clears = 0;
        for (ModelCommand command : frame.commands()) if (command instanceof ModelCommand.Clear) clears++;
        for (ModelCommand command : frame.commands()) if (command instanceof ModelCommand.Draw draw && draw.mesh().vertexCount() != 0) {
            if (++draws > 8192) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Draw Capacity Exceeded");
            validateSampler(draw.material().sampler());
            if (draw.mesh().generation() != generation || draw.texture() != null && draw.texture().generation() != generation) throw new CaptureException(CaptureException.Reason.GENERATION, "Model Resource Is From An Earlier Context");
            var program = shaders.program(key(draw));
            //#if MC >= 26.3
            program.compiled();
            //#endif
        }
        long bytes = 256L + (long) draws * (MinecraftModelShader.UNIFORM_BYTES + 256) + (long) clears * 128;
        if (bytes > SUBMISSION_LIMIT - submissionBytes) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Submission Capacity Exceeded");
        //#if MC < 1.21.6
        //$$ shaders.program(new MinecraftModelShader.Key(ModelCommand.Mesh.TRIANGLES, false, true, 1, 771, 1, 771, false, 519, false));
        //$$ quad();
        //#endif
        List<Geometry> geometryPins = new ArrayList<>();
        List<Texture> texturePins = new ArrayList<>();
        Allocation allocation = acquire(frame.viewport().width(), frame.viewport().height());
        try {
            Target target = allocation.target;
            //#if MC >= 1.21.6
            int firstSlot = target.uniformUsed;
            target.uniforms(firstSlot + draws);
            target.uniformUsed += draws;
            //#endif
            List<PreparedCommand> commands = new ArrayList<>(draws + clears);
            int slot = 0;
            for (ModelCommand command : frame.commands()) {
                if (command instanceof ModelCommand.Clear clear) {
                    ModelCommand.Clear snapshot = clear;
                    //#if MC >= 1.21.6
                    snapshot = new ModelCommand.Clear(clear.mask(), clear.color(), clear.depth(), clear.depthWrite(), clear.viewport(),
                            translated(clear.scissorEnabled() ? clipped(clear.scissor(), allocation.width, allocation.height) : new ModelCommand.Rect(0, 0, allocation.width, allocation.height), allocation.x, allocation.y), true);
                    //#endif
                    //#if MC >= 1.21.5 && MC26_4 <= 1
                    if (snapshot.scissorEnabled()) {
                        boolean color = (snapshot.mask() & GL11.GL_COLOR_BUFFER_BIT) != 0;
                        boolean depth = (snapshot.mask() & GL11.GL_DEPTH_BUFFER_BIT) != 0 && snapshot.depthWrite();
                        //#if MC >= 1.21.6
                        if (color != depth && snapshot.scissor().width() != 0 && snapshot.scissor().height() != 0) allocation.scratch();
                        //#else
                        //$$ if (color || depth) target.scratch();
                        //#endif
                    }
                    //#endif
                    commands.add(new PreparedClear(snapshot));
                } else if (command instanceof ModelCommand.Draw draw && draw.mesh().vertexCount() != 0) {
                    Geometry geometry = geometry(draw.mesh());
                    geometryPins.add(geometry);
                    geometry.pins++;
                    Texture texture = drawTexture(draw);
                    texturePins.add(texture);
                    texture.pins++;
                    ModelCommand.Rect scissor = MinecraftModelShader.enabled(draw.material(), GL11.GL_SCISSOR_TEST) ? clipped(draw.scissor(), allocation.width, allocation.height) : null;
                    //#if MC >= 1.21.6
                    scissor = translated(scissor == null ? new ModelCommand.Rect(0, 0, allocation.width, allocation.height) : scissor, allocation.x, allocation.y);
                    //#endif
                    float[] parameters = MinecraftModelShader.parameters(draw, target.width, target.height);
                    //#if MC >= 1.21.6
                    parameters[94] = (float) ((2d * ((long) draw.viewport().x() + allocation.x) + draw.viewport().width()) / target.width - 1);
                    parameters[95] = (float) ((2d * ((long) draw.viewport().y() + allocation.y) + draw.viewport().height()) / target.height - 1);
                    //#endif
                    var key = key(draw);
                    commands.add(new PreparedDraw(geometry, texture, shaders.program(key), key, draw.material().sampler(), scissor, parameters,
                        //#if MC >= 1.21.6
                        firstSlot +
                        //#endif
                        slot++));
                }
            }
            Submission prepared = new Submission(frame.viewport(), allocation, List.copyOf(commands), List.copyOf(geometryPins), List.copyOf(texturePins), bytes);
            submissions.add(prepared);
            submissionBytes += bytes;
            return prepared;
        } catch (RuntimeException | Error failure) {
            for (Geometry geometry : geometryPins) geometry.pins--;
            for (Texture texture : texturePins) texture.pins--;
            allocation.rollback();
            throw failure;
        }
    }
    Lease draw(Submission submission) {
        requireOpen();
        if (submission.owner != this) throw new CaptureException(CaptureException.Reason.STATE, "Model Submission Has A Different Backend");
        submission.requireReady();
        Lease lease = null;
        try {
        //#if MC < 1.21.5
        //$$ try (MinecraftModelState state = new MinecraftModelState()) {
        //$$ RenderSystem.activeTexture(33984);
        //#endif
        lease = new Lease(submission);
        leases.add(lease);
            if (!submission.rendered) {
                render(submission);
                submission.rendered = true;
            }
        //#if MC < 1.21.5
        //$$ }
        //#endif
            return lease;
        } catch (RuntimeException | Error failure) {
            closeOnFailure(lease, failure);
            closeOnFailure(submission, failure);
            throw failure;
        }
    }
    private static MinecraftModelShader.Key key(ModelCommand.Draw draw) {
        var key = MinecraftModelShader.key(draw);
        int primitive = key.primitive() == ModelCommand.Mesh.LINE_LOOP ? ModelCommand.Mesh.LINES : key.primitive();
        //#if MC >= 1.21.5 && MC < 26.2
        //$$ if (primitive == ModelCommand.Mesh.POINTS) primitive = ModelCommand.Mesh.TRIANGLES;
        //#endif
        if (primitive == key.primitive()) return key;
        return new MinecraftModelShader.Key(primitive, key.cull(), key.blend(), key.source(), key.destination(), key.sourceAlpha(), key.destinationAlpha(), key.depth(), key.function(), key.write());
    }
    private void render(Submission submission) {
        Target target = submission.allocation.target;
        //#if MC < 1.21.5
        //$$     target.target.bindWrite(true);
        //$$     MinecraftLegacyState.applyMask(true, true, true, true);
        //$$     RenderSystem.disableScissor();
        //$$     RenderSystem.depthMask(true);
        //$$     MinecraftLegacyState.applyColor(0, 0, 0, 0);
        //$$     MinecraftLegacyState.applyDepth(1);
        //#if MC >= 1.21.4
        //$$     RenderSystem.clear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);
        //#else
        //$$     RenderSystem.clear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
        //#endif
        //$$     for (PreparedCommand command : submission.commands) {
        //$$         if (command instanceof PreparedClear clear) clear(target, clear.value());
        //$$         else if (command instanceof PreparedDraw draw) draw(target, draw);
        //$$     }
        //#else
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        //#if MC < 26.4
        Throwable failure = null;
        try {
        //#endif
        //#if MC >= 1.21.6
        target.uploadUniforms(submission.commands, encoder);
        Allocation cell = submission.allocation;
        clear(target, new ModelCommand.Clear(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT, new ModelCommand.Vector(0, 0, 0, 0), 1, true,
                new ModelCommand.Rect(0, 0, target.width, target.height), new ModelCommand.Rect(cell.x - 1, cell.y - 1, cell.width + 2, cell.height + 2), true), encoder);
        //#else
        //$$ encoder.clearColorAndDepthTextures(target.color, 0, target.depth, 1);
        //#endif
        for (PreparedCommand command : submission.commands) {
            if (command instanceof PreparedClear clear) clear(target, clear.value(), encoder);
            else if (command instanceof PreparedDraw draw) draw(target, draw, encoder);
        }
        //#if MC < 26.4
        } catch (RuntimeException | Error thrown) {
            failure = thrown;
            throw thrown;
        } finally {
            //#if MC >= 26.2
            cleanup(failure, encoder::submit);
            //#endif
        }
        //#endif
        //#endif
    }
    private Allocation acquire(int width, int height) {
        if (width <= 0 || height <= 0 || width > maxTextureSize() || height > maxTextureSize()) throw new CaptureException(CaptureException.Reason.CAPACITY, "Invalid Model Target Size");
        int cellWidth = width, cellHeight = height;
        //#if MC >= 1.21.6
        if (width > maxTextureSize() - 2 || height > maxTextureSize() - 2) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Atlas Cell Is Too Large");
        for (Target target : targets) {
            Allocation allocation = target.allocate(width, height);
            if (allocation != null) return allocation;
        }
        width = Math.max(width + 2, Math.min(PAGE_SIZE, maxTextureSize()));
        height = Math.max(height + 2, Math.min(PAGE_SIZE, maxTextureSize()));
        //#else
        //$$ for (Target target : targets) if (!target.used && target.width == width && target.height == height) {
        //$$     target.used = true;
        //$$     return new Allocation(target, 0, 0, width, height, false, 0, 0, 0, 0);
        //$$ }
        //#endif
        long bytes = (long) width * height * 8;
        Iterator<Target> iterator = targets.iterator();
        while (targets.size() >= TARGET_COUNT && iterator.hasNext()) {
            Target target = iterator.next();
            if (target.used) continue;
            iterator.remove(); targetBytes -= target.bytes; target.close();
        }
        if (targets.size() >= TARGET_COUNT) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Target Capacity Exceeded");
        targetSpace(bytes);
        Target target = new Target(width, height);
        try { targets.add(target); }
        catch (RuntimeException | Error failure) { closeOnFailure(target, failure); throw failure; }
        targetBytes += target.bytes;
        //#if MC >= 1.21.6
        return target.allocate(cellWidth, cellHeight);
        //#else
        //$$ target.used = true;
        //$$ return new Allocation(target, 0, 0, width, height, false, 0, 0, 0, 0);
        //#endif
    }
    private void targetSpace(long bytes) {
        Iterator<Target> iterator = targets.iterator();
        while (targetBytes + bytes > TARGET_LIMIT && iterator.hasNext()) {
            Target target = iterator.next();
            if (target.used) continue;
            iterator.remove();
            targetBytes -= target.bytes;
            target.close();
        }
        //#if MC >= 1.21.6 && MC26_4 <= 1
        Iterator<Scratch> scratch = scratchTargets.values().iterator();
        while (targetBytes + bytes > TARGET_LIMIT && scratch.hasNext()) {
            Scratch target = scratch.next();
            if (target.pins != 0) continue;
            scratch.remove();
            targetBytes -= target.bytes;
            target.close();
        }
        //#endif
        if (bytes < 0 || targetBytes + bytes > TARGET_LIMIT) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Target Capacity Exceeded");
    }
    private Geometry geometry(ModelCommand.Mesh mesh) {
        Stamp stamp = new Stamp(mesh);
        Geometry resident = meshes.get(stamp);
        if (resident != null) { resident.used = frameNumber; return resident; }
        reserve(geometryBytes(mesh));
        resident = new Geometry(mesh);
        try { meshes.put(stamp, resident); }
        catch (RuntimeException | Error failure) { closeOnFailure(resident, failure); throw failure; }
        resourceBytes += resident.bytes;
        return resident;
    }
    private Texture texture(ModelCommand.Texture image, ModelCommand.Sampler sampler) {
        Stamp stamp = new Stamp(image);
        Texture resident = textures.get(stamp);
        if (resident == null) {
            if (image.width() <= 0 || image.height() <= 0 || image.width() > maxTextureSize() || image.height() > maxTextureSize()) throw new CaptureException(CaptureException.Reason.CAPACITY, "Invalid Model Texture Size");
            reserve(image.bytes());
            resident = new Texture(image);
            try { textures.put(stamp, resident); }
            catch (RuntimeException | Error failure) { closeOnFailure(resident, failure); throw failure; }
            resourceBytes += resident.bytes;
        }
        resident.used = frameNumber;
        resident.sampler(sampler);
        return resident;
    }
    private Texture drawTexture(ModelCommand.Draw draw) {
        if (draw.texture() != null) return texture(draw.texture(), draw.material().sampler());
        if (white == null) {
            reserve(4);
            white = new Texture(1, 1, ByteBuffer.wrap(new byte[]{-1, -1, -1, -1}));
            resourceBytes += white.bytes;
        }
        white.sampler(draw.material().sampler());
        return white;
    }
    private static ByteBuffer meshData(ModelCommand.Mesh mesh) {
            ByteBuffer data = ByteBuffer.allocateDirect(Math.toIntExact(geometryBytes(mesh))).order(ByteOrder.nativeOrder());
            FloatBuffer source = mesh.vertices();
            FloatBuffer destination = data.asFloatBuffer();
            if (mesh.primitive() == ModelCommand.Mesh.LINE_LOOP) {
                for (int vertex = 0; vertex < mesh.vertexCount(); vertex++) {
                    destination.put(source.slice(vertex * ModelCommand.Mesh.STRIDE, ModelCommand.Mesh.STRIDE));
                    destination.put(source.slice((vertex + 1) % mesh.vertexCount() * ModelCommand.Mesh.STRIDE, ModelCommand.Mesh.STRIDE));
                }
            }
            //#if MC >= 1.21.5 && MC < 26.2
            //$$ else if (mesh.primitive() == ModelCommand.Mesh.POINTS) {
            //$$     int[] corners = {0, 16, 48, 0, 48, 32};
            //$$     for (int vertex = 0; vertex < mesh.vertexCount(); vertex++) for (int corner : corners) {
            //$$         for (int element = 0; element < ModelCommand.Mesh.STRIDE; element++) {
            //$$             float value = source.get(vertex * ModelCommand.Mesh.STRIDE + element);
            //$$             destination.put(element == ModelCommand.Mesh.INHERIT ? (int) value | 8 | corner : value);
            //$$         }
            //$$     }
            //$$ }
            //#endif
            else destination.put(source);
            return data;
    }
    private static long geometryBytes(ModelCommand.Mesh mesh) {
        if (mesh.primitive() == ModelCommand.Mesh.LINE_LOOP) return Math.multiplyExact(mesh.bytes(), 2);
        //#if MC >= 1.21.5 && MC < 26.2
        //$$ if (mesh.primitive() == ModelCommand.Mesh.POINTS) return Math.multiplyExact(mesh.bytes(), 6);
        //#endif
        return mesh.bytes();
    }
    private static int maxTextureSize() {
        //#if MC >= 26.2
        return RenderSystem.getDevice().getDeviceInfo().limits().maxTextureSize();
        //#elseif MC >= 1.21.5
        //$$ return RenderSystem.getDevice().getMaxTextureSize();
        //#else
        //$$ return RenderSystem.maxSupportedTextureSize();
        //#endif
    }
    private int resourceCount() {
        int count = meshes.size() + textures.size() + (white == null ? 0 : 1);
        //#if MC < 1.21.6
        //$$ if (quad != null) count++;
        //#endif
        return count;
    }
    private static void validateSampler(ModelCommand.Sampler value) {
        if (value.minFilter() != GL11.GL_NEAREST && value.minFilter() != GL11.GL_LINEAR || value.magFilter() != GL11.GL_NEAREST && value.magFilter() != GL11.GL_LINEAR) throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Native Texture Filter Is Unavailable");
        for (int wrap : new int[]{value.wrapS(), value.wrapT()}) {
            //#if MC >= 1.21.5
            if (wrap == GL11.GL_CLAMP) throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Native Texture Border Clamp Is Unavailable");
            //#endif
            if (wrap != GL11.GL_REPEAT && wrap != GL11.GL_CLAMP_TO_EDGE && wrap != GL11.GL_CLAMP) throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Native Texture Wrap Is Unavailable");
        }
    }
    private void reserve(long bytes) {
        if (bytes > RESOURCE_LIMIT) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Resource Is Too Large");
        if (resourceBytes + bytes <= RESOURCE_LIMIT && resourceCount() < RESOURCE_COUNT) return;
        Iterator<Geometry> geometry = meshes.values().iterator();
        while (geometry.hasNext() && (resourceBytes + bytes > RESOURCE_LIMIT || resourceCount() >= RESOURCE_COUNT)) {
            Geometry value = geometry.next();
            if (value.pins != 0) continue;
            geometry.remove(); resourceBytes -= value.bytes; value.close();
        }
        Iterator<Texture> images = textures.values().iterator();
        while (images.hasNext() && (resourceBytes + bytes > RESOURCE_LIMIT || resourceCount() >= RESOURCE_COUNT)) {
            Texture value = images.next();
            if (value.pins != 0) continue;
            images.remove(); resourceBytes -= value.bytes; value.close();
        }
        if (resourceBytes + bytes > RESOURCE_LIMIT || resourceCount() >= RESOURCE_COUNT) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Resource Capacity Exceeded");
    }
    private void draw(Target target, PreparedDraw draw
        //#if MC >= 1.21.5
        , CommandEncoder encoder
        //#endif
    ) {
        ModelCommand.Rect scissor = draw.scissor();
        if (scissor != null && (scissor.width() == 0 || scissor.height() == 0)) return;
        Geometry geometry = draw.geometry();
        Texture texture = draw.texture();
        texture.sampler(draw.sampler());
        var program = draw.program();
        float[] parameters = draw.parameters();
        //#if MC >= 1.21.5
        //#if MC >= 1.21.6
        GpuBufferSlice uniforms = target.uniform(draw.slot());
        //#endif
        //#if MC26_4 >= 6
        //$$ try (RenderPass pass = encoder.createRenderPass(() -> "Remodel", MODEL_PASS, target.colorView, Optional.empty(), target.depthView, OptionalDouble.empty())) {
        //#elseif MC >= 26.2
        try (RenderPass pass = encoder.createRenderPass(() -> "Remodel", target.colorView, Optional.empty(), target.depthView, OptionalDouble.empty())) {
        //#elseif MC >= 1.21.6
        //$$ try (RenderPass pass = encoder.createRenderPass(() -> "Remodel", target.colorView, OptionalInt.empty(), target.depthView, OptionalDouble.empty())) {
        //#else
        //$$ try (RenderPass pass = encoder.createRenderPass(target.color, OptionalInt.empty(), target.depth, OptionalDouble.empty())) {
        //#endif
            //#if MC >= 26.3
            pass.setPipeline(program.compiled());
            //#else
            //$$ pass.setPipeline(program.pipeline);
            //#endif
            //#if MC >= 1.21.6
            pass.setUniform("Remodel", uniforms);
            //#else
            //$$ for (int i = 0; i < MinecraftModelShader.VECTORS; i++) pass.setUniform("P" + i, parameters[i * 4], parameters[i * 4 + 1], parameters[i * 4 + 2], parameters[i * 4 + 3]);
            //#endif
            if (texture != null) {
                //#if MC >= 26.3
                pass.setUniform("Sampler0", texture.view, texture.sampling);
                //#elseif MC >= 1.21.11
                //$$ pass.bindTexture("Sampler0", texture.view, texture.sampling);
                //#elseif MC >= 1.21.6
                //$$ pass.bindSampler("Sampler0", texture.view);
                //#else
                //$$ pass.bindSampler("Sampler0", texture.texture);
                //#endif
            }
            if (scissor != null) pass.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
            else pass.disableScissor();
            //#if MC >= 26.2
            pass.setVertexBuffer(0, geometry.buffer.slice());
            pass.draw(geometry.vertices, 1, 0, 0);
            //#else
            //$$ pass.setVertexBuffer(0, geometry.buffer);
            //$$ pass.draw(0, geometry.vertices);
            //#endif
        }
        //#else
        //$$ for (int i = 0; i < MinecraftModelShader.VECTORS; i++) program.shader.safeGetUniform("P" + i).set(parameters[i * 4], parameters[i * 4 + 1], parameters[i * 4 + 2], parameters[i * 4 + 3]);
        //#if MC >= 1.21.4
        //$$ program.shader.bindSampler("Sampler0", texture.texture.getId());
        //#else
        //$$ program.shader.setSampler("Sampler0", texture.texture.getId());
        //#endif
        //$$ geometry.buffer.bind();
        //$$ Throwable failure = null;
        //$$ try {
        //$$ program.shader.apply();
        //$$ var key = draw.key();
        //$$ if (key.blend()) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
        //$$ RenderSystem.blendFuncSeparate(key.source(), key.destination(), key.sourceAlpha(), key.destinationAlpha());
        //$$ RenderSystem.blendEquation(32774);
        //$$ if (key.depth()) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
        //$$ RenderSystem.depthFunc(key.function()); RenderSystem.depthMask(key.write());
        //$$ if (key.cull()) RenderSystem.enableCull(); else RenderSystem.disableCull();
        //$$ if (scissor != null) RenderSystem.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
        //$$ else RenderSystem.disableScissor();
        //$$     RenderSystem.drawElements(geometry.primitive, geometry.vertices, RenderSystem.getSequentialBuffer(VertexFormat.Mode.TRIANGLES).type().asGLType);
        //$$ } catch (RuntimeException | Error thrown) {
        //$$     failure = thrown;
        //$$     throw thrown;
        //$$ } finally { cleanup(failure, program.shader::clear, VertexBuffer::unbind); }
        //#endif
    }
    private static ModelCommand.Rect clipped(ModelCommand.Rect rect, int width, int height) {
        int x = Math.max(0, Math.min(width, rect.x())), y = Math.max(0, Math.min(height, rect.y()));
        int right = (int) Math.max(0L, Math.min((long) width, (long) rect.x() + rect.width()));
        int top = (int) Math.max(0L, Math.min((long) height, (long) rect.y() + rect.height()));
        return new ModelCommand.Rect(x, y, Math.max(0, right - x), Math.max(0, top - y));
    }
    private static ModelCommand.Rect translated(ModelCommand.Rect rect, int x, int y) {
        return new ModelCommand.Rect(Math.addExact(rect.x(), x), Math.addExact(rect.y(), y), rect.width(), rect.height());
    }
    private void clear(Target target, ModelCommand.Clear clear
        //#if MC >= 1.21.5
        , CommandEncoder encoder
        //#endif
    ) {
        boolean color = (clear.mask() & GL11.GL_COLOR_BUFFER_BIT) != 0;
        boolean depth = (clear.mask() & GL11.GL_DEPTH_BUFFER_BIT) != 0 && clear.depthWrite();
        if (!color && !depth) return;
        //#if MC >= 1.21.5
        double value = clear.depth();
        //#if MC >= 26.2
        value = 1 - value;
        //#endif
        if (!clear.scissorEnabled()) {
            //#if MC >= 26.2
            if (color) encoder.clearColorTexture(target.color, new Vector4f(clear.color().x(), clear.color().y(), clear.color().z(), clear.color().w()));
            //#else
            //$$ if (color) encoder.clearColorTexture(target.color, packed(clear.color()));
            //#endif
            if (depth) encoder.clearDepthTexture(target.depth, value);
            return;
        }
        var rect = clear.scissor();
        int x = Math.max(0, rect.x()), y = Math.max(0, rect.y());
        int width = (int) Math.max(0, Math.min(target.width, (long) rect.x() + rect.width()) - x);
        int height = (int) Math.max(0, Math.min(target.height, (long) rect.y() + rect.height()) - y);
        if (width == 0 || height == 0) return;
        //#if MC26_4 >= 2
        //$$ var area = new RenderPass.RenderArea(x, y, width, height);
        //$$ Optional<Vector4fc> colorValue = color ? Optional.of(new Vector4f(clear.color().x(), clear.color().y(), clear.color().z(), clear.color().w())) : Optional.empty();
        //$$ OptionalDouble depthValue = depth ? OptionalDouble.of(value) : OptionalDouble.empty();
        //#if MC26_4 >= 6
        //$$ try (RenderPass pass = encoder.createRenderPass(() -> "Remodel Clear", MODEL_PASS, target.colorView, colorValue, target.depthView, depthValue, area)) { }
        //#else
        //$$ try (RenderPass pass = encoder.createRenderPass(() -> "Remodel Clear", target.colorView, colorValue, target.depthView, depthValue, area)) { }
        //#endif
        //#else
        if ((!color && target.scratchColor == null) || (!depth && target.scratchDepth == null)) throw new CaptureException(CaptureException.Reason.STATE, "Reserved Model Clear Attachments Are Missing");
        //#if MC >= 26.3
        encoder.clearColorAndDepthTextures(color ? target.color : target.scratchColor, new Vector4f(clear.color().x(), clear.color().y(), clear.color().z(), clear.color().w()),
                depth ? target.depth : target.scratchDepth, value, x, y, width, height, 0);
        //#elseif MC >= 26.2
        //$$ encoder.clearColorAndDepthTextures(color ? target.color : target.scratchColor, new Vector4f(clear.color().x(), clear.color().y(), clear.color().z(), clear.color().w()),
        //$$         depth ? target.depth : target.scratchDepth, value, x, y, width, height);
        //#elseif MC >= 1.21.6
        //$$ encoder.clearColorAndDepthTextures(color ? target.color : target.scratchColor, packed(clear.color()), depth ? target.depth : target.scratchDepth, value, x, y, width, height);
        //#else
        //$$ if (target.scratchColor == null || target.scratchDepth == null) throw new CaptureException(CaptureException.Reason.STATE, "Reserved Model Clear Attachments Are Missing");
        //$$ if (color) encoder.copyTextureToTexture(target.color, target.scratchColor, 0, 0, 0, 0, 0, target.width, target.height);
        //$$ if (depth) encoder.copyTextureToTexture(target.depth, target.scratchDepth, 0, 0, 0, 0, 0, target.width, target.height);
        //$$ if (color) encoder.clearColorTexture(target.color, packed(clear.color()));
        //$$ if (depth) encoder.clearDepthTexture(target.depth, value);
        //$$ int[][] outside = {{0, 0, target.width, y}, {0, y + height, target.width, target.height - y - height}, {0, y, x, height}, {x + width, y, target.width - x - width, height}};
        //$$ for (int[] area : outside) if (area[2] > 0 && area[3] > 0) {
        //$$     if (color) encoder.copyTextureToTexture(target.scratchColor, target.color, 0, area[0], area[1], area[0], area[1], area[2], area[3]);
        //$$     if (depth) encoder.copyTextureToTexture(target.scratchDepth, target.depth, 0, area[0], area[1], area[0], area[1], area[2], area[3]);
        //$$ }
        //#endif
        //#endif
        //#else
        //$$ if (clear.scissorEnabled()) { var rect = clear.scissor(); RenderSystem.enableScissor(rect.x(), rect.y(), rect.width(), rect.height()); }
        //$$ else RenderSystem.disableScissor();
        //$$ RenderSystem.depthMask(clear.depthWrite());
        //$$ MinecraftLegacyState.applyDepth(clear.depth());
        //$$ MinecraftLegacyState.applyColor(clear.color().x(), clear.color().y(), clear.color().z(), clear.color().w());
        //$$ int mask = (color ? GL11.GL_COLOR_BUFFER_BIT : 0) | (depth ? GL11.GL_DEPTH_BUFFER_BIT : 0);
        //#if MC >= 1.21.4
        //$$ RenderSystem.clear(mask);
        //#else
        //$$ RenderSystem.clear(mask, Minecraft.ON_OSX);
        //#endif
        //#endif
    }
    //#if MC < 1.21.6
    //$$ private Geometry quad() {
    //$$     if (quad != null) return quad;
    //$$     long bytes = 6L * ModelCommand.Mesh.STRIDE * Float.BYTES;
    //$$     reserve(bytes);
    //$$     ByteBuffer data = ByteBuffer.allocateDirect(Math.toIntExact(bytes)).order(ByteOrder.nativeOrder());
    //$$     FloatBuffer values = data.asFloatBuffer();
    //$$     float[][] corners = {{0, 0}, {0, 1}, {1, 1}, {0, 0}, {1, 1}, {1, 0}};
    //$$     for (float[] corner : corners) values.put(new float[]{corner[0], corner[1], 0, 0, 0, 1, corner[0], 1 - corner[1], 1, 1, 1, 1, 0});
    //$$     quad = new Geometry(data, ModelCommand.Mesh.TRIANGLES);
    //$$     resourceBytes += quad.bytes;
    //$$     return quad;
    //$$ }
    //$$ private void blit(Lease lease, RematrixContext context, int x, int y, int z) {
    //$$     requireOpen();
    //$$     if (lease.released) throw new CaptureException(CaptureException.Reason.CLOSED, "Model Frame Lease Is Closed");
        //#if MC < 1.21.5
        //$$ try (MinecraftModelState state = new MinecraftModelState()) {
        //$$ RenderSystem.activeTexture(33984);
        //#endif
    //$$     GuiGraphics gui = (GuiGraphics) context.graphics();
    //$$     gui.flush();
    //$$     float[] parameters = new float[MinecraftModelShader.VECTORS * 4];
    //$$     var viewport = lease.submission.viewport();
    //$$     Matrix4f model = new Matrix4f(RenderSystem.getModelViewMatrix()).mul(gui.pose().last().pose())
    //$$             .translate(x, y, z).scale(viewport.width() / viewport.scale(), viewport.height() / viewport.scale(), 1);
    //$$     model.get(parameters, 0);
    //$$     RenderSystem.getProjectionMatrix().get(parameters, 16);
    //$$     new Matrix4f().get(parameters, 32);
    //$$     parameters[48] = parameters[49] = parameters[50] = parameters[51] = 1;
    //$$     parameters[80] = 1;
    //$$     parameters[84] = 519;
    //$$     parameters[86] = 8448;
    //$$     parameters[92] = parameters[93] = 1;
    //$$     parameters[256] = 1f / Minecraft.getInstance().getWindow().getWidth();
    //$$     parameters[257] = 1f / Minecraft.getInstance().getWindow().getHeight();
    //$$     var program = shaders.program(new MinecraftModelShader.Key(ModelCommand.Mesh.TRIANGLES, false, true, 1, 771, 1, 771, false, 519, false));
        //#if MC >= 1.21.5
        //$$ Geometry geometry = quad();
        //$$ var target = Minecraft.getInstance().getMainRenderTarget();
        //$$ var encoder = RenderSystem.getDevice().createCommandEncoder();
        //$$ try (RenderPass pass = encoder.createRenderPass(target.getColorTexture(), OptionalInt.empty(), target.getDepthTexture(), OptionalDouble.empty())) {
        //$$     pass.setPipeline(program.pipeline);
        //$$     for (int i = 0; i < MinecraftModelShader.VECTORS; i++) pass.setUniform("P" + i, parameters[i * 4], parameters[i * 4 + 1], parameters[i * 4 + 2], parameters[i * 4 + 3]);
        //$$     pass.bindSampler("Sampler0", lease.target.color);
        //$$     pass.enableScissor(RenderSystem.SCISSOR_STATE);
        //$$     pass.setVertexBuffer(0, geometry.buffer);
        //$$     pass.draw(0, geometry.vertices);
        //$$ }
        //#else
        //$$     Geometry geometry = quad();
        //$$     for (int i = 0; i < MinecraftModelShader.VECTORS; i++) program.shader.safeGetUniform("P" + i).set(parameters[i * 4], parameters[i * 4 + 1], parameters[i * 4 + 2], parameters[i * 4 + 3]);
        //#if MC >= 1.21.4
        //$$     program.shader.bindSampler("Sampler0", lease.target.target.getColorTextureId());
        //#else
        //$$     program.shader.setSampler("Sampler0", lease.target.target.getColorTextureId());
        //#endif
        //$$     geometry.buffer.bind();
        //$$     Throwable failure = null;
        //$$     try {
        //$$         program.shader.apply();
        //$$         RenderSystem.enableBlend();
        //$$         RenderSystem.blendFuncSeparate(1, 771, 1, 771);
        //$$         RenderSystem.blendEquation(32774);
        //$$         RenderSystem.disableDepthTest();
        //$$         RenderSystem.depthMask(false);
        //$$         RenderSystem.disableCull();
        //$$         MinecraftLegacyState.applyMask(true, true, true, true);
        //$$         RenderSystem.drawElements(4, geometry.vertices, RenderSystem.getSequentialBuffer(VertexFormat.Mode.TRIANGLES).type().asGLType);
        //$$     } catch (RuntimeException | Error thrown) {
        //$$         failure = thrown;
        //$$         throw thrown;
        //$$     } finally { cleanup(failure, program.shader::clear, VertexBuffer::unbind); }
        //#endif
        //#if MC < 1.21.5
        //$$ }
        //#endif
    //$$ }
    //#endif
    private static int packed(ModelCommand.Vector color) {
        return channel(color.w()) << 24 | channel(color.x()) << 16 | channel(color.y()) << 8 | channel(color.z());
    }
    private static int channel(float value) { return Math.round(Math.max(0.0f, Math.min(1.0f, value)) * 255); }
    public void endFrame() {
        List<AutoCloseable> pending = new ArrayList<>(leases);
        pending.addAll(submissions);
        try { closeAll(pending); }
        finally {
            for (Target target : targets) {
                target.used = false;
                //#if MC >= 1.21.6
                target.cursorX = target.cursorY = target.rowHeight = target.uniformUsed = 0;
                //#endif
            }
            frameNumber++;
        }
    }
    public void invalidate(long nextGeneration) {
        requireOpen();
        try { closeAll(List.<AutoCloseable>of(this::endFrame, this::release)); }
        finally { generation = nextGeneration; }
    }
    private void release() {
        List<AutoCloseable> resources = new ArrayList<>();
        resources.addAll(meshes.values()); meshes.clear();
        resources.addAll(textures.values()); textures.clear();
        resources.add(white); white = null;
        //#if MC < 1.21.6
        //$$ resources.add(quad); quad = null;
        //#endif
        resources.addAll(targets); targets.clear();
        //#if MC >= 1.21.6 && MC26_4 <= 1
        resources.addAll(scratchTargets.values()); scratchTargets.clear();
        //#endif
        //#if MC >= 1.21.11
        resources.addAll(samplers.values()); samplers.clear();
        //#endif
        resourceBytes = targetBytes = 0;
        closeAll(resources);
    }
    private static void closeAll(List<? extends AutoCloseable> resources) {
        Throwable failure = null;
        for (AutoCloseable resource : resources) if (resource != null) {
            try { resource.close(); }
            catch (Throwable thrown) {
                if (failure == null) failure = thrown;
                else if (failure != thrown) failure.addSuppressed(thrown);
            }
        }
        if (failure instanceof RuntimeException exception) throw exception;
        if (failure instanceof Error error) throw error;
        if (failure != null) throw new IllegalStateException("Model Resources Could Not Be Released", failure);
    }
    private static void closeOnFailure(AutoCloseable resource, Throwable failure) {
        if (resource == null) return;
        try { resource.close(); }
        catch (Throwable thrown) { if (failure != thrown) failure.addSuppressed(thrown); }
    }
    static void cleanup(Throwable failure, AutoCloseable... resources) {
        if (failure == null) closeAll(List.of(resources));
        else for (AutoCloseable resource : resources) closeOnFailure(resource, failure);
    }
    private void requireOpen() { if (closed) throw new CaptureException(CaptureException.Reason.CLOSED, "Model Backend Is Closed"); }
    public void resourceReload(long nextGeneration) {
        requireOpen();
        closeAll(List.<AutoCloseable>of(() -> invalidate(nextGeneration), shaders::reload));
    }
    @Override public void close() {
        if (closed) return;
        closed = true;
        closeAll(List.<AutoCloseable>of(this::endFrame, this::release, shaders::close));
    }
    private sealed interface PreparedCommand permits PreparedDraw, PreparedClear { }
    private record PreparedDraw(Geometry geometry, Texture texture, MinecraftModelShader.Program program, MinecraftModelShader.Key key,
                                ModelCommand.Sampler sampler, ModelCommand.Rect scissor, float[] parameters, int slot) implements PreparedCommand { }
    private record PreparedClear(ModelCommand.Clear value) implements PreparedCommand { }
    private final class Allocation {
        final Target target;
        final int x, y, width, height;
        final boolean wasUsed;
        final int cursorX, cursorY, rowHeight, uniformUsed;
        //#if MC >= 1.21.6 && MC26_4 <= 1
        private Scratch scratch;
        void scratch() {
            if (scratch == null) {
                scratch = MinecraftModelBackend.this.scratch(target.width, target.height);
                scratch.pins++;
            }
            target.scratchColor = scratch.color; target.scratchDepth = scratch.depth;
        }
        void releaseScratch() {
            if (scratch == null) return;
            scratch.pins--;
            scratch = null;
        }
        //#endif
        Allocation(Target target, int x, int y, int width, int height, boolean wasUsed, int cursorX, int cursorY, int rowHeight, int uniformUsed) {
            this.target = target; this.x = x; this.y = y; this.width = width; this.height = height;
            this.wasUsed = wasUsed; this.cursorX = cursorX; this.cursorY = cursorY; this.rowHeight = rowHeight; this.uniformUsed = uniformUsed;
        }
        void rollback() {
            target.used = wasUsed;
            //#if MC >= 1.21.6
            target.cursorX = cursorX; target.cursorY = cursorY; target.rowHeight = rowHeight; target.uniformUsed = uniformUsed;
            //#if MC26_4 <= 1
            releaseScratch();
            //#endif
            //#endif
        }
    }
    public final class Submission implements AutoCloseable {
        private final MinecraftModelBackend owner = MinecraftModelBackend.this;
        private final ModelViewport viewport;
        private final Allocation allocation;
        private List<PreparedCommand> commands;
        private List<Geometry> geometryPins;
        private List<Texture> texturePins;
        private final long bytes;
        private int readers;
        private boolean closed, released, rendered;
        private Submission(ModelViewport viewport, Allocation allocation, List<PreparedCommand> commands, List<Geometry> geometryPins, List<Texture> texturePins, long bytes) {
            this.viewport = viewport; this.allocation = allocation; this.commands = commands;
            this.geometryPins = geometryPins; this.texturePins = texturePins; this.bytes = bytes;
        }
        public ModelViewport viewport() { return viewport; }
        public boolean isClosed() { return closed; }
        private void requireReady() {
            if (closed) throw new CaptureException(CaptureException.Reason.CLOSED, "Model Submission Is Closed");
            if (viewport.generation() != generation) throw new CaptureException(CaptureException.Reason.GENERATION, "Model Submission Is From An Earlier Context");
        }
        @Override public void close() {
            closed = true;
            if (readers != 0 || released) return;
            released = true;
            submissions.remove(this);
            submissionBytes -= bytes;
            for (Geometry geometry : geometryPins) geometry.pins--;
            for (Texture texture : texturePins) texture.pins--;
            commands = List.of(); geometryPins = List.of(); texturePins = List.of();
            //#if MC >= 1.21.6 && MC26_4 <= 1
            allocation.releaseScratch();
            //#endif
            //#if MC < 1.21.6
            //$$ allocation.target.used = false;
            //#endif
        }
    }
    final class Lease implements AutoCloseable {
        final Submission submission;
        final Target target;
        private boolean released;
        Lease(Submission submission) {
            this.submission = submission; target = submission.allocation.target;
            submission.readers++;
        }
        float u0() { return (float) submission.allocation.x / target.width; }
        float u1() { return (float) (submission.allocation.x + submission.allocation.width) / target.width; }
        float v0() { return (float) (submission.allocation.y + submission.allocation.height) / target.height; }
        float v1() { return (float) submission.allocation.y / target.height; }
        //#if MC < 1.21.6
        //$$ void blit(RematrixContext context, int x, int y, int z) { MinecraftModelBackend.this.blit(this, context, x, y, z); }
        //#endif
        @Override public void close() {
            if (released) return;
            released = true;
            leases.remove(this);
            submission.readers--;
            submission.close();
        }
    }
    private final class Geometry implements AutoCloseable {
        final long bytes;
        final int vertices;
        final int primitive;
        long used = frameNumber;
        int pins;
        //#if MC >= 1.21.5
        GpuBuffer buffer;
        //#else
        //$$ VertexBuffer buffer;
        //#endif
        Geometry(ModelCommand.Mesh mesh) { this(meshData(mesh), mesh.primitive() == ModelCommand.Mesh.LINE_LOOP ? ModelCommand.Mesh.LINES : mesh.primitive()); }
        Geometry(ByteBuffer data, int primitive) {
            bytes = data.remaining();
            vertices = Math.toIntExact(bytes / (ModelCommand.Mesh.STRIDE * Float.BYTES));
            this.primitive = primitive;
            try {
            //#if MC >= 1.21.6
            buffer = RenderSystem.getDevice().createBuffer(() -> "Remodel Geometry", GpuBuffer.USAGE_VERTEX, data);
            //#elseif MC >= 1.21.5
            //$$ buffer = RenderSystem.getDevice().createBuffer(() -> "Remodel Geometry", BufferType.VERTICES, BufferUsage.STATIC_WRITE, data);
            //#else
            //#if MC >= 1.21.4
            //$$ buffer = new VertexBuffer(BufferUsage.STATIC_WRITE);
            //#else
            //$$ buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
            //#endif
            //$$ buffer.bind();
            //$$ Throwable failure = null;
            //$$ try {
            //#if MC >= 1.21.1
            //$$     try (ByteBufferBuilder storage = new ByteBufferBuilder(data.remaining())) {
            //$$         storage.reserve(data.remaining());
            //$$         var result = storage.build();
            //$$         result.byteBuffer().put(data);
            //$$         MeshData built = new MeshData(result, new MeshData.DrawState(MinecraftModelShader.FORMAT, vertices, vertices, VertexFormat.Mode.TRIANGLES, VertexFormat.IndexType.INT));
            //$$         buffer.upload(built);
            //$$     }
            //#else
            //$$     BufferBuilder builder = Tesselator.getInstance().getBuilder();
            //$$     if (builder.building()) throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Native Geometry Builder Is In Use");
            //$$     builder.begin(VertexFormat.Mode.TRIANGLES, MinecraftModelShader.FORMAT);
            //$$     FloatBuffer floats = data.asFloatBuffer();
            //$$     for (int vertex = 0; vertex < vertices; vertex++) {
            //$$         for (int count : new int[]{3, 3, 2, 4, 1}) {
            //$$             for (int index = 0; index < count; index++) builder.putFloat(index * Float.BYTES, floats.get());
            //$$             builder.nextElement();
            //$$         }
            //$$         builder.endVertex();
            //$$     }
            //$$     buffer.upload(builder.end());
            //#endif
            //$$ } catch (RuntimeException | Error thrown) {
            //$$     failure = thrown;
            //$$     throw thrown;
            //$$ } finally { cleanup(failure, VertexBuffer::unbind); }
            //#endif
            } catch (RuntimeException | Error failure) {
                closeOnFailure(buffer, failure);
                throw failure;
            }
        }
        @Override public void close() {
            var owned = buffer;
            buffer = null;
            if (owned != null) owned.close();
        }
    }
    private final class Texture implements AutoCloseable {
        final long bytes;
        long used = frameNumber;
        int pins;
        ModelCommand.Sampler settings;
        //#if MC >= 1.21.5
        GpuTexture texture;
        //#if MC >= 1.21.6
        GpuTextureView view;
        //#endif
        //#if MC >= 1.21.11
        GpuSampler sampling;
        //#endif
        //#else
        //$$ DynamicTexture texture;
        //#endif
        Texture(ModelCommand.Texture image) { this(image.width(), image.height(), image.pixels()); }
        Texture(int width, int height, ByteBuffer source) {
            bytes = (long) width * height * 4;
            try (NativeImage pixels = new NativeImage(width, height, false)) {
                for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
                    int red = source.get() & 255, green = source.get() & 255, blue = source.get() & 255, alpha = source.get() & 255;
                    //#if MC >= 1.21.4
                    pixels.setPixel(x, y, alpha << 24 | red << 16 | green << 8 | blue);
                    //#else
                    //$$ pixels.setPixelRGBA(x, y, alpha << 24 | blue << 16 | green << 8 | red);
                    //#endif
                }
                //#if MC >= 1.21.5
                texture = colorTexture(width, height);
                var encoder = RenderSystem.getDevice().createCommandEncoder();
                //#if MC26_4 >= 2
                //$$ pixels.writeToGpuTexture(encoder, texture);
                //#elseif MC >= 26.4
                //$$ encoder.writeToTexture(texture, pixels);
                //#else
                Throwable failure = null;
                try { encoder.writeToTexture(texture, pixels); }
                catch (RuntimeException | Error thrown) {
                    failure = thrown;
                    throw thrown;
                } finally {
                //#if MC >= 26.2
                cleanup(failure, encoder::submit);
                //#endif
                }
                //#endif
                //#if MC >= 1.21.6
                view = RenderSystem.getDevice().createTextureView(texture);
                //#endif
                //#else
                //$$ NativeImage owned = new NativeImage(width, height, false);
                //$$ try {
                //$$     owned.copyFrom(pixels);
                //$$     texture = new DynamicTexture(owned);
                //$$ } catch (RuntimeException | Error failure) { closeOnFailure(owned, failure); throw failure; }
                //#endif
            } catch (RuntimeException | Error failure) {
                closeOnFailure(this, failure);
                throw failure;
            }
        }
        void sampler(ModelCommand.Sampler value) {
            if (value.equals(settings)) return;
            validateSampler(value);
            //#if MC >= 1.21.11
            sampling = samplers.computeIfAbsent(value, key -> RenderSystem.getDevice().createSampler(address(key.wrapS()), address(key.wrapT()), filter(key.minFilter()), filter(key.magFilter()), 1, OptionalDouble.of(0)));
            //#elseif MC >= 1.21.5
            //$$ texture.setAddressMode(address(value.wrapS()), address(value.wrapT()));
            //$$ texture.setTextureFilter(filter(value.minFilter()), filter(value.magFilter()), false);
            //#else
            //$$ texture.bind();
            //$$ GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, value.minFilter());
            //$$ GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, value.magFilter());
            //$$ GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, value.wrapS());
            //$$ GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, value.wrapT());
            //#endif
            settings = value;
        }
        @Override public void close() {
            List<AutoCloseable> resources = new ArrayList<>();
            //#if MC >= 1.21.6
            resources.add(view); view = null;
            //#endif
            resources.add(texture); texture = null;
            closeAll(resources);
        }
    }
    //#if MC >= 1.21.5
    private static FilterMode filter(int value) {
        return switch (value) {
            case GL11.GL_NEAREST -> FilterMode.NEAREST;
            case GL11.GL_LINEAR -> FilterMode.LINEAR;
            default -> throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Native Texture Filter Is Unavailable");
        };
    }
    private static AddressMode address(int value) {
        return switch (value) {
            case GL11.GL_REPEAT -> AddressMode.REPEAT;
            case GL11.GL_CLAMP_TO_EDGE -> AddressMode.CLAMP_TO_EDGE;
            default -> throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Native Texture Wrap Is Unavailable");
        };
    }
    private static GpuTexture colorTexture(int width, int height) {
        //#if MC >= 26.2
        return RenderSystem.getDevice().createTexture(() -> "Remodel Color", 15, GpuFormat.RGBA8_UNORM, width, height, 1, 1);
        //#elseif MC >= 1.21.6
        //$$ return RenderSystem.getDevice().createTexture(() -> "Remodel Color", 15, TextureFormat.RGBA8, width, height, 1, 1);
        //#else
        //$$ return RenderSystem.getDevice().createTexture(() -> "Remodel Color", TextureFormat.RGBA8, width, height, 1);
        //#endif
    }
    private static GpuTexture depthTexture(int width, int height) {
        //#if MC >= 26.2
        return RenderSystem.getDevice().createTexture(() -> "Remodel Depth", 15, GpuFormat.D32_FLOAT, width, height, 1, 1);
        //#elseif MC >= 1.21.6
        //$$ return RenderSystem.getDevice().createTexture(() -> "Remodel Depth", 15, TextureFormat.DEPTH32, width, height, 1, 1);
        //#else
        //$$ return RenderSystem.getDevice().createTexture(() -> "Remodel Depth", TextureFormat.DEPTH32, width, height, 1);
        //#endif
    }
    //#endif
    //#if MC < 1.21.5
    //$$ private static final class LegacyTarget extends RenderTarget {
    //$$     LegacyTarget() { super(true); }
    //$$ }
    //#endif
    //#if MC >= 1.21.6 && MC26_4 <= 1
    private final class Scratch implements AutoCloseable {
        final long bytes;
        int pins;
        GpuTexture color, depth;
        Scratch(int width, int height) {
            bytes = (long) width * height * 8;
            try { color = colorTexture(width, height); depth = depthTexture(width, height); }
            catch (RuntimeException | Error failure) { closeOnFailure(this, failure); throw failure; }
        }
        @Override public void close() {
            GpuTexture ownedColor = color, ownedDepth = depth;
            color = depth = null;
            List<AutoCloseable> owned = new ArrayList<>();
            owned.add(ownedColor); owned.add(ownedDepth);
            closeAll(owned);
        }
    }
    private Scratch scratch(int width, int height) {
        Size size = new Size(width, height);
        Scratch resident = scratchTargets.get(size);
        if (resident == null) {
            targetSpace((long) width * height * 8);
            resident = new Scratch(width, height);
            try { scratchTargets.put(size, resident); }
            catch (RuntimeException | Error failure) { closeOnFailure(resident, failure); throw failure; }
            targetBytes += resident.bytes;
        }
        return resident;
    }
    //#endif
    //#if MC >= 1.21.6
    private static final class UniformBlock implements AutoCloseable {
        GpuBuffer buffer;
        final int slots, stride;
        UniformBlock(int slots, int stride) {
            this.slots = slots; this.stride = stride;
            buffer = RenderSystem.getDevice().createBuffer(() -> "Remodel Uniforms", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, Math.toIntExact((long) slots * stride));
        }
        @Override public void close() {
            GpuBuffer owned = buffer;
            buffer = null;
            if (owned != null) owned.close();
        }
    }
    //#endif
    final class Target implements AutoCloseable {
        final int width, height;
        long bytes;
        boolean used;
        //#if MC >= 1.21.5
        GpuTexture color, depth;
        //#if MC26_4 <= 1
        GpuTexture scratchColor, scratchDepth;
        //#endif
        //#if MC >= 1.21.6
        GpuTextureView colorView, depthView;
        final List<UniformBlock> uniformBlocks = new ArrayList<>();
        int uniformSlots, uniformUsed;
        int cursorX, cursorY, rowHeight;
        private ByteBuffer uniformData;
        //#endif
        //#else
        //$$ RenderTarget target;
        //#endif
        Target(int width, int height) {
            this.width = width; this.height = height; bytes = (long) width * height * 8;
            try {
            //#if MC >= 1.21.5
            color = colorTexture(width, height); depth = depthTexture(width, height);
            //#if MC >= 1.21.6
            colorView = RenderSystem.getDevice().createTextureView(color); depthView = RenderSystem.getDevice().createTextureView(depth);
            //#endif
            //#else
            //$$ target = new LegacyTarget();
            //#if MC >= 1.21.4
            //$$ target.resize(width, height);
            //#else
            //$$ target.resize(width, height, Minecraft.ON_OSX);
            //#endif
            //#endif
            } catch (RuntimeException | Error failure) {
                closeOnFailure(this, failure);
                throw failure;
            }
        }
        //#if MC >= 1.21.6
        Allocation allocate(int width, int height) {
            int x = cursorX, y = cursorY, row = rowHeight;
            if (width + 2 > this.width || height + 2 > this.height) return null;
            if (x + width + 2 > this.width) { x = 0; y += row; row = 0; }
            if (y + height + 2 > this.height) return null;
            Allocation allocation = new Allocation(this, x + 1, y + 1, width, height, used, cursorX, cursorY, rowHeight, uniformUsed);
            cursorX = x + width + 2; cursorY = y; rowHeight = Math.max(row, height + 2); used = true;
            return allocation;
        }
        //#endif
        //#if MC >= 1.21.5 && MC < 1.21.6
        //$$ void scratch() {
        //$$     if (scratchColor != null) return;
        //$$     long extra = (long) width * height * 8;
        //$$     targetSpace(extra);
        //$$     GpuTexture color = colorTexture(width, height);
        //$$     try { scratchDepth = depthTexture(width, height); }
        //$$     catch (RuntimeException | Error failure) { closeOnFailure(color, failure); throw failure; }
        //$$     scratchColor = color;
        //$$     bytes += extra; targetBytes += extra;
        //$$ }
        //#endif
        //#if MC >= 1.21.6
        void uniforms(int slots) {
            if (slots <= uniformSlots) return;
            //#if MC >= 26.2
            int alignment = RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment();
            //#else
            //$$ int alignment = RenderSystem.getDevice().getUniformOffsetAlignment();
            //#endif
            if (alignment <= 0 || alignment > TARGET_LIMIT) throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Native Uniform Alignment Is Unavailable");
            int stride = Math.toIntExact(((long) MinecraftModelShader.UNIFORM_BYTES + alignment - 1) / alignment * alignment);
            while (slots > uniformSlots) {
                int count = Math.max(256, Math.min(8192, slots - uniformSlots));
                long size = (long) stride * count;
                targetSpace(size);
                UniformBlock block = new UniformBlock(count, stride);
                try { uniformBlocks.add(block); }
                catch (RuntimeException | Error failure) { closeOnFailure(block, failure); throw failure; }
                uniformSlots += count;
                bytes += size; targetBytes += size;
            }
        }
        void uploadUniforms(List<PreparedCommand> commands, CommandEncoder encoder) {
            UniformBlock selected = null;
            int index = 0, start = 0, first = 0, count = 0;
            for (PreparedCommand command : commands) {
                if (!(command instanceof PreparedDraw draw)) continue;
                int slot = draw.slot();
                if (slot < 0 || slot >= uniformUsed) throw new CaptureException(CaptureException.Reason.STATE, "Reserved Model Uniform Slot Is Unavailable");
                if (selected == null || slot >= start + selected.slots) {
                    if (count != 0) uploadUniforms(selected, first, count, encoder);
                    count = 0;
                    if (selected != null) start += selected.slots;
                    selected = null;
                    while (index < uniformBlocks.size()) {
                        UniformBlock block = uniformBlocks.get(index++);
                        if (slot < start + block.slots) { selected = block; break; }
                        start += block.slots;
                    }
                    if (selected == null || slot >= start + selected.slots) throw new CaptureException(CaptureException.Reason.STATE, "Reserved Model Uniforms Are Missing");
                    int capacity = Math.multiplyExact(Math.min(32, selected.slots), selected.stride);
                    if (uniformData == null || uniformData.capacity() < capacity) uniformData = ByteBuffer.allocateDirect(capacity).order(ByteOrder.nativeOrder());
                }
                if (count == 0) {
                    uniformData.clear();
                    first = slot - start;
                }
                uniformData.position(count * selected.stride);
                uniformData.asFloatBuffer().put(draw.parameters());
                if (++count == 32) {
                    uploadUniforms(selected, first, count, encoder);
                    count = 0;
                }
            }
            if (count != 0) uploadUniforms(selected, first, count, encoder);
        }
        private void uploadUniforms(UniformBlock block, int first, int count, CommandEncoder encoder) {
            int bytes = Math.addExact(Math.multiplyExact(count - 1, block.stride), MinecraftModelShader.UNIFORM_BYTES);
            uniformData.position(0).limit(bytes);
            //#if MC >= 1.21.11
            GpuBufferSlice slice = block.buffer.slice((long) first * block.stride, bytes);
            //#else
            //$$ GpuBufferSlice slice = block.buffer.slice(first * block.stride, bytes);
            //#endif
            encoder.writeToBuffer(slice, uniformData);
        }
        GpuBufferSlice uniform(int slot) {
            if (slot < 0 || slot >= uniformUsed) throw new CaptureException(CaptureException.Reason.STATE, "Reserved Model Uniform Slot Is Unavailable");
            UniformBlock selected = null;
            for (UniformBlock block : uniformBlocks) {
                if (slot < block.slots) { selected = block; break; }
                slot -= block.slots;
            }
            if (selected == null) throw new CaptureException(CaptureException.Reason.STATE, "Reserved Model Uniforms Are Missing");
            //#if MC >= 1.21.11
            GpuBufferSlice slice = selected.buffer.slice((long) slot * selected.stride, MinecraftModelShader.UNIFORM_BYTES);
            //#else
            //$$ GpuBufferSlice slice = selected.buffer.slice(slot * selected.stride, MinecraftModelShader.UNIFORM_BYTES);
            //#endif
            return slice;
        }
        //#endif
        @Override public void close() {
            //#if MC >= 1.21.5
            List<AutoCloseable> resources = new ArrayList<>();
            //#if MC >= 1.21.6
            resources.addAll(uniformBlocks); uniformBlocks.clear();
            uniformData = null;
            resources.add(colorView); colorView = null;
            resources.add(depthView); depthView = null;
            //#endif
            resources.add(color); color = null;
            resources.add(depth); depth = null;
            //#if MC < 1.21.6
            //$$ resources.add(scratchColor);
            //$$ resources.add(scratchDepth);
            //#endif
            //#if MC26_4 <= 1
            scratchColor = scratchDepth = null;
            //#endif
            closeAll(resources);
            //#else
            //$$ if (target != null) {
            //$$     var owned = target;
            //$$     target = null;
            //$$     owned.destroyBuffers();
            //$$ }
            //#endif
        }
    }
}
