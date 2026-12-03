package io.github.lkjsxc.sunsunlantern.core;

public final class GroundWetness {
    private static final double WET_PER_TICK = 1.0 / (20 * 20);
    private static final double DRY_PER_TICK = 1.0 / (60 * 20);
    private double previous;
    private double current;

    public void reset() {
        previous = current = 0.0;
    }

    public void tick(float rain) {
        previous = current;
        current = Math.clamp(current + rain * WET_PER_TICK - (1.0 - rain) * DRY_PER_TICK, 0.0, 1.0);
    }

    public float sample(float partialTick) {
        return (float) Math.clamp(previous + (current - previous) * partialTick, 0.0, 1.0);
    }
}
