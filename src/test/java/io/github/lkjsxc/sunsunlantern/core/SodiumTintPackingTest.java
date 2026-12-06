package io.github.lkjsxc.sunsunlantern.core;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SodiumTintPackingTest {
    @Test void authoredPeakRoundTripsWithoutChangingDecodedNativeAttributes() {
        int posHi = 0x37ef97fb, posLo = 0x1d3ac542, light = 0xf8a8, section = 0xe3;
        for (int peak = 0; peak < 256; peak++) {
            for (int channel = 0; channel < 3; channel++) {
                int color = (peak / 2) * 0x010101 | 0x89000000;
                color = (color & ~(255 << (channel * 8))) | (peak << (channel * 8));
                for (int material = 0; material < 8; material++) {
                    int tagged = SodiumTintPacking.tagLight(light, material, color);
                    int hi = SodiumTintPacking.positionHi(posHi, tagged);
                    int lo = SodiumTintPacking.positionLo(posLo, tagged);
                    int data = SodiumTintPacking.lightAndData((tagged & 65535) | material << 16 | section << 24, tagged);
                    int decoded = ((hi >>> 30) & 1) | ((lo >>> 30) << 1) | ((data >>> 16) & 248);
                    assertEquals(peak, decoded);
                    assertEquals(1, hi >>> 31);
                    assertEquals(posHi, hi & 0x3fffffff);
                    assertEquals(posLo, lo & 0x3fffffff);
                    assertEquals(light, data & 65535);
                    assertEquals(material, (data >>> 16) & 7);
                    assertEquals(section, data >>> 24);
                }
            }
        }
    }

    @Test void extendedMaterialFlagsKeepTheEntireNativeVertexAndHaveNoMarker() {
        for (int material = 8; material < 256; material++) {
            int originalLight = 0x28e8, packed = 0xda000000 | material << 16 | originalLight;
            int light = SodiumTintPacking.tagLight(originalLight, material, 0xffff6090);
            assertEquals(originalLight, light);
            assertEquals(0x3fffffff, SodiumTintPacking.positionHi(0x3fffffff, light));
            assertEquals(0x2abcdef0, SodiumTintPacking.positionLo(0x2abcdef0, light));
            assertEquals(packed, SodiumTintPacking.lightAndData(packed, light));
        }
    }
}
