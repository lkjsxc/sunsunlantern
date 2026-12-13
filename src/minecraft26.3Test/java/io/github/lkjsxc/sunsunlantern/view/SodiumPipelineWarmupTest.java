package io.github.lkjsxc.sunsunlantern.view;

import static org.junit.jupiter.api.Assertions.*;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

class SodiumPipelineWarmupTest {
    private static RenderPipeline pipeline(String name) {
        var id = Identifier.fromNamespaceAndPath("test", name);
        return RenderPipeline.builder().withLocation(id).withVertexShader(id).withFragmentShader(id)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES).build();
    }

    private static final class Handle implements CompiledRenderPipeline {
        int closes;
        @Override public void close() { closes++; }
        @Override public boolean isClosed() { return closes != 0; }
    }

    @Test void takesOnlyTheRequestedIdentityAndReleasesOnlyUnusedBuilds() {
        var solid = pipeline("solid");
        var cutout = pipeline("cutout");
        var water = pipeline("translucent");
        var passes = List.of(solid, cutout, water);
        var handles = List.of(new Handle(), new Handle(), new Handle());
        var submitted = new ArrayList<RenderPipeline>();
        var batch = new SodiumPipelineWarmup(solid, cutout, water, descriptor -> {
            submitted.add(descriptor);
            return CompletableFuture.completedFuture(() -> handles.get(passes.indexOf(descriptor)));
        });
        assertEquals(passes, submitted);
        assertNull(batch.take(pipeline("solid")));
        assertSame(handles.getFirst(), batch.take(solid));
        assertNull(batch.take(solid));
        batch.discard();
        batch.discard();
        assertNull(batch.take(cutout));
        assertEquals(0, handles.getFirst().closes);
        assertEquals(1, handles.get(1).closes);
        assertEquals(1, handles.get(2).closes);
    }

    @Test void speculativeFailureLeavesTheOrdinaryLookupAvailable() {
        var solid = pipeline("solid");
        var cutout = pipeline("cutout");
        var water = pipeline("translucent");
        var batch = new SodiumPipelineWarmup(solid, cutout, water, descriptor -> {
            if (descriptor == solid) throw new RejectedExecutionException();
            if (descriptor == cutout) return CompletableFuture.failedFuture(new IllegalStateException());
            return CompletableFuture.completedFuture(CompiledRenderPipeline.Pending.NULL);
        });
        assertNull(batch.take(solid));
        assertNull(batch.take(cutout));
        assertNull(batch.take(water));
        batch.discard();
    }

    @Test void reloadWithTheSameDescriptorsCannotConsumeTheOldBuild() {
        var solid = pipeline("solid");
        var cutout = pipeline("cutout");
        var prior = new Handle();
        var fresh = new Handle();
        var old = new SodiumPipelineWarmup(solid, cutout, null, descriptor ->
            descriptor == solid ? CompletableFuture.completedFuture(() -> prior) : null);
        var submitted = new ArrayList<RenderPipeline>();
        var current = new SodiumPipelineWarmup(solid, cutout, null, descriptor -> {
            submitted.add(descriptor);
            return descriptor == solid ? CompletableFuture.completedFuture(() -> fresh) : null;
        });
        old.discard();
        assertEquals(List.of(solid, cutout), submitted);
        assertTrue(prior.isClosed());
        assertSame(fresh, current.take(solid));
        assertFalse(fresh.isClosed());
        assertNull(current.take(cutout));
    }
}
