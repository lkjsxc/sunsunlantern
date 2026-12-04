package io.github.lkjsxc.sunsunlantern;

import io.github.lkjsxc.sunsunlantern.core.SunBounce;
import io.github.lkjsxc.sunsunlantern.core.SunVisibility;
import io.github.lkjsxc.sunsunlantern.core.VoxelVolume;
import java.util.BitSet;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;

final class TerrainSnapshot {
    static final int SIZE = 48;
    private static final int FIRST_COLUMN = -VoxelVolume.SUN_RANGE;
    private static final int END_COLUMN = SIZE + VoxelVolume.SUN_RANGE;
    private static final int COLUMNS_PER_ROW = END_COLUMN - FIRST_COLUMN;
    private static final int COLUMNS_PER_TICK = 6 * COLUMNS_PER_ROW;
    private static final long CAPTURE_BUDGET_NS = 900_000;

    final BlockPos anchor;
    private final BlockPos origin;
    private final VoxelVolume voxels;
    private final boolean colored;
    private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    // World events mark columns on the client thread. The solver reads only the captured voxels.
    private final BitSet dirtyColumns = new BitSet(SIZE * COLUMNS_PER_ROW);

    TerrainSnapshot(BlockPos anchor, boolean colored) {
        this.anchor = anchor;
        origin = anchor.offset(-SIZE / 2, -20, -SIZE / 2);
        this.colored = colored;
        voxels = new VoxelVolume(SIZE, SIZE, SIZE, colored);
        dirtyColumns.set(0, SIZE * COLUMNS_PER_ROW);
    }

    boolean invalidate(int minX, int minZ, int maxX, int maxZ) {
        int firstX = Math.max(FIRST_COLUMN, minX - origin.getX());
        int lastX = Math.min(END_COLUMN - 1, maxX - origin.getX());
        int firstZ = Math.max(0, minZ - origin.getZ());
        int lastZ = Math.min(SIZE - 1, maxZ - origin.getZ());
        if (firstX > lastX || firstZ > lastZ) {
            return false;
        }
        for (int z = firstZ; z <= lastZ; z++) {
            int row = z * COLUMNS_PER_ROW - FIRST_COLUMN;
            dirtyColumns.set(row + firstX, row + lastX + 1);
        }
        return true;
    }

    boolean capture(ClientLevel level) {
        long deadline = System.nanoTime() + CAPTURE_BUDGET_NS;
        int remaining = COLUMNS_PER_TICK;
        int column = dirtyColumns.nextSetBit(0);
        while (column >= 0) {
            int localZ = column / COLUMNS_PER_ROW;
            int localX = column % COLUMNS_PER_ROW + FIRST_COLUMN;
            int z = origin.getZ() + localZ;
            int x = origin.getX() + localX;
            LevelChunk chunk = level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
            int chunkRun = Math.min(4, 16 - (x & 15));
            int rowRun = Math.min(END_COLUMN - localX, dirtyColumns.nextClearBit(column) - column);
            int run = Math.min(remaining, Math.min(chunkRun, rowRun));
            for (int i = 0; i < run; i++) {
                captureColumn(chunk, level, x + i, z, localX + i, localZ);
            }
            dirtyColumns.clear(column, column + run);
            remaining -= run;
            if (remaining == 0 || System.nanoTime() >= deadline) {
                break;
            }
            column = dirtyColumns.nextSetBit(column + run);
        }
        return dirtyColumns.isEmpty();
    }

    private void captureColumn(LevelChunk chunk, ClientLevel level, int x, int z, int localX, int localZ) {
        int top = chunk == null ? Integer.MAX_VALUE
            : chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x & 15, z & 15) - origin.getY();
        voxels.setHighestBlock(localX, localZ, top);
        if (localX < 0 || localX >= SIZE) {
            return;
        }
        if (chunk == null) {
            for (int localY = 0; localY < SIZE; localY++) {
                voxels.set(localX, localY, localZ, VoxelVolume.UNKNOWN);
            }
            return;
        }
        if (level.isDebug()) {
            for (int localY = 0; localY < SIZE; localY++) {
                var state = chunk.getBlockState(cursor.set(x, origin.getY() + localY, z));
                captureBlock(level, state, x, z, localX, localY, localZ);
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
                    voxels.set(localX, localY, localZ, VoxelVolume.AIR);
                } else {
                    captureBlock(level, section.getBlockState(x & 15, y & 15, z & 15), x, z, localX, localY, localZ);
                }
                localY++;
                y++;
            }
        }
    }

    private void captureBlock(ClientLevel level, BlockState state, int x, int z, int localX, int localY, int localZ) {
        byte voxel = occupancy(state);
        voxels.set(localX, localY, localZ, voxel);
        if (colored && voxel == VoxelVolume.OPAQUE) {
            var material = state.getMapColor(level, cursor.set(x, origin.getY() + localY, z));
            voxels.setReflectance(localX, localY, localZ, material.calculateARGBColor(MapColor.Brightness.HIGH));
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

    TerrainField calculate(SunVisibility visibility) {
        try (var timing = TerrainTiming.start("solve")) {
            byte[] color = colored ? new byte[SIZE * SIZE * SIZE * SunBounce.FACES * 2] : null;
            byte[] light = SunBounce.calculate(voxels, color, visibility, origin.getX(), origin.getY(), origin.getZ());
            if (timing != null) {
                timing.sunRaysTraced = visibility.tracedRays();
                timing.sunRaysReused = visibility.reusedRays();
            }
            return TerrainField.from(light, origin, SIZE, SIZE, SIZE,
                color == null ? null : new LanternClient.BounceColor(origin, color));
        }
    }
}
