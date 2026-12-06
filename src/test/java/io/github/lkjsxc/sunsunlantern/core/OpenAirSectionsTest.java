package io.github.lkjsxc.sunsunlantern.core;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OpenAirSectionsTest {
    private static final Object AIR = new Object();
    private static final int MIN = -4, MAX = 3;

    private static final class Column implements OpenAirSections.Source<Object> {
        final Map<Integer, Object> captured = new HashMap<>();
        int firstOpen, probes, reads;

        @Override public Object capturedSection(int x, int y, int z) {
            assertEquals(-2, x);
            assertEquals(5, z);
            reads++;
            return captured.get(y);
        }
        @Override public int firstOpenSection(int x, int z) {
            assertEquals(-2, x);
            assertEquals(5, z);
            probes++;
            return firstOpen;
        }

        void copy(Object[] dst) {
            OpenAirSections.copyColumn(this, -2, MIN, 5, dst.length, MIN, MAX, AIR, dst, 0, 1);
        }
    }

    @Test void onlySupportedUnresolvedSlotsGetOneFreshProof() {
        var column = new Column();
        Object known = new Object();
        column.captured.put(-2, known);
        column.firstOpen = -1;
        Object untouched = new Object();
        Object[] dst = new Object[21];
        Arrays.fill(dst, untouched);
        OpenAirSections.copyColumn(column, -2, -5, 5, 10, MIN, MAX, AIR, dst, 1, 2);
        for (int i = 0; i < dst.length; i += 2) assertSame(untouched, dst[i]);
        assertArrayEquals(new Object[]{null, null, null, known, AIR, AIR, AIR, AIR, AIR, null},
            java.util.stream.IntStream.range(0, 10).mapToObj(i -> dst[1 + i * 2]).toArray());
        assertEquals(8, column.reads);
        assertEquals(1, column.probes);

        OpenAirSections.copyColumn(column, -2, -5, 5, 10, 0, -1, AIR, dst, 1, 2);
        for (int i = 1; i < dst.length; i += 2) assertNull(dst[i]); // Out of volume after recenter.
        assertEquals(8, column.reads);
        assertEquals(1, column.probes);
    }

    @Test void anUnloadedOrReplacedColumnCannotReuseAnEarlierProof() {
        var column = new Column();
        Object[] dst = new Object[8];
        column.firstOpen = MIN; // A loaded column empty throughout its legal build height.
        column.copy(dst);
        for (Object s : dst) assertSame(AIR, s);

        column.firstOpen = Integer.MAX_VALUE; // Unload in the same frame.
        column.copy(dst);
        for (Object s : dst) assertNull(s);

        column.firstOpen = 1; // Replacement contains a roof or an emitter in section zero.
        column.copy(dst);
        for (int y = MIN; y <= MAX; y++) assertSame(y < 1 ? null : AIR, dst[y - MIN]);
        assertEquals(3, column.probes);

        Object emitter = new Object();
        column.captured.put(0, emitter); // The full capture now provides the actual emitting section.
        column.copy(dst);
        assertSame(emitter, dst[-MIN]);
        assertNull(dst[-1 - MIN]); // Missing air below a roof retains unknown visibility.
    }

    @Test void equivalentFullCapturesKeepIdentityAndAvoidColumnQueries() {
        var column = new Column();
        Object[] early = new Object[8], full = new Object[8];
        column.firstOpen = MIN;
        column.copy(early);
        for (int y = MIN; y <= MAX; y++) column.captured.put(y, AIR);
        column.copy(full);
        assertArrayEquals(early, full);
        assertEquals(1, column.probes);

        column.captured.remove(-1); // A dirty canonical capture must be rechecked.
        column.firstOpen = 0;
        column.copy(full);
        assertNull(full[-1 - MIN]);
        assertEquals(2, column.probes);
    }

    @Test void eitherANonBlockingEmitterOrASuppliedRoofHeightCanWithholdProof() {
        int[] tops = new int[256];
        Arrays.fill(tops, -65);
        java.util.function.IntBinaryOperator height = (x, z) -> tops[x + 16 * z];
        assertEquals(-4, OpenAirSections.firstOpen(-4, 4, height)); // Empty negative-height native column.
        assertEquals(1, OpenAirSections.firstOpen(1, 4, height));   // A torch at y=0 leaves these tops untouched.
        tops[255] = 0; // One height from a replacement roof is authoritative even before section data agrees.
        assertEquals(1, OpenAirSections.firstOpen(-4, 4, height));
        tops[255] = -17;
        assertEquals(-1, OpenAirSections.firstOpen(-4, 4, height));
        assertEquals(4, OpenAirSections.firstOpen(4, 4, (x, z) -> { throw new AssertionError(); }));
    }

    @Test void aFullyCapturedEmptySectionRequiresEveryHeightBelowItsFloor() {
        int[] tops = new int[256];
        Arrays.fill(tops, -33);
        assertTrue(OpenAirSections.entirelyAbove(-2, tops));
        tops[255] = -32;
        assertFalse(OpenAirSections.entirelyAbove(-2, tops));
        tops[255] = 288;
        assertFalse(OpenAirSections.entirelyAbove(-2, tops));
        Arrays.fill(tops, Integer.MIN_VALUE);
        assertTrue(OpenAirSections.entirelyAbove(-4, tops));
    }
}
