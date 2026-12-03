package io.github.lkjsxc.sunsunlantern.mixin;

import com.mojang.blaze3d.vertex.QuadInstance;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ModelBlockRenderer.class)
abstract class VanillaTerrainMixin {
    @Shadow @Final private QuadInstance quadInstance;

    @Inject(method = "putQuadWithTint", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/client/renderer/block/BlockQuadOutput;put(FFFLnet/minecraft/client/resources/model/geometry/BakedQuad;Lcom/mojang/blaze3d/vertex/QuadInstance;)V"))
    private void lantern$applyBounce(BlockQuadOutput output, float x, float y, float z,
                                      BlockAndTintGetter level, BlockState state, BlockPos pos,
                                      BakedQuad quad, CallbackInfo callback) {
        if (!(level instanceof RenderSectionRegion)) {
            return;
        }
        int bounce = LanternClient.faceLight(pos, state, quad.direction());
        if (bounce != 0) {
            for (int vertex = 0; vertex < 4; vertex++) {
                quadInstance.setLightCoords(vertex, LanternClient.applyLight(quadInstance.getLightCoords(vertex), bounce));
            }
        }
    }
}
