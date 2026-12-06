package io.github.lkjsxc.sunsunlantern.core;

/** Authored RGB peak for Sodium 0.9.2's 20-byte compressed terrain vertex.
 * The native position decoder consumes 30 bits per word. Material flags use bits 0..2. */
public final class SodiumTintPacking {
    private SodiumTintPacking() {}

    /** Keep the original low 16 light bits. The encoder's local can hold a temporary
     * ninth-bit validity flag and an RGB peak until all three native words are written. */
    public static int tagLight(int light, int materialBits, int color) {
        if ((materialBits & 0xf8) != 0) return light;
        int peak = Math.max(color & 255, Math.max((color >>> 8) & 255, (color >>> 16) & 255));
        return light | (0x100 | peak) << 16;
    }

    public static int positionHi(int position, int light) {
        // Bit 31 marks our encoder. Bit 30 carries peak bit 0.
        return position | ((light & 0x1000000) << 7) | ((light & 0x10000) << 14);
    }

    public static int positionLo(int position, int light) {
        return position | ((light & 0x60000) << 13);
    }

    public static int lightAndData(int packed, int light) {
        return packed | (light & 0xf80000);
    }
}
