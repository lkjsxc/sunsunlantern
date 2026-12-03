package io.github.lkjsxc.sunsunlanthanum.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SunBounceTest {
    @Test
    void openSunlitDonorLightsShadedSurfaceDeterministically() {
        var terrain = fixture();
        var midday = SunBounce.calculate(terrain, 0, 1);
        assertTrue(receiver(terrain, midday) > 0);
        assertArrayEquals(midday, SunBounce.calculate(terrain, 0, 1));
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain, 180, 1)));
    }

    @Test
    void shutterBlocksSunlightBeforeTheDonor() {
        var terrain = fixture();
        terrain.set(5, 5, 5, VoxelVolume.OBSTACLE);
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain, 0, 1)));
    }

    @Test
    void aThinPartitionBlocksTransferFromTheDonor() {
        var terrain = fixture();
        for (int y = 0; y < 10; y++) {
            terrain.set(7, y, 5, VoxelVolume.OBSTACLE);
        }
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain, 0, 1)));
    }

    @Test
    void unknownCellsOccludeBounce() {
        var terrain = fixture();
        terrain.set(7, 3, 5, (byte) 0);
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain, 0, 1)));
    }

    private static int receiver(VoxelVolume terrain, byte[] lighting) {
        return lighting[terrain.index(9, 4, 5) * SunBounce.FACES + 4];
    }

    private static VoxelVolume fixture() {
        var terrain = new VoxelVolume(12, 10, 12);
        for (int z = 0; z < 12; z++) {
            for (int x = 0; x < 12; x++) {
                terrain.setHighestBlock(x, z, 5);
                for (int y = 0; y < 10; y++) {
                    terrain.set(x, y, z, VoxelVolume.AIR);
                }
            }
        }
        terrain.set(5, 2, 5, VoxelVolume.OPAQUE);
        terrain.set(9, 4, 5, VoxelVolume.OPAQUE);
        return terrain;
    }
}
