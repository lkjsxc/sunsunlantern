package io.github.lkjsxc.sunsunlantern.mixin.dh;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPassWrapper;
import io.github.lkjsxc.sunsunlantern.far.dh.DistantTerrainPipelines;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RenderPassWrapper.class, remap = false)
abstract class DistantHorizonsTerrainPassMixin {
    @Shadow @Final private RenderPass renderPass;

    @Inject(method = "setPipeline", at = @At("HEAD"), cancellable = true)
    private void lantern$bindWater(RenderPipeline original, CallbackInfo callback) {
        if (DistantTerrainPipelines.bind(renderPass, original)) callback.cancel();
    }
}
