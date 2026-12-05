package io.github.lkjsxc.sunsunlantern.mixin.dh;

import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiFogRenderParam;
import com.seibel.distanthorizons.common.render.blaze.postProcessing.BlazeDhFogRenderer;
import com.seibel.distanthorizons.core.render.RenderParams;
import io.github.lkjsxc.sunsunlantern.far.dh.DistantHorizonsFarTerrainProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = BlazeDhFogRenderer.class, remap = false)
abstract class DistantHorizonsFogMixin {
    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void lantern$useSharedHaze(RenderParams params, DhApiFogRenderParam fog, CallbackInfo callback) {
        if (DistantHorizonsFarTerrainProvider.INSTANCE.replaceNativeFog(params)) {
            callback.cancel();
        }
    }
}
