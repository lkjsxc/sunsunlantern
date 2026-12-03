package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.world.level.material.FogType;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;

public final class ShadowRenderer {
    public static final RenderPipeline PIPELINE = pipeline("sun_shadow", false);
    public static final RenderPipeline ATMOSPHERE_PIPELINE = pipeline("sun_shadow_haze", true);

    private static final int FRAME_BYTES = 128;
    private static GpuTexture sceneColor;
    private static GpuTextureView sceneColorView;
    private static GpuTexture atlas;
    private static GpuTextureView atlasView;

    private ShadowRenderer() {}

    private static RenderPipeline pipeline(String name, boolean atmosphere) {
        var shader = Identifier.fromNamespaceAndPath("sunsunlantern", "core/sun_shadow");
        var builder = RenderPipeline.builder()
            .withLocation(Identifier.fromNamespaceAndPath("sunsunlantern", "pipeline/" + name))
            .withVertexShader(shader)
            .withFragmentShader(shader)
            .withBindGroupLayout(BindGroupLayout.builder()
                .withUniform("Projection", UniformType.UNIFORM_BUFFER)
                .withUniform("ShadowFrame", UniformType.UNIFORM_BUFFER)
                .withUniform("SceneColor", UniformType.COMBINED_IMAGE_SAMPLER)
                .withUniform("SceneDepth", UniformType.COMBINED_IMAGE_SAMPLER)
                .withUniform("WorldBlocks", UniformType.COMBINED_IMAGE_SAMPLER)
                .build())
            .withColorTargetState(new ColorTargetState(Optional.empty(),
                GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withCull(false);
        if (atmosphere) {
            builder.withShaderDefine("LANTERN_HAZE")
                .withBindGroupLayout(AtmosphereRenderer.FRAME_LAYOUT);
        }
        return builder.build();
    }

    public static boolean shouldDraw(LevelRenderState state) {
        var volume = ShadowClient.activeVolume();
        return volume != null && state.cameraRenderState.fogType == FogType.NONE
            && !state.renderWireframeTerrain && strength(state) > 0.0f
            && RenderSystem.getCompiledPipelineNullable(PIPELINE) != null;
    }

    public static boolean draw(LevelRenderState state, RenderTarget target) {
        var volume = ShadowClient.activeVolume();
        var origin = volume.origin();
        var camera = state.cameraRenderState;
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        var atmosphere = AtmosphereRenderer.active()
            ? RenderSystem.getCompiledPipelineNullable(ATMOSPHERE_PIPELINE) : null;
        if (atlas == null) {
            int tile = ShadowVolume.TILE_SIZE;
            atlas = device.createTexture("Sunsun Lantern world occupancy",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT,
                GpuFormat.R8_UNORM, tile * ShadowVolume.ATLAS_COLUMNS,
                tile * ShadowVolume.SLOT_COUNT / ShadowVolume.ATLAS_COLUMNS, 1, 1);
            atlasView = device.createTextureView(atlas);
            encoder.clearColorTexture(atlas, new Vector4f());
            var info = device.getDeviceInfo();
            LanternClient.LOGGER.info("Sun shadow pass ready on {} ({}, {})",
                info.backendName(), info.name(), info.driverInfo());
        }
        upload(encoder, volume);
        copySceneColor(encoder, target);

        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(FRAME_BYTES);
            camera.viewRotationMatrix.get(bytes);
            bytes.position(64);
            bytes.putFloat((float) (camera.pos.x - (origin.x() << 4)))
                .putFloat((float) (camera.pos.y - (origin.y() << 4)))
                .putFloat((float) (camera.pos.z - (origin.z() << 4))).putFloat(0);
            bytes.putInt(Math.floorMod(origin.x(), ShadowVolume.WIDTH))
                .putInt(Math.floorMod(origin.y(), ShadowVolume.HEIGHT))
                .putInt(Math.floorMod(origin.z(), ShadowVolume.WIDTH)).putInt(0);
            bytes.putInt(origin.x() << 4).putInt(origin.y() << 4).putInt(origin.z() << 4).putInt(0);
            float angle = state.skyRenderState.sunAngle;
            bytes.putFloat(-Mth.sin(angle)).putFloat(Mth.cos(angle)).putFloat(0)
                .putFloat(strength(state)).flip();
            var frame = encoder.transientMemory().uploadGpu(bytes, device.getDeviceInfo().limits().minUniformOffsetAlignment(),
                GpuBuffer.USAGE_UNIFORM);
            var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            try (var pass = encoder.createRenderPass(() -> "Sunsun Lantern direct sunlight",
                target.getColorTextureView(), Optional.empty())) {
                if (atmosphere == null) {
                    pass.setPipeline(RenderSystem.getCompiledPipeline(PIPELINE));
                } else {
                    pass.setPipeline(atmosphere);
                    AtmosphereRenderer.bind(pass);
                }
                pass.setUniform("Projection", RenderSystem.getProjectionMatrixBuffer());
                pass.setUniform("ShadowFrame", frame);
                pass.setUniform("SceneColor", sceneColorView, nearest);
                pass.setUniform("SceneDepth", target.getDepthTextureView(), nearest);
                pass.setUniform("WorldBlocks", atlasView, nearest);
                pass.draw(3, 1, 0, 0);
            }
        }
        return atmosphere != null;
    }

    private static void copySceneColor(CommandEncoder encoder, RenderTarget target) {
        var source = target.getColorTexture();
        if (sceneColor == null || sceneColor.getWidth(0) != target.width || sceneColor.getHeight(0) != target.height) {
            closeSceneColor();
            var device = RenderSystem.getDevice();
            sceneColor = device.createTexture("Sunsun Lantern opaque scene",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, source.getFormat(),
                target.width, target.height, 1, 1);
            sceneColorView = device.createTextureView(sceneColor);
        }
        encoder.copyTextureToTexture(source, sceneColor, 0, 0, 0, 0, 0, target.width, target.height);
    }

    private static void upload(CommandEncoder encoder, ShadowVolume volume) {
        int tile = ShadowVolume.TILE_SIZE;
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(tile * tile);
            for (int slot = 0; slot < ShadowVolume.SLOT_COUNT; slot++) {
                if (!volume.takeUpload(slot)) {
                    continue;
                }
                byte[] data = volume.data(slot);
                if (data == null) {
                    org.lwjgl.system.MemoryUtil.memSet(bytes, 0);
                } else {
                    bytes.put(0, data, 0, data.length);
                }
                int x = (slot % ShadowVolume.ATLAS_COLUMNS) * tile;
                int y = (slot / ShadowVolume.ATLAS_COLUMNS) * tile;
                encoder.writeToTexture(atlas, bytes, 0, 0, x, y, tile, tile);
            }
        }
    }

    private static float strength(LevelRenderState state) {
        float height = Mth.cos(state.skyRenderState.sunAngle);
        float thunder = Minecraft.getInstance().level.getThunderLevel(state.worldPartialTicks);
        return Mth.smoothstep(Mth.clamp(height / 0.18f, 0.0f, 1.0f))
            * state.skyRenderState.rainBrightness * (1.0f - 0.7f * thunder);
    }

    private static void closeSceneColor() {
        if (sceneColor != null) {
            sceneColorView.close();
            sceneColor.close();
            sceneColorView = null;
            sceneColor = null;
        }
    }

    static void close() {
        closeSceneColor();
        if (atlas != null) {
            atlasView.close();
            atlas.close();
            atlas = null;
            atlasView = null;
        }
    }
}
