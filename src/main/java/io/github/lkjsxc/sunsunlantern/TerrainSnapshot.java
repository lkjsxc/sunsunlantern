package io.github.lkjsxc.sunsunlantern;

import io.github.lkjsxc.sunsunlantern.core.SunBounce;
import io.github.lkjsxc.sunsunlantern.core.VoxelVolume;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;

final class TerrainSnapshot {
    static final int SIZE = 48;
    private static final int ROWS_PER_TICK = 6;
    private static final int FIRST_COLUMN = -VoxelVolume.SUN_RANGE;
    private static final int END_COLUMN = SIZE + VoxelVolume.SUN_RANGE;
    private static final long CAPTURE_BUDGET_NS = 900_000;

    private final BlockPos origin;
    private final VoxelVolume voxels;
    private final boolean colored;
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private int nextRow;
    private int nextColumn = FIRST_COLUMN;

    TerrainSnapshot(BlockPos anchor, boolean colored) {
        origin = anchor.offset(-SIZE / 2, -20, -SIZE / 2);
        this.colored = colored;
        voxels = new VoxelVolume(SIZE, SIZE, SIZE, colored);
    }

    boolean capture(ClientLevel level) {
        long deadline = System.nanoTime() + CAPTURE_BUDGET_NS;
        int limit = Math.min(nextRow + ROWS_PER_TICK, SIZE);
        while (nextRow < limit) {
            int z = origin.getZ() + nextRow;
            int x = origin.getX() + nextColumn;
            LevelChunk chunk = level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
            int columns = Math.min(END_COLUMN - nextColumn, Math.min(4, 16 - (x & 15)));
            for (int i = 0; i < columns; i++) {
                if (chunk != null) {
                    captureColumn(chunk, x + i, z, nextColumn);
                }
                nextColumn++;
            }
            if (nextColumn == END_COLUMN) {
                nextColumn = FIRST_COLUMN;
                nextRow++;
            }
            if (System.nanoTime() >= deadline) {
                break;
            }
        }
        return nextRow == SIZE;
    }

    private void captureColumn(LevelChunk chunk, int x, int z, int localX) {
        int top = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15);
        voxels.setHighestBlock(localX, nextRow, top - origin.getY());
        if (localX < 0 || localX >= SIZE) {
            return;
        }
        if (chunk.getLevel().isDebug()) {
            for (int localY = 0; localY < SIZE; localY++) {
                var state = chunk.getBlockState(cursor.set(x, origin.getY() + localY, z));
                captureBlock(chunk, state, x, z, localX, localY);
            }
            return;
        }
        var sections = chunk.getSections();
        int localY = 0;
        while (localY < SIZE) {
            int y = origin.getY() + localY;
            int index = chunk.getSectionIndex(y);
            var section = index >= 0 && index < sections.length ? sections[index] : null;
            boolean empty = section == null || section.hasOnlyAir();
            int end = Math.min(localY + 16 - (y & 15), SIZE);
            while (localY < end) {
                if (empty) {
                    voxels.set(localX, localY, nextRow, VoxelVolume.AIR);
                } else {
                    captureBlock(chunk, section.getBlockState(x & 15, y & 15, z & 15), x, z, localX, localY);
                }
                localY++;
                y++;
            }
        }
    }

    private void captureBlock(LevelChunk chunk, BlockState state, int x, int z, int localX, int localY) {
        byte voxel = occupancy(state);
        voxels.set(localX, localY, nextRow, voxel);
        if (colored && voxel == VoxelVolume.OPAQUE) {
            var material = state.getMapColor(chunk.getLevel(), cursor.set(x, origin.getY() + localY, z));
            voxels.setReflectance(localX, localY, nextRow, material.calculateARGBColor(MapColor.Brightness.HIGH));
        }
    }

    static boolean affectsLighting(ClientLevel level, BlockPos pos, BlockState before, BlockState after,
                                   boolean colored) {
        var blocksHorizon = Heightmap.Types.MOTION_BLOCKING.isOpaque();
        byte voxel = occupancy(before);
        return voxel != occupancy(after) || blocksHorizon.test(before) != blocksHorizon.test(after)
            || colored && voxel == VoxelVolume.OPAQUE
                && before.getMapColor(level, pos) != after.getMapColor(level, pos);
    }

    private static byte occupancy(BlockState state) {
        if (state.isSolidRender()) {
            return VoxelVolume.OPAQUE;
        }
        return state.canOcclude() || !state.getFluidState().isEmpty() ? VoxelVolume.OBSTACLE : VoxelVolume.AIR;
    }

    TerrainField calculate() {
        try (var timing = TerrainTiming.start("solve")) {
            byte[] color = colored ? new byte[SIZE * SIZE * SIZE * SunBounce.FACES * 2] : null;
            return TerrainField.from(SunBounce.calculate(voxels, color), origin, SIZE, SIZE, SIZE,
                color == null ? null : new LanternClient.BounceColor(origin, color));
        }
    }
}
