package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.pipeline.RenderTarget;
import io.github.lkjsxc.sunsunlantern.view.TemporalResolve;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Moves the whole level view by a part of a pixel before anything reads the frame's projection, and gathers the frames. */
@Mixin(GameRenderer.class)
abstract class ViewJitterMixin {
    @Shadow @Final private GameRenderState gameRenderState;
    @Shadow public abstract RenderTarget mainRenderTarget();

    @Inject(method = "renderLevel", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)"
            + "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
    private void lantern$shiftView(CallbackInfo ci, @Local(ordinal = 0) Matrix4f projection) {
        RenderTarget target = mainRenderTarget();
        TemporalResolve.shift(projection, target.width, target.height);
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/GameRenderer;render3dHud("
            + "Lnet/minecraft/client/renderer/state/level/CameraRenderState;"
            + "Lnet/minecraft/client/renderer/state/level/PlayerRenderState;"
            + "Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V"))
    private void lantern$gatherView(CallbackInfo ci) {
        TemporalResolve.resolve(gameRenderState.levelRenderState.cameraRenderState, mainRenderTarget());
    }
}
