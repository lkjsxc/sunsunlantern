package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.DiffuseField.PublicationPasses.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Band;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.PublicationPasses;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class PublicationPassesTest {
    private record Output(Map<Integer, short[]> last, Set<Integer> sweeps, List<Integer> primaryOrder) {}

    private static Output complete(DiffuseField field, Quality quality, PublicationPasses passes, int size) {
        var last = new HashMap<Integer, short[]>();
        var sweeps = new HashSet<Integer>();
        var primary = new ArrayList<Integer>();
        while (!field.complete()) {
            int before = field.completedSweeps();
            List<Band> bands = passes == ALL ? field.advance(Long.MAX_VALUE) : field.advance(Long.MAX_VALUE, passes);
            if (passes != WARM && field.completedSweeps() > before + 1) {
                assertEquals(0, before);
                // Only a scan with no exposed receiver may skip a gather barrier.
                for (var band : bands) assertArrayEquals(new short[band.texels().length], band.texels());
            }
            if (passes != ALL) assertTrue((long) bands.size() * size * 6 * 6 * 8 <= 60 * 1024);
            assertTrue(bands.size() <= (passes == ALL ? 8 : 6));
            for (var b : bands) {
                int row = b.y() * size + b.z();
                sweeps.add(b.sweep());
                if (b.sweep() == 0) primary.add(row);
                if (b.sweep() == quality.finalSweep()) {
                    assertNull(last.put(row, b.texels()), "duplicate final world row");
                }
            }
        }
        return new Output(last, sweeps, primary);
    }

    private static void sameEndpoints(Output expected, Output actual) {
        assertEquals(expected.last.keySet(), actual.last.keySet());
        expected.last.forEach((row, pixels) -> assertArrayEquals(pixels, actual.last.get(row)));
    }

    @Test void coldAndWarmPreserveWorldEndpointsAndTheTransferBudget() {
        var rooms = new VoxelTransportPacing.Rooms();
        for (Quality quality : Quality.values()) {
            var domain = VoxelTransportPacing.START;
            var raster = new DiffuseField(rooms, domain, VoxelTransportPacing.SUN, quality);
            var selective = new DiffuseField(rooms, domain, VoxelTransportPacing.SUN, quality);
            var expected = complete(raster, quality, ALL, domain.size());
            var cold = complete(selective, quality, COLD, domain.size());
            sameEndpoints(expected, cold);
            assertNotEquals(expected.primaryOrder, cold.primaryOrder);
            var physical = cold.primaryOrder.stream().sorted(java.util.Comparator.comparingInt(
                row -> Integer.reverse(row) >>> 22)).toList();
            assertEquals(physical, cold.primaryOrder);
            assertEquals(quality == Quality.FAST ? Set.of(0, 1, 2, 4) : Set.of(0, 1, 6), cold.sweeps);
            raster.restart(rooms, VoxelTransportPacing.TILTED, true);
            selective.restart(rooms, VoxelTransportPacing.TILTED, true);
            expected = complete(raster, quality, ALL, domain.size());
            var warm = complete(selective, quality, WARM, domain.size());
            sameEndpoints(expected, warm);
            assertEquals(Set.of(quality.finalSweep()), warm.sweeps);
        }
    }

    private static final class Single implements VoxelTransport.Scene {
        boolean present = true;
        public int cell(int x, int y, int z) {
            return present && x == 2 && y == -1 && z == -2 ? VoxelTransportPacing.WALL : VoxelTransport.AIR;
        }
        public boolean openSky(int x, int y, int z) { return y >= 0; }
        public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return List.of(); }
    }

    @Test void zeroBounceCanBeOmittedOnlyAfterAWhollyFreshRowsPrimary() {
        // An isolated shaded cube has no diffuse donor. Its upward face still receives direct light.
        var domain = new Domain(0, -3, -4, 5);
        for (var quality : Quality.values()) {
            var scene = new Single();
            var field = new DiffuseField(scene, domain, VoxelTransportPacing.SUN, quality);
            var first = complete(field, quality, COLD, domain.size());
            assertEquals(List.of(12), first.primaryOrder);
            assertEquals(Set.of(0, quality.finalSweep()), first.sweeps);
            assertTrue(field.incident(2, -1, -2, 1)[0] > 0);

            // Render-side admission is independent, so a later cold ticket must assume this row may
            // retain a previous light value even when the worker's current physical bounce is zero.
            field.restart(scene, VoxelTransportPacing.SUN, true);
            var retained = complete(field, quality, COLD, domain.size());
            assertEquals(quality == Quality.FAST ? Set.of(0, 1, 2, 4) : Set.of(0, 1, 6), retained.sweeps);
            sameEndpoints(first, retained);
        }
    }

    @Test void supersededClearBandsCanBeReissuedAfterRecenter() {
        var scene = new Single();
        // Odd size and negative world coordinates also require a bijective wrapped row mapping.
        var old = new Domain(0, -3, -4, 5);
        var next = new Domain(1, -2, -3, 5);
        for (Quality quality : Quality.values()) {
            scene.present = true;
            var field = new DiffuseField(scene, old, VoxelTransportPacing.SUN, quality);
            var cold = complete(field, quality, COLD, old.size());
            assertEquals(Set.of(2 * old.size() + 2), cold.last.keySet());
            scene.present = false;
            field.recenter(scene, next, VoxelTransportPacing.SUN, DirtyRegions.all());
            // The first clear may have been rejected by the publisher; keep it in subsequent warm results.
            for (int attempt = 0; attempt < 2; attempt++) {
                var empty = complete(field, quality, WARM, next.size());
                assertEquals(Set.of(quality.finalSweep()), empty.sweeps);
                assertEquals(Set.of(next.size() + 1), empty.last.keySet());
                var words = empty.last.get(next.size() + 1);
                assertArrayEquals(new short[words.length], words);
                field.restart(scene, VoxelTransportPacing.SUN, true);
            }
        }
    }

    @Test void recenterEvictsAliasedFacesAndPreservesEncodedBandsAcrossPasses() {
        var scene = new VoxelTransportPacing.Rooms();
        // The three world faces share one wrapped slot across an X shift, a mixed shift and a disjoint move.
        for (int x : List.of(-2, 3, 8)) scene.set(x, -1, -2, VoxelTransportPacing.WALL);
        var start = new Domain(-2, -3, -4, 5);
        var shifts = List.of(new Domain(-1, -3, -4, 5), new Domain(-2, -2, -3, 5), new Domain(8, -2, -3, 5));
        for (var quality : Quality.values()) {
            for (var initial : PublicationPasses.values()) {
                var field = new DiffuseField(scene, start, VoxelTransportPacing.SUN, quality);
                var original = complete(field, quality, initial, start.size()).last.values().iterator().next();
                var saved = original.clone();
                for (var next : shifts) {
                    int entering = next.x() == -1 ? 3 : next.x();
                    field.recenter(scene, next, VoxelTransportPacing.SUN, DirtyRegions.empty());
                    assertEquals(-1, field.visibilityVersion(entering, -1, -2, 1));
                    var fresh = new DiffuseField(scene, next, VoxelTransportPacing.SUN, quality);
                    sameEndpoints(complete(fresh, quality, WARM, next.size()), complete(field, quality, WARM, next.size()));
                }
                assertArrayEquals(saved, original);
            }
        }
    }

    @Test void interruptedWarmPrimaryEvictsFacesWhoseRowsHaveNeverBeenEncoded() {
        var scene = new VoxelTransportPacing.Rooms();
        scene.set(-2, -1, -2, VoxelTransportPacing.WALL);
        scene.set(3, -1, -2, VoxelTransportPacing.WALL);
        var start = new Domain(-2, -3, -4, 5);
        var next = new Domain(-1, -3, -4, 5);
        for (var quality : Quality.values()) {
            var field = new DiffuseField(scene, start, VoxelTransportPacing.SUN, quality);
            while (field.visibilityVersion(-2, -1, -2, 1) < 0) {
                assertFalse(field.complete());
                assertTrue(field.advance(0, WARM).isEmpty());
            }
            field.recenter(scene, next, VoxelTransportPacing.SUN, DirtyRegions.empty());
            assertEquals(-1, field.visibilityVersion(3, -1, -2, 1));
            var fresh = new DiffuseField(scene, next, VoxelTransportPacing.SUN, quality);
            sameEndpoints(complete(fresh, quality, WARM, next.size()), complete(field, quality, WARM, next.size()));
        }
    }

    @Test void newlyCapturedReceiversSolveNormallyAfterAnEmptySnapshot() {
        for (var quality : Quality.values()) {
            var scene = new Single();
            scene.present = false;
            var domain = new Domain(0, -3, -4, 5);
            var field = new DiffuseField(scene, domain, VoxelTransportPacing.SUN, quality);
            assertTrue(field.advance(Long.MAX_VALUE, COLD).isEmpty());
            assertTrue(field.complete());
            scene.present = true;
            field.restart(scene, VoxelTransportPacing.SUN, DirtyRegions.all());
            var arrived = complete(field, quality, COLD, domain.size());
            assertEquals(Set.of(2 * domain.size() + 2), arrived.last.keySet());
            assertTrue(field.incident(2, -1, -2, 1)[0] > 0);
        }
    }

    @Test void warmSolveMayCrossOnlyUnpublishedBarriersWithinItsBudget() {
        for (var quality : Quality.values()) {
            var domain = new Domain(0, -3, -4, 5);
            var field = new DiffuseField(new Single(), domain, VoxelTransportPacing.SUN, quality);
            var bands = field.advance(Long.MAX_VALUE, WARM);
            assertTrue(field.complete());
            assertEquals(1, bands.size());
            assertEquals(quality.finalSweep(), bands.getFirst().sweep());
            assertEquals(500_000L, WARM.sliceBudgetNs(quality));
            assertEquals(quality.sliceNs, COLD.sliceBudgetNs(quality));
        }
    }

    @Test void zeroBudgetCompletesOneCellEmptySnapshot() {
        var scene = new Single();
        scene.present = false;
        for (var quality : Quality.values()) {
            var field = new DiffuseField(scene, new Domain(0, 0, 0, 1), VoxelTransportPacing.SUN, quality);
            assertTrue(field.advance(0, WARM).isEmpty());
            assertTrue(field.complete(), "a one-cell empty primary scan needs only one quantum");
            assertEquals(quality.finalSweep() + 1, field.completedSweeps());
        }
    }
}
