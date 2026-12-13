package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class GiDisplayHistoryTest {
    // These scripts step time for an ordinary fade of 1/0.54 s; the released fade is shorter.
    private static final double SCRIPT_FADE = 1 / .54;
    private static final int SIZE = 2;
    private final GiDisplayHistory history = new GiDisplayHistory(SIZE, SCRIPT_FADE);
    private final GiPublication publications = new GiPublication(SIZE);
    private long time;
    private ShortBuffer packed;

    GiDisplayHistoryTest() {
        publications.domain(new VoxelTransport.Domain(0, 0, 0, SIZE));
        history.frame(time);
    }

    private void frame(long deltaNs) {
        time += deltaNs;
        history.frame(time);
    }

    private void publish(float red) { publish(publications.solve(true), 0, red); }

    private void publish(GiPublication.Ticket ticket, int z, float red) {
        publish(ticket, z, red, 0);
    }

    private void publish(GiPublication.Ticket ticket, int z, float red, int flags) {
        short[] values = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        for (int x = 0; x < SIZE; x++) {
            int face = x * 6 * DiffuseField.LAYERS * 4;
            values[face] = Float.floatToFloat16(red);
            values[face + 19] = Float.floatToFloat16(flags);
            values[face + 3] = Float.floatToFloat16(1);
        }
        var band = new DiffuseField.Band(0, z, 1, values);
        publications.publish(ticket, 0, z, 1, time, band::lit, (offset, x, y, width) -> {
            packed = ShortBuffer.allocate(width * 6 * GiDisplayHistory.LAYERS * 4);
            history.pack(band, offset, y * SIZE + x, width, publications, packed);
            packed.flip();
        });
        assertEquals(0, values[11], "meter still sees original worker buffer");
        assertEquals(0, values[15]);
    }

    private float value(int word) { return Float.float16ToFloat(packed.get(word)); }
    private float weight() {
        return GiDisplayHistory.weight(history.progressCode(0), history.shaderPhase());
    }

    @Test void restartFromDisplayedContributionAndPreserveCameraFallbackWeight() {
        publish(2);
        assertEquals(0, value(20));
        assertEquals(0, value(23));
        for (int i = 0; i < 6; i++) frame(100_000_000);
        float before = weight();
        assertEquals(.324f, before, .001f);
        publish(4);
        assertEquals(2, value(20));
        assertEquals(before, value(23), .001f);
        assertEquals(0, weight(), .001f);
        frame(5_000_000_000L);
        assertTrue(weight() <= .090001f && weight() >= .09f - 1f/252);
        float current = value(20) * value(23) * (1-weight()) + value(0) * weight();
        publish(1);
        assertEquals(current, value(20)*value(23), .001f);
    }

    /** One face lit by the beam alone, its light for a beam of strength one and at the given strength. */
    private void publishBeam(float unit, float strength) {
        short[] values = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        for (int x = 0; x < SIZE; x++) {
            int face = x * 6 * DiffuseField.LAYERS * 4;
            for (int c = 0; c < 3; c++) {
                values[face + c] = Float.floatToFloat16(unit * strength);
                values[face + 4 + c] = Float.floatToFloat16(unit);
            }
            values[face + 3] = Float.floatToFloat16(1);
        }
        var band = new DiffuseField.Band(0, 0, 1, values);
        publications.publish(publications.solve(true), 0, 0, 1, time, band::lit, (offset, x, y, width) -> {
            packed = ShortBuffer.allocate(width * 6 * GiDisplayHistory.LAYERS * 4);
            history.pack(band, offset, y * SIZE + x, width, publications, packed);
            packed.flip();
        });
    }

    @Test void aJumpInTimeFadesShadowsAtTheNewSunsStrength() {
        var day = new VoxelTransport.Sun(0, 1, 0, 1, 1, 1, 1, 0, 1, 1, 1);
        var night = new VoxelTransport.Sun(0, 1, 0, .05f, 1, 1, 1, 0, 1, 1, 1);
        history.issue(day);
        publishBeam(1, 1);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        assertFalse(history.fading(0));
        // Night falls at once and the face is now half in shade: it showed full daylight, which at the
        // Moon's strength is .05, and fades from there to .025; it never shows the day's 1 again.
        history.issue(night);
        publishBeam(.5f, .05f);
        assertTrue(history.fading(0));
        assertEquals(.025f, value(0), .0001f);
        assertEquals(.05f, value(20), .0005f);
        assertEquals(1, value(23));
        // Interrupted half way by an edit under the same Moon: nothing is rescaled twice.
        for (int i = 0; i < 9; i++) frame(100_000_000);
        float w = weight(), shown = value(20) * (1 - w) + value(0) * w;
        publishBeam(.25f, .05f);
        assertEquals(shown, value(20), .0005f);
    }

    @Test void zeroMaskDirectionsFollowTheAcceptedEndpointThroughIssueRetargetAndRevocation() {
        var east = new VoxelTransport.Sun(.8, .6, 0, 1);
        var west = new VoxelTransport.Sun(-.8, .6, 0, 1);
        history.issue(east);
        publish(publications.solve(true), 0, 0, 20);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        history.issue(west);
        assertEquals(.5f, value(24), "issuing a ticket does not replace the resident direction");
        assertEquals(0, value(11));
        assertEquals(0, value(15));
        publish(publications.solve(true), 0, 0, 20);
        assertTrue(history.fading(0), "only the direction changed");
        assertEquals(-.5f, value(24));
        assertEquals(.5f, value(26));
        assertEquals(20 | 10 << 6, (int) value(19));
        frame(100_000_000);
        history.issue(new VoxelTransport.Sun(0, .6, .8, 1));
        publish(publications.solve(true), 0, 0, 62);
        assertEquals(.5f, value(25));
        assertEquals(.5f, value(26), "the nearer frozen mask still belongs to the east");
        assertEquals(62 | 10 << 6, (int) value(19));
        publications.sourceRemoved(time);
        publish(publications.solve(true), 0, 0, 20);
        assertEquals(0, value(26));
        assertEquals(0, value(27));
        assertEquals(20, (int) value(19));
        frame(100_000_000);
        history.issue(east);
        publish(publications.solve(true), 0, 0, 62);
        assertEquals(.5f, value(27), "the first real endpoint survives an early retarget from black");
        assertEquals(62 | 10 << 6, (int) value(19));
    }

    @Test void aReachOnlyChangeFadesFromTheDisplayedMaskAndRevocationClearsIt() {
        publish(publications.solve(true), 0, 1, 63); // far shade and inset
        for (int i = 0; i < 14; i++) frame(200_000_000);
        assertFalse(history.fading(0));
        publish(publications.solve(true), 0, 1, 5);
        assertTrue(history.fading(0));
        assertEquals(5 | 31 << 6, (int) value(19));
        frame(100_000_000);
        publish(publications.solve(true), 0, 1, 3);
        assertEquals(3 | 31 << 6, (int) value(19), "nearer endpoint is still the first");
        publications.sourceRemoved(time);
        publish(publications.solve(true), 0, 1, 63);
        assertEquals(63, (int) value(19));
        assertEquals(0, value(7));
    }

    @Test void revocationDropsBothOldEndpointsAndSettledUpdatesDoNotRestart() {
        publish(8);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        assertFalse(history.fading(0));
        publish(8);
        assertFalse(history.fading(0));
        publications.sourceRemoved(time);
        assertEquals(127, publications.validity(0));
        publish(0);
        assertEquals(0, value(20));
        assertEquals(1, value(23));
        assertTrue(history.fading(0), "the newly certified black face restores stencil support");
        assertEquals(0, value(0));
        assertEquals(0, value(20));
        for (int i = 0; i < 14; i++) frame(200_000_000);
        assertFalse(history.fading(0));
        var mask = ByteBuffer.allocate(SIZE * SIZE * SIZE);
        assertTrue(publications.writeMask(mask, history));
        assertEquals(255, Byte.toUnsignedInt(mask.get(0)));
        publish(1);
        mask.clear();
        assertTrue(publications.writeMask(mask, history));
        assertEquals(2, Byte.toUnsignedInt(mask.get(0)));
        for (int i = 0; i < 14; i++) frame(200_000_000);
        mask.clear();
        assertTrue(publications.writeMask(mask, history));
        assertEquals(255, Byte.toUnsignedInt(mask.get(0)));
        assertFalse(publications.writeMask(mask, history));
    }

    @Test void warmRowsShareAStartAndSupersededSubmissionsStayHidden() {
        var original = publications.solve(false);
        publish(original, 0, 1);
        publish(original, 1, 1);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        assertFalse(history.transitioning());
        publications.sourceChanged(time);
        var superseded = publications.solve(true);
        history.begin(superseded, true);
        publish(superseded, 0, 8);
        assertEquals(1, value(20), "staged target retains the old incident");
        frame(200_000_000);
        assertEquals(2, history.progressCode(0));
        assertEquals(255, history.progressCode(SIZE));
        publications.sourceChanged(time);
        var replacement = publications.solve(true);
        history.begin(replacement, true);
        history.finish(superseded);
        frame(200_000_000);
        assertEquals(2, history.progressCode(0));
        publish(replacement, 1, 4);
        publish(replacement, 0, 8); // same target as the superseded batch; it must be enrolled again
        for (int i = 0; i < 3; i++) frame(200_000_000);
        assertEquals(2, history.progressCode(0));
        assertEquals(2, history.progressCode(SIZE));
        history.finish(replacement);
        frame(100_000_000);
        assertEquals(16, history.progressCode(0));
        assertEquals(16, history.progressCode(SIZE));
        var mask = ByteBuffer.allocate(SIZE*SIZE*SIZE);
        assertTrue(publications.writeMask(mask, history));
        assertEquals(16, Byte.toUnsignedInt(mask.get(0)));
        assertEquals(0, mask.get(SIZE*SIZE));
        assertFalse(publications.writeMask(mask.clear(), history));
    }

    @Test void reopeningLightFadesImmediatelyWhileTheOtherFinalReceiversShareTheirWarmStart() {
        publish(0);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        var domain = publications.solve(true).domain();
        publications.geometryEdited(domain, new java.util.BitSet());
        var open = publications.solve(false);
        var region = new java.util.BitSet();
        region.set(0);
        assertEquals(region, publications.beginReopening(open, region, 6, history));
        history.begin(open, true);
        GiSparseTransfers.Upload upload = (band, offset, x, y, width) -> {
            packed = ShortBuffer.allocate(width * 6 * GiDisplayHistory.LAYERS * 4);
            history.pack(band, offset, y * SIZE + x, width, publications, packed);
            packed.flip();
        };
        var early = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        early[0] = early[3] = Float.floatToFloat16(1);
        var first = new DiffuseField.Band(0, 0, 0, early, region);
        assertEquals(1, new GiSparseTransfers(open, java.util.List.of(first))
            .drain(publications, time, history, upload, b -> {}).cells());
        frame(200_000_000);
        assertTrue(weight() > 0);
        assertEquals(255, history.progressCode(1));
        var finalWords = early.clone();
        finalWords[0] = Float.floatToFloat16(2);
        int nextCell = 6 * DiffuseField.LAYERS * 4;
        finalWords[nextCell] = finalWords[nextCell + 3] = Float.floatToFloat16(1);
        var last = new DiffuseField.Band(0, 0, 6, finalWords);
        float shown = weight();
        new GiSparseTransfers(open, java.util.List.of(last)).drain(publications, time, history, upload, b -> {});
        assertEquals(shown, value(20), .001f, "the final starts at the already displayed early contribution");
        frame(200_000_000);
        assertTrue(weight() > 0);
        assertEquals(2, history.progressCode(1));
        history.finish(open);
        frame(200_000_000);
        assertTrue(history.progressCode(1) > 2);

        // A fading old light can still be visible even when its new target is exactly dark.
        publications.geometryEdited(domain, new java.util.BitSet());
        publish(publications.solve(false), 0, 0);
        assertTrue(history.fading(0));
        publications.geometryEdited(domain, new java.util.BitSet());
        var changed = publications.solve(false);
        assertTrue(publications.beginReopening(changed, region, 6, history).isEmpty());
    }

    @Test void restoringAnEmitterInOneRoomKeepsTheLitRoomWhileThePreviousSourceRetires() {
        var old = publications.solve(false);
        publish(old, 0, 0);
        publish(old, 1, 2);
        publications.publish(old, 1, 0, 6, time, (offset, x, y, width) -> {}); // another retained source witness
        for (int i = 0; i < 14; i++) frame(200_000_000);
        long restoredAt = time;
        publications.sourceAdded(restoredAt);
        publications.geometryEdited(old.domain(), new java.util.BitSet());
        var current = publications.solve(false);
        assertTrue(current.selective());
        assertTrue(current.source() > old.source());
        assertFalse(publications.needsEarlyLight(), "this source addition must not put the whole atlas on cold passes");
        assertEquals(0, publications.publish(old, 0, 1, 6, time,
            (offset, x, y, width) -> fail("the previous source published after torch restoration")));

        var component = new java.util.BitSet();
        component.set(0);
        component.set(SIZE); // a boundary cell has a lit exterior
        var dark = new java.util.BitSet();
        dark.set(0);
        assertEquals(dark, publications.beginReopening(current, component, 6, history));
        history.begin(current, true);
        publish(current, 0, 1);
        assertEquals(1, value(0));
        var submitted = packed;
        publish(current, 1, 0.1f); // early bounce would darken the lit neighbor if admitted
        assertSame(submitted, packed, "the lit room received no radiance write");
        frame(200_000_000);
        assertTrue(weight() > 0);
        assertEquals(255, history.progressCode(SIZE));

        int cellWords = 6 * DiffuseField.LAYERS * 4;
        for (int z = 0; z < 2; z++) {
            var words = new short[SIZE * cellWords];
            for (int x = 0; x < SIZE; x++) {
                words[x * cellWords] = Float.floatToFloat16(z == 0 ? 1 : 2.25f);
                words[x * cellWords + 3] = Float.floatToFloat16(1);
            }
            var row = new DiffuseField.Band(0, z, 6, words);
            var tx = new GiSparseTransfers(current, java.util.List.of(row));
            tx.drain(publications, time, history, (band, offset, x, y, width) -> {
                packed = ShortBuffer.allocate(width * 6 * GiDisplayHistory.LAYERS * 4);
                history.pack(band, offset, y * SIZE + x, width, publications, packed);
                packed.flip();
            }, b -> {});
        }
        assertEquals(2, value(20), "the warm target preserves the lit room's prior display");
        frame(200_000_000);
        assertEquals(2, history.progressCode(SIZE), "the warm final is still held");
        history.finish(current);
        frame(200_000_000);
        assertTrue(history.progressCode(SIZE) > 2);

        int oldSlot = SIZE * SIZE;
        publications.expire(restoredAt + 19_999_999_999L, history);
        assertEquals(255, publications.validity(oldSlot));
        publications.expire(restoredAt + 20_000_000_000L, history);
        assertEquals(0, publications.validity(oldSlot), "selective geometry did not extend the old source lifetime");
        assertEquals(255, publications.validity(SIZE), "the restored source's final remains current");
    }

    @Test void aFrozenMatchingTargetJoinsTheNewEditBatchWithoutAnotherRadianceWrite() {
        publish(1);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        publications.sourceChanged(time);
        var interrupted = publications.solve(true);
        history.begin(interrupted, true);
        publish(interrupted, 0, 4);
        publications.geometryEdited(interrupted.domain(), new java.util.BitSet());
        var edit = publications.solve(false);
        history.begin(edit, true);
        var words = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        for (int x = 0; x < SIZE; x++) {
            int p = x * 6 * DiffuseField.LAYERS * 4;
            words[p] = Float.floatToFloat16(4);
            words[p + 3] = Float.floatToFloat16(1);
        }
        var row = new DiffuseField.Band(0, 0, 6, words, new java.util.BitSet());
        var tx = new GiSparseTransfers(edit, java.util.List.of(row));
        assertEquals(0, tx.drain(publications, time, history,
            (b, offset, x, y, width) -> fail("matching target already resident"), b -> {}).writes());
        history.finish(interrupted);
        frame(200_000_000);
        assertEquals(2, history.progressCode(0));
        history.finish(edit);
        frame(200_000_000);
        assertTrue(history.progressCode(0) > 2);
        assertEquals(history.progressCode(0), history.progressCode(1));
    }

    @Test void aRecenterDropsUncoveredSlotsAndRevocationMasksStagedTargets() {
        publish(2);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        publications.domain(new VoxelTransport.Domain(1, 0, 0, SIZE));
        var moved = publications.solve(false);
        history.begin(moved, true);
        var mask = ByteBuffer.allocate(SIZE*SIZE*SIZE);
        assertTrue(publications.writeMask(mask, history));
        assertEquals(0, mask.get(0), "new world x=2 aliases the retired row's slot");
        assertEquals(255, Byte.toUnsignedInt(mask.get(1)));
        publish(moved, 0, 5);
        assertEquals(0, value(23), "new receiver stays on coarse light while staged");
        assertEquals(2, history.progressCode(0));
        assertEquals(2, history.progressCode(1));
        publications.invalidate(true);
        assertTrue(publications.writeMask(mask.clear(), history));
        assertEquals(1, mask.get(0));
        assertEquals(1, mask.get(1));
        assertFalse(history.transitioning());
        history.finish(moved);
        frame(200_000_000);
        assertFalse(publications.writeMask(mask.clear(), history));
    }

    @Test void interruptedWarmTargetsCannotRenewTheOldVisibleSourcesDeadline() {
        publish(1);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        frame(60_000_000_000L);
        publications.expire(time, history);
        assertEquals(255, publications.validity(0), "a current source has no age limit");

        publications.sourceChanged(time);
        var abandoned = publications.solve(true);
        history.begin(abandoned, true);
        publish(abandoned, 0, 8);
        frame(10_000_000_000L);
        publications.sourceChanged(time);
        var replacement = publications.solve(true);
        history.begin(replacement, true);
        publish(replacement, 0, 4);
        assertEquals(1, value(20));
        frame(9_999_999_999L);
        publications.expire(time, history);
        assertEquals(255, publications.validity(0));
        assertEquals(2, history.progressCode(0));
        frame(1);
        publications.expire(time, history);
        var mask = ByteBuffer.allocate(SIZE * SIZE * SIZE);
        assertTrue(publications.writeMask(mask, history));
        assertEquals(0, mask.get(0), "expired retained light becomes a pending receiver exactly at 20 seconds");
        history.finish(abandoned);
        history.finish(replacement);
        assertFalse(history.transitioning());
        var refresh = publications.solve(true);
        assertNotSame(replacement, refresh, "the already submitted row needs fresh publication");
        publish(refresh, 0, 4);
        assertEquals(0, value(23), "the new display starts from coarse light");
    }

    @Test void releasedTargetCanReplaceAnExpiredPreviousSourceImmediately() {
        publish(1);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        publications.sourceChanged(time);
        frame(19_999_999_999L);
        var ticket = publications.solve(true);
        history.begin(ticket, true);
        publish(ticket, 0, 8);
        history.finish(ticket);
        publications.expire(time, history);
        assertEquals(2, history.progressCode(0));
        frame(1);
        publications.expire(time, history);
        assertEquals(255, publications.validity(0));
        assertEquals(255, history.progressCode(0));
        assertSame(ticket, publications.solve(true));
        assertFalse(history.transitioning());
    }

    @Test void continuousBlendAtSixSixtyOneTwentyAndTwoFortyHertz() {
        // Start either side of an integral tick and cross the legacy trace clock wrap.
        for (int i = 0; i < 11377; i++) frame(1_000_000_000);
        int red = 0;
        for (int hz : new int[]{6, 60, 120, 240}) {
            frame(2_312_341);
            publish(++red);
            assertEquals(0, weight());
            long start = time;
            float last = 0;
            boolean movedInsideBucket = false;
            for (int i = 1; i <= 2 * hz && history.fading(0); i++) {
                long before = time;
                int oldCode = history.progressCode(0);
                frame(start + Math.round(i * 1e9 / hz) - time);
                double max = Math.min(.09, (time - before) * 5.4e-10);
                float current = weight();
                assertTrue(current >= last);
                assertTrue(current - last <= max + 1e-7, "rate limit at " + hz + "Hz");
                double ideal = Math.min(1, (time - start) * 5.4e-10);
                assertTrue(current >= ideal - 1d / 252 - 1e-7, "one initial tick of delay at most");
                if (current > last && oldCode == history.progressCode(0)) movedInsideBucket = true;
                last = current;
            }
            assertEquals(1, last);
            assertFalse(history.fading(0));
            if (hz == 240) assertTrue(movedInsideBucket, "uniform alone advances between mask uploads");
        }
        assertTrue(history.shaderClock() < 5, "crossed 1024-unit wrap during the first transition");
    }

    @Test void phaseNeverRevealsAStagedEndpointOrAdvancesAnUnstartedTick() {
        publish(1);
        for (int i = 0; i < 14; i++) frame(200_000_000);
        publications.sourceChanged(time);
        var ticket = publications.solve(true);
        history.begin(ticket, true);
        publish(ticket, 0, 3);
        frame(3_000_000);
        assertTrue(history.shaderPhase() > .1f);
        assertEquals(0, weight());
        history.finish(ticket);
        frame(1);
        assertEquals(0, weight());
        assertEquals(2, history.progressCode(0));
        frame(7_400_000);
        assertTrue(weight() > 0);
        assertTrue(weight() <= .54f * .007400001f + 1e-7f);
    }

    private void drawFor(long durationNs) {
        while (durationNs > 0) {
            long step = Math.min(durationNs, 100_000_000L);
            frame(step);
            durationNs -= step;
        }
    }

    private GiPublication.Ticket beginSun() {
        publications.sourceChanged(time);
        var ticket = publications.solve(true);
        history.begin(ticket, true, true);
        return ticket;
    }

    // Decode the submitted mask and the previous coverage as the changing shader does.
    private float shaderWeight(int slot, float packedTag) {
        int code = history.progressCode(slot);
        if (code == 2 && (packedTag < 0 || packedTag > 1)) {
            for (int g = 0; g < GiDisplayHistory.SUN_GROUPS; g++) {
                if (history.sunTag(g) == packedTag) return history.sunWeight(g);
            }
        }
        return GiDisplayHistory.weight(code, history.shaderPhase());
    }

    @Test void daylightNeedsOneForwardBinUnchangedWeatherAndAnUnmixedPredecessor() {
        int bins = CelestialModel.CYCLE_TICKS / CelestialGiKey.TIME_STEP;
        assertTrue(GiDisplayHistory.singleSunStep(19, 20, true));
        assertTrue(GiDisplayHistory.singleSunStep(bins - 1, 0, true));
        assertFalse(GiDisplayHistory.singleSunStep(-1, 0, true), "first sample");
        assertFalse(GiDisplayHistory.singleSunStep(19, 19, false), "weather-only change");
        assertFalse(GiDisplayHistory.singleSunStep(19, 20, false), "weather and time together");
        assertFalse(GiDisplayHistory.singleSunStep(19, 21, true), "skipped bin");
        assertFalse(GiDisplayHistory.singleSunStep(20, 19, true), "backwards time");

        var original = publications.solve(false);
        assertTrue(publications.soleSourceChange(original));
        publications.sourceChanged(time);
        assertFalse(publications.soleSourceChange(original), "two source changes can coalesce into one solve");
        var next = publications.solve(true);
        publications.captureChanged();
        assertFalse(publications.soleSourceChange(next), "a queued geometry capture survives to scheduling");
        next = publications.solve(true);
        publications.sourceAdded(time);
        assertFalse(publications.soleSourceChange(next));
        next = publications.solve(false);
        publications.geometryEdited(next.domain(), new java.util.BitSet());
        assertFalse(publications.soleSourceChange(next));
        next = publications.solve(false);
        publications.domain(new VoxelTransport.Domain(8, 0, 0, SIZE));
        assertFalse(publications.soleSourceChange(next), "teleport or recenter");
        next = publications.solve(false);
        publications.invalidate(false);
        assertFalse(publications.soleSourceChange(next), "world, dimension or quality reset");
    }

    @Test void mixedSunAndFirstPublicationUseIndependentContinuousDrawWeights() {
        publish(1);
        drawFor(2_000_000_000L);
        var ticket = beginSun();
        publish(ticket, 0, 2);
        float sunTag = value(23);
        assertTrue(sunTag < 0 || sunTag > 1);
        publish(ticket, 1, 3);
        float ordinaryTag = value(23);
        assertEquals(0f, ordinaryTag, "a previously unpublished slot in a warm sun ticket uses the ordinary fade");
        frame(112_345_678L);
        assertEquals(0f, shaderWeight(0, sunTag));
        history.finish(ticket);
        double startTicks = history.shaderClock() * 252d;
        long start = time;
        float lastSun = 0, lastOrdinary = 0;
        for (int i = 1; i <= 360; i++) {
            frame(start + Math.round(i * 1e9 / 240) - time);
            float solar = shaderWeight(0, sunTag);
            float ordinary = shaderWeight(SIZE, ordinaryTag);
            assertEquals(history.displayedWeight(0), solar);
            assertEquals(history.displayedWeight(SIZE), ordinary);
            double legacy = Math.max(0, (startTicks + (time - start) * 5.4e-10 * 252 - Math.ceil(startTicks)) / 252);
            assertEquals(legacy, ordinary, 0.000001, "ordinary sub-tick fraction at 240 Hz");
            assertTrue(solar > lastSun && ordinary >= lastOrdinary, "the faster fraction cannot move sunlight backwards");
            lastSun = solar;
            lastOrdinary = ordinary;
        }
        assertTrue(lastOrdinary > .80f && lastSun < .35f);

        frame(10_000_000_000L);
        float afterStall = shaderWeight(0, sunTag);
        assertTrue(afterStall > lastSun && afterStall - lastSun <= .09f);
        frame(0);
        assertEquals(afterStall, shaderWeight(0, sunTag));
        drawFor(4_500_000_000L); // no game time, weather, key or solver changes
        assertEquals(255, history.progressCode(0));
        assertEquals(1f, shaderWeight(0, sunTag));
    }

    @Test void regularSixSecondKeysFinishBeforeTheirFollowingRowsAreStaged() {
        publish(1);
        drawFor(2_000_000_000L);
        for (int key = 1; key <= 8; key++) {
            var ticket = beginSun();
            drawFor(1_000_000_000L);
            assertEquals(255, history.progressCode(0), "last release reached the exact endpoint before a new upload");
            publish(ticket, 0, 1 + key);
            assertEquals((float) key, value(20));
            assertTrue(value(23) < 0 || value(23) > 1);
            assertEquals(0f, shaderWeight(0, value(23)));
            drawFor(900_000_000L);
            assertEquals(0f, shaderWeight(0, value(23)), "staged target stays frozen");
            history.finish(ticket);
            drawFor(2_000_000_000L);
            assertTrue(history.fading(0), "a regular sun step outlasts the ordinary fade");
            drawFor(2_100_000_000L);
            publications.expire(time, history);
            assertEquals(255, publications.validity(0), "retiring old origins cannot create a pending cell");
        }
    }

    @Test void reverseSunStepRestartsFromDisplayedLightWithoutOvershoot() {
        publish(1);
        drawFor(2_000_000_000L);
        var outward = beginSun();
        publish(outward, 0, 5);
        float tag = value(23);
        history.finish(outward);
        drawFor(2_500_000_000L);
        float displayed = 1 + 4 * shaderWeight(0, tag);
        assertTrue(displayed > 1 && displayed < 5);
        var inward = beginSun();
        publish(inward, 0, 1);
        float start = value(20), reversedTag = value(23);
        assertEquals(Float.float16ToFloat(Float.floatToFloat16(displayed)), start);
        assertNotEquals(tag, reversedTag);
        assertEquals(0f, shaderWeight(0, reversedTag));
        history.finish(inward);
        float previous = start;
        for (int i = 0; i < 70; i++) {
            frame(100_000_000L);
            float w = shaderWeight(0, reversedTag);
            float shown = (1 - w) * start + w;
            assertTrue(shown >= 1 && shown <= previous);
            previous = shown;
        }
        assertEquals(1f, previous);
        assertEquals(255, history.progressCode(0));
    }

    @Test void removalMasksBothSunEndpointsAndReopeningRequiresAnActuallyBlackReceiver() {
        publish(3);
        drawFor(2_000_000_000L);
        var falling = beginSun();
        publish(falling, 0, 0);
        history.finish(falling);
        drawFor(1_000_000_000L);
        assertFalse(history.ordinaryTransition(), "both sun endpoints use the same geometry and emitters");
        assertTrue(history.mayShowLight(0), "a black target still has a bright previous endpoint");
        var region = new java.util.BitSet();
        region.set(0);
        publications.geometryEdited(falling.domain(), new java.util.BitSet());
        var edit = publications.solve(false);
        assertTrue(publications.beginReopening(edit, region, 6, history).isEmpty());
        history.begin(edit, true);
        history.confirm(0);
        history.finish(edit);
        assertTrue(history.ordinaryTransition(), "an intervening selective edit invalidates the old sun proof");

        publications.sourceRemoved(time, edit.domain(), region);
        var mask = ByteBuffer.allocate(SIZE * SIZE * SIZE);
        assertTrue(publications.writeMask(mask, history));
        assertEquals(1, mask.get(0));
        assertFalse(history.fading(0));
        assertTrue(history.fading(1), "neighbor outside the source flood keeps its visible light");
        publications.invalidate(false);
        assertTrue(publications.writeMask(mask.clear(), history));
        assertEquals(0, mask.get(1));
        assertFalse(history.transitioning());
    }

    @Test void twoBlackSunEndpointsPermitEarlyReopeningEvenWhileTheVisibilityClassChanges() {
        publish(0);
        drawFor(2_000_000_000L);
        var sun = beginSun();
        var data = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        for (int x = 0; x < SIZE; x++) data[x * 6 * DiffuseField.LAYERS * 4 + 3] = Float.floatToFloat16(3);
        var band = new DiffuseField.Band(0, 0, 6, data);
        publications.publish(sun, 0, 0, 6, time, band::lit, (offset, x, y, width) ->
            history.pack(band, offset, y * SIZE + x, width, publications,
                ShortBuffer.allocate(width * 6 * GiDisplayHistory.LAYERS * 4)));
        history.finish(sun);
        drawFor(500_000_000L);
        assertTrue(history.fading(0));
        assertFalse(history.mayShowLight(0));
        var region = new java.util.BitSet();
        region.set(0);
        publications.geometryEdited(sun.domain(), new java.util.BitSet());
        var open = publications.solve(false);
        assertEquals(region, publications.beginReopening(open, region, 6, history));
    }

    @Test void aColdPassAndAnUnsettledOrdinaryReceiverKeepTheOrdinaryClock() {
        var cold = publications.solve(false);
        history.begin(cold, false, true);
        publish(cold, 0, 1);
        frame(300_000_000L);
        assertEquals(0f, value(23), "cold history retains its coarse endpoint");
        assertTrue(weight() > 0 && weight() <= .09f);
        var sun = beginSun();
        publish(sun, 0, 2);
        float previousCoverage = value(23);
        assertTrue(previousCoverage > 0 && previousCoverage <= 1f);
        history.finish(sun);
        drawFor(1_500_000_000L);
        assertEquals(weight(), shaderWeight(0, previousCoverage));
        assertEquals(.81f, weight(), 1f / 252);
        drawFor(400_000_000L);
        assertEquals(255, history.progressCode(0));
    }

    @Test void anAbandonedSunTargetCanResumeAnOrdinaryFadeWithoutAnotherUpload() {
        publish(1);
        drawFor(2_000_000_000L);
        var abandoned = beginSun();
        publish(abandoned, 0, 4);
        float tag = value(23);
        assertTrue(tag < 0 || tag > 1);
        publications.geometryEdited(abandoned.domain(), new java.util.BitSet());
        var edit = publications.solve(false);
        history.begin(edit, true);
        var values = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        for (int x = 0; x < SIZE; x++) {
            int base = x * 6 * DiffuseField.LAYERS * 4;
            values[base] = Float.floatToFloat16(4);
            values[base + 3] = Float.floatToFloat16(1);
        }
        var row = new DiffuseField.Band(0, 0, 6, values, new java.util.BitSet());
        var submission = new GiSparseTransfers(edit, java.util.List.of(row)).drain(publications, time, history,
            (b, offset, x, y, width) -> fail("certified endpoints require no upload"), b -> {});
        assertEquals(0, submission.writes());
        history.finish(abandoned);
        frame(111_111_111L);
        assertEquals(0, shaderWeight(0, tag));
        history.finish(edit);
        drawFor(900_000_000L);
        assertEquals(weight(), shaderWeight(0, tag));
        assertEquals(.486f, shaderWeight(0, tag), 1f / 252);
        drawFor(1_000_000_000L);
        assertEquals(255, history.progressCode(0));
    }
    private static VoxelTransport.Sun detailSource(int n) {
        return new VoxelTransport.Sun(0, 1, 0, 1, 1 + n, 1 + n, 1 + n, 0, 0, 0, 0);
    }

    private int registerDetail(int n) {
        return history.sunKey(detailSource(n), publications, (face, layers) -> fail("unexpected live index retirement"));
    }

    private void publishDetail(GiPublication.Ticket ticket, int y, int z, int word, float center) {
        short[] values = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        for (int x = 0; x < SIZE; x++) {
            int face = x * 6 * DiffuseField.LAYERS * 4;
            values[face] = Float.floatToFloat16(center);
            values[face + 3] = Float.floatToFloat16(1);
            values[face + 11] = Float.floatToFloat16(word);
            for (int c = 0; c < 3; c++) {
                values[face + 8 + c] = Float.floatToFloat16(center == 0 ? 0 : (c + 1) * .25f);
                values[face + 12 + c] = Float.floatToFloat16(center == 0 ? 0 : .125f + c * .25f);
            }
        }
        var band = new DiffuseField.Band(y, z, 1, values);
        publications.publish(ticket, y, z, 1, time, band::lit, (offset, x, row, width) -> {
            packed = ShortBuffer.allocate(width * 6 * GiDisplayHistory.LAYERS * 4);
            history.pack(band, offset, row * SIZE + x, width, publications, packed);
            packed.flip();
        });
        assertEquals(word, Float.float16ToFloat(values[11]), "packing never changes the worker word");
        assertEquals(0, values[15], "previous mask belongs only to the display buffer");
    }

    @Test void maskOnlyTargetsUseTheExistingReleaseAndChooseTheNearerInterruptedEndpoint() {
        int first = SunDetail.word(292, registerDetail(0));
        publishDetail(publications.solve(true), 0, 0, first, 2);
        drawFor(2_000_000_000L);
        int second = SunDetail.word(73, registerDetail(1));
        var ticket = beginSun();
        publishDetail(ticket, 0, 0, second, 2);
        assertEquals(first, value(15));
        assertEquals(second, value(11));
        assertEquals(2f, value(20));
        assertTrue(history.fading(0), "mask-only differences start a transition");
        float tag = value(23);
        drawFor(900_000_000L);
        assertEquals(0f, shaderWeight(0, tag), "subcell changes cannot escape a staged ticket");
        history.finish(ticket);
        drawFor(1_000_000_000L);
        assertTrue(shaderWeight(0, tag) > 0 && shaderWeight(0, tag) < .5);
        int third = SunDetail.word(5, registerDetail(2));
        var interrupted = beginSun();
        publishDetail(interrupted, 0, 0, third, 2);
        assertEquals(first, value(15), "below half retain the older spatial endpoint");
        history.finish(interrupted);
        drawFor(1_300_000_000L);
        assertTrue(history.displayedWeight(0) > .5);
        var next = beginSun();
        publishDetail(next, 0, 0, second, 2);
        assertEquals(third, value(15), "above half retain the nearer target spatial endpoint");
        assertEquals(2f, value(20), "center light is unchanged by mask history");
    }

    private int[] fillFourDetailKeys() {
        int[] words = new int[4];
        for (int n = 0; n < 4; n++) {
            words[n] = SunDetail.word(292, registerDetail(n));
            publications.sourceChanged(time);
            var ticket = publications.solve(true);
            history.begin(ticket, false);
            publishDetail(ticket, n / 2, n % 2, words[n], 2);
            drawFor(2_000_000_000L);
        }
        return words;
    }

    @Test void fifthSunClearsResidentWordsBeforeReuseAndPreservesBothRgbTexels() {
        fillFourDetailKeys();
        var patches = new java.util.HashMap<Integer, short[]>();
        int key = history.sunKey(detailSource(4), publications, (face, layers) -> {
            assertEquals(detailSource(0), history.detailSun(0), "GPU retirement precedes changing the Sun uniform");
            assertEquals(0, layers[3]);
            assertEquals(0, layers[7]);
            for (int c = 0; c < 3; c++) {
                assertEquals(Float.floatToFloat16((c + 1) * .25f), layers[c]);
                assertEquals(Float.floatToFloat16(.125f + c * .25f), layers[4 + c]);
            }
            patches.put(face, layers.clone());
        });
        assertEquals(0, key);
        assertEquals(java.util.Set.of(0, 6), patches.keySet());
        assertEquals(1, history.sunKeyReuses());
        assertEquals(2, history.clearedSunFaces());
        assertEquals(2, history.clearedSunWords());
        assertEquals(key, registerDetail(4), "equal Sun tickets keep their slot");
        publishDetail(publications.solve(true), 0, 0, 0, 2);
        assertEquals(0, value(11));
        assertEquals(0, value(15));
        assertFalse(history.fading(0), "retiring only detail leaves a settled center unchanged");
    }

    @Test void frozenPreviousMasksPinTheirKeyUntilPhysicallyCleared() {
        int[] words = fillFourDetailKeys();
        var ticket = beginSun();
        publishDetail(ticket, 0, 0, words[1], 2);
        assertEquals(words[0], value(15));
        float tag = value(23);
        assertEquals(0, shaderWeight(0, tag));
        int key = history.sunKey(detailSource(4), publications, (face, layers) -> {
            assertEquals(Float.floatToFloat16(words[1]), layers[3]);
            assertEquals(0, layers[7], "only the retiring previous endpoint is removed");
        });
        assertEquals(0, key);
        assertEquals(2, history.clearedSunWords());
        history.confirm(0);
        history.finish(ticket);
        publishDetail(ticket, 0, 0, words[1], 2);
        assertEquals(0, value(15), "a selective confirmation cannot resurrect retired history");
    }


    @Test void revokedAndAbsentFacesDoNotPinRetainedSunKeys() {
        fillFourDetailKeys();
        var region = new java.util.BitSet();
        region.set(0, SIZE);
        var ticket = publications.solve(true);
        publications.sourceRemoved(time, ticket.domain(), region);
        assertEquals(0, registerDetail(4));
        assertEquals(0, history.clearedSunFaces(), "revoked receivers return before any detail read");
        var mask = ByteBuffer.allocate(SIZE * SIZE * SIZE);
        assertTrue(publications.writeMask(mask, history));
        assertEquals(1, mask.get(0));
        var replacement = publications.solve(false);
        history.begin(replacement, false);
        publishDetail(replacement, 0, 0, SunDetail.word(73, 0), 0);
        assertEquals(0, value(15), "reopening a revoked receiver starts without old detail");
        publications.invalidate(false);
        assertTrue(publications.writeMask(mask.clear(), history));
        assertEquals(0, mask.get(0));
        assertFalse(history.transitioning());
    }

    @Test void aShadowedCenterWithLitSubcellsIsNotCertifiedBlack() {
        int word = SunDetail.word(292, registerDetail(0));
        publishDetail(publications.solve(true), 0, 0, word, 0);
        drawFor(2_000_000_000L);
        var domain = publications.solve(true).domain();
        publications.geometryEdited(domain, new java.util.BitSet());
        var ticket = publications.solve(false);
        var region = new java.util.BitSet();
        region.set(0, SIZE);
        assertTrue(publications.beginReopening(ticket, region, 6, history).isEmpty());
        var fade = beginSun();
        publishDetail(fade, 0, 0, 0, 0);
        history.finish(fade);
        assertTrue(history.mayShowLight(0), "previous off-center light remains visible during a fade to black");
    }

    @Test void expiringOnlyPreviousLightKeepsTheDrawableTargetsSunPinned() {
        int[] words = fillFourDetailKeys();
        publishDetail(publications.solve(true), 0, 0, words[0], 2);
        publications.sourceChanged(time);
        frame(19_999_999_999L);
        var ticket = publications.solve(true);
        history.begin(ticket, true);
        publishDetail(ticket, 0, 0, SunDetail.word(73, 0), 2);
        for (int n = 1; n < 4; n++) publishDetail(ticket, n / 2, n % 2, words[n], 2);
        history.finish(ticket);
        publications.expire(time, history);
        assertEquals(2, history.progressCode(0));
        frame(1);
        publications.expire(time, history);
        assertEquals(255, publications.validity(0));
        assertEquals(255, history.progressCode(0));
        var faces = new java.util.HashSet<Integer>();
        assertEquals(0, history.sunKey(detailSource(4), publications, (face, layers) -> {
            assertEquals(0, layers[3]);
            faces.add(face);
        }));
        assertEquals(java.util.Set.of(0, 6), faces, "released target still requires a physical retirement patch");
    }


    @Test void movingCameraRegionsHaveIndependentKeysAndPinAZeroFadeFrozenEndpoint() {
        var sun = detailSource(0);
        var regions = new SunDetail.Region[4];
        var words = new int[4];
        for (int n = 0; n < 4; n++) {
            regions[n] = new SunDetail.Region(0, 8, 2 * n, 8);
            int key = history.sunKey(sun, regions[n], publications,
                (face, layers) -> fail("four unused slots fit"));
            assertEquals(n, key);
            assertEquals(key, history.sunKey(sun, new SunDetail.Region(0, 8, 2 * n, 8), publications,
                (face, layers) -> fail("equal Sun and Region reuse the same key")));
            words[n] = SunDetail.word(292, key);
            publications.sourceChanged(time);
            var ticket = publications.solve(true);
            history.begin(ticket, false);
            publishDetail(ticket, n / 2, n % 2, words[n], 2);
            drawFor(2_000_000_000L);
        }
        assertEquals(0, SunDetail.fadeMean(regions[0], 0, 0, 0, 0),
            "even a currently zero fade pins its physical word");
        var staged = beginSun();
        publishDetail(staged, 0, 0, words[1], 2);
        assertEquals(words[0], value(15));
        assertEquals(regions[0], history.detailRegion(SunDetail.key((int) value(15))));
        assertEquals(regions[1], history.detailRegion(SunDetail.key((int) value(11))));
        assertEquals(0, shaderWeight(0, value(23)));
        var fifth = new SunDetail.Region(0, 8, 8, 8);
        var patches = new java.util.HashMap<Integer, short[]>();
        int key = history.sunKey(sun, fifth, publications, (face, layers) -> {
            assertEquals(regions[0], history.detailRegion(0), "physical clear precedes replacing the Region");
            assertEquals(Float.floatToFloat16(words[1]), layers[3]);
            assertEquals(0, layers[7]);
            patches.put(face, layers.clone());
        });
        assertEquals(0, key);
        assertEquals(fifth, history.detailRegion(key));
        assertEquals(java.util.Set.of(0, 6), patches.keySet());
        assertEquals(2, history.clearedSunWords());
        history.confirm(0);
        history.finish(staged);
        publishDetail(staged, 0, 0, words[1], 2);
        assertEquals(0, value(15));
    }


    @Test void theReleasedOrdinaryFadeTakesHalfASecond() {
        var shipped = new GiDisplayHistory(SIZE);
        shipped.frame(0);
        assertEquals(.5, GiDisplayHistory.FADE_SECONDS);
        // The clock runs one unit a fade: a quarter of a second of frames is half a fade.
        for (int i = 1; i <= 120; i++) shipped.frame(i * 1_000_000_000L / 480);
        assertEquals(.5, shipped.displayClock(), 1e-6);
    }
}
