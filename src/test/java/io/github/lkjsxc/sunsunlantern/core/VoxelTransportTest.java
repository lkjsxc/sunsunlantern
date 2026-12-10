package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelReference.Face;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

final class VoxelTransportTest {
    private static final Sun SUN = new Sun(Math.sin(Math.PI / 8), Math.cos(Math.PI / 8), 0, 1);
    private static final Sun DARK = new Sun(0, 1, 0, 0);
    private static final List<Face> RECEIVERS =
        List.of(new Face(9, 5, 6, 1), new Face(9, 5, 7, 1), new Face(9, 5, 8, 1),
            new Face(10, 5, 6, 1), new Face(10, 5, 7, 1), new Face(10, 5, 8, 1),
            new Face(11, 5, 6, 1), new Face(11, 5, 7, 1), new Face(11, 5, 8, 1));
    private static final List<Face> CORNER = List.of(new Face(11, 5, 6, 1), new Face(11, 5, 7, 1),
        new Face(12, 5, 6, 1), new Face(12, 5, 7, 1));
    private static final List<Face> WITNESS = List.of(new Face(18, 5, 7, 1), new Face(18, 5, 8, 1));
    private static final Domain DOMAIN = new Domain(0, 0, 0, 24);

    @Test void coloredMultiBounceFollowsIndependentReference() throws Exception {
        var room = new Rooms();
        var reference = new VoxelReference(room, SUN).converge(RECEIVERS, 65_536);
        assertTrue(reference.relativeChange() < 0.02);
        assertTrue(reference.incident()[3] > reference.incident()[4]);
        assertTrue(reference.incident()[6] > 0);
        var field = solve(room, SUN);
        var measured = mean(field, RECEIVERS);
        assertTrue(measured[3] > measured[4]);
        assertTrue(measured[6] > 0);
        assertTrue(vectorError(measured, reference.incident()) < 0.50);
        room.fill(5, 6, 5, 5, 8, 10, VoxelTransport.DIFFUSE | 0x565656);
        var neutral = mean(solve(room, SUN), RECEIVERS);
        assertTrue(measured[3] - measured[4] > neutral[3] - neutral[4]);
    }

    @Test void isolatedRoomAndClosedShutterReceiveNoTransport() throws Exception {
        var room = new Rooms();
        var open = solve(room, SUN);
        assertArrayEquals(new double[9], mean(open, WITNESS));
        room.shutter(VoxelTransport.DIFFUSE | 0x707070);
        var closed = solve(room, SUN);
        assertArrayEquals(new double[9], mean(closed, WITNESS));
        assertArrayEquals(new double[9], mean(closed, RECEIVERS));
        room.shutter(VoxelTransport.AIR);
        assertArrayEquals(mean(open, RECEIVERS), mean(solve(room, SUN), RECEIVERS));
    }

    @Test void lampTransportInDarkRoomClearsOnEdit() throws Exception {
        var room = new Rooms();
        room.fill(6, 10, 5, 7, 10, 10, VoxelTransport.DIFFUSE | 0x707070);
        room.lights = List.of(torch(false));
        var reference = new VoxelReference(room, DARK).converge(RECEIVERS, 65_536);
        assertTrue(reference.relativeChange() < 0.02);
        var field = solve(room, DARK);
        var lamp = mean(field, RECEIVERS);
        assertTrue(lamp[0] > lamp[1] && lamp[3] > lamp[4] && lamp[6] > lamp[7]);
        room.shutter(VoxelTransport.DIFFUSE | 0x707070);
        field.restart(room, DARK, false);
        while (!field.complete()) field.advance(1_500_000);
        assertArrayEquals(new double[9], mean(field, RECEIVERS));
        room.shutter(VoxelTransport.AIR);
        field.restart(room, DARK, false);
        while (!field.complete()) field.advance(1_500_000);
        assertArrayEquals(lamp, mean(field, RECEIVERS));
        room.lights = List.of();
        field.restart(room, DARK, true);
        while (!field.complete()) field.advance(1_500_000);
        assertArrayEquals(new double[9], mean(field, RECEIVERS));
    }

    @Test void lampReachesReceiverWithoutDirectVisibilityAroundCorner() throws Exception {
        var room = new Rooms();
        corner(room);
        room.lights = List.of(torch(false));
        var warmReference = new VoxelReference(room, DARK).converge(CORNER, 65_536);
        var warm = mean(solve(room, DARK), CORNER);
        assertArrayEquals(new double[3], Arrays.copyOf(warm, 3));
        assertTrue(warmReference.relativeChange() < 0.02);
        assertTrue(warmReference.incident()[6] > 0 && warm[6] > 0);
        room.lights = List.of(torch(true));
        var neutral = mean(solve(room, DARK), CORNER);
        assertTrue(warm[3] + warm[6] - warm[4] - warm[7] > neutral[3] + neutral[6] - neutral[4] - neutral[7]);
    }

    private static void corner(Rooms room) {
        room.fill(6, 10, 5, 7, 10, 10, VoxelTransport.DIFFUSE | 0x707070);
        room.fill(10, 6, 5, 10, 9, 8, VoxelTransport.DIFFUSE | 0x707070);
    }

    private static Emitter torch(boolean neutral) {
        float power = 2.2f * 14 / 15;
        if (neutral) {
            float luma = power * (0.2126f + 0.53f * 0.7152f + 0.20f * 0.0722f);
            return new Emitter(6.5, 6.65625, 7.5, luma, luma, luma);
        }
        return new Emitter(6.5, 6.65625, 7.5, power, power * 0.53f, power * 0.2f);
    }

    @Test void sunlightAndTorchAddInTheSameCacheAtBothQualityTiers() throws Exception {
        for (var quality : Quality.values()) {
            var room = new Rooms();
            double[] sunlight = mean(solve(room, SUN, quality), RECEIVERS);
            room.lights = List.of(torch(false));
            double[] torchlight = mean(solve(room, DARK, quality), RECEIVERS);
            var mixed = solve(room, SUN, quality);
            double[] together = mean(mixed, RECEIVERS);
            for (int channel = 0; channel < together.length; channel++) {
                // The higher orders settle to a 256th of each solve's own light, and so add to that step.
                double sum = sunlight[channel] + torchlight[channel];
                assertEquals(sum, together[channel], channel < 6 ? 3e-8 : sum / 256);
            }
            assertArrayEquals(new double[9], mean(mixed, WITNESS));
            room.shutter(VoxelTransport.DIFFUSE | 0x707070);
            mixed.restart(room, SUN, false);
            while (!mixed.complete()) mixed.advance(quality.sliceNs);
            assertArrayEquals(new double[9], mean(mixed, RECEIVERS));
            assertArrayEquals(new double[9], mean(mixed, WITNESS));
        }
    }

    @Test void sunlightPlacedAndTwoHeldSourcesAddAtBothTiersAndRespectShutter() throws Exception {
        for (var quality : Quality.values()) {
            var room = new Rooms();
            double[] sun = mean(solve(room, SUN, quality), RECEIVERS);
            room.lights = List.of(torch(false));
            double[] placed = mean(solve(room, DARK, quality), RECEIVERS);
            room.lights = List.of();
            room.held = List.of(new HeldLight(6.5, 6.65625, 7.5, 0.75f, 0.4f, 0.15f, 12),
                new HeldLight(7.0, 6.5, 8.5, 0.18f, 0.4f, 0.65f, 8));
            var heldField = solve(room, DARK, quality);
            double[] held = mean(heldField, RECEIVERS);
            assertTrue(held[0] > 0 && held[3] > 0 && held[6] > 0);
            if (quality == Quality.FULL) {
                var reference = new VoxelReference(room, DARK).converge(RECEIVERS, 65_536);
                assertTrue(reference.relativeChange() < 0.02);
                assertTrue(vectorError(held, reference.incident()) < 0.5);
            }
            long links = heldField.visibilityRebuilds(), rays = heldField.visibilityRays();
            room.lights = List.of(torch(false));
            heldField.restart(room, SUN, true);
            while (!heldField.complete()) heldField.advance(quality.sliceNs);
            double[] mixed = mean(heldField, RECEIVERS);
            double maxError = 0;
            for (int c = 0; c < mixed.length; c++) {
                double sum = sun[c] + placed[c] + held[c];
                maxError = Math.max(maxError, Math.abs(sum - mixed[c]));
                assertEquals(sum, mixed[c], c < 6 ? 3e-8 : sum / 256);
            }
            System.out.printf(Locale.ROOT, "%s held+placed+sun maximum patch additivity residual %.12g%n", quality, maxError);
            assertEquals(links, heldField.visibilityRebuilds());
            assertEquals(rays, heldField.visibilityRays());
            assertArrayEquals(new double[9], mean(heldField, WITNESS));
            room.shutter(VoxelTransport.DIFFUSE | 0x707070);
            heldField.restart(room, SUN, new DirtyRegions().blockColumn(8, 7));
            while (!heldField.complete()) heldField.advance(quality.sliceNs);
            assertArrayEquals(new double[9], mean(heldField, RECEIVERS));
            assertArrayEquals(new double[9], mean(heldField, WITNESS));
            System.out.printf("%s mixed closed shutter and sealed witness %s / %s%n",
                quality, Arrays.toString(mean(heldField, RECEIVERS)), Arrays.toString(mean(heldField, WITNESS)));
        }
    }

    @Test void voxelCornerAndUnknownCellsDoNotTransmit() {
        var ray = new VoxelTransport.Ray();
        Scene scene = new Scene() {
            public int cell(int x, int y, int z) {
                return x == 1 && z == 0 ? VoxelTransport.BLOCKER
                    : x > 1 ? VoxelTransport.UNKNOWN : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return false; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        assertEquals(VoxelTransport.OCCLUDED, ray.cast(scene, 0.5, 0.5, 0.5, 1, 0, 1, 2, false));
        assertEquals(VoxelTransport.OCCLUDED, ray.cast(scene, 0.5, 0.5, 1.5, 1, 0, 0, 4, true));
    }

    @Test void leavesLetPartOfTheSunThroughInBrokenPatches() {
        var ray = new VoxelTransport.Ray();
        // Two layers of leaves at y 4..5 over x, z 0..15; the column is open above them.
        Scene canopy = new Scene() {
            public int cell(int x, int y, int z) {
                return (y == 4 || y == 5) && x >= 0 && x < 16 && z >= 0 && z < 16 ? VoxelTransport.LEAVES : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return y > 5; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var sun = new Sun(Math.sin(Math.PI / 8), Math.cos(Math.PI / 8), 0, 1);
        int lit = 0, samples = 0, changes = 0;
        for (int i = 0; i < 30; i++) for (int j = 0; j < 30; j++) {
            double x = 1 + i / 3.0 + 1 / 6.0, z = 1 + j / 3.0 + 1 / 6.0;
            boolean through = ray.castSun(canopy, sun, x, 1.0001, z, 56, 1) == VoxelTransport.SKY;
            // A ray stopped by leaves keeps its own answer: it is not a partial block.
            assertEquals(!through, ray.fullCubeHit);
            assertEquals(through, ray.castSun(canopy, sun, x, 1.0001, z, 56, 1) == VoxelTransport.SKY);
            if (j > 0 && through != (ray.castSun(canopy, sun, x, 1.0001, z - 1 / 3.0, 56, 1) == VoxelTransport.SKY)) changes++;
            lit += through ? 1 : 0;
            samples++;
        }
        double share = (double) lit / samples;
        // The slanted path is a little over two blocks: about a quarter of the light gets through.
        assertTrue(share > 0.15 && share < 0.4, "share " + share);
        // The light falls in patches a third of a face across, not in whole-block squares.
        assertTrue(changes > samples / 6, "changes " + changes);
    }

    @Test void eachPartialBlockPassesItsOwnShareOfTheSun() {
        var ray = new VoxelTransport.Ray();
        var sun = new Sun(0, 1, 0, 1);
        double previous = 1;
        // Ice passes the most, then slime and stained glass, then leaves and honey.
        for (int material : new int[] {VoxelTransport.ICE, VoxelTransport.SLIME, VoxelTransport.LEAVES,
                                       VoxelTransport.HONEY}) {
            assertTrue(VoxelTransport.partial(material));
            Scene layer = new Scene() {
                public int cell(int x, int y, int z) { return y == 4 ? material : VoxelTransport.AIR; }
                public boolean openSky(int x, int y, int z) { return y > 4; }
                public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
            };
            int lit = 0, samples = 0;
            for (int i = 0; i < 60; i++) for (int j = 0; j < 60; j++) {
                boolean through = ray.castSun(layer, sun, i / 3.0 + 1 / 6.0, 1.0001, j / 3.0 + 1 / 6.0, 56, 1)
                    == VoxelTransport.SKY;
                assertTrue(ray.crossedPartial);
                assertEquals(!through, ray.fullCubeHit, "a stopped ray keeps its own answer");
                lit += through ? 1 : 0;
                samples++;
            }
            double share = (double) lit / samples;
            assertEquals(VoxelTransport.passRate(material), share, 0.06, "material " + material);
            assertTrue(share <= previous + 0.06);
            previous = share;
        }
        assertFalse(VoxelTransport.partial(VoxelTransport.AIR));
        assertFalse(VoxelTransport.partial(VoxelTransport.BLOCKER));
        assertFalse(VoxelTransport.partial(VoxelTransport.SHAPED));
        assertEquals(VoxelTransport.passRate(VoxelTransport.SLIME), VoxelTransport.passRate(VoxelTransport.STAINED_GLASS));
    }

    @Test void stainedGlassColoursTheSunItPasses() {
        int red = VoxelTransport.stainedGlass(0xB02E26);
        assertEquals(red, VoxelTransport.stainedGlass(0xB02E26), "one colour, one material");
        assertTrue(VoxelTransport.partial(red));
        assertEquals(1, VoxelTransport.passRate(red), "coloured glass filters, it has no gaps");
        assertTrue(VoxelTransport.transmittance(red, 0) > 0.6f && VoxelTransport.transmittance(red, 1) < 0.1f
            && VoxelTransport.transmittance(red, 2) < 0.1f, "one block of red keeps most red, little green or blue");
        var sun = new Sun(0, 1, 0, 1);
        double[] ratio = new double[3];
        // No glass, one layer, then two: the floor's beam keeps less green, and less again, for its red.
        for (int layers = 0; layers <= 2; layers++) {
            int top = layers;
            Scene roof = new Scene() {
                public int cell(int x, int y, int z) {
                    if (y == 0) return VoxelTransport.DIFFUSE | 0xffffff;
                    return y >= 4 && y < 4 + top ? red : VoxelTransport.AIR;
                }
                public boolean openSky(int x, int y, int z) { return y > 0; }
                public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
            };
            var ray = new VoxelTransport.Ray();
            float[] sources = new float[6];
            double r = 0, g = 0;
            int lit = 0;
            for (int x = 0; x < 30; x++) for (int z = 0; z < 30; z++) {
                ray.primary.begin(roof, sun, ray, x + 0.5, 1.0001, z + 0.5, 1, 0, List.of());
                ray.primary.writeSources(sources, 0);
                if (!ray.primary.sunlit()) continue;
                lit++;
                r += sources[0];
                g += sources[1];
                assertTrue(sources[0] >= sources[1] && sources[0] >= sources[2], "red stays the strongest");
                assertEquals(layers > 0, VoxelTransport.colouredBeam(sources[0], sources[1], sources[2], sun));
                assertEquals(layers > 0, ray.primary.colouredSun());
            }
            assertEquals(900, lit, "every face under the glass is lit");
            ratio[layers] = g / r;
        }
        double clear = ratio[0], once = ratio[1], twice = ratio[2];
        double filter = VoxelTransport.transmittance(red, 1) / (double) VoxelTransport.transmittance(red, 0);
        assertEquals(clear * filter, once, 1e-4 * clear);
        assertEquals(once * filter, twice, 1e-4 * once);

        // Glass of no known colour and the other partial blocks pass the Sun as it is.
        // The detail word gives the beam without colour: under coloured glass the centre's answer stands.
        Scene glass = new Scene() {
            public int cell(int x, int y, int z) { return y == 4 ? red : VoxelTransport.AIR; }
            public boolean openSky(int x, int y, int z) { return y > 0; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var lane = new VoxelTransport.Ray();
        int through = 0;
        for (int x = 0; x < 30; x++) {
            int hit = lane.castSun(glass, sun, x + 0.5, 1.0001, 0.5, 56, 1);
            if (hit != VoxelTransport.SKY) {
                assertTrue(VoxelTransport.laneLit(lane, hit, true, true), "a face lit through glass takes no dark lane");
                continue;
            }
            through++;
            assertTrue(lane.coloured());
            assertFalse(VoxelTransport.laneLit(lane, hit, false, false), "no white lane on a face in shade");
            assertTrue(VoxelTransport.laneLit(lane, hit, true, false));
        }
        assertTrue(through > 0);

        Scene plain = new Scene() {
            public int cell(int x, int y, int z) { return y == 4 ? VoxelTransport.STAINED_GLASS : VoxelTransport.AIR; }
            public boolean openSky(int x, int y, int z) { return y > 0; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var ray = new VoxelTransport.Ray();
        for (int x = 0; x < 10; x++) {
            if (ray.castSun(plain, sun, x + 0.5, 1.0001, 0.5, 56, 1) != VoxelTransport.SKY) continue;
            assertEquals(1, ray.keptRed);
            assertEquals(1, ray.keptGreen);
            assertEquals(1, ray.keptBlue);
        }
    }

    @Test void shadeUnderLeavesBreaksInThirdsOutOfTheCamerasCube() {
        // Ground at y = 0 and two layers of leaves at y 4..5 over x, z 2..13.
        Scene canopy = new Scene() {
            public int cell(int x, int y, int z) {
                if (y == 0) return VoxelTransport.DIFFUSE | 0xffffff;
                boolean under = x >= 2 && x < 14 && z >= 2 && z < 14;
                return under && (y == 4 || y == 5) ? VoxelTransport.LEAVES : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return y > (x >= 2 && x < 14 && z >= 2 && z < 14 ? 5 : 0); }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var bounds = new Domain(-8, -1, -8, 32);
        for (Quality quality : Quality.values()) {
            var field = new DiffuseField(canopy, bounds, detailBeam(0.4), quality);
            // The camera is far off: every face is out of its cube.
            field.sunDetail(200, 0, 200, 0);
            short[] image = finishImage(field, bounds, false);
            int broken = 0, open = 0;
            for (int x = 4; x < 12; x++) for (int z = 4; z < 12; z++) {
                int word = detailWord(image, bounds, x, 0, z, 1);
                if (word != 0) {
                    assertTrue(SunDetail.unbounded(word), "a mask out of the cube is not faded by it");
                    broken++;
                }
            }
            for (int x = -6; x < 0; x++) for (int z = -6; z < 0; z++) open += detailWord(image, bounds, x, 0, z, 1) != 0 ? 1 : 0;
            // The shade on the ground falls in patches a third of a face across, not in whole-block squares.
            assertTrue(broken > 16, quality + ": broken " + broken);
            assertEquals(0, open, "open ground far from leaves needs no mask");
        }
    }

    private static final Domain DETAIL_DOMAIN = new Domain(-2, -1, -2, 6);

    private static Scene roof(int blocker, int top, int receiver) {
        return new Scene() {
            public int cell(int x, int y, int z) {
                return y == 0 ? receiver : y == top && x < 1 ? blocker : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return y > (x < 1 ? top : 0); }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
    }

    private static Sun detailBeam(double slope) {
        double y = 1 / Math.sqrt(1 + slope * slope);
        return new Sun(slope * y, y, 0, 1, 1, 1, 1, 0, 0, 0, 0);
    }

    private static short[] finishImage(DiffuseField field, Domain bounds, boolean oneQuantum) {
        int stride = 6 * DiffuseField.LAYERS * 4;
        short[] image = new short[bounds.size() * bounds.size() * bounds.size() * stride];
        while (!field.complete()) {
            long rays = field.visibilityRays() + field.primaryRays();
            var bands = field.advance(oneQuantum ? 0 : 10_000_000);
            if (oneQuantum) assertTrue(field.visibilityRays() + field.primaryRays() - rays <= 1,
                "a subcell keeps the one-ray cooperative deadline");
            for (var band : bands) {
                int row = (band.y() * bounds.size() + band.z()) * bounds.size() * stride;
                System.arraycopy(band.texels(), 0, image, row, band.texels().length);
            }
        }
        return image;
    }

    private static int imageFace(Domain bounds, int x, int y, int z, int normal) {
        return bounds.face(x, y, z, normal) * DiffuseField.LAYERS * 4;
    }

    private static int detailWord(short[] image, Domain bounds, int x, int y, int z, int normal) {
        return (int) Float.float16ToFloat(image[imageFace(bounds, x, y, z, normal) + 11]);
    }

    private static void sameTransport(short[] center, short[] detail) {
        assertEquals(center.length, detail.length);
        for (int word = 0; word < center.length; word++) {
            if (word % (DiffuseField.LAYERS * 4) != 11) assertEquals(center[word], detail[word], "worker word " + word);
        }
    }

    @Test void aPostStopsOnlyTheRaysThatMeetItAndTheFloorUnderItSeesTheSky() {
        int post = VoxelTransport.shape(new float[]{.375f, 0, .375f, .625f, 1, .625f});
        assertEquals(post, VoxelTransport.shape(new float[]{.375f, 0, .375f, .625f, 1, .625f}));
        assertTrue(VoxelTransport.receives(post));
        Scene scene = new Scene() {
            public int cell(int x, int y, int z) {
                return y == 0 ? VoxelTransport.DIFFUSE | 0x808080 : x == 0 && y == 1 && z == 0 ? post : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return y > 0; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var ray = new VoxelTransport.Ray();
        // Level rays one block up: through the post, and past it through the same cell.
        assertEquals(VoxelTransport.OCCLUDED, ray.cast(scene, -1.5, 1.5, .5, 1, 0, 0, 4, false));
        assertTrue(ray.fullCubeHit);
        assertEquals(VoxelTransport.AIR, ray.cast(scene, -1.5, 1.5, .1, 1, 0, 0, 4, false));
        // From the floor under the post, straight up: the covered centre speaks for the rest of the face.
        assertEquals(VoxelTransport.SKY, ray.cast(scene, .5, 1.0001, .5, 0, 1, 0, 8, true));
        Sun light = detailBeam(.3);
        var field = new DiffuseField(scene, DETAIL_DOMAIN, light, Quality.FULL);
        finishImage(field, DETAIL_DOMAIN, false);
        float under = field.incident(0, 0, 0, 1)[0], open = field.incident(2, 0, 2, 1)[0];
        assertTrue(open > 0);
        assertEquals(open, under, .05f * open, "the floor under a post is lit as the floor beside it");
    }

    @Test void barsStopRaysAtTheirBoxesAndAreNotLitAsACube() {
        float[] boxes = {.4375f, 0, 0, .5625f, 1, 1};
        int bars = VoxelTransport.shape(boxes, false);
        assertFalse(VoxelTransport.receives(bars));
        assertTrue(VoxelTransport.open(bars));
        assertTrue(VoxelTransport.receives(VoxelTransport.shape(boxes)));
        Scene scene = new Scene() {
            public int cell(int x, int y, int z) {
                return y == 0 ? VoxelTransport.DIFFUSE | 0x808080 : x == 0 && y == 1 && z == 0 ? bars : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return y > 0; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var ray = new VoxelTransport.Ray();
        // Across the plate it stops; along it, beside the plate, it passes through the same cell.
        assertEquals(VoxelTransport.OCCLUDED, ray.cast(scene, -1.5, 1.5, .5, 1, 0, 0, 4, false));
        assertEquals(VoxelTransport.AIR, ray.cast(scene, .2, 1.5, -1.5, 0, 0, 1, 4, false));
        // The floor under the bars is a face like any other: the cell above it is open.
        assertTrue(VoxelTransport.exposed(scene, 0, 0, 0, 1));
    }

    @Test void lightIsStoredBySourceForAStrengthOfOne() {
        Scene scene = roof(VoxelTransport.DIFFUSE | 0xffffff, 3, VoxelTransport.DIFFUSE | 0x808080);
        double y = 1 / Math.sqrt(1.09);
        Sun noon = new Sun(.3 * y, y, 0, 1, 1, .9f, .8f, .5f, .6f, .8f, 1);
        Sun dusk = new Sun(.3 * y, y, 0, .25f, 1, .5f, .25f, .125f, .5f, .5f, 1);
        for (Quality quality : Quality.values()) {
            short[] bright = finishImage(new DiffuseField(scene, DETAIL_DOMAIN, noon, quality), DETAIL_DOMAIN, false);
            short[] dim = finishImage(new DiffuseField(scene, DETAIL_DOMAIN, dusk, quality), DETAIL_DOMAIN, false);
            float[] beam = {1, .9f, .8f}, sky = {.5f * .6f, .5f * .8f, .5f};
            int lit = 0;
            for (int at = 0; at < bright.length; at += DiffuseField.LAYERS * 4) for (int c = 0; c < 3; c++) {
                float total = Float.float16ToFloat(bright[at + c]);
                float fromBeam = Float.float16ToFloat(bright[at + 4 + c]), fromSky = Float.float16ToFloat(bright[at + 8 + c]);
                float lamps = Float.float16ToFloat(bright[at + 12 + c]);
                // The three layers give the whole light back at the strength it was solved for.
                assertEquals(total, beam[c] * fromBeam + sky[c] * fromSky + lamps, .002f + .002f * total);
                assertEquals(0, lamps, .002f + .002f * total, "no lamp is here");
                // A dimmer, redder Sun stores the same beam and sky layers.
                assertEquals(fromBeam, Float.float16ToFloat(dim[at + 4 + c]), .002f + .004f * fromBeam);
                assertEquals(fromSky, Float.float16ToFloat(dim[at + 8 + c]), .002f + .004f * fromSky);
                if (fromBeam > 0 && fromSky > 0) lit++;
            }
            assertTrue(lit > 0);
        }
    }

    @Test void thirdsOfABlockHaveBinaryEndpointsAndPreserveEveryTransportChannel() {
        Scene scene = roof(VoxelTransport.DIFFUSE | 0xffffff, 3, VoxelTransport.DIFFUSE | 0x808080);
        for (Quality quality : Quality.values()) {
            int lastCount = 0, changes = 0;
            for (int step = 0; step <= 18; step++) {
                Sun light = detailBeam(step * .03);
                var center = new DiffuseField(scene, DETAIL_DOMAIN, light, quality);
                var detailed = new DiffuseField(scene, DETAIL_DOMAIN, light, quality);
                detailed.sunDetail(0, 1, 0, step % SunDetail.KEYS);
                short[] before = finishImage(center, DETAIL_DOMAIN, false);
                short[] after = finishImage(detailed, DETAIL_DOMAIN, false);
                sameTransport(before, after);
                for (int y = -1; y < 5; y++) for (int z = -2; z < 4; z++) for (int x = -2; x < 4; x++) {
                    for (int face = 0; face < 6; face++) assertArrayEquals(center.incident(x, y, z, face), detailed.incident(x, y, z, face));
                }
                int at = imageFace(DETAIL_DOMAIN, 0, 0, 0, 1);
                boolean centerLit = Float.float16ToFloat(after[at + 3]) >= 3;
                int word = detailWord(after, DETAIL_DOMAIN, 0, 0, 0, 1);
                int mask = word == 0 ? (centerLit ? SunDetail.MASK : 0) : word & SunDetail.MASK;
                assertEquals(centerLit ? 1 : 0, mask >> SunDetail.CENTER & 1);
                int count = Integer.bitCount(mask);
                assertTrue(count == lastCount || count == lastCount + 3, "a straight edge advances one third at a time");
                if (count != lastCount) changes++;
                lastCount = count;
                double exactEdge = Math.clamp(1 - (3 - VoxelTransport.point(0, 1)) * step * .03, 0, 1);
                assertTrue(Math.abs(exactEdge - (1 - count / 9.0)) <= 1.0 / 6 + 1e-6);
                float beam = SunDetail.beam(light, 1, 0);
                for (int sample = 0; sample < 9; sample++) {
                    float shown = detailed.incident(0, 0, 0, 1)[0] + SunDetail.difference(word, sample) * beam;
                    assertEquals((mask >> sample & 1) * beam, shown, .0005f, "settled subcells are lit or shaded");
                }
            }
            assertEquals(9, lastCount);
            assertEquals(3, changes, "edge crossing spans multiple keys");
        }
    }

    @Test void detailWordsAndNearestSamplesAreExactInHalfFloat() {
        for (int key = 0; key < SunDetail.KEYS; key++) for (int mask = 1; mask < 511; mask++) {
            int word = SunDetail.word(mask, key);
            assertTrue(word > 0 && word < 2048);
            assertEquals(word, Float.float16ToFloat(Float.floatToFloat16(word)));
            assertEquals(key, SunDetail.key(word));
            assertEquals(0, SunDetail.difference(word, SunDetail.CENTER));
        }
        assertEquals(0, SunDetail.word(0, 3));
        assertEquals(0, SunDetail.word(511, 3));
        for (int v = 0; v < 3; v++) for (int u = 0; u < 3; u++) {
            assertEquals(v * 3 + u, SunDetail.sample((u + .5) / 3, (v + .5) / 3));
        }
    }

    @Test void partialMediumInsetAndUnknownBlockersCannotCreateDetailStrips() {
        for (Quality quality : Quality.values()) for (int blocker : new int[]{VoxelTransport.BLOCKER, VoxelTransport.INSET_TOP, VoxelTransport.UNKNOWN}) {
            for (double slope : new double[]{.2, .3}) {
                Scene scene = roof(blocker, 3, VoxelTransport.DIFFUSE | 0xffffff);
                var field = new DiffuseField(scene, DETAIL_DOMAIN, detailBeam(slope), quality);
                field.sunDetail(0, 1, 0, 3);
                short[] image = finishImage(field, DETAIL_DOMAIN, false);
                assertEquals(0, detailWord(image, DETAIL_DOMAIN, 0, 0, 0, 1), "partial-only edges copy the center bit");
            }
        }
        Scene inset = roof(VoxelTransport.DIFFUSE | 0xffffff, 3, VoxelTransport.INSET_TOP);
        var field = new DiffuseField(inset, DETAIL_DOMAIN, detailBeam(.3), Quality.FULL);
        field.sunDetail(0, 1, 0, 2);
        short[] image = finishImage(field, DETAIL_DOMAIN, false);
        assertEquals(0, detailWord(image, DETAIL_DOMAIN, 0, 0, 0, 1));
        assertEquals(Float.floatToFloat16(1), image[imageFace(DETAIL_DOMAIN, 0, 0, 0, 1) + 19]);
    }

    @Test void detailCubeIsInclusiveClippedAndFrozenUntilANewTicket() {
        Scene scene = roof(VoxelTransport.DIFFUSE | 0xffffff, 3, VoxelTransport.DIFFUSE | 0xffffff);
        for (Quality quality : Quality.values()) {
            var field = new DiffuseField(scene, DETAIL_DOMAIN, detailBeam(.3), quality);
            int radius = quality == Quality.FAST ? 8 : 12;
            field.sunDetail(-radius, -radius, -radius, 0);
            short[] image = finishImage(field, DETAIL_DOMAIN, false);
            assertTrue(detailWord(image, DETAIL_DOMAIN, 0, 0, 0, 1) != 0, "three-axis Chebyshev boundary is included");
            assertEquals(0, detailWord(image, DETAIL_DOMAIN, 0, 0, 1, 1), "outside in one tangent");
            assertThrows(IllegalStateException.class, () -> field.sunDetail(0, 0, 0, 0));
            field.restart(scene, detailBeam(.3), DirtyRegions.empty());
            field.sunDetail(-radius - 1, 0, 0, 1);
            image = finishImage(field, DETAIL_DOMAIN, false);
            assertEquals(0, detailWord(image, DETAIL_DOMAIN, 0, 0, 0, 1), "next ticket clears departing detail");
            var fresh = new DiffuseField(scene, DETAIL_DOMAIN, detailBeam(.3), quality);
            sameTransport(finishImage(fresh, DETAIL_DOMAIN, false), image);
        }
    }

    @Test void unchangedMixedMaskIsRepublishedWithEachNewSunIndex() {
        Scene scene = roof(VoxelTransport.DIFFUSE | 0xffffff, 3, VoxelTransport.DIFFUSE | 0xffffff);
        for (Quality quality : Quality.values()) {
            var field = new DiffuseField(scene, DETAIL_DOMAIN, detailBeam(.3), quality);
            field.sunDetail(0, 1, 0, 0);
            short[] before = finishImage(field, DETAIL_DOMAIN, false);
            long gathers = field.gatheredFaces();
            field.restart(scene, detailBeam(.3), DirtyRegions.empty());
            field.sunDetail(0, 1, 0, 3);
            field.restrictEditOutput(new java.util.BitSet());
            boolean received = false;
            while (!field.complete()) for (var band : field.advanceSparse(10_000_000, DiffuseField.PublicationPasses.WARM)) {
                if (band.y() != 1 || band.z() != 2) continue;
                assertTrue(band.requiresUpload(2));
                int offset = (2 * 6 + 1) * DiffuseField.LAYERS * 4;
                int word = (int) Float.float16ToFloat(band.texels()[offset + 11]);
                assertEquals(3, SunDetail.key(word));
                assertEquals(detailWord(before, DETAIL_DOMAIN, 0, 0, 0, 1) & 511, word & 511);
                received = true;
            }
            assertTrue(received);
            assertEquals(gathers, field.gatheredFaces(), "mask/index changes do not invalidate any bounce");
        }
    }

    @Test void footprintShortcutsUniformFacesAndResumesMixedRaysOneAtATime() {
        Scene open = new Scene() {
            public int cell(int x, int y, int z) { return y == 0 ? VoxelTransport.DIFFUSE | 0xffffff : VoxelTransport.AIR; }
            public boolean openSky(int x, int y, int z) { return y > 0; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        for (Quality quality : Quality.values()) {
            var field = new DiffuseField(open, DETAIL_DOMAIN, detailBeam(0), quality);
            field.sunDetail(0, 0, 0, 0);
            finishImage(field, DETAIL_DOMAIN, false);
            assertTrue(field.sunDetailCertified() > 0);
            assertEquals(0, field.sunDetailRays());
            Scene distant = roof(VoxelTransport.DIFFUSE | 0xffffff, 30, VoxelTransport.DIFFUSE | 0xffffff);
            field = new DiffuseField(distant, DETAIL_DOMAIN, detailBeam(.02), quality);
            field.sunDetail(0, 0, 0, 1);
            short[] image = finishImage(field, DETAIL_DOMAIN, true);
            assertTrue(detailWord(image, DETAIL_DOMAIN, 0, 0, 0, 1) != 0, "sun detail can reach beyond donor dependency bounds");
            assertTrue(field.sunDetailRays() > 0);
            field = new DiffuseField(distant, DETAIL_DOMAIN, DARK, quality);
            field.sunDetail(0, 0, 0, 2);
            finishImage(field, DETAIL_DOMAIN, false);
            assertEquals(0, field.sunDetailRays());
        }
    }

    @Test void rayClassifiesFullCubeSideContactsWithoutChangingTransport() {
        var ray = new VoxelTransport.Ray();
        for (int material : new int[]{VoxelTransport.DIFFUSE | 0xffffff, VoxelTransport.BLOCKER, VoxelTransport.INSET_TOP, VoxelTransport.UNKNOWN}) {
            Scene scene = new Scene() {
                public int cell(int x, int y, int z) { return x == 1 && z == 0 ? material : VoxelTransport.AIR; }
                public boolean openSky(int x, int y, int z) { return false; }
                public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
            };
            assertEquals(VoxelTransport.OCCLUDED, ray.cast(scene, .5, .5, .5, 1, 0, 1, 2, true));
            assertEquals(VoxelTransport.diffuse(material), ray.fullCubeHit);
            ray.cast(scene, .5, .5, 1.5, 0, 1, 0, 2, true);
            assertFalse(ray.fullCubeHit, "per-ray classification resets on the next exit");
        }
    }

    private static DiffuseField solve(Rooms room, Sun sun) {
        return solve(room, sun, Quality.FULL);
    }

    private static DiffuseField solve(Rooms room, Sun sun, Quality quality) {
        var field = new DiffuseField(room, DOMAIN, sun, quality);
        while (!field.complete()) field.advance(quality.sliceNs);
        return field;
    }

    private static double[] mean(DiffuseField field, List<Face> faces) {
        double[] mean = new double[9];
        for (Face f : faces) {
            var value = field.incident(f.x(), f.y(), f.z(), f.normal());
            for (int c = 0; c < 9; c++) mean[c] += value[c] / (double) faces.size();
        }
        return mean;
    }

    private static double vectorError(double[] got, double[] expected) {
        double error = 0, energy = 0;
        for (int c = 0; c < got.length; c++) {
            error += Math.pow(got[c] - expected[c], 2);
            energy += expected[c] * expected[c];
        }
        return Math.sqrt(error / energy);
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        boolean metrics = Arrays.asList(args).contains("--metrics");
        if (metrics) {
            System.out.println("condition\ttier\trepeat\tvector_error\tindirect_angle_deg\tref_samples\tslices\tp50_ms\tp95_ms\tmax_ms\tdirty_faces\themisphere_rays\tprimary_rays\tcore_bytes");
        } else System.out.println("condition\tsweep\tworker_calls\tvector_error\trelative_change\treference_samples\tdirect_RGB\tbounce1_RGB\tbounce2+_RGB\tbounce_R_G\tcore_bytes");
        for (String condition : List.of("sun_open", "sun_neutral", "sun_gray_world", "sun_shut", "sealed", "torch_open", "torch_shut", "torch_off", "torch_corner", "torch_corner_neutral")) {
            var room = new Rooms();
            if (condition.equals("sun_neutral")) room.fill(5, 6, 5, 5, 8, 10, VoxelTransport.DIFFUSE | 0x565656);
            if (condition.equals("sun_gray_world")) room.fill(5, 6, 5, 5, 8, 10, VoxelTransport.DIFFUSE | 0x4c4c4c);
            if (condition.endsWith("_shut")) room.shutter(VoxelTransport.DIFFUSE | 0x707070);
            boolean warm = condition.startsWith("torch");
            if (warm) room.fill(6, 10, 5, 7, 10, 10, VoxelTransport.DIFFUSE | 0x707070);
            boolean aroundCorner = condition.startsWith("torch_corner");
            if (aroundCorner) corner(room);
            if (warm && !condition.equals("torch_off")) {
                room.lights = List.of(torch(condition.endsWith("_neutral")));
            }
            Sun sun = warm ? DARK : SUN;
            List<Face> faces = condition.equals("sealed") ? WITNESS : aroundCorner ? CORNER : RECEIVERS;
            var reference = new VoxelReference(room, sun).converge(faces, 65_536);
            if (metrics) {
                for (var quality : Quality.values()) {
                    measureReference(condition, room, sun, faces, reference, quality, -1);
                    for (int repeat = 0; repeat < 3; repeat++) {
                        measureReference(condition, room, sun, faces, reference, quality, repeat);
                    }
                }
                continue;
            }
            print(condition, "reference", 0, reference, reference.incident(), 0);
            var field = new DiffuseField(room, DOMAIN, sun);
            int calls = 0, lastSweep = 0;
            while (!field.complete()) {
                field.advance(1_500_000);
                calls++;
                if (calls <= 32 && Integer.bitCount(calls) == 1) {
                    print(condition, "update-" + calls, calls, reference, mean(field, faces), 0);
                }
                if (lastSweep != field.completedSweeps()) {
                    lastSweep = field.completedSweeps();
                    print(condition, Integer.toString(lastSweep), calls, reference, mean(field, faces), field.bufferBytes());
                }
            }
            var fast = new DiffuseField(room, DOMAIN, sun, Quality.FAST);
            int fastCalls = 0;
            while (!fast.complete()) {
                fast.advance(Quality.FAST.sliceNs);
                fastCalls++;
            }
            print(condition, "fast-final", fastCalls, reference, mean(fast, faces), fast.bufferBytes());
            var volume = room.legacyVolume();
            byte[] legacyColor = new byte[24 * 24 * 24 * 12];
            byte[] coords = SunBounce.calculate(volume, legacyColor);
            double lift = 0, rg = 0;
            for (Face f : faces) {
                int i = DOMAIN.face(f.x(), f.y(), f.z(), f.normal());
                lift += Byte.toUnsignedInt(coords[i]) / (double) faces.size();
                rg += legacyColor[2*i] / (double) faces.size();
            }
            System.err.printf("%s\talpha24_mean_sky_coordinate_lift=%.6f\talpha24_mean_signed_rg_code=%.6f%n", condition, lift, rg);
        }
    }

    /** Standalone fixed-workload comparison. Excludes capture, field construction,
     * the independent Monte Carlo solve and per-slice statistics bookkeeping. */
    private static void measureReference(String condition, Rooms room, Sun sun, List<Face> faces,
                                         VoxelReference.Patch reference, Quality quality, int repeat) {
        var field = new DiffuseField(room, DOMAIN, sun, quality);
        var times = new java.util.ArrayList<Long>();
        while (!field.complete()) {
            long start = System.nanoTime();
            field.advance(quality.sliceNs);
            times.add(System.nanoTime() - start);
        }
        if (repeat < 0) return;
        double[] value = mean(field, faces);
        double error = vectorError(value, reference.incident());
        double angle = indirectAngle(value, reference.incident());
        long[] ns = times.stream().mapToLong(Long::longValue).sorted().toArray();
        System.out.printf(Locale.ROOT,
            "%s\t%s\t%d\t%.9f\t%.9f\t%d\t%d\t%.6f\t%.6f\t%.6f\t%d\t%d\t%d\t%d%n",
            condition, quality, repeat, Double.isNaN(error) ? 0 : error, angle, reference.samples(), ns.length,
            ns[(ns.length - 1) / 2] / 1e6, ns[(int) Math.ceil(ns.length * .95) - 1] / 1e6, ns[ns.length - 1] / 1e6,
            field.visibilityRebuilds(), field.visibilityRays(), field.primaryRays(), field.bufferBytes());
    }

    private static double indirectAngle(double[] a, double[] b) {
        double ax = a[3] + a[6], ay = a[4] + a[7], az = a[5] + a[8];
        double bx = b[3] + b[6], by = b[4] + b[7], bz = b[5] + b[8];
        if (ax == 0 && ay == 0 && az == 0 || bx == 0 && by == 0 && bz == 0) return Double.NaN;
        double cx = ay*bz - az*by, cy = az*bx - ax*bz, cz = ax*by - ay*bx;
        return Math.toDegrees(Math.atan2(Math.sqrt(cx*cx + cy*cy + cz*cz), ax*bx + ay*by + az*bz));
    }

    private static void print(String condition, String sweep, int calls, VoxelReference.Patch reference, double[] data, long bytes) {
        double error = vectorError(data, reference.incident());
        System.out.printf("%s\t%s\t%d\t%.6f\t%.6f\t%d\t%s\t%s\t%s\t%.6f\t%d%n", condition, sweep, calls,
            Double.isNaN(error) ? 0 : error, reference.relativeChange(), reference.samples(),
            Arrays.toString(Arrays.copyOfRange(data, 0, 3)), Arrays.toString(Arrays.copyOfRange(data, 3, 6)),
            Arrays.toString(Arrays.copyOfRange(data, 6, 9)), data[3] + data[6] - data[4] - data[7], bytes);
    }

    private static final class Rooms implements Scene {
        private final int[] cells = new int[24 * 24 * 24];
        private final int[] tops = new int[24 * 24];
        private List<Emitter> lights = List.of();
        private List<HeldLight> held = List.of();

        Rooms() throws Exception {
            try (var stream = VoxelTransportTest.class.getResourceAsStream("/transport/rooms.tsv");
                 var file = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                for (String line; (line = file.readLine()) != null;) {
                    if (line.startsWith("#")) continue;
                    String[] words = line.trim().split("\\s+");
                    int[] region = Arrays.stream(words, 3, 9).mapToInt(Integer::parseInt).toArray();
                    int material = words[1].equals("air") ? 0 : VoxelTransport.DIFFUSE | Integer.parseInt(words[2], 16);
                    fill(region[0], region[1], region[2], region[3], region[4], region[5], material);
                }
            }
        }

        void shutter(int material) {
            fill(8, 6, 5, 8, 9, 10, material);
        }

        void fill(int x0, int y0, int z0, int x1, int y1, int z1, int material) {
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    for (int y = y0; y <= y1; y++) cells[index(x, y, z)] = material;
                    int y = 23;
                    while (y >= 0 && cell(x, y, z) == 0) y--;
                    tops[x + 24 * z] = y;
                }
            }
        }

        private static int index(int x, int y, int z) { return x + 24 * (z + 24 * y); }

        @Override public int cell(int x, int y, int z) {
            return x < 0 || y < 0 || z < 0 || x >= 24 || y >= 24 || z >= 24 ? VoxelTransport.AIR : cells[index(x, y, z)];
        }

        @Override public boolean openSky(int x, int y, int z) {
            return x < 0 || z < 0 || x >= 24 || z >= 24 ? y > 10 : y > tops[x + 24 * z];
        }

        @Override public List<Emitter> emitters(int x, int y, int z) { return lights; }
        @Override public List<HeldLight> heldLights() { return held; }

        VoxelVolume legacyVolume() {
            var volume = new VoxelVolume(24, 24, 24, true);
            for (int z = 0; z < 24; z++) {
                for (int x = -36; x < 60; x++) {
                    volume.setHighestBlock(x, z, x < 0 || x >= 24 ? -1 : tops[x + 24 * z]);
                    if (x < 0 || x >= 24) continue;
                    for (int y = 0; y < 24; y++) {
                        int material = cell(x, y, z);
                        volume.set(x, y, z, material == 0 ? VoxelVolume.AIR : VoxelVolume.OPAQUE);
                        volume.setReflectance(x, y, z, material == 0 ? 0 : material | 0xff000000);
                    }
                }
            }
            return volume;
        }
    }
    @Test void directionalDetailKeepsTheRangeCutoffContactGuard() {
        Scene wall = new Scene() {
            public int cell(int x, int y, int z) {
                return x >= 2 || x == 0 && y == 0 && z == 0 ? VoxelTransport.DIFFUSE | 0xffffff : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return true; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        double dx = .9999 / (56 + 2e-11), dy = 55.5 / (56 - 2e-11);
        Sun light = new Sun(dx, dy, Math.sqrt(1 - dx * dx - dy * dy), 1, 1, 1, 1, 0, 0, 0, 0);
        var domain = new Domain(0, 0, 0, 1);
        for (Quality quality : Quality.values()) {
            var field = new DiffuseField(wall, domain, light, quality);
            field.sunDetail(0, 0, 0, 0);
            short[] image = finishImage(field, domain, true);
            int word = detailWord(image, domain, 0, 0, 0, 5);
            assertEquals(365, word, "the two off-center Y rows clear the conservative center contact");
            assertEquals(0, field.incident(0, 0, 0, 5)[0]);
            var center = new DiffuseField(wall, domain, light, quality);
            sameTransport(finishImage(center, domain, false), image);
        }
    }

    @Test void detailUsesTheSameTangentOrderOnWallsAndNegativeWorldCoordinates() {
        var domain = new Domain(-5, -5, -5, 9);
        for (int normal = 1; normal < 6; normal++) {
            final int face = normal;
            int axis = face < 2 ? 1 : face < 4 ? 2 : 0;
            int sign = (face & 1) == 0 ? -1 : 1;
            Scene rotated = new Scene() {
                public int cell(int x, int y, int z) {
                    int h = sign * ((axis == 0 ? x : axis == 1 ? y : z) + 1);
                    int u = (axis == 0 ? y : x) + 1;
                    return h == 0 || h == 3 && u < 1 ? VoxelTransport.DIFFUSE | 0xffffff : VoxelTransport.AIR;
                }
                public boolean openSky(int x, int y, int z) { return cell(x, y, z) == VoxelTransport.AIR; }
                public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
            };
            double length = Math.sqrt(1.1), u = .3 / length, v = .1 / length, h = sign / length;
            Sun light = axis == 0 ? new Sun(h, u, v, 1) : axis == 1 ? new Sun(u, h, v, 1) : new Sun(u, v, h, 1);
            for (Quality quality : Quality.values()) {
                var field = new DiffuseField(rotated, domain, light, quality);
                field.sunDetail(-1, -1, -1, 2);
                short[] image = finishImage(field, domain, false);
                assertEquals(438, detailWord(image, domain, -1, -1, -1, face) & 511, "face " + face);
                assertEquals(0, detailWord(image, domain, -1, -1, -1, face ^ 1), "away-facing normal");
            }
        }
    }

    @Test void certifiedSkyExitsStayClearAndDirtyGeometryResetsTheFootprintCache() {
        int[] cutoff = {99};
        Scene scene = new Scene() {
            public int cell(int x, int y, int z) {
                if (y >= 4) return VoxelTransport.UNKNOWN;
                return y == 0 || y == 3 && x < cutoff[0] ? VoxelTransport.DIFFUSE | 0xffffff : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return y > (x < cutoff[0] ? 3 : 0); }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        for (Quality quality : Quality.values()) {
            cutoff[0] = 99;
            var field = new DiffuseField(scene, DETAIL_DOMAIN, detailBeam(.2), quality);
            field.sunDetail(0, 0, 0, 0);
            assertEquals(0, detailWord(finishImage(field, DETAIL_DOMAIN, false), DETAIL_DOMAIN, 0, 0, 0, 1));
            cutoff[0] = 1;
            field.restart(scene, detailBeam(.2), DirtyRegions.all());
            field.sunDetail(0, 0, 0, 1);
            short[] image = finishImage(field, DETAIL_DOMAIN, false);
            assertEquals(292, detailWord(image, DETAIL_DOMAIN, 0, 0, 0, 1) & 511,
                "the clear offset lanes exit UNKNOWN only through certified open sky");
            var fresh = new DiffuseField(scene, DETAIL_DOMAIN, detailBeam(.2), quality);
            sameTransport(finishImage(fresh, DETAIL_DOMAIN, false), image);
        }
    }

    @Test void boundedSkyExitSkipsAllLanesButAChangedDiagonalBlockerStillCastsItsShadow() {
        boolean[] blocker = {false};
        Scene scene = new Scene() {
            public int cell(int x, int y, int z) {
                if (blocker[0] && x == 1 && y == 4 && z == 1) return VoxelTransport.DIFFUSE | 0xffffff;
                if (y >= 4) return VoxelTransport.UNKNOWN;
                return y == 0 ? VoxelTransport.DIFFUSE | 0xffffff : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) {
                return y > 0 && y < 4 && (!blocker[0] || x != 1 || z != 1);
            }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        double length = Math.sqrt(1 + 2 * .15 * .15);
        var light = new Sun(.15 / length, 1 / length, .15 / length, 1, 1, 1, 1, 0, 0, 0, 0);
        var bounds = new Domain(0, 0, 0, 1);
        for (Quality quality : Quality.values()) {
            blocker[0] = false;
            var field = new DiffuseField(scene, bounds, light, quality);
            field.sunDetail(0, 0, 0, 0);
            short[] open = finishImage(field, bounds, false);
            assertEquals(1, field.sunDetailCandidates());
            assertEquals(1, field.sunDetailCertified());
            assertEquals(0, field.sunDetailRays(), "uniform UNKNOWN exits keep the lit center bit");
            sameTransport(finishImage(new DiffuseField(scene, bounds, light, quality), bounds, false), open);

            blocker[0] = true;
            field.restart(scene, light, DirtyRegions.all());
            field.sunDetail(0, 0, 0, 1);
            short[] blocked = finishImage(field, bounds, true);
            assertEquals(8, field.sunDetailRays(), "one known diagonal neighbour defeats the certificate");
            assertEquals(255, detailWord(blocked, bounds, 0, 0, 0, 1) & SunDetail.MASK,
                "only the upper-right lane reaches the diagonal blocker");
            sameTransport(finishImage(new DiffuseField(scene, bounds, light, quality), bounds, false), blocked);

            blocker[0] = false;
            field.restart(scene, light, DirtyRegions.all());
            field.sunDetail(0, 0, 0, 2);
            short[] restored = finishImage(field, bounds, false);
            assertEquals(8, field.sunDetailRays(), "the newly uniform exit adds no lane rays");
            assertEquals(2, field.sunDetailCertified());
            assertEquals(0, detailWord(restored, bounds, 0, 0, 0, 1));
            sameTransport(open, restored);
        }
    }

    @Test void unknownCertificatesRequireAllEightNeighboursOnEveryFacePlane() {
        int[] known = {99, 99, 99, VoxelTransport.AIR};
        Scene scene = new Scene() {
            public int cell(int x, int y, int z) {
                return x == known[0] && y == known[1] && z == known[2] ? known[3] : VoxelTransport.UNKNOWN;
            }
            public boolean openSky(int x, int y, int z) { return false; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        int[][] tangentU = {{1, 0, 0}, {1, 0, 0}, {0, 1, 0}};
        int[][] tangentV = {{0, 0, 1}, {0, 1, 0}, {0, 0, 1}};
        var footprint = new SunFootprint();
        for (int normal = 0; normal < 6; normal++) {
            for (int u = -1; u <= 1; u++) for (int v = -1; v <= 1; v++) {
                if (u == 0 && v == 0) continue;
                for (int material : new int[]{VoxelTransport.AIR, VoxelTransport.BLOCKER, VoxelTransport.DIFFUSE | 0xffffff}) {
                    known[0] = known[1] = known[2] = 99;
                    footprint.bind(scene, false);
                    footprint.begin(scene, normal);
                    assertEquals(VoxelTransport.UNKNOWN, footprint.cell(0, 0, 0));
                    assertTrue(footprint.uniform);
                    for (int axis = 0; axis < 3; axis++) {
                        known[axis] = u * tangentU[normal / 2][axis] + v * tangentV[normal / 2][axis];
                    }
                    known[3] = material;
                    footprint.bind(scene, false);
                    footprint.begin(scene, normal);
                    assertEquals(VoxelTransport.UNKNOWN, footprint.cell(0, 0, 0));
                    assertFalse(footprint.uniform, "mixed UNKNOWN footprint " + normal + "/" + u + "," + v);
                }
            }
        }
    }

}
