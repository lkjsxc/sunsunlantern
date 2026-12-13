package io.github.lkjsxc.sunsunlantern.core;

import java.nio.IntBuffer;
import java.util.Objects;

/** One RGBA32UI texel. The oracle operates on exactly the coefficients the GPU will read.
 * Coefficients include the donor's diffuse reflectance, never the receiver's. */
public record SurfaceTransfer(TransferReference donor, Rgb coefficient, int flags) {
    public static final int BYTES = 16;

    /** Incident irradiance divided by pi, or a dimensionless linear RGB weight. */
    public record Rgb(double r, double g, double b) {
        public static final Rgb BLACK = new Rgb(0, 0, 0);

        public Rgb {
            if (!(r >= 0 && g >= 0 && b >= 0)
                || !Double.isFinite(r) || !Double.isFinite(g) || !Double.isFinite(b))
                throw new IllegalArgumentException("non-physical RGB");
        }

        public Rgb plus(Rgb other) { return new Rgb(r + other.r, g + other.g, b + other.b); }

        public Rgb times(double k) { return new Rgb(r * k, g * k, b * k); }

        public double max() { return Math.max(r, Math.max(g, b)); }

        double channel(int c) { return c == 0 ? r : c == 1 ? g : b; }
    }

    public SurfaceTransfer {
        Objects.requireNonNull(donor);
        if (coefficient.max() > 0.9 || (flags & ~65535) != 0)
            throw new IllegalArgumentException("invalid transport edge");
        coefficient = new Rgb(unpack(half(coefficient.r)), unpack(half(coefficient.g)), unpack(half(coefficient.b)));
    }

    // Round toward zero even when the intermediate conversion to float rounded upward.
    private static int half(double value) {
        if (value == 0) return 0;
        int bits = Float.floatToFloat16((float) value);
        return unpack(bits) > value ? bits - 1 : bits;
    }

    private static float unpack(int bits) { return Float.float16ToFloat((short) bits); }

    public void write(IntBuffer words) {
        donor.write(words);
        words.put(half(coefficient.r) | half(coefficient.g) << 16);
        words.put(half(coefficient.b) | flags << 16);
    }

    public static SurfaceTransfer read(IntBuffer words) {
        var donor = TransferReference.read(words);
        int rg = words.get(), bf = words.get();
        return new SurfaceTransfer(donor, new Rgb(unpack(rg), unpack(rg >>> 16), unpack(bf)), bf >>> 16);
    }

    /** Inverse-square attenuation with the same soft origin and finite support as VoxelTransport.Primary.
     * All distances, including for a coarse receiver, are physical blocks. */
    public static double pointWeight(double blocksSquared, double cosine, double reach) {
        if (!(reach > 0 && reach <= VoxelTransport.MAX_HELD_REACH) || !(blocksSquared >= 0)
            || !Double.isFinite(blocksSquared) || !(cosine >= -1 && cosine <= 1))
            throw new IllegalArgumentException("invalid point light");
        if (blocksSquared <= 0.0001 || blocksSquared >= reach * reach || cosine <= 0) return 0;
        double range = 1 - blocksSquared / (reach * reach);
        return cosine * range * range / (blocksSquared + 0.35);
    }
}
