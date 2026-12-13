package io.github.lkjsxc.sunsunlantern.mixin;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import io.github.lkjsxc.sunsunlantern.view.SodiumPipelineWarmup;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PipelineCache.class)
abstract class SodiumPipelineCacheMixin implements SodiumPipelineWarmup.Owner {
    @Unique private SodiumPipelineWarmup lantern$terrain;

    @Shadow public abstract void insert(RenderPipeline pipeline, CompiledRenderPipeline compiled);

    @Override
    public void lantern$prepareTerrain(RenderPipeline solid, RenderPipeline cutout, RenderPipeline translucent) {
        if (lantern$terrain != null) return;
        var cache = (PipelineCacheAccessor) this;
        lantern$terrain = new SodiumPipelineWarmup(solid, cutout, translucent, pipeline ->
            cache.lantern$compiled().containsKey(pipeline) ? null :
                cache.lantern$device().compilePipeline(pipeline, cache.lantern$shaderSource(), Util.backgroundExecutor()));
    }

    // Only a miss reads the device field. Keep the existing hot cache lookup untouched.
    @Inject(method = "get", at = @At(value = "FIELD", target =
        "Lcom/mojang/blaze3d/pipeline/PipelineCache;device:Lcom/mojang/renderpearl/api/device/GpuDevice;"), cancellable = true)
    private void lantern$finishTerrain(RenderPipeline pipeline, CallbackInfoReturnable<CompiledRenderPipeline> callback) {
        if (lantern$terrain == null) return;
        var compiled = lantern$terrain.take(pipeline);
        if (compiled != null) {
            insert(pipeline, compiled);
            callback.setReturnValue(compiled);
        }
    }

    @Inject(method = "clear", at = @At("HEAD"))
    private void lantern$discardTerrain(CallbackInfo callback) {
        if (lantern$terrain != null) {
            lantern$terrain.discard();
            lantern$terrain = null;
        }
    }
}
