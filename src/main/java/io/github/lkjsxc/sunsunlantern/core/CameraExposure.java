package io.github.lkjsxc.sunsunlantern.core;

/** Render-thread-owned exposure state for one view, never a transport input.
 * Meter a spatially representative, bounded set of CURRENT published face radiances.
 * An invalidated atlas, missing coverage or an incomplete replacement generation is
 * not a dark scene. The renderer must revoke trust before clearing/replacing coverage. */
public final class CameraExposure {
    public static final int MAX_SAMPLES = 32;
    public static final double MIN_EV = -4, MAX_EV = 4;
    public static final double TARGET_LUMINANCE = 0.18;
    public static final double DARK_ADAPTATION_SECONDS = 2.5;
    public static final double BRIGHT_ADAPTATION_SECONDS = 0.35;
    private static final double LOG_2 = Math.log(2);
    // Winsorize extreme emissive outliers; legitimate black is still a sample.
    private static final double METER_CEILING = 4;

    private double ev;
    private float gain = 1;
    private double luminanceSum;
    private int examined, accepted;

    /** Start a new bounded batch. Also call immediately on atlas invalidation,
     * before another update can consume stale measurements. Empty batches hold EV. */
    public void beginMetering() {
        examined = accepted = 0;
        luminanceSum = 0;
    }

    /** The caller certifies current generation, actual publication, coverage and
     * view relevance. RGB is outgoing linear radiance (albedo * irradiance + emission),
     * not incident irradiance, display RGB or arbitrary zero-filled atlas storage.
     * Invalid samples count against the fixed work budget but never against the mean. */
    public boolean addSample(float red, float green, float blue, boolean trustworthyPublished) {
        if (examined >= MAX_SAMPLES) return false;
        examined++;
        if (!trustworthyPublished || !valid(red) || !valid(green) || !valid(blue)) return false;
        addLuminance(red, green, blue);
        return true;
    }

    /** Meter exactly the layers used by the GI terrain composite, before exposure.
     * faceIndex is the row-local index (6 * localX + normal). Pass false for stale,
     * incomplete or non-visible publication; the encoded coverage bit is checked too.
     * Albedo is linear RGB, e.g. decoded texture or representative material color. */
    public boolean addPublishedFace(DiffuseField.Band band, int faceIndex, float redAlbedo,
                                    float greenAlbedo, float blueAlbedo, boolean trustworthyPublished) {
        if (examined >= MAX_SAMPLES) return false;
        examined++;
        if (!trustworthyPublished || band == null || !valid(redAlbedo)
            || !valid(greenAlbedo) || !valid(blueAlbedo)) return false;
        short[] row = band.texels();
        int stride = DiffuseField.LAYERS * 4;
        if (row == null || faceIndex < 0 || faceIndex >= row.length / stride) return false;
        int at = faceIndex * stride;
        if (row[at + 7] != Float.floatToFloat16(1)) return false;
        float red = outgoing(row, at, redAlbedo);
        float green = outgoing(row, at + 1, greenAlbedo);
        float blue = outgoing(row, at + 2, blueAlbedo);
        if (!valid(red) || !valid(green) || !valid(blue)) return false;
        addLuminance(red, green, blue);
        return true;
    }

    private static float outgoing(short[] row, int at, float albedo) {
        float direct = Float.float16ToFloat(row[at + 4]);
        float first = Float.float16ToFloat(row[at + 8]);
        float higher = Float.float16ToFloat(row[at + 12]);
        float emitted = Float.float16ToFloat(row[at + 16]);
        if (!valid(direct) || !valid(first) || !valid(higher) || !valid(emitted)) return Float.NaN;
        return albedo * (direct + first + higher) + emitted;
    }

    private static boolean valid(float value) { return Float.isFinite(value) && value >= 0; }

    private void addLuminance(float red, float green, float blue) {
        luminanceSum += Math.min(METER_CEILING, 0.2126 * red + 0.7152 * green + 0.0722 * blue);
        accepted++;
    }

    public int acceptedSamples() { return accepted; }
    public double meanLuminance() { return accepted == 0 ? Double.NaN : luminanceSum / accepted; }
    public double ev() { return ev; }
    public float gain() { return gain; }

    public double targetEv() {
        return targetEv(TARGET_LUMINANCE);
    }

    private double targetEv(double referenceLuminance) {
        if (accepted == 0) return ev;
        // The floor is exactly the brightest gain we permit for genuinely black samples.
        double floor = referenceLuminance / Math.scalb(1.0, (int) MAX_EV);
        double target = Math.log(referenceLuminance / Math.max(floor, meanLuminance())) / LOG_2;
        return Math.max(MIN_EV, Math.min(MAX_EV, target));
    }

    /** dt is elapsed render time in seconds, not world ticks. Exact exponential
     * integration in EV space for a constant target, including fractional frames.
     * No trustworthy samples => hold the previous exposure, regardless of dt. */
    public void update(double dt) {
        update(dt, TARGET_LUMINANCE);
    }

    void update(double dt, double referenceLuminance) {
        if (!(dt > 0) || !Double.isFinite(dt) || accepted == 0) return;
        double target = targetEv(referenceLuminance);
        double tau = target > ev ? DARK_ADAPTATION_SECONDS : BRIGHT_ADAPTATION_SECONDS;
        ev += (target - ev) * -Math.expm1(-dt / tau);
        ev = Math.max(MIN_EV, Math.min(MAX_EV, ev));
        gain = (float) Math.pow(2, ev);
    }

    /** World identity change or large teleport: discard prior view and its meter
     * immediately. Neutral gain until new trustworthy coverage is available. */
    public void reset() {
        ev = 0;
        gain = 1;
        beginMetering();
    }
}
