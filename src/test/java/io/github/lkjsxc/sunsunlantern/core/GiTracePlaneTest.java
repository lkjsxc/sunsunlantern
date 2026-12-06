package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.GiTracePlane.State;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import org.junit.jupiter.api.Test;

final class GiTracePlaneTest {
    private static final int SIZE = 4, WORDS = (DiffuseField.LAYERS + 1) * 4;
    private static final float PHASE = 0.375f;
    private final GiTracePlane plane = new GiTracePlane(SIZE, -1);
    private final byte[] mask = new byte[SIZE * SIZE];
    private Domain domain = new Domain(-2, -2, -2, SIZE);

    private void upload(int x, int z, float visibility, float target, float previous, float oldCoverage) {
        upload(x, z, visibility, target, previous, oldCoverage, visibility);
    }

    private void upload(int x, int z, float visibility, float target, float previous, float oldCoverage,
                        float oldVisibility) {
        var staging = ShortBuffer.allocate(7 + 6 * WORDS);
        staging.position(7);
        int face = staging.position() + WORDS;
        for (int c = 0; c < 3; c++) {
            staging.put(face + c, Float.floatToFloat16(target));
            staging.put(face + 8 + c, Float.floatToFloat16(0.25f * target));
            staging.put(face + 12 + c, Float.floatToFloat16(0.125f * target));
            staging.put(face + 20 + c, Float.floatToFloat16(previous));
        }
        staging.put(face + 3, Float.floatToFloat16(visibility));
        staging.put(face + 7, Float.floatToFloat16(oldVisibility));
        staging.put(face + 23, Float.floatToFloat16(oldCoverage));
        int row = (SIZE - 1) * SIZE + Math.floorMod(z, SIZE);
        var saved = plane.capture(staging, row, 1);
        assertEquals(7, staging.position());
        assertNull(plane.capture(staging, 0, 1));
        staging.put(face, (short)0); // render thread has already reused the upload buffer
        plane.radiance(saved, Math.floorMod(x, SIZE), row);
    }

    private void valid(int x, int z, int value) {
        mask[Math.floorMod(z, SIZE) * SIZE + Math.floorMod(x, SIZE)] = (byte)value;
        plane.maskSlice(mask);
    }

    private GiTracePlane.Sample at(int x, int z) {
        return plane.sample(domain, x, z, -0.5, 0, -0.5, PHASE);
    }

    @Test void onlySubmittedRowsAndValidityAreVisibleAcrossWrappedWorldSlots() {
        assertEquals(State.pending, at(-2, -1).state());
        assertTrue(Float.isNaN(at(-2, -1).centerY()));
        upload(-1, -1, 3, 2, 0, 0);
        var full = ByteBuffer.allocate(SIZE * SIZE * SIZE);
        int slot = (SIZE - 1) * SIZE * SIZE + (SIZE - 1) * SIZE + SIZE - 1;
        full.put(slot, (byte)255);
        plane.mask(full);
        assertEquals(0, full.position());
        assertEquals(2, at(-1, -1).centerY());
        assertEquals(0.5f, at(-1, -1).bounce1Y());
        domain = new Domain(-1, -2, -2, SIZE);
        assertEquals(State.outside, at(-2, -1).state());
        assertEquals(2, at(-1, -1).red());
        assertEquals(State.pending, at(2, -1).state());
        valid(-1, -1, 1);
        assertEquals(State.revoked, at(-1, -1).state());
        assertEquals(0, at(-1, -1).centerY());
        assertEquals(1, at(-1, -1).coverage());
    }

    @Test void distinguishesStagedTargetFromDisplayedLightThroughSubmittedMaskChanges() {
        upload(-1, -1, 3, 4, 2, 0.5f);
        valid(-1, -1, 128);
        float w = (125 + PHASE) / 252f;
        float coverage = (1 - w) * 0.5f + w;
        float displayed = (1 - w) + 4 * w;
        var midpoint = at(-1, -1);
        assertEquals(w, midpoint.transitionWeight());
        var nextPhase = plane.sample(domain, -1, -1, -0.5, 0, -0.5, PHASE + 0.25f);
        assertEquals(0.25f / 252, nextPhase.transitionWeight() - w, 1e-7);
        assertEquals(coverage, midpoint.transitionCoverage());
        assertEquals(4, midpoint.targetCenterY());
        assertEquals(displayed, midpoint.centerY(), 1e-6);
        assertEquals(displayed, midpoint.meanY(), 1e-6);
        assertEquals(displayed / coverage, midpoint.localCenterY(), 1e-5);
        assertEquals(1.5 * w * FarOptics.coverage(SIZE, 1.5, 0), midpoint.displayedTargetIndirectY(), 1e-6);
        assertEquals(0, plane.sample(domain, -1, -1, 100, 0, -0.5, PHASE).displayedTargetIndirectY());

        upload(-1, -1, 3, 4, 0, 0);
        valid(-1, -1, 2);
        var first = at(-1, -1);
        assertEquals(0, first.centerY());
        assertEquals(0, first.localCenterY());
        assertEquals(0, first.coverage());
        assertEquals(0, first.displayedTargetIndirectY());
        assertEquals(1.5, first.bounce1Y() + first.bounce2Y());
        valid(-1, -1, 3);
        assertTrue(at(-1, -1).displayedTargetIndirectY() > 0);
        valid(-1, -1, 1);
        assertEquals(0, at(-1, -1).meanY());
    }

    @Test void oldAndNewVisibilityClassifyTheSameFadingNeighborIndependently() {
        upload(-1, -1, 1.5f, 1, 0, 0);
        valid(-1, -1, 255);
        upload(0, -1, 2, 5, 3, 1, 1.5f);
        float w = (125 + PHASE) / 252f;
        valid(0, -1, 2);
        assertEquals(1.25, at(-1, -1).meanY(), 1e-6);
        valid(0, -1, 128);
        float oldMean = 1 + 0.25f * (1 - w);
        assertEquals(oldMean, at(-1, -1).meanY(), 1e-6);
        valid(0, -1, 255);
        assertEquals(1, at(-1, -1).meanY(), 1e-6);
        assertEquals(1, at(-1, -1).targetMeanY());

        upload(-1, -1, 2, 2, 1, 1, 1.5f);
        valid(0, -1, 2);
        valid(-1, -1, 2);
        assertEquals(1.25, at(-1, -1).meanY(), 1e-6);
        valid(0, -1, 128);
        valid(-1, -1, 128);
        float newMean = 2 + 0.375f * w;
        assertEquals((1 - w) * oldMean + w * newMean, at(-1, -1).meanY(), 1e-6);
        valid(0, -1, 255);
        valid(-1, -1, 255);
        assertEquals(2.375, at(-1, -1).meanY(), 1e-6);
    }

    @Test void fractionalNeighborsWeightBothBilinearAxesAndTheDiagonal() {
        upload(-1, -1, 1.5f, 1, 0, 0);
        valid(-1, -1, 255);
        upload(0, -1, 1.5f, 3, 0, 0);
        upload(-1, 0, 1.5f, 5, 0, 0);
        upload(0, 0, 1.5f, 9, 0, 0);
        valid(0, -1, 128);
        valid(-1, 0, 128);
        valid(0, 0, 128);
        float w = (125 + PHASE) / 252f;
        float left = 1 + w;
        float right = 3 + 1.5f * w * w;
        float quadrant = left + 0.25f * w * (right - left);
        assertEquals((quadrant + (1 + 0.5f * w) + left + 1) / 4f, at(-1, -1).meanY(), 1e-6);
    }

    @Test void neighborEntersFractionallyAndBeamAndVisibilityRemainIndependent() {
        upload(-1, -1, 1.5f, 1, 0, 0);
        upload(0, -1, 1.5f, 3, 0, 0);
        valid(-1, -1, 255);
        valid(0, -1, 2);
        assertEquals(1, at(-1, -1).meanY());
        valid(0, -1, 128);
        float expected = 1 + 0.25f * (125 + PHASE) / 252f;
        assertEquals(expected, at(-1, -1).meanY(), 1e-6);
        assertEquals(1.25, at(-1, -1).targetMeanY(), 1e-6);
        upload(-1, 0, 2, 8, 0, 0);
        valid(-1, 0, 255);
        assertEquals(expected, at(-1, -1).meanY(), 1e-6);
        upload(-1, -1, 3, 1, 0, 0);
        assertEquals(1, at(-1, -1).meanY());
        upload(-1, -1, 1.5f, 0, 0, 0);
        assertEquals(0.375f * (125 + PHASE) / 252f, at(-1, -1).meanY(), 1e-6);
        upload(-1, -1, 0, 0, 0, 0);
        assertEquals(State.absent, at(-1, -1).state());
    }

    @Test void knownZeroIsARealNeighborAndRevokedOrDisconnectedFacesStayBlack() {
        upload(-1, -1, 1, 4, 0, 0);
        valid(-1, -1, 255);
        upload(0, -1, 1, 0, 0, 0);
        valid(0, -1, 255);
        assertEquals(3.5, at(-1, -1).meanY());
        assertEquals(0.5, at(0, -1).meanY());
        valid(0, -1, 1);
        assertEquals(0, at(0, -1).meanY());
        assertEquals(4, at(-1, -1).meanY());
        upload(-1, -1, 1, 0, 0, 0);
        upload(0, 0, 1, 9, 0, 0);
        valid(0, 0, 255);
        // The intervening cardinal faces are revoked or unknown.
        assertEquals(0, at(-1, -1).meanY());
    }
}
