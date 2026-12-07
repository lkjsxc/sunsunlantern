package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

final class CoarseTileDirectoryTest {
    @Test void tilesBorrowAlignedRowsBelowTheDirectory() {
        var directory = new CoarseTileDirectory(CoarseTileDirectory.ROWS + 8);
        assertEquals(32, CoarseTileDirectory.ROWS);
        assertEquals(32, directory.allocate(4));
        assertEquals(36, directory.allocate(1));
        assertEquals(38, directory.allocate(2));
        assertEquals(-1, directory.allocate(4));
        assertEquals(37, directory.allocate(1));
        directory.free(32, 4);
        assertEquals(32, directory.allocate(2));
        assertEquals(34, directory.allocate(2));
        assertEquals(8, directory.usedRows());
        assertThrows(IllegalArgumentException.class, () -> directory.free(0, 1));
        assertThrows(IllegalArgumentException.class, () -> directory.allocate(3));
    }

    @Test void directoryRowsCarryEachTilesTableAndWhetherItFollowsEveryEdit() {
        var directory = new CoarseTileDirectory(64);
        for (int row = 0; row < CoarseTileDirectory.ROWS; row++) assertEquals(row, directory.takeDirtyRow());
        assertEquals(-1, directory.takeDirtyRow());

        directory.set(-1, 2, 5, 40, 1023, true);
        int index = CoarseTileDirectory.index(-1, 2, 5);
        assertEquals(31 + 32 * (5 + 32 * 2), index);
        assertEquals(index / CoarseAtlas.WIDTH, directory.takeDirtyRow());
        assertEquals(-1, directory.takeDirtyRow());
        var bytes = ByteBuffer.allocate(CoarseAtlas.WIDTH * 16).order(ByteOrder.nativeOrder());
        directory.row(bytes, index / CoarseAtlas.WIDTH);
        int at = index % CoarseAtlas.WIDTH * 16;
        assertEquals(40, bytes.getInt(at));
        assertEquals(1024, bytes.getInt(at + 4));
        assertEquals(1, bytes.getInt(at + 8));

        directory.set(-1, 2, 5, 40, 1023, true);
        assertEquals(-1, directory.takeDirtyRow());
        directory.stale(-1, 2, 5);
        assertFalse(directory.fresh(-1, 2, 5));
        assertEquals(1023, directory.mask(-1, 2, 5));
        assertEquals(index / CoarseAtlas.WIDTH, directory.takeDirtyRow());
        directory.stale(0, 0, 0);
        assertEquals(-1, directory.takeDirtyRow());
        directory.clear(-1, 2, 5);
        assertEquals(-1, directory.mask(-1, 2, 5));
    }
}
