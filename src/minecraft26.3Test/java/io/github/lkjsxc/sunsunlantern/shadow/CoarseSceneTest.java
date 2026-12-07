package io.github.lkjsxc.sunsunlantern.shadow;

import static org.junit.jupiter.api.Assertions.*;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Support;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseDependencies;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.GiCelestialAdmission;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

class CoarseSceneTest {
    private static final int WHITE = VoxelTransport.DIFFUSE | 0xd0d0d0;
    private static final Sun SUN = new Sun(0, 1, 0, 1, 1, 1, 1, 0, 0, 0, 0);
    private static CoarseScene.Image floor(List<Source> lights) {
        int[] cells = new int[4096], tops = new int[256];
        Arrays.fill(cells, 0, 256, WHITE);
        return new CoarseScene.Image(new ShadowVolume.TransportSection(cells, tops, lights), true);
    }
    private static CoarseScene scene(CoarseScene.Image first) {
        var scene = new CoarseScene();
        scene.move(new CoarseScene.Bounds(0, 0, 0, 10, 4, 1), 0);
        scene.set(0, 0, first);
        scene.set(8, 0, floor(List.of()));
        scene.publish();
        scene.takeRevocations();
        return scene;
    }
    private static CoarseField solve(CoarseScene.Snapshot capture, Sun sun) {
        var prepared = capture.prepare();
        var field = new CoarseField(prepared, prepared.bounds(), sun, Quality.FAST);
        for (int n = 0; !field.complete(); n++) {
            assertTrue(n < 100_000); field.advance(1_000_000);
        }
        field.snapshot();
        return field;
    }

    @Test void firstSeenOccludersKeepThePinnedSolveAliveThroughAtlasCompletion() {
        var image = floor(List.of());
        var scene = scene(image);
        var pinned = scene.snapshot().prepare();
        var field = new CoarseField(pinned, pinned.bounds(), SUN, Quality.FAST);
        CoarseAtlas.Builder builder = null;

        for (int tick = 0; tick < 18; tick++) {
            int x = 2 + tick % 6, y = 1 + tick / 6;
            scene.set(x, y, image, pinned);
            var latest = scene.publish();
            assertTrue(latest.geometryRevision() > pinned.geometryRevision());
            assertEquals(pinned.revocationRevision(), latest.revocationRevision());
            assertTrue(scene.takeRevocations().isEmpty());
            assertTrue(latest.knownSection(x, y, 0));
            assertFalse(pinned.knownSection(x, y, 0));

            // A zero time budget advances exactly one bounded work unit.
            for (int step = 0; step < 2048 && !field.complete(); step++) field.advance(0);
            if (!field.complete()) continue;
            if (builder == null) builder = new CoarseAtlas.Builder(field.snapshot(), pinned, field.faceCount());
            for (int step = 0; step < 256 && !builder.complete(); step++) builder.advance(0);
            if (builder.complete()) {
                assertTrue(tick > 0);
                var atlas = builder.result();
                int receiver = atlas.slot(0, 0, 0, 1);
                assertTrue(receiver >= 0);
                assertEquals(1, atlas.component(receiver, 1, 0));
                return;
            }
        }
        fail("the pinned solve and atlas must finish while new sections are arriving");
    }

    @Test void backgroundJobsFinishWithoutFramesAndKeepUnknownSunRaysConservative() {
        var image = floor(List.of());
        var scene = scene(image);
        var sun = new Sun(0.8, 0.6, 0, 1, 1, 1, 1, 0, 0, 0, 0);
        var source = new GiCelestialAdmission.Source(1, sun);
        var queue = new ArrayDeque<Runnable>();
        var early = new CoarseTerrain.Job(scene.snapshot(), source);
        early.submit(queue::add, null, 0, 1, System.nanoTime(), Quality.FULL);

        scene.set(1, 0, image, early.target);
        scene.set(2, 0, image, early.target);
        var ready = new CoarseTerrain.Job(scene.publish(), source);
        ready.submit(queue::add, null, 0, 2, System.nanoTime(), Quality.FULL);
        assertTrue(scene.takeRevocations().isEmpty());

        assertEquals(2, queue.size());
        queue.remove().run();
        queue.remove().run();

        var before = early.result.join();
        var after = ready.result.join();
        assertTrue(before.slices > 1);
        assertTrue(after.slices > 1);
        assertFalse(before.scene.knownSection(1, 0, 0));
        assertTrue(after.scene.knownSection(1, 0, 0));
        var earlyAtlas = before.builder.result();
        var readyAtlas = after.builder.result();
        int earlyFace = earlyAtlas.slot(15, 0, 0, 1), readyFace = readyAtlas.slot(15, 0, 0, 1);
        assertTrue(earlyFace >= 0 && readyFace >= 0);
        assertEquals(0, earlyAtlas.component(earlyFace, 1, 0));
        assertEquals(0.6, readyAtlas.component(readyFace, 1, 0), 0.001);
    }

    @Test void capturedRaySupportBeyondReceiverBoundsKeepsItsActualOccluders() {
        var scene = new CoarseScene();
        scene.move(new CoarseScene.Bounds(-1, 0, -1, 3, 3, 3, 1), 0);
        scene.set(4, 0, floor(List.of()));
        var sun = new Sun(.6, .8, 0, 1, 1, 1, 1, 0, 0, 0, 0);
        var initial = scene.publish();
        assertEquals(0, solve(initial, sun).incident(15, 0, 1, 1)[0]);

        scene.set(5, 0, floor(List.of()));
        scene.set(5, 1, CoarseScene.airSection(1, new int[256]));
        var supported = scene.publish();
        assertTrue(initial.sameReceiverMask(supported));
        assertFalse(supported.knownSection(1, 0, 0));
        assertEquals(1, supported.receiverRegions().size());
        assertEquals(1, supported.sectionWidth());
        assertEquals(VoxelTransport.AIR, supported.cell(20, 20, 1));
        assertEquals(.8, solve(supported, sun).incident(15, 0, 1, 1)[0], .001);

        var support = floor(List.of());
        support.data().cells()[272] = VoxelTransport.BLOCKER;
        scene.set(5, 0, support);
        var occluded = scene.publish();
        assertTrue(supported.sameReceiverMask(occluded));
        assertEquals(0, solve(occluded, sun).incident(15, 0, 1, 1)[0]);

        scene.set(4, 1, CoarseScene.airSection(1, new int[256]));
        assertFalse(occluded.sameReceiverMask(scene.publish()));
    }

    @Test void tileSolvesTheSameTransportAndPublishesOnlyItsOwnFaces() {
        var scene = scene(floor(List.of()));
        scene.set(7, 0, floor(List.of()));
        var capture = scene.publish();
        var receivers = CoarseTiles.Box.receivers(capture);
        assertEquals(new CoarseTiles.Box(0, 0, 0, 9, 3, 0), receivers);
        var key = new CoarseTiles.Key(2, 0, 0);
        var plan = CoarseTiles.Plan.of(key, receivers);
        assertEquals(new CoarseTiles.Box(8, 0, 0, 9, 3, 0), plan.core());
        assertEquals(new CoarseTiles.Box(7, 0, 0, 9, 3, 0), plan.solve());
        assertEquals(new CoarseTiles.Box(5, -2, -2, 11, 5, 2), plan.link());
        assertEquals(new CoarseTiles.Box(3, -2, -4, 13, 7, 4), plan.sun());
        assertNull(CoarseTiles.Plan.of(new CoarseTiles.Key(3, 0, 0), receivers));
        assertEquals(key, CoarseTiles.order(receivers, 8, 0, 0).get(0));
        assertEquals(new CoarseTiles.Key(0, 0, 0), CoarseTiles.order(receivers, 1, 0, 0).get(0));

        var job = new CoarseTiles.Job(key, plan, capture, 1, 0);
        job.submit(Runnable::run, null, SUN, Quality.FAST);
        var first = job.result.join();
        assertFalse(first.relit());
        int near = first.atlas().slot(131, 0, 5, 1);
        assertTrue(near >= 0);
        var whole = solve(capture, SUN);
        assertEquals(whole.incident(131, 0, 5, 1)[0], first.atlas().component(near, 1, 0));
        // The collar is solved for its bounce and left to the tile that owns it.
        assertTrue(first.field().incident(120, 0, 5, 1)[0] > 0);
        assertTrue(first.atlas().slot(120, 0, 5, 1) < 0);
        assertTrue(first.atlas().slot(3, 0, 5, 1) < 0);
        assertEquals(256, first.atlas().faces());

        var tile = new CoarseTiles.Tile(key);
        assertEquals(CoarseTiles.Need.FRESH, tile.need(plan, capture, 1));
        tile.solved = plan; tile.scene = capture; tile.generation = 1; tile.field = first.field();
        assertEquals(CoarseTiles.Need.NONE, tile.need(plan, capture, 1));
        // An unchanged neighbourhood keeps its ray links for the next Sun.
        assertEquals(CoarseTiles.Need.RELIGHT, tile.need(plan, capture, 2));
        var dim = new Sun(0, 1, 0, 0.5f, 1, 1, 1, 0, 0, 0, 0);
        var next = new CoarseTiles.Job(key, plan, capture, 2, 0);
        next.submit(Runnable::run, first.field(), dim, Quality.FAST);
        var second = next.result.join();
        assertTrue(second.relit());
        assertEquals(0.5, second.atlas().component(second.atlas().slot(131, 0, 5, 1), 1, 0), 0.001);

        // Sections out of reach leave the tile alone. One the Sun ray can read
        // re-lights it; one a gather ray can read needs new links.
        scene.set(0, 1, floor(List.of()));
        assertEquals(CoarseTiles.Need.NONE, tile.need(plan, scene.publish(), 1));
        scene.set(4, 1, floor(List.of()));
        assertEquals(CoarseTiles.Need.RELIGHT, tile.need(plan, scene.publish(), 1));
        tile.field = null;
        assertEquals(CoarseTiles.Need.FRESH, tile.need(plan, scene.publish(), 1));
        tile.field = first.field();
        scene.set(6, 1, floor(List.of()));
        assertEquals(CoarseTiles.Need.FRESH, tile.need(plan, scene.publish(), 1));
        assertTrue(scene.capturedAround(3, -2, -4, 13, 7, 4));

        // A domain that moved away keeps what was solved; one that grew over the tile does not.
        var wider = CoarseTiles.Plan.of(key, new CoarseTiles.Box(0, 0, 0, 11, 3, 0));
        assertEquals(CoarseTiles.Need.FRESH, tile.need(wider, capture, 1));
        tile.solved = wider;
        assertEquals(CoarseTiles.Need.NONE, tile.need(plan, capture, 1));
    }

    @Test void canceledTileJobCannotSupplyAnAtlas() {
        var scene = scene(floor(List.of()));
        var capture = scene.snapshot();
        var key = new CoarseTiles.Key(0, 0, 0);
        var queue = new ArrayDeque<Runnable>();
        var job = new CoarseTiles.Job(key, CoarseTiles.Plan.of(key, CoarseTiles.Box.receivers(capture)), capture, 1, 0);
        job.submit(queue::add, null, SUN, Quality.FAST);
        job.result.cancel(false);
        queue.remove().run();
        assertTrue(job.result.isCancelled());
    }

    @Test void canceledBackgroundJobCannotSupplyAnAtlas() {
        var scene = scene(floor(List.of()));
        var queue = new ArrayDeque<Runnable>();
        var source = new GiCelestialAdmission.Source(1, SUN);
        var job = new CoarseTerrain.Job(scene.snapshot(), source);
        job.submit(queue::add, null, 0, 1, System.nanoTime(), Quality.FAST);
        job.cancel();
        queue.remove().run();
        assertTrue(job.result.isCancelled());
    }

    @Test void unchangedUnloadReloadKeepsRevisionsSnapshotAndCoverage() {
        var original = floor(List.of());
        var scene = scene(original);
        var before = scene.snapshot();
        var field = solve(before, SUN);
        assertTrue(field.incident(0, 0, 0, 1)[0] > 0);
        byte[] mask = new byte[40]; before.writeKnown(mask, null, null);

        scene.chunkChanged(null, 0, 0, true);
        assertSame(before, scene.publish());
        scene.chunkChanged(null, 0, 0, false);
        // A new chunk allocation supplies equal immutable contents.
        scene.set(0, 0, new CoarseScene.Image(new ShadowVolume.TransportSection(
            original.data().cells().clone(), original.data().tops().clone(), List.of()), true));
        var after = scene.publish();
        assertSame(before, after);
        assertEquals(before.revision(), after.revision());
        assertEquals(before.geometryRevision(), after.geometryRevision());
        assertEquals(before.sourceRevision(), after.sourceRevision());
        assertEquals(before.revocationRevision(), after.revocationRevision());
        assertTrue(scene.takeRevocations().isEmpty());
        byte[] reloaded = new byte[40]; after.writeKnown(reloaded, null, null);
        assertArrayEquals(mask, reloaded);
        assertTrue(field.dependencies().coverage().validAt(0, 0, 0));
        assertEquals(WHITE, after.cell(0, 0, 0));
    }

    @Test void archivedGeometryKeepsMeshLightingUntilItsAtlasIsReady() {
        var original = floor(List.of());
        var scene = scene(new CoarseScene.Image(original.data(), true, true));
        var first = scene.snapshot();
        byte[] mask = new byte[40];
        assertTrue(first.knownSection(0, 0, 0));
        first.writeKnown(mask, null, null);
        assertEquals(0, mask[0]);
        assertEquals(1, mask[8]);
        first.writeKnown(mask, first, null);
        assertEquals(1, mask[0]);

        var edited = floor(List.of());
        edited.data().cells()[256] = VoxelTransport.BLOCKER;
        scene.set(0, 0, new CoarseScene.Image(edited.data(), true, true));
        var refreshed = scene.publish();
        assertFalse(refreshed.sameReceiverMask(first));
        refreshed.writeKnown(mask, first, null);
        assertEquals(0, mask[0]);
        refreshed.writeKnown(mask, refreshed, first);
        assertEquals(1, mask[0]);
    }

    @Test void movingArchiveWindowDropsCoverageWithoutRevokingRetainedGeometry() {
        var original = floor(List.of());
        var archived = new CoarseScene.Image(original.data(), true, true);
        var scene = scene(archived);
        var before = scene.snapshot();
        var moved = new DhCoarseArchive.Window(new CoarseScene.Bounds(0, 0, 0, 10, 4, 1), 1, 4);
        scene.discardArchivedOutside(moved);
        var after = scene.publish();

        assertFalse(after.sameReceiverMask(before));
        assertEquals(before.revocationRevision(), after.revocationRevision());
        assertTrue(scene.takeRevocations().isEmpty());
        byte[] mask = new byte[40];
        after.writeKnown(mask, before, null);
        assertEquals(0, mask[0]);
        assertEquals(1, mask[8]);
        assertTrue(before.knownSection(0, 0, 0));

        scene.set(0, 0, archived, before);
        assertTrue(scene.takeRevocations().isEmpty());
        scene.discardArchivedOutside(null);
        assertTrue(scene.hasRevocations());
    }

    @Test void staleArchiveSolveCannotReplaceReceiversRecapturedOnTheReturn() {
        var original = floor(List.of());
        var archived = new CoarseScene.Image(original.data(), true, true);
        var scene = new CoarseScene();
        var bounds = new CoarseScene.Bounds(0, 0, 0, 10, 4, 1, 0, 1);
        scene.move(bounds, 0);
        scene.set(0, 0, archived);
        scene.set(8, 0, original);
        var retained = scene.publish();
        scene.discardArchivedOutside(new DhCoarseArchive.Window(bounds, 1, 4));
        var away = scene.publish();
        assertFalse(away.losesRetainedReceivers(retained, away));

        scene.set(0, 0, archived, retained);
        var returned = scene.publish();
        assertEquals(retained.revocationRevision(), returned.revocationRevision());
        assertTrue(returned.losesRetainedReceivers(retained, away));
        assertFalse(returned.losesRetainedReceivers(retained, returned));

        scene.discardArchivedOutside(null);
        assertFalse(scene.publish().losesRetainedReceivers(retained, away));
    }

    @Test void residentHeightBelowArchivedSectionDoesNotInvalidateItsLight() {
        var original = floor(List.of());
        original.data().cells()[0] = VoxelTransport.AIR;
        original.data().tops()[0] = Integer.MIN_VALUE;
        var archived = new CoarseScene.Image(original.data(), true, true);
        var residentTops = original.data().tops().clone();
        residentTops[0] = -17;
        var resident = new CoarseScene.Image(
            new ShadowVolume.TransportSection(original.data().cells(), residentTops, List.of()), true);

        var scene = scene(archived);
        scene.set(0, 0, resident);
        assertFalse(scene.hasRevocations());

        scene = scene(archived);
        var pinned = scene.snapshot();
        scene.discardArchivedOutside(new DhCoarseArchive.Window(new CoarseScene.Bounds(0, 0, 0, 10, 4, 1), 1, 4));
        scene.set(0, 0, resident, pinned);
        assertFalse(scene.hasRevocations());

        var changedTops = residentTops.clone();
        changedTops[0] = 0;
        var changed = new CoarseScene.Image(
            new ShadowVolume.TransportSection(original.data().cells(), changedTops, List.of()), true);
        scene.set(0, 0, changed);
        assertTrue(scene.hasRevocations());
        assertFalse(scene.publish().openSky(0, 0, 0));
    }

    @Test void archivedTorchRemovalRetainsAtlasGeometryAndSubtractsTheSource() {
        var torch = new Source(0, 2, 0, 128, 128, 128, 15, 0, true, Support.NONE, false, Spill.NONE);
        var original = floor(List.of(torch));
        var scene = scene(new CoarseScene.Image(original.data(), true, true));
        var before = scene.snapshot();
        var lit = solve(before, SUN);
        var builder = new CoarseAtlas.Builder(lit.snapshot(), before, lit.faceCount());
        while (!builder.complete()) builder.advance(Long.MAX_VALUE);
        var atlas = builder.result();
        var coverage = lit.dependencies().coverage(atlas);

        scene.set(0, 0, new CoarseScene.Image(floor(List.of()).data(), true, true), before);
        var after = scene.publish();
        assertTrue(after.sameGeometry(before));
        assertTrue(after.sourceRevision() > before.sourceRevision());
        assertEquals(0, after.emission(0, 2, 0));
        assertTrue(coverage.revoke(scene.takeRevocations()));
        assertTrue(coverage.sourceEditBytes() > 0);
        assertEquals(CoarseDependencies.Coverage.State.FULL, coverage.state(0, 0, 0, 1));
        assertEquals(CoarseDependencies.Coverage.State.FULL, coverage.state(128, 0, 0, 1));
        byte[] mask = new byte[40];
        after.writeKnown(mask, before, null);
        assertEquals(1, mask[0]);
    }

    @Test void missingArchiveRingPreservesOnlyTheCertifiedClientSkyEdge() {
        var scene = new CoarseScene();
        scene.move(new CoarseScene.Bounds(-1, 0, -1, 5, 4, 5, 0, 1), 0);
        scene.set(13, 0, floor(List.of()));
        scene.set(13, 1, CoarseScene.airSection(1, new int[256]));
        var missingArchive = scene.publish();

        assertTrue(missingArchive.openSkyEdge(47, 22, 20, 48, 20));
        assertFalse(missingArchive.openSkyEdge(32, 22, 20, 31, 20));
        assertFalse(missingArchive.openSkyEdge(47, 2, 20, 48, 20));
        var sun = new Sun(.2, Math.sqrt(.96), 0, 1, 1, 1, 1, 0, 0, 0, 0);
        assertEquals(Math.sqrt(.96), solve(missingArchive, sun).incident(43, 0, 20, 1)[0], .001);

        int[] blocked = new int[4096];
        Arrays.fill(blocked, VoxelTransport.BLOCKER);
        scene.set(14, 1, new CoarseScene.Image(
            new ShadowVolume.TransportSection(blocked, new int[256], List.of()), false, true));
        var capturedArchive = scene.publish();

        assertFalse(capturedArchive.openSkyEdge(47, 22, 20, 48, 20));
        assertEquals(0, solve(capturedArchive, sun).incident(43, 0, 20, 1)[0]);
    }

    @Test void decodedBlockEditRevokesOnlyDependentSections() {
        var scene = scene(floor(List.of()));
        var before = scene.snapshot();
        var coverage = solve(before, SUN).dependencies().coverage();
        scene.blockEdited(new BlockPos(2, 2, 2),
            new GiScene.Edit(VoxelTransport.AIR, WHITE, false, false, null, null), 0);
        var after = scene.publish();
        assertTrue(after.revocationRevision() > before.revocationRevision());
        coverage.revoke(scene.takeRevocations());
        assertFalse(coverage.validAt(0, 0, 0));
        assertTrue(coverage.validAt(128, 0, 0));
        assertEquals(VoxelTransport.AIR, before.cell(2, 2, 2), "published scenes remain immutable");
        assertEquals(WHITE, after.cell(2, 2, 2));
        assertTrue(after.knownSection(0, 0, 0));
    }

    @Test void occluderAboveLitReceiverRevokesAndReplacementHasNoDirectSun() {
        var scene = scene(floor(List.of()));
        var before = scene.snapshot();
        var lit = solve(before, SUN);
        assertEquals(1, lit.incident(0, 0, 0, 1)[0]);
        var coverage = lit.dependencies().coverage();
        scene.blockEdited(new BlockPos(0, 2, 0),
            new GiScene.Edit(VoxelTransport.AIR, WHITE, false, true, null, null), 2);
        var after = scene.publish();
        coverage.revoke(scene.takeRevocations());
        assertFalse(coverage.validAt(0, 0, 0)); assertTrue(coverage.validAt(128, 0, 0));
        assertFalse(after.openSky(0, 1, 0));
        var shaded = solve(after, SUN);
        assertEquals(0, shaded.incident(0, 0, 0, 1)[0]);

        var shadedCoverage = shaded.dependencies().coverage();
        scene.blockEdited(new BlockPos(0, 2, 0),
            new GiScene.Edit(WHITE, VoxelTransport.AIR, true, false, null, null), 0);
        shadedCoverage.revoke(scene.takeRevocations());
        assertFalse(shadedCoverage.validAt(0, 0, 0));
        assertTrue(shadedCoverage.validAt(128, 0, 0));
        assertEquals(1, solve(scene.publish(), SUN).incident(0, 0, 0, 1)[0]);
    }

    @Test void removedTorchRevokesCapturedLightWithUnchangedVoxelMaterial() {
        var torch = new Source(0, 2, 0, 128, 128, 128, 15, 0, true, Support.NONE, false, Spill.NONE);
        var scene = scene(floor(List.of(torch)));
        var night = new Sun(0, 1, 0, 0, 1, 1, 1, 0, 0, 0, 0);
        var lit = solve(scene.snapshot(), night);
        assertTrue(lit.incident(0, 0, 0, 1)[0] > 0);

        scene.blockEdited(new BlockPos(0, 2, 0),
            new GiScene.Edit(VoxelTransport.AIR, VoxelTransport.AIR, false, false, torch, null), 0);
        var coverage = lit.dependencies().coverage();
        coverage.revoke(scene.takeRevocations());
        assertFalse(coverage.validAt(0, 0, 0));
        assertTrue(coverage.validAt(128, 0, 0));
        assertEquals(0, solve(scene.publish(), night).incident(0, 0, 0, 1)[0]);
    }

    @Test void reloadDetectsChangedHeightAndRemovedSourceWithoutChunkLoss() {
        var torch = new Source(0, 2, 0, 128, 128, 128, 15, 0, true, Support.NONE, false, Spill.NONE);
        var original = floor(List.of(torch));
        var scene = scene(original);
        var before = scene.snapshot();
        var coverage = solve(before, SUN).dependencies().coverage();
        scene.chunkChanged(null, 0, 0, true); scene.chunkChanged(null, 0, 0, false);
        int[] tops = original.data().tops().clone(); tops[0] = 40;
        scene.set(0, 0, new CoarseScene.Image(
            new ShadowVolume.TransportSection(original.data().cells().clone(), tops, List.of()), true));
        var after = scene.publish();
        assertEquals(before.cell(0, 2, 0), after.cell(0, 2, 0));
        assertTrue(before.emission(0, 2, 0) > 0); assertEquals(0, after.emission(0, 2, 0));
        assertTrue(before.openSky(0, 15, 0)); assertFalse(after.openSky(0, 15, 0));
        coverage.revoke(scene.takeRevocations());
        assertFalse(coverage.validAt(0, 0, 0)); assertTrue(coverage.validAt(128, 0, 0));
    }

    @Test void recenterKeepsOverlappingCaptureAndRevocationRevision() {
        var scene = scene(floor(List.of()));
        var before = scene.snapshot();
        scene.chunkChanged(null, 0, 0, true);
        scene.move(new CoarseScene.Bounds(-1, 0, 0, 10, 4, 1), 0);
        var shifted = scene.publish();
        assertFalse(before.sameReceiverMask(shifted));
        assertEquals(before.revocationRevision(), shifted.revocationRevision());
        assertTrue(shifted.knownSection(0, 0, 0)); assertTrue(shifted.knownSection(8, 0, 0));
        assertEquals(before.cell(0, 0, 0), shifted.cell(0, 0, 0));
        assertTrue(scene.takeRevocations().isEmpty());
    }

    @Test void recenteredColumnWithOlderEndpointEvidenceStillRevokesChangedCapture() {
        var torch = new Source(0, 2, 0, 128, 128, 128, 15, 0, true, Support.NONE, false, Spill.NONE);
        var original = floor(List.of(torch));
        var scene = scene(original);
        var retained = scene.snapshot();
        var coverage = solve(retained, SUN).dependencies().coverage();
        var shifted = new CoarseScene.Bounds(1, 0, 0, 10, 4, 1);
        var initial = new CoarseScene.Bounds(0, 0, 0, 10, 4, 1);

        scene.move(shifted, 0);
        scene.move(initial, 0);
        scene.set(0, 0, floor(List.of(torch)), retained);
        assertTrue(scene.takeRevocations().isEmpty());

        scene.move(shifted, 0);
        scene.move(initial, 0);
        scene.set(0, 0, floor(List.of()), retained);
        coverage.revoke(scene.takeRevocations());
        assertFalse(coverage.validAt(0, 0, 0));
        assertTrue(coverage.validAt(128, 0, 0));
        assertEquals(0, scene.publish().emission(0, 2, 0));
    }
    @Test void revokedPlaceholderRemainsKnownAcrossRecenterAndRecapture() {
        var scene = scene(floor(List.of()));
        // The reported predecessor disagrees with the captured voxel.
        scene.blockEdited(new BlockPos(2, 2, 2),
            new GiScene.Edit(WHITE, VoxelTransport.BLOCKER, false, false, null, null), 0);
        var revoked = scene.publish();
        assertTrue(scene.hasRevocations());
        assertEquals(2, revoked.knownSections());
        assertTrue(revoked.knownSection(0, 0, 0));
        assertEquals(VoxelTransport.UNKNOWN, revoked.cell(2, 2, 2));
        scene.move(new CoarseScene.Bounds(-1, 0, 0, 10, 4, 1), 0);
        assertEquals(2, scene.publish().knownSections());
        scene.set(1, 0, floor(List.of()));
        assertEquals(2, scene.publish().knownSections());
        assertTrue(scene.snapshot().knownSection(0, 0, 0));
    }

    @Test void traceRejectsBothRevokedEndpointsAndFreezesEachRecordedFrame(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var scene = scene(floor(List.of()));
        var capture = scene.snapshot();
        var field = solve(capture, SUN);
        var builder = new io.github.lkjsxc.sunsunlantern.core.CoarseAtlas.Builder(
            field.snapshot(), capture, field.faceCount());
        while (!builder.complete()) builder.advance(Long.MAX_VALUE);
        var path = directory.resolve("coarse.csv");
        String oldFile = System.getProperty("sunsunlantern.giCoarseTrace");
        String oldPoints = System.getProperty("sunsunlantern.giCoarsePoints");
        CoarseFrameTrace trace = null;
        try {
            System.setProperty("sunsunlantern.giCoarseTrace", path.toString());
            System.setProperty("sunsunlantern.giCoarsePoints", "0,0,0,1");
            trace = CoarseFrameTrace.open(); assertNotNull(trace);
            var endpoint = trace.endpoint(1, 1, 1, field.snapshot(), builder.result());
            var current = field.dependencies().coverage(); var previous = field.dependencies().coverage();
            trace.record(trace.begin(1, 0, 2, 0, Quality.FAST), capture, endpoint, endpoint, current, previous);
            current.revoke(io.github.lkjsxc.sunsunlantern.core.DirtyRegions.empty().block(0, 2, 0));
            previous.revoke(io.github.lkjsxc.sunsunlantern.core.DirtyRegions.empty().block(0, 2, 0));
            trace.record(trace.begin(2, 0, 2, 0, Quality.FAST), capture, endpoint, endpoint, current, previous);
            trace.close(); trace = null;
            var rows = java.nio.file.Files.readAllLines(path);
            var header = Arrays.asList(rows.getFirst().split(",", -1));
            var first = rows.get(1).split(",", -1); var second = rows.get(2).split(",", -1);
            assertEquals("SOLVED", first[header.indexOf("state")]);
            assertEquals("PENDING", second[header.indexOf("state")]);
            assertEquals("true", second[header.indexOf("known")]);
            assertEquals("", second[header.indexOf("display_incident_r")]);
            assertEquals("", second[header.indexOf("current_incident_r")]);
            assertEquals("", second[header.indexOf("previous_incident_r")]);
        } finally {
            if (trace != null) trace.close();
            if (oldFile == null) System.clearProperty("sunsunlantern.giCoarseTrace");
            else System.setProperty("sunsunlantern.giCoarseTrace", oldFile);
            if (oldPoints == null) System.clearProperty("sunsunlantern.giCoarsePoints");
            else System.setProperty("sunsunlantern.giCoarsePoints", oldPoints);
        }
    }

}
