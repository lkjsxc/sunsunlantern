package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.blaze3d.vertex.PoseStack;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import io.github.lkjsxc.sunsunlantern.atmosphere.ViewCelestial;
import com.mojang.math.Axis;
import net.minecraft.world.level.MoonPhase;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Unique;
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

    @Unique private static final Quaternionf lantern$orbitRotation = new Quaternionf();
    @Unique private static final MoonPhase[] lantern$phases = MoonPhase.values();

    // SkyRenderer has already rotated the pose by -90 degrees about Y. Map the
    // authoritative world direction into that frame, then rotate the +Y quad.
    @WrapOperation(method = "renderSunMoonAndStars", at = @At(value = "INVOKE", ordinal = 0,
        target = "Lcom/mojang/blaze3d/vertex/PoseStack;rotate(Lcom/mojang/math/Axis;F)V"))
    private void lantern$sunOrbit(PoseStack pose, Axis axis, float angle, Operation<Void> original) {
        if (!ViewCelestial.bridged() || !AtmosphereRenderer.active()) {
            original.call(pose, axis, angle);
            return;
        }
        var sky = ViewCelestial.state();
        pose.rotate(lantern$orbitRotation.rotationTo(0, 1, 0, (float) sky.sunZ(), (float) sky.sunY(), (float) -sky.sunX()));
    }

    @WrapOperation(method = "renderSunMoonAndStars", at = @At(value = "INVOKE", ordinal = 1,
        target = "Lcom/mojang/blaze3d/vertex/PoseStack;rotate(Lcom/mojang/math/Axis;F)V"))
    private void lantern$moonOrbit(PoseStack pose, Axis axis, float angle, Operation<Void> original) {
        if (!ViewCelestial.bridged() || !AtmosphereRenderer.active()) {
            original.call(pose, axis, angle);
            return;
        }
        var sky = ViewCelestial.state();
        pose.rotate(lantern$orbitRotation.rotationTo(0, 1, 0, (float) sky.moonZ(), (float) sky.moonY(), (float) -sky.moonX()));
    }

    @WrapOperation(method = "renderSunMoonAndStars", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/SkyRenderer;renderMoon(Lcom/mojang/renderpearl/api/commands/RenderPass;"
            + "Lnet/minecraft/world/level/MoonPhase;FLcom/mojang/blaze3d/vertex/PoseStack;)V"))
    private void lantern$moonPhase(SkyRenderer renderer, RenderPass pass, MoonPhase phase, float alpha,
        PoseStack pose, Operation<Void> original) {
        original.call(renderer, pass, ViewCelestial.bridged() && AtmosphereRenderer.active()
            ? lantern$phases[ViewCelestial.state().phaseIndex()] : phase, alpha, pose);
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
