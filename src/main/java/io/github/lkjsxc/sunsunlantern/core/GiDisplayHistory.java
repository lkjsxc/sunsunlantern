package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ShortBuffer;
import java.util.BitSet;

/** Render-thread endpoints for a linear transition of accepted incident light in world-wrapped slots. */
public final class GiDisplayHistory {
    public static final int LAYERS = DiffuseField.LAYERS + 1;
    private static final int FACES = 6, WORDS = DiffuseField.LAYERS * 4, STEPS = 252;
    private final short[] target, previous, previousVisibility;
    private final long[] started;
    private final BitSet fading = new BitSet(), held = new BitSet(), batch = new BitSet();
    private final byte[] progress;
    private final GiPublication.Source[] previousSources;
    private GiPublication.Ticket warm;
    private boolean maskChanged;
    private long lastTime;
    private boolean ticking;
    private double clock;
    private long tick;
    private float phase;

    public GiDisplayHistory(int size) {
        int slots = Math.multiplyExact(size, Math.multiplyExact(size, size));
        started = new long[slots];
        progress = new byte[slots];
        previousSources = new GiPublication.Source[slots];
        previous = new short[slots * FACES * 4];
        target = new short[previous.length];
        previousVisibility = new short[slots * FACES];
    }

    /** Absolute time sets the ordinary rate. A stalled frame may advance at most 9% on resumption. */
    public void frame(long now) {
        if (ticking) clock += Math.clamp((now - lastTime) * 5.4e-10, 0, 0.09);
        lastTime = now;
        ticking = true;
        double ticks = clock * STEPS;
        tick = (long) ticks;
        phase = (float) (ticks - tick);
        for (int i = fading.nextSetBit(0); i >= 0; i = fading.nextSetBit(i + 1)) {
            if (held.get(i)) continue;
            int code = 3 + Math.clamp(tick - started[i], -1, STEPS);
            setProgress(i, code);
            if (code == 255) {
                fading.clear(i);
                previousSources[i] = null;
            }
        }
    }

    // A shared fractional tick in the existing camera uniform makes progress continuous between R8 codes.
    public float shaderPhase() { return phase; }

    public static float weight(int code, float phase) {
        if (code <= 2) return 0;
        return code == 255 ? 1 : (code - 3 + phase) / STEPS;
    }

    private long nextTick() { return tick + (phase > 0 ? 1 : 0); }

    public float shaderClock() { return (float) (clock % 1024); }
    public boolean fading(int slot) { return fading.get(slot); }
    public boolean transitioning() { return !fading.isEmpty(); }

    void forget(int slot) {
        if (!fading.get(slot)) return;
        fading.clear(slot);
        held.clear(slot);
        batch.clear(slot);
        previousSources[slot] = null;
    }

    /** A released, certified target can replace an expired previous endpoint immediately.
     * A frozen target must remain hidden until its whole ticket is ready. */
    boolean expirePrevious(int slot, long now) {
        var origin = previousSources[slot];
        if (origin == null || !origin.expired(now)) return false;
        boolean frozen = held.get(slot);
        forget(slot);
        setProgress(slot, 255);
        return frozen;
    }

    /** R8 encodes both publication status and the blend presented on this frame. */
    public int progressCode(int slot) { return fading.get(slot) ? Byte.toUnsignedInt(progress[slot]) : 255; }

    private void setProgress(int slot, int code) {
        if (Byte.toUnsignedInt(progress[slot]) != code) {
            progress[slot] = (byte) code;
            maskChanged = true;
        }
    }

    /** A superseded batch stays frozen at its prior appearance until a newer accepted band replaces it. */
    public void begin(GiPublication.Ticket ticket, boolean stageFinal) {
        warm = stageFinal ? ticket : null;
        batch.clear();
    }

    /** Commit only after the accepted final ranges have been submitted for this exact ticket. */
    public void finish(GiPublication.Ticket ticket) {
        if (warm == null || warm != ticket) return;
        for (int slot = batch.nextSetBit(0); slot >= 0; slot = batch.nextSetBit(slot + 1)) {
            held.clear(slot);
            started[slot] = nextTick();
        }
        batch.clear();
        warm = null;
    }

    public boolean takeMaskChange() {
        boolean changed = maskChanged;
        maskChanged = false;
        return changed;
    }

    /** A producer proof covers the complete resident five-layer endpoint. A target frozen by a
     * prior ticket still needs the new ticket's release, even without a physical upload. */
    void confirm(int slot) { confirm(slot, warm != null); }

    private void confirm(int slot, boolean synchronize) {
        if (held.get(slot)) {
            if (synchronize) batch.set(slot);
            else {
                held.clear(slot);
                started[slot] = nextTick();
            }
        }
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
            boolean fromBlack = publication.reopeningPass(band.sweep());
            boolean synchronize = warm != null && !fromBlack && !publication.hasEarlyLight(slot);
            if (state != 255 || changed(data, input, base)) {
                retarget(slot, data, input, base, state, publication.sourceAt(slot), fromBlack);
                if (synchronize && fading.get(slot)) {
                    held.set(slot);
                    batch.set(slot);
                }
            } else confirm(slot, synchronize);
            for (int face = 0; face < FACES; face++, input += WORDS, base += 4) {
                int pos = out.position();
                out.put(data, input, WORDS);
                // These debug-layer alpha components are unused by the shader and by emitted light.
                out.put(pos + 7, previousVisibility[base / 4]);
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

    private void retarget(int slot, short[] data, int input, int base, int state, GiPublication.Source oldTarget,
                          boolean fromBlack) {
        boolean wasFading = fading.get(slot);
        // Reconstruct the displayed blend from the exact mask code and uniform, including frozen warm targets.
        float w = weight(progressCode(slot), phase);
        // A retargeted blend still contains the oldest nonzero-weight source. Staging newer
        // data cannot renew that source's 20-second lifetime while its old appearance is visible.
        var oldest = wasFading && state == 255 ? previousSources[slot] : null;
        if (oldTarget != null && w > 0 && (oldest == null || oldTarget.revision < oldest.revision)) {
            oldest = oldTarget;
        }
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
            // A certified black endpoint still owns coverage but has no radiance class to
            // interpolate. A later retarget must attribute the first positive contribution
            // to its actual face, even if less than half the relighting fade has elapsed.
            if (!known || fromBlack) previousVisibility[base/4] = 0;
            else if (!wasFading || w >= 0.5f || (w > 0 && previousVisibility[base/4] == 0)) {
                previousVisibility[base/4] = target[base+3];
            }
            previous[base+3] = Float.floatToFloat16(coverage);
            // A matching black receiver still contributes geometric support to its neighbors.
            if (data[input+3] != 0 && (coverage < 1 || previousVisibility[base/4] != data[input+3])) transition = true;
            target[base+3] = data[input+3];
        }
        started[slot] = nextTick();
        held.clear(slot);
        batch.clear(slot);
        fading.set(slot, transition);
        previousSources[slot] = transition ? oldest : null;
        setProgress(slot, transition ? 2 : 255);
    }
}
