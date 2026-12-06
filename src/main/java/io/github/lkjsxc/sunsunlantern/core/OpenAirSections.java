package io.github.lkjsxc.sunsunlantern.core;

import java.util.function.IntBinaryOperator;

/** Copies immutable section references into a scene, resolving uncaptured open air from a live column. */
public final class OpenAirSections {
    private OpenAirSections() {}

    public interface Source<T> {
        T capturedSection(int x, int y, int z);

        /** Lowest section above every non-air block, or Integer.MAX_VALUE for an unloaded column. */
        int firstOpenSection(int x, int z);
    }

    public static <T> void copyColumn(Source<T> source, int x, int y, int z, int height, int minY, int maxY,
                                      T openAir, T[] target, int offset, int stride) {
        boolean queried = false;
        int firstOpen = Integer.MAX_VALUE;
        for (int dy = 0; dy < height; dy++) {
            int sy = y + dy;
            T section = null;
            if (sy >= minY && sy <= maxY) {
                section = source.capturedSection(x, sy, z);
                if (section == null) {
                    if (!queried) {
                        firstOpen = source.firstOpenSection(x, z);
                        queried = true;
                    }
                    if (sy >= firstOpen) section = openAir;
                }
            }
            target[offset + dy * stride] = section;
        }
    }

    /** The native occupancy ceiling covers emitters. The independently supplied heightmap must also allow sky. */
    public static int firstOpen(int firstAboveBlocks, int limit, IntBinaryOperator motionBlockingTop) {
        int first = firstAboveBlocks;
        for (int z = 0; z < 16 && first < limit; z++) {
            for (int x = 0; x < 16; x++) {
                first = Math.max(first, (motionBlockingTop.applyAsInt(x, z) >> 4) + 1);
            }
        }
        return first;
    }

    /** A captured empty section has open sky at every voxel only if all tops precede its floor. */
    public static boolean entirelyAbove(int sectionY, int[] motionBlockingTops) {
        int floor = sectionY << 4;
        for (int top : motionBlockingTops) {
            if (top >= floor) return false;
        }
        return true;
    }
}
