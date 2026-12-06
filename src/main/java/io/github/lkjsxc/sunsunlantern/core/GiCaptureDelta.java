package io.github.lkjsxc.sunsunlantern.core;

import java.util.Arrays;

/** Immutable capture comparison. Placed/held source lists are intentionally not
 * inputs: changes to source radiance alone cannot dirty a visibility link. */
public final class GiCaptureDelta {
    private GiCaptureDelta() {}

    public static void add(DirtyRegions dirty, int sx, int sy, int sz,
                           int[] priorCells, int[] priorTops, int[] cells, int[] tops) {
        if (priorCells == cells && priorTops == tops) return;
        if (priorCells == null || cells == null || skyChanged(priorTops, tops, sy)) {
            dirty.column(sx, sz);
        } else if (!Arrays.equals(priorCells, cells)) {
            dirty.section(sx, sy, sz);
        }
    }

    private static boolean skyChanged(int[] before, int[] after, int sy) {
        if (before == after) return false;
        int floor = (sy << 4) - 1, ceiling = floor + 16;
        for (int i = 0; i < before.length; i++) {
            if (Math.clamp(before[i], floor, ceiling) != Math.clamp(after[i], floor, ceiling)) return true;
        }
        return false;
    }
}
