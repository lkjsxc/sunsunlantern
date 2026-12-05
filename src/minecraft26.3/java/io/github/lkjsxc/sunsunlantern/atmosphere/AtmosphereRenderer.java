package io.github.lkjsxc.sunsunlantern.atmosphere;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.settings.WaterMode;
import io.github.lkjsxc.sunsunlantern.shadow.ShadowClient;
import io.github.lkjsxc.sunsunlantern.InspectionLayer;
import io.github.lkjsxc.sunsunlantern.core.FarOptics;
import io.github.lkjsxc.sunsunlantern.core.CelestialUniforms;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import io.github.lkjsxc.sunsunlantern.far.FarFrameView;
import io.github.lkjsxc.sunsunlantern.shadow.ShadowRenderer;
import io.github.lkjsxc.sunsunlantern.water.UnderwaterRenderer;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;

public final class AtmosphereRenderer {
    static final String UNIFORM = "LanternAtmosphere";
    public static final BindGroupLayout FRAME_LAYOUT = BindGroupLayout.builder()
        .withUniform(UNIFORM, UniformType.UNIFORM_BUFFER)
        .build();
    public static final RenderPipeline SKY = pipeline("sky", true, false, false);
    public static final RenderPipeline OPAQUE_SKY = pipeline("opaque_sky", true, true, false);
    public static final RenderPipeline HAZE = pipeline("haze", false, false, false);
    public static final RenderPipeline FOG_INSPECTION = pipeline("fog_inspection", false, true, true);

    public static final RenderPipeline PREMULTIPLIED_HAZE = pipeline("premultiplied_haze", false, false, false);
    public static final RenderPipeline PREMULTIPLIED_INSPECTION = pipeline("premultiplied_inspection", false, false, true);

    private static final Matrix4f NEAR_CLIP_TO_WORLD = new Matrix4f();
    private static final Vector4f WATER_PHASE = new Vector4f();
    private static final Vector4f CAMERA_IN_VOLUME = new Vector4f();
    private static SectionPos volumeOrigin;
    private static float sunX;
    private static float sunY, sunPower;
    private static float daylight, openAir;
    private static float cameraHeight;
    private static float weather, nearFogStart, nearFogEnd;
    private static GpuBufferSlice nearFrame;
    private static boolean renderAtmosphere;
    private static boolean logged;
    private static boolean loggedDistant;
    private static boolean loggedDistantInspection;

    private AtmosphereRenderer() {}

    private static RenderPipeline pipeline(String name, boolean sky, boolean opaque, boolean inspection) {
        var shader = Identifier.fromNamespaceAndPath("sunsunlantern", "core/atmosphere");
        boolean premultiplied = name.startsWith("premultiplied");
        var blend = opaque ? Optional.<BlendFunction>empty()
            : Optional.of(new BlendFunction(premultiplied ? BlendFactor.DST_ALPHA : BlendFactor.SRC_ALPHA,
                inspection ? BlendFactor.ZERO : BlendFactor.ONE_MINUS_SRC_ALPHA));
        var builder = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("sunsunlantern", "pipeline/" + name))
            .withVertexShader(shader)
            .withFragmentShader(shader)
            .withBindGroupLayout(FRAME_LAYOUT)
            .withColorTargetState(new ColorTargetState(blend, GpuFormat.RGBA8_UNORM,
                opaque && !inspection ? ColorTargetState.WRITE_ALL : ColorTargetState.WRITE_COLOR))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withCull(false);
        if (sky) {
            builder.withShaderDefine("LANTERN_SKY")
                .withDepthStencilState(Optional.ofNullable(RenderPipelines.SKY.getDepthStencilState()));
        } else {
            builder.withBindGroupLayout(BindGroupLayout.builder()
                .withUniform("AtmosphereDepth", UniformType.COMBINED_IMAGE_SAMPLER)
                .withUniform("WorldBlocks", UniformType.COMBINED_IMAGE_SAMPLER)
                .build());
        }
        if (premultiplied) builder.withShaderDefine("LANTERN_PREMULTIPLIED");
        if (inspection) builder.withShaderDefine("LANTERN_FOG_INSPECTION");
        return builder.build();
    }

    public static void begin(LevelRenderState state, Matrix4fc projection, boolean drawSky) {
        var mc = Minecraft.getInstance();
        var camera = state.cameraRenderState;
        boolean waterSurface = UnderwaterRenderer.replacesSurface();
        boolean skyEnabled = LanternOptions.skyEnabled() && drawSky && !waterSurface;
        boolean needsSkyFrame = ViewCelestial.bridged() || LanternOptions.water() != WaterMode.OFF
            || ShadowClient.wetness(state.worldPartialTicks) > 0.0f;
        if ((!skyEnabled && !needsSkyFrame)
            || mc.level == null || mc.level.dimension() != Level.OVERWORLD
            || state.renderWireframeTerrain || (camera.fogType != FogType.NONE && !waterSurface)
            || (mc.getCameraEntity() instanceof LivingEntity living
                && (living.hasEffect(MobEffects.BLINDNESS) || living.hasEffect(MobEffects.DARKNESS)))) {
            return;
        }
        boolean shared = ViewCelestial.bridged();
        if (shared) {
            var celestial = ViewCelestial.state();
            sunX = (float) celestial.sunX();
            sunY = (float) celestial.sunY();
            sunPower = celestial.sunPower();
        } else {
            float angle = state.skyRenderState.sunAngle;
            sunX = (float) -Math.sin(angle);
            sunY = (float) Math.cos(angle);
            sunPower = Sun.samplePower(sunY, state.skyRenderState.rainBrightness);
        }
        int skyLight = mc.level.getBrightness(LightLayer.SKY, camera.blockPos);
        renderAtmosphere = skyEnabled && (shared || sunY > 0.0f) && skyLight > 6
            && RenderSystem.getCompiledPipelineNullable(SKY) != null
            && RenderSystem.getCompiledPipelineNullable(HAZE) != null;
        if (!renderAtmosphere && !needsSkyFrame) {
            return;
        }
        openAir = Mth.smoothstep(Mth.clamp((skyLight - 6) / 6.0f, 0.0f, 1.0f));
        daylight = openAir * (shared ? ViewCelestial.state().daylight()
            : Mth.smoothstep(Mth.clamp(sunY / 0.14f, 0.0f, 1.0f)));
        cameraHeight = (float) camera.pos.y;
        double ticks = mc.level.getGameTime() + state.worldPartialTicks;
        // Share camera-relative periodic phase between the near and LOD terrain passes.
        WATER_PHASE.set((float) (camera.pos.x % 256.0), (float) (camera.pos.y % 256.0),
            (float) (camera.pos.z % 256.0), (float) (ticks % 4096.0) / 4096.0f);
        float rain = shared ? ViewCelestial.state().rain() : 1.0f - state.skyRenderState.rainBrightness;
        float thunder = shared ? ViewCelestial.state().thunder() : mc.level.getThunderLevel(state.worldPartialTicks);
        weather = Mth.clamp(rain * 0.75f + thunder * 0.25f, 0.0f, 1.0f);
        volumeOrigin = renderAtmosphere ? ShadowClient.volumeOrigin() : null;
        if (volumeOrigin != null) {
            CAMERA_IN_VOLUME.set((float) (camera.pos.x - volumeOrigin.minBlockX()),
                (float) (camera.pos.y - volumeOrigin.minBlockY()),
                (float) (camera.pos.z - volumeOrigin.minBlockZ()), mc.level.getMaxY() + 1 - volumeOrigin.minBlockY());
        }
        projection.mul(camera.viewRotationMatrix, NEAR_CLIP_TO_WORLD).invert();
        var device = RenderSystem.getDevice();
        nearFogStart = camera.fogData.renderDistanceStart;
        nearFogEnd = camera.fogData.renderDistanceEnd;
        nearFrame = upload(device.createCommandEncoder(), NEAR_CLIP_TO_WORLD,
            nearFogStart, nearFogEnd, null);
        if (renderAtmosphere && !logged) {
            logged = true;
            LanternClient.LOGGER.info("Atmosphere pass ready on {}", device.getDeviceInfo().backendName());
        }
    }

    public static void end() {
        nearFrame = null;
        renderAtmosphere = false;
        volumeOrigin = null;
    }

    public static boolean active() {
        return renderAtmosphere;
    }

    public static boolean replacesSky() {
        return active() && (ViewCelestial.bridged() ? openAir : daylight) == 1.0f && RenderSystem.getCompiledPipelineNullable(OPAQUE_SKY) != null;
    }

    public static void drawSky(RenderPass pass) {
        if (!active()) {
            return;
        }
        pass.setPipeline(RenderSystem.getCompiledPipeline(replacesSky() ? OPAQUE_SKY : SKY));
        bind(pass);
        pass.draw(3, 1, 0, 0);
    }

    public static void bind(RenderPass pass) {
        pass.setUniform(UNIFORM, nearFrame);
    }

    public static GpuBufferSlice frame() {
        return nearFrame;
    }

    public static Vector4fc waterPhase() {
        return WATER_PHASE;
    }

    public static Matrix4fc clipToWorld() {
        return NEAR_CLIP_TO_WORLD;
    }

    public static void drawHaze(GpuTextureView color, GpuTextureView depth) {
        if (active() && volumeOrigin != null) {
            var encoder = RenderSystem.getDevice().createCommandEncoder();
            // GI's terrain diagnostic already includes the vanilla fog layer.
            var pipeline = InspectionLayer.current() == InspectionLayer.FOG
                && !GiTerrain.active() ? FOG_INSPECTION : HAZE;
            if (RenderSystem.getCompiledPipelineNullable(pipeline) == null) return;
            var atlas = ShadowRenderer.prepareWorldBlocks(encoder);
            if (atlas != null) drawHaze(encoder, color, depth, nearFrame, atlas, pipeline);
        }
    }

    /** Borrowed lighting must belong to this exact view, including the frozen gain. */
    public static boolean matchesFrame(FarFrameView view) {
        return nearFrame != null && view.celestial == (ViewCelestial.bridged() ? ViewCelestial.state() : null)
            && view.exposureGain == ViewCelestial.gain();
    }

    public static boolean drawFarHaze(FarFrameView view) {
        if (!active() || !matchesFrame(view) || view.alreadyFogged || !FarOptics.canHaze(view.caps, view.alpha, volumeOrigin != null)) return false;
        boolean inspection = InspectionLayer.current() == InspectionLayer.FOG;
        boolean premultiplied = view.alpha == FarOptics.Alpha.PREMULTIPLIED;
        var pipeline = inspection ? (premultiplied ? PREMULTIPLIED_INSPECTION : FOG_INSPECTION)
            : (premultiplied ? PREMULTIPLIED_HAZE : HAZE);
        if (RenderSystem.getCompiledPipelineNullable(pipeline) == null) return false;
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        var atlas = ShadowRenderer.prepareWorldBlocks(encoder);
        if (atlas == null) return false;
        drawHaze(encoder, view.color, view.depth, upload(encoder, view.clipToWorld,
            nearFogStart, nearFogEnd, view), atlas, pipeline);
        if (!loggedDistant || inspection && !loggedDistantInspection) {
            LanternClient.LOGGER.info("Far terrain aerial perspective ready (inspection={}, alpha={}, depth={})",
                inspection, view.alpha, view.range);
            loggedDistant = true;
            loggedDistantInspection |= inspection;
        }
        return true;
    }

    private static void drawHaze(CommandEncoder encoder, GpuTextureView color, GpuTextureView depth,
        GpuBufferSlice frame, GpuTextureView atlas, RenderPipeline pipeline) {
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        try (var pass = encoder.createRenderPass(() -> "Sunsun Lantern aerial perspective", color, Optional.empty())) {
            pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
            pass.setUniform(UNIFORM, frame);
            pass.setUniform("AtmosphereDepth", depth, nearest);
            pass.setUniform("WorldBlocks", atlas, nearest);
            pass.draw(3, 1, 0, 0);
        }
    }

    private static GpuBufferSlice upload(CommandEncoder encoder, Matrix4fc clipToWorld, float fogStart, float fogEnd, FarFrameView view) {
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.calloc(144 + CelestialUniforms.ATMOSPHERE_BYTES);
            clipToWorld.get(bytes);
            bytes.position(64);
            bytes.putFloat(sunX).putFloat(sunY).putFloat(sunPower).putFloat(daylight);
            bytes.putFloat(cameraHeight).putFloat(weather).putFloat(fogStart).putFloat(fogEnd);
            if (volumeOrigin != null) {
                CAMERA_IN_VOLUME.get(96, bytes);
            }
            bytes.position(112);
            if (volumeOrigin != null) {
                ShadowRenderer.writeAtlasOffset(bytes, volumeOrigin);
            }
            bytes.position(128);
            // Scale zero selects the native RenderPearl clip convention for near geometry.
            bytes.putFloat(view == null ? 0 : view.range.scale).putFloat(view == null ? 0 : view.range.bias)
                .putFloat(view == null ? 0 : view.clearDepth).putFloat(view != null && view.providerOwnsFade ? 1 : 0);
            if (ViewCelestial.bridged()) {
                CelestialUniforms.atmosphere(bytes, ViewCelestial.state(), ViewCelestial.gain(), openAir);
            } else {
                bytes.position(bytes.capacity());
            }
            bytes.flip();
            return encoder.transientMemory().uploadGpu(bytes,
                RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        }
    }
}
