package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransportPacing.*;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.List;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

final class VoxelTransportCacheTest {
    static final Sun DARK = new Sun(0, 1, 0, 0);
    private static final float[] BLACK = new float[9];

    static DiffuseField solve(Scene scene, Domain domain, Sun sun, Quality quality) {
        var field = new DiffuseField(scene, domain, sun, quality);
        finish(field, quality);
        return field;
    }

    static void finish(DiffuseField field, Quality quality) {
        while (!field.complete()) field.advance(quality.sliceNs);
    }

    /** Exact equality for all active faces, not just the selected receiver patch. */
    static void equalField(Scene scene, Domain bounds, DiffuseField expected, DiffuseField actual) {
        for (int y = bounds.y(); y < bounds.y() + bounds.size(); y++) {
            for (int z = bounds.z(); z < bounds.z() + bounds.size(); z++) {
                for (int x = bounds.x(); x < bounds.x() + bounds.size(); x++) {
                    if (!VoxelTransport.diffuse(scene.cell(x, y, z))) continue;
                    for (int n = 0; n < 6; n++) {
                        assertArrayEquals(expected.incident(x, y, z, n), actual.incident(x, y, z, n),
                            "face " + x + "," + y + "," + z + ":" + n);
                    }
                }
            }
        }
    }

    @Test void publishedFacesMarkTheBeamBoundaryBeforeAndAfterConvergence() {
        var scene = new Rooms();
        for (var quality : Quality.values()) {
            var field = new DiffuseField(scene, START, SUN, quality);
            checkPublishedBoundary(field, quality, true);
            scene.shutter(true);
            field.restart(scene, SUN, new DirtyRegions().block(7, 12, 7).blockColumn(7, 7));
            checkPublishedBoundary(field, quality, false);
            scene.shutter(false);
        }
    }

    private static void checkPublishedBoundary(DiffuseField field, Quality quality, boolean open) {
        int bands = 0;
        while (!field.complete()) {
            for (var band : field.advance(quality.sliceNs)) {
                if (band.y() != 3 || band.z() != 7) continue;
                float shaft = visibility(band, 7);
                float shade = visibility(band, 8);
                assertTrue(shade >= 1 && shade <= 2);
                assertTrue(open ? shaft >= 3 && shaft <= 4 : shaft >= 1 && shaft <= 2);
                bands++;
            }
        }
        assertEquals(quality.finalSweep() + 1, bands);
    }

    private static float visibility(DiffuseField.Band band, int x) {
        int upwardFace = x * 6 + 1;
        return Float.float16ToFloat(band.texels()[upwardFace * DiffuseField.LAYERS * 4 + 3]);
    }

    @Test void localShutterCoalescesColumnAndPreservesUnrelatedLitRoom() {
        for (var quality : Quality.values()) {
            var scene = new Rooms();
            scene.lights(List.of(new Emitter(25.5, 5.5, 23.5, 1.4f, 0.7f, 0.25f)));
            var field = solve(scene, START, SUN, quality);
            long total = field.visibilityRebuilds();
            long stable = field.visibilityVersion(25, 3, 23, 1);
            long changed = field.visibilityVersion(7, 3, 7, 1);
            float[] right = field.incident(25, 3, 23, 1);
            float[] left = field.incident(7, 3, 7, 1);
            assertTrue(right[0] > 0 && right[3] > 0 && right[6] > 0);
            assertTrue(left[0] > 0);
            scene.shutter(true);
            var dirty = new DirtyRegions().block(7, 12, 7).blockColumn(7, 7)
                .addAll(new DirtyRegions().column(0, 0).section(0, 1, 0));
            assertEquals(1, dirty.columns().size());
            assertTrue(dirty.sections().isEmpty());
            long reused = field.reusedBounceFaces();
            field.restart(scene, SUN, dirty);
            // A new generation never exposes stale, potentially blocked values.
            assertArrayEquals(BLACK, field.incident(7, 3, 7, 1));
            finish(field, quality);
            long rebuilt = field.visibilityRebuilds() - total;
            assertTrue(rebuilt > 0 && rebuilt < total);
            assertEquals(stable, field.visibilityVersion(25, 3, 23, 1));
            assertTrue(field.visibilityVersion(7, 3, 7, 1) > changed);
            assertTrue(field.reusedBounceFaces() > reused);
            assertArrayEquals(right, field.incident(25, 3, 23, 1));
            assertArrayEquals(BLACK, field.incident(7, 3, 7, 1));
            equalField(scene, START, solve(scene, START, SUN, quality), field);

            scene.shutter(false);
            field.restart(scene, SUN, dirty);
            finish(field, quality);
            assertEquals(stable, field.visibilityVersion(25, 3, 23, 1));
            assertArrayEquals(left, field.incident(7, 3, 7, 1));
            equalField(scene, START, solve(scene, START, SUN, quality), field);
            long visibility = field.visibilityRebuilds();
            field.restart(scene, SUN, new DirtyRegions().column(100, -100));
            finish(field, quality);
            assertEquals(visibility, field.visibilityRebuilds());
        }
    }

    @Test void recenterRetainsWorldLinksIncludingPreviouslyOutOfDomainHits() {
        for (var quality : Quality.values()) {
            var scene = new Rooms();
            scene.set(30, 6, 16, WALL);
            for (int y = 3; y <= 9; y++) for (int z = 13; z <= 19; z++) scene.set(34, y, z, WALL);
            var field = solve(scene, START, SUN, quality);
            long old = field.visibilityVersion(30, 6, 16, 5);
            long visibility = field.visibilityRebuilds();
            float oldBounce = field.incident(30, 6, 16, 5)[3];
            field.recenter(scene, SHIFT, SUN, new DirtyRegions());
            finish(field, quality);
            assertEquals(old, field.visibilityVersion(30, 6, 16, 5));
            int entering = 0;
            for (int y = 0; y < 32; y++) for (int z = 0; z < 32; z++) for (int x = 32; x < 40; x++) {
                if (VoxelTransport.diffuse(scene.cell(x, y, z))) {
                    for (int n = 0; n < 6; n++) if (VoxelTransport.exposed(scene, x, y, z, n)) entering++;
                }
            }
            assertTrue(entering > 0);
            assertEquals(entering, field.visibilityRebuilds() - visibility);
            assertTrue(field.incident(30, 6, 16, 5)[3] > oldBounce);
            equalField(scene, SHIFT, solve(scene, SHIFT, SUN, quality), field);

            // A toroidal wrap in all three axes, followed by a partial move away
            // and back, cannot resurrect a departing slot or its old dependency stamp.
            var negative = new Domain(-8, -4, -8, 32);
            scene.shutter(true);
            field.recenter(scene, negative, SUN, new DirtyRegions().blockColumn(7, 7));
            finish(field, quality);
            equalField(scene, negative, solve(scene, negative, SUN, quality), field);
            field.recenter(scene, new Domain(64, 0, 64, 32), SUN, new DirtyRegions());
            field.advance(0);
            scene.shutter(false);
            field.recenter(scene, START, SUN, new DirtyRegions().blockColumn(7, 7));
            finish(field, quality);
            equalField(scene, START, solve(scene, START, SUN, quality), field);
        }
    }

    @Test void aDirtySectionInvalidatesAnObservedHitEvenOutsideReceiverDomain() {
        for (var quality : Quality.values()) {
            var scene = new Rooms();
            scene.set(30, 6, 16, WALL);
            for (int y = 3; y <= 9; y++) for (int z = 13; z <= 19; z++) scene.set(34, y, z, WALL);
            var field = solve(scene, START, SUN, quality);
            long stamp = field.visibilityVersion(30, 6, 16, 5);
            for (int y = 3; y <= 9; y++) for (int z = 13; z <= 19; z++) scene.set(34, y, z, VoxelTransport.AIR);
            field.restart(scene, SUN, new DirtyRegions().section(2, 0, 0).section(2, 0, 1));
            finish(field, quality);
            assertTrue(field.visibilityVersion(30, 6, 16, 5) > stamp);
            equalField(scene, START, solve(scene, START, SUN, quality), field);
        }
    }

    private static final class Clock implements LongSupplier {
        private long ticks;
        private static final long QUANTUM = 50_000;
        @Override public long getAsLong() { return QUANTUM * ticks++; }
    }

    private static void paced(DiffuseField field, Quality quality, Clock clock) {
        int slices = 0;
        while (!field.complete()) {
            long before = clock.ticks;
            long rays = field.visibilityRays() + field.primaryRays();
            field.advance(quality.sliceNs, clock);
            long quanta = quality.sliceNs / Clock.QUANTUM;
            assertTrue(clock.ticks - before <= quanta + 1);
            assertTrue(field.visibilityRays() + field.primaryRays() - rays <= quanta);
            assertTrue(++slices < 100_000, "budget starved the solver");
        }
    }

    @Test void deadlinesBoundRayAndEmitterQuantaAndPreserveDeterminism() {
        for (var quality : Quality.values()) {
            var scene = new Rooms();
            // A deliberately long candidate list: a budget must yield inside a face.
            var lights = new java.util.ArrayList<Emitter>();
            for (int i = 0; i < 48; i++) lights.add(new Emitter(7.5, 6 + i / 24.0, 7.5, 0.01f, 0.01f, 0.01f));
            scene.lights(lights);
            var domain = new Domain(0, 0, 0, 16);
            var field = new DiffuseField(scene, domain, SUN, quality);
            var clock = new Clock();
            paced(field, quality, clock);
            equalField(scene, domain, solve(scene, domain, SUN, quality), field);
            scene.shutter(true);
            field.restart(scene, SUN, new DirtyRegions().blockColumn(7, 7));
            paced(field, quality, clock);
            equalField(scene, domain, solve(scene, domain, SUN, quality), field);
        }
    }

    @Test void partialVisibilityBatchResumesAcrossLightChangesAndDirtyBursts() {
        for (var quality : Quality.values()) {
            var scene = new Rooms();
            var domain = new Domain(0, 0, 0, 16);
            var field = new DiffuseField(scene, domain, SUN, quality);
            // A zero budget yields after one quantum, including inside a ray batch.
            int steps = 0;
            while (field.visibilityRays() < 3) {
                field.advance(0);
                assertTrue(++steps < 100_000);
            }
            assertEquals(1, field.visibilityRebuilds());
            field.restart(scene, TILTED, true);
            finish(field, quality);
            var fresh = solve(scene, domain, TILTED, quality);
            assertEquals(fresh.visibilityRebuilds(), field.visibilityRebuilds());
            assertEquals(fresh.visibilityRays(), field.visibilityRays());
            equalField(scene, domain, fresh, field);

            scene.shutter(true);
            field.restart(scene, SUN, new DirtyRegions().blockColumn(7, 7));
            long rays = field.visibilityRays();
            while (field.visibilityRays() < rays + 3) field.advance(0);
            scene.shutter(false);
            field.restart(scene, SUN, new DirtyRegions().blockColumn(7, 7));
            finish(field, quality);
            equalField(scene, domain, solve(scene, domain, SUN, quality), field);
        }
    }

    @Test void removedLastFacePublishesZeroRow() {
        var scene = new Scene() {
            boolean present = true;
            @Override public int cell(int x, int y, int z) {
                return present && x == 0 && y == 0 && z == 0 ? WALL : VoxelTransport.AIR;
            }
            @Override public boolean openSky(int x, int y, int z) { return true; }
            @Override public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var field = solve(scene, new Domain(0, 0, 0, 2), SUN, Quality.FAST);
        scene.present = false;
        field.restart(scene, SUN, new DirtyRegions().block(0, 0, 0));
        boolean cleared = false;
        while (!field.complete()) {
            for (var band : field.advance(Quality.FAST.sliceNs)) {
                assertArrayEquals(new short[band.texels().length], band.texels());
                cleared |= band.y() == 0 && band.z() == 0;
            }
        }
        assertTrue(cleared);
        assertArrayEquals(BLACK, field.incident(0, 0, 0, 1));
    }
}
