package io.github.lkjsxc.sunsunlantern.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import io.github.lkjsxc.sunsunlantern.TerrainTiming;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildContext;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import net.caffeinemc.mods.sodium.client.util.task.CancellationToken;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = ChunkBuilderMeshingTask.class, remap = false)
abstract class SodiumMeshTimingMixin {
    @WrapMethod(method = "execute(Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildContext;"
        + "Lnet/caffeinemc/mods/sodium/client/util/task/CancellationToken;)"
        + "Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildOutput;")
    private ChunkBuildOutput lantern$timeMesh(ChunkBuildContext context, CancellationToken cancellation,
        Operation<ChunkBuildOutput> original) {
        try (var timing = TerrainTiming.start("mesh")) {
            return original.call(context, cancellation);
        }
    }
}
