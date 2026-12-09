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

    /** A gap of more than this, and of more than twice what lies over it, has a floating thing over it. */
    private static final int FLOATING = 16;

    /**
     * The top of what stands on the ground in a column of solid spans. One height stands for the whole
     * column, as if it were solid under that height, so a platform in the air would shade the ground
     * between itself and its real shadow, hundreds of blocks at a low Sun. What floats is left out
     * and casts no far shadow: everything over a gap of more than {@link #FLOATING} blocks that is
     * also more than twice as high as all that lies over it, rooms and smaller gaps included. Leaves
     * over the ground, a house with its rooms and a hill over a cave stand; a thin roof over a deep
     * hall is taken for a floating thing, and the hill is then that much lower.
     *
     * @param spans bottom and top of each span, in any order; the array is sorted in place
     * @return the top, or {@link Integer#MIN_VALUE} for no span
     */
    public static int standingTop(int[] spans, int count) {
        if (count == 0) return Integer.MIN_VALUE;
        // By top, highest first: columns hold a handful of spans.
        for (int i = 1; i < count; i++) {
            int bottom = spans[2 * i], top = spans[2 * i + 1], j = i - 1;
            for (; j >= 0 && spans[2 * j + 1] < top; j--) { spans[2 * j + 2] = spans[2 * j]; spans[2 * j + 3] = spans[2 * j + 1]; }
            spans[2 * j + 2] = bottom; spans[2 * j + 3] = top;
        }
        int top = spans[1], bottom = spans[0];
        for (int i = 1; i < count; i++) {
            int gap = bottom - spans[2 * i + 1];
            if (gap > FLOATING && gap > 2 * (top - bottom)) { top = spans[2 * i + 1]; bottom = spans[2 * i]; }
            else bottom = Math.min(bottom, spans[2 * i]);
        }
        return top;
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
