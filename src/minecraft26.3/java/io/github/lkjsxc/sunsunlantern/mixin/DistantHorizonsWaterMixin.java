package io.github.lkjsxc.sunsunlantern.mixin;

import com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhTerrainRenderer;
import com.seibel.distanthorizons.core.render.RenderParams;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.util.objects.SortedArraySet;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IProfilerWrapper;
import io.github.lkjsxc.sunsunlantern.water.DistantWaterRenderer;
import io.github.lkjsxc.sunsunlantern.water.WaterRenderer;
import io.github.lkjsxc.sunsunlantern.water.UnderwaterRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = BlazeDhTerrainRenderer.class, remap = false)
abstract class DistantHorizonsWaterMixin {
    @Unique private final Matrix4f lantern$worldToClip = new Matrix4f();
    @Unique private final float[] lantern$projection = new float[16];

    @Inject(method = "render", at = @At("HEAD"))
    private void lantern$prepareWater(RenderParams params, boolean opaque,
        SortedArraySet<LodBufferContainer> buffers, IProfilerWrapper profiler, CallbackInfo callback) {
        DistantWaterRenderer.end();
        if (opaque || UnderwaterRenderer.active() || !WaterRenderer.eligible()) return;
        var targets = BlazeDhMetaRenderer.INSTANCE;
        if (targets.dhDepthTextureWrapper.isEmpty() || targets.dhColorTextureWrapper.isEmpty()) return;
        params.dhMvmProjMatrix.putValuesInArray(lantern$projection);
        lantern$worldToClip.set(lantern$projection).transpose();
        DistantWaterRenderer.prepare(targets.dhDepthTextureWrapper.getTexture(),
            targets.dhColorTextureWrapper.getTexture(), lantern$worldToClip);
    }

    @Inject(method = "render", at = @At("RETURN"))
    private void lantern$endWater(RenderParams params, boolean opaque,
        SortedArraySet<LodBufferContainer> buffers, IProfilerWrapper profiler, CallbackInfo callback) {
        DistantWaterRenderer.end();
    }
}
