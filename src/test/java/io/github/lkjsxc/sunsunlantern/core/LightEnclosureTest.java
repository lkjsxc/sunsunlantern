package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lkjsxc.sunsunlantern.core.LightEnclosure.Cell;
import org.junit.jupiter.api.Test;

final class LightEnclosureTest {
    @Test
    void reopeningACornerRestoresTracing() {
        var enclosure = new LightEnclosure();
        assertTrue(enclosure.enclosed(0, 0, 0, (x, y, z) -> room(x, y, z, false)));
        assertFalse(enclosure.enclosed(0, 0, 0, (x, y, z) -> room(x, y, z, true)));
        assertTrue(enclosure.enclosed(0, 0, 0, (x, y, z) -> room(x, y, z, false)));
    }

    private static Cell room(int x, int y, int z, boolean openCorner) {
        int edge = Math.max(Math.abs(x), Math.max(Math.abs(y), Math.abs(z)));
        if (edge < 2 || (openCorner && x == 2 && y == 2 && z == 2)) {
            return Cell.OPEN;
        }
        return edge == 2 ? Cell.OPAQUE : Cell.SKYLIT_OR_UNKNOWN;
    }
}
