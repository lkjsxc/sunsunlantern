package io.github.lkjsxc.sunsunlantern.core;

/**
 * Per-world, client-thread-owned GI source quantizer. Retains an immutable
 * transport source until the time/weather bins cross a hysteresis boundary.
 * Use the exact frame for rendering; GI intentionally approximates it by at
 * most 90 ticks (~1.35 degrees of solar rotation) under ordinary progression.
 * Reset by constructing a new key when the world identity changes, not daily.
 */
public final class CelestialGiKey {
    public static final int TIME_STEP = 120;
    public static final int TIME_HYSTERESIS = 30;
    public static final int WEATHER_STEPS = 32;
    private static final int BINS = CelestialModel.CYCLE_TICKS / TIME_STEP;
    private final CelestialState sampled = new CelestialState();
    private int timeBin = -1, rainBin, thunderBin;
    private VoxelTransport.Sun transport;

    /** True only for a changed immutable source; no allocation on a retained bin. */
    public boolean update(CelestialState frame) {
        double t = frame.cycleTicks();
        int nextTime = (int) Math.floor(t / TIME_STEP + 0.5) % BINS;
        int nextRain = weather(frame.rain(), rainBin);
        int nextThunder = weather(frame.thunder(), thunderBin);
        if (timeBin >= 0) {
            double delta = t - timeBin * TIME_STEP;
            if (delta > CelestialModel.CYCLE_TICKS / 2.0) delta -= CelestialModel.CYCLE_TICKS;
            if (delta < -CelestialModel.CYCLE_TICKS / 2.0) delta += CelestialModel.CYCLE_TICKS;
            if (Math.abs(delta) <= TIME_STEP / 2.0 + TIME_HYSTERESIS) nextTime = timeBin;
            if (nextTime == timeBin && nextRain == rainBin && nextThunder == thunderBin) return false;
        }
        timeBin = nextTime;
        rainBin = nextRain;
        thunderBin = nextThunder;
        CelestialModel.evaluateWrapped(timeBin * TIME_STEP, rainBin / (float) WEATHER_STEPS,
            thunderBin / (float) WEATHER_STEPS, sampled);
        var next = sampled.transport();
        if (next.equals(transport)) return false;
        transport = next;
        return true;
    }

    private int weather(float value, int prior) {
        double scaled = value * WEATHER_STEPS;
        if (timeBin >= 0 && Math.abs(scaled - prior) <= 0.75) return prior;
        return Math.round((float) scaled);
    }

    /** Immutable source suitable for a worker snapshot. Call update first. */
    public VoxelTransport.Sun transport() {
        if (transport == null) throw new IllegalStateException("celestial key not sampled");
        return transport;
    }

    public int timeBin() { return timeBin; }
    public int rainBin() { return rainBin; }
    public int thunderBin() { return thunderBin; }
}
