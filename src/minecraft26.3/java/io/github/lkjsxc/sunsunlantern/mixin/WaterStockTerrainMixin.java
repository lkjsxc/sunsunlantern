package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import io.github.lkjsxc.sunsunlantern.water.WaterPipelines;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin({ChunkSectionsToRender.DrawSeparate.class, ChunkSectionsToRender.DrawIndirect.class})
abstract class WaterStockTerrainMixin {
    @WrapOperation(method = "render", at = @At(value = "INVOKE", target =
        "Lcom/mojang/renderpearl/api/commands/RenderPass;setPipeline(Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;)V"))
    private void lantern$waterPipeline(RenderPass pass, CompiledRenderPipeline compiled, Operation<Void> original,
        @Local(argsOnly = true) ChunkSectionLayer layer, @Local(argsOnly = true, ordinal = 0) RenderPipeline separate,
        @Local(argsOnly = true, ordinal = 1) RenderPipeline indirect) {
        boolean multidraw = (Object) this instanceof ChunkSectionsToRender.DrawIndirect;
        var override = multidraw ? indirect : separate;
        var pipeline = override == null ? layer.pipeline(multidraw) : override;
        boolean bound = layer == ChunkSectionLayer.TRANSLUCENT
            ? WaterPipelines.bindStock(pass, pipeline) : GiTerrain.bind(pass, pipeline, GiTerrain.STOCK);
        if (!bound) {
            original.call(pass, compiled);
        }
    }
}
