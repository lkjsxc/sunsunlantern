package io.github.lkjsxc.sunsunlantern.core;

/** Guarantees for a single borrowed far-terrain stage. */
public final class FarOptics {
    public static final int FAR_COLOR = 1, FAR_DEPTH = 2, FAR_WATER_MASK = 4, FAR_WATER_SURFACE = 8,
        OPAQUE_SNAPSHOT = 16, COMPOSITE_ORDER = 32, FOG_REPLACEMENT = 64, FINAL_DEPTH = 128;
    public static final int HAZE = FAR_COLOR | FAR_DEPTH | COMPOSITE_ORDER | FOG_REPLACEMENT;
    public static final int WATER = FAR_COLOR | FAR_DEPTH | COMPOSITE_ORDER
        | FAR_WATER_MASK | FAR_WATER_SURFACE | OPAQUE_SNAPSHOT;

    /** Same optical contract in both enabled tiers; tier selects only solver detail. */
    public enum DiffuseTier { OFF, FAST, FULL }

    public static DiffuseTier tier(boolean feature, boolean requested, boolean full) {
        return !feature || !requested ? DiffuseTier.OFF : full ? DiffuseTier.FULL : DiffuseTier.FAST;
    }

    public static final float EDGE_BLOCKS = 3, FULL_RADIUS = 0.25f, FAR_RADIUS = 0.5f;

    private static double smooth(double start, double end, double value) {
        double t = Math.clamp((value - start) / (end - start), 0, 1);
        return t*t*(3-2*t);
    }

    public static double coverage(int size, double edge, double radius) {
        return smooth(0, EDGE_BLOCKS, edge) * (1 - smooth(size * FULL_RADIUS, size * FAR_RADIUS, radius));
    }

    public enum Alpha { UNKNOWN, STRAIGHT, PREMULTIPLIED }
    public enum DepthRange {
        ZERO_TO_ONE(1, 0), MINUS_ONE_TO_ONE(2, -1);
        public final float scale, bias;

        DepthRange(float scale, float bias) {
            this.scale = scale;
            this.bias = bias;
        }
    }

    public static boolean has(int available, int required) {
        return (available & required) == required;
    }

    public static boolean canHaze(int caps, Alpha alpha, boolean hasVolume) {
        return hasVolume && (alpha == Alpha.STRAIGHT || alpha == Alpha.PREMULTIPLIED) && has(caps, HAZE);
    }

    private FarOptics() {}
}
