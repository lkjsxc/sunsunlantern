package io.github.lkjsxc.sunsunlantern.core;

/** A fictional Minecraft-world orbit, not an Earth latitude/calendar simulation. */
public final class CelestialModel {
    public static final int DAY_TICKS = 24_000;
    public static final int CYCLE_TICKS = 8 * DAY_TICKS;
    /** Directional transport never traces below this elevation sine (~2.3 degrees). */
    public static final double MIN_DIRECT_Y = 0.04;
    private static final double TAU = 2 * Math.PI;
    // Inclination of the fictional daylight plane toward +Z at noon.
    private static final double C = Math.cos(Math.toRadians(25));
    private static final double S = Math.sin(Math.toRadians(25));
    private static final double CI = Math.cos(Math.toRadians(6));
    private static final double SI = Math.sin(Math.toRadians(6));
    // Scene-linear terrain irradiance before cosine or visibility.
    private static final float DAYLIGHT_BEAM = 2.45f;
    private static final float DAYLIGHT_SKY = 0.54f;
    private static final float NIGHT_SKY_FILL = 0.06f;
    private static final float SKY_BASE = 0.0015f;
    private static final float ATMOSPHERE_DAYLIGHT_SKY = 0.11f;

    private CelestialModel() {}

    /** Long reduction happens before conversion to double, including negative and extreme ticks. */
    public static CelestialState evaluate(long dayTime, double partialTicks, float rain, float thunder,
                                          CelestialState out) {
        if (!Double.isFinite(partialTicks) || !Float.isFinite(rain) || !Float.isFinite(thunder)) {
            throw new IllegalArgumentException("non-finite celestial input");
        }
        double t = Math.floorMod(dayTime, CYCLE_TICKS) + partialTicks % CYCLE_TICKS;
        t %= CYCLE_TICKS;
        if (t < 0) t += CYCLE_TICKS;
        // Rounding a tiny negative fraction may land exactly on the upper endpoint.
        if (t >= CYCLE_TICKS || t == 0) t = 0;
        return evaluateWrapped(t, clamp(rain), clamp(thunder), out);
    }

    public static CelestialState evaluate(long dayTime, double partialTicks, float rain, float thunder) {
        return evaluate(dayTime, partialTicks, rain, thunder, new CelestialState());
    }

    static CelestialState evaluateWrapped(double t, float rain, float thunder, CelestialState o) {
        o.cycleTicks = t;
        o.phaseIndex = (int) (t / DAY_TICKS);
        o.rain = rain;
        o.thunder = thunder;
        double a = TAU * (t % DAY_TICKS - DAY_TICKS / 4.0) / DAY_TICKS;
        double ca = Math.cos(a), sa = Math.sin(a);
        o.sunX = -sa;
        o.sunY = ca * C;
        o.sunZ = ca * S;
        // Tangent in increasing daily hour angle, plus an inclined orbital normal.
        double tx = -ca * CI;
        double ty = -sa * C * CI - S * SI;
        double tz = -sa * S * CI + C * SI;
        // Center each named phase in its Minecraft day; full opposition
        // occurs at sunset of day zero, rather than at the preceding sunrise.
        double phaseTime = t - DAY_TICKS / 2.0;
        if (phaseTime < 0) phaseTime += CYCLE_TICKS;
        double phase = TAU * phaseTime / CYCLE_TICKS;
        o.phaseAngle = phase;
        double cp = Math.cos(phase), sp = Math.sin(phase);
        // Full at the center of day zero, then waning, new at day four, then waxing.
        // The moon's daily hour angle advances more slowly than the sun's.
        o.moonX = -cp * o.sunX + sp * tx;
        o.moonY = -cp * o.sunY + sp * ty;
        o.moonZ = -cp * o.sunZ + sp * tz;
        o.illuminated = (1 + cp) * 0.5;
        // Projection of the sun into the lunar tangent plane, computed without
        // subtracting nearly parallel vectors. The limit at syzygy is arbitrary.
        double sign = sp < 0 ? -1 : 1;
        o.crescentX = sign * (sp * o.sunX + cp * tx);
        o.crescentY = sign * (sp * o.sunY + cp * ty);
        o.crescentZ = sign * (sp * o.sunZ + cp * tz);

        double y = o.sunY;
        float weather = (1 - 0.78f * rain) * (1 - 0.65f * thunder);
        float high = smooth(y, MIN_DIRECT_Y, 0.65);
        o.sunPower = weather * smooth(y, MIN_DIRECT_Y, 0.28);
        o.sunRed = 1;
        o.sunGreen = mix(0.43f, 0.96f, high);
        o.sunBlue = mix(0.18f, 0.87f, high);
        o.moonPower = 0.085f * weather * (float) o.illuminated
            * smooth(-y, MIN_DIRECT_Y, 0.22) * smooth(o.moonY, MIN_DIRECT_Y, 0.24);
        o.body = y >= 0 ? CelestialState.Body.SUN : CelestialState.Body.MOON;

        // Unlike the direct caster, twilight ambient is continuous through the horizon.
        float day = smooth(y, -0.20, 0.30);
        float dusk = smooth(y, -0.24, -0.035) * (1 - smooth(y, 0.05, 0.40));
        float moonFill = 0.008f * (float) o.illuminated
            * smooth(o.moonY, 0, 0.5) * (1 - day);
        o.daylight = day * weather;
        float skyWeather = 0.35f + 0.65f * weather;
        o.skyPower = (mix(SKY_BASE, ATMOSPHERE_DAYLIGHT_SKY, day) + 0.018f * dusk + moonFill) * skyWeather;
        // The terrain field admits this sky only through sampled open directions.
        // Both inputs also illuminate donors for the following diffuse sweeps.
        float highDay = day * day;
        o.terrainNightWeight = 1 - smooth(y, -0.24, -0.10);
        o.terrainSunPower = o.sunPower * mix(1, DAYLIGHT_BEAM, highDay);
        o.terrainSkyPower = o.skyPower + (DAYLIGHT_SKY - ATMOSPHERE_DAYLIGHT_SKY) * highDay * skyWeather
            + NIGHT_SKY_FILL * o.terrainNightWeight * skyWeather;
        // The diffuse field integrates the whole sky hemisphere. Golden-hour
        // horizon scatter must warm even surfaces whose sun ray is blocked.
        o.skyRed = mix(mix(0.32f, 0.65f, day), 0.98f, dusk);
        o.skyGreen = mix(mix(0.48f, 0.81f, day), 0.58f, dusk);
        o.skyBlue = mix(mix(0.90f, 1.0f, day), 0.30f, dusk);
        // Linear sky radiance factors; scatter direction is always the exact sun vector.
        float cloud = 1 - weather;
        o.zenithRed = mix(mix(0.008f, 0.20f, day), 0.38f * day, cloud);
        o.zenithGreen = mix(mix(0.014f, 0.43f, day), 0.40f * day, cloud);
        o.zenithBlue = mix(mix(0.045f, 0.86f, day), 0.46f * day, cloud);
        o.horizonRed = mix(0.012f, 0.65f, day) + 0.30f * dusk * weather;
        o.horizonGreen = mix(0.020f, 0.73f, day) + 0.08f * dusk * weather;
        o.horizonBlue = mix(0.055f, 0.86f, day) - 0.17f * dusk * weather;
        return o;
    }

    private static float clamp(float x) { return Math.max(0, Math.min(1, x)); }
    private static float smooth(double x, double lo, double hi) {
        double v = Math.max(0, Math.min(1, (x - lo) / (hi - lo)));
        return (float) (v * v * (3 - 2 * v));
    }
    private static float mix(float a, float b, float t) { return a + (b - a) * t; }
}
