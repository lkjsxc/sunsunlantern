package io.github.lkjsxc.sunsunlantern.shadow;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseTileDirectory;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.GiCelestialAdmission.Source;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.shadow.CoarseTiles.Key;
import java.nio.ByteBuffer;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class CoarseHandoffTest {
    private static final Key PARENT = new Key(-1, 0, 0);
    private static final Key CHILD = new Key(-2, 0, 0);
    private static final Source SHOWN = new Source(1, new VoxelTransport.Sun(0, 1, 0, 1, 1, 1, 1, 0, 0, 0, 0));
    private final CoarseTileDirectory directory = new CoarseTileDirectory(256);
    private final CoarseTiles.Store store = new CoarseTiles.Store(directory);
    private final CoarseTiles blocks = new CoarseTiles(0, store, 1);
    private final CoarseTiles merged = new CoarseTiles(1, store, 1);
    private final CoarseScene fine = new CoarseScene(0, (x, y, z) -> {
        blocks.revoke(x, y, z);
        merged.revoke(x, y, z);
    });
    private final CoarseScene cells = new CoarseScene(1);
    private CoarseTiles.Tile parent;

    private static CoarseScene.Image floor() {
        int[] cells = new int[4096];
        cells[0] = VoxelTransport.DIFFUSE | 0x808080;
        return new CoarseScene.Image(new ShadowVolume.TransportSection(cells, new int[256], List.of()), true);
    }

    private void publish(CoarseTiles.Tile tile, int level, CoarseScene.Snapshot capture) {
        tile.solved = CoarseTiles.Plan.of(tile.key, CoarseTiles.Box.receivers(capture));
        var read = tile.solved.sun();
        tile.scene = capture.witness(read.minX(), read.minZ(), read.maxX(), read.maxZ());
        tile.generation = 1;
        tile.solvedRevision = tile.revision;
        tile.row = directory.allocate(1);
        tile.rows = 1;
        tile.mask = CoarseAtlas.WIDTH - 1;
        tile.displayed();
        directory.set(level, tile.key.x(), tile.key.y(), tile.key.z(), tile.row, tile.mask, 0, 0);
    }

    @BeforeEach void moveIntoBlockDetail() {
        fine.move(new CoarseScene.Bounds(-8, 0, 0, 8, 8, 8), 0);
        cells.move(new CoarseScene.Bounds(-4, 0, 0, 4, 4, 4), 0);
        cells.set(0, 0, floor());
        cells.set(15, 2, floor());
        assertTrue(blocks.update(fine, fine.publish(), Vec3.ZERO, SHOWN, SHOWN, g -> null, 0, Quality.FAST, null, 1, false));
        assertTrue(merged.update(cells, cells.publish(), Vec3.ZERO, SHOWN, SHOWN, g -> null, 0, Quality.FAST, null, 1, false));
        parent = merged.tile(PARENT);
        publish(parent, 1, cells.publish());
        cells.hole(CoarseScene.levelHole(1, 0, 0, 207, new int[] {-8, 0, 8, 8}));
    }

    private void draw() {
        merged.handoff(blocks, (x, z) -> x == -8 && z == 0 || x == -1 && z == 7,
            fine.publish(), cells.publish(), SHOWN.generation());
    }

    private void capture(int column, int y) {
        fine.set(column, y, floor());
        for (int i = y + 1; i < y + 4; i++) fine.set(column, i, CoarseScene.airSection(i, new int[256]));
    }

    private void assertColumns(long lower, long upper) {
        int index = CoarseTileDirectory.index(-1, 0, 0);
        int offset = index % CoarseAtlas.WIDTH * 16;
        var row = ByteBuffer.allocate(CoarseAtlas.WIDTH * 16);
        directory.row(row, 2 * CoarseTileDirectory.BLOCK_ROWS + index / CoarseAtlas.WIDTH);
        assertEquals(-1, row.getInt(offset + 12));
        assertFalse(directory.hasPrior(1, -1, 0, 0));
        directory.row(row, 3 * CoarseTileDirectory.BLOCK_ROWS + index / CoarseAtlas.WIDTH);
        assertEquals((int) lower, row.getInt(offset));
        assertEquals((int) (lower >>> 32), row.getInt(offset + 4));
        assertEquals((int) upper, row.getInt(offset + 8));
        assertEquals((int) (upper >>> 32), row.getInt(offset + 12));
    }

    @Test void onlyDisplayedTablesTransferAndRetireIndependently() {
        int original = parent.row;
        parent.stagedRow = directory.allocate(1);
        parent.priorRow = directory.allocate(1);
        parent.stagedRows = parent.priorRows = 1;
        parent.generation = 2;
        directory.prior(1, -1, 0, 0, parent.priorRow, parent.mask, 1, 100);
        capture(0, 0);
        capture(63, 4);
        var child = blocks.tile(CHILD);
        child.stagedRow = directory.allocate(1);
        child.stagedRows = 1;
        draw();
        assertEquals(original, directory.row(1, -1, 0, 0));
        assertColumns(1L, Long.MIN_VALUE);
        assertEquals(2, directory.usedRows());
        directory.free(child.stagedRow, 1);
        child.stagedRow = -1;
        publish(child, 0, fine.publish());
        draw();
        assertColumns(0, Long.MIN_VALUE);
        blocks.reset();
        draw();
        assertColumns(0, Long.MIN_VALUE);
        publish(blocks.tile(new Key(-1, 1, 1)), 0, fine.publish());
        draw();
        assertEquals(-1, directory.mask(1, -1, 0, 0));
        assertEquals(1, directory.usedRows());
    }

    @Test void anEarlierBlockTableCannotRetireANewlyLoadedChunkItNeverRead() {
        capture(1, 0);
        publish(blocks.tile(CHILD), 0, fine.publish());
        draw();
        assertColumns(1L, Long.MIN_VALUE);
        capture(0, 0);
        draw();
        assertColumns(1L, Long.MIN_VALUE);
        blocks.reset();
        publish(blocks.tile(CHILD), 0, fine.publish());
        draw();
        assertColumns(0, Long.MIN_VALUE);
    }

    @Test void aTableClippedAtTheOldReceiverBoundaryCannotRetireTheWholeTile() {
        capture(0, 0);
        var child = blocks.tile(CHILD);
        publish(child, 0, fine.publish());
        child.solved = CoarseTiles.Plan.of(CHILD, new CoarseTiles.Box(-7, 0, 0, -1, 7, 7));
        child.displayed();
        draw();
        assertColumns(1L, Long.MIN_VALUE);
    }

    @Test void equalRecaptureKeepsTheTableAndChangedGeometryRevokesIt() {
        capture(0, 0);
        draw();
        capture(0, 0);
        draw();
        assertColumns(1L, Long.MIN_VALUE);
        fine.set(0, 0, CoarseScene.airSection(0, new int[256]));
        draw();
        assertEquals(0, directory.usedRows());
    }

    @Test void aLateSolveCannotOutliveAnEditEvenBeforeItsSectionIsCaptured() {
        draw();
        var capture = fine.publish();
        var job = new CoarseTiles.Job(CHILD, CoarseTiles.Plan.of(CHILD, CoarseTiles.Box.receivers(capture)), capture, 1);
        job.tile = blocks.tile(CHILD);
        blocks.guard(job, cells.publish().hole(), capture, merged);
        assertTrue(job.handoff);
        merged.revoke(30, 0, 30);
        draw();
        assertColumns(1L, Long.MIN_VALUE);
        // A different column in the ray box. No image yet, so identity comparison alone would pass.
        fine.blockEdited(new BlockPos(-110, 1, 2),
            new GiScene.Edit(VoxelTransport.AIR, VoxelTransport.BLOCKER, false, false, null, null), 0);
        assertSame(capture, fine.publish());
        draw();
        assertEquals(0, directory.usedRows());
        blocks.guard(job, cells.publish().hole(), capture, merged);
        assertTrue(job.obsolete);
    }

    @Test void losingAnArchiveDependencyIsNotAnUnchangedHandoff() {
        draw();
        cells.set(15, 2, null);
        draw();
        assertEquals(0, directory.usedRows());
        assertEquals(-1, directory.mask(1, -1, 0, 0));
    }

    @Test void unloadAndReloadBetweenDrawsCannotRestoreTheOldRows() {
        draw();
        fine.chunkChanged(null, -1, 7, true);
        fine.chunkChanged(null, -1, 7, false);
        draw();
        assertEquals(0, directory.usedRows());
    }

    @Test void aChangedSourceGenerationRevokesBothHalves() {
        draw();
        merged.handoff(blocks, (x, z) -> true, fine.publish(), cells.publish(), 2);
        assertEquals(0, directory.usedRows());
    }

    @Test void worldResetGivesBackRetainedRows() {
        draw();
        assertEquals(1, directory.usedRows());
        merged.reset();
        assertEquals(-1, directory.mask(1, -1, 0, 0));
        assertEquals(0, directory.usedRows());
    }
}
