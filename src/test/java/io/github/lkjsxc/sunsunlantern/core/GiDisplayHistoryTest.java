package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class GiDisplayHistoryTest {
    private static final int SIZE = 2;
    private final GiDisplayHistory history = new GiDisplayHistory(SIZE);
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
        short[] values = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        for (int x = 0; x < SIZE; x++) {
            int face = x * 6 * DiffuseField.LAYERS * 4;
            values[face] = Float.floatToFloat16(red);
            values[face + 3] = Float.floatToFloat16(1);
        }
        var band = new DiffuseField.Band(0, z, 1, values);
        publications.publish(ticket, 0, z, 1, time, (offset, x, y, width) -> {
            packed = ShortBuffer.allocate(width * 6 * GiDisplayHistory.LAYERS * 4);
            history.pack(band, offset, y * SIZE + x, width, publications, packed);
            packed.flip();
        });
        assertEquals(0, values[11], "meter still sees original worker buffer");
        assertEquals(0, values[15]);
    }

    private float value(int word) { return Float.float16ToFloat(packed.get(word)); }
    private float weight() {
        return (history.progressCode(0) - 2) / 253f;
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
        assertEquals(.09f, weight(), .001f);
        float current = value(20) * value(23) * (1-weight()) + value(0) * weight();
        publish(1);
        assertEquals(current, value(20)*value(23), .001f);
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
        assertFalse(history.fading(0), "the only emitter was removed");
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

    @Test void quantizedMaskTracksHighRefreshAcrossClockWraps() {
        for (int i = 0; i < 11377; i++) frame(1_000_000_000);
        publish(1);
        float last = weight();
        for (int i = 0; i < 220; i++) {
            frame(8_000_000);
            float current = weight();
            assertTrue(current >= last);
            assertEquals((i+1) * .54f * .008f, current, 0.5f/253 + .00001f);
            assertTrue(current - last <= .54f * .008f + 1f/253);
            last = current;
        }
        assertTrue(history.shaderClock() < 1, "crossed 1024-unit wrap");
        frame(5_000_000_000L);
        assertEquals(1, weight(), .001f);
    }
}
