package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CoarseAtlasTest {
    private static CoarseAtlas.Face face(int x, int y, int z, int normal, float primary) {
        return new CoarseAtlas.Face(x, y, z, normal, new float[]{primary, primary, primary},
            new float[]{.125f, .25f, .5f}, new float[]{.0625f, .03125f, 0}, .25f, primary > 0, 0, false);
    }

    @Test void aFaceKeepsItsSunMaskBesideItsNormalAndGlow() {
        var plain = face(1, 2, 3, 1, 1);
        var edge = new CoarseAtlas.Face(2, 2, 3, 5, plain.primary(), plain.first(), plain.higher(), .25f, true, 14,
            false, new float[3], 0b100100100);
        var atlas = new CoarseAtlas(java.util.List.of(plain, edge));
        assertEquals(0, atlas.sunDetail(atlas.slot(1, 2, 3, 1)));
        assertEquals(0b100100100, atlas.sunDetail(atlas.slot(2, 2, 3, 5)));
        assertThrows(IllegalArgumentException.class, () -> new CoarseAtlas(java.util.List.of(
            new CoarseAtlas.Face(2, 2, 3, 5, plain.primary(), plain.first(), plain.higher(), .25f, true, 0, false,
                new float[3], 512))));
    }

    private static CoarseAtlas.Face lit(int x, int y, int z, int normal, float lamp, int emission) {
        return new CoarseAtlas.Face(x, y, z, normal, new float[]{lamp, lamp / 2, 0}, new float[3], new float[3],
            0, false, emission, false);
    }

    @Test void atLowerDetailTheFacesOfACubeShareTheirMeanAndAGlowingFaceKeepsItsOwn() {
        var faces = new ArrayList<CoarseAtlas.Face>();
        // A floor of four blocks in one cube of two, at negative positions; one of them glows.
        faces.add(lit(-4, -7, -2, 1, 1, 0));
        faces.add(lit(-3, -7, -2, 1, 2, 0));
        faces.add(lit(-4, -7, -1, 1, 3, 0));
        faces.add(lit(-3, -7, -1, 1, 100, 14));
        // A wall of the same cube, the floor of the cube beside it, and a face that is black.
        faces.add(lit(-4, -7, -2, 4, 8, 0));
        faces.add(lit(-2, -7, -2, 1, 16, 0));
        faces.add(lit(-2, -8, -2, 0, 0, 0));
        var atlas = CoarseAtlas.grouped(faces, 1);
        assertTrue(atlas.grouped());
        assertFalse(new CoarseAtlas(faces).grouped());
        // Three entries for the cube's floor (its own and the glowing face's) and one for each other face.
        assertEquals(5, atlas.faces());
        int floor = atlas.slot(-2, -4, -1, 1, true);
        assertTrue(floor >= 0 && atlas.mixed(floor));
        // The mean of the three that do not glow: the lamp's own face is not spread over the floor.
        assertEquals(2, atlas.component(floor, 0, 0));
        assertEquals(1, atlas.component(floor, 0, 1));
        assertEquals(2, atlas.component(floor, 3, 0));
        int lamp = atlas.slot(-3, -7, -1, 1);
        assertTrue(lamp >= 0 && lamp != floor);
        assertEquals(100, atlas.component(lamp, 0, 0));
        // A single face's position is not a cube's, and a cube's is not a single face's.
        assertEquals(-1, atlas.slot(-4, -7, -2, 1));
        assertEquals(-1, atlas.slot(-3, -7, -1, 1, true));
        int wall = atlas.slot(-2, -4, -1, 4, true), beside = atlas.slot(-1, -4, -1, 1, true);
        assertFalse(atlas.mixed(wall));
        assertEquals(8, atlas.component(wall, 0, 0));
        assertEquals(16, atlas.component(beside, 0, 0));
        // Known black stays a record: every face of the tile is found in its cube.
        int black = atlas.slot(-1, -4, -1, 0, true);
        assertTrue(black >= 0);
        assertEquals(0, atlas.component(black, 0, 0));
        for (var f : faces) assertTrue(atlas.slot(f.x() >> 1, f.y() >> 1, f.z() >> 1, f.normal(), true) >= 0);
        // A cube whose faces all glow still has its entry.
        var glow = CoarseAtlas.grouped(List.of(lit(5, 5, 5, 1, 4, 15), lit(4, 5, 5, 1, 2, 15)), 1);
        assertEquals(3, glow.component(glow.slot(2, 2, 2, 1, true), 0, 0));
        assertThrows(IllegalArgumentException.class, () -> CoarseAtlas.grouped(faces, 0));
    }

    @Test void atLowerDetailThePeakIsThatOfTheSingleFaces() {
        var dark = lit(0, 0, 0, 1, 1, 0);
        var open = new CoarseAtlas.Face(1, 0, 0, 1, dark.primary(), dark.first(), dark.higher(), .25f, false, 0, false,
            new float[]{.5f, .5f, .5f}, 0, new float[]{0, 0, 0}, new float[]{.0625f, .25f, .0625f});
        assertEquals(.25f, CoarseAtlas.grouped(List.of(dark, open), 1).celestialPeak());
        assertEquals(0, CoarseAtlas.grouped(List.of(dark), 1).celestialPeak());
    }

    @Test void theAtlasKnowsWhetherTheBeamOrTheSkyReachesAnyFace() {
        var lamp = face(1, 2, 3, 1, 1);
        assertEquals(0, new CoarseAtlas(java.util.List.of(lamp)).celestialPeak());
        var open = new CoarseAtlas.Face(2, 2, 3, 5, lamp.primary(), lamp.first(), lamp.higher(), .25f, true, 0, false,
            new float[]{.5f, .5f, .5f}, 0, new float[]{.125f, .375f, .25f}, new float[]{.0625f, .0625f, .0625f});
        assertEquals(.375f, new CoarseAtlas(java.util.List.of(lamp, open)).celestialPeak());
    }

    @Test void worldAddressesSeparatePlanesNormalsNegativeAndLargeCoordinates() {
        var faces = new ArrayList<CoarseAtlas.Face>();
        for (int x : new int[]{-30_000_000, -3, -1, 0, 1, 30_000_000}) {
            for (int n = 0; n < 6; n++) {
                faces.add(face(x, -64, -17, n, n / 8f));
                faces.add(face(x, -63, -17, n, (n + 1) / 8f));
            }
        }
        var atlas = new CoarseAtlas(faces);
        for (var f : faces) {
            int slot = atlas.slot(f.x(), f.y(), f.z(), f.normal());
            assertTrue(slot >= 0);
            assertEquals(f.primary()[0] + .125f + .0625f, atlas.component(slot, 0, 0));
        }
        assertEquals(-1, atlas.slot(0, -62, -17, 0));
        assertEquals(-1, atlas.slot(0, -64, -16, 0));
        assertTrue(atlas.maximumProbes() <= CoarseAtlas.MAX_PROBES);
    }

    @Test void knownBlackIsACompletedRecordAndNeverAnEmptyHashSlot() {
        var black = new CoarseAtlas.Face(-1, 3, -1, 1, new float[3], new float[3],
            new float[3], 0, false, 0, false);
        var atlas = new CoarseAtlas(List.of(black));
        int slot = atlas.slot(-1, 3, -1, 1);
        assertTrue(slot >= 0);
        assertEquals(0, atlas.component(slot, 0, 0));
        assertEquals(1, atlas.component(slot, 0, 3));
    }

    @Test void uploadedRowsPreserveExactKeysAndComponentLayout() {
        var faces = new ArrayList<CoarseAtlas.Face>();
        for (int x = -900; x < 900; x++) faces.add(face(x, 160, 7, 1, .5f));
        var atlas = new CoarseAtlas(faces);
        var keys = ByteBuffer.allocate(CoarseAtlas.WIDTH * 16).order(ByteOrder.nativeOrder());
        var light = ByteBuffer.allocate(CoarseAtlas.WIDTH * 5 * 8).order(ByteOrder.nativeOrder());
        for (var f : faces) {
            int slot = atlas.slot(f.x(), f.y(), f.z(), f.normal());
            keys.clear(); light.clear();
            atlas.keys(keys, slot / CoarseAtlas.WIDTH, 1);
            atlas.light(light, slot / CoarseAtlas.WIDTH, 1);
            int i = slot % CoarseAtlas.WIDTH;
            assertEquals(f.x(), keys.getInt(i * 16));
            assertEquals(2, keys.getInt(i * 16 + 12));
            assertEquals(.6875f, Float.float16ToFloat(light.getShort(i * 40)));
            // By source: none from the beam or the sky here, so all of it counts as lamps'.
            assertEquals(0f, Float.float16ToFloat(light.getShort(i * 40 + 8)));
            assertEquals(0f, Float.float16ToFloat(light.getShort(i * 40 + 16)));
            assertEquals(.6875f, Float.float16ToFloat(light.getShort(i * 40 + 24)));
        }
        assertTrue(atlas.maximumProbes() <= CoarseAtlas.MAX_PROBES);
        assertEquals((long) atlas.height() * CoarseAtlas.ROW_BYTES, atlas.bufferBytes());
    }

    @Test void duplicateFacesCannotSilentlyOverwriteAReceiver() {
        var f = face(1, 2, 3, 1, .5f);
        assertThrows(IllegalArgumentException.class, () -> new CoarseAtlas(List.of(f, f)));
        var glowing = new CoarseAtlas.Face(f.x(), f.y(), f.z(), f.normal(), f.primary(), f.first(),
            f.higher(), f.sky(), f.sunlit(), 15, f.inset());
        assertThrows(IllegalArgumentException.class, () -> new CoarseAtlas(List.of(glowing, f)));
        var atlas = new CoarseAtlas(List.of(glowing));
        int slot = atlas.slot(f.x(), f.y(), f.z(), f.normal());
        assertTrue(slot >= 0);
        var bytes = ByteBuffer.allocate(CoarseAtlas.WIDTH * 16).order(ByteOrder.nativeOrder());
        atlas.keys(bytes, slot / CoarseAtlas.WIDTH, 1);
        assertEquals(10, bytes.getInt(slot % CoarseAtlas.WIDTH * 16 + 12));
        assertEquals(1f, atlas.component(slot, 4, 0));
    }

    @Test void encodingYieldsAndResumesWithIdenticalPublishedRows() {
        var faces = new ArrayList<CoarseAtlas.Face>();
        for (int x = -600; x < 600; x++) faces.add(face(x, 160, 7, 1, .5f));
        var expected = new CoarseAtlas(faces);
        var builder = new CoarseAtlas.Builder(faces);
        var clock = new java.util.concurrent.atomic.AtomicLong();
        int slices = 0;
        while (!builder.complete()) {
            builder.advance(1, clock::getAndIncrement);
            assertTrue(++slices < 10000);
        }
        assertTrue(slices >= faces.size(), "encoding must yield per face");
        var actual = builder.result();
        assertEquals(expected.mask(), actual.mask());
        for (var face : faces) {
            int a = actual.slot(face.x(), face.y(), face.z(), face.normal());
            int b = expected.slot(face.x(), face.y(), face.z(), face.normal());
            assertEquals(b, a);
            for (int layer = 0; layer < 5; layer++) for (int c = 0; c < 4; c++)
                assertEquals(expected.component(b, layer, c), actual.component(a, layer, c));
        }
    }
}
