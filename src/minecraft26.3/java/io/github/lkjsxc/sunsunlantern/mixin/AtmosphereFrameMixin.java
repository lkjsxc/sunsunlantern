package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import io.github.lkjsxc.sunsunlantern.water.WaterRenderer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(GameRenderer.class)
abstract class AtmosphereFrameMixin {
    @Shadow @Final private GameRenderState gameRenderState;

    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/LevelRenderer;render("
            + "Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Z"
            + "Lnet/minecraft/client/renderer/state/level/CameraRenderState;"
            + "Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V"))
    private void lantern$atmosphereFrame(LevelRenderer renderer, GraphicsResourceAllocator allocator,
        boolean outline, CameraRenderState camera, GpuBufferSlice fog, Vector4f fogColor,
        boolean drawSky, boolean postEffects, Operation<Void> original, @Local(ordinal = 0) Matrix4f projection) {
        AtmosphereRenderer.begin(gameRenderState.levelRenderState, projection, drawSky);
        try {
            original.call(renderer, allocator, outline, camera, fog, fogColor, drawSky, postEffects);
        } finally {
            WaterRenderer.end();
            AtmosphereRenderer.end();
        }
    }
}
