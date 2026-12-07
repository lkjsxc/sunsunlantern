package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

final class CoarseTileDirectoryTest {
    @Test void tilesBorrowAlignedRowsBelowTheDirectory() {
        var directory = new CoarseTileDirectory(CoarseTileDirectory.ROWS + 8);
        assertEquals(64, CoarseTileDirectory.ROWS);
        assertEquals(64, directory.allocate(4));
        assertEquals(68, directory.allocate(1));
        assertEquals(70, directory.allocate(2));
        assertEquals(-1, directory.allocate(4));
        assertEquals(69, directory.allocate(1));
        directory.free(64, 4);
        assertEquals(64, directory.allocate(2));
        assertEquals(66, directory.allocate(2));
        assertEquals(8, directory.usedRows());
        assertThrows(IllegalArgumentException.class, () -> directory.free(0, 1));
        assertThrows(IllegalArgumentException.class, () -> directory.allocate(3));
    }

    @Test void directoryRowsCarryEachTilesTableAndWhetherItFollowsEveryEdit() {
        var directory = new CoarseTileDirectory(128);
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

    @Test void aTileNamesTheTableItFadesInFromInTheSecondBlock() {
        var directory = new CoarseTileDirectory(128);
        while (directory.takeDirtyRow() >= 0) { }
        directory.set(3, 1, -2, 72, 511, true);
        directory.prior(3, 1, -2, 80, 1023, 12_000, 500);
        assertTrue(directory.hasPrior(3, 1, -2));
        int index = CoarseTileDirectory.index(3, 1, -2);
        int row = index / CoarseAtlas.WIDTH;
        assertEquals(row, directory.takeDirtyRow());
        assertEquals(CoarseTileDirectory.BLOCK_ROWS + row, directory.takeDirtyRow());
        assertEquals(-1, directory.takeDirtyRow());
        var bytes = ByteBuffer.allocate(CoarseAtlas.WIDTH * 16).order(ByteOrder.nativeOrder());
        directory.row(bytes, CoarseTileDirectory.BLOCK_ROWS + row);
        int at = index % CoarseAtlas.WIDTH * 16;
        assertEquals(80, bytes.getInt(at));
        assertEquals(1024, bytes.getInt(at + 4));
        assertEquals(12_000, bytes.getInt(at + 8));
        assertEquals(500, bytes.getInt(at + 12));
        assertThrows(IllegalArgumentException.class, () -> directory.prior(3, 1, -2, 80, 1023, 0, 0));
        // The shown table keeps its own texel; clearing the tile clears both.
        assertEquals(72, directory.row(3, 1, -2));
        directory.clearPrior(3, 1, -2);
        assertFalse(directory.hasPrior(3, 1, -2));
        assertEquals(511, directory.mask(3, 1, -2));
        directory.prior(3, 1, -2, 80, 1023, 12_000, 500);
        directory.clear(3, 1, -2);
        assertFalse(directory.hasPrior(3, 1, -2));
    }
}
