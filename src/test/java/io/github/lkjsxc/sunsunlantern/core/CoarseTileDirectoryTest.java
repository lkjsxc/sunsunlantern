package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

final class CoarseTileDirectoryTest {
    @Test void tilesBorrowAlignedRowsBelowTheDirectory() {
        var directory = new CoarseTileDirectory(CoarseTileDirectory.ROWS + 8);
        assertEquals(128, CoarseTileDirectory.ROWS);
        int first = CoarseTileDirectory.ROWS;
        assertEquals(first, directory.allocate(4));
        assertEquals(first + 4, directory.allocate(1));
        assertEquals(first + 6, directory.allocate(2));
        assertEquals(-1, directory.allocate(4));
        assertEquals(first + 5, directory.allocate(1));
        directory.free(first, 4);
        assertEquals(first, directory.allocate(2));
        assertEquals(first + 2, directory.allocate(2));
        assertEquals(8, directory.usedRows());
        assertThrows(IllegalArgumentException.class, () -> directory.free(0, 1));
        assertThrows(IllegalArgumentException.class, () -> directory.allocate(3));
    }

    @Test void noTableCrossesFromOnePageToTheNext() {
        // Two pages of 160 rows: the first has 32 rows below the directory.
        var directory = new CoarseTileDirectory(320, 160);
        assertEquals(128, directory.allocate(32));
        // 160 is not a multiple of 64: the run from 128 would end in the second page.
        assertEquals(192, directory.allocate(64));
        assertEquals(256, directory.allocate(64));
        assertEquals(-1, directory.allocate(64));
        assertEquals(160, directory.allocate(32));
        assertEquals(-1, directory.allocate(32));
        assertThrows(IllegalArgumentException.class, () -> new CoarseTileDirectory(320, 128));
    }

    @Test void directoryRowsCarryEachTilesTable() {
        var directory = new CoarseTileDirectory(CoarseTileDirectory.ROWS + 64);
        for (int row = 0; row < CoarseTileDirectory.ROWS; row++) assertEquals(row, directory.takeDirtyRow());
        assertEquals(-1, directory.takeDirtyRow());

        directory.set(-1, 2, 5, 40, 1023, 700, 1000);
        int index = CoarseTileDirectory.index(-1, 2, 5);
        assertEquals(31 + 32 * (5 + 32 * 2), index);
        assertEquals(index / CoarseAtlas.WIDTH, directory.takeDirtyRow());
        assertEquals(-1, directory.takeDirtyRow());
        var bytes = ByteBuffer.allocate(CoarseAtlas.WIDTH * 16).order(ByteOrder.nativeOrder());
        directory.row(bytes, index / CoarseAtlas.WIDTH);
        int at = index % CoarseAtlas.WIDTH * 16;
        assertEquals(40, bytes.getInt(at));
        assertEquals(1024, bytes.getInt(at + 4));
        assertEquals(700, bytes.getInt(at + 8));
        assertEquals(1000, bytes.getInt(at + 12));

        directory.set(-1, 2, 5, 40, 1023, 700, 1000);
        assertEquals(-1, directory.takeDirtyRow());
        assertEquals(1023, directory.mask(-1, 2, 5));
        directory.clear(-1, 2, 5);
        assertEquals(-1, directory.mask(-1, 2, 5));
        assertEquals(index / CoarseAtlas.WIDTH, directory.takeDirtyRow());
        directory.clear(0, 0, 0);
        assertEquals(-1, directory.takeDirtyRow());
    }

    @Test void aTileNamesTheTableItFadesInFromInTheSecondBlock() {
        var directory = new CoarseTileDirectory(CoarseTileDirectory.ROWS + 64);
        while (directory.takeDirtyRow() >= 0) { }
        directory.set(3, 1, -2, 72, 511, 0, 0);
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

    @Test void eachDetailLevelHasItsOwnBlocks() {
        var directory = new CoarseTileDirectory(CoarseTileDirectory.ROWS + 64);
        while (directory.takeDirtyRow() >= 0) { }
        directory.set(3, 1, -2, 72, 511, 0, 0);
        directory.set(1, 3, 1, -2, 136, 1023, 10, 20);
        directory.prior(1, 3, 1, -2, 144, 2047, 30, 40);
        assertEquals(72, directory.row(3, 1, -2));
        assertEquals(136, directory.row(1, 3, 1, -2));
        assertEquals(1023, directory.mask(1, 3, 1, -2));
        assertFalse(directory.hasPrior(3, 1, -2));
        assertTrue(directory.hasPrior(1, 3, 1, -2));
        int row = CoarseTileDirectory.index(3, 1, -2) / CoarseAtlas.WIDTH;
        assertEquals(row, directory.takeDirtyRow());
        assertEquals(2 * CoarseTileDirectory.BLOCK_ROWS + row, directory.takeDirtyRow());
        assertEquals(3 * CoarseTileDirectory.BLOCK_ROWS + row, directory.takeDirtyRow());
        directory.clear(1, 3, 1, -2);
        assertEquals(-1, directory.mask(1, 3, 1, -2));
        assertEquals(511, directory.mask(3, 1, -2));
        assertThrows(IllegalArgumentException.class, () -> directory.row(2, 0, 0, 0));
    }

    @Test void anEntryHoldsItsTablesDetailBesideTheMask() {
        var directory = new CoarseTileDirectory(CoarseTileDirectory.ROWS + 64);
        directory.set(0, 3, -1, -2, 200, 1023, 1, 0, 0);
        assertEquals(1023, directory.mask(0, 3, -1, -2));
        assertEquals(1, directory.shift(0, 3, -1, -2));
        directory.prior(0, 3, -1, -2, 208, 511, 1, 5, 500);
        assertTrue(directory.hasPrior(0, 3, -1, -2));
        directory.set(0, 3, -1, -2, 216, 2047, 0, 0);
        assertEquals(2047, directory.mask(0, 3, -1, -2));
        assertEquals(0, directory.shift(0, 3, -1, -2));
        // A table is whole rows of 512 entries: the shift lies below them.
        assertThrows(IllegalArgumentException.class, () -> directory.set(0, 3, -1, -2, 200, 255, 1, 0, 0));
    }
}
