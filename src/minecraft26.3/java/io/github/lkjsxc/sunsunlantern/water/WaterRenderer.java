package io.github.lkjsxc.sunsunlantern.water;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import io.github.lkjsxc.sunsunlantern.rain.RainCover;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.settings.WaterMode;
import java.nio.ByteBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;

public final class WaterRenderer {
    private static final Identifier STILL = Identifier.withDefaultNamespace("block/water_still");
    private static final Identifier FLOW = Identifier.withDefaultNamespace("block/water_flow");
    private static final Identifier OVERLAY = Identifier.withDefaultNamespace("block/water_overlay");
    private static final Matrix4f WORLD_TO_CLIP = new Matrix4f();
    private static final SceneCopy DEPTH = new SceneCopy("Lantern opaque depth");
    private static final SceneCopy COLOR = new SceneCopy("Lantern opaque water color");
    private static GpuTextureView rainCover;
    private static GpuBufferSlice frame;
    private static boolean logged;

    private WaterRenderer() {}

    public static boolean eligible() {
        return LanternOptions.water() != WaterMode.OFF && AtmosphereRenderer.frame() != null;
    }

    public static void prepare(RenderTarget target, LevelRenderState state) {
        if (!eligible()) {
            return;
        }
        var mc = Minecraft.getInstance();
        if (!(mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS) instanceof TextureAtlas atlas)) {
            return;
        }
        boolean full = LanternOptions.water() == WaterMode.FULL;
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        boolean submerged = UnderwaterRenderer.active();
        DEPTH.copy(encoder, target.getDepthTexture());
        if (!submerged) {
            COLOR.copy(encoder, target.getColorTexture());
        }

        var camera = state.cameraRenderState.pos;
        float rain = submerged ? 0.0f : mc.level.getRainLevel(state.worldPartialTicks);
        float thunder = mc.level.getThunderLevel(state.worldPartialTicks);
        rainCover = DEPTH.view;
        if (rain > 0.0f) {
            RainCover.SHARED.prepare(encoder, mc.level, state.cameraRenderState.blockPos);
            rainCover = RainCover.SHARED.view();
        }
        // Express the periodic wave phase around the camera to retain precision at large coordinates.
        double ticks = mc.level.getGameTime() + state.worldPartialTicks;
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(160);
            AtmosphereRenderer.clipToWorld().invert(WORLD_TO_CLIP).get(bytes);
            bytes.position(64);
            rect(bytes, atlas.getSprite(STILL), STILL);
            rect(bytes, atlas.getSprite(FLOW), FLOW);
            rect(bytes, atlas.getSprite(OVERLAY), OVERLAY);
            bytes.putFloat((float) (camera.x % 256.0)).putFloat((float) (camera.y % 256.0))
                .putFloat((float) (camera.z % 256.0)).putFloat((float) (ticks % 4096.0) / 4096.0f);
            bytes.putFloat(submerged ? -1.0f : full ? 1.0f : 0.0f).putFloat((float) camera.y)
                .putFloat(rain).putFloat(thunder);
            bytes.putFloat(RainCover.atlasCoordinate(camera.x)).putFloat(RainCover.atlasCoordinate(camera.z))
                .putFloat(UnderwaterRenderer.surfaceOpacity()).putFloat(0.0f).flip();
            frame = encoder.transientMemory().uploadGpu(bytes,
                device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        }
        if (!logged) {
            logged = true;
            LanternClient.LOGGER.info("Water input ready on {}", device.getDeviceInfo().backendName());
        }
    }

    private static void rect(ByteBuffer bytes, TextureAtlasSprite sprite, Identifier name) {
        if (sprite.contents().name().equals(name)) {
            bytes.putFloat(sprite.getU0()).putFloat(sprite.getV0()).putFloat(sprite.getU1()).putFloat(sprite.getV1());
        } else {
            bytes.putFloat(1).putFloat(1).putFloat(0).putFloat(0);
        }
    }

    static boolean active() {
        return frame != null;
    }

    public static GpuTextureView opaqueDepth() {
        return active() ? DEPTH.view : null;
    }

    static void bind(RenderPass pass, boolean alphaOnly) {
        AtmosphereRenderer.bind(pass);
        pass.setUniform("LanternWater", frame);
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        pass.setUniform("LanternOpaqueDepth", DEPTH.view, nearest);
        pass.setUniform("LanternRainCover", rainCover, nearest);
        if (!alphaOnly) {
            var color = UnderwaterRenderer.active() ? DEPTH.view : COLOR.view;
            pass.setUniform("LanternOpaqueColor", color, UnderwaterRenderer.active() ? nearest
                : RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        }
    }

    public static void end() {
        frame = null;
        rainCover = null;
    }

    public static void close() {
        end();
        DEPTH.close();
        COLOR.close();
    }

    private static final class SceneCopy {
        private final String name;
        private GpuTexture texture;
        private GpuTextureView view;

        private SceneCopy(String name) {
            this.name = name;
        }

        private void copy(CommandEncoder encoder, GpuTexture source) {
            int width = source.getWidth(0);
            int height = source.getHeight(0);
            if (texture == null || texture.getWidth(0) != width || texture.getHeight(0) != height
                || texture.getFormat() != source.getFormat()) {
                close();
                var device = RenderSystem.getDevice();
                texture = device.createTexture(name, GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                    source.getFormat(), width, height, 1, 1);
                view = device.createTextureView(texture);
            }
            encoder.copyTextureToTexture(source, texture, 0, 0, 0, 0, 0, width, height);
        }

        private void close() {
            if (view != null) {
                view.close();
                view = null;
            }
            if (texture != null) {
                texture.close();
                texture = null;
            }
        }
    }
}
