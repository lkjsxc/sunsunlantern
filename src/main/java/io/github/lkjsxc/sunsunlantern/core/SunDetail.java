package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;

/** Shading-only 3x3 visibility. All nonzero words are exact integers below 2048 in size in binary16.
 * A negative word holds its mask for good: it was traced for a face out of the ticket's Region (a shadow
 * through leaves), and the Region's fade does not apply to it. */
public final class SunDetail {
    public static final int MASK = 511, CENTER = 4, KEYS = 4, UNIFORM_BYTES = KEYS * 48;
    /** Camera block and inclusive receiver-cell radius fixed when the ticket is issued. */
    public record Region(int x, int y, int z, int radius) {}
    private SunDetail() {}

    public static int word(int mask, int key) {
        if (mask == 0 || mask == MASK || key < 0) return 0;
        if ((mask & ~MASK) != 0 || key >= KEYS) throw new IllegalArgumentException("invalid sun detail");
        return mask | key << 9;
    }

    /** A word whose mask stands wherever the face is: the Region does not fade it. */
    public static int word(int mask, int key, boolean unbounded) {
        int word = word(mask, key);
        return unbounded ? -word : word;
    }

    public static boolean unbounded(int word) { return word < 0; }
    /** The Region a word's lookup fades by: none for an unbounded word. */
    public static Region region(int word, Region region) { return word < 0 ? null : region; }
    public static int key(int word) { return Math.abs(word) >>> 9; }
    public static int center(int word) { return Math.abs(word) >>> CENTER & 1; }

    public static int sample(double u, double v) {
        return Math.clamp((int) Math.floor(u * 3), 0, 2) + 3 * Math.clamp((int) Math.floor(v * 3), 0, 2);
    }

    public static float difference(int word, int sample) {
        return word == 0 ? 0 : (Math.abs(word) >>> sample & 1) - center(word);
    }

    public static float meanDifference(int word) {
        return word == 0 ? 0 : Integer.bitCount(Math.abs(word) & MASK) / 9.0f - center(word);
    }

    /** Move a mask boundary toward the face edge as detail leaves the ticket's cube. */
    public static int sample(double u, double v, float weight) {
        if (weight <= 0) return CENTER;
        if (weight >= 1) return sample(u, v);
        double scale = (1 + 2.0 * weight) / 3;
        return sample(.5 + (u - .5) * scale, .5 + (v - .5) * scale);
    }

    /** The last two blocks pull the lookup toward the center; this never scales beam RGB. */
    public static float fade(Region region, double worldX, double worldY, double worldZ) {
        if (region == null) return 1;
        double distance = Math.max(Math.abs(worldX - region.x - .5),
            Math.max(Math.abs(worldY - region.y - .5), Math.abs(worldZ - region.z - .5)));
        return (float) Math.clamp((region.radius + .5 - distance) / 2, 0, 1);
    }

    /** Exact unit-face area mean; the face plane is the block boundary, not the ray offset. */
    public static float fadeMean(Region region, int x, int y, int z, int normal) {
        return region == null ? 1 : (float) faceIntegral(region, x, y, z, normal, 0, 1, 0, 1);
    }

    /** Area mean of the binary lookup correction. Only band faces use quadrature. */
    public static float meanDifference(int word, Region region, int x, int y, int z, int normal) {
        return word == 0 ? 0 : area(region(word, region), x, y, z, normal).difference(word);
    }

    // A fixed midpoint grid resolves the moved boundaries. The histogram is
    // independent of mask/Sun, so a trace can reuse it for every draw of a Region.
    static final int AREA_STEPS = 96;
    static final class Area {
        private static final Area INNER = new Area(new int[] {1, 1, 1, 1, 1, 1, 1, 1, 1}, 9);
        private static final Area OUTSIDE = new Area(new int[] {0, 0, 0, 0, 1, 0, 0, 0, 0}, 1);
        private final int[] counts;
        private final int total;
        private Area(int[] counts, int total) { this.counts = counts; this.total = total; }

        float difference(int word) {
            if (word == 0) return 0;
            int lit = 0, bits = Math.abs(word);
            for (int bit = 0; bit < 9; bit++) if ((bits & (1 << bit)) != 0) lit += counts[bit];
            return (float) lit / total - center(word);
        }
    }

    static Area area(Region region, int x, int y, int z, int normal) {
        if (region == null) return Area.INNER;
        // Mask tangents are XZ for Y faces, XY for Z faces, and YZ for X faces.
        int axis = normal >> 1;
        double xx = (double) x - region.x - .5, yy = (double) y - region.y - .5;
        double zz = (double) z - region.z - .5;
        double n = Math.abs((axis == 0 ? yy : axis == 1 ? zz : xx) + (normal & 1));
        double u = axis == 2 ? yy : xx, v = axis == 1 ? yy : zz;
        double outer = region.radius + .5, inner = outer - 2;
        double far = Math.max(n, Math.max(Math.max(Math.abs(u), Math.abs(u + 1)),
            Math.max(Math.abs(v), Math.abs(v + 1))));
        if (far <= inner) return Area.INNER;
        double near = Math.max(n, Math.max(Math.max(0, Math.max(u, -u - 1)),
            Math.max(0, Math.max(v, -v - 1))));
        if (near >= outer) return Area.OUTSIDE;

        int[] counts = new int[9];
        for (int j = 0; j < AREA_STEPS; j++) {
            double fv = (j + .5) / AREA_STEPS;
            double nv = Math.max(n, Math.abs(v + fv));
            for (int i = 0; i < AREA_STEPS; i++) {
                double fu = (i + .5) / AREA_STEPS;
                float weight = (float) Math.clamp((outer - Math.max(nv, Math.abs(u + fu))) * .5, 0, 1);
                counts[sample(fu, fv, weight)]++;
            }
        }
        return new Area(counts, AREA_STEPS * AREA_STEPS);
    }

    private static double faceIntegral(Region region, int x, int y, int z, int normal,
                                       double u0, double u1, double v0, double v1) {
        // Mask tangents are YZ for X faces, XZ for Y faces, and XY for Z faces.
        int axis = normal >> 1;
        double xx = (double) x - region.x - .5, yy = (double) y - region.y - .5;
        double zz = (double) z - region.z - .5;
        double n = Math.abs((axis == 0 ? yy : axis == 1 ? zz : xx) + (normal & 1));
        double u = axis == 2 ? yy : xx, v = axis == 1 ? yy : zz;
        u0 += u;
        u1 += u;
        v0 += v;
        v1 += v;
        double outer = region.radius + .5, inner = outer - 2;
        if (n >= outer) return 0;
        if (Math.max(n, Math.max(Math.max(Math.abs(u0), Math.abs(u1)),
            Math.max(Math.abs(v0), Math.abs(v1)))) <= inner) return (u1 - u0) * (v1 - v0);

        // Layer cake: fade = 1/2 integral[inner,outer] 1(distance < t) dt.
        // Clip the tangent rectangle to [-t,t]^2. Its area is quadratic between
        // the four absolute endpoint distances, so Simpson integration is exact.
        double total = 0, start = Math.max(inner, n);
        while (start < outer) {
            double end = nextBreak(start, outer, u0);
            end = nextBreak(start, end, u1);
            end = nextBreak(start, end, v0);
            end = nextBreak(start, end, v1);
            double middle = (start + end) / 2;
            total += (end - start) / 12 * (area(start, u0, u1, v0, v1)
                + 4 * area(middle, u0, u1, v0, v1) + area(end, u0, u1, v0, v1));
            start = end;
        }
        return total;
    }

    private static double nextBreak(double start, double end, double endpoint) {
        double boundary = Math.abs(endpoint);
        return boundary > start && boundary < end ? boundary : end;
    }

    private static double area(double radius, double u0, double u1, double v0, double v1) {
        return Math.max(0, Math.min(u1, radius) - Math.max(u0, -radius))
            * Math.max(0, Math.min(v1, radius) - Math.max(v0, -radius));
    }

    public static float beam(Sun sun, int normal, int channel) {
        if (sun == null) return 0;
        float cosine = (float) (VoxelTransport.DX[normal] * sun.x() + VoxelTransport.DY[normal] * sun.y()
            + VoxelTransport.DZ[normal] * sun.z());
        return Math.max(0, cosine) * sun.power() * (channel == 0 ? sun.red() : channel == 1 ? sun.green() : sun.blue());
    }
}
