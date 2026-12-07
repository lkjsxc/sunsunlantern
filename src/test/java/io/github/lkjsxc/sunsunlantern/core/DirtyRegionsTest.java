package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class DirtyRegionsTest {
    @Test void sectionRangeSeesEveryKindOfChangeInsideItAndNoneOutside() {
        assertFalse(DirtyRegions.empty().touches(-100, -100, -100, 100, 100, 100));
        assertTrue(DirtyRegions.all().touches(5, 5, 5, 5, 5, 5));
        // Sections 2..4 by 3..5 by -1..1 hold blocks 32..79 by 48..95 by -16..31.
        assertTrue(DirtyRegions.empty().voxel(32, 48, -16).touches(2, 3, -1, 4, 5, 1));
        assertTrue(DirtyRegions.empty().skyVoxel(79, 95, 31).touches(2, 3, -1, 4, 5, 1));
        assertTrue(DirtyRegions.empty().sourceVoxel(50, 60, 0).touches(2, 3, -1, 4, 5, 1));
        // A torch carried past is no change to the terrain.
        assertFalse(DirtyRegions.empty().heldVoxel(50, 60, 0).touches(2, 3, -1, 4, 5, 1));
        assertTrue(DirtyRegions.empty().section(4, 5, 1).touches(2, 3, -1, 4, 5, 1));
        // A changed column has no height of its own.
        assertTrue(DirtyRegions.empty().column(2, -1).touches(2, 3, -1, 4, 5, 1));
        // Lava creeping through a cave far below changes nothing here.
        var outside = DirtyRegions.empty().voxel(50, -40, 0).voxel(31, 60, 0).skyVoxel(80, 60, 0).skyVoxel(50, 96, 0)
            .sourceVoxel(50, 60, 32).section(3, 2, 0).section(5, 4, 0).column(1, 0);
        assertFalse(outside.touches(2, 3, -1, 4, 5, 1));
    }
}
