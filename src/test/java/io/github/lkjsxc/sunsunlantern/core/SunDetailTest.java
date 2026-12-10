package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.SunDetail.Region;
import org.junit.jupiter.api.Test;

final class SunDetailTest {
    @Test void twoBoundaryRowsFadeContinuouslyWithoutChangingTheInnerCube() {
        for (int radius : new int[] {8, 12}) {
            var region = new Region(0, 0, 0, radius);
            assertEquals(1, SunDetail.fade(region, radius - 1, .5, .5));
            assertEquals(.75f, SunDetail.fade(region, radius - .5, .5, .5));
            assertEquals(.25f, SunDetail.fade(region, radius + .5, .5, .5));
            assertEquals(0, SunDetail.fade(region, radius + 1, .5, .5));
            assertEquals(0, SunDetail.fade(region, -radius, .5, .5));
            assertEquals(0, SunDetail.fade(region, radius + 2, .5, .5));
            assertEquals(1, SunDetail.fadeMean(region, radius - 2, 0, 0, 1));
            assertEquals(.75f, SunDetail.fadeMean(region, radius - 1, 0, 0, 1));
            assertEquals(.25f, SunDetail.fadeMean(region, radius, 0, 0, 1));
            assertEquals(0, SunDetail.fadeMean(region, radius + 1, 0, 0, 1));
            assertEquals(.75f, SunDetail.fadeMean(region, -radius + 1, 0, 0, 1));
            assertEquals(.25f, SunDetail.fadeMean(region, -radius, 0, 0, 1));
        }
        assertEquals(4 * 48, SunDetail.UNIFORM_BYTES);
    }

    @Test void cornersAndNormalDistanceUseTheSameChebyshevCubeOnEveryFace() {
        for (int radius : new int[] {8, 12}) {
            var region = new Region(-17, 11, -31, radius);
            for (int normal = 0; normal < 6; normal++) {
                var outer = face(region, normal, radius, radius, 0);
                var inner = face(region, normal, radius - 1, radius - 1, 0);
                assertEquals(1f / 6, fadeMean(region, outer, normal), 1e-7);
                assertEquals(2f / 3, fadeMean(region, inner, normal), 1e-7);
                var negative = face(region, normal, -radius, -radius, 0);
                assertEquals(1f / 6, fadeMean(region, negative, normal), 1e-7);
                int side = normal & 1;
                assertEquals(.5f, fadeMean(region, face(region, normal, 0, 0, radius - side), normal));
                assertEquals(0, fadeMean(region, face(region, normal, 0, 0, radius + 1 - side), normal));
            }
        }
    }

    @Test void lookupMovesOneBinaryEdgeAndExpandsTheCenterWithoutAmplitudeFading() {
        int right = SunDetail.word(292, 0);
        for (float weight : new float[]{0, .125f, .25f, .5f, .75f, 1}) {
            double edge = .5 + .5 / (1 + 2 * weight);
            int crossings = 0;
            float prior = 0;
            for (int i = 0; i < 2048; i++) {
                double u = (i + .5) / 2048;
                float shown = SunDetail.difference(right, SunDetail.sample(u, .5, weight));
                assertTrue(shown == 0 || shown == 1, "a settled endpoint never makes a gray wedge");
                assertEquals(u >= edge ? 1 : 0, shown);
                if (shown != prior) crossings++;
                prior = shown;
            }
            assertEquals(weight == 0 ? 0 : 1, crossings, "one moving edge");
        }
        for (double u : new double[]{0, .1, .25, .5, .75, .9, 1}) {
            for (double v : new double[]{0, .1, .25, .5, .75, .9, 1}) {
                assertEquals(SunDetail.CENTER, SunDetail.sample(u, v, 0));
                assertEquals(SunDetail.sample(u, v), SunDetail.sample(u, v, 1));
            }
        }
        assertEquals(0, SunDetail.sample(.25 - 1e-6, .25 - 1e-6, .5f));
        assertEquals(SunDetail.CENTER, SunDetail.sample(.25 + 1e-6, .75 - 1e-6, .5f));
        assertEquals(8, SunDetail.sample(.75 + 1e-6, .75 + 1e-6, .5f));
    }

    @Test void movedLookupAreaMatchesAnalyticBandEdgesInsteadOfAnAmplitudeProduct() {
        var region = new Region(0, 0, 0, 8);
        int left = SunDetail.word(73, 0), right = SunDetail.word(292, 3);
        int centerColumn = SunDetail.word(146, 1);
        double outerStrip = (5 - Math.sqrt(17)) / 4;
        assertEquals(outerStrip, SunDetail.meanDifference(left, region, 8, 0, 0, 1), .0015);
        assertEquals(0, SunDetail.meanDifference(right, region, 8, 0, 0, 1));
        assertEquals(-outerStrip, SunDetail.meanDifference(centerColumn, region, 8, 0, 0, 1), .0015);
        assertEquals(0, SunDetail.meanDifference(left, region, -8, 0, 0, 1));
        assertEquals(outerStrip, SunDetail.meanDifference(right, region, -8, 0, 0, 1), .0015);
        assertEquals((1 - Math.log(2)) / 2, SunDetail.meanDifference(right, region, 0, 0, 8, 1), .0015);
        assertNotEquals(SunDetail.meanDifference(left) * SunDetail.fadeMean(region, 8, 0, 0, 1),
            SunDetail.meanDifference(left, region, 8, 0, 0, 1), .01);
        for (int word : new int[]{left, right, centerColumn}) {
            assertEquals(SunDetail.meanDifference(word),
                SunDetail.meanDifference(word, region, 0, 0, 0, 1));
            assertEquals(0, SunDetail.meanDifference(word, region, 9, 0, 0, 1));
        }
    }

    @Test void constantNormalWeightHasAnExactExpandedCenterFootprintOnAllFaces() {
        for (int radius : new int[]{8, 12}) {
            var region = new Region(-17, 11, -31, radius);
            for (int normal = 0; normal < 6; normal++) {
                int[] block = face(region, normal, 0, 0, radius - (normal & 1));
                int word = SunDetail.word(16, normal % SunDetail.KEYS);
                assertEquals(.5f, fadeMean(region, block, normal));
                assertEquals(-.75f, SunDetail.meanDifference(word, region, block[0], block[1], block[2], normal));
            }
        }
    }

    @Test void ticketCameraMovesTheWholeFadeAndNullRetainsUnfadedControls() {
        var original = new Region(-17, 11, -31, 8);
        var moved = new Region(original.x(), original.y(), original.z() + 2, 8);
        int x = original.x(), y = original.y(), z = original.z() + 8;
        assertEquals(.25f, SunDetail.fadeMean(original, x, y, z, 1));
        assertEquals(1, SunDetail.fadeMean(moved, x, y, z, 1));
        int word = SunDetail.word(292, 2);
        assertEquals(SunDetail.meanDifference(word, original, x, y, z, 1),
            SunDetail.meanDifference(word, moved, x, y, z + 2, 1));
        assertEquals(1, SunDetail.fade(null, -1e9, 1e9, 0));
        for (int normal = 0; normal < 6; normal++) {
            assertEquals(1, SunDetail.fadeMean(null, -123, 456, -789, normal));
            for (int mask = 1; mask < SunDetail.MASK; mask++) {
                int encoded = SunDetail.word(mask, normal % SunDetail.KEYS);
                assertEquals(SunDetail.meanDifference(encoded),
                    SunDetail.meanDifference(encoded, null, -123, 456, -789, normal));
            }
            assertEquals(0, SunDetail.meanDifference(0, original, x, y, z, normal));
        }
    }

    @Test void bandQuadratureMatchesAnIndependentDenseBinaryLookupIntegral() {
        for (int radius : new int[] {8, 12}) {
            var region = new Region(-33, -49, -65, radius);
            int[][] offsets = {{radius - 1, radius - 1}, {radius, radius},
                {radius, radius - 1}, {-radius, radius}, {radius - 1, 0}};
            for (int normal = 0; normal < 6; normal++) for (int[] offset : offsets) {
                int[] block = face(region, normal, offset[0], offset[1], 0);
                int word = SunDetail.word(normal % 2 == 0 ? 292 : 438, normal % SunDetail.KEYS);
                double[] numeric = numeric(region, block, normal, word);
                assertEquals(numeric[0], fadeMean(region, block, normal), 4e-6,
                    "full face " + radius + "/" + normal + "/" + offset[0] + "," + offset[1]);
                assertEquals(numeric[1], SunDetail.meanDifference(word, region, block[0], block[1], block[2], normal),
                    .003, "mask face " + radius + "/" + normal + "/" + offset[0] + "," + offset[1]);
            }
        }
    }

    private static float fadeMean(Region region, int[] block, int normal) {
        return SunDetail.fadeMean(region, block[0], block[1], block[2], normal);
    }

    private static int[] face(Region region, int normal, int u, int v, int n) {
        return switch (normal / 2) {
            case 0 -> new int[] {region.x() + u, region.y() + n, region.z() + v};
            case 1 -> new int[] {region.x() + u, region.y() + v, region.z() + n};
            default -> new int[] {region.x() + n, region.y() + u, region.z() + v};
        };
    }

    /** Midpoint quadrature independently evaluates point distances, without area clipping. */
    private static double[] numeric(Region region, int[] block, int normal, int word) {
        int steps = 384, axis = normal / 2, side = normal % 2;
        double total = 0, correction = 0;
        for (int j = 0; j < steps; j++) for (int i = 0; i < steps; i++) {
            double u = (i + .5) / steps, v = (j + .5) / steps;
            double x = block[0] + (axis == 2 ? side : u);
            double y = block[1] + (axis == 0 ? side : axis == 2 ? u : v);
            double z = block[2] + (axis == 1 ? side : v);
            double distance = Math.max(Math.abs(x - (region.x() + .5)),
                Math.max(Math.abs(y - (region.y() + .5)), Math.abs(z - (region.z() + .5))));
            double fade = Math.max(0, Math.min(1, (region.radius() + .5 - distance) * .5));
            // Solve the moving boundary directly, independently of the q mapping.
            double half = .5 / (1 + 2 * fade);
            int iu = u < .5 - half ? 0 : u < .5 + half ? 1 : 2;
            int iv = v < .5 - half ? 0 : v < .5 + half ? 1 : 2;
            int bit = iu + 3 * iv;
            total += fade;
            correction += (word >>> bit & 1) - (word >>> 4 & 1);
        }
        return new double[] {total / (steps * steps), correction / (steps * steps)};
    }

    @Test void anUnboundedWordKeepsItsMaskKeyAndCentre() {
        int word = SunDetail.word(292 | 1 << SunDetail.CENTER, 3, true);
        assertTrue(SunDetail.unbounded(word));
        assertEquals(3, SunDetail.key(word));
        assertEquals(1, SunDetail.center(word));
        assertEquals(word, (int) Float.float16ToFloat(Float.floatToFloat16(word)), "exact in binary16");
        var region = new SunDetail.Region(0, 0, 0, 2);
        // Far out of the Region a bounded word fades to its centre; an unbounded one keeps its thirds.
        assertEquals(0, SunDetail.meanDifference(SunDetail.word(292 | 1 << SunDetail.CENTER, 3), region, 40, 0, 0, 1));
        assertEquals(SunDetail.meanDifference(-word), SunDetail.meanDifference(word, region, 40, 0, 0, 1), 1e-6);
        assertEquals(0, SunDetail.word(0, 1, true));
    }
}
