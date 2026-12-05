package io.github.lkjsxc.sunsunlantern.core;

import java.util.Arrays;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;

/** The wrapped lattice is collision-free within the entire reachable domain, not
 * just within its receiver cells. Keep absolute stamps and discard stamps outside
 * a recentered domain; cached faces outside that domain are discarded separately. */
final class SectionDependencies {
    private final int side;
    private final long[] changed;
    private final int[] xs, ys, zs;
    private int minX, minY, minZ, maxX, maxY, maxZ;
    private long allChanged;

    SectionDependencies(Domain domain, int reach) {
        int width = domain.size() + 2 * (reach + 2);
        side = (width + 30) / 16;
        int count = side * side * side;
        changed = new long[count];
        xs = new int[count];
        ys = new int[count];
        zs = new int[count];
        bounds(domain, reach);
    }

    void bounds(Domain domain, int reach) {
        int pad = reach + 2;
        minX = (domain.x() - pad) >> 4;
        minY = (domain.y() - pad) >> 4;
        minZ = (domain.z() - pad) >> 4;
        maxX = (domain.x() + domain.size() - 1 + pad) >> 4;
        maxY = (domain.y() + domain.size() - 1 + pad) >> 4;
        maxZ = (domain.z() + domain.size() - 1 + pad) >> 4;
        for (int i = 0; i < changed.length; i++) {
            if (changed[i] != 0 && !contains(xs[i], ys[i], zs[i])) changed[i] = 0;
        }
    }

    private boolean contains(int x, int y, int z) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
    }

    private int index(int x, int y, int z) {
        return Math.floorMod(x, side) + side * (Math.floorMod(z, side) + side * Math.floorMod(y, side));
    }

    private void mark(int x, int y, int z, long epoch) {
        if (!contains(x, y, z)) return;
        int i = index(x, y, z);
        changed[i] = epoch;
        xs[i] = x;
        ys[i] = y;
        zs[i] = z;
    }

    void invalidate(DirtyRegions dirty, long epoch) {
        if (dirty.everything()) {
            allChanged = epoch;
            return;
        }
        for (var s : dirty.sections()) mark(s.x(), s.y(), s.z(), epoch);
        for (var c : dirty.columns()) {
            if (c.x() < minX || c.x() > maxX || c.z() < minZ || c.z() > maxZ) continue;
            for (int y = minY; y <= maxY; y++) mark(c.x(), y, c.z(), epoch);
        }
    }

    Mask mask() { return new Mask(this); }

    boolean valid(Mask mask, long epoch) {
        if (epoch < allChanged || epoch < 0) return false;
        for (int i = 0; i < mask.words.length; i++) {
            long bits = mask.words[i];
            while (bits != 0) {
                int bit = Long.numberOfTrailingZeros(bits);
                if (changed[64 * i + bit] > epoch) return false;
                bits &= bits - 1;
            }
        }
        return true;
    }

    long bufferBytes() { return (long) changed.length * (Long.BYTES + 3 * Integer.BYTES); }

    static final class Mask {
        private final SectionDependencies lattice;
        private final long[] words;
        private int lastX, lastY, lastZ;
        private boolean hasLast;

        Mask(SectionDependencies lattice) {
            this.lattice = lattice;
            words = new long[(lattice.changed.length + 63) / 64];
        }

        void clear() {
            Arrays.fill(words, 0);
            hasLast = false;
        }

        void visit(int x, int y, int z) {
            x >>= 4;
            y >>= 4;
            z >>= 4;
            if (hasLast && x == lastX && y == lastY && z == lastZ) return;
            hasLast = true;
            lastX = x;
            lastY = y;
            lastZ = z;
            int bit = lattice.index(x, y, z);
            words[bit >>> 6] |= 1L << (bit & 63);
        }

        long bufferBytes() { return 32L + 16 + words.length * Long.BYTES; }
    }
}
