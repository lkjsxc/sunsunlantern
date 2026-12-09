package io.github.lkjsxc.sunsunlantern.view;

import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.mixin.PipelineCacheAccessor;
import io.github.lkjsxc.sunsunlantern.mixin.PipelineCachesAccessor;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import net.minecraft.util.Util;

/**
 * Pipelines the mod first needs in the middle of play. The game builds a pipeline on the thread that
 * first asks for it, and the terrain shaders take about a second on integrated graphics: a frame of
 * that length each time. These are built on the game's background workers instead; until one is
 * ready its caller draws what it drew before. Render thread only.
 */
public final class BackgroundPipelines {
    /** {@code future} is null once the build has failed in {@code cache}: it is not tried again there. */
    private record Build(PipelineCache cache, CompletableFuture<CompiledRenderPipeline.Pending> future) {}

    private static final IdentityHashMap<RenderPipeline, Build> BUILDS = new IdentityHashMap<>();

    private BackgroundPipelines() {}

    /** The built pipeline, or null while it is being built or when it cannot be. Starts the build when new. */
    public static CompiledRenderPipeline get(RenderPipeline pipeline) {
        var current = PipelineCachesAccessor.lantern$current();
        var fallback = PipelineCachesAccessor.lantern$fallback();
        for (var cache : new PipelineCache[] {current, fallback}) {
            if (cache == null) continue;
            var compiled = ((PipelineCacheAccessor) cache).lantern$compiled().get(pipeline);
            if (compiled != null) { BUILDS.remove(pipeline); return compiled; }
        }
        var cache = current != null ? current : fallback;
        if (cache == null) return null;
        var build = BUILDS.get(pipeline);
        if (build == null || build.cache != cache) {
            // A reload of the shaders replaced the cache: what was built from the old sources is dropped.
            var access = (PipelineCacheAccessor) cache;
            BUILDS.put(pipeline, new Build(cache, access.lantern$device().compilePipeline(pipeline,
                access.lantern$shaderSource(), Util.backgroundExecutor())));
            return null;
        }
        if (build.future == null || !build.future.isDone()) return null;
        CompiledRenderPipeline compiled = null;
        try {
            compiled = build.future.join().finishCompile();
        } catch (RuntimeException failure) {
            LanternClient.LOGGER.warn("Pipeline {} could not be built", pipeline.getLocation(), failure);
        }
        if (compiled == null) { BUILDS.put(pipeline, new Build(cache, null)); return null; }
        cache.insert(pipeline, compiled);
        BUILDS.remove(pipeline);
        return compiled;
    }

    /** {@code wanted}, or while it is being built {@code other} if that one is ready. Both are started. */
    public static CompiledRenderPipeline either(RenderPipeline wanted, RenderPipeline other) {
        var compiled = get(wanted);
        var spare = get(other);
        return compiled != null ? compiled : spare;
    }
}
