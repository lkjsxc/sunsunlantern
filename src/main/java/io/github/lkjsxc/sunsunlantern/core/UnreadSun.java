package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.util.BitSet;

/**
 * Receivers a solve cannot decide the Sun for. A capture taken while sections are still
 * arriving has holes, and a Sun ray that enters one reads as blocked, so the solve would
 * show shade on ground that is lit. The cells found here are left out of that solve's
 * publication. Blockers on the way to the hole are not looked at: a cell under a roof
 * is found too, and only waits one solve longer.
 */
public final class UnreadSun {
    @FunctionalInterface
    public interface Sections {
        /** A section the capture holds a place for and has not been given yet. */
        boolean unread(int sectionX, int sectionY, int sectionZ);
    }

    /** Cells are decided in cubes of this many blocks. */
    static final int GROUP = 4;
    // A face lies on its cell's boundary, its footprint reads the cells beside it, and a
    // step along the ray can cut a section's corner by less than this.
    private static final int PAD = 3, STEP = 4;

    private UnreadSun() {}

    /** @return the domain's cells, in y,z,x order, whose ray towards (dx, dy, dz) may enter an unread section */
    public static BitSet cells(Domain domain, double dx, double dy, double dz, Sections sections) {
        var cells = new BitSet();
        int size = domain.size();
        for (int gy = 0; gy < size; gy += GROUP) {
            for (int gz = 0; gz < size; gz += GROUP) {
                for (int gx = 0; gx < size; gx += GROUP) {
                    if (!crosses(domain.x() + gx, domain.y() + gy, domain.z() + gz, dx, dy, dz, sections)) continue;
                    for (int y = gy; y < Math.min(size, gy + GROUP); y++) {
                        for (int z = gz; z < Math.min(size, gz + GROUP); z++) {
                            int row = (y * size + z) * size;
                            cells.set(row + gx, row + Math.min(size, gx + GROUP));
                        }
                    }
                }
            }
        }
        return cells;
    }

    private static boolean crosses(int x, int y, int z, double dx, double dy, double dz, Sections sections) {
        for (int t = 0; t <= VoxelTransport.SUN_REACH + STEP; t += STEP) {
            int x0 = section(x - PAD + dx * t), x1 = section(x + GROUP + PAD + dx * t);
            int y0 = section(y - PAD + dy * t), y1 = section(y + GROUP + PAD + dy * t);
            int z0 = section(z - PAD + dz * t), z1 = section(z + GROUP + PAD + dz * t);
            for (int sy = y0; sy <= y1; sy++) {
                for (int sz = z0; sz <= z1; sz++) {
                    for (int sx = x0; sx <= x1; sx++) {
                        if (sections.unread(sx, sy, sz)) return true;
                    }
                }
            }
        }
        return false;
    }

    private static int section(double block) {
        return (int) Math.floor(block) >> 4;
    }
}
