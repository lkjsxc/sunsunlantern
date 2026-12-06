package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Band;
import io.github.lkjsxc.sunsunlantern.core.GiTracePlane.State;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;

final class GiTracePlaneTest {
    private static final int SIZE = 4;
    private final GiPublication pub = new GiPublication(SIZE);
    private final GiTracePlane plane = new GiTracePlane(SIZE, -1);
    private Domain domain = new Domain(-2, -2, -2, SIZE);

    private void upload(int z, int sweep, float visibility, float... light) {
        int y = -1 - domain.y();
        var values = new short[SIZE * 6 * DiffuseField.LAYERS * 4];
        for (int i = 0; i < light.length; i++) {
            int start = (6 * i + 1) * DiffuseField.LAYERS * 4;
            for (int c = 0; c < 3; c++) {
                values[start + c] = Float.floatToFloat16(light[i]);
                values[start + 8 + c] = Float.floatToFloat16(0.25f * light[i]);
                values[start + 12 + c] = Float.floatToFloat16(0.125f * light[i]);
            }
            values[start + 3] = Float.floatToFloat16(visibility);
        }
        var band = new Band(y, z - domain.z(), sweep, values);
        pub.publish(pub.solve(false), y, band.z(), sweep, 0,
            (offset, x, row, width) -> plane.radiance(band, offset, x, row, width));
    }

    private void mask() {
        var mask = ByteBuffer.allocate(SIZE * SIZE * SIZE);
        if (pub.writeMask(mask)) {
            plane.mask(mask);
            assertEquals(0, mask.position());
        }
    }

    private GiTracePlane.Sample at(int x, int z) {
        return plane.sample(domain, x, z, -0.5, 0, -0.5);
    }

    @Test void tracksAcceptedSubrangesAndWorldOverlapAcrossWrappedSlots() {
        pub.domain(domain);
        assertEquals(State.pending, at(-2, -1).state());
        assertTrue(Float.isNaN(at(-2, -1).centerY()));
        upload(-1, 0, 3, 1, 2, 3, 4);
        mask();
        for (int i = 0; i < SIZE; i++) assertEquals(i + 1, at(-2 + i, -1).centerY(), 1e-6);
        upload(-1, 0, 3, 8, 8, 8, 8);
        assertEquals(2, at(-1, -1).red()); // previously lit primary rejected despite new band texels

        domain = new Domain(-1, -2, -2, SIZE);
        pub.domain(domain);
        mask();
        assertEquals(State.outside, at(-2, -1).state());
        assertEquals(State.pending, at(2, -1).state());
        upload(-1, 0, 3, 7, 7, 7, 6);
        mask();
        assertEquals(2, at(-1, -1).red());
        assertEquals(6, at(2, -1).red());
        assertEquals(1.5, at(2, -1).bounce1Y(), 1e-6);
        assertEquals(0.75, at(2, -1).bounce2Y(), 1e-6);
        pub.invalidate(true);
        mask();
        assertEquals(State.revoked, at(-1, -1).state());
        assertEquals(0, at(-1, -1).centerY());
        assertEquals(1, at(-1, -1).coverage());
    }

    @Test void interpolationMeasuresHolesWhileKeepingMissingFacesAndBeamIndependent() {
        pub.domain(domain);
        upload(-1, 0, 1.5f, 0, 1, 3);
        mask();
        // Only the two right-hand quadrants borrow from the brighter neighbor.
        assertEquals(1, at(-1, -1).centerY(), 1e-6);
        assertEquals(1.25, at(-1, -1).meanY(), 1e-6);
        assertEquals(State.absent, at(1, -1).state());
        upload(0, 0, 2, 4, 4, 4, 4);
        mask();
        assertEquals(1.25, at(-1, -1).meanY(), 1e-6); // different sky visibility
        upload(-1, 1, 3, 0, 1, 3);
        assertEquals(1, at(-1, -1).meanY(), 1e-6); // direct beam bypasses interpolation
        upload(-1, 2, 1.5f, 0, 0, 3);
        assertEquals(0, at(-1, -1).meanY()); // a dark center cannot borrow light
        assertEquals(State.valid, at(-1, -1).state());
    }
}
