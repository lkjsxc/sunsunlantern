package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class UnreadSunTest {
    private static final int SIZE = 32;
    private static final Domain DOMAIN = new Domain(0, 64, 0, SIZE);

    private static int cell(int x, int y, int z) {
        return ((y - DOMAIN.y()) * SIZE + z) * SIZE + x;
    }

    @Test
    void aCompleteCaptureWithholdsNothing() {
        assertTrue(UnreadSun.cells(DOMAIN, 0.6, 0.8, 0, (x, y, z) -> false).isEmpty());
    }

    @Test
    void findsTheCellsWhoseRayEntersTheMissingSection() {
        // The section east of the domain at its own height is missing; the Sun stands in the east.
        UnreadSun.Sections missing = (x, y, z) -> x == 2 && y == 4 && z == 0;
        var cells = UnreadSun.cells(DOMAIN, 0.6, 0.8, 0, missing);
        // From x 28 the ray enters x 32 after rising 5 blocks, still below y 80.
        assertTrue(cells.get(cell(28, 66, 8)));
        // From x 4 it has risen past the section's top (y 80) before it reaches x 32.
        assertFalse(cells.get(cell(4, 66, 8)));
        // A ray that starts high passes over it.
        assertFalse(cells.get(cell(20, 90, 8)));
        // With the Sun in the west no ray goes that way, but the cells beside the hole still read it.
        var west = UnreadSun.cells(DOMAIN, -0.6, 0.8, 0, missing);
        assertFalse(west.get(cell(20, 66, 8)));
        assertTrue(west.get(cell(31, 66, 8)));
    }

    @Test
    void aLowSunReachesAcrossTheWholeDomain() {
        UnreadSun.Sections missing = (x, y, z) -> x == 2 && y == 4 && z == 0;
        var cells = UnreadSun.cells(DOMAIN, 0.995, 0.1, 0, missing);
        assertTrue(cells.get(cell(0, 66, 8)));
        // The section is 16 blocks deep in z; rows well beyond it are untouched.
        assertFalse(cells.get(cell(0, 66, 28)));
    }
}
