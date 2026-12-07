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
    /** Directory rows at the top of the key texture, two RGBA32I texels per tile.
     * First block: first row, hash mask plus one (zero when absent), solved after
     * every edit in reach. Second block, the table this one is fading in from:
     * first row, hash mask plus one, fade start and fade length in milliseconds. */
    public static final int ROWS = 2 * BLOCK_ROWS;

    private final int[] entries = new int[ROWS * CoarseAtlas.WIDTH * 4];
    private final BitSet used, dirty = new BitSet(ROWS);
    private final int rows;

    /** @param rows texture height, directory included */
    public CoarseTileDirectory(int rows) {
        if (rows <= ROWS) throw new IllegalArgumentException("no rows for tiles");
        this.rows = rows;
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

    public void set(int tx, int ty, int tz, int row, int mask, boolean fresh) {
        write(index(tx, ty, tz), row, mask + 1, fresh ? 1 : 0, 0);
    }
    /** The table shown before, which the shader blends out over the fade. */
    public void prior(int tx, int ty, int tz, int row, int mask, int startMs, int durationMs) {
        if (durationMs <= 0) throw new IllegalArgumentException("fade length");
        write(TILES + index(tx, ty, tz), row, mask + 1, startMs, durationMs);
    }
    public void clearPrior(int tx, int ty, int tz) { write(TILES + index(tx, ty, tz), 0, 0, 0, 0); }
    public boolean hasPrior(int tx, int ty, int tz) { return entries[(TILES + index(tx, ty, tz)) * 4 + 1] != 0; }
    public void clear(int tx, int ty, int tz) {
        write(index(tx, ty, tz), 0, 0, 0, 0);
        clearPrior(tx, ty, tz);
    }
    /** An edit in reach: this table may no longer stand in for a face another table revoked. */
    public void stale(int tx, int ty, int tz) {
        int at = index(tx, ty, tz) * 4;
        if (entries[at + 1] != 0) write(index(tx, ty, tz), entries[at], entries[at + 1], 0, 0);
    }
    public int row(int tx, int ty, int tz) { return entries[index(tx, ty, tz) * 4]; }
    public int mask(int tx, int ty, int tz) { return entries[index(tx, ty, tz) * 4 + 1] - 1; }
    public boolean fresh(int tx, int ty, int tz) { return entries[index(tx, ty, tz) * 4 + 2] != 0; }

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
