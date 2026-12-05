package io.github.lkjsxc.sunsunlantern.core;

/** The wrapped version lattice is collision-free within the entire reachable
 * domain, not just its receiver cells. Each face stores one local 64-bit mask:
 * even Full's 18-block rays (with the face offset and conservative edge probes)
 * can touch at most four sections along any axis. */
final class SectionDependencies {
    private final int side, localSide, pad;
    private final long[] changed;
    private final int[] xs, ys, zs;
    private int minX, minY, minZ, maxX, maxY, maxZ;
    private long allChanged, latestChanged;

    SectionDependencies(VoxelTransport.Domain domain, int reach) {
        pad = reach + 2;
        side = (domain.size() + 2 * pad + 30) / 16;
        localSide = (1 + 2 * pad + 30) / 16;
        if (localSide > 4) throw new IllegalArgumentException("visibility reach exceeds section mask");
        int count = side * side * side;
        changed = new long[count];
        xs = new int[count];
        ys = new int[count];
        zs = new int[count];
        bounds(domain);
    }

    void bounds(VoxelTransport.Domain domain) {
        minX = (domain.x() - pad) >> 4;
        minY = (domain.y() - pad) >> 4;
        minZ = (domain.z() - pad) >> 4;
        maxX = (domain.x() + domain.size() - 1 + pad) >> 4;
        maxY = (domain.y() + domain.size() - 1 + pad) >> 4;
        maxZ = (domain.z() + domain.size() - 1 + pad) >> 4;
        // A retained face's entire reachable mask lies within both domains.
        // Departing faces are removed before these absolute stamps are pruned.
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
        latestChanged = epoch;
    }

    void invalidate(DirtyRegions dirty, long epoch) {
        if (dirty.everything()) {
            allChanged = latestChanged = epoch;
            return;
        }
        for (var s : dirty.sections()) mark(s.x(), s.y(), s.z(), epoch);
        for (var c : dirty.columns()) {
            if (c.x() < minX || c.x() > maxX || c.z() < minZ || c.z() > maxZ) continue;
            for (int y = minY; y <= maxY; y++) mark(c.x(), y, c.z(), epoch);
        }
    }

    Recorder recorder() { return new Recorder(localSide, pad); }

    boolean valid(long bits, int x, int y, int z, long epoch) {
        if (epoch < allChanged || epoch < 0) return false;
        if (epoch >= latestChanged) return true;
        int ox = (x - pad) >> 4, oy = (y - pad) >> 4, oz = (z - pad) >> 4;
        while (bits != 0) {
            int bit = Long.numberOfTrailingZeros(bits);
            int sx = ox + bit % localSide;
            int sz = oz + bit / localSide % localSide;
            int sy = oy + bit / (localSide * localSide);
            if (changed[index(sx, sy, sz)] > epoch) return false;
            bits &= bits - 1;
        }
        return true;
    }

    long bufferBytes() { return 64L + (long) changed.length * (Long.BYTES + 3 * Integer.BYTES); }

    /** One worker scratch recorder, reused across all face ray batches. */
    static final class Recorder {
        private final int side, pad;
        private int minX, minY, minZ, lastX, lastY, lastZ;
        private boolean hasLast;
        private long bits;

        Recorder(int side, int pad) {
            this.side = side;
            this.pad = pad;
        }

        void begin(int x, int y, int z, long previousBits) {
            minX = (x - pad) >> 4;
            minY = (y - pad) >> 4;
            minZ = (z - pad) >> 4;
            bits = previousBits;
            hasLast = false;
        }

        void visit(int x, int y, int z) {
            x = (x >> 4) - minX;
            y = (y >> 4) - minY;
            z = (z >> 4) - minZ;
            if (hasLast && x == lastX && y == lastY && z == lastZ) return;
            if (x < 0 || x >= side || y < 0 || y >= side || z < 0 || z >= side) {
                throw new IllegalStateException("ray escaped face dependency bounds");
            }
            hasLast = true;
            lastX = x;
            lastY = y;
            lastZ = z;
            bits |= 1L << (x + side * (z + side * y));
        }

        long bits() { return bits; }
    }
}
