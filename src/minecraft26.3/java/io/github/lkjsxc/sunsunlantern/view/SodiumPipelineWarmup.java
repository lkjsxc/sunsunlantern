package io.github.lkjsxc.sunsunlantern.view;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** One batch per active shader cache. Only the device's compilation work runs off the render thread. */
public final class SodiumPipelineWarmup {
    public interface Owner {
        void lantern$prepareTerrain(RenderPipeline solid, RenderPipeline cutout, RenderPipeline translucent);
    }

    private final IdentityHashMap<RenderPipeline, CompletableFuture<CompiledRenderPipeline.Pending>> pending =
        new IdentityHashMap<>(3);

    public SodiumPipelineWarmup(RenderPipeline solid, RenderPipeline cutout, RenderPipeline translucent,
            Function<RenderPipeline, CompletableFuture<CompiledRenderPipeline.Pending>> start) {
        submit(solid, start);
        submit(cutout, start);
        if (translucent != null) submit(translucent, start);
    }

    private void submit(RenderPipeline pipeline, Function<RenderPipeline, CompletableFuture<CompiledRenderPipeline.Pending>> start) {
        try {
            var future = start.apply(pipeline);
            if (future != null) pending.put(pipeline, future);
        } catch (RuntimeException failure) {
            LanternClient.LOGGER.debug("Could not prepare {}", pipeline.getLocation(), failure);
        }
    }

    /** A miss or failed speculative build falls through to Minecraft's ordinary lookup. */
    public CompiledRenderPipeline take(RenderPipeline pipeline) {
        var future = pending.remove(pipeline);
        if (future == null) return null;
        try {
            return future.join().finishCompile();
        } catch (RuntimeException failure) {
            LanternClient.LOGGER.debug("Could not finish {}", pipeline.getLocation(), failure);
            return null;
        }
    }

    /** Pending has no close method. Finish unused builds before the cache closes its shader source. */
    public void discard() {
        while (!pending.isEmpty()) {
            var compiled = take(pending.keySet().iterator().next());
            if (compiled != null) compiled.close();
        }
    }
}
