package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SunBounceTest {
    @Test
    void openSunlitDonorLightsShadedSurfaceDeterministically() {
        var terrain = fixture();
        var daylight = SunBounce.calculate(terrain);
        assertTrue(receiver(terrain, daylight) > 0);
        assertArrayEquals(daylight, SunBounce.calculate(terrain));
    }

    @Test
    void shutterBlocksSunlightBeforeTheDonor() {
        var terrain = fixture();
        for (int x = 1; x < 10; x++) {
            terrain.set(x, 5, 5, VoxelVolume.OBSTACLE);
        }
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain)));
    }

    @Test
    void aThinPartitionBlocksTransferFromTheDonor() {
        var terrain = fixture();
        for (int y = 0; y < 10; y++) {
            terrain.set(7, y, 5, VoxelVolume.OBSTACLE);
        }
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain)));
    }

    @Test
    void unknownCellsOccludeBounce() {
        var terrain = fixture();
        terrain.set(7, 3, 5, (byte) 0);
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain)));
    }

    @Test
    void donorMaterialChangesChromaOnlyAcrossAnOpenTransfer() {
        var terrain = fixture();
        int face = terrain.index(9, 4, 5) * SunBounce.FACES + 4;
        byte[] neutral = new byte[terrain.width * terrain.height * terrain.depth * SunBounce.FACES * 2];
        byte[] red = new byte[neutral.length];
        byte[] shut = new byte[neutral.length];
        var neutralLight = SunBounce.calculate(terrain, neutral);
        terrain.setReflectance(5, 2, 5, 0xff992424);
        assertArrayEquals(neutralLight, SunBounce.calculate(terrain, red));
        assertTrue(red[face * 2] > neutral[face * 2]);
        assertEquals(neutral[face * 2 + 1], red[face * 2 + 1]);

        terrain.set(7, 3, 5, VoxelVolume.OBSTACLE);
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain, shut)));
        assertEquals(0, shut[face * 2]);
        assertEquals(0, shut[face * 2 + 1]);
    }

    private static int receiver(VoxelVolume terrain, byte[] lighting) {
        return Byte.toUnsignedInt(lighting[terrain.index(9, 4, 5) * SunBounce.FACES + 4]);
    }

    private static VoxelVolume fixture() {
        var terrain = new VoxelVolume(12, 10, 12, true);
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
