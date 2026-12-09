package io.github.lkjsxc.sunsunlantern.mixin;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import java.util.Map;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PipelineCache.class)
public interface PipelineCacheAccessor {
    @Accessor("device") GpuDevice lantern$device();
    @Accessor("shaderSource") ShaderSource lantern$shaderSource();
    @Accessor("cache") Map<RenderPipeline, CompiledRenderPipeline> lantern$compiled();
}
