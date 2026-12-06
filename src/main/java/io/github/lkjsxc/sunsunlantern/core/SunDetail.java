package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;

/** Shading-only 3x3 visibility. All nonzero words are exact integers below 2048 in binary16. */
public final class SunDetail {
    public static final int MASK = 511, CENTER = 4, KEYS = 4, UNIFORM_BYTES = KEYS * 32;
    private SunDetail() {}

    public static int word(int mask, int key) {
        if (mask == 0 || mask == MASK || key < 0) return 0;
        if ((mask & ~MASK) != 0 || key >= KEYS) throw new IllegalArgumentException("invalid sun detail");
        return mask | key << 9;
    }

    public static int key(int word) { return word >>> 9; }
    public static int center(int word) { return word >>> CENTER & 1; }

    public static int sample(double u, double v) {
        return Math.clamp((int) Math.floor(u * 3), 0, 2) + 3 * Math.clamp((int) Math.floor(v * 3), 0, 2);
    }

    public static float difference(int word, int sample) {
        return word == 0 ? 0 : (word >>> sample & 1) - center(word);
    }

    public static float meanDifference(int word) {
        return word == 0 ? 0 : Integer.bitCount(word & MASK) / 9.0f - center(word);
    }

    public static float beam(Sun sun, int normal, int channel) {
        if (sun == null) return 0;
        float cosine = (float) (VoxelTransport.DX[normal] * sun.x() + VoxelTransport.DY[normal] * sun.y()
            + VoxelTransport.DZ[normal] * sun.z());
        return Math.max(0, cosine) * sun.power() * (channel == 0 ? sun.red() : channel == 1 ? sun.green() : sun.blue());
    }
}
