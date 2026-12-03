package io.github.lkjsxc.sunsunlantern.mixin;

import com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import com.seibel.distanthorizons.core.render.RenderParams;
import io.github.lkjsxc.sunsunlantern.atmosphere.AtmosphereRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = BlazeDhMetaRenderer.class, remap = false)
abstract class DistantHorizonsAtmosphereMixin {
    @Shadow @Final public BlazeTextureWrapper dhColorTextureWrapper;
    @Shadow @Final public BlazeTextureWrapper dhDepthTextureWrapper;
    @Unique private final Matrix4f lantern$clipToWorld = new Matrix4f();
    @Unique private final float[] lantern$projection = new float[16];

    @Inject(method = "copyToMcTexture", at = @At("HEAD"))
    private void lantern$hazeBeforeComposite(RenderParams params, CallbackInfo callback) {
        if (!AtmosphereRenderer.active() || dhDepthTextureWrapper.isEmpty() || dhColorTextureWrapper.isEmpty()) {
            return;
        }
        // DH uses its own depth range and gives the combined matrix in row-major order.
        params.dhMvmProjMatrix.putValuesInArray(lantern$projection);
        lantern$clipToWorld.set(lantern$projection).transpose().invert();
        AtmosphereRenderer.drawDistantHaze(dhColorTextureWrapper.getTextureView(),
            dhDepthTextureWrapper.getTextureView(), lantern$clipToWorld);
    }
}
