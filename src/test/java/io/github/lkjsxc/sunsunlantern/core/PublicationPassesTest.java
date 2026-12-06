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
            assertTrue(field.completedSweeps() <= before + 1, "yield at every sweep barrier");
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

    @Test void zeroBudgetProgressesWithoutSkippingOrRestartingASweep() {
        var scene = new Single();
        scene.present = false;
        var field = new DiffuseField(scene, new Domain(0, 0, 0, 1), VoxelTransportPacing.SUN, Quality.FAST);
        int advances = 0;
        while (!field.complete() && advances++ < 20) {
            int before = field.completedSweeps();
            assertTrue(field.advance(0, WARM).isEmpty());
            assertTrue(field.completedSweeps() <= before + 1);
        }
        assertTrue(field.complete());
    }
}
