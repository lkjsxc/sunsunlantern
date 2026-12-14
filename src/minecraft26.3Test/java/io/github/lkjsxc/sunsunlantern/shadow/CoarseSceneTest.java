package io.github.lkjsxc.sunsunlantern.shadow;

import static org.junit.jupiter.api.Assertions.*;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseTileDirectory;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Support;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.CoarseFieldBuffers;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.GiCelestialAdmission;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
        return scene;
    }
    private static CoarseField solve(CoarseScene.Snapshot capture, Sun sun) {
        var box = CoarseTiles.Box.receivers(capture);
        var prepared = capture.prepare(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ());
        var field = new CoarseField(prepared, prepared.bounds(), sun, Quality.FAST, capture.level());
        for (int n = 0; !field.complete(); n++) {
            assertTrue(n < 100_000); field.advance(1_000_000);
        }
        field.snapshot();
        return field;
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
        assertEquals(initial.receiverRegions(), supported.receiverRegions());
        assertEquals(1, supported.receiverRegions().size());
        assertEquals(1, supported.sectionWidth());
        assertEquals(VoxelTransport.AIR, supported.cell(20, 20, 1));
        assertEquals(.8, solve(supported, sun).incident(15, 0, 1, 1)[0], .001);

        var support = floor(List.of());
        support.data().cells()[272] = VoxelTransport.BLOCKER;
        scene.set(5, 0, support);
        var occluded = scene.publish();
        // Support is not a receiver, yet a tile whose rays read it must see it change.
        assertEquals(supported.receiverRegions(), occluded.receiverRegions());
        assertTrue(occluded.unchangedSince(supported, 0, 0, 0, 0, 2, 0));
        assertFalse(occluded.unchangedSince(supported, 1, 0, 0, 1, 0, 0));
        assertEquals(0, solve(occluded, sun).incident(15, 0, 1, 1)[0]);

        scene.set(4, 1, CoarseScene.airSection(1, new int[256]));
        assertFalse(scene.publish().unchangedSince(occluded, 0, 0, 0, 0, 2, 0));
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

        var job = new CoarseTiles.Job(key, plan, capture, 1);
        job.submit(Runnable::run, null, SUN, Quality.FAST, new CoarseFieldBuffers.Pool(0, 0));
        var first = job.result.join();
        assertFalse(first.relit());
        int near = first.atlas().slot(131, 0, 5, 1);
        assertTrue(near >= 0);
        var whole = solve(capture, SUN);
        assertEquals(whole.incident(131, 0, 5, 1)[0], first.atlas().component(near, 1, 0));
        // The collar is solved for its bounce and left to the tile that owns it.
        assertTrue(first.field().faceCount() > first.atlas().faces());
        // The field comes back parked: the light is in the table, the links wait for the next Sun.
        assertThrows(IllegalStateException.class, () -> first.field().incident(120, 0, 5, 1));
        assertTrue(first.atlas().slot(120, 0, 5, 1) < 0);
        assertTrue(first.atlas().slot(3, 0, 5, 1) < 0);
        assertEquals(256, first.atlas().faces());

        var tile = new CoarseTiles.Tile(key);
        assertEquals(CoarseTiles.Need.FRESH, tile.need(plan, capture, 1));
        tile.solved = plan; tile.generation = 1;
        tile.scene = capture.witness(plan.sun().minX(), plan.sun().minZ(), plan.sun().maxX(), plan.sun().maxZ());
        tile.field = first.field();
        assertEquals(CoarseTiles.Need.NONE, tile.need(plan, capture, 1));
        // An unchanged neighbourhood keeps its ray links for the next Sun.
        assertEquals(CoarseTiles.Need.RELIGHT, tile.need(plan, capture, 2));
        // Without them the next Sun costs a whole solve, which is not a solve for changed blocks.
        tile.field = null;
        assertEquals(CoarseTiles.Need.LOST, tile.need(plan, capture, 2));
        tile.field = first.field();
        var dim = new Sun(0, 1, 0, 0.5f, 1, 1, 1, 0, 0, 0, 0);
        var next = new CoarseTiles.Job(key, plan, capture, 2);
        next.submit(Runnable::run, first.field(), dim, Quality.FAST, new CoarseFieldBuffers.Pool(0, 0));
        var second = next.result.join();
        assertTrue(second.relit());
        // Half the Sun halves the face's light; what the beam gives it for a Sun of strength one stays.
        int relit = second.atlas().slot(131, 0, 5, 1);
        assertEquals(0.5, second.atlas().component(relit, 0, 0), 0.001);
        assertEquals(first.atlas().component(near, 1, 0), second.atlas().component(relit, 1, 0), 0.001);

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

        // A shown tile away from the camera waits until those blocks have been still for five seconds:
        // counted from the first look, and again from each look that finds them changed.
        long s = 1_000_000_000L;
        var waiting = new CoarseTiles.Tile(key);
        assertFalse(waiting.still(plan, scene.publish(), 0));
        assertFalse(waiting.still(plan, scene.publish(), 4 * s));
        scene.set(5, 2, floor(List.of()));
        assertFalse(waiting.still(plan, scene.publish(), 5 * s));
        // A section its rays cannot read does not hold it up.
        scene.set(0, 2, floor(List.of()));
        assertFalse(waiting.still(plan, scene.publish(), 9 * s));
        assertTrue(waiting.still(plan, scene.publish(), 10 * s));
        // Blocks that never come to rest hold it for twenty seconds and no longer.
        var flowing = new CoarseTiles.Tile(key);
        assertFalse(flowing.still(plan, scene.publish(), 0));
        scene.set(6, 2, floor(List.of()));
        assertFalse(flowing.still(plan, scene.publish(), 19 * s));
        scene.set(7, 2, floor(List.of()));
        assertTrue(flowing.still(plan, scene.publish(), 20 * s));

        // A domain that moved away keeps what was solved; one that grew over the tile does not.
        var wider = CoarseTiles.Plan.of(key, new CoarseTiles.Box(0, 0, 0, 11, 3, 0));
        assertEquals(CoarseTiles.Need.FRESH, tile.need(wider, capture, 1));
        tile.solved = wider;
        assertEquals(CoarseTiles.Need.NONE, tile.need(plan, capture, 1));
    }

    @Test void aTileNeitherTheBeamNorTheSkyReachesIsMadeAtLowerDetailAwayFromTheCamera() {
        var scene = scene(floor(List.of()));
        scene.set(8, 0, floor(List.of(new Source(132, 2, 8, 128, 90, 128, 14, 0, true, Support.DOWN, false, Spill.POINT))));
        var capture = scene.publish();
        var key = new CoarseTiles.Key(2, 0, 0);
        var plan = CoarseTiles.Plan.of(key, CoarseTiles.Box.receivers(capture));
        var night = new Sun(0, 1, 0, 0);

        // Around the camera: block detail, and the lower detail beside it for when the camera has left.
        var near = new CoarseTiles.Job(key, plan, capture, 1);
        near.coarse = 1;
        near.submit(Runnable::run, null, night, Quality.FAST, new CoarseFieldBuffers.Pool(0, 0));
        var both = near.result.join();
        assertEquals(256, both.atlas().faces());
        assertEquals(0, both.celestialPeak());
        assertTrue(both.coarse().grouped());
        assertEquals(64, both.coarse().faces());
        // Every face is found in its cube of two blocks, with the mean of the cube's four faces.
        float most = 0;
        for (int x = 128; x < 144; x += 2) for (int z = 0; z < 16; z += 2) {
            float mean = 0;
            for (int i = 0; i < 4; i++)
                mean += both.atlas().component(both.atlas().slot(x + (i & 1), 0, z + (i >> 1), 1), 3, 0) / 4;
            int cube = both.coarse().slot(x >> 1, 0, z >> 1, 1, true);
            assertTrue(cube >= 0);
            assertEquals(mean, both.coarse().component(cube, 3, 0), 1e-3f * Math.max(mean, 1e-3f));
            most = Math.max(most, mean);
        }
        assertTrue(most > 0, "the lamp lights the floor");

        // Away from the camera only the lower detail is made.
        var far = new CoarseTiles.Job(key, plan, capture, 1);
        far.coarse = 1; far.far = true;
        far.submit(Runnable::run, null, night, Quality.FAST, new CoarseFieldBuffers.Pool(0, 0));
        var lower = far.result.join();
        assertNull(lower.atlas());
        assertEquals(64, lower.coarse().faces());
        assertEquals(0, lower.celestialPeak());

        // A tile under the sky keeps block detail at every distance.
        var open = new CoarseTiles.Job(key, plan, capture, 1);
        open.coarse = 1; open.far = true;
        open.submit(Runnable::run, null, SUN, Quality.FAST, new CoarseFieldBuffers.Pool(0, 0));
        var lit = open.result.join();
        assertNull(lit.coarse());
        assertEquals(256, lit.atlas().faces());
        assertTrue(lit.celestialPeak() > 0.5f);
    }

    @Test void onlySectionsWhollyUnderTheGroundDoNotSeeTheSky() {
        var scene = new CoarseScene();
        scene.move(new CoarseScene.Bounds(0, 0, 0, 2, 4, 1), 0);
        int[] cells = new int[4096], under = new int[256], notched = new int[256];
        Arrays.fill(cells, WHITE); Arrays.fill(under, 40); Arrays.fill(notched, 40);
        notched[7] = 30;
        for (int y = 0; y < 2; y++) {
            scene.set(0, y, new CoarseScene.Image(new ShadowVolume.TransportSection(cells, under, List.of()), true));
            scene.set(1, y, new CoarseScene.Image(new ShadowVolume.TransportSection(cells, notched, List.of()), true));
        }
        scene.publish();
        var capture = scene.snapshot();
        // The ground is at 40 over the first column: its sections up to height 31 lie under it, the next does not.
        assertFalse(capture.seesSky(0, 0, 0, 0, 0));
        assertFalse(capture.seesSky(0, 0, 0, 0, 1));
        // One block of the second column's ground is at 30.
        assertFalse(capture.seesSky(1, 0, 1, 0, 0));
        assertTrue(capture.seesSky(0, 0, 1, 0, 1));
        // A section that is not read may see it.
        assertTrue(capture.seesSky(0, 0, 0, 0, 2));
    }

    @Test void canceledTileJobCannotSupplyAnAtlas() {
        var scene = scene(floor(List.of()));
        var capture = scene.snapshot();
        var key = new CoarseTiles.Key(0, 0, 0);
        var queue = new ArrayDeque<Runnable>();
        var job = new CoarseTiles.Job(key, CoarseTiles.Plan.of(key, CoarseTiles.Box.receivers(capture)), capture, 1);
        job.submit(queue::add, null, SUN, Quality.FAST, new CoarseFieldBuffers.Pool(0, 0));
        job.result.cancel(false);
        queue.remove().run();
        assertTrue(job.result.isCancelled());
    }

    private static CoarseScene openScene(int support) {
        var scene = new CoarseScene();
        scene.move(new CoarseScene.Bounds(-11, 0, -11, 23, 2, 23, support), 0);
        var air = CoarseScene.airSection(1, new int[256]);
        for (int i = 0; i < 23 * 23; i++) {
            scene.set(i, 0, air);
            scene.set(i, 1, air);
        }
        return scene;
    }

    @Test void aClippedTileNeedsRepairWhenItsRaySupportBecomesReceiverTerrain() {
        var scene = openScene(1);
        var initial = scene.publish();
        var key = new CoarseTiles.Key(2, 0, 0);
        var plan = CoarseTiles.Plan.of(key, CoarseTiles.Box.receivers(initial));
        var missing = new CoarseTiles.Missing(plan, initial);
        assertEquals(8, missing.clipped);
        assertEquals(0, missing.absent);
        assertFalse(missing.provisional(plan, initial));
        // x=11 was already captured, but the old table stopped at x=10.
        scene.move(new CoarseScene.Bounds(-10, 0, -11, 23, 2, 23, 1), 0);
        var moved = scene.publish();
        var wider = CoarseTiles.Plan.of(key, CoarseTiles.Box.receivers(moved));
        assertTrue(missing.ready(wider, moved));
        assertFalse(new CoarseTiles.Missing(wider, moved).provisional(wider, moved));
    }

    @Test void aShownPartialTileTakesOneFreshFirstPassWhenItsLastClientColumnArrives() {
        var scene = openScene(0);
        int firstColumn = 19 + 11 * 23, absent = firstColumn + 23, archived = absent + 1;
        scene.set(firstColumn, 0, floor(List.of()));
        scene.set(absent, 0, null);
        var other = floor(List.of());
        scene.set(archived, 0, new CoarseScene.Image(other.data(), true, true));
        scene.set(firstColumn + 3, 0, null); // Outside the client disc, even when all requested chunks arrive.
        var partial = scene.publish();
        var key = new CoarseTiles.Key(2, 0, 0);
        var plan = CoarseTiles.Plan.of(key, CoarseTiles.Box.receivers(partial));
        var target = new GiCelestialAdmission.Source(1, SUN);
        var tile = new CoarseTiles.Tile(key);
        var first = new CoarseTiles(0, new CoarseTiles.Store(), 2);
        assertEquals(CoarseTiles.Step.STARTED, first.consider(tile, plan, scene, partial, target, 0, true, Quality.FAST));
        var initial = first.runningFor(key);
        var before = initial.result.join();
        first.settle(tile, initial, before);
        tile.row = 42; // Stand in for the uploaded table without a graphics device.
        assertEquals(2, tile.missing.absent);
        assertEquals(1, tile.missing.archived);
        assertEquals(0, tile.missing.clipped);
        assertTrue(tile.displayed.provisional(plan, partial));

        // An unrelated edit and the first arrival each leave a hole. Neither may use the first pass.
        var next = new CoarseTiles(0, new CoarseTiles.Store(), 2);
        scene.set(firstColumn + 1, 0, floor(List.of()));
        assertEquals(CoarseTiles.Step.SHOWN, next.consider(tile, plan, scene, scene.publish(), target, 1, true, Quality.FAST));
        scene.set(absent, 0, floor(List.of()));
        assertEquals(CoarseTiles.Step.SHOWN, next.consider(tile, plan, scene, scene.publish(), target, 2, true, Quality.FAST));
        assertEquals(0, next.started());

        // Even an archive image replaced by identical client geometry completes the capture.
        scene.set(archived, 0, other);
        var complete = scene.publish();
        assertEquals(CoarseTiles.Step.STARTED, next.consider(tile, plan, scene, complete, target, 3, true, Quality.FAST));
        var repair = next.runningFor(key);
        assertFalse(repair.again);
        assertEquals(42, tile.row);
        assertTrue(tile.displayed.provisional(plan, complete));
        assertEquals(CoarseTiles.Step.CHECKED, next.consider(tile, plan, scene, complete, target, 4, true, Quality.FAST));
        var after = repair.result.join();
        assertFalse(after.relit());
        assertTrue(after.field().faceCount() > before.field().faceCount());
        next.settle(tile, repair, after);
        assertEquals(1, next.started());
        assertFalse(tile.displayed.provisional(plan, complete));
        assertEquals(0, tile.missing.absent);
        assertEquals(0, tile.missing.archived);

        var settled = new CoarseTiles(0, new CoarseTiles.Store(), 2);
        assertEquals(CoarseTiles.Step.SETTLED, settled.consider(tile, plan, scene, complete, target, 5, true, Quality.FAST));
        assertEquals(CoarseTiles.Step.CHECKED, settled.consider(tile, plan, scene, complete, target, 6, false, Quality.FAST));
        tile.checked = false;
        scene.set(firstColumn + 1, 0, CoarseScene.airSection(1, new int[256]));
        assertEquals(CoarseTiles.Step.STIRRING, settled.consider(tile, plan, scene, scene.publish(), target, 7, false, Quality.FAST));
        assertEquals(0, settled.started());
    }

    private static CoarseTiles.Store testStore() {
        return new CoarseTiles.Store(new CoarseTileDirectory(1024)) {
            @Override CommandEncoder encoder() { return null; }
            @Override void writeKeys(CommandEncoder encoder, ByteBuffer staging, int row, int count) {}
            @Override void writeLight(CommandEncoder encoder, ByteBuffer staging, int row, int count) {}
        };
    }

    @ParameterizedTest(name = "neighbour has receivers = {0}")
    @ValueSource(booleans = {true, false})
    void repeatedEditsLeaveATurnForOneNearbyFirstTable(boolean neighbour) {
        var scene = scene(floor(List.of()));
        if (neighbour) scene.set(4, 0, floor(List.of()));
        var edited = new CoarseTiles.Key(0, 0, 0);
        var next = new CoarseTiles.Key(1, 0, 0);
        var target = new GiCelestialAdmission.Source(1, SUN);
        var tasks = new ArrayDeque<Runnable>();
        var tiles = new CoarseTiles(0, testStore(), 1, tasks::add);
        var staging = ByteBuffer.allocate(CoarseTiles.UPLOAD_ROWS * CoarseAtlas.ROW_BYTES);
        class Frames {
            int tick;
            void draw() {
                assertTrue(tiles.update(scene, scene.publish(), new Vec3(1, 1, 1), target, target,
                    generation -> null, tick * .05, Quality.FAST, staging, ++tick * 50_000_000L));
            }
            void edit(int x) {
                scene.blockEdited(new BlockPos(x, 2, 2), new GiScene.Edit(VoxelTransport.AIR, WHITE,
                    false, false, null, null), 0);
                draw();
            }
        }
        var frames = new Frames();
        frames.edit(1);
        var first = tiles.runningFor(edited);
        assertTrue(first.edit);
        frames.edit(2);
        assertSame(first, tiles.runningFor(edited));
        tasks.remove().run();
        frames.draw();
        assertTrue(first.tile.row >= 0);
        if (neighbour) {
            var adjacent = tiles.runningFor(next);
            assertNotNull(adjacent);
            assertFalse(adjacent.edit);
            frames.edit(3);
            assertSame(adjacent, tiles.runningFor(next));
            tasks.remove().run();
            frames.draw();
            assertTrue(adjacent.tile.row >= 0);
        }
        // The farther tile at section eight never gets ahead of the pending edit.
        var repeat = tiles.runningFor(edited);
        assertNotNull(repeat);
        assertTrue(repeat.edit);
        assertSame(scene.snapshot(), repeat.scene);
        assertEquals(WHITE, repeat.scene.cell(neighbour ? 3 : 2, 2, 2));
        assertEquals(neighbour ? 3 : 2, tiles.started());
    }

    @ParameterizedTest(name = "return while original solve pending = {0}")
    @ValueSource(booleans = {true, false})
    void clientDiscReentryRefreshesAnIdenticalHandoffOnce(boolean pending) {
        var scene = new CoarseScene();
        // RD10 with eight archive columns. Both camera sections are in tile zero and share the same
        // aligned receivers, but only the view from section one includes column (11, 0).
        var inside = new CoarseScene.Bounds(-18, 0, -19, 39, 2, 39, 0, 8);
        var outside = new CoarseScene.Bounds(-19, 0, -19, 39, 2, 39, 0, 8);
        scene.move(inside, 0);
        var air = CoarseScene.airSection(1, new int[256]);
        for (int i = 0; i < 39 * 39; i++) {
            scene.set(i, 0, air);
            scene.set(i, 1, air);
        }
        var floor = floor(List.of());
        scene.set(11 - inside.x() - inside.z() * inside.width(), 0, new CoarseScene.Image(floor.data(), true, true));
        var initial = scene.publish();
        var receivers = CoarseTiles.Box.receivers(initial);
        assertTrue(initial.expectsClient(11, 0));
        var key = new CoarseTiles.Key(2, 0, 0);
        var target = new GiCelestialAdmission.Source(1, SUN);
        // Keep the real directory, worker code and update order. Only defer the executor and omit GPU writes.
        var tasks = new ArrayDeque<Runnable>();
        var tiles = new CoarseTiles(0, testStore(), 2, tasks::add);
        var staging = ByteBuffer.allocate(CoarseTiles.UPLOAD_ROWS * CoarseAtlas.ROW_BYTES);
        class Frames {
            int tick;
            void draw(int cameraX) {
                var capture = scene.publish();
                assertEquals(receivers, CoarseTiles.Box.receivers(capture));
                assertTrue(tiles.update(scene, capture, new Vec3(cameraX * 16, 1, 0), target, target,
                    generation -> null, tick * .05, Quality.FAST, staging, ++tick * 50_000_000L));
            }
            // The timed walk visits at least one key per frame. Allow a full lap even on a slow host.
            void lap(int cameraX) {
                int count = CoarseTiles.order(receivers, cameraX, 0, 0).size();
                for (int i = 0; i <= count; i++) draw(cameraX);
            }
        }
        var frames = new Frames();
        frames.lap(1);
        var first = tiles.runningFor(key);
        assertNotNull(first);
        assertEquals(1, first.missing.absent);
        assertEquals(1, first.missing.archived);
        var tile = first.tile;

        scene.move(outside, 0);
        frames.draw(0);
        assertFalse(scene.snapshot().expectsClient(11, 0));
        scene.set(11 - outside.x() - outside.z() * outside.width(), 0, floor);
        frames.draw(0);
        assertFalse(first.missing.provisional(first.plan, scene.snapshot()));
        assertSame(first, tiles.runningFor(key));
        if (!pending) {
            tasks.remove().run();
            frames.lap(0);
            assertSame(first.missing, tile.displayed);
            assertTrue(tile.row >= 0 && tile.checked);
            assertEquals(target.generation(), tile.checkedGeneration);
            assertEquals(1, tiles.started());
        }

        scene.move(inside, 0);
        var returned = scene.publish();
        assertTrue(first.missing.ready(first.plan, returned));
        frames.draw(1);
        if (pending) {
            assertSame(first, tiles.runningFor(key));
            tasks.remove().run();
        }
        frames.lap(1);
        var repair = tiles.runningFor(key);
        assertNotNull(repair, "the same Sun needs a repair on re-entry");
        assertEquals(target.generation(), repair.generation);
        assertFalse(repair.again);
        assertSame(first.missing, tile.displayed);
        assertTrue(tile.displayed.provisional(first.plan, returned));
        int prior = tile.row;
        assertTrue(prior >= 0);
        tasks.remove().run();
        assertFalse(repair.result.join().relit());
        frames.lap(1);
        assertSame(repair.missing, tile.displayed);
        assertFalse(tile.displayed.provisional(first.plan, returned));
        assertNotEquals(prior, tile.row);
        assertTrue(tile.checked);
        for (int i = 0; i < 8; i++) frames.draw(1);
        assertEquals(2, tiles.started());
        assertEquals(0, tiles.running());
        assertTrue(tasks.isEmpty());
    }

    @Test void unchangedUnloadReloadKeepsSnapshotAndSectionIdentity() {
        var original = floor(List.of());
        var scene = scene(original);
        var before = scene.snapshot();

        scene.chunkChanged(null, 0, 0, true);
        assertSame(before, scene.publish());
        scene.chunkChanged(null, 0, 0, false);
        // A new chunk allocation supplies equal immutable contents.
        scene.set(0, 0, new CoarseScene.Image(new ShadowVolume.TransportSection(
            original.data().cells().clone(), original.data().tops().clone(), List.of()), true));
        assertSame(before, scene.publish());
        assertEquals(WHITE, before.cell(0, 0, 0));

        // A later capture elsewhere leaves the reloaded section the one tiles solved from.
        scene.set(1, 0, floor(List.of()));
        var after = scene.publish();
        assertNotSame(before, after);
        assertTrue(after.unchangedSince(before, 0, 0, 0, 0, 3, 0));
        assertFalse(after.unchangedSince(before, 0, 0, 0, 1, 3, 0));
    }

    static final class LevelArchive implements TerrainProvider, TerrainProvider.Level {
        final ArrayDeque<Chunk> ready = new ArrayDeque<>();
        int nearest = 128, reach = 128;
        @Override public boolean enabled() { return true; }
        @Override public Blocks blocks() { return null; }
        @Override public Level cells(int level) { return this; }
        @Override public Heights heights(ClientLevel client) { return null; }
        @Override public int reach() { return reach; }
        @Override public int nearest() { return nearest; }
        @Override public void request(ClientLevel client, CoarseScene.Bounds bounds) {}
        @Override public void clear() { ready.clear(); }
        @Override public Chunk poll() { return ready.poll(); }

        void floor(int x, int z) {
            ready.add(new Chunk(1, x, z, 0, 1, 0, List.of(CoarseSceneTest.floor(List.of()))));
        }
        void acknowledge(CoarseScene level) {
            var b = level.snapshot().captureBounds();
            for (int z = b.z(); z < b.z() + b.depth(); z++)
                for (int x = b.x(); x < b.x() + b.width(); x++)
                    ready.add(new Chunk(1, x, z, 0, 0, 0, List.of()));
            level.drain(Long.MAX_VALUE);
        }
    }

    @Test void levelPublishesAncestorsFromItsOwnArchiveInsideTheBlockDetailHole() {
        var blocks = new CoarseScene();
        blocks.move(new CoarseScene.Bounds(0, 0, 0, 8, 2, 8), 0);
        var inner = blocks.publish();
        var archive = new LevelArchive();
        var level = new CoarseScene(1, archive);
        var pending = level.updateLevel(null, new BlockPos(64, 1, 64), inner);
        assertEquals(new CoarseScene.Hole(0, 0, 3, 3), pending.hole());
        assertEquals(4, level.ancestorSpan());
        assertFalse(level.capturedAround(0, 0, 0, 3, 0, 3));
        assertEquals(VoxelTransport.UNKNOWN, pending.cell(16, 0, 16));
        archive.floor(1, 1);
        archive.floor(4, 1);
        archive.acknowledge(level);
        var loaded = level.publish(inner);
        assertEquals(pending.hole(), loaded.hole());
        assertTrue(level.capturedAround(0, 0, 0, 3, 0, 3));
        assertTrue(loaded.hasReceivers(0, 0, 0, 3, 0, 3));
        assertEquals(WHITE, loaded.cell(16, 0, 16));
        assertEquals(VoxelTransport.UNKNOWN, loaded.cell(0, 0, 0));
        assertEquals(VoxelTransport.UNKNOWN, pending.cell(16, 0, 16));
        var ancestor = new CoarseField.Bounds(16, 0, 16, 16, 16, 16);
        assertEquals(List.of(ancestor, new CoarseField.Bounds(64, 0, 16, 16, 16, 16)), loaded.receiverRegions());
        assertEquals(List.of(ancestor), loaded.prepare(0, 0, 0, 3, 0, 3).receiverRegions());
        assertEquals(0, inner.receiverSections());
        level.clear();
        assertEquals(0, level.ancestorSpan());
    }

    @Test void aLevelTileNearEnoughToBeMergedKeepsItsReceivers() {
        // Distant Horizons at MEDIUM merges a 128-block section whose centre is 384 blocks away, so its
        // cells can begin 207 blocks from the camera along x or z, inside the block-detail tiles' reach.
        int[] inner = {-44, -12, 88, 88}; // block-detail receivers: sections -44..43 by -12..75
        var hole = CoarseScene.levelHole(1, -320, 389, 207, inner);
        // Only whole 128-block tiles within 207 blocks of the camera are ancestors.
        assertEquals(new CoarseScene.Hole(-16, 8, -5, 15), hole);
        assertFalse(hole.contains(0, 13)); // the tile at x 0..127, 320 blocks away
        // With no merged cells nearer than the capture's edge, every covered tile is an ancestor.
        assertEquals(new CoarseScene.Hole(-20, -4, 19, 35), CoarseScene.levelHole(1, -320, 389, 4096, inner));
        assertNull(CoarseScene.levelHole(1, -320, 389, 207, null));
    }

    /** Two-block cells: a floor and a wall across it at x 5, with one light. */
    private static CoarseField mergedWall(Source light) {
        int[] cells = new int[4096], tops = new int[256];
        Arrays.fill(cells, 0, 256, WHITE);
        for (int y = 1; y < 8; y++) for (int z = 0; z < 16; z++) cells[5 + 16 * (z + 16 * y)] = WHITE;
        Arrays.fill(tops, 15);
        var scene = new CoarseScene(1);
        scene.move(new CoarseScene.Bounds(0, 0, 0, 1, 1, 1), 0);
        scene.set(0, 0, new CoarseScene.Image(new ShadowVolume.TransportSection(cells, tops, List.of(light)), true));
        return solve(scene.publish(), new Sun(0, 1, 0, 0));
    }

    @Test void aTorchInAMergedWallCellShinesOnItsOwnSideOfTheWall() {
        // The torch's block is the western half of the wall's cell: the wall block is the eastern half.
        var west = mergedWall(new Source(5, 2, 8, 64, 90, 128, 14, 0, true, Support.EAST, false, Spill.POINT));
        assertTrue(west.incident(3, 0, 8, 1)[0] > 0);
        assertEquals(0, west.incident(7, 0, 8, 1)[0]);
        var east = mergedWall(new Source(5, 2, 8, 192, 90, 128, 14, 0, true, Support.WEST, false, Spill.POINT));
        assertEquals(0, east.incident(3, 0, 8, 1)[0]);
        assertTrue(east.incident(7, 0, 8, 1)[0] > 0);
        // A torch in an open cell shines from where it stands, and no wall cell glows for it.
        var open = mergedWall(new Source(2, 2, 8, 64, 90, 128, 14, 0, true, Support.DOWN, false, Spill.POINT));
        assertTrue(open.incident(3, 0, 8, 1)[0] > 0);
        assertEquals(0, open.incident(7, 0, 8, 1)[0]);
        // Six blocks from the torch along the floor the light arrives; fourteen blocks away it has ended.
        assertTrue(open.incident(5, 0, 8, 1)[0] == 0 && open.incident(4, 0, 8, 1)[0] > 0);
        assertEquals(0, open.incident(2, 0, 15, 1)[0]);
    }

    /** A lava pool sunk in the floor at x 4..5, z 8, and a wall at x 9 facing it, at night. */
    private static CoarseField lavaPool(boolean surface) {
        int[] cells = new int[4096], tops = new int[256];
        Arrays.fill(cells, 0, 256, WHITE);
        for (int y = 1; y < 4; y++) for (int z = 0; z < 16; z++) cells[9 + 16 * (z + 16 * y)] = WHITE;
        var lights = new java.util.ArrayList<Source>();
        for (int x = 4; x <= 5; x++) {
            cells[x + 16 * 8] = VoxelTransport.BLOCKER;
            lights.add(new Source(x, 0, 8, 128, 128, 128, 15, 5, false, Support.NONE, surface, Spill.NONE));
        }
        var scene = new CoarseScene();
        scene.move(new CoarseScene.Bounds(0, 0, 0, 1, 1, 1), 0);
        scene.set(0, 0, new CoarseScene.Image(new ShadowVolume.TransportSection(cells, tops, List.copyOf(lights)), true));
        return solve(scene.publish(), new Sun(0, 1, 0, 0));
    }

    @Test void lavaLightsTheRoomFromItsSurface() {
        // The fluid's cell stops rays, so a light at its centre lights nothing: lava shines from its open top.
        assertEquals(0, lavaPool(false).incident(9, 1, 8, 4)[0]);
        var lit = lavaPool(true);
        float[] wall = lit.incident(9, 1, 8, 4);
        assertTrue(wall[0] > 0 && wall[0] > 2 * wall[1], "warm light on the wall facing the pool");
        assertTrue(lit.incident(6, 0, 8, 1)[0] > 0, "the floor beside the pool");
    }

    @Test void aRingAtLeastATileWideEndsOnWholeTiles() {
        var wide = new CoarseScene.Bounds(-17, -4, 3, 35, 24, 35, 0, 11);
        assertEquals(-16, wide.receiverX());
        assertEquals(4, wide.receiverZ());
        assertEquals(32, wide.receiverWidth());
        assertEquals(32, wide.receiverDepth());
        assertTrue(wide.receiverColumn(-16, 4));
        assertFalse(wide.receiverColumn(-17, 4));
        assertFalse(wide.receiverColumn(16, 4));
        var window = new TerrainProvider.Window(wide);
        assertTrue(window.coversColumn(15, 35));
        assertFalse(window.coversColumn(16, 35));
        // Inside the resident square too: the server sends a circle of chunks, so a corner such as (-6, 26) beside
        // the camera's chunk (0, 20) never comes, and only this read can give its faces tile light.
        assertTrue(window.coversColumn(0, 20));
        assertTrue(window.coversColumn(-6, 26));

        // The same domain a chunk on: the tiles' box has not moved.
        var next = new CoarseScene.Bounds(-16, -4, 3, 35, 24, 35, 0, 11);
        assertEquals(-16, next.receiverX());
        assertEquals(32, next.receiverWidth());

        var narrow = new CoarseScene.Bounds(-17, -4, 3, 35, 24, 35, 0, 1);
        assertEquals(-17, narrow.receiverX());
        assertEquals(35, narrow.receiverWidth());

        // Wherever the camera stands in its chunk and tile, receivers lie at least reach() blocks to either side.
        for (int chunk = -17; chunk < -13; chunk++) for (int margin : new int[] {1, 11}) {
            var box = new CoarseScene.Bounds(chunk, -4, 3, 35, 24, 35, margin == 1 ? 2 : 0, margin);
            int low = (chunk + 17 << 4) - (box.receiverX() << 4);
            int high = (box.receiverX() + box.receiverWidth() << 4) - (chunk + 18 << 4);
            assertTrue(Math.min(low, high) >= box.reach(), chunk + " " + margin);
            assertEquals(margin == 1 ? 240 : 224, box.reach());
        }
    }

    @Test void movingArchiveWindowDropsItsSectionsWithoutChangingWhatWasSolved() {
        var archived = new CoarseScene.Image(floor(List.of()).data(), true, true);
        var scene = scene(archived);
        var before = scene.snapshot();
        // The camera came closer and the columns are now the client's: they keep what was read until captured.
        scene.discardArchivedOutside(new TerrainProvider.Window(new CoarseScene.Bounds(-5, 0, -5, 20, 4, 11, 0, 1)));
        assertSame(before, scene.publish());
        // A ring one column wide that no longer holds column 0.
        scene.discardArchivedOutside(new TerrainProvider.Window(new CoarseScene.Bounds(1, 0, 0, 10, 4, 1, 0, 1)));
        var away = scene.publish();
        assertEquals(VoxelTransport.UNKNOWN, away.cell(0, 0, 0));
        assertEquals(WHITE, away.cell(128, 0, 0));
        assertEquals(1, away.receiverSections());
        assertTrue(away.unchangedSince(before, 0, 0, 0, 9, 3, 0));

        scene.set(0, 0, archived);
        var returned = scene.publish();
        assertEquals(2, returned.receiverSections());
        assertTrue(returned.unchangedSince(before, 0, 0, 0, 9, 3, 0));
        scene.discardArchivedOutside(null);
        assertEquals(VoxelTransport.UNKNOWN, scene.publish().cell(0, 0, 0));
    }

    @Test void residentHeightBelowArchivedSectionKeepsItsIdentity() {
        var original = floor(List.of());
        original.data().cells()[0] = VoxelTransport.AIR;
        original.data().tops()[0] = Integer.MIN_VALUE;
        var archived = new CoarseScene.Image(original.data(), true, true);
        var residentTops = original.data().tops().clone();
        residentTops[0] = -17;
        var resident = new CoarseScene.Image(
            new ShadowVolume.TransportSection(original.data().cells(), residentTops, List.of()), true);

        var scene = scene(archived);
        var before = scene.snapshot();
        scene.set(0, 0, resident);
        var replaced = scene.publish();
        assertTrue(replaced.unchangedSince(before, 0, 0, 0, 9, 3, 0));
        assertTrue(replaced.openSky(0, 0, 0));

        var changedTops = residentTops.clone();
        changedTops[0] = 0;
        var changed = new CoarseScene.Image(
            new ShadowVolume.TransportSection(original.data().cells(), changedTops, List.of()), true);
        scene.set(0, 0, changed);
        var after = scene.publish();
        assertFalse(after.unchangedSince(replaced, 0, 0, 0, 0, 3, 0));
        assertTrue(after.unchangedSince(replaced, 8, 0, 0, 9, 3, 0));
        assertFalse(after.openSky(0, 0, 0));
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

    private static CoarseScene.Image packedFloor() {
        var raw = floor(List.of()).data();
        raw.cells()[5 + 16 * (7 + 16 * 3)] = VoxelTransport.BLOCKER;
        return new CoarseScene.Image(ShadowVolume.TransportSection.pack(raw.cells(), raw.tops(), raw.sources()), true);
    }

    @Test void aPackedSectionHoldsTheSameCellsInAQuarterOfTheMemory() {
        int[] cells = new int[4096], tops = new int[256];
        for (int i = 0; i < 4096; i++) cells[i] = i % 7 == 0 ? WHITE : i % 11 == 0 ? VoxelTransport.BLOCKER : VoxelTransport.AIR;
        var raw = new ShadowVolume.TransportSection(cells, tops, List.of());
        var packed = ShadowVolume.TransportSection.pack(cells, tops, List.of());
        assertTrue(packed.packed());
        assertNull(packed.cells());
        assertEquals(3, packed.palette().length);
        for (int i = 0; i < 4096; i++) assertEquals(cells[i], packed.cell(i));
        assertArrayEquals(cells, packed.unpacked());
        assertTrue(packed.sameCells(raw) && raw.sameCells(packed));
        assertFalse(packed.sharesCells(raw));
        assertTrue(packed.anyCell(CoarseScene::receiver));
        // The same cells read again keep the section the scene already holds, packed or not.
        assertSame(packed, raw.reuseGeometry(packed));
        assertSame(raw, ShadowVolume.TransportSection.pack(cells.clone(), tops.clone(), List.of()).reuseGeometry(raw));

        // One cell changed: arrays of its own, a material it holds found again and a new one added.
        var known = packed.withCell(1, WHITE, tops, List.of());
        assertEquals(WHITE, known.cell(1));
        assertEquals(VoxelTransport.AIR, packed.cell(1));
        assertEquals(3, known.palette().length);
        assertFalse(known.sameCells(packed));
        int red = VoxelTransport.DIFFUSE | 0xd02020;
        var added = packed.withCell(1, red, tops, List.of());
        assertEquals(red, added.cell(1));
        assertEquals(4, added.palette().length);
        assertEquals(3, packed.palette().length);
        for (int i = 2; i < 4096; i++) assertEquals(cells[i], added.cell(i));

        // The fewest bits a cell that count the materials: three take two bits, a fourth still does, a fifth four.
        assertEquals(1024, packed.index().length);
        assertEquals(1024, added.index().length);
        var fifth = added.withCell(2, VoxelTransport.DIFFUSE | 0x20d020, tops, List.of());
        assertEquals(2048, fifth.index().length);
        assertEquals(red, fifth.cell(1));
        for (int i = 3; i < 4096; i++) assertEquals(cells[i], fifth.cell(i));
        for (int materials : new int[] {1, 2, 3, 4, 5, 16, 17, 255, 256}) {
            int[] some = new int[4096];
            for (int i = 0; i < 4096; i++) some[i] = VoxelTransport.DIFFUSE | (i * 31 + i / 16) % materials;
            var section = ShadowVolume.TransportSection.pack(some, tops, List.of());
            assertEquals(materials <= 2 ? 512 : materials <= 4 ? 1024 : materials <= 16 ? 2048 : 4096, section.index().length);
            for (int i = 0; i < 4096; i++) assertEquals(some[i], section.cell(i));
            assertArrayEquals(some, section.unpacked());
        }

        // More than 256 materials stay as they are; a packed section that meets its 257th is unpacked.
        int[] many = new int[4096];
        for (int i = 0; i < 4096; i++) many[i] = VoxelTransport.DIFFUSE | (i % 257);
        assertFalse(ShadowVolume.TransportSection.pack(many, tops, List.of()).packed());
        for (int i = 0; i < 4096; i++) many[i] = VoxelTransport.DIFFUSE | (i % 256);
        var full = ShadowVolume.TransportSection.pack(many, tops, List.of());
        assertTrue(full.packed());
        var over = full.withCell(9, red, tops, List.of());
        assertFalse(over.packed());
        assertEquals(red, over.cells()[9]);
        assertEquals(many[10], over.cells()[10]);
    }

    @Test void aPackedSectionSolvesAndIsEditedAsAnUnpackedOne() {
        var plain = floor(List.of());
        plain.data().cells()[5 + 16 * (7 + 16 * 3)] = VoxelTransport.BLOCKER;
        var raw = scene(plain);
        var packed = scene(packedFloor());
        var expected = solve(raw.snapshot(), SUN);
        var actual = solve(packed.snapshot(), SUN);
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++)
            assertArrayEquals(expected.incident(x, 0, z, 1), actual.incident(x, 0, z, 1));
        assertEquals(VoxelTransport.BLOCKER, packed.snapshot().cell(5, 3, 7));

        var before = packed.snapshot();
        packed.blockEdited(new BlockPos(2, 2, 2),
            new GiScene.Edit(VoxelTransport.AIR, WHITE, false, false, null, null), 0);
        var after = packed.publish();
        assertFalse(after.unchangedSince(before, 0, 0, 0, 0, 3, 0));
        assertTrue(after.unchangedSince(before, 8, 0, 0, 9, 3, 0));
        assertEquals(VoxelTransport.AIR, before.cell(2, 2, 2), "published scenes remain immutable");
        assertEquals(WHITE, after.cell(2, 2, 2));
        assertEquals(VoxelTransport.BLOCKER, after.cell(5, 3, 7));
        // The same section read again, unpacked, keeps the identity tiles compare by.
        var again = after;
        int[] cells = new int[4096];
        for (int i = 0; i < 4096; i++) cells[i] = after.cell(i & 15, i >> 8, i >> 4 & 15);
        packed.set(0, 0, new CoarseScene.Image(new ShadowVolume.TransportSection(cells, new int[256], List.of()), true));
        assertTrue(packed.publish().unchangedSince(again, 0, 0, 0, 0, 3, 0));
    }

    @Test void decodedBlockEditChangesOnlyItsOwnSection() {
        var scene = scene(floor(List.of()));
        var before = scene.snapshot();
        scene.blockEdited(new BlockPos(2, 2, 2),
            new GiScene.Edit(VoxelTransport.AIR, WHITE, false, false, null, null), 0);
        var after = scene.publish();
        assertFalse(after.unchangedSince(before, 0, 0, 0, 0, 3, 0));
        assertFalse(after.unchangedSince(before, 0, 0, 0, 9, 3, 0));
        assertTrue(after.unchangedSince(before, 8, 0, 0, 9, 3, 0));
        assertEquals(VoxelTransport.AIR, before.cell(2, 2, 2), "published scenes remain immutable");
        assertEquals(WHITE, after.cell(2, 2, 2));
    }

    @Test void occluderAboveLitReceiverChangesItsSectionAndReplacementHasNoDirectSun() {
        var scene = scene(floor(List.of()));
        var before = scene.snapshot();
        assertEquals(1, solve(before, SUN).incident(0, 0, 0, 1)[0]);
        scene.blockEdited(new BlockPos(0, 2, 0),
            new GiScene.Edit(VoxelTransport.AIR, WHITE, false, true, null, null), 2);
        var after = scene.publish();
        assertFalse(after.unchangedSince(before, 0, 0, 0, 0, 3, 0));
        assertTrue(after.unchangedSince(before, 8, 0, 0, 9, 3, 0));
        assertFalse(after.openSky(0, 1, 0));
        assertEquals(0, solve(after, SUN).incident(0, 0, 0, 1)[0]);

        scene.blockEdited(new BlockPos(0, 2, 0),
            new GiScene.Edit(WHITE, VoxelTransport.AIR, true, false, null, null), 0);
        var cleared = scene.publish();
        assertFalse(cleared.unchangedSince(after, 0, 0, 0, 0, 3, 0));
        assertTrue(cleared.unchangedSince(after, 8, 0, 0, 9, 3, 0));
        assertEquals(1, solve(cleared, SUN).incident(0, 0, 0, 1)[0]);
    }

    @Test void removedTorchChangesItsSectionWithUnchangedVoxelMaterial() {
        var torch = new Source(0, 2, 0, 128, 128, 128, 15, 0, true, Support.NONE, false, Spill.NONE);
        var scene = scene(floor(List.of(torch)));
        var night = new Sun(0, 1, 0, 0, 1, 1, 1, 0, 0, 0, 0);
        var before = scene.snapshot();
        assertTrue(solve(before, night).incident(0, 0, 0, 1)[0] > 0);

        scene.blockEdited(new BlockPos(0, 2, 0),
            new GiScene.Edit(VoxelTransport.AIR, VoxelTransport.AIR, false, false, torch, null), 0);
        var after = scene.publish();
        assertFalse(after.unchangedSince(before, 0, 0, 0, 0, 3, 0));
        assertTrue(after.unchangedSince(before, 8, 0, 0, 9, 3, 0));
        assertEquals(0, after.emission(0, 2, 0));
        assertEquals(0, solve(after, night).incident(0, 0, 0, 1)[0]);
    }

    @Test void reloadDetectsChangedHeightAndRemovedSourceWithoutChunkLoss() {
        var torch = new Source(0, 2, 0, 128, 128, 128, 15, 0, true, Support.NONE, false, Spill.NONE);
        var original = floor(List.of(torch));
        var scene = scene(original);
        var before = scene.snapshot();
        scene.chunkChanged(null, 0, 0, true); scene.chunkChanged(null, 0, 0, false);
        int[] tops = original.data().tops().clone(); tops[0] = 40;
        scene.set(0, 0, new CoarseScene.Image(
            new ShadowVolume.TransportSection(original.data().cells().clone(), tops, List.of(torch)), true));
        var raised = scene.publish();
        assertTrue(before.openSky(0, 15, 0)); assertFalse(raised.openSky(0, 15, 0));
        assertNotSame(before.linkToken(0, 0, 0), raised.linkToken(0, 0, 0));
        assertFalse(raised.unchangedSince(before, 0, 0, 0, 0, 3, 0));
        assertTrue(raised.unchangedSince(before, 8, 0, 0, 9, 3, 0));

        scene.chunkChanged(null, 0, 0, true); scene.chunkChanged(null, 0, 0, false);
        scene.set(0, 0, new CoarseScene.Image(
            new ShadowVolume.TransportSection(original.data().cells().clone(), tops.clone(), List.of()), true));
        var after = scene.publish();
        assertEquals(before.cell(0, 2, 0), after.cell(0, 2, 0));
        assertTrue(raised.emission(0, 2, 0) > 0); assertEquals(0, after.emission(0, 2, 0));
        assertFalse(after.unchangedSince(raised, 0, 0, 0, 0, 3, 0));
        assertTrue(after.unchangedSince(before, 8, 0, 0, 9, 3, 0));
    }

    @Test void preparedGathersShareOneWorldBudgetAndIgnoreLateWorkersAfterClear() {
        var scene = new CoarseScene();
        var bounds = new CoarseScene.Bounds(-1, -1, -1, 3, 3, 3);
        var ground = floor(List.of());
        scene.move(bounds, 0);
        for (int column = 0; column < 9; column++) for (int y = -1; y <= 1; y++)
            scene.set(column, y, CoarseScene.airSection(y, new int[256]));
        scene.set(4, 0, ground);
        var first = scene.publish();
        var cache = first.linkCache();
        var cold = solve(first, SUN);
        assertTrue(cold.visibilityRays() > 0);
        assertEquals(1, cache.stats().eligible());
        assertEquals(0, cache.stats().reused());

        // Equal recapture, then a source-only change, both preserve gather geometry.
        scene.set(4, 0, floor(List.of()));
        var again = solve(scene.publish(), SUN);
        assertEquals(cold.snapshot(), again.snapshot());
        assertTrue(again.visibilityRays() < cold.visibilityRays());
        var torch = new Source(0, 2, 0, 128, 128, 128, 15, 0, true, Support.NONE, false, Spill.NONE);
        scene.set(4, 0, floor(List.of(torch)));
        var lit = scene.publish();
        assertSame(first.linkToken(0, 0, 0), lit.linkToken(0, 0, 0));
        assertNotEquals(cold.snapshot(), solve(lit, SUN).snapshot());
        assertEquals(2, cache.stats().reused());

        // The same coordinates on the merged level use a different reach and key.
        var outer = new CoarseScene(1);
        outer.move(bounds, 0);
        for (int column = 0; column < 9; column++) for (int y = -1; y <= 1; y++)
            outer.set(column, y, CoarseScene.airSection(y, new int[256]));
        outer.set(4, 0, ground);
        var far = outer.publish(first);
        assertSame(cache, far.linkCache());
        assertTrue(solve(far, SUN).visibilityRays() > 0);
        assertEquals(2, cache.stats().reused());
        assertTrue(cache.retainedBytes() > 0 && cache.retainedBytes() <= CoarseScene.LINK_BYTES);

        scene.clear();
        scene.move(bounds, 0);
        var fresh = scene.publish();
        assertNotSame(cache, fresh.linkCache());
        assertSame(fresh.linkCache(), outer.publish(fresh).linkCache());
        assertSame(cache, first.prepare(0, 0, 0, 0, 0, 0).linkCache());
        assertEquals(cold.snapshot(), solve(first, SUN).snapshot());
        assertEquals(3, cache.stats().reused());
        assertEquals(0, fresh.linkCache().retainedBytes());
    }

    @Test void missingSectionUnknownVoxelAndMissingHeightEachForbidAHit() {
        var scene = new CoarseScene();
        scene.move(new CoarseScene.Bounds(-1, -1, -1, 3, 3, 3), 0);
        for (int column = 0; column < 9; column++) for (int y = -1; y <= 1; y++)
            scene.set(column, y, CoarseScene.airSection(y, new int[256]));
        scene.set(4, 0, floor(List.of()));
        var known = scene.publish();
        solve(known, SUN);
        var cache = known.linkCache();
        var before = cache.stats();
        assertEquals(1, before.eligible());

        int[] cells = new int[4096];
        cells[4095] = VoxelTransport.UNKNOWN;
        int[] missing = new int[256];
        missing[255] = Integer.MAX_VALUE;
        for (var gap : new CoarseScene.Image[] {null,
                new CoarseScene.Image(ShadowVolume.TransportSection.pack(cells, new int[256], List.of()), false),
                CoarseScene.airSection(1, null), CoarseScene.airSection(1, new int[255]),
                CoarseScene.airSection(1, missing)}) {
            scene.set(8, 1, gap);
            var incomplete = scene.publish();
            assertNull(incomplete.linkToken(1, 1, 1));
            assertTrue(solve(incomplete, SUN).visibilityRays() > 0);
            assertEquals(before, cache.stats());
        }
        scene.set(8, 1, CoarseScene.airSection(1, new int[256]));
        solve(scene.publish(), SUN);
        assertEquals(1, cache.stats().reused());
    }

    @Test void archiveAndEditKeepMissingHeightsDistinctFromKnownClosedSky() {
        var ground = floor(List.of());
        ground.data().tops()[0] = 32;
        var scene = scene(ground.asArchived());
        var known = scene.snapshot();
        assertNotNull(known.linkToken(0, 0, 0));
        assertFalse(known.openSky(0, 15, 0));

        var missing = floor(List.of());
        missing.data().tops()[0] = Integer.MAX_VALUE;
        scene.set(0, 0, missing);
        var incomplete = scene.publish();
        assertFalse(incomplete.openSky(0, 15, 0));
        assertNull(incomplete.linkToken(0, 0, 0));

        var edit = new GiScene.Edit(VoxelTransport.AIR, VoxelTransport.AIR, false, true, null, null);
        scene.blockEdited(new BlockPos(0, 32, 0), edit, 32);
        assertNotNull(scene.publish().linkToken(0, 0, 0));
        scene.blockEdited(new BlockPos(0, 32, 0), edit, Integer.MAX_VALUE);
        assertNull(scene.publish().linkToken(0, 0, 0));
    }

    @Test void movingBoundsChangeSkyIdentityWithoutChangingRetainedData() {
        var scene = new CoarseScene();
        scene.move(new CoarseScene.Bounds(-2, 0, -1, 3, 2, 3), 0);
        scene.set(5, 1, CoarseScene.airSection(1, new int[256]));
        var before = scene.publish();
        var open = before.linkToken(0, 1, 0);
        assertNotNull(open);
        assertTrue(before.openSkyEdge(15, 22, 8, 16, 8));
        scene.move(new CoarseScene.Bounds(-1, 0, -1, 3, 2, 3), 0);
        var after = scene.publish();
        assertTrue(after.unchangedSince(before, -1, 0, -1, 1, 1, 1));
        assertFalse(after.openSkyEdge(15, 22, 8, 16, 8));
        assertNotSame(open, after.linkToken(0, 1, 0));
        assertSame(open, before.linkToken(0, 1, 0));
    }

    @Test void diagonalSkyIdentityTracksProvenanceAndDistantColumnOccupancy() {
        var scene = new CoarseScene();
        scene.move(new CoarseScene.Bounds(-1, -2, -1, 5, 8, 5, 0, 1), 0);
        var air = CoarseScene.airSection(1, new int[256]);
        // At (2,1,2), only the diagonal destination (3,3) changes.
        scene.set(18, 1, new CoarseScene.Image(air.data(), false, true));
        var empty = scene.publish();
        assertTrue(empty.openSkyEdge(47, 22, 47, 48, 48));
        scene.set(24, 4, floor(List.of()));
        var occupied = scene.publish();
        assertTrue(occupied.unchangedSince(empty, 0, -2, 0, 4, 2, 4));
        assertFalse(occupied.openSkyEdge(47, 22, 47, 48, 48));
        assertNotSame(empty.linkToken(2, 1, 2), occupied.linkToken(2, 1, 2));
        scene.set(18, 1, air);
        var resident = scene.publish();
        assertTrue(resident.openSkyEdge(47, 22, 47, 48, 48));
        assertNotSame(occupied.linkToken(2, 1, 2), resident.linkToken(2, 1, 2));
    }

    @Test void recenterKeepsOverlappingCaptureIdentity() {
        var scene = scene(floor(List.of()));
        var before = scene.snapshot();
        scene.chunkChanged(null, 0, 0, true);
        scene.move(new CoarseScene.Bounds(-1, 0, 0, 10, 4, 1), 0);
        var shifted = scene.publish();
        assertNotSame(before, shifted);
        assertEquals(-1, shifted.sectionX());
        assertTrue(shifted.unchangedSince(before, -1, 0, 0, 9, 3, 0));
        assertEquals(2, shifted.receiverSections());
        assertEquals(before.cell(0, 0, 0), shifted.cell(0, 0, 0));
        assertEquals(before.cell(128, 0, 0), shifted.cell(128, 0, 0));
    }

    @Test void revokedPlaceholderStaysUnknownAcrossRecenterUntilRecapture() {
        var scene = scene(floor(List.of()));
        var before = scene.snapshot();
        // The reported predecessor disagrees with the captured voxel.
        scene.blockEdited(new BlockPos(2, 2, 2),
            new GiScene.Edit(WHITE, VoxelTransport.BLOCKER, false, false, null, null), 0);
        var revoked = scene.publish();
        assertEquals(VoxelTransport.UNKNOWN, revoked.cell(2, 2, 2));
        assertNull(revoked.linkToken(0, 0, 0));
        assertEquals(VoxelTransport.UNKNOWN, revoked.cell(0, 0, 0));
        assertFalse(revoked.unchangedSince(before, 0, 0, 0, 0, 3, 0));
        assertTrue(revoked.unchangedSince(before, 8, 0, 0, 9, 3, 0));
        scene.move(new CoarseScene.Bounds(-1, 0, 0, 10, 4, 1), 0);
        var shifted = scene.publish();
        assertEquals(VoxelTransport.UNKNOWN, shifted.cell(2, 2, 2));
        assertTrue(shifted.unchangedSince(revoked, -1, 0, 0, 9, 3, 0));
        scene.set(1, 0, floor(List.of()));
        var recaptured = scene.publish();
        assertEquals(WHITE, recaptured.cell(0, 0, 0));
        assertEquals(VoxelTransport.AIR, recaptured.cell(2, 2, 2));
        assertFalse(recaptured.unchangedSince(shifted, 0, 0, 0, 0, 3, 0));
    }

    @Test void editedSectionsAreHandedOverOnceTheirSnapshotIsPublished() {
        var scene = scene(floor(List.of()));
        scene.blockEdited(new BlockPos(2, 2, 2), new GiScene.Edit(VoxelTransport.AIR, WHITE, false, false, null, null), 0);
        scene.blockEdited(new BlockPos(3, 2, 2), new GiScene.Edit(VoxelTransport.AIR, WHITE, false, false, null, null), 0);
        assertTrue(scene.takeEdited().isEmpty());
        scene.publish();
        var taken = scene.takeEdited();
        assertEquals(1, taken.size());
        assertArrayEquals(new int[] {0, 0, 0}, taken.getFirst());
        assertTrue(scene.takeEdited().isEmpty());
    }

    @Test void changedSectionsAreListedOnceTheirSnapshotIsPublishedAndTooManyBecomeEverything() {
        var scene = scene(floor(List.of()));
        assertNull(scene.takeChanged(), "a new domain may differ anywhere");
        assertTrue(scene.takeChanged().isEmpty());
        var image = floor(List.of());
        scene.set(8, 1, image);
        assertTrue(scene.takeChanged().isEmpty(), "not yet in a snapshot");
        scene.publish();
        var taken = scene.takeChanged();
        assertEquals(1, taken.size());
        assertArrayEquals(new int[] {8, 1, 0}, taken.getFirst());
        scene.set(8, 1, image);
        scene.publish();
        assertTrue(scene.takeChanged().isEmpty(), "the same section is no change");
        for (int n = 0; n < 600; n++) {
            var next = floor(List.of());
            next.data().cells()[300 + n] = WHITE;
            scene.set(n % 10, 2, next);
        }
        scene.publish();
        assertNull(scene.takeChanged());
    }

    @Test
    void tableRowsFollowTheGamesOwnChunks() {
        // The pack's view: 5 chunks of the game's, Distant Horizons to 48 sections across.
        assertEquals(4288, CoarseTiles.Store.tableRows(48, 13));
        assertEquals(1856, CoarseTiles.Store.tableRows(11, 13));
        // 16 chunks: 7750 rows at rest in the measured world, and a fade holds two tables.
        assertEquals(10496, CoarseTiles.Store.tableRows(52, 35));
        assertTrue(CoarseTiles.Store.tableRows(72, 35) > CoarseTiles.Store.tableRows(52, 35));
        assertTrue(CoarseTiles.Store.tableRows(68, 67) > 16384);
    }

    @Test
    void farTilesTakeTurnsAtTheSunsSteps() {
        assertEquals(1, CoarseTiles.period(0));
        assertEquals(1, CoarseTiles.period(128));
        assertEquals(2, CoarseTiles.period(192));
        assertEquals(4, CoarseTiles.period(2048));
        double step = Math.toRadians(CoarseTiles.SUN_STEP);
        var solved = sunAt(40 * step, 1);
        // Near tiles take every step.
        assertFalse(CoarseTiles.waits(solved, sunAt(41 * step, 1), 1, 0));
        // One step on, one of two tiles with a period of two waits and the other does not.
        assertTrue(CoarseTiles.waits(solved, sunAt(41 * step, 1), 2, 0) != CoarseTiles.waits(solved, sunAt(41 * step, 1), 2, 1));
        // Of four steps a tile with a period of four takes exactly one.
        for (int turn = 0; turn < 4; turn++) {
            int taken = 0;
            for (int at = 41; at <= 44; at++) if (!CoarseTiles.waits(solved, sunAt(at * step, 1), 4, turn)) taken++;
            // The fourth step is a whole period behind and is taken whatever the turn.
            assertTrue(taken == 1 || taken == 2, "turn " + turn + " took " + taken);
            assertFalse(CoarseTiles.waits(solved, sunAt(44 * step, 1), 4, turn));
        }
        // A jump of the clock, the Sun going down, and a change of the weather alone are never left out.
        assertFalse(CoarseTiles.waits(solved, sunAt(60 * step, 1), 4, 1));
        assertFalse(CoarseTiles.waits(solved, sunAt(41 * step, 0), 4, 1));
        assertFalse(CoarseTiles.waits(solved, sunAt(40 * step, 0.5f), 4, 1));
    }

    private static Sun sunAt(double angle, float power) {
        return new Sun(Math.cos(angle), Math.sin(angle), 0, power, 1, 1, 1, 0, 0, 0, 0);
    }
}
