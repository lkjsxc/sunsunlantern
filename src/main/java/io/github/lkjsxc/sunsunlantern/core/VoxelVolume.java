package io.github.lkjsxc.sunsunlantern.core;

import java.util.Arrays;

/** Local terrain occupancy with a wider, per-column horizon for sun rays. */
public final class VoxelVolume {
    public static final byte UNKNOWN = 0;
    public static final byte AIR = 1;
    public static final byte OPAQUE = 2;
    public static final byte OBSTACLE = 3;
    public static final int SUN_RANGE = 36;

    final int width;
    final int height;
    final int depth;
    private final byte[] voxels;
    private final int[] reflectance;
    private final int[] highestBlocks;

    public VoxelVolume(int width, int height, int depth) {
        this(width, height, depth, false);
    }

    public VoxelVolume(int width, int height, int depth, boolean colored) {
        this.width = width;
        this.height = height;
        this.depth = depth;
        voxels = new byte[width * height * depth];
        reflectance = colored ? new int[voxels.length] : null;
        highestBlocks = new int[(width + 2 * SUN_RANGE) * depth];
        Arrays.fill(highestBlocks, Integer.MAX_VALUE);
    }

    VoxelVolume copyOcclusion() {
        var copy = new VoxelVolume(width, height, depth);
        System.arraycopy(voxels, 0, copy.voxels, 0, voxels.length);
        System.arraycopy(highestBlocks, 0, copy.highestBlocks, 0, highestBlocks.length);
        return copy;
    }

    /** Compare the shared world-space part of an east-west slice, including its horizon. */
    boolean sameSunSlice(VoxelVolume previous, int xShift, int yShift, int z, int previousZ) {
        int firstX = Math.max(0, -xShift);
        int endX = Math.min(width, previous.width - xShift);
        int firstY = Math.max(0, -yShift);
        int endY = Math.min(height, previous.height - yShift);
        if (firstX >= endX || firstY >= endY || previousZ < 0 || previousZ >= previous.depth) {
            return false;
        }
        for (int x = firstX - SUN_RANGE; x < endX + SUN_RANGE; x++) {
            int top = highestBlocks[horizonIndex(x, z)];
            int oldTop = previous.highestBlocks[previous.horizonIndex(x + xShift, previousZ)];
            if ((top == Integer.MAX_VALUE || oldTop == Integer.MAX_VALUE) ? top != oldTop
                : (long) top + yShift != oldTop) {
                return false;
            }
        }
        for (int y = firstY; y < endY; y++) {
            int row = index(firstX, y, z);
            int oldRow = previous.index(firstX + xShift, y + yShift, previousZ);
            int length = endX - firstX;
            if (Arrays.mismatch(voxels, row, row + length, previous.voxels, oldRow, oldRow + length) >= 0) {
                return false;
            }
        }
        return true;
    }

    public void set(int x, int y, int z, byte voxel) {
        voxels[index(x, y, z)] = voxel;
    }

    /** Store an sRGB material color. Zero supplies the neutral fallback. */
    public void setReflectance(int x, int y, int z, int argb) {
        reflectance[index(x, y, z)] = argb;
    }

    int reflectance(int x, int y, int z) {
        return reflectance == null ? 0 : reflectance[index(x, y, z)];
    }

    public void setHighestBlock(int x, int z, int y) {
        highestBlocks[horizonIndex(x, z)] = y;
    }

    int index(int x, int y, int z) {
        return (y * depth + z) * width + x;
    }

    byte get(int x, int y, int z) {
        return x >= 0 && x < width && y >= 0 && y < height && z >= 0 && z < depth
            ? voxels[index(x, y, z)] : UNKNOWN;
    }

    boolean aboveTerrain(int x, int y, int z) {
        return x >= -SUN_RANGE && x < width + SUN_RANGE && z >= 0 && z < depth
            && y > highestBlocks[horizonIndex(x, z)];
    }

    private int horizonIndex(int x, int z) {
        return z * (width + 2 * SUN_RANGE) + x + SUN_RANGE;
    }

    boolean clearRay(double x, double y, double z, double dx, double dy, double dz) {
        return SunVisibility.visible(traceRay(x, y, z, dx, dy, dz, false));
    }

    short traceSunRay(double x, double y, double z, double dx, double dy) {
        return traceRay(x, y, z, dx, dy, 0, true);
    }

    private short traceRay(double x, double y, double z, double dx, double dy, double dz, boolean sunlight) {
        int cellX = (int) Math.floor(x);
        int cellY = (int) Math.floor(y);
        int cellZ = (int) Math.floor(z);
        int startX = cellX;
        int startY = cellY;
        int stepX = dx >= 0 ? 1 : -1;
        int stepY = dy >= 0 ? 1 : -1;
        int stepZ = dz >= 0 ? 1 : -1;
        double strideX = dx == 0 ? Double.POSITIVE_INFINITY : 1 / Math.abs(dx);
        double strideY = dy == 0 ? Double.POSITIVE_INFINITY : 1 / Math.abs(dy);
        double strideZ = dz == 0 ? Double.POSITIVE_INFINITY : 1 / Math.abs(dz);
        double nextX = dx == 0 ? strideX : (stepX > 0 ? cellX + 1 - x : x - cellX) * strideX;
        double nextY = dy == 0 ? strideY : (stepY > 0 ? cellY + 1 - y : y - cellY) * strideY;
        double nextZ = dz == 0 ? strideZ : (stepZ > 0 ? cellZ + 1 - z : z - cellZ) * strideZ;

        while (open(cellX, cellY, cellZ, sunlight)) {
            double next = Math.min(nextX, Math.min(nextY, nextZ));
            if (next >= 1) {
                return sunlight ? SunVisibility.ray(cellX - startX, cellY - startY,
                    aboveTerrain(cellX, cellY, cellZ)) : SunVisibility.VISIBLE;
            }

            // A ray on a shared voxel edge touches both lateral neighbours.
            boolean crossX = Math.abs(nextX - next) < 1e-9;
            boolean crossY = Math.abs(nextY - next) < 1e-9;
            boolean crossZ = Math.abs(nextZ - next) < 1e-9;
            if ((crossX && (crossY || crossZ) && !open(cellX + stepX, cellY, cellZ, sunlight))
                || (crossY && (crossX || crossZ) && !open(cellX, cellY + stepY, cellZ, sunlight))
                || (crossZ && (crossX || crossY) && !open(cellX, cellY, cellZ + stepZ, sunlight))) {
                // Include both side cells tested at a shared edge in the recorded footprint.
                return sunlight ? SunVisibility.ray(cellX - startX + (crossX ? stepX : 0),
                    cellY - startY + (crossY ? stepY : 0), false) : 0;
            }
            if (crossX) {
                cellX += stepX;
                nextX += strideX;
            }
            if (crossY) {
                cellY += stepY;
                nextY += strideY;
            }
            if (crossZ) {
                cellZ += stepZ;
                nextZ += strideZ;
            }
        }
        return sunlight ? SunVisibility.ray(cellX - startX, cellY - startY, false) : 0;
    }

    private boolean open(int x, int y, int z, boolean sunlight) {
        byte voxel = get(x, y, z);
        return voxel == AIR || (sunlight && voxel == UNKNOWN && aboveTerrain(x, y, z));
    }
}
