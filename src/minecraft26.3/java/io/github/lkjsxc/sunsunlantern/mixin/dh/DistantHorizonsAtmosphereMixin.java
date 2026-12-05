package io.github.lkjsxc.sunsunlantern.mixin.dh;

import com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer;
import com.seibel.distanthorizons.core.render.RenderParams;
import io.github.lkjsxc.sunsunlantern.far.dh.DistantHorizonsFarTerrainProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = BlazeDhMetaRenderer.class, remap = false)
abstract class DistantHorizonsAtmosphereMixin {
    @Inject(method = "copyToMcTexture", at = @At("HEAD"))
    private void lantern$hazeBeforeComposite(RenderParams params, CallbackInfo callback) {
        DistantHorizonsFarTerrainProvider.INSTANCE.beforeComposite(params);
    }
}
