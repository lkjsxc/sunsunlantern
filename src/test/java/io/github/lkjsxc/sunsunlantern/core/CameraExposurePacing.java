package io.github.lkjsxc.sunsunlantern.core;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.Locale;

/** Standalone descriptive benchmark; no flaky wall-clock assertion in CI. */
public final class CameraExposurePacing {
    private static volatile double sink;
    private static final int ITERATIONS = 500_000;

    private static void run(ThreadMXBean bean, boolean print, boolean atlas) {
        var exposure = new CameraExposure();
        var rgb = new float[3];
        short[] row = new short[DiffuseField.LAYERS * 4];
        row[7] = Float.floatToFloat16(1);
        row[4] = Float.floatToFloat16(0.7f);
        row[5] = Float.floatToFloat16(0.5f);
        row[6] = Float.floatToFloat16(0.3f);
        var band = new DiffuseField.Band(0, 0, 6, row);
        long thread = Thread.currentThread().threadId();
        double checksum = 0;
        long allocated = bean.getThreadAllocatedBytes(thread), start = System.nanoTime();
        for (int i = 0; i < ITERATIONS; i++) {
            exposure.beginMetering();
            float v = (i & 255) / 255.0f;
            for (int j = 0; j < CameraExposure.MAX_SAMPLES; j++) {
                float albedo = 0.1f + v * (j+1)/CameraExposure.MAX_SAMPLES;
                if (atlas) exposure.addPublishedFace(band, 0, albedo, albedo, albedo, (j & 7) != 0);
                else exposure.addSample(albedo, albedo*0.7f, albedo*0.4f, (j & 7) != 0);
            }
            exposure.update(1.0/60);
            ToneMapping.toDisplay(v, v*0.5f, v*0.25f, exposure.gain(), rgb, 0);
            checksum += rgb[0] + exposure.ev();
        }
        long elapsed = System.nanoTime()-start, bytes = bean.getThreadAllocatedBytes(thread)-allocated;
        sink = checksum;
        if (print) System.out.printf(Locale.ROOT, "%s %d samples+adapt+display %.3f ns/op %d bytes %.6f B/op checksum %.9f%n",
            atlas ? "atlas" : "raw", CameraExposure.MAX_SAMPLES, (double)elapsed/ITERATIONS,
            bytes, (double)bytes/ITERATIONS, sink);
    }

    public static void main(String[] args) {
        var bean = (ThreadMXBean)ManagementFactory.getThreadMXBean();
        if (!bean.isThreadAllocatedMemorySupported()) throw new IllegalStateException("allocation counters unavailable");
        bean.setThreadAllocatedMemoryEnabled(true);
        for (boolean atlas : new boolean[] {false, true}) {
            for (int i = 0; i < 3; i++) run(bean, false, atlas);
            for (int i = 0; i < 5; i++) run(bean, true, atlas);
        }
    }
}
