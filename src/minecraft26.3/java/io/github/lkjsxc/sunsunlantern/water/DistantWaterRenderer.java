package io.github.lkjsxc.sunsunlantern.water;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;

/** The optional DH adapter shares optics, but samples its own opaque LOD scene and projection. */
public final class DistantWaterRenderer {
    public static final Identifier SHADER = Identifier.fromNamespaceAndPath("sunsunlantern", "core/dh_water");
    private static final WaterRenderer.SceneCopy DEPTH = new WaterRenderer.SceneCopy("Lantern DH opaque depth");
    private static final WaterRenderer.SceneCopy COLOR = new WaterRenderer.SceneCopy("Lantern DH opaque color");
    private static final Matrix4f CLIP_TO_WORLD = new Matrix4f();
    private static final Map<RenderPipeline, Variant> VARIANTS = new IdentityHashMap<>();
    private static final BindGroupLayout WATER_LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternDistantWater", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternDistantDepth", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternDistantColor", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();
    private static GpuBufferSlice frame;
    private static boolean logged;

    private DistantWaterRenderer() {}

    public static void prepare(GpuTexture depth, GpuTexture color, Matrix4fc worldToClip) {
        end();
        if (!WaterRenderer.eligible() || depth == null || color == null) return;
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        DEPTH.copy(encoder, depth);
        COLOR.copy(encoder, color);
        worldToClip.invert(CLIP_TO_WORLD);
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(144);
            worldToClip.get(bytes);
            CLIP_TO_WORLD.get(64, bytes);
            bytes.position(128);
            var phase = AtmosphereRenderer.waterPhase();
            bytes.putFloat(phase.x()).putFloat(phase.y()).putFloat(phase.z()).putFloat(phase.w()).flip();
            frame = encoder.transientMemory().uploadGpu(bytes,
                device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        }
    }

    public static boolean bind(RenderPass pass, RenderPipeline original) {
        if (frame == null || !original.getLocation().getPath().endsWith("transparent_terrain")) return false;
        var variant = VARIANTS.computeIfAbsent(original, Variant::new);
        var compiled = RenderSystem.getCompiledPipelineNullable(variant);
        if (compiled == null) return false;
        pass.setPipeline(compiled);
        AtmosphereRenderer.bind(pass);
        pass.setUniform("LanternDistantWater", frame);
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        pass.setUniform("LanternDistantDepth", DEPTH.view, nearest);
        pass.setUniform("LanternDistantColor", COLOR.view, nearest);
        if (!logged) {
            logged = true;
            LanternClient.LOGGER.info("Distant Horizons water optics ready on {}", RenderSystem.getDevice().getDeviceInfo().backendName());
        }
        return true;
    }

    public static void end() {
        frame = null;
    }

    public static void close() {
        end();
        DEPTH.close();
        COLOR.close();
    }

    private static final class Variant extends RenderPipeline {
        private Variant(RenderPipeline original) {
            super(Identifier.fromNamespaceAndPath("sunsunlantern", "dh/" + original.getLocation().getPath()),
                Map.of(ShaderType.VERTEX, SHADER, ShaderType.FRAGMENT, SHADER), original.getShaderDefines(),
                layouts(original), original.getColorTargetStates().toArray(ColorTargetState[]::new),
                original.getDepthStencilState(), original.getPolygonMode(), original.isCull(),
                original.getVertexFormatBindings().toArray(VertexFormat[]::new), original.getPrimitiveTopology(),
                original.pushConstantSize(), original.getSortKey());
        }
        private static ArrayList<BindGroupLayout> layouts(RenderPipeline original) {
            var layouts = new ArrayList<>(original.getBindGroupLayouts());
            layouts.add(AtmosphereRenderer.FRAME_LAYOUT);
            layouts.add(WATER_LAYOUT);
            return layouts;
        }
    }
}
