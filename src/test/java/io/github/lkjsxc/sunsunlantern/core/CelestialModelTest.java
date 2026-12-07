package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

final class CelestialModelTest {
    private static final double EPS = 2e-12;

    private static double dot(double ax, double ay, double az, double bx, double by, double bz) {
        return ax * bx + ay * by + az * bz;
    }

    private static double sunDot(CelestialState a, CelestialState b) {
        return dot(a.sunX(), a.sunY(), a.sunZ(), b.sunX(), b.sunY(), b.sunZ());
    }

    private static double moonDot(CelestialState a, CelestialState b) {
        return dot(a.moonX(), a.moonY(), a.moonZ(), b.moonX(), b.moonY(), b.moonZ());
    }

    private static void unit(double x, double y, double z) {
        assertEquals(1, dot(x, y, z, x, y, z), EPS);
    }

    private static void bounded(float x) {
        assertTrue(Float.isFinite(x) && x >= 0 && x <= 1.2f);
    }

    @Test void everyTickOfEightDayCycleIsFiniteUnitAndContinuous() {
        var a = new CelestialState();
        var b = new CelestialState();
        CelestialModel.evaluate(-1, 0, 0, 0, a);
        double maxDelta = 0;
        for (int tick = 0; tick <= CelestialModel.CYCLE_TICKS; tick++) {
            CelestialModel.evaluate(tick, 0, 0, 0, b);
            unit(b.sunX(), b.sunY(), b.sunZ());
            unit(b.moonX(), b.moonY(), b.moonZ());
            unit(b.crescentX(), b.crescentY(), b.crescentZ());
            assertTrue(b.illuminatedFraction() >= 0 && b.illuminatedFraction() <= 1);
            assertEquals((tick / 24000) % 8, b.phaseIndex());
            assertEquals(1 - 2 * b.illuminatedFraction(),
                dot(b.sunX(), b.sunY(), b.sunZ(), b.moonX(), b.moonY(), b.moonZ()), EPS);
            assertEquals(0, dot(b.moonX(), b.moonY(), b.moonZ(), b.crescentX(), b.crescentY(), b.crescentZ()), EPS);
            if (Math.abs(Math.sin(b.phaseAngle())) > 1e-7) {
                assertEquals(Math.abs(Math.sin(b.phaseAngle())),
                    dot(b.sunX(), b.sunY(), b.sunZ(), b.crescentX(), b.crescentY(), b.crescentZ()), EPS);
            }
            assertTrue(sunDot(a, b) > 0.99999995);
            assertTrue(moonDot(a, b) > 0.99999995);
            for (float x : new float[]{b.daylight(), b.sunPower(), b.moonPower(), b.sunRed(), b.sunGreen(),
                b.sunBlue(), b.skyPower(), b.skyRed(), b.skyGreen(), b.skyBlue(), b.zenithRed(),
                b.zenithGreen(), b.zenithBlue(), b.horizonRed(), b.horizonGreen(), b.horizonBlue()}) bounded(x);
            // Exact frame consumers and the unquantized GI adapter share caster direction and tint.
            var source = b.transport();
            assertEquals(b.primaryX(), source.x());
            assertEquals(b.primaryY(), source.y());
            assertEquals(b.primaryZ(), source.z());
            assertEquals(b.primaryRed(), source.red());
            assertEquals(b.primaryGreen(), source.green());
            assertEquals(b.primaryBlue(), source.blue());
            assertTrue(Float.isFinite(source.skyPower()) && source.skyPower() >= b.skyPower());
            if (b.primaryBody() == CelestialState.Body.SUN) {
                assertEquals(b.sunX(), source.x()); assertEquals(b.sunY(), source.y()); assertEquals(b.sunZ(), source.z());
                assertEquals(0, b.moonPower());
                assertTrue(Float.isFinite(source.power()) && source.power() >= b.sunPower());
                if (b.sunPower() == 0) assertEquals(0, source.power());
            } else {
                assertEquals(b.moonX(), source.x()); assertEquals(b.moonY(), source.y()); assertEquals(b.moonZ(), source.z());
                assertEquals(0, b.sunPower());
                assertEquals(b.moonPower(), source.power());
            }
            if (source.power() > 0) assertTrue(source.y() > CelestialModel.MIN_DIRECT_Y);
            if (a.primaryBody() != b.primaryBody()) {
                assertEquals(0, a.primaryPower());
                assertEquals(0, b.primaryPower());
            }
            // Track maximum one-tick directional/ambient radiance-vector component change,
            // including the zero-strength caster handoff (not the direction at zero energy).
            for (int c = 0; c < 3; c++) {
                double ar = a.primaryPower() * tint(a, c), br = b.primaryPower() * tint(b, c);
                maxDelta = Math.max(maxDelta, Math.abs(ar - br));
                maxDelta = Math.max(maxDelta, Math.abs(ar * a.primaryX() - br * b.primaryX()));
                maxDelta = Math.max(maxDelta, Math.abs(ar * a.primaryY() - br * b.primaryY()));
                maxDelta = Math.max(maxDelta, Math.abs(ar * a.primaryZ() - br * b.primaryZ()));
                maxDelta = Math.max(maxDelta, Math.abs(a.skyPower() * sky(a,c) - b.skyPower() * sky(b,c)));
            }
            var tmp = a; a = b; b = tmp;
        }
        assertTrue(maxDelta < 0.0017, "max one-tick radiance delta = " + maxDelta);
        System.out.println("eight-day max one-tick radiance delta = " + maxDelta);
    }

    private static float tint(CelestialState s, int c) {
        return c == 0 ? s.primaryRed() : c == 1 ? s.primaryGreen() : s.primaryBlue();
    }
    private static float sky(CelestialState s, int c) {
        return c == 0 ? s.skyRed() : c == 1 ? s.skyGreen() : s.skyBlue();
    }

    @Test void worldTimeReductionAndFractionalRolloverPreserveExactState() {
        for (long tick : new long[]{Long.MIN_VALUE, Long.MAX_VALUE, -1_000_000_000L, -192001, -24000,
                                    -1, 0, 23999, 24000, 192000, 1_000_000_000L}) {
            var a = CelestialModel.evaluate(tick, 0.25, 0.23f, 0.65f);
            var b = CelestialModel.evaluate(Math.floorMod(tick, CelestialModel.CYCLE_TICKS), 0.25, 0.23f, 0.65f);
            assertEquals(a.transport(), b.transport());
            assertEquals(a.moonX(), b.moonX()); assertEquals(a.moonY(), b.moonY()); assertEquals(a.moonZ(), b.moonZ());
            assertEquals(a.phaseIndex(), b.phaseIndex());
            assertEquals(a.illuminatedFraction(), b.illuminatedFraction());
        }
        for (long day = -8; day <= 8; day++) {
            long boundary = day * 24000;
            assertEquals(CelestialModel.evaluate(boundary - 1, 1, 0, 0).transport(),
                CelestialModel.evaluate(boundary, 0, 0, 0).transport());
            assertEquals(CelestialModel.evaluate(boundary, -0.25, 0, 0).transport(),
                CelestialModel.evaluate(boundary - 1, 0.75, 0, 0).transport());
            var a = CelestialModel.evaluate(boundary - 1, 0.999, 0, 0);
            var b = CelestialModel.evaluate(boundary, 0.001, 0, 0);
            assertTrue(sunDot(a, b) > 1 - 1e-12);
            assertTrue(moonDot(a, b) > 1 - 1e-12);
        }
        // Day-only wrapped time cannot recover the phase; an eight-day wrapped
        // counter (or a total dayTime) can, including arbitrary partial offsets.
        assertEquals(CelestialModel.evaluate(-1, 1, 0, 0).transport(),
            CelestialModel.evaluate(192000, 0, 0, 0).transport());
        assertEquals(CelestialModel.evaluate(0, 192000.25, 0, 0).transport(),
            CelestialModel.evaluate(0, 0.25, 0, 0).transport());
        assertThrows(IllegalArgumentException.class, () -> CelestialModel.evaluate(0, Double.NaN, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> CelestialModel.evaluate(0, 0, Float.POSITIVE_INFINITY, 0));
    }

    @Test void inclinedArcAndEightPhaseKeyframesHaveExpectedGeometry() {
        var dawn = CelestialModel.evaluate(0, 0, 0, 0);
        var noon = CelestialModel.evaluate(6000, 0, 0, 0);
        var dusk = CelestialModel.evaluate(12000, 0, 0, 0);
        var midnight = CelestialModel.evaluate(18000, 0, 0, 0);
        assertEquals(1, dawn.sunX(), EPS); assertEquals(0, dawn.sunY(), EPS);
        assertEquals(-1, dusk.sunX(), EPS); assertEquals(0, dusk.sunY(), EPS);
        assertEquals(65, Math.toDegrees(Math.asin(noon.sunY())), EPS);
        assertTrue(noon.sunZ() > 0.4);
        assertEquals(-noon.sunY(), midnight.sunY(), EPS);
        assertEquals(-noon.sunZ(), midnight.sunZ(), EPS);
        assertEquals(noon.sunY(), CelestialModel.evaluate(6000 + 100000L * 24000, 0, 0, 0).sunY());
        double last = 1;
        boolean dayMoon = false, twilightMoon = false;
        for (int phase = 0; phase < 8; phase++) {
            var s = CelestialModel.evaluate(phase * 24000L + 12000, 0, 0, 0);
            assertEquals(phase, s.phaseIndex());
            assertEquals((1 + Math.cos(phase * Math.PI / 4)) / 2, s.illuminatedFraction(), EPS);
            double separation = Math.acos(Math.max(-1, Math.min(1,
                dot(s.sunX(), s.sunY(), s.sunZ(), s.moonX(), s.moonY(), s.moonZ()))));
            assertEquals(Math.abs(Math.PI - phase * Math.PI / 4), separation, 1e-7);
            if (phase <= 4) assertTrue(s.illuminatedFraction() <= last + EPS);
            else assertTrue(s.illuminatedFraction() > last);
            last = s.illuminatedFraction();
            // Signed displacement from the solar plane is nontrivial at quarters.
            if (phase == 2 || phase == 6) {
                double n = -Math.sin(Math.toRadians(25)) * s.moonY() + Math.cos(Math.toRadians(25)) * s.moonZ();
                assertEquals(Math.sin(Math.toRadians(6)), Math.abs(n), EPS);
            }
            for (int t = 0; t < 24000; t += 60) {
                var m = CelestialModel.evaluate(phase * 24000L + t, 0, 0, 0);
                if (phase == 3 || phase == 5) {
                    dayMoon |= m.sunY() > 0.2 && m.moonY() > 0.2 && m.illuminatedFraction() > 0.01;
                    twilightMoon |= Math.abs(m.sunY()) < 0.1 && m.moonY() > 0.05 && m.illuminatedFraction() > 0.01;
                }
            }
        }
        assertTrue(dayMoon && twilightMoon);
        // Near full at first evening; waning quarter later in the night; waxing earlier.
        assertEquals(0, CelestialModel.evaluate(12000, 0, 0, 0).moonY(), EPS);
        assertTrue(CelestialModel.evaluate(12600, 0, 0, 0).moonY() > 0);
        assertTrue(CelestialModel.evaluate(21000 + 2 * 24000, 0, 0, 0).moonY() > 0);
        assertTrue(CelestialModel.evaluate(12000 + 6 * 24000, 0, 0, 0).moonY() > 0);
    }

    @Test void weatherAttenuatesAndGiKeyRetainsStableSources() {
        var s = new CelestialState();
        var clear = CelestialModel.evaluate(6000, 0, 0, 0);
        var storm = CelestialModel.evaluate(6000, 0, 1, 1);
        assertTrue(storm.sunPower() < clear.sunPower());
        assertTrue(storm.skyPower() < clear.skyPower());
        assertEquals(clear.sunX(), storm.sunX()); assertEquals(clear.sunY(), storm.sunY()); assertEquals(clear.sunZ(), storm.sunZ());
        assertEquals(storm.transport(), CelestialModel.evaluate(6000, 0, 2, 8).transport());
        var key = new CelestialGiKey();
        assertTrue(key.update(CelestialModel.evaluate(0, 0, 0.5f, 0.5f, s)));
        var first = key.transport();
        for (int i = 1; i <= 90; i++) {
            assertFalse(key.update(CelestialModel.evaluate(i, 0, 0.51f, 0.49f, s)));
            assertSame(first, key.transport());
        }
        assertTrue(key.update(CelestialModel.evaluate(91, 0, 0.53f, 0.5f, s)));
        assertEquals(1, key.timeBin());
        assertEquals(17, key.rainBin());
        var second = key.transport();
        for (int i = 40; i < 90; i++) {
            assertFalse(key.update(CelestialModel.evaluate(i, 0, 0.52f, 0.5f, s)));
            assertSame(second, key.transport());
        }
        key = new CelestialGiKey();
        int updates = 0;
        for (int tick = -100; tick <= CelestialModel.CYCLE_TICKS + 100; tick++) {
            CelestialModel.evaluate(tick, 0, 0, 0, s);
            if (key.update(s)) updates++;
            var q = key.transport();
            // If the cached body differs during handoff, both powers must be zero.
            double d = dot(q.x(), q.y(), q.z(), s.primaryX(), s.primaryY(), s.primaryZ());
            if (q.power() > 0 || s.primaryPower() > 0) assertTrue(d > Math.cos(Math.toRadians(2)));
            if (d < 0.9) {
                assertEquals(0, q.power());
                assertEquals(0, s.primaryPower());
            }
        }
        assertTrue(updates >= 1600 && updates <= 1604, "update count " + updates);
    }
}
