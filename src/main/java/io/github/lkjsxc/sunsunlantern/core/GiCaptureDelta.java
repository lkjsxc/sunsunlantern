package io.github.lkjsxc.sunsunlantern.core;

import java.util.Arrays;

/** Immutable capture comparison. Placed/held source lists are intentionally not
 * inputs: changes to source radiance alone cannot dirty a visibility link. */
public final class GiCaptureDelta {
    private GiCaptureDelta() {}

    public static void add(DirtyRegions dirty, int sx, int sy, int sz,
                           int[] priorCells, int[] priorTops, int[] cells, int[] tops) {
        if (priorCells == cells && priorTops == tops) return;
        if (priorCells == null || cells == null || !Arrays.equals(priorTops, tops)) {
            dirty.column(sx, sz);
        } else if (!Arrays.equals(priorCells, cells)) {
            dirty.section(sx, sy, sz);
        }
    }
}
