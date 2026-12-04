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
        terrain.set(7, 3, 5, VoxelVolume.UNKNOWN);
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain)));
    }

    @Test
    void shelteredBounceFadesAcrossTheMouthAndStopsAtAPartition() {
        var terrain = emptyTerrain(24);
        terrain.set(5, 2, 5, VoxelVolume.OPAQUE);
        terrain.set(15, 4, 5, VoxelVolume.OPAQUE);
        int nearer = receiver(terrain, SunBounce.calculate(terrain), 15);
        terrain.set(15, 4, 5, VoxelVolume.AIR);
        terrain.set(17, 4, 5, VoxelVolume.OPAQUE);
        int farther = receiver(terrain, SunBounce.calculate(terrain), 17);
        assertTrue(farther > 0 && nearer > farther);
        terrain.set(17, 4, 5, VoxelVolume.AIR);
        terrain.set(21, 4, 5, VoxelVolume.OPAQUE);
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain), 21));

        terrain.set(17, 4, 5, VoxelVolume.OPAQUE);
        for (int y = 0; y < 10; y++) {
            terrain.set(12, y, 5, VoxelVolume.OBSTACLE);
        }
        assertEquals(0, receiver(terrain, SunBounce.calculate(terrain), 17));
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

    @Test
    void fixedDaylightRaysSurviveCameraMovesAndRejectStaleOcclusion() {
        var visibility = new SunVisibility();
        var first = capturedFixture(-7, -3, -8);
        assertCachedSolve(first, visibility, -7, -3, -8);
        assertEquals(0, visibility.reusedRays());

        var shifted = capturedFixture(-5, -3, -7);
        byte[] open = assertCachedSolve(shifted, visibility, -5, -3, -7);
        assertTrue(visibility.reusedRays() > 0);
        assertTrue(visibility.tracedRays() > 0);

        for (int x = 0; x < shifted.width; x++) {
            shifted.set(x, 10, 7, VoxelVolume.OBSTACLE);
        }
        byte[] shut = assertCachedSolve(shifted, visibility, -5, -3, -7);
        assertTrue(visibility.reusedRays() > 0);
        int receiver = shifted.index(9, 4, 7) * SunBounce.FACES + 4;
        assertTrue(Byte.toUnsignedInt(open[receiver]) > Byte.toUnsignedInt(shut[receiver]));

        // Simulate an unloaded column beyond the voxel box, inside the captured horizon.
        shifted.setHighestBlock(-8, 6, Integer.MAX_VALUE);
        assertCachedSolve(shifted, visibility, -5, -3, -7);
        assertTrue(visibility.reusedRays() > 0);
        assertTrue(visibility.tracedRays() > 0);
        assertCachedSolve(capturedFixture(-5, -1, -7), visibility, -5, -1, -7);
        assertTrue(visibility.tracedRays() > 0);
    }

    private static byte[] assertCachedSolve(VoxelVolume terrain, SunVisibility visibility, int x, int y, int z) {
        byte[] coldColor = new byte[terrain.width * terrain.height * terrain.depth * SunBounce.FACES * 2];
        byte[] cachedColor = new byte[coldColor.length];
        byte[] cached = SunBounce.calculate(terrain, cachedColor, visibility, x, y, z);
        assertArrayEquals(SunBounce.calculate(terrain, coldColor), cached);
        assertArrayEquals(coldColor, cachedColor);
        return cached;
    }

    private static VoxelVolume capturedFixture(int originX, int originY, int originZ) {
        var terrain = new VoxelVolume(16, 14, 16, true);
        for (int z = 0; z < terrain.depth; z++) {
            for (int x = -VoxelVolume.SUN_RANGE; x < terrain.width + VoxelVolume.SUN_RANGE; x++) {
                terrain.setHighestBlock(x, z, 2 - originY);
            }
            for (int y = 0; y < terrain.height; y++) {
                for (int x = 0; x < terrain.width; x++) {
                    terrain.set(x, y, z, VoxelVolume.AIR);
                }
            }
            if (Math.abs(z + originZ) <= 1) {
                terrain.set(-originX, -1 - originY, z, VoxelVolume.OPAQUE);
                terrain.setReflectance(-originX, -1 - originY, z, 0xff992424);
                terrain.set(4 - originX, 1 - originY, z, VoxelVolume.OPAQUE);
            }
        }
        return terrain;
    }

    private static int receiver(VoxelVolume terrain, byte[] lighting) {
        return receiver(terrain, lighting, 9);
    }

    private static int receiver(VoxelVolume terrain, byte[] lighting, int x) {
        return Byte.toUnsignedInt(lighting[terrain.index(x, 4, 5) * SunBounce.FACES + 4]);
    }

    private static VoxelVolume fixture() {
        var terrain = emptyTerrain(12);
        terrain.set(5, 2, 5, VoxelVolume.OPAQUE);
        terrain.set(9, 4, 5, VoxelVolume.OPAQUE);
        return terrain;
    }

    private static VoxelVolume emptyTerrain(int width) {
        var terrain = new VoxelVolume(width, 10, 12, true);
        for (int z = 0; z < 12; z++) {
            for (int x = 0; x < width; x++) {
                terrain.setHighestBlock(x, z, 5);
                for (int y = 0; y < 10; y++) {
                    terrain.set(x, y, z, VoxelVolume.AIR);
                }
            }
        }
        return terrain;
    }
}
