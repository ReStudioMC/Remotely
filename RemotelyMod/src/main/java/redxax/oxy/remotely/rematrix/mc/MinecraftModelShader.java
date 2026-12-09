package redxax.oxy.remotely.rematrix.mc;

import com.mojang.blaze3d.systems.RenderSystem;
//#if MC >= 26.4
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//$$ import com.mojang.blaze3d.pipeline.ShaderSource;
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//#endif
//#if MC >= 26.3
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
//#if MC < 26.4
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.vertex.VertexFormat;
//#endif
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
//#elseif MC >= 26.2
//$$ import com.mojang.blaze3d.GpuFormat;
//$$ import com.mojang.blaze3d.PrimitiveTopology;
//$$ import com.mojang.blaze3d.pipeline.BindGroupLayout;
//$$ import com.mojang.blaze3d.pipeline.BlendFunction;
//$$ import com.mojang.blaze3d.pipeline.ColorTargetState;
//$$ import com.mojang.blaze3d.platform.CompareOp;
//$$ import com.mojang.blaze3d.pipeline.DepthStencilState;
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//$$ import com.mojang.blaze3d.platform.BlendFactor;
//$$ import com.mojang.blaze3d.shaders.UniformType;
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//#else
//$$ import com.mojang.blaze3d.vertex.VertexFormat;
//$$ import com.mojang.blaze3d.vertex.VertexFormatElement;
//#if MC >= 1.21.5
//$$ import com.mojang.blaze3d.pipeline.BlendFunction;
//$$ import com.mojang.blaze3d.pipeline.RenderPipeline;
//#if MC >= 26.1
//$$ import com.mojang.blaze3d.pipeline.ColorTargetState;
//$$ import com.mojang.blaze3d.pipeline.DepthStencilState;
//$$ import com.mojang.blaze3d.platform.CompareOp;
//#else
//$$ import com.mojang.blaze3d.platform.DepthTestFunction;
//#endif
//$$ import com.mojang.blaze3d.platform.DestFactor;
//$$ import com.mojang.blaze3d.platform.SourceFactor;
//$$ import com.mojang.blaze3d.shaders.UniformType;
//#elseif MC >= 1.21.4
//$$ import com.mojang.blaze3d.shaders.CompiledShader;
//$$ import net.minecraft.client.renderer.CompiledShaderProgram;
//$$ import net.minecraft.client.renderer.ShaderProgramConfig;
//$$ import net.minecraft.client.renderer.ShaderManager;
//#else
//$$ import net.minecraft.client.renderer.ShaderInstance;
//$$ import net.minecraft.server.packs.resources.Resource;
//$$ import net.minecraft.server.packs.resources.ResourceProvider;
//#endif
//#endif
//#if MC >= 1.21.11 || MC >= 26.1
import net.minecraft.resources.Identifier;
//#else
//$$ import net.minecraft.resources.ResourceLocation;
//#endif
//#if MC < 1.21.1
//$$ import com.google.common.collect.ImmutableMap;
//#endif
import net.minecraft.client.Minecraft;
//#if MC >= 26.3
import net.minecraft.util.Util;
//#endif
import redxax.restudio.Remodel.graphics.CaptureException;
import redxax.restudio.Remodel.graphics.GL11;
import redxax.restudio.Remodel.graphics.ModelCommand;
import redxax.restudio.Remodel.graphics.ModelInstances;
import redxax.restudio.Remodel.graphics.RenderPending;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;

final class MinecraftModelShader implements AutoCloseable {
    static final int VECTORS = 65;
    static final int UNIFORM_BYTES = VECTORS * 16;
    static final VertexFormat FORMAT = format();
    private static Sources sources;
    //#if MC >= 1.21.5 && MC < 26.3
    //$$ private static final Map<Object, Map<Key, RenderPipeline>> PIPELINES = new WeakHashMap<>();
    //#endif
    private record Sources(String vertex, String fragment) { }
    private static Sources sources() {
        if (sources == null) sources = new Sources(source("model.vsh", true), source("model.fsh", false));
        return sources;
    }
    private final Map<Key, Program> programs = new LinkedHashMap<>(32, 0.75f, true);
    private boolean closed;
    record Key(int primitive, boolean cull, boolean blend, int source, int destination, int sourceAlpha, int destinationAlpha, boolean depth, int function, boolean write) { }
    static Key key(ModelCommand.Draw draw) {
        var material = draw.material();
        int primitive = draw.mesh().primitive();
        if (primitive == ModelCommand.Mesh.LINE_LOOP) primitive = ModelCommand.Mesh.LINES;
        boolean cull = enabled(material, GL11.GL_CULL_FACE);
        //#if MC >= 1.21.5 && MC < 26.2
        //$$ if (primitive == ModelCommand.Mesh.POINTS) { primitive = ModelCommand.Mesh.TRIANGLES; cull = false; }
        //#endif
        boolean blend = enabled(material, GL11.GL_BLEND);
        boolean depth = enabled(material, GL11.GL_DEPTH_TEST);
        return new Key(primitive, cull, blend, blend ? material.sourceBlend() : 1, blend ? material.destinationBlend() : 0,
                blend ? material.sourceAlphaBlend() : 1, blend ? material.destinationAlphaBlend() : 0, depth, depth ? material.depthFunction() : 519, depth && material.depthWrite());
    }
    static boolean enabled(ModelCommand.Material material, int capability) { return material.enabled().contains(capability); }
    Program program(Key key) {
        if (closed) throw new CaptureException(CaptureException.Reason.CLOSED, "Model Shader Released");
        Program program = programs.get(key);
        if (program != null) return program;
        if (programs.size() >= 256) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Pipeline Capacity Exceeded");
        program = new Program(key, programs.size());
        programs.put(key, program);
        return program;
    }
    static float[] parameters(ModelCommand.Draw draw, int width, int height) {
        if (width <= 0 || height <= 0) throw new CaptureException(CaptureException.Reason.VALUE, "Invalid Model Target Size");
        float[] values = new float[VECTORS * 4];
        draw.model().values().get(values, 0, 16);
        draw.projection().values().get(values, 16, 16);
        draw.textureMatrix().values().get(values, 32, 16);
        var m = draw.material();
        vector(values, 12, m.color());
        vector(values, 13, m.normal());
        vector(values, 14, m.texCoord());
        vector(values, 15, m.ambient());
        vector(values, 16, m.surface().ambient());
        vector(values, 17, m.surface().diffuse());
        vector(values, 18, m.surface().specular());
        vector(values, 19, m.surface().emission());
        values[80] = enabled(m, GL11.GL_TEXTURE_2D) && draw.texture() != null ? 1 : 0;
        values[81] = enabled(m, GL11.GL_LIGHTING) ? 1 : 0;
        values[82] = enabled(m, GL11.GL_NORMALIZE) ? 1 : 0;
        values[83] = enabled(m, GL11.GL_COLOR_MATERIAL) ? 1 : 0;
        values[84] = enabled(m, GL11.GL_ALPHA_TEST) ? m.alphaFunction() : 519;
        values[85] = m.alphaReference();
        values[86] = m.textureEnvironment();
        values[87] = m.localViewer() ? 1 : 0;
        values[88] = m.colorMode();
        values[89] = m.twoSide() ? 1 : 0;
        values[90] = m.surface().shininess();
        values[91] = m.colorFace();
        var viewport = draw.viewport();
        values[92] = (float) viewport.width() / width;
        values[93] = (float) viewport.height() / height;
        values[94] = (float) ((2d * viewport.x() + viewport.width()) / width - 1);
        values[95] = (float) ((2d * viewport.y() + viewport.height()) / height - 1);
        for (int i = 0; i < Math.min(8, m.lights().size()); i++) {
            var light = m.lights().get(i);
            int slot = 24 + i * 5;
            vector(values, slot, light.position());
            vector(values, slot + 1, light.ambient());
            vector(values, slot + 2, light.diffuse());
            vector(values, slot + 3, light.specular());
            values[(slot + 4) * 4] = light.enabled() ? 1 : 0;
        }
        values[256] = 1f / width;
        values[257] = 1f / height;
        values[258] = enabled(m, GL11.GL_DEPTH_TEST) && m.depthFunction() == 512 ? 1 : 0;
        return values;
    }
    private static void vector(float[] values, int slot, ModelCommand.Vector value) {
        int index = slot * 4;
        values[index] = value.x(); values[index + 1] = value.y(); values[index + 2] = value.z(); values[index + 3] = value.w();
    }
    private static String source(String file, boolean vertex) {
        try (InputStream input = MinecraftModelShader.class.getResourceAsStream("/assets/remotely/shaders/remodel/" + file)) {
            if (input == null) throw new CaptureException(CaptureException.Reason.RESOURCE, "Model Shader Is Unavailable: " + file);
            String text = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            String header = "#version 330\n";
            //#if MC < 1.21.6
            //$$ header = "#version 150\n";
            //#endif
            String parameters;
            //#if MC >= 1.21.6
            parameters = "layout(std140) uniform Remodel { vec4 P[" + VECTORS + "]; };\n#define p(i) P[i]\n";
            //#else
            //$$ StringBuilder declarations = new StringBuilder();
            //$$ for (int i = 0; i < VECTORS; i++) declarations.append("uniform vec4 P").append(i).append(";\n");
            //$$ declarations.append("vec4 p(int i) {\n");
            //$$ for (int i = 0; i < VECTORS; i++) declarations.append("if (i == ").append(i).append(") return P").append(i).append(";\n");
            //$$ parameters = declarations.append("return vec4(0.0); }\n").toString();
            //#endif
            String inputs = vertex ? "in vec3 Position;\nin vec3 Normal;\nin vec2 UV0;\nin vec4 Color;\nin float Inherit;\n"
                : "in vec4 frontColor;\nin vec4 backColor;\nin vec4 textureCoord;\nin vec4 originalClip;\n";
            String outputs = vertex ? "out vec4 frontColor;\nout vec4 backColor;\nout vec4 textureCoord;\nout vec4 originalClip;\n" : "out vec4 fragColor;\n";
            //#if MC >= 26.3
            header += "#extension GL_ARB_separate_shader_objects : require\n";
            inputs = locations(inputs);
            outputs = locations(outputs);
            //#endif
            String depth = "";
            //#if MC >= 26.2
            depth = "clip.z = -clip.z;\n#ifdef REMODEL_ZERO_TO_ONE\nclip.z = (clip.z + clip.w) * 0.5;\n#endif";
            //#endif
            return text.replace("@INSTANCES@", "#define INSTANCE_SAMPLE texture\n" + ModelInstances.VERTEX).replace("@HEADER@", header).replace("@PARAMETERS@", parameters).replace("@INPUTS@", inputs).replace("@OUTPUTS@", outputs).replace("@DEPTH@", depth);
        } catch (IOException failure) { throw failure("Model Shader Could Not Be Read: " + file, failure); }
    }
    private static String locations(String source) {
        StringBuilder result = new StringBuilder();
        int location = 0;
        for (String line : source.split("\n")) result.append("layout(location = ").append(location++).append(") ").append(line).append('\n');
        return result.toString();
    }
    private static VertexFormat format() {
        //#if MC >= 26.2
        return VertexFormat.builder(0).addAttribute("Position", GpuFormat.RGB32_FLOAT).addAttribute("Normal", GpuFormat.RGB32_FLOAT)
                .addAttribute("UV0", GpuFormat.RG32_FLOAT).addAttribute("Color", GpuFormat.RGBA32_FLOAT).addAttribute("Inherit", GpuFormat.R32_FLOAT).build();
        //#elseif MC >= 1.21.1
        //$$ return VertexFormat.builder().add("Position", VertexFormatElement.POSITION)
        //$$     .add("Normal", element(3))
        //$$     .add("UV0", VertexFormatElement.UV0)
        //$$     .add("Color", element(4))
        //$$     .add("Inherit", element(1)).build();
        //#else
        //$$ return new VertexFormat(ImmutableMap.of("Position", new VertexFormatElement(0, VertexFormatElement.Type.FLOAT, VertexFormatElement.Usage.POSITION, 3),
        //$$     "Normal", new VertexFormatElement(0, VertexFormatElement.Type.FLOAT, VertexFormatElement.Usage.GENERIC, 3),
        //$$     "UV0", new VertexFormatElement(0, VertexFormatElement.Type.FLOAT, VertexFormatElement.Usage.UV, 2),
        //$$     "Color", new VertexFormatElement(0, VertexFormatElement.Type.FLOAT, VertexFormatElement.Usage.GENERIC, 4),
        //$$     "Inherit", new VertexFormatElement(0, VertexFormatElement.Type.FLOAT, VertexFormatElement.Usage.GENERIC, 1)));
        //#endif
    }
    //#if MC >= 1.21.1 && MC < 26.2
    //$$ private static VertexFormatElement element(int count) {
    //$$     for (int id = 0; id < VertexFormatElement.MAX_COUNT; id++) {
    //$$         if (VertexFormatElement.byId(id) != null) continue;
    //#if MC >= 26.1
    //$$         return VertexFormatElement.register(id, 0, VertexFormatElement.Type.FLOAT, false, count);
    //#else
    //$$         return VertexFormatElement.register(id, 0, VertexFormatElement.Type.FLOAT, VertexFormatElement.Usage.GENERIC, count);
    //#endif
    //$$     }
    //$$     throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Vertex Element Capacity Exceeded");
    //$$ }
    //#endif
    private static CaptureException failure(String message, Throwable cause) {
        CaptureException failure = new CaptureException(CaptureException.Reason.RESOURCE, message);
        if (cause != null) failure.initCause(cause);
        return failure;
    }
    //#if MC >= 26.2
    private static CompareOp depth(Key key) {
        if (!key.depth()) return CompareOp.ALWAYS_PASS;
        return switch (key.function()) {
            case 512 -> CompareOp.NEVER_PASS;
            case 513 -> CompareOp.GREATER_THAN;
            case 514 -> CompareOp.EQUAL;
            case 515 -> CompareOp.GREATER_THAN_OR_EQUAL;
            case 516 -> CompareOp.LESS_THAN;
            case 517 -> CompareOp.NOT_EQUAL;
            case 518 -> CompareOp.LESS_THAN_OR_EQUAL;
            case 519 -> CompareOp.ALWAYS_PASS;
            default -> throw new CaptureException(CaptureException.Reason.VALUE, "Invalid Model Depth Function");
        };
    }
    private static BlendFactor factor(int value) {
        return switch (value) {
            case 0 -> BlendFactor.ZERO;
            case 1 -> BlendFactor.ONE;
            case 768 -> BlendFactor.SRC_COLOR;
            case 769 -> BlendFactor.ONE_MINUS_SRC_COLOR;
            case 770 -> BlendFactor.SRC_ALPHA;
            case 771 -> BlendFactor.ONE_MINUS_SRC_ALPHA;
            case 772 -> BlendFactor.DST_ALPHA;
            case 773 -> BlendFactor.ONE_MINUS_DST_ALPHA;
            case 774 -> BlendFactor.DST_COLOR;
            case 775 -> BlendFactor.ONE_MINUS_DST_COLOR;
            case 776 -> BlendFactor.SRC_ALPHA_SATURATE;
            default -> throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Model Blend Factor Is Unavailable");
        };
    }
    private static PrimitiveTopology primitive(int mode) {
        return switch (mode) {
            case 0 -> PrimitiveTopology.POINTS;
            case 1 -> PrimitiveTopology.DEBUG_LINES;
            case 3 -> PrimitiveTopology.DEBUG_LINE_STRIP;
            case 4 -> PrimitiveTopology.TRIANGLES;
            case 5 -> PrimitiveTopology.TRIANGLE_STRIP;
            case 6 -> PrimitiveTopology.TRIANGLE_FAN;
            default -> throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Model Primitive Is Unavailable");
        };
    }
    //#else
    //$$ static VertexFormat.Mode primitive(int mode) {
    //$$     return switch (mode) {
    //$$         case 1 -> VertexFormat.Mode.DEBUG_LINES;
    //$$         case 3 -> VertexFormat.Mode.DEBUG_LINE_STRIP;
    //$$         case 4 -> VertexFormat.Mode.TRIANGLES;
    //$$         case 5 -> VertexFormat.Mode.TRIANGLE_STRIP;
    //$$         case 6 -> VertexFormat.Mode.TRIANGLE_FAN;
    //$$         default -> throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Model Primitive Is Unavailable");
    //$$     };
    //$$ }
    //#if MC >= 1.21.5
    //#if MC >= 26.1
    //$$ private static CompareOp depth(Key key) {
    //$$     if (!key.depth()) return CompareOp.ALWAYS_PASS;
    //$$     return switch (key.function()) {
    //$$         case 512 -> CompareOp.NEVER_PASS;
    //$$         case 513 -> CompareOp.LESS_THAN;
    //$$         case 514 -> CompareOp.EQUAL;
    //$$         case 515 -> CompareOp.LESS_THAN_OR_EQUAL;
    //$$         case 516 -> CompareOp.GREATER_THAN;
    //$$         case 517 -> CompareOp.NOT_EQUAL;
    //$$         case 518 -> CompareOp.GREATER_THAN_OR_EQUAL;
    //$$         case 519 -> CompareOp.ALWAYS_PASS;
    //$$         default -> throw new CaptureException(CaptureException.Reason.VALUE, "Invalid Model Depth Function");
    //$$     };
    //$$ }
    //#else
    //$$ private static DepthTestFunction depth(Key key) {
    //$$     if (!key.depth()) return DepthTestFunction.NO_DEPTH_TEST;
    //$$     if (key.function() == 519 && key.write()) throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Model Always Depth Write Is Unavailable");
    //$$     return switch (key.function()) {
    //$$         case 512 -> DepthTestFunction.NO_DEPTH_TEST;
    //$$         case 513 -> DepthTestFunction.LESS_DEPTH_TEST;
    //$$         case 514 -> DepthTestFunction.EQUAL_DEPTH_TEST;
    //$$         case 515 -> DepthTestFunction.LEQUAL_DEPTH_TEST;
    //$$         case 516 -> DepthTestFunction.GREATER_DEPTH_TEST;
    //$$         case 519 -> DepthTestFunction.NO_DEPTH_TEST;
    //$$         default -> throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Model Depth Function Is Unavailable");
    //$$     };
    //$$ }
    //#endif
    //$$ private static SourceFactor source(int value) {
    //$$     return switch (value) {
    //$$         case 0 -> SourceFactor.ZERO; case 1 -> SourceFactor.ONE;
    //$$         case 768 -> SourceFactor.SRC_COLOR; case 769 -> SourceFactor.ONE_MINUS_SRC_COLOR;
    //$$         case 770 -> SourceFactor.SRC_ALPHA; case 771 -> SourceFactor.ONE_MINUS_SRC_ALPHA;
    //$$         case 772 -> SourceFactor.DST_ALPHA; case 773 -> SourceFactor.ONE_MINUS_DST_ALPHA;
    //$$         case 774 -> SourceFactor.DST_COLOR; case 775 -> SourceFactor.ONE_MINUS_DST_COLOR;
    //$$         case 776 -> SourceFactor.SRC_ALPHA_SATURATE;
    //$$         default -> throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Model Source Blend Is Unavailable");
    //$$     };
    //$$ }
    //$$ private static DestFactor destination(int value) {
    //$$     return switch (value) {
    //$$         case 0 -> DestFactor.ZERO; case 1 -> DestFactor.ONE;
    //$$         case 768 -> DestFactor.SRC_COLOR; case 769 -> DestFactor.ONE_MINUS_SRC_COLOR;
    //$$         case 770 -> DestFactor.SRC_ALPHA; case 771 -> DestFactor.ONE_MINUS_SRC_ALPHA;
    //$$         case 772 -> DestFactor.DST_ALPHA; case 773 -> DestFactor.ONE_MINUS_DST_ALPHA;
    //$$         case 774 -> DestFactor.DST_COLOR; case 775 -> DestFactor.ONE_MINUS_DST_COLOR;
    //$$         default -> throw new CaptureException(CaptureException.Reason.UNSUPPORTED, "Model Destination Blend Is Unavailable");
    //$$     };
    //$$ }
    //#endif
    //#endif
    //#if MC >= 1.21.5
    private static RenderPipeline pipeline(Key key, int index) {
        //#if MC < 26.3
        //$$ Map<Key, RenderPipeline> resident = PIPELINES.computeIfAbsent(RenderSystem.getDevice(), device -> new LinkedHashMap<>());
        //$$ RenderPipeline existing = resident.get(key);
        //$$ if (existing != null) return existing;
        //$$ if (resident.size() >= 256) throw new CaptureException(CaptureException.Reason.CAPACITY, "Model Pipeline Capacity Exceeded");
        //$$ index = resident.size();
        //#endif
        //#if MC >= 1.21.11
        var location = Identifier.fromNamespaceAndPath("remotely", "remodel/v2/" + index);
        var shader = Identifier.fromNamespaceAndPath("remotely", "remodel/model");
        //#else
        //$$ var location = ResourceLocation.fromNamespaceAndPath("remotely", "remodel/v2/" + index);
        //$$ var shader = ResourceLocation.fromNamespaceAndPath("remotely", "remodel/model");
        //#endif
        //#if MC >= 26.2
        var bindings = BindGroupLayout.builder().withUniform("Remodel", UniformType.UNIFORM_BUFFER);
        //#if MC >= 26.3
        bindings.withUniform("Sampler0", UniformType.COMBINED_IMAGE_SAMPLER);
        //#else
        //$$ bindings.withSampler("Sampler0");
        //#endif
        var builder = RenderPipeline.builder().withLocation(location).withVertexShader(shader).withFragmentShader(shader)
                .withVertexBinding(0, FORMAT).withPrimitiveTopology(primitive(key.primitive())).withCull(key.cull())
                .withBindGroupLayout(bindings.build()).withDepthStencilState(new DepthStencilState(depth(key), key.depth() && key.write()));
        builder.withColorTargetState(key.blend() ? new ColorTargetState(new BlendFunction(factor(key.source()), factor(key.destination()), factor(key.sourceAlpha()), factor(key.destinationAlpha()))) : ColorTargetState.DEFAULT);
        if (RenderSystem.getDevice().getDeviceInfo().isZZeroToOne()) builder.withShaderDefine("REMODEL_ZERO_TO_ONE");
        //#elseif MC >= 26.1
        //$$ var builder = RenderPipeline.builder().withLocation(location).withVertexShader(shader).withFragmentShader(shader)
        //$$         .withVertexFormat(FORMAT, primitive(key.primitive())).withCull(key.cull()).withSampler("Sampler0")
        //$$         .withUniform("Remodel", UniformType.UNIFORM_BUFFER).withDepthStencilState(new DepthStencilState(depth(key), key.depth() && key.write()));
        //$$ builder.withColorTargetState(key.blend() ? new ColorTargetState(new BlendFunction(source(key.source()), destination(key.destination()), source(key.sourceAlpha()), destination(key.destinationAlpha()))) : ColorTargetState.DEFAULT);
        //#else
        //$$ var builder = RenderPipeline.builder().withLocation(location).withVertexShader(shader).withFragmentShader(shader)
        //$$         .withVertexFormat(FORMAT, primitive(key.primitive())).withCull(key.cull()).withDepthTestFunction(depth(key)).withDepthWrite(key.depth() && key.write()).withSampler("Sampler0");
        //$$ if (key.blend()) builder.withBlend(new BlendFunction(source(key.source()), destination(key.destination()), source(key.sourceAlpha()), destination(key.destinationAlpha())));
        //$$ else builder.withoutBlend();
        //#if MC >= 1.21.6
        //$$ builder.withUniform("Remodel", UniformType.UNIFORM_BUFFER);
        //#else
        //$$ for (int i = 0; i < VECTORS; i++) builder.withUniform("P" + i, UniformType.VEC4);
        //#endif
        //#endif
        RenderPipeline pipeline = builder.build();
        //#if MC < 26.3
        //$$ resident.put(key, pipeline);
        //#endif
        return pipeline;
    }
    //#endif
    final class Program implements AutoCloseable {
        private boolean closed;
        //#if MC >= 26.3
        final RenderPipeline pipeline;
        final CompletableFuture<CompiledRenderPipeline.Pending> pending;
        CompiledRenderPipeline compiled;
        private CaptureException failure;
        //#elseif MC >= 1.21.5
        //$$ final RenderPipeline pipeline;
        //#elseif MC >= 1.21.4
        //$$ final CompiledShaderProgram shader;
        //$$ final CompiledShader vertex;
        //$$ final CompiledShader fragment;
        //#else
        //$$ final ShaderInstance shader;
        //#endif
        Program(Key key, int index) {
            Sources sources = sources();
            //#if MC >= 1.21.5
            pipeline = pipeline(key, index);
            //#endif
            //#if MC >= 26.3
            ShaderSource source = new ShaderSource() {
                @Override public String getShader(Identifier id, ShaderType type) { return type == ShaderType.VERTEX ? sources.vertex() : sources.fragment(); }
                @Override public CachedIncludeSource getInclude(Identifier id) { throw new IllegalArgumentException("Model Shader Has No Includes: " + id); }
                @Override public void close() { }
            };
            //#if MC26_4 >= 6
            //$$ pending = RenderSystem.getPipelineBuilder().compilePipeline(pipeline, MinecraftModelBackend.MODEL_PASS.subpass(0), source, Util.backgroundExecutor());
            //#elseif MC >= 26.4
            //$$ pending = RenderSystem.getPipelineBuilder().compilePipeline(pipeline, source, Util.backgroundExecutor());
            //#else
            pending = RenderSystem.getDevice().compilePipeline(pipeline, source, Util.backgroundExecutor());
            //#endif
            //#elseif MC >= 1.21.5
            //$$ if (!RenderSystem.getDevice().precompilePipeline(pipeline, (id, type) -> type.getName().equals("vertex") ? sources.vertex() : sources.fragment()).isValid()) {
            //$$     throw failure("Model Pipeline Could Not Be Compiled: " + pipeline.getLocation(), null);
            //$$ }
            //#elseif MC >= 1.21.4
            //$$ CompiledShader compiledVertex = null;
            //$$ CompiledShader compiledFragment = null;
            //$$ CompiledShaderProgram linked = null;
            //$$ String stage = "Vertex";
            //$$ try {
            //$$     var id = ResourceLocation.fromNamespaceAndPath("remotely", "remodel/model");
            //$$     compiledVertex = CompiledShader.compile(id, CompiledShader.Type.VERTEX, sources.vertex());
            //$$     stage = "Fragment";
            //$$     compiledFragment = CompiledShader.compile(id, CompiledShader.Type.FRAGMENT, sources.fragment());
            //$$     stage = "Link";
            //$$     linked = CompiledShaderProgram.link(compiledVertex, compiledFragment, FORMAT);
            //$$     List<ShaderProgramConfig.Uniform> uniforms = new ArrayList<>();
            //$$     for (int i = 0; i < VECTORS; i++) uniforms.add(new ShaderProgramConfig.Uniform("P" + i, "float", 4, List.of(0f, 0f, 0f, 0f)));
            //$$     stage = "Uniforms";
            //$$     linked.setupUniforms(uniforms, List.of(new ShaderProgramConfig.Sampler("Sampler0")));
            //$$ } catch (ShaderManager.CompilationException | RuntimeException failure) {
            //$$     if (linked != null) linked.close();
            //$$     if (compiledFragment != null) compiledFragment.close();
            //$$     if (compiledVertex != null) compiledVertex.close();
            //$$     throw failure("Model Shader " + stage + " Could Not Be Compiled", failure);
            //$$ }
            //$$ vertex = compiledVertex;
            //$$ fragment = compiledFragment;
            //$$ shader = linked;
            //#else
            //$$ try {
            //$$     String config = config();
            //$$     ResourceProvider resources = id -> {
            //$$         String path = id.getPath();
            //$$         String content;
            //$$         if (path.equals("shaders/core/remotely_remodel_model.vsh")) content = sources.vertex();
            //$$         else if (path.equals("shaders/core/remotely_remodel_model.fsh")) content = sources.fragment();
            //$$         else if (path.equals("shaders/core/remotely_remodel_model.json")) content = config;
            //$$         else return Optional.empty();
            //$$         return Optional.of(new Resource(Minecraft.getInstance().getVanillaPackResources(), () -> new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8))));
            //$$     };
            //$$     shader = new ShaderInstance(resources, "remotely_remodel_model", FORMAT);
            //$$ } catch (IOException failure) { throw failure("Model Shader Could Not Be Compiled", failure); }
            //#endif
        }
        //#if MC >= 26.3
        CompiledRenderPipeline compiled() {
            if (closed) throw new CaptureException(CaptureException.Reason.CLOSED, "Model Pipeline Released");
            if (failure != null) throw failure;
            if (compiled != null) return compiled;
            if (!pending.isDone()) throw new RenderPending();
            try {
                compiled = pending.join().finishCompile();
                if (compiled == null) throw failure("Model Pipeline Could Not Be Compiled: " + pipeline.getLocation(), null);
                return compiled;
            } catch (CompletionException cause) {
                failure = failure("Model Pipeline Could Not Be Compiled: " + pipeline.getLocation(), cause.getCause());
                throw failure;
            } catch (RuntimeException cause) {
                failure = cause instanceof CaptureException captured ? captured : failure("Model Pipeline Could Not Be Finished: " + pipeline.getLocation(), cause);
                throw failure;
            }
        }
        //#endif
        @Override public void close() {
            if (closed) return;
            closed = true;
            //#if MC >= 26.3
            if (compiled != null) compiled.close();
            else if (failure == null) pending.thenAccept(value -> Minecraft.getInstance().execute(() -> {
                CompiledRenderPipeline pipeline = value.finishCompile();
                if (pipeline != null) pipeline.close();
            }));
            //#elseif MC < 1.21.5
            //$$ shader.close();
            //#if MC >= 1.21.4
            //$$ vertex.close();
            //$$ fragment.close();
            //#endif
            //#endif
        }
    }
    //#if MC < 1.21.4
    //$$ private static String config() {
    //$$     StringBuilder json = new StringBuilder("{\"vertex\":\"remotely_remodel_model\",\"fragment\":\"remotely_remodel_model\",\"attributes\":[\"Position\",\"Normal\",\"UV0\",\"Color\",\"Inherit\"],\"samplers\":[{\"name\":\"Sampler0\"}],\"uniforms\":[");
    //$$     for (int i = 0; i < VECTORS; i++) {
    //$$         if (i > 0) json.append(',');
    //$$         json.append("{\"name\":\"P").append(i).append("\",\"type\":\"float\",\"count\":4,\"values\":[0,0,0,0]}");
    //$$     }
    //$$     return json.append("]}").toString();
    //$$ }
    //#endif
    void reload() {
        if (closed) throw new CaptureException(CaptureException.Reason.CLOSED, "Model Shader Released");
        programs.values().forEach(Program::close);
        programs.clear();
    }
    @Override public void close() {
        if (closed) return;
        reload();
        closed = true;
    }
}
