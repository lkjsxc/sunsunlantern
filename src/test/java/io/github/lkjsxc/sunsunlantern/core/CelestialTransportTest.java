package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransportPacing.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;

/** The same 32-cube two-room fixture used by the GI-core pacing witness. */
final class CelestialTransportTest {
    private record Face(int x, int y, int z, int n, boolean sealed) {}
    private static final float[] BLACK = new float[9];

    private static List<Face> faces(Rooms scene) {
        var faces = new ArrayList<Face>();
        for (int x = 0; x < 32; x++) for (int y = 0; y < 32; y++) for (int z = 0; z < 32; z++) {
            if (!VoxelTransport.diffuse(scene.cell(x, y, z))) continue;
            for (int n = 0; n < 6; n++) {
                if (!VoxelTransport.exposed(scene, x, y, z, n)) continue;
                int px = x + VoxelTransport.DX[n], py = y + VoxelTransport.DY[n], pz = z + VoxelTransport.DZ[n];
                boolean sealed = px > 22 && px < 29 && py > 3 && py < 10 && pz > 20 && pz < 27;
                faces.add(new Face(x, y, z, n, sealed));
            }
        }
        assertTrue(faces.stream().anyMatch(Face::sealed));
        return faces;
    }

    private static void finish(DiffuseField f, Quality q, List<Long> times) {
        int slices = 0;
        while (!f.complete()) {
            long start = System.nanoTime();
            var bands = f.advance(q.sliceNs);
            times.add(System.nanoTime() - start);
            assertTrue(bands.size() <= 8);
            assertTrue(++slices < 25000, "no bounded progress");
        }
    }

    private static double[] bounce(DiffuseField f, List<Face> faces) {
        double[] rgb = new double[3];
        int count = 0;
        for (var face : faces) {
            var r = f.incident(face.x, face.y, face.z, face.n);
            if (face.sealed) assertArrayEquals(BLACK, r);
            else {
                for (float x : r) assertTrue(Float.isFinite(x) && x >= 0);
                for (int c = 0; c < 3; c++) rgb[c] += r[3 + c] + r[6 + c];
                count++;
            }
        }
        for (int c = 0; c < 3; c++) rgb[c] /= count;
        return rgb;
    }

    private static void keyframe(Quality quality, long tick, CelestialState state, VoxelTransport.Sun gi,
                                 double[] rgb) {
        double sa = azimuth(state.sunX(), state.sunZ()), se = elevation(state.sunY());
        double ma = azimuth(state.moonX(), state.moonZ()), me = elevation(state.moonY());
        System.out.printf(Locale.ROOT,
            "%s %d sun %.6f %.6f moon %.6f %.6f phase %d %.9f %s exactRGB %.9f %.9f %.9f giRGB %.9f %.9f %.9f bounce %.12g %.12g %.12g%n",
            quality, tick, sa, se, ma, me, state.phaseIndex(), state.illuminatedFraction(), state.primaryBody(),
            state.primaryPower() * state.primaryRed(), state.primaryPower() * state.primaryGreen(),
            state.primaryPower() * state.primaryBlue(), gi.power()*gi.red(), gi.power()*gi.green(), gi.power()*gi.blue(),
            rgb[0], rgb[1], rgb[2]);
    }

    private static double azimuth(double x, double z) {
        return (Math.toDegrees(Math.atan2(x, -z)) + 360) % 360;
    }

    private static double elevation(double y) {
        return Math.toDegrees(Math.asin(Math.max(-1, Math.min(1, y))));
    }

    @Test void terrainDaylightIlluminatesRoofShadeOnlyThroughVisibleSky() {
        var noon = CelestialModel.evaluate(6000, 0, 0, 0);
        var source = noon.transport();
        assertTrue(source.power() > noon.primaryPower());
        assertTrue(source.skyPower() > noon.skyPower());
        assertEquals(0.90f, source.skyPower(), 1e-6f);
        assertEquals(0, noon.terrainNightWeight());

        VoxelTransport.Scene roof = new VoxelTransport.Scene() {
            public int cell(int x, int y, int z) { return y == 1 ? VoxelTransport.BLOCKER : VoxelTransport.AIR; }
            public boolean openSky(int x, int y, int z) { return y > 1; }
            public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var ray = new VoxelTransport.Ray();
        float[] light = new float[3];
        VoxelTransport.direct(roof, source, ray, .5, .001, .5, 1, .5f, light, 0);
        assertArrayEquals(new float[]{source.skyPower() * .5f * source.skyRed(),
            source.skyPower() * .5f * source.skyGreen(), source.skyPower() * .5f * source.skyBlue()}, light);
        assertTrue(light[0] < light[1] && light[1] < light[2]);
        VoxelTransport.direct(roof, source, ray, .5, .001, .5, 1, 0, light, 0);
        assertArrayEquals(new float[3], light);
    }

    @Test void leavesGlowOnTheSideTurnedFromTheSun() {
        var source = CelestialModel.evaluate(6000, 0, 0, 0).transport();
        int[] block = {VoxelTransport.LEAVES};
        boolean[] covered = {false};
        VoxelTransport.Scene tree = new VoxelTransport.Scene() {
            public int cell(int x, int y, int z) {
                return y == 1 ? block[0] : y == 2 && covered[0] ? VoxelTransport.BLOCKER : VoxelTransport.AIR;
            }
            public boolean openSky(int x, int y, int z) { return y > (covered[0] ? 2 : 1); }
            public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        assertTrue(VoxelTransport.receives(VoxelTransport.LEAVES));
        var ray = new VoxelTransport.Ray();
        float[] light = new float[3];
        // The underside of a block of leaves in the Sun: no sky reaches it, and it is lit by what its top takes.
        VoxelTransport.direct(tree, source, ray, .5, VoxelTransport.point(1, -1), .5, 0, 0, light, 0);
        float glow = VoxelTransport.LEAF_GLOW * (float) source.y() * source.power();
        assertArrayEquals(new float[]{glow * source.red(), glow * source.green(), glow * source.blue()}, light, 1e-6f);
        assertTrue(light[1] > 0);
        // Leaves under a roof have no Sun to pass on, and stone passes none.
        covered[0] = true;
        VoxelTransport.direct(tree, source, ray, .5, VoxelTransport.point(1, -1), .5, 0, 0, light, 0);
        assertArrayEquals(new float[3], light);
        covered[0] = false;
        block[0] = VoxelTransport.BLOCKER;
        VoxelTransport.direct(tree, source, ray, .5, VoxelTransport.point(1, -1), .5, 0, 0, light, 0);
        assertArrayEquals(new float[3], light);
    }

    @Test void nightTerrainSkyIlluminatesOpenDirectionsEvenAtNewMoon() {
        var full = CelestialModel.evaluate(18000, 0, 0, 0);
        var newMoon = CelestialModel.evaluate(114000, 0, 0, 0);
        var storm = CelestialModel.evaluate(114000, 0, 1, 1);
        assertEquals(1, full.terrainNightWeight());
        assertEquals(1, newMoon.terrainNightWeight());
        assertTrue(full.transport().power() > 0);
        assertEquals(0, newMoon.transport().power());
        assertTrue(newMoon.transport().skyPower() > newMoon.skyPower());
        assertTrue(full.transport().skyPower() > newMoon.transport().skyPower());
        assertTrue(storm.transport().skyPower() < newMoon.transport().skyPower());
    }

    @Test void changingCelestialSourceReusesEveryLinkAndKeepsSealedRoomBlack() {
        for (var quality : Quality.values()) {
            var scene = new Rooms();
            var faces = faces(scene);
            var s = new CelestialState();
            var key = new CelestialGiKey();
            key.update(CelestialModel.evaluate(0, 0, 0, 0, s));
            var field = new DiffuseField(scene, START, key.transport(), quality);
            var times = new ArrayList<Long>();
            finish(field, quality, times);
            times.clear(); // exclude cold topology build
            long links = field.visibilityRebuilds(), rays = field.visibilityRays(), primary = field.primaryRays();
            int updates = 0;
            double[] prior = bounce(field, faces), noon = null, sunset = null, night = null;
            double maxStep = 0;
            // Continuous one-tick time, not a sequence of frozen or freshly constructed fields.
            for (int t = 0; t <= 24000; t++) {
                CelestialModel.evaluate(t, 0, 0, 0, s);
                boolean changed = key.update(s);
                if (changed) {
                    field.restart(scene, key.transport(), DirtyRegions.empty());
                    finish(field, quality, times);
                    updates++;
                    var next = bounce(field, faces);
                    for (int c = 0; c < 3; c++) maxStep = Math.max(maxStep, Math.abs(next[c] - prior[c]));
                    prior = next;
                    assertEquals(links, field.visibilityRebuilds());
                    assertEquals(rays, field.visibilityRays());
                }
                if (t == 0 || t == 1500 || t == 3000 || t == 6000 || t == 10500 || t == 11160
                    || t == 12000 || t == 12480 || t == 12960 || t == 18000 || t == 23999 || t == 24000) {
                    keyframe(quality, t, s, key.transport(), prior);
                    if (t == 6000) noon = prior;
                    if (t == 11160) sunset = prior;
                    if (t == 18000) night = prior;
                }
            }
            assertEquals(200, updates);
            assertNotNull(noon); assertNotNull(sunset); assertNotNull(night);
            assertTrue(noon[0] > 0 && sunset[0] > 0 && night[2] > 0);
            assertTrue(sunset[0] / sunset[2] > noon[0] / noon[2], "warm sunset " + Arrays.toString(sunset));
            assertTrue(night[2] / night[0] > noon[2] / noon[0], "cool night " + Arrays.toString(night));
            assertTrue(maxStep < 0.015, "mean bounce step " + maxStep);
            for (int phase = 1; phase < 8; phase++) {
                long t = phase * 24000L + 18000;
                CelestialModel.evaluate(t, 0, 0, 0, s);
                assertTrue(key.update(s));
                field.restart(scene, key.transport(), DirtyRegions.empty());
                finish(field, quality, times);
                updates++;
                keyframe(quality, t, s, key.transport(), bounce(field, faces));
                assertEquals(links, field.visibilityRebuilds());
                assertEquals(rays, field.visibilityRays());
            }
            long[] ns = times.stream().mapToLong(Long::longValue).sorted().toArray();
            System.out.printf(Locale.ROOT,
                "%s source updates %d slices %d p50 %.6fms p95 %.6fms max %.6fms max mean bounce step %.12g rebuilds %d hemisphere %d primary %d%n",
                quality, updates, ns.length, ns[(ns.length - 1)/2]/1e6, ns[(int)Math.ceil(ns.length*.95)-1]/1e6,
                ns[ns.length-1]/1e6, maxStep, field.visibilityRebuilds()-links, field.visibilityRays()-rays,
                field.primaryRays()-primary);
        }
    }
}
