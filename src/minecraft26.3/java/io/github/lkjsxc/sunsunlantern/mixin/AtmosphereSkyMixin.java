package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.blaze3d.vertex.PoseStack;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import org.joml.Vector3fc;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SkyRenderer.class)
abstract class AtmosphereSkyMixin {
    @WrapOperation(method = "render", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/SkyRenderer;renderSkyDisc("
            + "Lcom/mojang/renderpearl/api/commands/RenderPass;Lorg/joml/Vector3fc;)V"))
    private void lantern$vanillaSkyDisc(SkyRenderer renderer, RenderPass pass, Vector3fc color,
        Operation<Void> original) {
        if (!AtmosphereRenderer.replacesSky()) {
            original.call(renderer, pass, color);
        }
    }

    @WrapOperation(method = "render", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/SkyRenderer;renderSunriseAndSunset("
            + "Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/blaze3d/vertex/PoseStack;"
            + "FLorg/joml/Vector4fc;)V"))
    private void lantern$vanillaSunrise(SkyRenderer renderer, RenderPass pass, PoseStack pose, float sunAngle,
        Vector4fc color, Operation<Void> original) {
        if (!AtmosphereRenderer.replacesSky()) {
            original.call(renderer, pass, pose, sunAngle, color);
        }
    }

    @Inject(method = "render", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/SkyRenderer;renderSunMoonAndStars("
            + "Lcom/mojang/renderpearl/api/commands/RenderPass;Lcom/mojang/blaze3d/vertex/PoseStack;"
            + "FFFLnet/minecraft/world/level/MoonPhase;FF)V"))
    private void lantern$drawAtmosphere(GpuBufferSlice fog, SkyRenderState sky, CallbackInfo callback,
        @Local RenderPass pass) {
        AtmosphereRenderer.drawSky(pass);
    }
}
