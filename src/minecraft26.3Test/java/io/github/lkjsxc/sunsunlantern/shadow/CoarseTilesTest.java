package io.github.lkjsxc.sunsunlantern.shadow;

import static org.junit.jupiter.api.Assertions.*;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseTileDirectory;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.GiCelestialAdmission.Source;
import io.github.lkjsxc.sunsunlantern.core.GiDisplayHistory.Release;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.shadow.CoarseTiles.Job;
import io.github.lkjsxc.sunsunlantern.shadow.CoarseTiles.Key;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CoarseTilesTest {
    private static final Source A = new Source(1, new Sun(0, 1, 0, 1));
    private static final Source B = new Source(2, new Sun(.6, .8, 0, 1));
    private static final Key INNER = new Key(0, 0, 0), OUTER = new Key(1, 0, 0);
    private static final Vec3 EYE = new Vec3(64, 1, 64);

    private static CoarseScene.Image stone() {
        int[] cells = new int[4096];
        cells[8 + 16 * 8] = VoxelTransport.DIFFUSE | 0xaaaaaa;
        return new CoarseScene.Image(new ShadowVolume.TransportSection(cells, new int[256], List.of()), true);
    }

    /** Real solves and directory with controlled worker completions. Each stone fits one row. */
    private static final class Frames {
        final CoarseSceneTest.LevelArchive archive = new CoarseSceneTest.LevelArchive();
        final CoarseScene fine = new CoarseScene(), merged = new CoarseScene(1, archive);
        final CoarseTileDirectory directory;
        final CoarseTiles.Store store;
        final CoarseTiles blocks, cells;
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        final ByteBuffer staging = ByteBuffer.allocate(CoarseTiles.UPLOAD_ROWS * CoarseAtlas.ROW_BYTES);
        Source shown = A, leading = A;
        Release release;
        int tick;
        final int workers;

        Frames(int rows) { this(rows, 1, 1); }

        Frames(int rows, int workers, int levelWorkers) {
            this.workers = workers;
            directory = new CoarseTileDirectory(CoarseTileDirectory.ROWS + rows);
            store = new CoarseTiles.Store(directory) {
                @Override CommandEncoder encoder() { return null; }
                @Override void writeKeys(CommandEncoder encoder, ByteBuffer staging, int row, int count) {}
                @Override void writeLight(CommandEncoder encoder, ByteBuffer staging, int row, int count) {}
            };
            blocks = new CoarseTiles(0, store, workers, tasks::add);
            cells = new CoarseTiles(1, store, levelWorkers, tasks::add);
            open();
        }

        void open() {
            fine.move(new CoarseScene.Bounds(0, 0, 0, 8, 2, 8), 0);
            merged.updateLevel(null, BlockPos.containing(EYE), fine.publish());
            archive.acknowledge(merged);
        }

        void block(int x, int z) { fine.set(x + 8 * z, 0, stone()); }
        void openSky() {
            int[] tops = new int[256];
            Arrays.fill(tops, Integer.MIN_VALUE);
            for (int y = 0; y < 2; y++) for (int column = 0; column < 64; column++)
                fine.set(column, y, CoarseScene.airSection(y, tops));
        }
        void cell(int x, int z) {
            archive.ready.add(new TerrainProvider.Chunk(1, x, z, 0, 1, 0, List.of(stone())));
            merged.drain(Long.MAX_VALUE);
        }

        void draw() {
            long now = ++tick * 50_000_000L;
            var snapshot = fine.publish();
            assertTrue(cells.update(merged, merged.publish(snapshot), EYE, shown, leading,
                generation -> release, tick * .05, Quality.FAST, staging, now));
            assertTrue(blocks.update(fine, snapshot, EYE, shown, leading,
                generation -> release, tick * .05, Quality.FAST, staging, now));
            assertTrue(cells.running() + blocks.running() <= workers);
        }

        Job next(CoarseTiles set, Key key) {
            // A timed walk can consume just one rank on a slow frame.
            for (int i = 0; i < 96 && blocks.running() + cells.running() == 0; i++) draw();
            Job job = set.runningFor(key);
            assertNotNull(job, "expected level " + set.level + " " + key);
            return job;
        }

        void finish(Job job) {
            while (!job.result.isDone()) tasks.remove().run();
            assertFalse(job.result.isCancelled());
            draw();
        }
    }

    @Test void reserveFitsTheLargestAlignedHoleWithoutFollowingTheCamera() {
        assertEquals(2048, CoarseTerrain.levelRows(36, 0));
        assertEquals(2304, CoarseTerrain.levelRows(36, 12));
        var f = new Frames(4);
        var shifted = f.merged.updateLevel(null, new BlockPos(136, 1, 64), f.fine.publish());
        assertNull(shifted.hole());
        assertEquals(4, f.merged.ancestorSpan());
    }

    @Test void anEmptyReadUnblocksOnlyTheReadyTileWhileTheArchiveIsStillBusy() {
        var f = new Frames(8);
        f.merged.clear();
        f.merged.updateLevel(null, BlockPos.containing(EYE), f.fine.publish());
        f.cell(1, 1);
        var pending = f.merged.publish(f.fine.publish());
        for (int i = 0; i < 80; i++) f.draw();
        assertEquals(0, f.cells.started());
        for (int z = -5; z <= 8; z++) for (int x = -5; x <= 8; x++)
            f.archive.ready.add(new TerrainProvider.Chunk(1, x, z, 0, 0, 0, List.of()));
        f.merged.drain(Long.MAX_VALUE);
        assertFalse(f.merged.quiet());
        assertSame(pending, f.merged.publish(f.fine.publish()));
        assertEquals(VoxelTransport.UNKNOWN, pending.cell(0, 0, 0));
        f.finish(f.next(f.cells, INNER));
        assertTrue(f.directory.row(1, 0, 0, 0) > 0);
    }

    @Test void readyClientSkyReportsItsQueueWhileLevelOneUsesTheLastWorker() {
        var f = new Frames(8);
        f.openSky();
        f.block(5, 5);
        f.cell(1, 1);
        var sky = new Key(1, 0, 1);
        var merged = f.next(f.cells, INNER);
        assertEquals("first", f.blocks.skyWait(sky));
        assertEquals("running", f.cells.skyWait(INNER));
        f.finish(merged);
        f.next(f.blocks, sky);
        assertEquals("running", f.blocks.skyWait(sky));
    }

    @Test void bothLevelsUseOnePoolAndRespectTheMergedWorkerLimit() {
        var f = new Frames(12, 3, 2);
        f.cell(1, 1);
        f.cell(1, 4);
        f.cell(4, 1);
        f.block(1, 1);
        f.block(5, 5);
        for (int i = 0; i < 80 && f.tasks.size() < 3; i++) f.draw();
        assertEquals(2, f.cells.running());
        assertEquals(1, f.blocks.running());
        assertNotNull(f.blocks.runningFor(new Key(1, 0, 1)));
        f.finish(f.next(f.cells, INNER));
        for (int i = 0; i < 80 && f.tasks.size() < 3; i++) f.draw();
        assertEquals(3, f.cells.started());
        assertEquals(1, f.blocks.started());
    }

    @Test void surfaceFirstStillAppliesAndBuriedLevelOneStillPrecedesBlocks() {
        var f = new Frames(8);
        f.archive.reach = 384;
        f.merged.updateLevel(null, BlockPos.containing(EYE), f.fine.publish());
        int[] tops = new int[256];
        Arrays.fill(tops, 32);
        var buried = new CoarseScene.Image(new ShadowVolume.TransportSection(stone().data().cells(), tops, List.of()), true);
        for (int z = 0; z < 4; z++) for (int x = 8; x < 12; x++)
            f.archive.ready.add(new TerrainProvider.Chunk(1, x, z, 0, 1, 0, List.of(buried)));
        f.archive.acknowledge(f.merged);
        f.cell(12, 1);
        f.block(1, 1);
        f.finish(f.next(f.cells, new Key(3, 0, 0)));
        f.finish(f.next(f.cells, new Key(2, 0, 0)));
        f.next(f.blocks, INNER);
    }

    @Test void aBlackAncestorHasARealFaceAndDirectoryEntry() {
        var f = new Frames(4);
        f.shown = f.leading = new Source(1, new Sun(0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0));
        f.cell(1, 1);
        var job = f.next(f.cells, INNER);
        f.finish(job);
        var atlas = job.result.join().atlas();
        int slot = atlas.slot(24, 0, 24, 1);
        assertTrue(slot >= 0);
        assertEquals(0, atlas.component(slot, 1, 0));
        assertFalse(job.tile.empty);
        assertTrue(f.directory.mask(1, 0, 0, 0) > 0);
    }

    @Test void firstTablesGoToLevelOneNearestFirstAheadOfBusyBlockDetailAndItsRefresh() {
        var f = new Frames(16);
        f.block(5, 5);
        var first = f.next(f.blocks, new Key(1, 0, 1));
        f.block(6, 6); // The running solve needs a second pass.
        f.block(1, 1);
        f.cell(4, 1);
        f.cell(1, 1);
        f.finish(first);
        var ancestor = f.next(f.cells, INNER);
        assertTrue(ancestor.tile.inner);
        f.finish(ancestor);
        var outer = f.next(f.cells, OUTER);
        assertFalse(outer.tile.inner);
        f.finish(outer);
        var arriving = f.next(f.blocks, INNER);
        f.finish(arriving);
        assertTrue(ancestor.tile.appearStart < arriving.tile.appearStart);
        assertEquals(ancestor.tile.row, f.directory.row(1, 0, 0, 0));
        assertEquals(arriving.tile.row, f.directory.row(0, 0, 0, 0));
        assertSame(first.tile, f.next(f.blocks, first.key).tile);
    }

    @Test void nearbyEditCanTakeTheLastWorkerBackAndTheAncestorKeepsItsTurn() {
        var f = new Frames(8);
        f.cell(1, 1);
        f.block(1, 1);
        var interrupted = f.next(f.cells, INNER);
        f.fine.blockEdited(new BlockPos(16, 2, 16), new GiScene.Edit(VoxelTransport.AIR,
            VoxelTransport.DIFFUSE | 0xffffff, false, false, null, null), 0);
        f.draw();
        assertTrue(interrupted.result.isCancelled());
        var edit = f.next(f.blocks, INNER);
        assertTrue(edit.edit);
        f.finish(edit);
        assertSame(interrupted.tile, f.next(f.cells, INNER).tile);
    }

    @Test void lastChildKeepsTheAncestorForLookBackThenTakesExclusiveOwnership() {
        var f = new Frames(16);
        f.openSky();
        // A section borrowed from the client has its own air array.
        var air = new CoarseScene.Image(new ShadowVolume.TransportSection(new int[4096], new int[256], List.of()), false);
        f.fine.set(7, 0, air);
        f.cell(1, 1);
        var ancestor = f.next(f.cells, INNER); // The ancestor is in flight when the child arrives.
        f.block(1, 1);
        f.block(5, 5);
        f.finish(ancestor);
        int row = ancestor.tile.row;
        f.finish(f.next(f.blocks, new Key(1, 0, 1)));
        var last = f.next(f.blocks, INNER);
        f.tick += 100;
        f.draw();
        assertEquals(row, f.directory.row(1, 0, 0, 0));
        f.finish(last);
        int end = last.tile.appearStart + last.tile.appearMs;
        while (f.store.clockMs((f.tick + 1) * .05) < end) f.draw();
        assertEquals(row, f.directory.row(1, 0, 0, 0));
        f.draw();
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        assertEquals(row, ancestor.tile.row);
        assertEquals(3, f.directory.usedRows());
        // A section of a previously open child is now unknown. The same ancestor is
        // available on this draw and throughout the next child's entire appearance.
        f.fine.set(7, 0, null);
        f.draw();
        assertEquals(row, f.directory.row(1, 0, 0, 0));
        f.block(7, 0);
        f.finish(f.next(f.blocks, OUTER));
        assertEquals(row, f.directory.row(1, 0, 0, 0));
    }

    @Test void aCompletedChildWithNoExposedFacesNeedsNoAppearance() {
        var f = new Frames(8);
        f.openSky();
        f.cell(1, 1);
        var ancestor = f.next(f.cells, INNER); // The ancestor is in flight when the child arrives.
        int[] cells = new int[4096];
        Arrays.fill(cells, VoxelTransport.BLOCKER);
        cells[8 + 16 * 8 + 256 * 8] = VoxelTransport.DIFFUSE | 0xffffff;
        f.fine.set(9, 0, new CoarseScene.Image(new ShadowVolume.TransportSection(cells, new int[256], List.of()), true));
        f.finish(ancestor);
        var child = f.next(f.blocks, INNER);
        assertTrue(f.directory.row(1, 0, 0, 0) > 0);
        f.finish(child);
        assertTrue(child.tile.empty);
        assertEquals(-1, f.directory.mask(0, 0, 0, 0));
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        assertTrue(ancestor.tile.handedOff);
        assertEquals(1, f.directory.usedRows());
        f.block(1, 1);
        f.draw();
        assertEquals(ancestor.tile.row, f.directory.row(1, 0, 0, 0));
        assertTrue(ancestor.tile.row > 0);
        f.blocks.reset();
        f.cells.reset();
        assertEquals(0, f.directory.usedRows());
    }

    @Test void revokingAReceiverFreeChildRestoresTheAncestorOnThisDraw() {
        var f = new Frames(8);
        f.openSky();
        f.cell(1, 1);
        var ancestor = f.next(f.cells, INNER); // The ancestor is in flight when the child arrives.
        f.block(1, 1);
        f.finish(ancestor);
        f.finish(f.next(f.blocks, INNER));
        f.tick += 100;
        f.draw();
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        f.fine.blockEdited(new BlockPos(7 * 16, 0, 0), new GiScene.Edit(VoxelTransport.DIFFUSE,
            VoxelTransport.BLOCKER, false, false, null, null), 0);
        f.draw();
        assertEquals(VoxelTransport.UNKNOWN, f.fine.publish().cell(7 * 16, 0, 0));
        assertEquals(ancestor.tile.row, f.directory.row(1, 0, 0, 0));
        assertTrue(ancestor.tile.row > 0);
    }

    @Test void anAncestorLeavingBlockOwnershipReturnsWithBothReleaseEndpoints() {
        var f = new Frames(8);
        f.openSky();
        f.cell(1, 1);
        var ancestor = f.next(f.cells, INNER); // The ancestor is in flight when the child arrives.
        f.block(1, 1);
        f.finish(ancestor);
        int old = ancestor.tile.row;
        f.finish(f.next(f.blocks, INNER));
        f.tick += 100;
        f.draw();
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        f.leading = B;
        f.finish(f.next(f.blocks, INNER));
        f.finish(f.next(f.cells, INNER));
        f.shown = B;
        f.release = new Release(null, f.tick * .05, 5, 0);
        f.draw();
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        f.archive.nearest = 0;
        f.merged.updateLevel(null, BlockPos.containing(EYE), f.fine.publish());
        f.draw();
        assertEquals(ancestor.tile.row, f.directory.row(1, 0, 0, 0));
        assertEquals(old, ancestor.tile.priorRow);
        assertTrue(f.directory.hasPrior(1, 0, 0, 0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyAFullyCoveredAncestorYieldsItsRefreshToTheOuterTable(boolean complete) {
        var f = new Frames(16);
        f.cell(1, 1);
        f.cell(4, 1);
        for (int z : new int[] {1, 5}) for (int x : new int[] {1, 5})
            if (complete || x != 1 || z != 1) f.block(x, z);
        f.finish(f.next(f.cells, INNER));
        f.finish(f.next(f.cells, OUTER));
        int count = complete ? 4 : 3;
        for (int i = 0; i < count; i++) {
            for (int j = 0; j < 40 && f.blocks.running() == 0; j++) f.draw();
            assertEquals(1, f.blocks.running());
            f.tasks.remove().run();
            f.draw();
        }
        // This section lies in both solves. The nearer ancestor is normally first.
        f.cell(3, 1);
        f.finish(f.next(f.cells, complete ? OUTER : INNER));
        f.next(f.cells, complete ? INNER : OUTER);
    }

    @Test void aBlockReclaimsTheAncestorBeforeTheOuterTableAndTheAncestorCannotDisplaceEither() {
        var f = new Frames(2);
        f.cell(1, 1);
        f.cell(4, 1);
        f.block(1, 1);
        f.finish(f.next(f.cells, INNER));
        f.finish(f.next(f.cells, OUTER));
        int outer = f.directory.row(1, 1, 0, 0);
        assertTrue(outer > 0 && f.directory.row(1, 0, 0, 0) > 0);
        f.finish(f.next(f.blocks, INNER));
        int block = f.directory.row(0, 0, 0, 0);
        assertTrue(block > 0);
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        f.cell(2, 1);
        f.finish(f.next(f.cells, INNER));
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        assertEquals(block, f.directory.row(0, 0, 0, 0));
        assertEquals(outer, f.directory.row(1, 1, 0, 0));
        assertEquals(2, f.directory.usedRows());
    }

    @Test void anOuterTableCanReclaimANearerAncestorButNotTheBlockTable() {
        var f = new Frames(2);
        f.cell(1, 1);
        f.block(1, 1);
        f.finish(f.next(f.cells, INNER));
        f.finish(f.next(f.blocks, INNER));
        int block = f.directory.row(0, 0, 0, 0);
        int ancestor = f.directory.row(1, 0, 0, 0);
        assertTrue(ancestor > 0 && block > 0);
        f.cell(4, 1);
        f.finish(f.next(f.cells, OUTER));
        assertEquals(ancestor, f.directory.row(1, 1, 0, 0));
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        assertEquals(block, f.directory.row(0, 0, 0, 0));
        assertEquals(2, f.directory.usedRows());
    }

    @Test void retainedBlockCatchesAnAlreadyReleasedSunBeforeDistantFirstTables() {
        var f = new Frames(16);
        f.openSky();
        f.block(1, 1);
        f.cell(1, 1);
        var ancestor = f.next(f.cells, INNER);
        f.finish(ancestor);
        var block = f.next(f.blocks, INNER);
        f.finish(block);
        f.tick += 100;
        f.draw();
        assertTrue(ancestor.tile.handedOff);

        // The release took place elsewhere. On return the block still shows A,
        // a merged table is missing and a remote first table is also queued.
        f.shown = f.leading = B;
        f.cell(4, 1);
        var catchUp = f.next(f.blocks, INNER);
        assertEquals(A.generation(), block.tile.displayedGeneration);
        assertEquals(B.generation(), catchUp.generation);
        f.finish(catchUp);
        assertEquals(B.generation(), block.tile.displayedGeneration);
        assertTrue(f.directory.hasPrior(0, 0, 0, 0));
        f.finish(f.next(f.cells, INNER));
        assertTrue(ancestor.tile.handedOff);
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        f.next(f.cells, OUTER);
    }

    @Test void proposedSunStartsWithBlockLeadsAndTheAncestorWaitsForTheSameRelease() {
        var f = new Frames(8);
        f.cell(1, 1);
        f.block(1, 1);
        f.finish(f.next(f.cells, INNER));
        f.finish(f.next(f.blocks, INNER));
        int before = f.directory.row(1, 0, 0, 0);
        f.leading = B;
        f.finish(f.next(f.blocks, INNER));
        var staged = f.next(f.cells, INNER);
        f.finish(staged);
        assertEquals(before, f.directory.row(1, 0, 0, 0));
        assertEquals(A.generation(), staged.tile.displayedGeneration);
        int after = staged.tile.stagedRow;
        assertTrue(after > 0 && after != before);
        f.release = new Release(null, f.tick * .05, 5, 0);
        f.shown = B;
        f.draw();
        assertEquals(after, f.directory.row(1, 0, 0, 0));
        assertEquals(B.generation(), staged.tile.displayedGeneration);
        assertTrue(f.directory.hasPrior(1, 0, 0, 0));
        assertEquals(before, staged.tile.priorRow);
        assertEquals(f.release.start() + f.release.duration(), staged.tile.priorEnd);
        f.tick += 101;
        f.draw();
        assertFalse(f.directory.hasPrior(1, 0, 0, 0));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void neitherADisplayedNorALateAncestorSurvivesAnUnpreparedSunChange(boolean displayed) {
        var f = new Frames(8);
        f.cell(1, 1);
        var old = f.next(f.cells, INNER);
        if (displayed) f.finish(old);
        f.shown = f.leading = B;
        f.release = new Release(null, f.tick * .05, 5, 0);
        f.draw();
        if (!displayed) f.finish(old);
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        assertFalse(f.directory.hasPrior(1, 0, 0, 0));
        assertEquals(0, f.directory.usedRows());
        var replacement = f.next(f.cells, INNER);
        f.finish(replacement);
        assertEquals(B.generation(), replacement.tile.displayedGeneration);
        assertFalse(f.directory.hasPrior(1, 0, 0, 0));
    }

    @Test void oneRowCannotExposeAFutureSunOrKeepAnOldOnePastRelease() {
        var f = new Frames(1);
        f.cell(1, 1);
        var first = f.next(f.cells, INNER);
        f.finish(first);
        int row = first.tile.row;
        f.leading = B;
        f.finish(f.next(f.cells, INNER));
        assertEquals(row, f.directory.row(1, 0, 0, 0));
        assertEquals(A.generation(), first.tile.displayedGeneration);
        assertEquals(-1, first.tile.stagedRow);
        assertEquals(0, f.cells.running());
        f.shown = B;
        f.release = new Release(null, f.tick * .05, 5, 0);
        f.draw();
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        f.finish(f.next(f.cells, INNER));
        assertEquals(row, f.directory.row(1, 0, 0, 0));
        assertEquals(B.generation(), first.tile.displayedGeneration);
    }

    @Test void anOuterTileEnteringTheHoleCannotFadeFromASkippedSun() {
        var f = new Frames(8);
        f.archive.nearest = 0;
        f.merged.updateLevel(null, BlockPos.containing(EYE), f.fine.publish());
        f.cell(1, 1);
        var first = f.next(f.cells, INNER);
        f.finish(first);
        assertFalse(first.tile.inner);
        // A was valid outside the hole. The next proposed table skips B on this tile.
        f.shown = B;
        f.leading = new Source(3, new Sun(-.6, .8, 0, 1));
        f.finish(f.next(f.cells, INNER));
        assertEquals(A.generation(), first.tile.displayedGeneration);
        f.shown = f.leading;
        f.release = new Release(null, f.tick * .05, 5, 0);
        f.archive.nearest = 128;
        f.merged.updateLevel(null, BlockPos.containing(EYE), f.fine.publish());
        f.draw();
        assertTrue(first.tile.inner);
        assertEquals(3, first.tile.displayedGeneration);
        assertFalse(f.directory.hasPrior(1, 0, 0, 0));
    }

    @Test void firstAncestorWaitsForReleaseAndWorldChangeDropsStagedAndRunningWork() {
        var f = new Frames(8);
        f.cell(1, 1);
        f.cell(4, 1);
        f.leading = B;
        var first = f.next(f.cells, INNER);
        f.finish(first);
        assertTrue(first.tile.stagedRow > 0);
        assertEquals(-1, f.directory.mask(1, 0, 0, 0));
        var pending = f.next(f.cells, OUTER);
        f.blocks.reset(); f.cells.reset();
        assertEquals(0, f.directory.usedRows());
        assertTrue(pending.result.isCancelled());
        f.store.clear();
        f.fine.clear(); f.merged.clear();
        f.open();
        f.tasks.remove().run();
        f.draw();
        assertNull(f.cells.runningFor(OUTER));
        f.cell(1, 1);
        assertNotSame(first.tile, f.next(f.cells, INNER).tile);
    }
}
