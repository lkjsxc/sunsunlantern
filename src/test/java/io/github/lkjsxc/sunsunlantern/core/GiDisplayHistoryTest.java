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

    private void publish(float red) {
        short[] values = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        values[0] = Float.floatToFloat16(red);
        values[3] = Float.floatToFloat16(1);
        var band = new DiffuseField.Band(0, 0, 1, values);
        var ticket = publications.solve(true);
        publications.publish(ticket, 0, 0, 1, time, (offset, x, y, width) -> {
            packed = ShortBuffer.allocate(width * 6 * GiDisplayHistory.LAYERS * 4);
            history.pack(band, offset, y * SIZE + x, width, publications, packed);
            packed.flip();
        });
        assertEquals(0, values[11], "meter still sees original worker buffer");
        assertEquals(0, values[15]);
    }

    private float value(int word) { return Float.float16ToFloat(packed.get(word)); }
    private float weight() {
        float age = history.shaderClock() - value(11) - value(15);
        return Math.clamp(age < -512 ? age + 1024 : age, 0, 1);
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
        assertEquals(128, Byte.toUnsignedInt(mask.get(0)));
        for (int i = 0; i < 14; i++) frame(200_000_000);
        mask.clear();
        assertTrue(publications.writeMask(mask, history));
        assertEquals(255, Byte.toUnsignedInt(mask.get(0)));
        assertFalse(publications.writeMask(mask, history));
    }

    @Test void wrappedClockAdvancesContinuouslyAtHighAndLowFrameRates() {
        for (int i = 0; i < 11377; i++) frame(1_000_000_000);
        publish(1);
        float last = weight();
        for (int i = 0; i < 220; i++) {
            frame(8_000_000);
            float current = weight();
            assertTrue(current >= last);
            assertTrue(current - last < .6f * .008f);
            last = current;
        }
        assertTrue(history.shaderClock() < 1, "crossed 1024-unit wrap");
        frame(5_000_000_000L);
        assertEquals(1, weight(), .001f);
    }
}
