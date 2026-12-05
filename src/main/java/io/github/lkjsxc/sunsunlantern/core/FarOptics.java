package io.github.lkjsxc.sunsunlantern.core;

/** Guarantees for a single borrowed far-terrain stage. */
public final class FarOptics {
    public static final int FAR_COLOR = 1, FAR_DEPTH = 2, FAR_WATER_MASK = 4, FAR_WATER_SURFACE = 8,
        OPAQUE_SNAPSHOT = 16, COMPOSITE_ORDER = 32, FOG_REPLACEMENT = 64, FINAL_DEPTH = 128;
    public static final int HAZE = FAR_COLOR | FAR_DEPTH | COMPOSITE_ORDER | FOG_REPLACEMENT;
    public static final int WATER = FAR_COLOR | FAR_DEPTH | COMPOSITE_ORDER
        | FAR_WATER_MASK | FAR_WATER_SURFACE | OPAQUE_SNAPSHOT;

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
