package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.GiTracePlane.State;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import org.junit.jupiter.api.Test;

final class GiTracePlaneTest {
    private static final int SIZE = 4, WORDS = (DiffuseField.LAYERS + 1) * 4;
    private final GiTracePlane plane = new GiTracePlane(SIZE, -1);
    private final byte[] mask = new byte[SIZE * SIZE];
    private Domain domain = new Domain(-2, -2, -2, SIZE);

    private void upload(int x, int z, float visibility, float target, float previous, float oldCoverage, float start) {
        upload(x, z, visibility, target, previous, oldCoverage, start, visibility);
    }

    private void upload(int x, int z, float visibility, float target, float previous, float oldCoverage,
                        float start, float oldVisibility) {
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
        staging.put(face + 11, Float.floatToFloat16((float)Math.floor(start)));
        staging.put(face + 15, Float.floatToFloat16(start - (float)Math.floor(start)));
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

    private GiTracePlane.Sample at(int x, int z, float clock) {
        return plane.sample(domain, x, z, -0.5, 0, -0.5, clock);
    }

    @Test void onlySubmittedRowsAndValidityAreVisibleAcrossWrappedWorldSlots() {
        assertEquals(State.pending, at(-2, -1, 0).state());
        assertTrue(Float.isNaN(at(-2, -1, 0).centerY()));
        upload(-1, -1, 3, 2, 0, 0, 0);
        var full = ByteBuffer.allocate(SIZE * SIZE * SIZE);
        int slot = (SIZE - 1) * SIZE * SIZE + (SIZE - 1) * SIZE + SIZE - 1;
        full.put(slot, (byte)255);
        plane.mask(full);
        assertEquals(0, full.position());
        assertEquals(2, at(-1, -1, 10).centerY());
        assertEquals(0.5f, at(-1, -1, 10).bounce1Y());
        domain = new Domain(-1, -2, -2, SIZE);
        assertEquals(State.outside, at(-2, -1, 10).state());
        assertEquals(2, at(-1, -1, 10).red());
        assertEquals(State.pending, at(2, -1, 10).state());
        valid(-1, -1, 127);
        assertEquals(State.revoked, at(-1, -1, 10).state());
        assertEquals(0, at(-1, -1, 10).centerY());
        assertEquals(1, at(-1, -1, 10).coverage());
    }

    @Test void distinguishesPackedTargetFromDisplayedLightAcrossClockWrapAndRevocation() {
        upload(-1, -1, 3, 4, 2, 0.5f, 1023.75f);
        valid(-1, -1, 128);
        var midpoint = at(-1, -1, 0.25f);
        assertEquals(0.5, midpoint.transitionWeight());
        assertEquals(0.75, midpoint.transitionCoverage());
        assertEquals(4, midpoint.targetCenterY());
        assertEquals(2.5, midpoint.centerY());
        assertEquals(2.5, midpoint.meanY());
        assertEquals(2.5 / 0.75, midpoint.localCenterY(), 1e-5);
        assertEquals(0.75 * FarOptics.coverage(SIZE, 1.5, 0), midpoint.displayedTargetIndirectY(), 1e-6);
        assertEquals(0, plane.sample(domain, -1, -1, 100, 0, -0.5, 0.25f).displayedTargetIndirectY());
        assertEquals(0, at(-1, -1, 1023.749f).transitionWeight()); // tiny negative at rounded start
        assertEquals(1, at(-1, -1, 1.0f).transitionWeight());
        upload(-1, -1, 3, 4, 0, 0, 1.25f);
        var first = at(-1, -1, 1.25f);
        assertEquals(0, first.centerY());
        assertEquals(0, first.localCenterY());
        assertEquals(0, first.coverage());
        assertEquals(0, first.displayedTargetIndirectY());
        assertEquals(1.5, first.bounce1Y() + first.bounce2Y());
        assertTrue(at(-1, -1, 1.251f).displayedTargetIndirectY() > 0);
        valid(-1, -1, 127);
        assertEquals(0, at(-1, -1, 1.251f).meanY()); // revocation never retains history
    }

    @Test void oldAndNewVisibilityClassifyTheSameFadingNeighborIndependently() {
        upload(-1, -1, 1.5f, 1, 0, 0, 0);
        valid(-1, -1, 255);
        upload(0, -1, 2, 5, 3, 1, 0, 1.5f);
        valid(0, -1, 128);
        // One of two horizontal neighbors, weighted by 1/4 at quadrant centers.
        assertEquals(1.25, at(-1, -1, 0).meanY(), 1e-6);
        assertEquals(1.125, at(-1, -1, 0.5f).meanY(), 1e-6);
        assertEquals(1, at(-1, -1, 1).meanY(), 1e-6);
        assertEquals(1, at(-1, -1, 0).targetMeanY());

        // Center changes class too. Its old and new endpoints borrow from
        // different neighbor components before the two results are combined.
        upload(-1, -1, 2, 2, 1, 1, 0, 1.5f);
        valid(-1, -1, 128);
        assertEquals(1.25, at(-1, -1, 0).meanY(), 1e-6);
        assertEquals((1.125 + 2.1875) / 2, at(-1, -1, 0.5f).meanY(), 1e-6);
        assertEquals(2.375, at(-1, -1, 1).meanY(), 1e-6);
    }

    @Test void fractionalNeighborsWeightBothBilinearAxesAndTheDiagonal() {
        upload(-1, -1, 1.5f, 1, 0, 0, 0);
        valid(-1, -1, 255);
        upload(0, -1, 1.5f, 3, 0, 0, 0);
        upload(-1, 0, 1.5f, 5, 0, 0, 0);
        upload(0, 0, 1.5f, 9, 0, 0, 0);
        valid(0, -1, 128);
        valid(-1, 0, 128);
        valid(0, 0, 128);
        // The positive-X/Z quadrant has left=1.5, right=3.375 and weightX=0.125.
        assertEquals((1.734375 + 1.25 + 1.5 + 1.0) / 4, at(-1, -1, 0.5f).meanY(), 1e-6);
    }

    @Test void neighborEntersFractionallyAndBeamAndVisibilityRemainIndependent() {
        upload(-1, -1, 1.5f, 1, 0, 0, 0);
        upload(0, -1, 1.5f, 3, 0, 0, 0);
        valid(-1, -1, 255);
        valid(0, -1, 128);
        assertEquals(1, at(-1, -1, 0).meanY());
        assertEquals(1.125, at(-1, -1, 0.5f).meanY(), 1e-6);
        assertEquals(1.25, at(-1, -1, 0.5f).targetMeanY(), 1e-6);
        upload(-1, 0, 2, 8, 0, 0, 0);
        valid(-1, 0, 255);
        assertEquals(1.125, at(-1, -1, 0.5f).meanY(), 1e-6);
        upload(-1, -1, 3, 1, 0, 0, 0);
        assertEquals(1, at(-1, -1, 0.5f).meanY());
        upload(-1, -1, 1.5f, 0, 0, 0, 0);
        assertEquals(0, at(-1, -1, 0.5f).meanY());
        upload(-1, -1, 0, 0, 0, 0, 0);
        assertEquals(State.absent, at(-1, -1, 0.5f).state());
    }
}
