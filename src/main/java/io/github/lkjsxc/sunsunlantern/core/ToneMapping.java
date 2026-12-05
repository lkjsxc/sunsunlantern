package io.github.lkjsxc.sunsunlantern.core;

/** Display-boundary operator. Never apply to irradiance, source power or bounce
 * caches. Preserve exposed linear RGB up to a peak of 0.8, then use a smooth
 * reciprocal shoulder with unit slope at the join and asymptote 1. A single
 * positive scale preserves chromaticity without compressing SDR midtones. */
public final class ToneMapping {
    private ToneMapping() {}

    private static float nonnegative(float value) {
        return Float.isFinite(value) && value > 0 ? value : 0;
    }

    private static double scale(float red, float green, float blue, float gain) {
        // Double intermediates avoid overflow even for arbitrary finite float input.
        double exposure = nonnegative(gain);
        double peak = Math.max(red, Math.max(green, blue));
        double x = exposure * peak;
        if (x <= 0.8) return exposure;
        return (1 - 0.04 / (x - 0.6)) / peak;
    }

    /** No allocation: caller owns a reusable three-component output buffer. */
    public static void mapLinear(float red, float green, float blue, float gain, float[] out, int offset) {
        red = nonnegative(red);
        green = nonnegative(green);
        blue = nonnegative(blue);
        double scale = scale(red, green, blue, gain);
        out[offset] = (float) (red * scale);
        out[offset + 1] = (float) (green * scale);
        out[offset + 2] = (float) (blue * scale);
    }

    /** The same piecewise sRGB OETF as gi_terrain.glsl (not a gamma approximation).
     * Nonnegative input is expected; non-finite/negative values become black. */
    public static float linearToSrgb(float linear) {
        linear = nonnegative(linear);
        return linear < 0.0031308f ? 12.92f * linear
            : (float) (1.055 * Math.pow(linear, 1.0 / 2.4) - 0.055);
    }

    public static float srgbToLinear(float srgb) {
        srgb = nonnegative(srgb);
        return srgb < 0.04045f ? srgb / 12.92f
            : (float) Math.pow((srgb + 0.055) / 1.055, 2.4);
    }

    public static void toDisplay(float red, float green, float blue, float gain, float[] out, int offset) {
        mapLinear(red, green, blue, gain, out, offset);
        out[offset] = linearToSrgb(out[offset]);
        out[offset + 1] = linearToSrgb(out[offset + 1]);
        out[offset + 2] = linearToSrgb(out[offset + 2]);
    }
}
