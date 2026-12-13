package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ShortBuffer;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;

/** Render-thread endpoints for a linear transition of accepted incident light in world-wrapped slots. */
public final class GiDisplayHistory {
    public static final int LAYERS = DiffuseField.LAYERS + 2;
    private static final int FACES = 6, WORDS = DiffuseField.LAYERS * 4, STEPS = 252;
    private final short[] target, previous, previousVisibility, targetDetail, previousDetail;
    // Bound on the local shadow caster distance, attached to each binary mask.
    private final byte[] targetReach, previousReach;
    private final Sun[] detailSuns = new Sun[SunDetail.KEYS];
    private final SunDetail.Region[] detailRegions = new SunDetail.Region[SunDetail.KEYS];
    // Only mixed faces retain the two RGB texels needed to clear a retired index on the GPU.
    private final Map<Integer, short[]> detailTexels = new HashMap<>();
    private final BitSet detailCells = new BitSet();
    private int nextSun;
    private long sunReuses, clearedSunFaces, clearedSunWords;
    private final long[] started;
    private final BitSet fading = new BitSet(), held = new BitSet(), batch = new BitSet();
    private final byte[] progress;
    private final GiPublication.Source[] previousSources;
    // The Sun whose strength each slot's target light is stored at, and the Sun of the ticket being packed.
    private final Sun[] storedSuns;
    private Sun issued;
    private int issuedDirection;
    private final int[] targetDirection, previousDirection;
    private GiPublication.Ticket warm;
    // A long release is at least one ordinary fade after the preceding release and lasts
    // at most a key interval of six seconds. Four releases therefore cover every possible overlap.
    public static final int SUN_GROUPS = 4;
    /**
     * Seconds an ordinary change takes to fade in, and the display clock's units a second: one unit is one
     * ordinary fade. At 1.85 s a block's shadow was still arriving two seconds after the block; half a second
     * still hides the order in which rows arrive.
     */
    public static final double FADE_SECONDS = Double.parseDouble(System.getProperty("sunsunlantern.giFadeSeconds", "0.5"));
    public static final double RATE = 1 / FADE_SECONDS;
    private final double rate, keyInterval;
    private final double[] sunStarts = new double[SUN_GROUPS], sunLengths = new double[SUN_GROUPS];
    private final float[] sunTags = new float[SUN_GROUPS], sunWeights = new float[SUN_GROUPS];
    private final BitSet solar = new BitSet(), ordinary = new BitSet();
    private final short[] tags;
    private double lastRelease = Double.NaN, stagingStart;
    private short pendingTag;
    private int nextTag;
    private final BitSet occupiedTags = new BitSet();
    private boolean sunTicket;
    private boolean maskChanged;
    private long lastTime;
    private boolean ticking;
    private double clock;
    private long tick;
    private float phase;
    private final FarOptics.Collar collar = new FarOptics.Collar();
    private VoxelTransport.Domain collarDomain;
    private GiPublication.Ticket collarTicket;
    private Release release;

    /** Immutable accepted-release timing for another resolution of this source.
     * Cold light is already published progressively, so its completed stamp has
     * duration zero. Warm ordinary and solar stamps use the actual near clock. */
    public record Release(GiPublication.Ticket ticket, double start, double duration, float tag) {
        public float weight(double clock) {
            return duration == 0 ? 1 : (float) Math.clamp((clock - start) / duration, 0, 1);
        }
    }

    public double displayClock() { return clock; }
    public Release release() { return release; }

    /** Notify before changing the addressable domain, even while an old job runs. */
    public void domain(VoxelTransport.Domain next, boolean reset) {
        if (reset || !next.equals(collarDomain)) collarTicket = null;
        if (reset) release = null;
        collarDomain = next;
        collar.domain(next, reset, clock);
    }

    public FarOptics.CollarFrame collarFrame() { return collar.snapshot(); }

    public GiDisplayHistory(int size) { this(size, FADE_SECONDS); }

    /** A history whose ordinary fade lasts the given seconds. */
    public GiDisplayHistory(int size, double fadeSeconds) {
        rate = 1 / fadeSeconds;
        keyInterval = 6 * rate;
        int slots = Math.multiplyExact(size, Math.multiplyExact(size, size));
        started = new long[slots];
        tags = new short[slots];
        progress = new byte[slots];
        previousSources = new GiPublication.Source[slots];
        storedSuns = new Sun[slots];
        targetDirection = new int[slots];
        previousDirection = new int[slots * FACES];
        previous = new short[slots * FACES * 4];
        target = new short[previous.length];
        previousVisibility = new short[slots * FACES];
        targetDetail = new short[previousVisibility.length];
        previousDetail = new short[previousVisibility.length];
        targetReach = new byte[previousVisibility.length];
        previousReach = new byte[previousVisibility.length];
    }

    /** Reserve once at ticket issue, after the preceding worker slice has been collected.
     * Clearing a live reference must reach the GPU before its Sun uniform can change. */
    public int sunKey(Sun sun, GiPublication publication, BiConsumer<Integer, short[]> clear) {
        return sunKey(sun, null, publication, clear);
    }

    public int sunKey(Sun sun, SunDetail.Region region, GiPublication publication, BiConsumer<Integer, short[]> clear) {
        for (int key = 0; key < detailSuns.length; key++) {
            if (sun.equals(detailSuns[key]) && Objects.equals(region, detailRegions[key])) return key;
        }
        int referenced = 0;
        for (int face : detailTexels.keySet()) {
            int slot = face / FACES;
            if (publication.validity(slot) != 255 || target[face * 4 + 3] == 0) continue;
            if (targetDetail[face] != 0) referenced |= 1 << detailKey(targetDetail[face]);
            if (previousDetailLive(face)) referenced |= 1 << detailKey(previousDetail[face]);
        }
        int key = nextSun;
        for (int offset = 0; offset < detailSuns.length; offset++) {
            int candidate = (nextSun + offset) % detailSuns.length;
            if ((referenced & (1 << candidate)) == 0) { key = candidate; break; }
        }
        if (detailSuns[key] != null) {
            clearSunKey(key, publication, clear);
            sunReuses++;
        }
        detailSuns[key] = sun;
        detailRegions[key] = region;
        nextSun = (key + 1) % detailSuns.length;
        return key;
    }

    private static int detailKey(short word) { return SunDetail.key((int) Float.float16ToFloat(word)); }

    private boolean previousDetailLive(int face) {
        return previousDetail[face] != 0 && fading.get(face / FACES)
            && previousVisibility[face] != 0 && previous[face * 4 + 3] != 0;
    }

    private void clearSunKey(int key, GiPublication publication, BiConsumer<Integer, short[]> clear) {
        for (var it = detailTexels.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            int face = entry.getKey();
            boolean targetMatch = targetDetail[face] != 0 && detailKey(targetDetail[face]) == key;
            boolean previousMatch = previousDetail[face] != 0 && detailKey(previousDetail[face]) == key;
            if (!targetMatch && !previousMatch) continue;
            boolean drawable = publication.validity(face / FACES) == 255 && target[face * 4 + 3] != 0;
            int live = drawable ? (targetMatch ? 1 : 0) + (previousMatch && previousDetailLive(face) ? 1 : 0) : 0;
            short[] layers = entry.getValue().clone();
            if (targetMatch) layers[3] = 0;
            if (previousMatch) layers[7] = 0;
            if (live != 0) {
                clear.accept(face, layers);
                clearedSunFaces++;
                clearedSunWords += live;
            }
            if (targetMatch) targetDetail[face] = 0;
            if (previousMatch) previousDetail[face] = 0;
            if (layers[3] == 0 && layers[7] == 0) it.remove();
            else entry.setValue(layers);
        }
    }

    public Sun detailSun(int key) { return detailSuns[key]; }
    public SunDetail.Region detailRegion(int key) { return detailRegions[key]; }
    public long sunKeyReuses() { return sunReuses; }
    public long clearedSunFaces() { return clearedSunFaces; }
    public long clearedSunWords() { return clearedSunWords; }
    public long detailBufferBytes() {
        return 672L + 4L * targetDetail.length + detailCells.size() / 8L + 96L * detailTexels.size();
    }

    /** Absolute time sets the ordinary rate. A stalled frame may advance at most 9% on resumption. */
    public void frame(long now) {
        if (ticking) clock += Math.clamp((now - lastTime) * 1e-9 * rate, 0, 0.09);
        lastTime = now;
        ticking = true;
        double ticks = clock * STEPS;
        tick = (long) ticks;
        phase = (float) (ticks - tick);
        collar.frame(clock);
        for (int g = 0; g < SUN_GROUPS; g++) {
            if (sunTags[g] != 0) sunWeights[g] = (float) Math.clamp((clock - sunStarts[g]) / sunLengths[g], 0, 1);
        }
        for (int i = fading.nextSetBit(0); i >= 0; i = fading.nextSetBit(i + 1)) {
            if (held.get(i)) continue;
            int code;
            if (solar.get(i)) {
                if (sunWeights[(int) started[i]] < 1) continue;
                code = 255;
            } else code = 3 + Math.clamp(tick - started[i], -1, STEPS);
            setProgress(i, code);
            if (code == 255) {
                fading.clear(i);
                solar.clear(i);
                ordinary.clear(i);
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

    // Time, rain and thunder are read before and after the quantizer update. A wrap
    // is forward motion; weather changes, backwards time and skipped bins use the ordinary fade.
    public static boolean singleSunStep(int before, int after, boolean sameWeather) {
        int bins = CelestialModel.CYCLE_TICKS / CelestialGiKey.TIME_STEP;
        return before >= 0 && sameWeather && (before + 1) % bins == after;
    }

    public float sunTag(int group) { return sunTags[group]; }
    public float sunWeight(int group) { return sunWeights[group]; }

    boolean mayShowLight(int slot) {
        if (!fading.get(slot)) return false;
        if (ordinary.get(slot)) return true;
        // Publication already proved the new endpoint dark. All six older faces must
        // also have full receiver coverage and zero light before opening from black.
        for (int i = slot * FACES * 4; i < (slot + 1) * FACES * 4; i += 4) {
            if (target[i + 3] != 0 && (previous[i + 3] != Float.floatToFloat16(1)
                || previous[i] != 0 || previous[i + 1] != 0 || previous[i + 2] != 0
                || previousDetail[i / 4] != 0 || targetDetail[i / 4] != 0)) return true;
        }
        return false;
    }

    public boolean ordinaryTransition() { return !ordinary.isEmpty(); }

    float displayedWeight(int slot) {
        if (solar.get(slot) && !held.get(slot)) return sunWeights[(int) started[slot]];
        return weight(progressCode(slot), phase);
    }

    private long nextTick() { return tick + (phase > 0 ? 1 : 0); }

    public float shaderClock() { return (float) (clock % 1024); }
    public boolean fading(int slot) { return fading.get(slot); }
    public boolean transitioning() { return !fading.isEmpty(); }

    void forget(int slot) {
        if (detailCells.get(slot)) {
            for (int face = slot * FACES; face < (slot + 1) * FACES; face++) {
                targetDetail[face] = previousDetail[face] = 0;
                detailTexels.remove(face);
            }
            detailCells.clear(slot);
        }
        forgetFade(slot);
    }

    private void forgetFade(int slot) {
        if (!fading.get(slot)) return;
        fading.clear(slot);
        ordinary.clear(slot);
        solar.clear(slot);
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
        // A released target remains drawable after its previous source expires.
        // Retain its Sun reference and retirement texels until publication discards the cell.
        forgetFade(slot);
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
        begin(ticket, stageFinal, false);
    }

    /**
     * The Sun the next ticket is solved for. A face's light is stored at its ticket's strength, so when a
     * ticket brings another strength without a Sun release (a jump in time, a change of weather), what a
     * face showed before is taken to the new strength as it is retargeted: the fade then moves shadows
     * only, and the brightness follows the frame's own Sun as everywhere else.
     */
    public void issue(Sun sun) {
        issued = sun;
        issuedDirection = GiSunDirection.encode(sun);
    }

    private static boolean sameStrength(Sun a, Sun b) {
        return a.power() == b.power() && a.red() == b.red() && a.green() == b.green() && a.blue() == b.blue()
            && a.skyPower() == b.skyPower() && a.skyRed() == b.skyRed() && a.skyGreen() == b.skyGreen()
            && a.skyBlue() == b.skyBlue();
    }

    /** What takes light shown under {@code old} to the strength the new words are stored at; the shader's
     * own ratio for a Sun release. */
    private static float restrength(short[] data, int input, int c, Sun old) {
        float beam = old.power() * (c == 0 ? old.red() : c == 1 ? old.green() : old.blue());
        float sky = old.skyPower() * (c == 0 ? old.skyRed() : c == 1 ? old.skyGreen() : old.skyBlue());
        float before = beam * Float.float16ToFloat(data[input + 4 + c]) + sky * Float.float16ToFloat(data[input + 8 + c])
            + Float.float16ToFloat(data[input + 12 + c]);
        float stored = Float.float16ToFloat(data[input + c]);
        // A black target carries no source proportions to apply to the old light.
        return before > 0 ? Math.clamp(stored / before, 0f, 64f) : 1;
    }

    public void begin(GiPublication.Ticket ticket, boolean stageFinal, boolean onlySunStep) {
        if (!ticket.domain().equals(collarDomain)) domain(ticket.domain(), false);
        collar.pending(ticket.domain());
        collarTicket = ticket;
        warm = stageFinal ? ticket : null;
        sunTicket = stageFinal && onlySunStep;
        pendingTag = sunTicket ? newTag() : 0;
        stagingStart = clock;
        if (!sunTicket) {
            // An unchanged slot may survive a selective edit. Its old sunlight still animates,
            // but the two endpoints no longer certify the current emitter/geometry snapshot.
            ordinary.or(fading);
        }
        batch.clear();
    }

    // Negative normal binary16 values and normals above one give 47,103 distinct tags
    // outside the coverage interval, more than the 32³ slots.
    // At wrap skip any tag still visible, held, or awaiting its group's deadline.
    private short newTag() {
        while (true) {
            if (nextTag == 0 || nextTag == 47103) {
                nextTag = 0;
                occupiedTags.clear();
                for (int i = fading.nextSetBit(0); i >= 0; i = fading.nextSetBit(i + 1)) {
                    occupiedTags.set(Short.toUnsignedInt(tags[i]));
                }
                for (float tag : sunTags) occupiedTags.set(Short.toUnsignedInt(Float.floatToFloat16(tag)));
            }
            int n = nextTag++;
            short tag = (short) (n < 30720 ? 0x8400 + n : 0x3c01 + (n - 30720));
            if (!occupiedTags.get(Short.toUnsignedInt(tag))) return tag;
        }
    }

    private int releaseSunGroup() {
        double cadence = Double.isNaN(lastRelease) ? keyInterval : Math.min(keyInterval, clock - lastRelease);
        // Reserve this ticket's solve and staging lead plus one bounded draw. The next
        // ticket can freeze the first row well before releasing its last row.
        double length = cadence - (clock - stagingStart) - .09;
        if (!(length > 1)) return -1;
        for (int g = 0; g < SUN_GROUPS; g++) {
            if (sunTags[g] == 0 || sunWeights[g] >= 1) {
                sunTags[g] = Float.float16ToFloat(pendingTag);
                sunWeights[g] = 0;
                sunStarts[g] = clock;
                sunLengths[g] = length;
                return g;
            }
        }
        throw new IllegalStateException("More overlapping sunlight releases than fit in a key interval");
    }

    /** Commit only after the accepted final ranges have been submitted for this exact ticket. */
    public void finish(GiPublication.Ticket ticket) {
        if (collarTicket == ticket) {
            collar.complete(ticket.domain(), clock);
            collarTicket = null;
            if (warm == null) release = new Release(ticket, clock, 0, 0);
        }
        if (warm == null || warm != ticket) return;
        int group = sunTicket && batch.intersects(solar) ? releaseSunGroup() : -1;
        release = group >= 0
            ? new Release(ticket, sunStarts[group], sunLengths[group], sunTags[group])
            : new Release(ticket, nextTick() / (double) STEPS, 1, 0);
        if (sunTicket) lastRelease = clock;
        for (int slot = batch.nextSetBit(0); slot >= 0; slot = batch.nextSetBit(slot + 1)) {
            held.clear(slot);
            if (solar.get(slot) && group >= 0 && tags[slot] == pendingTag) started[slot] = group;
            else {
                solar.clear(slot);
                ordinary.set(slot);
                started[slot] = nextTick();
            }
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
            if (!sunTicket || tags[slot] != pendingTag) {
                solar.clear(slot);
                ordinary.set(slot);
            }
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
            if (state != 255 || changed(slot, data, input, base)) {
                boolean useSun = synchronize && sunTicket && state == 255
                    && (!fading.get(slot) || solar.get(slot) && !ordinary.get(slot) && !held.get(slot));
                retarget(slot, data, input, base, state, publication.sourceAt(slot), fromBlack, useSun);

                if (synchronize && fading.get(slot)) {
                    held.set(slot);
                    batch.set(slot);
                }
            } else {
                confirm(slot, synchronize);
                storedSuns[slot] = issued;
                targetDirection[slot] = issuedDirection;
            }
            boolean hasDetail = false;
            for (int face = 0; face < FACES; face++, input += WORDS, base += 4) {
                int pos = out.position();
                out.put(data, input, WORDS);
                // RGB inspection components stay intact; spare alphas carry prior metadata.
                int faceIndex = base / 4;
                out.put(pos + 7, previousVisibility[faceIndex]);
                out.put(pos + 15, previousDetail[faceIndex]);
                // A half holds every integer up to 2048 exactly. Keep the inset bit
                // and both five-bit bounds in the emitted-light alpha.
                if (previousReach[faceIndex] != 0) {
                    int flags = (int) Float.float16ToFloat(data[input + 19]);
                    out.put(pos + 19, Float.floatToFloat16(flags | previousReach[faceIndex] << 6));
                }
                if (targetDetail[faceIndex] != 0 || previousDetail[faceIndex] != 0) {
                    hasDetail = true;
                    short[] layers = detailTexels.computeIfAbsent(faceIndex, ignored -> new short[8]);
                    System.arraycopy(data, input + 8, layers, 0, 8);
                    layers[7] = previousDetail[faceIndex];
                } else detailTexels.remove(faceIndex);
                out.put(previous, base, 4);
                int prior = previousDirection[faceIndex];
                out.put((short) issuedDirection).put((short) (issuedDirection >>> 16));
                out.put((short) prior).put((short) (prior >>> 16));
                // A sun-only pair has identical receivers and complete prior coverage.
                // Encode its release in that coverage word; all five target layers stay intact.
                if (solar.get(slot) && previous[base + 3] == Float.floatToFloat16(1)) {
                    out.put(pos + WORDS + 3, tags[slot]);
                }
            }
            detailCells.set(slot, hasDetail);
        }
    }

    private boolean changed(int slot, short[] data, int input, int base) {
        for (int f = 0; f < FACES; f++, input += WORDS, base += 4) {
            for (int c = 0; c < 4; c++) if (target[base + c] != data[input + c]) return true;
            if (targetReach[base / 4] != 0 && targetDirection[slot] != issuedDirection) return true;
            if (targetDetail[base / 4] != data[input + 11] || targetReach[base / 4] != reach(data[input + 19])) return true;
        }
        return false;
    }

    private static byte reach(short flags) {
        return flags == 0 ? 0 : (byte) ((int) Float.float16ToFloat(flags) >> 1);
    }

    private void retarget(int slot, short[] data, int input, int base, int state, GiPublication.Source oldTarget,
                          boolean fromBlack, boolean useSun) {
        boolean wasFading = fading.get(slot);
        // Reconstruct the displayed blend from the exact mask code and uniform, including frozen warm targets.
        float w = displayedWeight(slot);
        // A retargeted blend still contains the oldest nonzero-weight source. Staging newer
        // data cannot renew that source's 20-second lifetime while its old appearance is visible.
        var oldest = wasFading && state == 255 ? previousSources[slot] : null;
        if (oldTarget != null && w > 0 && (oldest == null || oldTarget.revision < oldest.revision)) {
            oldest = oldTarget;
        }
        boolean transition = false;
        // A Sun release leaves the old light at its own strength: the shader takes it across.
        Sun old = useSun || issued == null || storedSuns[slot] == null || sameStrength(storedSuns[slot], issued)
            ? null : storedSuns[slot];
        storedSuns[slot] = issued;
        int oldDirection = targetDirection[slot];
        targetDirection[slot] = issuedDirection;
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
                    if (old != null && data[input + 3] != 0) start *= restrength(data, input, c, old);
                }
                previous[base+c] = Float.floatToFloat16(start);
                if (data[input+3] != 0 && previous[base+c] != data[input+c]) transition = true;
                target[base+c] = data[input+c];
            }
            // Keep the class, mask, blocker distance and source direction of one
            // endpoint. On a fade from black the first positive contribution owns
            // the only real mask, even before the halfway point.
            int index = base / 4;
            if (!known || fromBlack) {
                previousVisibility[index] = previousDetail[index] = 0;
                previousReach[index] = 0;
                previousDirection[index] = 0;
            } else if (!wasFading || w >= 0.5f || (w > 0 && previousVisibility[index] == 0)) {
                previousVisibility[index] = target[base + 3];
                previousDetail[index] = targetDetail[index];
                previousReach[index] = targetReach[index];
                previousDirection[index] = oldDirection;
            }
            targetDetail[index] = data[input + 3] == 0 ? 0 : data[input + 11];
            targetReach[index] = data[input + 3] == 0 ? 0 : reach(data[input + 19]);
            if (data[input + 3] != 0 && (previousDetail[index] != targetDetail[index]
                || previousReach[index] != targetReach[index]
                || targetReach[index] != 0 && previousDirection[index] != issuedDirection)) transition = true;
            previous[base+3] = Float.floatToFloat16(coverage);
            // A matching black receiver still contributes geometric support to its neighbors.
            if (data[input+3] != 0 && (coverage < 1 || previousVisibility[base/4] != data[input+3])) transition = true;
            target[base+3] = data[input+3];
        }
        started[slot] = nextTick();
        held.clear(slot);
        batch.clear(slot);
        fading.set(slot, transition);
        solar.set(slot, transition && useSun);
        ordinary.set(slot, transition && !useSun);
        tags[slot] = useSun && transition ? pendingTag : 0;
        previousSources[slot] = transition ? oldest : null;
        setProgress(slot, transition ? 2 : 255);
    }
}
