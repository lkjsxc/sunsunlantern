package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import io.github.lkjsxc.sunsunlantern.atmosphere.ViewCelestial;
import io.github.lkjsxc.sunsunlantern.shadow.ShadowRenderer;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import io.github.lkjsxc.sunsunlantern.core.ViewExposure;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import net.minecraft.client.Minecraft;
import io.github.lkjsxc.sunsunlantern.far.FarTerrain;
import io.github.lkjsxc.sunsunlantern.water.UnderwaterRenderer;
import io.github.lkjsxc.sunsunlantern.water.WaterRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(GameRenderer.class)
abstract class AtmosphereFrameMixin {
    @Unique private final ViewExposure lantern$exposure = new ViewExposure();

    @Inject(method = "render", at = @At("HEAD"))
    private void lantern$resetExposureOnDisconnect(CallbackInfo ci) {
        if (Minecraft.getInstance().level == null) lantern$exposure.reset();
    }

    @Shadow @Final private GameRenderState gameRenderState;
    @Shadow public abstract RenderTarget mainRenderTarget();

    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/LevelRenderer;render("
            + "Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Z"
            + "Lnet/minecraft/client/renderer/state/level/CameraRenderState;"
            + "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V"))
    private void lantern$atmosphereFrame(LevelRenderer renderer, GraphicsResourceAllocator allocator,
        boolean outline, CameraRenderState camera, GpuBufferSlice fog, Vector4f fogColor,
        boolean drawSky, boolean postEffects, Operation<Void> original, @Local(ordinal = 0) Matrix4f projection) {
        var state = gameRenderState.levelRenderState;
        try {
            ViewCelestial.begin(state, lantern$exposure);
            GiTerrain.prepare(state, projection);
            ViewCelestial.freeze(GiTerrain.metering());
            GiTerrain.beginRetained(state);
            FarTerrain.beginFrame();
            var worldFog = UnderwaterRenderer.begin(state, projection, fog);
            AtmosphereRenderer.begin(state, projection, drawSky);
            original.call(renderer, allocator, outline, camera, worldFog, fogColor, drawSky, postEffects);
            if (UnderwaterRenderer.active()) {
                ShadowRenderer.draw(state, mainRenderTarget());
            }
        } finally {
            GiTerrain.end();
            FarTerrain.endFrame();
            WaterRenderer.end();
            AtmosphereRenderer.end();
            ViewCelestial.end();
        }
    }

    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/GameRenderer;render3dHud("
            + "Lnet/minecraft/client/renderer/state/level/CameraRenderState;"
            + "Lnet/minecraft/client/renderer/state/level/PlayerRenderState;"
            + "Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V"))
    private void lantern$underwaterHud(GameRenderer renderer, CameraRenderState camera, PlayerRenderState player,
        OptionsRenderState options, boolean postEffects, Operation<Void> original) {
        var overlay = player.waterOverlay;
        if (UnderwaterRenderer.active()) {
            player.waterOverlay = null;
        }
        try {
            original.call(renderer, camera, player, options, postEffects);
        } finally {
            player.waterOverlay = overlay;
            UnderwaterRenderer.end();
        }
    }
}
