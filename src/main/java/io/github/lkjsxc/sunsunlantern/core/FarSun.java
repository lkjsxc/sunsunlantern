package io.github.lkjsxc.sunsunlantern.core;

/**
 * Where the Sun reaches over far terrain known only by its heights: a square of cells around the
 * camera with, for one Sun, the height under which each is shaded by other terrain
 * ({@link FarShadowField}). The solver follows the Sun's ray through captured blocks for
 * {@link VoxelTransport#SUN_REACH} blocks and asks here at the point where that ends, so a shadow
 * longer than the ray falls on near faces and tiles as it does on far terrain that shows no tile,
 * which reads the same heights.
 *
 * <p>Two of these are the same far terrain only when they are the same object; see
 * {@link #sameShade}.
 */
public final class FarSun {
    private final int cornerX, cornerZ, shift, size;
    private final float floor;
    private final float[] tops, shade;

    /**
     * @param cornerX the square's corner in cells of {@code 1 << shift} blocks
     * @param floor the world height the heights are measured from
     * @param tops the top of each cell, x + size * z, or {@link FarShadowField#NONE}
     * @param shade the height under which each cell is shaded, zero or less where nothing shades it
     */
    public FarSun(int cornerX, int cornerZ, int shift, int size, float floor, float[] tops, float[] shade) {
        if (tops.length != size * size || shade.length != tops.length) throw new IllegalArgumentException("field size");
        this.cornerX = cornerX; this.cornerZ = cornerZ; this.shift = shift; this.size = size;
        this.floor = floor; this.tops = tops; this.shade = shade;
    }

    public int cornerX() { return cornerX; }
    public int cornerZ() { return cornerZ; }
    public int shift() { return shift; }
    public int size() { return size; }
    public float floor() { return floor; }
    /** The shade heights. Not to be written. */
    public float[] shade() { return shade; }

    private float height(int x, int z) { return Math.max(0, shade[x + size * z]); }

    /**
     * Whether the Sun reaches a point, in blocks. Heights lie at cell centres and are read between
     * them; past the square nothing shades. A cell's top is the highest of its blocks, so lower
     * ground inside a cell is not in a neighbour's shade for that alone, and the point is lifted by
     * most of a cell, as the far terrain's own fragments are.
     */
    public boolean lit(double x, double y, double z) {
        double cell = 1 << shift;
        double ax = x / cell - cornerX - 0.5, az = z / cell - cornerZ - 0.5;
        int x0 = (int) Math.floor(ax), z0 = (int) Math.floor(az);
        if (x0 < 0 || z0 < 0 || x0 >= size - 1 || z0 >= size - 1) return true;
        double fx = ax - x0, fz = az - z0;
        double near = height(x0, z0) + (height(x0 + 1, z0) - height(x0, z0)) * fx;
        double far = height(x0, z0 + 1) + (height(x0 + 1, z0 + 1) - height(x0, z0 + 1)) * fx;
        return y - floor + 0.75 * cell >= near + (far - near) * fz;
    }

    /**
     * A shade height that darkens something: one above the top of the cell it lies over. Level ground
     * holds the shade of the cell beside it everywhere, a little under its own top, and that is no
     * shadow. Shade that reaches only the low ground of an uneven cell is missed here; a solve then
     * learns of it with the next Sun.
     */
    private float effective(int x, int z) {
        float height = shade[x + size * z];
        return height > 0 && height > tops[x + size * z] ? height : 0;
    }

    /** Whether anything within {@code radius} cells of a centre cell is shaded above its top. */
    public boolean shades(int centerX, int centerZ, int radius) {
        int x0 = Math.max(cornerX, centerX - radius), x1 = Math.min(cornerX + size - 1, centerX + radius);
        int z0 = Math.max(cornerZ, centerZ - radius), z1 = Math.min(cornerZ + size - 1, centerZ + radius);
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++)
            if (effective(x - cornerX, z - cornerZ) != 0) return true;
        return false;
    }

    /**
     * Whether {@code next} shades every cell within {@code radius} cells of a centre cell as this does,
     * to a sixteenth of a block, counting only shade that lies above the cell's top. Then a solve for this
     * stands for {@code next}, and moving the square or reading terrain that shades nothing in reach
     * makes no new Sun.
     */
    public boolean sameShade(FarSun next, int centerX, int centerZ, int radius) {
        if (next.shift != shift || next.floor != floor) return false;
        int x0 = Math.max(next.cornerX, centerX - radius), x1 = Math.min(next.cornerX + next.size - 1, centerX + radius);
        int z0 = Math.max(next.cornerZ, centerZ - radius), z1 = Math.min(next.cornerZ + next.size - 1, centerZ + radius);
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
            float wanted = next.effective(x - next.cornerX, z - next.cornerZ);
            int ox = x - cornerX, oz = z - cornerZ;
            float held = ox < 0 || oz < 0 || ox >= size || oz >= size ? 0 : effective(ox, oz);
            if (Math.round(wanted * 16) != Math.round(held * 16)) return false;
        }
        return true;
    }
}
