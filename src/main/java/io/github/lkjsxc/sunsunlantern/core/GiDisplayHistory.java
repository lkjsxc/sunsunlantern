package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ShortBuffer;
import java.util.BitSet;

/** Render-thread endpoints for a linear transition of accepted incident light in world-wrapped slots. */
public final class GiDisplayHistory {
    public static final int LAYERS = DiffuseField.LAYERS + 1;
    private static final int FACES = 6, WORDS = DiffuseField.LAYERS * 4;
    private final short[] target, previous, previousVisibility;
    private final double[] started;
    private final BitSet fading = new BitSet();
    private boolean maskChanged;
    private long lastTime;
    private boolean ticking;
    private double clock;

    public GiDisplayHistory(int size) {
        int slots = Math.multiplyExact(size, Math.multiplyExact(size, size));
        started = new double[slots];
        previous = new short[slots * FACES * 4];
        target = new short[previous.length];
        previousVisibility = new short[slots * FACES];
    }

    /** Absolute time sets the ordinary rate. A stalled frame may advance at most 9% on resumption. */
    public void frame(long now) {
        if (ticking) clock += Math.clamp((now - lastTime) * 5.4e-10, 0, 0.09);
        lastTime = now;
        ticking = true;
        for (int i = fading.nextSetBit(0); i >= 0; i = fading.nextSetBit(i + 1)) {
            if (clock - started[i] >= 1) {
                fading.clear(i);
                maskChanged = true;
            }
        }
    }

    public float shaderClock() { return (float) (clock % 1024); }
    public boolean fading(int slot) { return fading.get(slot); }

    public boolean takeMaskChange() {
        boolean changed = maskChanged;
        maskChanged = false;
        return changed;
    }

    /** Pack one accepted span, leaving the worker's immutable five-layer bands available to the meter. */
    public void pack(DiffuseField.Band band, int offset, int firstSlot, int width, GiPublication publication,
                     ShortBuffer out) {
        for (int i = 0; i < width; i++) {
            int slot = firstSlot + i;
            int input = (offset + i) * FACES * WORDS;
            int base = slot * FACES * 4;
            short[] data = band.texels();
            int state = publication.validity(slot);
            if (state != 255 || changed(data, input, base)) retarget(slot, data, input, base, state);
            int whole = (int) (started[slot] % 1024);
            short startWhole = Float.floatToFloat16(whole);
            short startFraction = Float.floatToFloat16((float) (started[slot] - Math.floor(started[slot])));
            for (int face = 0; face < FACES; face++, input += WORDS, base += 4) {
                int pos = out.position();
                out.put(data, input, WORDS);
                // These debug-layer alpha components are unused by the shader and by emitted light.
                out.put(pos + 7, previousVisibility[base / 4]);
                out.put(pos + 11, startWhole);
                out.put(pos + 15, startFraction);
                out.put(previous, base, 4);
            }
        }
    }

    private boolean changed(short[] data, int input, int base) {
        for (int f = 0; f < FACES; f++, input += WORDS, base += 4) {
            for (int c = 0; c < 4; c++) if (target[base + c] != data[input + c]) return true;
        }
        return false;
    }

    private void retarget(int slot, short[] data, int input, int base, int state) {
        boolean wasFading = fading.get(slot);
        float w = wasFading ? (float) Math.clamp(clock - started[slot], 0, 1) : 1;
        boolean transition = false;
        for (int face = 0; face < FACES; face++, input += WORDS, base += 4) {
            boolean known = state == 255 && target[base + 3] != 0;
            // A revoked cell's previous display is certified black. A hole used coarse geometry.
            float oldCoverage = known ? Float.float16ToFloat(previous[base + 3]) : state == 127 ? 1 : 0;
            float coverage = known ? oldCoverage * (1 - w) + w : oldCoverage;
            for (int c = 0; c < 3; c++) {
                float start = 0;
                if (known && coverage > 0) {
                    start = (Float.float16ToFloat(previous[base+c]) * oldCoverage * (1-w)
                        + Float.float16ToFloat(target[base+c]) * w) / coverage;
                }
                previous[base+c] = Float.floatToFloat16(start);
                if (data[input+3] != 0 && previous[base+c] != data[input+c]) transition = true;
                target[base+c] = data[input+c];
            }
            if (!known) previousVisibility[base/4] = 0;
            else if (!wasFading || w >= 0.5f || previousVisibility[base/4] == 0) {
                previousVisibility[base/4] = target[base+3];
            }
            previous[base+3] = Float.floatToFloat16(coverage);
            if (data[input+3] != 0 && coverage < 1) transition = true;
            target[base+3] = data[input+3];
        }
        started[slot] = clock;
        fading.set(slot, transition);
        if (wasFading != transition) maskChanged = true;
    }
}
