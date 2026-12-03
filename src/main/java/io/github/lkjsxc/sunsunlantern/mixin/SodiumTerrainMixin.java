package io.github.lkjsxc.sunsunlantern.mixin;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.material.Material;
import net.caffeinemc.mods.sodium.client.render.model.AbstractBlockRenderContext;
import net.caffeinemc.mods.sodium.client.render.model.MutableQuadViewImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = BlockRenderer.class, remap = false)
abstract class SodiumTerrainMixin extends AbstractBlockRenderContext {
    @Inject(method = "bufferQuad", at = @At("HEAD"))
    private void lantern$applyBounce(MutableQuadViewImpl quad, float[] brightness, Material material,
                                      CallbackInfo callback) {
        if (quad.emissive()) {
            return;
        }
        int bounce = LanternClient.faceLight(pos, state, quad.getLightFace());
        if (bounce != 0) {
            for (int vertex = 0; vertex < 4; vertex++) {
                quad.setLight(vertex, LanternClient.applyLight(quad.getLight(vertex), bounce));
            }
        }
    }
}
