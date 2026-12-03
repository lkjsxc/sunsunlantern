package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import io.github.lkjsxc.sunsunlantern.atmosphere.CloudTintPipelines;
import net.minecraft.client.renderer.CloudRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(CloudRenderer.class)
abstract class AtmosphereCloudMixin {
    @WrapOperation(method = "render(Lcom/mojang/renderpearl/api/commands/RenderPass;"
        + "Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)V",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/commands/RenderPass;setPipeline("
            + "Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;)V"))
    private void lantern$tintClouds(RenderPass pass, CompiledRenderPipeline compiled,
        Operation<Void> original, @Local(argsOnly = true) RenderPipeline pipeline) {
        if (!CloudTintPipelines.bindTinted(pass, pipeline)) {
            original.call(pass, compiled);
        }
    }
}
