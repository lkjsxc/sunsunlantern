package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.IntBuffer;
import org.junit.jupiter.api.Test;

final class RetainedRadianceTest {
    @Test void blankAliasesDoNotEvictWorldFacesAndGeometryRevokesTags() {
        var field = new RetainedRadiance();
        assertTrue(field.write(-5, -2, 11, 7, 0b0011_1000, 0b0001_1000));
        assertFalse(field.write(59, 30, 75, 7, 0b0011_1000, 0));
        assertArrayEquals(new int[]{(-1 << 8) | 0b0001_1000, 0x0001_fffe, 11, 7}, tag(field, -5, -2, 11));
        assertTrue(field.write(59, 30, 75, 7, 0b0011_1000, 0b0000_1000));
        assertArrayEquals(new int[]{(7 << 8) | 0b0000_1000, 0x0001_001e, 75, 7}, tag(field, -5, -2, 11));
        assertFalse(field.invalidate());
        assertEquals(2, field.generation());
        assertEquals(1, tag(field, 59, 30, 75)[1] >>> 16);
    }

    @Test void overlappingWindowsPreserveOnlySameSourceCellsInPartialSpans() {
        var field = new RetainedRadiance();
        assertTrue(field.write(0, 129, 7, 19, 0x0f, 0x05));
        assertTrue(field.write(4, 129, 7, 19, 0xf0, 0x90));
        assertEquals(0x95, tag(field, 0, 129, 7)[0]);
        assertTrue(field.write(4, 129, 7, 20, 0xf0, 0x80));
        assertEquals(0x80, tag(field, 0, 129, 7)[0]);
    }

    private static int[] tag(RetainedRadiance field, int x, int y, int z) {
        var row = IntBuffer.allocate(4 * RetainedRadiance.COLUMNS);
        field.copyRow(RetainedRadiance.row(y, z), row);
        int at = 4 * ((x >> 3) & (RetainedRadiance.COLUMNS - 1));
        return new int[]{row.get(at), row.get(at + 1), row.get(at + 2), row.get(at + 3)};
    }
}
