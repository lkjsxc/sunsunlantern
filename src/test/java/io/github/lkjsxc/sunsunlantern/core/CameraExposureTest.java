package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransportPacing.*;

import java.util.Arrays;
import java.util.Locale;
import org.junit.jupiter.api.Test;

final class CameraExposureTest {
    private static void meter(CameraExposure exposure, float r, float g, float b) {
        exposure.beginMetering();
        assertTrue(exposure.addSample(r, g, b, true));
    }

    @Test void timeIntegrationAndAsymmetry() {
        var coarse = new CameraExposure();
        var fine = new CameraExposure();
        for (float luminance : new float[] {0.8f, 0.001f, 0.04f, 0.8f}) {
            meter(coarse, luminance, luminance, luminance);
            meter(fine, luminance, luminance, luminance);
            for (int i = 0; i < 10; i++) coarse.update(0.1);
            for (int i = 0; i < 100; i++) fine.update(0.01);
            assertEquals(coarse.ev(), fine.ev(), 1e-12);
            assertEquals(coarse.gain(), fine.gain(), 1e-6f);
        }

        var dark = new CameraExposure();
        meter(dark, 0, 0, 0);
        dark.update(0.35);
        var bright = new CameraExposure();
        meter(bright, 4, 4, 4);
        bright.update(0.35);
        assertEquals(4 * -Math.expm1(-0.35 / 2.5), dark.ev(), 1e-12);
        assertEquals(-4 * -Math.expm1(-1), bright.ev(), 1e-12);
        assertTrue(-bright.ev() > 4 * dark.ev());
    }

    @Test void invalidatedCoverageDoesNotCauseAnExposureSpike() {
        var exposure = new CameraExposure();
        meter(exposure, 0.8f, 0.6f, 0.4f);
        exposure.update(100);
        double before = exposure.ev();
        float gain = exposure.gain();
        exposure.beginMetering();
        for (int i = 0; i < 100; i++) assertFalse(exposure.addSample(0, 0, 0, false));
        assertEquals(0, exposure.acceptedSamples());
        assertTrue(Double.isNaN(exposure.meanLuminance()));
        exposure.update(0.016);
        exposure.update(1000);
        assertEquals(before, exposure.ev());
        assertEquals(gain, exposure.gain());
        // Trustworthy, genuinely dark geometry may adapt, but at the dark rate.
        meter(exposure, 0, 0, 0);
        exposure.update(0.016);
        assertTrue(exposure.ev() > before && exposure.ev() - before < 0.05);
        exposure.update(100);
        assertEquals(CameraExposure.MAX_EV, exposure.ev());
        exposure.reset();
        assertEquals(0, exposure.ev());
        assertEquals(1, exposure.gain());
        assertEquals(0, exposure.acceptedSamples());
        exposure.update(100);
        assertEquals(0, exposure.ev());
    }

    @Test void boundedMeterRejectsInvalidValuesAndDt() {
        var exposure = new CameraExposure();
        assertFalse(exposure.addSample(Float.NaN, 0, 0, true));
        assertFalse(exposure.addSample(0, Float.POSITIVE_INFINITY, 0, true));
        assertFalse(exposure.addSample(0, 0, -0.1f, true));
        for (int i = 3; i < CameraExposure.MAX_SAMPLES; i++)
            assertTrue(exposure.addSample(0.2f, 0.2f, 0.2f, true));
        assertFalse(exposure.addSample(4, 4, 4, true));
        assertEquals(CameraExposure.MAX_SAMPLES - 3, exposure.acceptedSamples());
        assertEquals(0.2, exposure.meanLuminance(), 1e-8);
        exposure.update(1);
        double before = exposure.ev();
        for (double dt : new double[] {-1, 0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY})
            exposure.update(dt);
        assertEquals(before, exposure.ev());
        meter(exposure, Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE);
        exposure.update(Double.MAX_VALUE);
        assertEquals(CameraExposure.MIN_EV, exposure.ev());
        assertEquals(0.0625f, exposure.gain());
    }

    @Test void atlasMeterMatchesOutgoingRadianceAndCoverageContract() {
        var exposure = new CameraExposure();
        short[] row = new short[2 * DiffuseField.LAYERS * 4];
        for (int c = 0; c < 3; c++) {
            row[4 + c] = Float.floatToFloat16(0.5f);
            row[8 + c] = Float.floatToFloat16(0.25f);
            row[12 + c] = Float.floatToFloat16(0.125f);
            row[16 + c] = Float.floatToFloat16(0.0625f);
        }
        row[7] = Float.floatToFloat16(1);
        var band = new DiffuseField.Band(0, 0, 6, row);
        assertFalse(exposure.addPublishedFace(band, 0, 1, 1, 1, false));
        assertFalse(exposure.addPublishedFace(band, 1, 1, 1, 1, true));
        assertFalse(exposure.addPublishedFace(band, Integer.MAX_VALUE, 1, 1, 1, true));
        assertTrue(exposure.addPublishedFace(band, 0, 0.5f, 0.5f, 0.5f, true));
        assertEquals(0.5, exposure.meanLuminance(), 1e-15);
        row[12] = Float.floatToFloat16(Float.POSITIVE_INFINITY);
        assertFalse(exposure.addPublishedFace(band, 0, 0, 1, 1, true));
        row[12] = Float.floatToFloat16(-0.125f);
        assertFalse(exposure.addPublishedFace(band, 0, 1, 1, 1, true));
        assertEquals(1, exposure.acceptedSamples());
    }

    @Test void preservesExactBlackAndSrgbTransfer() {
        var out = new float[5];
        for (float gain : new float[] {0.0625f, 0.5f, 1, 2, 16}) {
            ToneMapping.toDisplay(0, 0, 0, gain, out, 1);
            assertArrayEquals(new float[5], out);
        }
        assertEquals(0, ToneMapping.linearToSrgb(0));
        assertEquals(0.01292f, ToneMapping.linearToSrgb(0.001f), 1e-8);
        assertEquals(0.04044991f, ToneMapping.linearToSrgb(0.0031308f), 1e-7);
        assertEquals(0.46135613f, ToneMapping.linearToSrgb(0.18f), 1e-7);
        assertEquals(1, ToneMapping.linearToSrgb(1));
        for (float x : new float[] {0, 0.001f, 0.0031308f, 0.18f, 0.5f, 1})
            assertEquals(x, ToneMapping.srgbToLinear(ToneMapping.linearToSrgb(x)), 2e-7);
        ToneMapping.toDisplay(Float.NaN, Float.NEGATIVE_INFINITY, -1, 16, out, 1);
        assertArrayEquals(new float[5], out);
    }

    @Test void sdrMidtonesAreLinearAndHighlightShoulderIsSmooth() {
        float[] out = new float[3];
        for (float gain : new float[] {0.5f, 1, 2, 16}) {
            ToneMapping.mapLinear(0.8f/gain, 0.4f/gain, 0.04f/gain, gain, out, 0);
            assertArrayEquals(new float[] {0.8f, 0.4f, 0.04f}, out, 1e-6f);
        }
        ToneMapping.mapLinear(0.8001f, 0.40005f, 0, 1, out, 0);
        assertEquals(0.8001f, out[0], 1e-6);
        assertEquals(out[0]/2, out[1], 1e-6);
        ToneMapping.mapLinear(1, 0.5f, 0.01f, 1, out, 0);
        assertArrayEquals(new float[] {0.9f, 0.45f, 0.009f}, out, 1e-6f);
    }

    @Test void monotonicHuePreservingHighlightResponse() {
        var out = new float[3];
        // Golden sun, red bounce, warm torch, cool soul torch, neutral.
        for (float[] rgb : new float[][] {{1, 0.52f, 0.29f}, {1, 0.08f, 0.03f},
            {1, 0.53f, 0.2f}, {0.30f, 0.75f, 1}, {1, 1, 1}}) {
            for (float gain : new float[] {0.0625f, 1, 16}) {
                double previous = -1;
                for (float power : new float[] {0, 0.001f, 0.01f, 0.1f, 0.5f, 1, 2, 4, 16, 64}) {
                    ToneMapping.toDisplay(rgb[0]*power, rgb[1]*power, rgb[2]*power, gain, out, 0);
                    float r = ToneMapping.srgbToLinear(out[0]);
                    float g = ToneMapping.srgbToLinear(out[1]);
                    float b = ToneMapping.srgbToLinear(out[2]);
                    double y = 0.2126*r + 0.7152*g + 0.0722*b;
                    assertTrue(y > previous);
                    previous = y;
                    if (power > 0) {
                        assertEquals(rgb[0] / rgb[1], r / g, 3e-5);
                        assertEquals(rgb[0] / rgb[2], r / b, 5e-5);
                    }
                    for (float channel : out) assertTrue(channel >= 0 && channel < 1);
                }
            }
        }
        ToneMapping.mapLinear(Float.MAX_VALUE, Float.MAX_VALUE / 2, 0, 16, out, 0);
        assertEquals(1, out[0]); // finite-float rounding at the asymptote
        assertEquals(0.5f, out[1]);
        assertEquals(0, out[2]);
    }

    /** Real final bands, not invented luminance constants. Use an outdoor roof patch
     * and an interior floor patch in the celestial pacing fixture. Meter decoded
     * representative grey albedo (same as the shader's texture decode, no 0.9 factor). */
    private static void measure(CameraExposure exposure, Rooms scene, VoxelTransport.Sun sun,
                                DiffuseField.Quality quality, String name, int y) {
        var field = new DiffuseField(scene, START, sun, quality);
        var rows = new DiffuseField.Band[START.size() * START.size()];
        while (!field.complete()) {
            for (var band : field.advance(quality.sliceNs)) rows[band.y()*START.size()+band.z()] = band;
        }
        exposure.beginMetering();
        float albedo = ToneMapping.srgbToLinear(160 / 255.0f);
        float[] min = {Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE}, max = new float[3];
        for (int x = 6; x <= 8; x++) for (int z = 6; z <= 8; z++) {
            if (y == 12 && x == 7 && z == 7) continue; // roof aperture
            var band = rows[y*START.size()+z];
            int face = 6*x+1;
            assertTrue(exposure.addPublishedFace(band, face, albedo, albedo, albedo, true));
            int at = face * DiffuseField.LAYERS * 4;
            for (int c = 0; c < 3; c++) {
                float value = albedo * (Float.float16ToFloat(band.texels()[at+4+c])
                    + Float.float16ToFloat(band.texels()[at+8+c])
                    + Float.float16ToFloat(band.texels()[at+12+c]))
                    + Float.float16ToFloat(band.texels()[at+16+c]);
                min[c] = Math.min(min[c], value);
                max[c] = Math.max(max[c], value);
            }
        }
        System.out.printf(Locale.ROOT, "%s %s count %d RGB min %s max %s meanY %.12g targetEV %.9f%n",
            quality, name, exposure.acceptedSamples(), Arrays.toString(min), Arrays.toString(max),
            exposure.meanLuminance(), exposure.targetEv());
    }

    @Test void realTransportExposureTrajectory() {
        for (var quality : DiffuseField.Quality.values()) {
            var scene = new Rooms();
            var exposure = new CameraExposure();
            var noon = CelestialModel.evaluate(6000, 0, 0, 0).transport();
            var golden = CelestialModel.evaluate(11160, 0, 0, 0).transport();
            var moon = CelestialModel.evaluate(18000, 0, 0, 0).transport();
            measure(exposure, scene, golden, quality, "golden-roof", 12);
            double goldenY = exposure.meanLuminance();
            measure(exposure, scene, moon, quality, "moon-roof", 12);
            assertTrue(exposure.meanLuminance() < goldenY);
            measure(exposure, scene, noon, quality, "noon-roof", 12);
            assertTrue(exposure.meanLuminance() > goldenY);
            exposure.update(4);
            double daylight = exposure.ev();
            assertTrue(daylight < 0);
            measure(exposure, scene, noon, quality, "open-cave", 3);
            assertTrue(exposure.targetEv() > daylight);
            exposure.beginMetering(); // shutter invalidation: coverage is not black
            exposure.update(0.5);
            assertEquals(daylight, exposure.ev());
            scene.shutter(true);
            measure(exposure, scene, noon, quality, "sealed-cave", 3);
            assertEquals(0, exposure.meanLuminance());
            curve(exposure, quality, "sealed", 0.5, 1, 2, 4, 8);
            double dark = exposure.ev();
            assertTrue(dark > daylight);
            scene.lamp(true);
            measure(exposure, scene, noon, quality, "torch-cave", 3);
            assertTrue(exposure.meanLuminance() > 0);
            assertTrue(exposure.targetEv() < dark);
            curve(exposure, quality, "torch", 0.1, 0.35, 1, 2);
            double torch = exposure.ev();
            scene.shutter(false);
            measure(exposure, scene, noon, quality, "return-noon", 12);
            assertTrue(exposure.targetEv() < torch);
            curve(exposure, quality, "outside", 0.1, 0.35, 1, 2);
            assertTrue(exposure.ev() < torch);
            assertEquals(daylight, exposure.ev(), 0.03);
        }
    }

    private static void curve(CameraExposure exposure, DiffuseField.Quality quality, String name, double... times) {
        double prior = 0;
        System.out.printf(Locale.ROOT, "%s %s %.2fs EV %.9f gain %.9f%n", quality, name, 0.0, exposure.ev(), exposure.gain());
        for (double t : times) {
            exposure.update(t-prior);
            prior = t;
            System.out.printf(Locale.ROOT, "%s %s %.2fs EV %.9f gain %.9f%n", quality, name, t, exposure.ev(), exposure.gain());
        }
    }
}
