package io.github.lkjsxc.sunsunlantern.core;

/**
 * Sun shadows of far terrain from its heights alone: for a square of cells holding the top of the
 * terrain in each, the height under which a point over a cell lies in the shadow of another cell.
 * One pass over the square for one Sun; a fragment then needs one comparison. It serves terrain that
 * has no solved tile, where the light is the open-sky model and only the beam needs an answer.
 *
 * <p>A cell with no terrain known casts nothing, and neither does anything past the square.
 */
public final class FarShadowField {
    /** The top of a cell nothing is known of, and the shadow height where nothing shades. */
    public static final float NONE = -1.0e6f;
    private static final float KNOWN = -1.0e5f;

    private FarShadowField() {}

    /**
     * @param tops the top of each cell in blocks, x + size * z, or {@link #NONE}
     * @param cell the side of a cell in blocks
     * @param sunX the direction to the Sun, x east, y up, z south
     * @param out the height in blocks under which each cell is shaded, or {@link #NONE} or lower
     */
    public static void shadow(float[] tops, int size, float cell, double sunX, double sunY, double sunZ, float[] out) {
        if (tops.length != size * size || out.length != tops.length) throw new IllegalArgumentException("field size");
        double flat = Math.hypot(sunX, sunZ);
        if (!(sunY > 1.0e-3) || flat < 1.0e-6) {
            // Overhead nothing shades another cell; at the horizon the beam has no power left.
            java.util.Arrays.fill(out, NONE);
            return;
        }
        boolean alongX = Math.abs(sunX) >= Math.abs(sunZ);
        double major = alongX ? sunX : sunZ, minor = alongX ? sunZ : sunX;
        int toward = major > 0 ? 1 : -1;
        // One cell toward the Sun along the major axis moves this far along the other.
        double side = minor / Math.abs(major);
        float drop = (float) (cell * Math.sqrt(1 + side * side) * sunY / flat);
        int shift = (int) Math.floor(side);
        float weight = (float) (side - shift);
        for (int step = 0; step < size; step++) {
            int a = toward > 0 ? size - 1 - step : step, from = a + toward;
            for (int b = 0; b < size; b++) {
                int at = alongX ? a + size * b : b + size * a;
                if (step == 0) { out[at] = NONE; continue; }
                int b0 = b + shift, b1 = b0 + 1;
                float first = caster(tops, out, size, alongX, from, b0);
                float second = weight > 0 ? caster(tops, out, size, alongX, from, b1) : first;
                float height = first + (second - first) * weight - drop;
                out[at] = height > KNOWN ? height : NONE;
            }
        }
    }

    /** What stands toward the Sun: the cell's own top or the shadow already lying over it. */
    private static float caster(float[] tops, float[] out, int size, boolean alongX, int a, int b) {
        if (b < 0 || b >= size) return NONE;
        int at = alongX ? a + size * b : b + size * a;
        return Math.max(tops[at], out[at]);
    }

    /** Whether a point at this height over the cell is in the Sun: one above the shadow height. */
    public static boolean lit(float[] shadow, int size, int x, int z, float y) {
        return y >= shadow[x + size * z];
    }
}
