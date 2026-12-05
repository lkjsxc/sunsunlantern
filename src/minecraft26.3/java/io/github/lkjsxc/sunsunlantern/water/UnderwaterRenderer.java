package io.github.lkjsxc.sunsunlantern.water;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import io.github.lkjsxc.sunsunlantern.settings.WaterMode;
import io.github.lkjsxc.sunsunlantern.shadow.ShadowRenderer;
import io.github.lkjsxc.sunsunlantern.far.FarTerrain;
import java.nio.ByteBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FogType;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;

public final class UnderwaterRenderer {
    private static final Matrix4f CLIP_TO_WORLD = new Matrix4f();
    private static GpuBufferSlice frame;
    private static WaterMode mode = WaterMode.OFF;
    private static float surfaceOpacity = 1.0f;
    private static float surfaceDepth;

    private UnderwaterRenderer() {}

    public static GpuBufferSlice begin(LevelRenderState state, Matrix4fc projection, GpuBufferSlice originalFog) {
        var client = Minecraft.getInstance();
        var level = client.level;
        var camera = state.cameraRenderState;
        var requested = LanternOptions.water();
        if (!FarTerrain.supportsUnderwater() || requested == WaterMode.OFF || camera.fogType != FogType.WATER || state.renderWireframeTerrain
            || level == null || level.dimension() != Level.OVERWORLD || !ShadowRenderer.supportsUnderwater(requested)) {
            return originalFog;
        }
        var living = client.getCameraEntity() instanceof LivingEntity entity ? entity : null;
        if (living != null && (living.hasEffect(MobEffects.BLINDNESS) || living.hasEffect(MobEffects.DARKNESS))) {
            return originalFog;
        }

        var surface = new BlockPos.MutableBlockPos().set(camera.blockPos);
        var water = level.getFluidState(surface);
        if (!water.is(FluidTags.WATER)) {
            return originalFog;
        }
        float immersion = (float) (surface.getY() + water.getHeight(level, surface) - camera.pos.y);
        if (immersion <= 0.0f) {
            return originalFog;
        }
        float depth = immersion;
        float exposure = 0.0f;
        boolean openSky = false;
        for (int i = 0; i < 64; i++) {
            var above = surface.move(0, 1, 0);
            var next = level.getFluidState(above);
            if (!next.is(FluidTags.WATER)) {
                exposure = Mth.smoothstep(level.getBrightness(LightLayer.SKY, above) / 15.0f);
                openSky = level.canSeeSky(above);
                break;
            }
            depth = (float) (above.getY() + next.getHeight(level, above) - camera.pos.y);
        }

        var fog = camera.fogData;
        float vision = 1.0f;
        if (living != null) {
            vision += 0.12f * (float) living.getAttributeValue(Attributes.OXYGEN_BONUS);
            if (living.hasEffect(MobEffects.WATER_BREATHING)) vision += 0.20f;
            if (living.hasEffect(MobEffects.CONDUIT_POWER)) vision += 0.35f;
        }
        float fogEnd = Math.max(1.0f, fog.environmentalEnd) * vision;
        int waterColor = BiomeColors.getAverageWaterColor(level, camera.blockPos);
        var attributes = client.gameRenderer.mainCamera().attributeProbe();
        var waterFog = attributes.getValue(EnvironmentAttributes.WATER_FOG_COLOR, state.worldPartialTicks);
        float angle = attributes.getValue(EnvironmentAttributes.SUN_ANGLE, state.worldPartialTicks) * Mth.DEG_TO_RAD;
        float sunY = Mth.cos(angle);
        float rain = level.getRainLevel(state.worldPartialTicks);
        float sun = Mth.smoothstep(Mth.clamp(sunY / 0.18f, 0.0f, 1.0f)) * (1.0f - 0.85f * rain);
        float submersion = Mth.smoothstep(Mth.clamp(depth / 0.85f, 0.0f, 1.0f));
        float partialTick = level.tickRateManager().runsNormally() ? state.worldPartialTicks : 0.0f;
        float phase = ((level.getGameTime() & 4095) + partialTick) * (Mth.TWO_PI / 4096.0f);

        projection.mul(camera.viewRotationMatrix, CLIP_TO_WORLD).invert();
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(160);
            CLIP_TO_WORLD.get(bytes);
            bytes.position(64);
            bytes.putFloat((waterColor >> 16 & 255) / 255.0f).putFloat((waterColor >> 8 & 255) / 255.0f)
                .putFloat((waterColor & 255) / 255.0f).putFloat(submersion);
            bytes.putFloat(waterFog.x()).putFloat(waterFog.y()).putFloat(waterFog.z()).putFloat(fogEnd);
            bytes.putFloat((float) (camera.pos.x % 256.0)).putFloat(depth)
                .putFloat((float) (camera.pos.z % 256.0)).putFloat(phase);
            bytes.putFloat(-Mth.sin(angle)).putFloat(sunY).putFloat(exposure).putFloat(sun);
            bytes.putFloat(fog.environmentalStart).putFloat(fog.renderDistanceStart)
                .putFloat(fog.renderDistanceEnd).putFloat(rain);
            bytes.putFloat(fog.color.x).putFloat(fog.color.y).putFloat(fog.color.z)
                .putFloat(openSky ? 1.0f : 0.0f).flip();
            frame = upload(encoder, bytes);

            // The composite applies the environmental and render-distance terms together in the water colour.
            var worldFog = stack.malloc(48);
            worldFog.putFloat(fog.color.x).putFloat(fog.color.y).putFloat(fog.color.z).putFloat(fog.color.w)
                .putFloat(Float.MAX_VALUE).putFloat(Float.MAX_VALUE)
                .putFloat(Float.MAX_VALUE).putFloat(Float.MAX_VALUE)
                .putFloat(Float.MAX_VALUE).putFloat(Float.MAX_VALUE).putLong(0).flip();
            mode = requested;
            surfaceOpacity = requested == WaterMode.FULL ? 0.0f
                : Mth.smoothstep(Mth.clamp((depth - 0.50f) / 1.0f, 0.0f, 1.0f));
            surfaceDepth = depth;
            return upload(encoder, worldFog);
        }
    }

    private static GpuBufferSlice upload(CommandEncoder encoder, ByteBuffer data) {
        return encoder.transientMemory().uploadGpu(data,
            RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
    }

    public static boolean active() {
        return frame != null;
    }

    public static WaterMode mode() {
        return mode;
    }

    public static GpuBufferSlice frame() {
        return frame;
    }

    public static boolean replacesSurface() {
        return surfaceOpacity < 1.0f;
    }

    static float surfaceOpacity() {
        return surfaceOpacity;
    }

    static float surfaceDepth() {
        return surfaceDepth;
    }

    public static void end() {
        frame = null;
        mode = WaterMode.OFF;
        surfaceOpacity = 1.0f;
        surfaceDepth = 0.0f;
    }
}
