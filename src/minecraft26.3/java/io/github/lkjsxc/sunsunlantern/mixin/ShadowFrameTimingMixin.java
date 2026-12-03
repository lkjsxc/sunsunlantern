package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.lkjsxc.sunsunlantern.TerrainTiming;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(GameRenderer.class)
abstract class ShadowFrameTimingMixin {
    @WrapMethod(method = "renderLevel")
    private void lantern$timeFrame(Operation<Void> original) {
        try (var timing = TerrainTiming.start("frame")) {
            original.call();
        }
    }
}
