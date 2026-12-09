package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Entities and block entities drawn into the level read the solved light instead of the lightmap. */
@Mixin(PreparedRenderType.class)
abstract class EntityLightMixin {
    @WrapOperation(method = "draw", at = @At(value = "INVOKE", target =
        "Lcom/mojang/renderpearl/api/commands/RenderPass;setPipeline(Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;)V"))
    private void lantern$entityPipeline(RenderPass pass, CompiledRenderPipeline compiled, Operation<Void> original,
        @Local(argsOnly = true) RenderPipeline pipeline) {
        if (!GiTerrain.bindEntity(pass, pipeline)) {
            original.call(pass, compiled);
        }
    }
}
