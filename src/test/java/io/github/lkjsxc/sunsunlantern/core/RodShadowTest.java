package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** A rod is a third of a block wide to the Sun's ray, so that rays a third apart cannot all pass it. */
final class RodShadowTest {
    private static final int POST = VoxelTransport.shape(new float[] {0.375f, 0, 0.375f, 0.625f, 1, 0.625f});
    private static final int SLAB = VoxelTransport.shape(new float[] {0, 0, 0, 1, 0.0625f, 1});

    private static boolean hit(int material, double x, double z, double rod) {
        // Straight down the cell from above it.
        return VoxelTransport.hitsShape(material, 0, 0, 0, x, 2, z, 0, -1, 0, 1, 2, rod);
    }

    @Test void ofRaysAThirdApartOneAlwaysMeetsAPost() {
        for (double offset = 0; offset < 1 / 3.0; offset += 1 / 96.0) {
            int met = 0, metAsItIs = 0;
            for (int i = 0; i < 3; i++) {
                if (hit(POST, offset + i / 3.0, 0.5, VoxelTransport.ROD_WIDTH)) met++;
                if (hit(POST, offset + i / 3.0, 0.5, 0)) metAsItIs++;
            }
            assertTrue(met >= 1 && met <= 2, "offset " + offset);
            assertTrue(metAsItIs <= 1);
        }
        // As it is, a post lets all three pass at some offsets: the gaps in its shadow.
        assertFalse(hit(POST, 0.34, 0.5, 0) || hit(POST, 0.34 + 1 / 3.0, 0.5, 0) || hit(POST, 0.01, 0.5, 0));
    }

    @Test void aThinSlabIsNoRodAndKeepsItsHeight() {
        // A level ray over a carpet passes it, widened or not.
        assertFalse(VoxelTransport.hitsShape(SLAB, 0, 0, 0, -1, 0.2, 0.5, 1, 0, 0, 1, 2, VoxelTransport.ROD_WIDTH));
        assertTrue(VoxelTransport.hitsShape(SLAB, 0, 0, 0, -1, 0.03, 0.5, 1, 0, 0, 1, 2, VoxelTransport.ROD_WIDTH));
    }
}
