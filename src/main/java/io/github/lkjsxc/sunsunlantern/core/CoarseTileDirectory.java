package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ByteBuffer;
import java.util.BitSet;

/**
 * Rows of one shared world-face texture, lent to world-anchored tiles, and the
 * directory the shader reads to find a tile's rows. Each tile keeps its own
 * small hash table in consecutive rows, so replacing a tile writes only those
 * rows and never moves another tile's faces.
 */
public final class CoarseTileDirectory {
    /** A tile is a cube of four sections. */
    public static final int SECTIONS = 4, BLOCK_SHIFT = 6;
    /** Tiles are addressed modulo this window. Table keys are exact block
     * positions, so an aliased entry can only miss, never supply another place. */
    public static final int SPAN = 32, LEVELS = 16;
    private static final int TILES = SPAN * SPAN * LEVELS;
    /** Rows of one directory block. The second block starts this far below the first. */
    public static final int BLOCK_ROWS = TILES / CoarseAtlas.WIDTH;
    /** Tile sets: block detail, and the cells Distant Horizons merges past it (2 blocks on a side). A level's
     * tiles are cubes of four sections of its own cells and its table keys are cell positions. */
    public static final int DETAIL_LEVELS = 2;
    /** Directory rows at the top of the key texture, two blocks per level, the first level's first.
     * First block: first row, hash mask plus one (zero when absent), and the start and length in milliseconds of the
     * fade in which the tile first replaced the mesh's own light (length zero: none). Second block, the table this
     * one is fading in from: first row, hash mask plus one, fade start and fade length in milliseconds. */
    public static final int ROWS = 2 * DETAIL_LEVELS * BLOCK_ROWS;

    private final int[] entries = new int[ROWS * CoarseAtlas.WIDTH * 4];
    private final BitSet used, dirty = new BitSet(ROWS);
    private final int rows, pageRows;

    /** @param rows texture height, directory included */
    public CoarseTileDirectory(int rows) { this(rows, rows); }

    /**
     * @param rows rows of every page together, directory included
     * @param pageRows texture height: the rows continue in pages side by side, and no table crosses from one to the next
     */
    public CoarseTileDirectory(int rows, int pageRows) {
        if (rows <= ROWS || pageRows <= ROWS || pageRows > rows) throw new IllegalArgumentException("no rows for tiles");
        this.rows = rows; this.pageRows = pageRows;
        used = new BitSet(rows);
        used.set(0, ROWS);
        dirty.set(0, ROWS);
    }

    public static int index(int tx, int ty, int tz) {
        return (tx & SPAN - 1) + SPAN * ((tz & SPAN - 1) + SPAN * (ty & LEVELS - 1));
    }

    /** Tile atlases have power-of-two heights; aligned placement keeps freed runs reusable.
     * @return the first row, or -1 when no aligned run is free */
    public int allocate(int count) {
        if (count <= 0 || Integer.bitCount(count) != 1) throw new IllegalArgumentException("row count");
        for (int row = Math.ceilDiv(ROWS, count) * count; row + count <= rows; row += count) {
            if (row / pageRows != (row + count - 1) / pageRows) continue;
            int taken = used.nextSetBit(row);
            if (taken < 0 || taken >= row + count) {
                used.set(row, row + count);
                return row;
            }
        }
        return -1;
    }

    public void free(int row, int count) {
        if (row < ROWS || row + count > rows) throw new IllegalArgumentException("not tile rows");
        used.clear(row, row + count);
    }

    public int usedRows() { return used.cardinality() - ROWS; }
    public int rows() { return rows; }
    public int pageRows() { return pageRows; }
    /** Rows no table holds. Tables are aligned to their height, so a run this long may still not be free. */
    public int freeRows() { return rows - used.cardinality(); }

    /** @param appearMs length of the fade from the mesh's own light that began at {@code appearStartMs}, or zero */
    public void set(int tx, int ty, int tz, int row, int mask, int appearStartMs, int appearMs) {
        set(0, tx, ty, tz, row, mask, appearStartMs, appearMs);
    }
    public void set(int level, int tx, int ty, int tz, int row, int mask, int appearStartMs, int appearMs) {
        if (appearMs < 0) throw new IllegalArgumentException("fade length");
        write(current(level, tx, ty, tz), row, mask + 1, appearStartMs, appearMs);
    }
    /** The table shown before, which the shader blends out over the fade. */
    public void prior(int tx, int ty, int tz, int row, int mask, int startMs, int durationMs) {
        prior(0, tx, ty, tz, row, mask, startMs, durationMs);
    }
    public void prior(int level, int tx, int ty, int tz, int row, int mask, int startMs, int durationMs) {
        if (durationMs <= 0) throw new IllegalArgumentException("fade length");
        write(current(level, tx, ty, tz) + TILES, row, mask + 1, startMs, durationMs);
    }
    public void clearPrior(int tx, int ty, int tz) { clearPrior(0, tx, ty, tz); }
    public void clearPrior(int level, int tx, int ty, int tz) { write(current(level, tx, ty, tz) + TILES, 0, 0, 0, 0); }
    public boolean hasPrior(int tx, int ty, int tz) { return hasPrior(0, tx, ty, tz); }
    public boolean hasPrior(int level, int tx, int ty, int tz) {
        return entries[(current(level, tx, ty, tz) + TILES) * 4 + 1] != 0;
    }
    public void clear(int tx, int ty, int tz) { clear(0, tx, ty, tz); }
    public void clear(int level, int tx, int ty, int tz) {
        write(current(level, tx, ty, tz), 0, 0, 0, 0);
        clearPrior(level, tx, ty, tz);
    }
    public int row(int tx, int ty, int tz) { return row(0, tx, ty, tz); }
    public int row(int level, int tx, int ty, int tz) { return entries[current(level, tx, ty, tz) * 4]; }
    public int mask(int tx, int ty, int tz) { return mask(0, tx, ty, tz); }
    public int mask(int level, int tx, int ty, int tz) { return entries[current(level, tx, ty, tz) * 4 + 1] - 1; }

    private static int current(int level, int tx, int ty, int tz) {
        if (level < 0 || level >= DETAIL_LEVELS) throw new IllegalArgumentException("detail level");
        return 2 * level * TILES + index(tx, ty, tz);
    }

    private void write(int index, int row, int maskPlusOne, int third, int fourth) {
        int at = index * 4;
        if (entries[at] == row && entries[at + 1] == maskPlusOne && entries[at + 2] == third
            && entries[at + 3] == fourth) return;
        entries[at] = row; entries[at + 1] = maskPlusOne; entries[at + 2] = third; entries[at + 3] = fourth;
        dirty.set(index / CoarseAtlas.WIDTH);
    }

    /** @return a directory row to upload, or -1. The row is clean once returned. */
    public int takeDirtyRow() {
        int row = dirty.nextSetBit(0);
        if (row >= 0) dirty.clear(row);
        return row;
    }

    public void row(ByteBuffer target, int row) {
        target.asIntBuffer().put(entries, row * CoarseAtlas.WIDTH * 4, CoarseAtlas.WIDTH * 4);
        target.limit(CoarseAtlas.WIDTH * 16);
    }
}
