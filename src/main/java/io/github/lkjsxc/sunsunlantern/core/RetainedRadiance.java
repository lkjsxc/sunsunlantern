package io.github.lkjsxc.sunsunlantern.core;

import java.nio.IntBuffer;
import java.util.Arrays;

/** Residency of exact world-space face samples retained after a solver recenter. */
public final class RetainedRadiance {
    public static final int WIDTH = 64, HEIGHT = 32, SPAN = 8;
    public static final int ROWS = WIDTH * HEIGHT, COLUMNS = WIDTH / SPAN;
    private final int[] tags = new int[4 * COLUMNS * ROWS];
    private int generation = 1;

    public static int row(int y, int z) {
        return (y & (HEIGHT - 1)) * WIDTH + (z & (WIDTH - 1));
    }

    public int generation() { return generation; }

    /** A geometry revocation has no per-frame scan except at generation wrap. */
    public boolean invalidate() {
        if (++generation <= 0xffff) return false;
        generation = 1;
        Arrays.fill(tags, 0);
        return true;
    }

    /** Replace the scanned cells of an aligned span; unlit exposed faces are valid.
     * Empty spans displace only matching world coordinates. */
    public boolean write(int x, int y, int z, int source, int scanned, int present) {
        int sectionX = x >> 3;
        int yTag = (y & 0xffff) | generation << 16;
        int at = 4 * (row(y, z) * COLUMNS + (sectionX & (COLUMNS - 1)));
        boolean same = (tags[at] >> 8) == sectionX && tags[at + 1] == yTag && tags[at + 2] == z;
        if (present == 0 && !same) return false;
        int previous = same ? tags[at] & 0xff : 0;
        int remaining = source == tags[at + 3] ? previous & ~scanned : 0;
        int combined = remaining | present;
        if (same && previous == combined && tags[at + 3] == source) return false;
        tags[at] = sectionX << 8 | combined;
        tags[at + 1] = yTag;
        tags[at + 2] = z;
        tags[at + 3] = source;
        return true;
    }

    public void copyRow(int row, IntBuffer output) {
        output.put(tags, row * COLUMNS * 4, COLUMNS * 4);
    }
}
