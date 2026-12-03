package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.VertexSorting;
import io.github.lkjsxc.sunsunlantern.TerrainTiming;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(SectionCompiler.class)
abstract class VanillaMeshTimingMixin {
    @WrapMethod(method = "compile")
    private SectionCompiler.Results lantern$timeMesh(SectionPos section, RenderSectionRegion region,
        VertexSorting sorting, SectionBufferBuilderPack buffers, Operation<SectionCompiler.Results> original) {
        try (var timing = TerrainTiming.start("mesh")) {
            return original.call(section, region, sorting, buffers);
        }
    }
}
