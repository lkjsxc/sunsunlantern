package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ShortBuffer;
import java.util.BitSet;

/** Render-thread endpoints for a linear transition of accepted incident light in world-wrapped slots. */
public final class GiDisplayHistory {
    public static final int LAYERS = DiffuseField.LAYERS + 1;
    private static final int FACES = 6, WORDS = DiffuseField.LAYERS * 4;
    private final short[] target, previous, previousVisibility;
    private final double[] started;
    private final BitSet fading = new BitSet(), held = new BitSet(), batch = new BitSet();
    private final byte[] progress;
    private final GiPublication.Source[] previousSources;
    private GiPublication.Ticket warm;
    private boolean maskChanged;
    private long lastTime;
    private boolean ticking;
    private double clock;

    public GiDisplayHistory(int size) {
        int slots = Math.multiplyExact(size, Math.multiplyExact(size, size));
        started = new double[slots];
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
        for (int i = fading.nextSetBit(0); i >= 0; i = fading.nextSetBit(i + 1)) {
            if (held.get(i)) continue;
            int code = 2 + (int) Math.round(253 * Math.clamp(clock - started[i], 0, 1));
            setProgress(i, code);
            if (code == 255) {
                fading.clear(i);
                previousSources[i] = null;
            }
        }
    }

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
            started[slot] = clock;
        }
        batch.clear();
        warm = null;
    }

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
            if (state != 255 || changed(data, input, base)) {
                retarget(slot, data, input, base, state, publication.sourceAt(slot));
                if (warm != null && fading.get(slot)) {
                    held.set(slot);
                    batch.set(slot);
                }
            } else if (held.get(slot)) {
                // The new solve confirms the same target as a canceled earlier submission.
                if (warm != null) batch.set(slot);
                else {
                    held.clear(slot);
                    started[slot] = clock;
                }
            }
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

    private void retarget(int slot, short[] data, int input, int base, int state, GiPublication.Source oldTarget) {
        boolean wasFading = fading.get(slot);
        // Reconstruct exactly the last quantized blend sent to the shader, including a frozen warm target.
        float w = (progressCode(slot) - 2) / 253f;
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
            if (!known) previousVisibility[base/4] = 0;
            else if (!wasFading || w >= 0.5f || previousVisibility[base/4] == 0) {
                previousVisibility[base/4] = target[base+3];
            }
            previous[base+3] = Float.floatToFloat16(coverage);
            boolean lit = (target[base] | target[base+1] | target[base+2]) != 0;
            if (data[input+3] != 0 && (coverage < 1 || lit && previousVisibility[base/4] != data[input+3])) transition = true;
            target[base+3] = data[input+3];
        }
        started[slot] = clock;
        held.clear(slot);
        batch.clear(slot);
        fading.set(slot, transition);
        previousSources[slot] = transition ? oldest : null;
        setProgress(slot, transition ? 2 : 255);
    }
}
