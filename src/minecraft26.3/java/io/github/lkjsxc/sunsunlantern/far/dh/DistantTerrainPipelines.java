package io.github.lkjsxc.sunsunlantern.far.dh;

import io.github.lkjsxc.sunsunlantern.view.BackgroundPipelines;
import io.github.lkjsxc.sunsunlantern.water.WaterRenderer;
import io.github.lkjsxc.sunsunlantern.far.FarFrameView;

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
import com.mojang.renderpearl.api.vertex.VertexFormat;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.shadow.DiffuseShaderDefines;
import io.github.lkjsxc.sunsunlantern.shadow.CoarseTerrain;
import io.github.lkjsxc.sunsunlantern.shadow.FarShadows;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.resources.Identifier;
import net.minecraft.client.Minecraft;
import com.seibel.distanthorizons.common.wrappers.world.ClientLevelWrapper;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import org.lwjgl.system.MemoryStack;

/** The optional DH adapter shares optics, but samples its own opaque LOD scene and projection. */
public final class DistantTerrainPipelines {
    public static final Identifier OPAQUE = Identifier.fromNamespaceAndPath("sunsunlantern", "core/dh_opaque");
    public static final Identifier SHADER = Identifier.fromNamespaceAndPath("sunsunlantern", "core/dh_water");
    private static final WaterRenderer.SceneCopy DEPTH = new WaterRenderer.SceneCopy("Lantern DH opaque depth");
    private static final WaterRenderer.SceneCopy COLOR = new WaterRenderer.SceneCopy("Lantern DH opaque color");
    private static final Map<RenderPipeline, Variant> VARIANTS = new IdentityHashMap<>();
    private static final BindGroupLayout WATER_LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternDistantWater", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternDistantDepth", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternDistantColor", UniformType.COMBINED_IMAGE_SAMPLER)
        .build();
    private static final BindGroupLayout MATERIAL_LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternDistantMaterial", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternFarShadow0", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternFarShadow1", UniformType.COMBINED_IMAGE_SAMPLER).build();
    private static final EDhDirection[] FACES = {
        EDhDirection.DOWN, EDhDirection.UP, EDhDirection.NORTH,
        EDhDirection.SOUTH, EDhDirection.WEST, EDhDirection.EAST
    };
    private static GpuBufferSlice frame, material;
    private static boolean logged, coarse, loggedOpaque;

    private DistantTerrainPipelines() {}

    public static void prepare(FarFrameView view) {
        end();
        if (!WaterRenderer.eligible() || !AtmosphereRenderer.matchesFrame(view)) return;
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        DEPTH.copy(encoder, view.depth.texture());
        COLOR.copy(encoder, view.color.texture());
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(160);
            view.worldToClip.get(bytes);
            view.clipToWorld.get(64, bytes);
            bytes.position(128);
            var phase = AtmosphereRenderer.waterPhase();
            bytes.putFloat(phase.x()).putFloat(phase.y()).putFloat(phase.z()).putFloat(phase.w());
            bytes.putFloat(view.range.scale).putFloat(view.range.bias).putFloat(view.clearDepth).putFloat(0).flip();
            frame = encoder.transientMemory().uploadGpu(bytes,
                device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        }
    }

    public static void prepareOpaque() {
        material = null;
        var level = Minecraft.getInstance().level;
        coarse = level != null && CoarseTerrain.ready();
        if (!coarse) return;
        // ColumnBox and the grass-side override bake this exact provider shade
        // into vColor. Undo it before applying either transport resolution.
        var wrapped = ClientLevelWrapper.getWrapper(level);
        var device = RenderSystem.getDevice();
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(32 + FarShadows.UNIFORM_BYTES);
            for (var face : FACES) {
                float shade = wrapped.getShade(face);
                if (!(shade > 0) || !Float.isFinite(shade)) {
                    coarse = false;
                    return;
                }
                bytes.putFloat(shade);
            }
            bytes.putFloat(0).putFloat(0);
            FarShadows.uniforms(bytes);
            bytes.flip();
            material = device.createCommandEncoder().transientMemory().uploadGpu(bytes,
                device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        }
    }

    public static boolean bind(RenderPass pass, RenderPipeline original) {
        boolean opaque = coarse && original.getLocation().getPath().endsWith("opaque_terrain")
            && DiffuseShaderDefines.sdrTarget(original);
        if (!opaque && (frame == null || !original.getLocation().getPath().endsWith("transparent_terrain"))) return false;
        var variant = VARIANTS.computeIfAbsent(original, Variant::new);
        var compiled = BackgroundPipelines.get(variant);
        if (compiled == null) return false;
        pass.setPipeline(compiled);
        if (opaque) {
            CoarseTerrain.bind(pass);
            pass.setUniform("LanternDistantMaterial", material);
            FarShadows.bind(pass);
            if (!loggedOpaque) {
                loggedOpaque = true;
                LanternClient.LOGGER.info("Far terrain samples the shared voxel transport; uncaptured sections use mesh fallback");
            }
            return true;
        }
        AtmosphereRenderer.bind(pass);
        pass.setUniform("LanternDistantWater", frame);
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        pass.setUniform("LanternDistantDepth", DEPTH.view(), nearest);
        pass.setUniform("LanternDistantColor", COLOR.view(), nearest);
        if (!logged) {
            logged = true;
            LanternClient.LOGGER.info("Distant Horizons water optics ready on {}", RenderSystem.getDevice().getDeviceInfo().backendName());
        }
        return true;
    }

    public static void end() {
        frame = material = null;
        coarse = false;
    }

    public static void close() {
        end();
        DEPTH.close();
        COLOR.close();
        VARIANTS.clear();
    }

    private static final class Variant extends RenderPipeline {
        private Variant(RenderPipeline original) {
            this(original, original.getLocation().getPath().endsWith("opaque_terrain") ? OPAQUE : SHADER);
        }
        private Variant(RenderPipeline original, Identifier shader) {
            super(Identifier.fromNamespaceAndPath("sunsunlantern", "dh/" + original.getLocation().getPath()),
                Map.of(ShaderType.VERTEX, shader, ShaderType.FRAGMENT, shader), shader == OPAQUE
                    ? original.getShaderDefines().withOverrides(DiffuseShaderDefines.LIGHT) : original.getShaderDefines(),
                layouts(original, shader), original.getColorTargetStates().toArray(ColorTargetState[]::new),
                original.getDepthStencilState(), original.getPolygonMode(), original.isCull(),
                original.getVertexFormatBindings().toArray(VertexFormat[]::new), original.getPrimitiveTopology(),
                original.pushConstantSize(), original.getSortKey());
        }
        private static ArrayList<BindGroupLayout> layouts(RenderPipeline original, Identifier shader) {
            var layouts = new ArrayList<>(original.getBindGroupLayouts());
            if (shader == OPAQUE) {
                layouts.add(CoarseTerrain.LAYOUT);
                layouts.add(MATERIAL_LAYOUT);
            } else {
                layouts.add(AtmosphereRenderer.FRAME_LAYOUT);
                layouts.add(WATER_LAYOUT);
            }
            return layouts;
        }
    }
}
