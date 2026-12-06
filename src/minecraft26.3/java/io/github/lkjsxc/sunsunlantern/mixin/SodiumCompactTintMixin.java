package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import io.github.lkjsxc.sunsunlantern.core.SodiumTintPacking;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.ChunkVertexEncoder.Vertex;
import net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = CompactChunkVertex.class, remap = false)
abstract class SodiumCompactTintMixin {
    private static final String ENCODE = "lambda$getEncoder$0";
    private static final String OWNER = "Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/format/impl/CompactChunkVertex;";

    @ModifyExpressionValue(method = ENCODE, at = @At(value = "INVOKE", target = OWNER + "encodeLight(I)I"))
    private static int lantern$captureTint(int light, @Local(argsOnly = true, ordinal = 0) int materialBits,
                                           @Local Vertex vertex) {
        return SodiumTintPacking.tagLight(light, materialBits, vertex.color);
    }

    @ModifyExpressionValue(method = ENCODE, at = @At(value = "INVOKE", target = OWNER + "packPositionHi(III)I"))
    private static int lantern$positionHi(int packed, @Local(name = "light") int light) {
        return SodiumTintPacking.positionHi(packed, light);
    }

    @ModifyExpressionValue(method = ENCODE, at = @At(value = "INVOKE", target = OWNER + "packPositionLo(III)I"))
    private static int lantern$positionLo(int packed, @Local(name = "light") int light) {
        return SodiumTintPacking.positionLo(packed, light);
    }

    @ModifyExpressionValue(method = ENCODE, at = @At(value = "INVOKE", target = OWNER + "packLightAndData(III)I"))
    private static int lantern$material(int packed, @Local(name = "light") int light) {
        return SodiumTintPacking.lightAndData(packed, light);
    }
}
