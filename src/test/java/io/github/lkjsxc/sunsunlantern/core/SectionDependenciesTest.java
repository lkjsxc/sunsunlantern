package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import java.util.List;
import org.junit.jupiter.api.Test;

final class SectionDependenciesTest {
    @Test void fullMaskUsesAll64BitsWithoutCollisionsAtSectionBoundaries() {
        var lattice = new SectionDependencies(new Domain(-12, -12, -12, 32), 18);
        var recorder = lattice.recorder();
        recorder.begin(12, 12, 12, 0);
        for (int y = -1; y <= 2; y++) for (int z = -1; z <= 2; z++) for (int x = -1; x <= 2; x++) {
            recorder.visit(x * 16, y * 16, z * 16);
        }
        assertEquals(-1L, recorder.bits());
        lattice.invalidate(new DirtyRegions().section(-2, 0, 0), 2);
        assertTrue(lattice.valid(recorder.bits(), 12, 12, 12, 1));
        lattice.invalidate(new DirtyRegions().section(2, 2, 2), 3);
        assertFalse(lattice.valid(recorder.bits(), 12, 12, 12, 1));
        assertTrue(lattice.valid(recorder.bits(), 12, 12, 12, 3));
    }

    @Test void edgeProbeAndUnknownSkyDependenciesAreNotLostOnEarlyRayExit() {
        var lattice = new SectionDependencies(new Domain(0, 0, 0, 32), 18);
        var recorder = lattice.recorder();
        var ray = new VoxelTransport.Ray();
        var scene = new Scene() {
            @Override public int cell(int x, int y, int z) {
                if (x == 16 && z == 15) return VoxelTransport.BLOCKER;
                return y >= 16 ? VoxelTransport.UNKNOWN : VoxelTransport.AIR;
            }
            @Override public boolean openSky(int x, int y, int z) { return true; }
            @Override public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        recorder.begin(15, 0, 15, 0);
        ray.dependencies = recorder;
        assertEquals(VoxelTransport.OCCLUDED, ray.cast(scene, 15.5, 0.5, 15.5, 1, 0, 1, 2, false));
        lattice.invalidate(new DirtyRegions().section(1, 0, 0), 2);
        assertFalse(lattice.valid(recorder.bits(), 15, 0, 15, 1));

        recorder.begin(10, 15, 10, 0);
        assertEquals(VoxelTransport.SKY, ray.cast(scene, 10.5, 15.5, 10.5, 0, 1, 0, 2, true));
        long sky = recorder.bits();
        lattice.invalidate(new DirtyRegions().section(0, 1, 0), 3);
        assertFalse(lattice.valid(sky, 10, 15, 10, 2));
        lattice.invalidate(new DirtyRegions().column(0, 0), 4);
        assertFalse(lattice.valid(sky, 10, 15, 10, 3));
    }
}
