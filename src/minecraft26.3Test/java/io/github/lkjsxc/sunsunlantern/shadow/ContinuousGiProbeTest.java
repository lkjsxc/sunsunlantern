package io.github.lkjsxc.sunsunlantern.shadow;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

final class ContinuousGiProbeTest {
    @Test void halfColorExportPreservesExactlyRepresentableValues() {
        assertTrue(ContinuousGiReference.primaryMatches(0x1p-24, 0x1p-24, 16));
        assertFalse(ContinuousGiReference.primaryMatches(0, 0x1p-24, 16));
        assertFalse(ContinuousGiReference.primaryMatches(1 - 0x1p-11, 1, 16));
        assertFalse(ContinuousGiReference.primaryMatches(0, 1, 32));
        double inexact = 0.00125f;
        for (int word = 5405; word <= 5408; word++) {
            double observed = Float.float16ToFloat((short) word);
            assertEquals(word == 5406 || word == 5407, ContinuousGiReference.primaryMatches(observed, inexact, 16));
            assertFalse(ContinuousGiReference.primaryMatches(observed, inexact, 32));
        }
    }

    @Test void parityAndLimits() {
        assertEquals(ContinuousGi.P, ContinuousGi.bank(0));
        for (int k = 1; k <= 8; k++) {
            assertEquals(k % 2 == 1 ? ContinuousGi.A : ContinuousGi.B, ContinuousGi.bank(k));
            assertNotEquals(ContinuousGi.bank(k - 1), ContinuousGi.bank(k));
        }
        assertThrows(IllegalArgumentException.class, () -> ContinuousGi.bank(9));
        assertThrows(IllegalArgumentException.class, () -> ContinuousGiProbe.Job.parse("quad 16 1 0 2"));
        assertEquals(720, ContinuousGiProbe.Job.parse("local-64-8 16 4 600 12").total());
    }

    @Test void structurallyPresentEvenWhenUnderflowedAndNeverInferValidityFromLight() {
        var r = new ContinuousGiReference(ContinuousGiFixtures.build("status", true));
        var result = r.solve(true, 1, 0).values();
        assertEquals(0, result[0]);
        assertEquals(0, result[3]);
        assertEquals(1, result[4 * 11 + 3]);
        assertEquals(0, result[4 * 12 + 3]);
        assertEquals(0, result[4 * 10]);
        assertEquals(0, result[4 * 8 + 3]);
        assertTrue(result[4 * 2] > 0);
        assertEquals(0, r.solve(true, 3, 16).values()[4 * 2 + 3]);
        assertTrue(r.solve(false, 1, 0).values()[0] > 0);
    }

    @Test void staleGenerationCannotContribute() {
        var r = new ContinuousGiReference(ContinuousGiFixtures.build("stale", true));
        assertEquals(-1, r.donor[0]);
        var value = r.solve(true, 4, 0).values();
        assertEquals(r.frozen[0], value[0]);
        assertEquals(0, value[3]);
        assertEquals(0, value[4 * 15 + 3]);
    }

    @Test void finitePrefixSettledAndRoundedSolutionsAreDistinct() {
        var r = new ContinuousGiReference(ContinuousGiFixtures.build("slow", true));
        var o1 = r.solve(false, -1, 0);
        assertEquals(10, o1.values()[0], 1e-12);
        assertTrue(o1.iterations() > 8);
        assertEquals(9.990243902438987, r.solve(true, -1, 0).values()[0], 1e-12);
        double o2 = r.solve(false, 6, 0).values()[0];
        double o3 = r.solve(true, 6, 0).values()[0];
        assertEquals(5.215569385612832, o3, 1e-12);
        assertNotEquals(o2, o3);
        assertNotEquals(o3, r.solve(true, 6, 16).values()[0]);
        assertNotEquals(o3, r.solve(true, 6, 32).values()[0]);
        var corridor = new ContinuousGiReference(ContinuousGiFixtures.build("corridor", true));
        assertEquals(0, corridor.solve(true, 8, 0).values()[0]);
        assertTrue(corridor.solve(true, -1, 0).values()[0] > 0);
    }

    @Test void physicalBlockerAtRayEndIsOutsideTheNegativeAnchorSegment() {
        var r = new ContinuousGiReference(ContinuousGiFixtures.build("endpoints", true));
        var value = r.solve(true, 4, 16).values();
        assertEquals(0, value[0]);
        assertEquals(1, value[3]);
        assertTrue(value[4] > 0);
        assertEquals(value[4], value[8]);
        assertEquals(0, value[15]);
    }
}
