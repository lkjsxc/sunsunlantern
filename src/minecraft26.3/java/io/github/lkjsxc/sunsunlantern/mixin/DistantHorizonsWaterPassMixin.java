package io.github.lkjsxc.sunsunlantern.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPassWrapper;
import io.github.lkjsxc.sunsunlantern.water.DistantWaterRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RenderPassWrapper.class, remap = false)
abstract class DistantHorizonsWaterPassMixin {
    @Shadow @Final private RenderPass renderPass;

    @Inject(method = "setPipeline", at = @At("HEAD"), cancellable = true)
    private void lantern$bindWater(RenderPipeline original, CallbackInfo callback) {
        if (DistantWaterRenderer.bind(renderPass, original)) callback.cancel();
    }
}
