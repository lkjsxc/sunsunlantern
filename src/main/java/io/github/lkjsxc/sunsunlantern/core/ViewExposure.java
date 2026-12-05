package io.github.lkjsxc.sunsunlantern.core;

/** Owned by one view renderer. The meter batch and frozen gain never escape to the solver. */
public final class ViewExposure {
    private final CameraExposure meter = new CameraExposure();
    private Object world;
    private long previous;
    private double x, y, z, dt;
    private boolean initialized, frozen, enabled;
    private float gain = 1;

    public void reset() {
        meter.reset();
        world = null;
        initialized = false;
        frozen = true;
        gain = 1;
    }

    public void begin(Object identity, boolean active, long now, double px, double py, double pz) {
        double dx = px - x, dy = py - y, dz = pz - z;
        boolean discontinuity = !initialized || identity != world || dx*dx + dy*dy + dz*dz > 32*32;
        if (discontinuity) meter.reset();
        dt = discontinuity ? 0 : Math.max(0, (now - previous) * 1e-9);
        world = identity;
        initialized = identity != null;
        previous = now;
        x = px; y = py; z = pz;
        enabled = active && initialized;
        frozen = false;
        meter.beginMetering();
    }

    public CameraExposure meter() { return meter; }
    public float freeze(boolean adapt) {
        if (!frozen) {
            if (enabled && adapt) meter.update(dt);
            gain = enabled ? meter.gain() : 1;
            frozen = true;
        }
        return gain;
    }
    public float gain() { return gain; }
}
