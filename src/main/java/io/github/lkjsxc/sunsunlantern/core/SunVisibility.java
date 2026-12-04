package io.github.lkjsxc.sunsunlantern.core;

import java.util.Arrays;

/** Reuses the previous solve's fixed daylight rays. Owned by one world's lighting worker. */
public final class SunVisibility {
    private static final int RAYS_PER_BLOCK = 9; // Five on top and two on each east/west face.
    private static final int DISTANCE_BITS = 6; // Each axis travels at most SUN_RANGE + 1 cells.
    private static final int DISTANCE_MASK = (1 << DISTANCE_BITS) - 1;
    private static final short TRACED = 1 << (2 * DISTANCE_BITS);
    static final short VISIBLE = TRACED << 1;

    private VoxelVolume previous;
    private int previousX, previousY, previousZ;
    private int shiftX, shiftY, shiftZ;
    private short[][] saved = new short[0][];
    private short[][] pending = new short[0][];
    private boolean[] unchanged = new boolean[0];
    private int tracedRays;
    private int reusedRays;

    void begin(VoxelVolume terrain, int originX, int originY, int originZ) {
        shiftX = originX - previousX;
        shiftY = originY - previousY;
        shiftZ = originZ - previousZ;
        tracedRays = 0;
        reusedRays = 0;
        int rowSize = terrain.width * terrain.height * RAYS_PER_BLOCK;
        if (pending.length != terrain.depth || pending[0].length != rowSize) {
            pending = new short[terrain.depth][rowSize];
        }
        if (unchanged.length != terrain.depth) {
            unchanged = new boolean[terrain.depth];
        }
        for (int z = 0; z < terrain.depth; z++) {
            Arrays.fill(pending[z], (short) 0);
            unchanged[z] = previous != null && terrain.sameSunSlice(previous, shiftX, shiftY, z, z + shiftZ);
        }
    }

    void finish(VoxelVolume terrain, int originX, int originY, int originZ) {
        previous = terrain.copyOcclusion();
        previousX = originX;
        previousY = originY;
        previousZ = originZ;
        var old = saved;
        saved = pending;
        pending = old;
    }

    short ray(VoxelVolume terrain, int x, int y, int z, int slot,
              double surfaceX, double surfaceY, double surfaceZ, double dx, double dy) {
        short value = 0;
        int oldX = x + shiftX;
        int oldY = y + shiftY;
        if (unchanged[z] && oldX >= 0 && oldX < previous.width && oldY >= 0 && oldY < previous.height) {
            value = saved[z + shiftZ][(oldY * previous.width + oldX) * RAYS_PER_BLOCK + slot];
        }
        if ((value & TRACED) != 0 && sameCoverage(terrain, value, (int) Math.floor(surfaceX),
                (int) Math.floor(surfaceY), dx < 0)) {
            reusedRays++;
        } else {
            value = terrain.traceSunRay(surfaceX, surfaceY, surfaceZ, dx, dy);
            tracedRays++;
        }
        pending[z][(y * terrain.width + x) * RAYS_PER_BLOCK + slot] = value;
        return value;
    }

    private boolean sameCoverage(VoxelVolume terrain, short ray, int startX, int startY, boolean west) {
        int dx = ray & DISTANCE_MASK;
        int dy = (ray >> DISTANCE_BITS) & DISTANCE_MASK;
        int minX = west ? startX - dx : startX;
        int maxX = west ? startX : startX + dx;
        // Both snapshots include the horizon along the ray. Inside the voxel box the ray
        // also tests occupancy, so invalidate when a traversed cell changes coverage.
        return sameInterval(minX, maxX, terrain.width, previous.width, shiftX)
            && sameInterval(startY, startY + dy, terrain.height, previous.height, shiftY);
    }

    private static boolean sameInterval(int min, int max, int size, int oldSize, int shift) {
        return Math.max(min, 0) == Math.max(min, -shift)
            && Math.min(max, size - 1) == Math.min(max, oldSize - 1 - shift);
    }

    static short ray(int dx, int dy, boolean clear) {
        return (short) (TRACED | (clear ? VISIBLE : 0) | (dy << DISTANCE_BITS) | Math.abs(dx));
    }

    static boolean visible(short ray) {
        return (ray & VISIBLE) != 0;
    }

    public int tracedRays() {
        return tracedRays;
    }

    public int reusedRays() {
        return reusedRays;
    }
}
