package io.github.lkjsxc.sunsunlantern.mixin;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.systems.RenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(RenderSystem.class)
public interface PipelineCachesAccessor {
    @Accessor("currentPipelineCache") static PipelineCache lantern$current() { throw new AssertionError(); }
    @Accessor("fallbackPipelineCache") static PipelineCache lantern$fallback() { throw new AssertionError(); }
}
