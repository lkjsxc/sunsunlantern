package io.github.lkjsxc.sunsunlantern.core;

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
        java.util.Arrays.fill(highestBlocks, Integer.MAX_VALUE);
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

    boolean clearRay(double x, double y, double z, double dx, double dy, double dz, boolean sunlight) {
        int cellX = (int) Math.floor(x);
        int cellY = (int) Math.floor(y);
        int cellZ = (int) Math.floor(z);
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
                return !sunlight || aboveTerrain(cellX, cellY, cellZ);
            }

            // A ray on a shared voxel edge touches both lateral neighbours.
            boolean crossX = Math.abs(nextX - next) < 1e-9;
            boolean crossY = Math.abs(nextY - next) < 1e-9;
            boolean crossZ = Math.abs(nextZ - next) < 1e-9;
            if ((crossX && (crossY || crossZ) && !open(cellX + stepX, cellY, cellZ, sunlight))
                || (crossY && (crossX || crossZ) && !open(cellX, cellY + stepY, cellZ, sunlight))
                || (crossZ && (crossX || crossY) && !open(cellX, cellY, cellZ + stepZ, sunlight))) {
                return false;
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
        return false;
    }

    private boolean open(int x, int y, int z, boolean sunlight) {
        byte voxel = get(x, y, z);
        return voxel == AIR || (sunlight && voxel == UNKNOWN && aboveTerrain(x, y, z));
    }
}
