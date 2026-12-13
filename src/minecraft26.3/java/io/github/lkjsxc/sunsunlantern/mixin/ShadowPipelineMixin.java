package io.github.lkjsxc.sunsunlantern.mixin;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import io.github.lkjsxc.sunsunlantern.atmosphere.CloudTintPipelines;
import io.github.lkjsxc.sunsunlantern.view.TemporalResolve;
import io.github.lkjsxc.sunsunlantern.shadow.ShadowRenderer;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import io.github.lkjsxc.sunsunlantern.shadow.ContinuousGiPipelines;
import io.github.lkjsxc.sunsunlantern.water.WaterPipelines;
import net.minecraft.client.renderer.RenderPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RenderPipelines.class)
abstract class ShadowPipelineMixin {
    @Shadow
    private static RenderPipeline register(RenderPipeline pipeline) {
        throw new AssertionError();
    }

    @Shadow
    private static RenderPipeline registerOptional(RenderPipeline pipeline) {
        throw new AssertionError();
    }

    @Inject(method = "<clinit>", at = @At("RETURN"))
    private static void lantern$registerShadowPipeline(CallbackInfo callback) {
        ShadowRenderer.register(ShadowPipelineMixin::register);
        register(AtmosphereRenderer.SKY);
        register(AtmosphereRenderer.OPAQUE_SKY);
        register(AtmosphereRenderer.HAZE);
        registerOptional(AtmosphereRenderer.FOG_INSPECTION);
        registerOptional(AtmosphereRenderer.PREMULTIPLIED_HAZE);
        registerOptional(AtmosphereRenderer.PREMULTIPLIED_INSPECTION);
        CloudTintPipelines.register(ShadowPipelineMixin::register);
        TemporalResolve.register(ShadowPipelineMixin::registerOptional);
        WaterPipelines.registerStock(ShadowPipelineMixin::registerOptional);
        GiTerrain.registerStock(ShadowPipelineMixin::registerOptional);
        if (Boolean.getBoolean("sunsunlantern.continuousGiProbe"))
            ContinuousGiPipelines.register(ShadowPipelineMixin::registerOptional);
    }
}
