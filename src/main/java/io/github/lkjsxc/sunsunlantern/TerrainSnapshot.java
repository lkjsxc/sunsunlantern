package io.github.lkjsxc.sunsunlantern;

import io.github.lkjsxc.sunsunlantern.core.SunBounce;
import io.github.lkjsxc.sunsunlantern.core.VoxelVolume;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

final class TerrainSnapshot {
    static final int SIZE = 48;
    private static final int ROWS_PER_TICK = 6;

    private final BlockPos origin;
    private final VoxelVolume voxels = new VoxelVolume(SIZE, SIZE, SIZE);
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private int nextRow;

    TerrainSnapshot(BlockPos anchor) {
        origin = anchor.offset(-SIZE / 2, -20, -SIZE / 2);
    }

    boolean capture(ClientLevel level) {
        int limit = Math.min(nextRow + ROWS_PER_TICK, SIZE);
        while (nextRow < limit) {
            int z = origin.getZ() + nextRow;
            LevelChunk chunk = null;
            for (int localX = -VoxelVolume.SUN_RANGE; localX < SIZE + VoxelVolume.SUN_RANGE; localX++) {
                int x = origin.getX() + localX;
                if (localX == -VoxelVolume.SUN_RANGE || (x & 15) == 0) {
                    chunk = level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
                }
                if (chunk == null) {
                    continue;
                }
                int top = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15);
                voxels.setHighestBlock(localX, nextRow, top - origin.getY());
                if (localX < 0 || localX >= SIZE) {
                    continue;
                }
                for (int localY = 0; localY < SIZE; localY++) {
                    int y = origin.getY() + localY;
                    var state = chunk.getBlockState(cursor.set(x, y, z));
                    voxels.set(localX, localY, nextRow, occupancy(state));
                }
            }
            nextRow++;
        }
        return nextRow == SIZE;
    }

    static boolean affectsLighting(BlockState before, BlockState after) {
        var blocksHorizon = Heightmap.Types.MOTION_BLOCKING.isOpaque();
        return occupancy(before) != occupancy(after) || blocksHorizon.test(before) != blocksHorizon.test(after);
    }

    private static byte occupancy(BlockState state) {
        if (state.isSolidRender()) {
            return VoxelVolume.OPAQUE;
        }
        return state.canOcclude() || !state.getFluidState().isEmpty() ? VoxelVolume.OBSTACLE : VoxelVolume.AIR;
    }

    TerrainField calculate() {
        return TerrainField.from(SunBounce.calculate(voxels), origin, SIZE, SIZE, SIZE);
    }
}
