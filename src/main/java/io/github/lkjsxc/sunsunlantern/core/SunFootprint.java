package io.github.lkjsxc.sunsunlantern.core;

import java.util.Arrays;
import java.util.List;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransport.*;

/** Tests whether translating a center ray anywhere within the face can change
 * its result. At any ray parameter a translated point is in the same normal
 * slab and at most one cell away along either tangent. If every visited cell
 * has uniform optical occupancy on that footprint, all lanes see the same
 * sequence of air and blockers. A uniformly unknown exit also certifies a lit
 * center: each lane reaches sky or retains that center bit without a full-cube hit. */
final class SunFootprint implements Scene {
    private Scene scene;
    private int axis;
    boolean uniform;
    /** A visited cell is leaves (or another partial block) or has one beside it: lanes across the face may
     * find their own gaps. */
    boolean leaves;
    // Bits of a cell's byte above the three axes' pairs: its neighbourhood was searched for leaves, and held some.
    private static final int LEAF_TESTED = 1 << 6, LEAF_NEAR = 1 << 7;

    // A direct-mapped cache per worker. Each byte holds the three axis results
    // for one cell. Section tags make collisions and world translations exact.
    private static final class Section {
        int x, y, z;
        final byte[] tests = new byte[4096];
    }
    private final Section[] sections = new Section[64];
    private int lastX, lastY, lastZ;
    private Section last;

    void bind(Scene next, boolean sameGeometry) {
        if (!sameGeometry) reset();
        scene = next;
    }

    private void reset() {
        Arrays.fill(sections, null);
        last = null;
    }

    void begin(Scene next, int normal) {
        if (scene != next) reset();
        scene = next;
        axis = normal >> 1;
        uniform = true;
        leaves = false;
    }

    @Override public int cell(int x, int y, int z) {
        int value = scene.cell(x, y, z);
        if (!leaves) leaves = partial(value) || leavesBeside(x, y, z);
        if (!uniform) return value;
        // Each lane finds its own gaps through leaves.
        uniform = !partial(value) && !VoxelTransport.shaped(value) && uniformCell(x, y, z, value);
        return value;
    }

    private Section section(int x, int y, int z) {
        int sx = x >> 4, sy = y >> 4, sz = z >> 4;
        if (last == null || sx != lastX || sy != lastY || sz != lastZ) {
            int slot = ((sy & 3) << 4) | ((sz & 3) << 2) | (sx & 3);
            Section s = sections[slot];
            if (s == null) sections[slot] = s = new Section();
            else if (s.x != sx || s.y != sy || s.z != sz) Arrays.fill(s.tests, (byte) 0);
            s.x = sx;
            s.y = sy;
            s.z = sz;
            last = s;
            lastX = sx;
            lastY = sy;
            lastZ = sz;
        }
        return last;
    }

    /** Whether leaves or another partial block stand in the block's 3 by 3 by 3 neighbourhood. */
    private boolean leavesBeside(int x, int y, int z) {
        Section section = section(x, y, z);
        int at = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        int bits = section.tests[at];
        if ((bits & LEAF_TESTED) == 0) {
            boolean found = false;
            for (int dx = -1; dx <= 1 && !found; dx++) for (int dy = -1; dy <= 1 && !found; dy++)
                for (int dz = -1; dz <= 1 && !found; dz++) found = partial(scene.cell(x + dx, y + dy, z + dz));
            bits |= LEAF_TESTED | (found ? LEAF_NEAR : 0);
            section.tests[at] = (byte) bits;
        }
        return (bits & LEAF_NEAR) != 0;
    }

    private boolean uniformCell(int x, int y, int z, int material) {
        section(x, y, z);
        int at = ((y & 15) << 8) | ((z & 15) << 4) | (x & 15);
        int tested = 1 << (2 * axis), same = tested << 1;
        int bits = last.tests[at];
        if ((bits & tested) == 0) {
            if (neighborsAgree(x, y, z, material)) bits |= same;
            bits |= tested;
            last.tests[at] = (byte) bits;
        }
        return (bits & same) != 0;
    }

    private boolean neighborsAgree(int x, int y, int z, int material) {
        for (int u = -1; u <= 1; u++) for (int v = -1; v <= 1; v++) {
            if (u == 0 && v == 0) continue;
            int xx = x + (axis == 2 ? 0 : u);
            int yy = y + (axis == 0 ? 0 : axis == 1 ? v : u);
            int zz = z + (axis == 1 ? 0 : v);
            int neighbor = scene.cell(xx, yy, zz);
            // Unknown is its own optical class. A mixed capture boundary must
            // still trace lanes; known solids may hide an off-center blocker.
            if ((neighbor == UNKNOWN) != (material == UNKNOWN)
                || (neighbor == AIR) != (material == AIR)) return false;
        }
        return true;
    }

    @Override public boolean openSky(int x, int y, int z) {
        boolean open = scene.openSky(x, y, z);
        if (uniform) for (int u = -1; u <= 1; u++) for (int v = -1; v <= 1; v++) {
            if (u == 0 && v == 0) continue;
            int xx = x + (axis == 2 ? 0 : u);
            int yy = y + (axis == 0 ? 0 : axis == 1 ? v : u);
            int zz = z + (axis == 1 ? 0 : v);
            if (scene.cell(xx, yy, zz) == UNKNOWN || scene.openSky(xx, yy, zz) != open) {
                uniform = false;
                return open;
            }
        }
        return open;
    }

    /** The capture's own edge rule. The footprint is uniform there only if the
     * neighbouring columns are known and as open as this one. */
    @Override public boolean openSkyEdge(int x, int y, int z, int nextX, int nextZ) {
        openSky(x, y, z);
        return scene.openSkyEdge(x, y, z, nextX, nextZ);
    }

    @Override public List<Emitter> emitters(int x, int y, int z) { return scene.emitters(x, y, z); }

    long bufferBytes() {
        long bytes = 320;
        for (Section s : sections) if (s != null) bytes += 4144;
        return bytes;
    }
}
