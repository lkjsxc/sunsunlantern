package io.github.lkjsxc.sunsunlantern.mixin;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.renderer.render.AltModelBlockRendererImpl", remap = false)
abstract class IndigoTerrainMixin {
    @Shadow private BlockAndTintGetter level;
    @Shadow private BlockPos pos;
    @Shadow private BlockState blockState;

    @Inject(method = "transform", at = @At("RETURN"))
    private void lantern$applyBounce(MutableQuadView quad, CallbackInfoReturnable<Boolean> callback) {
        if (!callback.getReturnValueZ() || quad.emissive() || !(level instanceof RenderSectionRegion)) {
            return;
        }
        int bounce = LanternClient.faceLight(pos, blockState, quad.lightFace());
        if (bounce != 0) {
            for (int vertex = 0; vertex < 4; vertex++) {
                quad.lightmap(vertex, LanternClient.applyLight(quad.lightmap(vertex), bounce));
            }
        }
    }
}
