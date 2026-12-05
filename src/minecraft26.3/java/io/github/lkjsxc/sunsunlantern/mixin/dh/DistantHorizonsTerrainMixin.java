package io.github.lkjsxc.sunsunlantern.mixin.dh;

import com.seibel.distanthorizons.common.render.blaze.BlazeDhTerrainRenderer;
import com.seibel.distanthorizons.core.render.RenderParams;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.util.objects.SortedArraySet;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IProfilerWrapper;
import io.github.lkjsxc.sunsunlantern.far.dh.DistantHorizonsFarTerrainProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = BlazeDhTerrainRenderer.class, remap = false)
abstract class DistantHorizonsTerrainMixin {
    @Inject(method = "render", at = @At("HEAD"))
    private void lantern$prepareWater(RenderParams params, boolean opaque,
        SortedArraySet<LodBufferContainer> buffers, IProfilerWrapper profiler, CallbackInfo callback) {
        DistantHorizonsFarTerrainProvider.INSTANCE.terrain(params, opaque);
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void lantern$endWater(RenderParams params, boolean opaque,
        SortedArraySet<LodBufferContainer> buffers, IProfilerWrapper profiler, CallbackInfo callback) {
        DistantHorizonsFarTerrainProvider.INSTANCE.endTerrain();
    }
}
