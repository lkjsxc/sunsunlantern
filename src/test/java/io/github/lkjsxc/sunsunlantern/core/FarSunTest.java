package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class FarSunTest {
    private static final int SIZE = 128;
    // Two blocks along for one up, from the east; no sky light.
    private static final Sun LOW = new Sun(2 / Math.sqrt(5), 1 / Math.sqrt(5), 0, 1, 1, 1, 1, 0, 0, 0, 0);
    private static final Scene GROUND = new Scene() {
        public int cell(int x, int y, int z) { return y == 0 ? VoxelTransport.DIFFUSE | 0xffffff : VoxelTransport.AIR; }
        public boolean openSky(int x, int y, int z) { return y > 0; }
        public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
    };

    /** Ground one block high with a wall across z at world x = {@code wallX}, in cells of {@code 1 << shift} blocks. */
    private static FarSun wall(int cornerX, int shift, int wallX, float wallTop, Sun sun) {
        float[] tops = new float[SIZE * SIZE], shade = new float[SIZE * SIZE];
        Arrays.fill(tops, 1);
        int column = (wallX >> shift) - cornerX;
        if (column >= 0 && column < SIZE) for (int z = 0; z < SIZE; z++) tops[column + SIZE * z] = wallTop;
        FarShadowField.shadow(tops, SIZE, 1 << shift, sun.x(), sun.y(), sun.z(), shade);
        return new FarSun(cornerX, -SIZE / 2, shift, SIZE, 0, tops, shade);
    }

    @Test
    void aPointIsLitAboveTheShadeAndPastTheSquare() {
        FarSun far = wall(-32, 0, 80, 100, LOW);
        // West of the wall the shade falls half a block a block: 90 at 20 blocks. A point is lifted by 0.75.
        assertFalse(far.lit(60.5, 88, 0.5));
        assertTrue(far.lit(60.5, 89.5, 0.5));
        assertTrue(far.lit(90.5, 2, 0.5));
        assertTrue(far.lit(-40, 2, 0.5));
        assertTrue(far.lit(60.5, 2, 200));
    }

    @Test
    void theSunRayGoesOnOverFarTerrainFromWhereItLeavesTheCells() {
        var ray = new VoxelTransport.Ray();
        Sun shaded = LOW.withFar(wall(-32, 0, 80, 100, LOW));
        // 56 blocks along, the ray from x = 0.5 is 25 blocks up at x = 50.6: under the wall's shade.
        assertEquals(VoxelTransport.SKY, ray.castSun(GROUND, LOW, 0.5, 1, 0.5, 56, 1));
        assertEquals(VoxelTransport.OCCLUDED, ray.castSun(GROUND, shaded, 0.5, 1, 0.5, 56, 1));
        assertTrue(ray.fullCubeHit);
        assertEquals(VoxelTransport.Ray.KEEP_SHADE, ray.shadowReach());
        // From x = 40.5 it ends past the wall.
        assertEquals(VoxelTransport.SKY, ray.castSun(GROUND, shaded, 40.5, 1, 0.5, 56, 1));
        // In cells of two blocks the same ray is 28 cells long and asks at the same blocks.
        assertEquals(VoxelTransport.OCCLUDED, ray.castSun(GROUND, shaded, 0.25, 1, 0.25, 28, 2));
        assertEquals(VoxelTransport.SKY, ray.castSun(GROUND, shaded, 20.25, 1, 0.25, 28, 2));
        // A blocker in the cells is still a blocker.
        Scene roofed = new Scene() {
            public int cell(int x, int y, int z) { return y == 0 || y == 4 ? VoxelTransport.DIFFUSE | 0xffffff : VoxelTransport.AIR; }
            public boolean openSky(int x, int y, int z) { return y > 4; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        assertNotEquals(VoxelTransport.SKY, ray.castSun(roofed, LOW, 40.5, 1, 0.5, 56, 1));
        assertNotEquals(VoxelTransport.SKY, ray.castSun(roofed, shaded, 40.5, 1, 0.5, 56, 1));
        assertEquals(4, ray.shadowReach(), "the roof is 6.71 blocks along the ray");
        assertEquals(VoxelTransport.OCCLUDED, ray.castSun(GROUND, shaded, 0.5, 1, 0.5, 56, 1));
        assertEquals(VoxelTransport.Ray.KEEP_SHADE, ray.shadowReach(), "a local hit cannot outlive its ray");
    }

    @Test
    void theNearFieldTakesTheFarShadowAndItsEdgeInThirdsOfAFace() {
        // The wall's shade is 36 blocks high beside it: the rays from the face at x = 29 end on both sides of it.
        Sun shaded = LOW.withFar(wall(-32, 0, 80, 36.5f, LOW));
        var domain = new Domain(20, -4, -8, 16);
        int stride = 6 * DiffuseField.LAYERS * 4;
        for (Quality quality : Quality.values()) {
            var field = new DiffuseField(GROUND, domain, shaded, quality);
            field.sunDetail(29, 0, 0, 0);
            short[] image = new short[16 * 16 * 16 * stride];
            while (!field.complete()) for (var band : field.advance(10_000_000))
                System.arraycopy(band.texels(), 0, image, (band.y() * 16 + band.z()) * 16 * stride, band.texels().length);
            // The ray from the top of x = 29 ends beside the wall's edge; from x = 30 it ends past the wall.
            assertEquals(0, Float.float16ToFloat(image[domain.face(26, 0, 0, 1) * DiffuseField.LAYERS * 4]), 1e-6);
            assertTrue(Float.float16ToFloat(image[domain.face(31, 0, 0, 1) * DiffuseField.LAYERS * 4]) > 0.1f);
            assertNotEquals(0, (int) Float.float16ToFloat(image[domain.face(29, 0, 0, 1) * DiffuseField.LAYERS * 4 + 11]),
                "the face the far shadow's edge crosses holds a mask");
            assertEquals(0, (int) Float.float16ToFloat(image[domain.face(26, 0, 0, 1) * DiffuseField.LAYERS * 4 + 11]));
            assertEquals(0, field.sunDetailRays(), "open ground needs no rays through the cells for it");
        }
    }

    @Test
    void nearPublicationKeepsTheFarEdgeEvenWithTheLiveBeam() {
        boolean save = DiffuseField.liveBeam;
        try {
            DiffuseField.liveBeam = true;
            Sun shaded = LOW.withFar(wall(-32, 0, 80, 36.5f, LOW));
            var domain = new Domain(20, -4, -8, 16);
            var field = new DiffuseField(GROUND, domain, shaded, Quality.FULL);
            field.sunDetail(29, 0, 0, 0);
            int stride = 6 * DiffuseField.LAYERS * 4;
            short[] image = new short[16 * 16 * 16 * stride];
            while (!field.complete()) for (var band : field.advance(10_000_000))
                System.arraycopy(band.texels(), 0, image, (band.y() * 16 + band.z()) * 16 * stride, band.texels().length);
            int edge = domain.face(29, 0, 0, 1) * DiffuseField.LAYERS * 4;
            assertNotEquals(0, image[edge + 11]);
            assertEquals(31 << 1, (int) Float.float16ToFloat(image[edge + 19]));
            int clear = domain.face(31, 0, 0, 1) * DiffuseField.LAYERS * 4;
            assertEquals(0, image[clear + 19]);
            assertEquals(0, image[clear], "live replaces exactly the white beam");
            assertEquals(0, field.sunDetailRays());
        } finally {
            DiffuseField.liveBeam = save;
        }
    }

    @Test
    void coarseKeysCarryBlockerReachBesideTheUnchangedMask() {
        Sun overhead = new Sun(0, 1, 0, 1);
        int slab = VoxelTransport.shape(new float[]{0, 0, 0, 1, 0.5f, 1});
        Scene scene = new Scene() {
            public int cell(int x, int y, int z) {
                if (y == 0 || x == 0 && y == 5 || x == 2 && y == 38) return VoxelTransport.DIFFUSE | 0xffffff;
                if (x == 1 && y == 5) return slab;
                return x == 3 && y >= 5 ? VoxelTransport.UNKNOWN : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return x < 3 && y > 0; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var bounds = new CoarseField.Bounds(0, 0, 0, 4, 4, 4);
        var field = new CoarseField(scene, bounds, overhead, Quality.FULL);
        while (!field.complete()) field.advance(10_000_000);
        assertTrue(field.prepareSnapshot(Long.MAX_VALUE));
        var builder = new CoarseAtlas.Builder(field, scene);
        while (!builder.complete()) builder.advance(Long.MAX_VALUE);
        var atlas = builder.result();
        var keys = ByteBuffer.allocate(atlas.height() * CoarseAtlas.WIDTH * 16);
        atlas.keys(keys, 0, atlas.height());
        for (int x = 0; x < 4; x++) {
            int slot = atlas.slot(x, 0, 0, 1);
            assertTrue(slot >= 0);
            int flags = keys.getInt(16 * slot + 12);
            assertEquals(x < 2 ? 2 : 31, flags >> 15 & 31, "block, slab, distant, unknown at x=" + x);
            assertEquals(0, atlas.sunDetail(slot));
        }
        // A resident distant group can come into range before its replacement arrives.
        var groups = new CoarseAtlas.Builder(field, scene, bounds, 1);
        while (!groups.complete()) groups.advance(Long.MAX_VALUE);
        atlas = groups.result();
        atlas.keys(keys, 0, atlas.height());
        int group = atlas.slot(0, 0, 0, 1, true);
        assertTrue(group >= 0);
        assertEquals(31, keys.getInt(group * 16 + 12) >> 15 & 31);
    }

    @Test
    void movingTheSquareOrShadeUnderTheGroundMakesNoNewSun() {
        // A wall ten blocks over the ground shades twenty blocks west of it.
        FarSun far = wall(-32, 0, 80, 11, LOW);
        assertTrue(far.sameShade(wall(-32, 0, 80, 11, LOW), 0, 0, 200));
        assertFalse(far.sameShade(wall(-64, 0, 80, 11, LOW), 0, 0, 200), "the moved square has lost the wall and its shade");
        // Within 20 cells of x = -20 neither square shades anything, though one of them ends at x = -32.
        assertTrue(far.sameShade(wall(-64, 0, 80, 11, LOW), -20, 0, 20));
        assertTrue(far.sameShade(wall(-40, 0, 80, 11, LOW), 60, 0, 20));
        assertFalse(far.sameShade(wall(-40, 0, 80, 12, LOW), 60, 0, 20));
        // Level ground holds its neighbour's shade under its own top, and so does a step of less than the fall.
        assertTrue(wall(-32, 0, 80, 1, LOW).sameShade(wall(-64, 0, 80, 1.4f, LOW), 0, 0, 200));
        assertFalse(far.sameShade(wall(-16, 1, 80, 11, LOW), 60, 0, 20), "other cells");
        assertTrue(far.shades(60, 0, 20));
        assertFalse(far.shades(-20, 0, 20));
        assertFalse(wall(-32, 0, 80, 1.4f, LOW).shades(0, 0, 200), "level ground and a low step shade nothing");
    }
}
