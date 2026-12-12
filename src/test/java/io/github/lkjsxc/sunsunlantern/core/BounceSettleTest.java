package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

/** The last bounce order goes on until it settles: what it adds over the fixed sweeps, and what it must not add. */
final class BounceSettleTest {
    private static final Domain DOMAIN = new Domain(0, 0, 0, 24);
    private static final Sun NOON = new Sun(0, 1, 0, 1), DARK = new Sun(0, 1, 0, 0);
    private static final int STONE = 0x7d7d7d, SAND = 0xdbcfa3, QUARTZ = 0xebe5de;

    /** Ground up to y 9 of one material, with a room 16 by 4 by 6 inside it. */
    private static final class Ground implements Scene {
        final int[] cells = new int[24 * 24 * 24];
        final int[] tops = new int[24 * 24];
        List<Emitter> lights = List.of();

        Ground(int colour) {
            fill(0, 0, 0, 23, 9, 23, VoxelTransport.DIFFUSE | colour);
            fill(3, 4, 9, 18, 7, 14, VoxelTransport.AIR);
        }

        /** A hole 3 by 4 through the roof over the room's near end. */
        Ground aperture() {
            fill(3, 8, 10, 5, 9, 13, VoxelTransport.AIR);
            return this;
        }

        Ground torch() {
            float power = 2.2f * 14 / 15;
            lights = List.of(new Emitter(4.5, 5.65625, 11.5, power, power * 0.53f, power * 0.2f));
            return this;
        }

        void fill(int x0, int y0, int z0, int x1, int y1, int z1, int material) {
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    for (int y = y0; y <= y1; y++) cells[x + 24 * (z + 24 * y)] = material;
                    int y = 23;
                    while (y >= 0 && cell(x, y, z) == 0) y--;
                    tops[x + 24 * z] = y;
                }
            }
        }

        @Override public int cell(int x, int y, int z) {
            return x < 0 || y < 0 || z < 0 || x >= 24 || y >= 24 || z >= 24 ? VoxelTransport.AIR : cells[x + 24 * (z + 24 * y)];
        }
        @Override public boolean openSky(int x, int y, int z) {
            return x < 0 || z < 0 || x >= 24 || z >= 24 ? y > 9 : y > tops[x + 24 * z];
        }
        @Override public List<Emitter> emitters(int x, int y, int z) { return lights; }
    }

    private static DiffuseField solve(Scene scene, Sun sun, Quality quality, boolean settle) {
        var field = new DiffuseField(scene, DOMAIN, sun, quality);
        if (!settle) field.fixedBounces();
        while (!field.complete()) field.advance(quality.sliceNs);
        return field;
    }

    /** Mean light on the floor from x0 to x1: all of it, then the part that bounced. */
    private static double[] floor(DiffuseField field, int x0, int x1) {
        double all = 0, bounced = 0;
        int count = 0;
        for (int x = x0; x <= x1; x++) {
            for (int z = 9; z <= 14; z++, count++) {
                float[] light = field.incident(x, 3, z, 1);
                for (int c = 0; c < 9; c++) {
                    all += light[c] / 3;
                    if (c >= 3) bounced += light[c] / 3;
                }
            }
        }
        return new double[] {all / count, bounced / count};
    }

    @Test void settledLightAddsWhatTheFixedSweepsLeftOut() {
        for (boolean lamp : new boolean[] {false, true}) {
            for (int colour : new int[] {STONE, SAND, QUARTZ}) {
                for (Quality quality : Quality.values()) {
                    var scene = lamp ? new Ground(colour).torch() : new Ground(colour).aperture();
                    Sun sun = lamp ? DARK : NOON;
                    var fixed = solve(scene, sun, quality, false);
                    long start = System.nanoTime();
                    var settled = solve(scene, sun, quality, true);
                    long ns = System.nanoTime() - start;
                    double[] nearFixed = floor(fixed, 7, 11), nearSettled = floor(settled, 7, 11);
                    double[] deepFixed = floor(fixed, 13, 18), deepSettled = floor(settled, 13, 18);
                    System.out.printf(Locale.ROOT,
                        "settle %s %06x %s: mid floor %.5f -> %.5f (x%.3f), deep floor %.5f -> %.5f (x%.3f), passes %d, gathers %d, %.1f ms%n",
                        lamp ? "torch" : "aperture", colour, quality, nearFixed[0], nearSettled[0], nearSettled[0] / nearFixed[0],
                        deepFixed[0], deepSettled[0], deepSettled[0] / deepFixed[0],
                        settled.settlePasses(), settled.settleGathers(), ns / 1e6);
                    // Nothing is taken away, and the sweeps' own light is where the settled light starts.
                    for (int x = 3; x <= 18; x++) {
                        for (int z = 9; z <= 14; z++) {
                            float[] before = fixed.incident(x, 3, z, 1), after = settled.incident(x, 3, z, 1);
                            for (int c = 0; c < 6; c++) assertEquals(before[c], after[c]);
                            for (int c = 6; c < 9; c++) assertTrue(after[c] >= before[c]);
                        }
                    }
                    // Dark stone had little left to give, a pale room a good part of its light.
                    double gain = deepSettled[0] / deepFixed[0];
                    if (colour == STONE) assertTrue(gain < 1.02, "stone " + gain);
                    if (colour == QUARTZ) assertTrue(gain > 1.10, "quartz " + gain);
                }
            }
        }
    }

    @Test void aSealedRoomStaysBlackAndALampTakenAwayLeavesNoLight() {
        var scene = new Ground(QUARTZ);
        var field = solve(scene, NOON, Quality.FULL, true);
        assertEquals(0, floor(field, 3, 18)[0]);
        scene.torch();
        field.restart(scene, NOON, false);
        while (!field.complete()) field.advance(1_500_000);
        assertTrue(floor(field, 13, 18)[0] > 0);
        scene.lights = List.of();
        field.restart(scene, NOON, false);
        while (!field.complete()) field.advance(1_500_000);
        assertEquals(0, floor(field, 3, 18)[0]);
    }

    @Test void aSolveOnAFinishedOneSettlesOnTheSameLight() {
        var scene = new Ground(QUARTZ).aperture();
        var field = solve(scene, NOON, Quality.FULL, true);
        double first = floor(field, 13, 18)[0];
        // The same world again: no face has cause to move.
        long gathers = field.settleGathers();
        field.restart(scene, NOON, true);
        while (!field.complete()) field.advance(1_500_000);
        assertEquals(first, floor(field, 13, 18)[0]);
        assertEquals(gathers, field.settleGathers());
        // The lamp comes and goes: the light comes back to where it was, to the bit.
        scene.torch();
        field.restart(scene, NOON, true);
        while (!field.complete()) field.advance(1_500_000);
        assertTrue(floor(field, 13, 18)[0] > first);
        scene.lights = List.of();
        field.restart(scene, NOON, true);
        while (!field.complete()) field.advance(1_500_000);
        assertEquals(first, floor(field, 13, 18)[0]);
    }

    private static double farFloor(CoarseField field, int x0, int x1) {
        double all = 0;
        int count = 0;
        for (int x = x0; x <= x1; x++) {
            for (int z = 9; z <= 14; z++, count++) {
                float[] light = field.incident(x, 3, z, 1);
                for (int c = 0; c < 9; c++) all += light[c] / 3;
            }
        }
        return all / count;
    }

    private static CoarseField far(Scene scene, Sun sun, Quality quality, boolean settle) {
        var field = new CoarseField(scene, new CoarseField.Bounds(0, 0, 0, 24, 24, 24), sun, quality);
        if (!settle) field.fixedBounces();
        while (!field.complete()) field.advance(1_000_000);
        return field;
    }

    @Test void fixedFarSweepsKeepTheBeamAndDaylightSeparateWhenATorchIsPresent() {
        var beam = new Sun(0, 1, 0, 1, NOON.red(), NOON.green(), NOON.blue(), 0, 0, 0, 0);
        for (Quality quality : Quality.values()) {
            var scene = new Ground(QUARTZ).aperture();
            // Fixed sweeps give each combination exactly the same number of iterations.
            var sun = far(scene, beam, quality, false).snapshot().samples();
            var daylight = far(scene, NOON, quality, false).snapshot().samples();
            var lit = far(scene.torch(), NOON, quality, false).snapshot().samples();
            assertEquals(sun.size(), lit.size());
            assertEquals(daylight.size(), lit.size());
            assertTrue(lit.stream().anyMatch(p -> !p.higherBounce().equals(p.celestialHigher())));
            assertTrue(lit.stream().anyMatch(p -> !p.celestialHigher().equals(p.solarHigher())));
            for (int i = 0; i < lit.size(); i++) {
                var patch = lit.get(i);
                assertEquals(sun.get(i).firstBounce(), patch.solarFirst());
                assertEquals(sun.get(i).higherBounce(), patch.solarHigher());
                assertEquals(daylight.get(i).firstBounce(), patch.celestialFirst());
                assertEquals(daylight.get(i).higherBounce(), patch.celestialHigher());
                assertEquals(sun.get(i).higherBounce(), daylight.get(i).solarHigher());
            }
        }
    }

    @Test void aReusedBankForgetsWhichGroupsMovedInThePreviousSolve() {
        var bank = new CoarseFieldBuffers();
        var bounds = new CoarseField.Bounds(0, 0, 0, 24, 24, 24);
        var warm = new CoarseField(new Ground(QUARTZ).aperture().torch(), bounds, DARK, Quality.FULL, 0, bank);
        while (!warm.complete()) warm.advance(1_000_000);
        assertTrue(warm.settlePasses() > 0);
        warm.park();

        // Stone settles sooner. Stale movement can change the light without changing the pass count.
        var scene = new Ground(STONE).aperture();
        var reused = new CoarseField(scene, bounds, NOON, Quality.FAST, 0, bank);
        while (!reused.complete()) reused.advance(1_000_000);
        var fresh = far(scene, NOON, Quality.FAST, true);
        assertTrue(fresh.settlePasses() > 0);
        assertEquals(fresh.settlePasses(), reused.settlePasses());
        var expected = fresh.snapshot().samples();
        var actual = reused.snapshot().samples();
        assertEquals(expected.size(), actual.size());
        for (int i = 0; i < expected.size(); i++) assertEquals(expected.get(i), actual.get(i));
    }

    @Test void theFarSolverSettlesAsTheNearOneDoes() {
        for (int colour : new int[] {STONE, SAND, QUARTZ}) {
            for (Quality quality : Quality.values()) {
                var scene = new Ground(colour).aperture();
                var fixed = far(scene, NOON, quality, false);
                var settled = far(scene, NOON, quality, true);
                double near = floor(solve(scene, NOON, quality, true), 13, 18)[0];
                double before = farFloor(fixed, 13, 18), after = farFloor(settled, 13, 18);
                System.out.printf(Locale.ROOT, "settle far aperture %06x %s: deep floor %.5f -> %.5f (x%.3f), near solver %.5f, passes %d%n",
                    colour, quality, before, after, after / before, near, settled.settlePasses());
                assertTrue(after >= before);
                if (colour == STONE) assertTrue(after / before < 1.02);
                if (colour == QUARTZ) assertTrue(after / before > 1.10);
            }
        }
        var sealed = far(new Ground(QUARTZ), NOON, Quality.FULL, true);
        assertEquals(0, farFloor(sealed, 3, 18));
    }
}
