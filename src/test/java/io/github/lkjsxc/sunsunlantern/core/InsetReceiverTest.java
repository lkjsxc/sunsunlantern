package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

final class InsetReceiverTest {
    private static DiffuseField field(VoxelTransportPacing.Rooms rooms, DiffuseField.Quality quality) {
        var f = new DiffuseField(rooms, VoxelTransportPacing.START, VoxelTransportPacing.SUN, quality);
        solve(f);
        return f;
    }

    private static void solve(DiffuseField field) {
        while (!field.complete()) field.advance(Long.MAX_VALUE);
    }

    @Test void topReceivesLightWithoutChangingAnySurroundingTransport() {
        for (var quality : DiffuseField.Quality.values()) {
            var rooms = new VoxelTransportPacing.Rooms();
            rooms.set(7, 3, 7, VoxelTransport.BLOCKER);
            var blocker = field(rooms, quality);
            rooms.set(7, 3, 7, VoxelTransport.INSET_TOP);
            var inset = field(rooms, quality);
            assertTrue(inset.incident(7, 3, 7, 1)[0] > 0);
            for (int n = 0; n < 6; n++) {
                assertEquals(n == 1, inset.visibilitySamples(7, 3, 7, n) > 0);
            }
            var ray = new VoxelTransport.Ray();
            assertEquals(VoxelTransport.OCCLUDED, ray.cast(rooms, 7.5, 6, 7.5, 0, -1, 0, 5, false));
            for (int x = 3; x <= 12; x++) for (int y = 3; y <= 12; y++) for (int z = 3; z <= 12; z++) {
                if (x == 7 && y == 3 && z == 7) continue;
                for (int n = 0; n < 6; n++) {
                    assertArrayEquals(blocker.incident(x, y, z, n), inset.incident(x, y, z, n));
                }
            }
            // Its own lighting samples the same cell-scale face as an ordinary top.
            rooms.set(7, 3, 7, VoxelTransport.DIFFUSE); // zero donor reflectance
            var blackCube = field(rooms, quality);
            assertArrayEquals(blackCube.incident(7, 3, 7, 1), inset.incident(7, 3, 7, 1));
        }
    }

    @Test void emissionAlphaCertifiesOnlyAnExposedInsetReceiver() {
        for (var quality : DiffuseField.Quality.values()) {
            var rooms = new VoxelTransportPacing.Rooms();
            rooms.set(7, 3, 7, VoxelTransport.INSET_TOP);
            var field = new DiffuseField(rooms, VoxelTransportPacing.START, VoxelTransportPacing.SUN, quality);
            boolean found = false;
            while (!field.complete()) {
                for (var band : field.advance(Long.MAX_VALUE)) {
                    if (band.y() != 3 || band.z() != 7) continue;
                    for (int x = 0; x < VoxelTransportPacing.START.size(); x++) {
                        for (int face = 0; face < 6; face++) {
                            int start = (x * 6 + face) * DiffuseField.LAYERS * 4;
                            assertEquals(x == 7 && face == 1 ? 1f : 0f,
                                Float.float16ToFloat(band.texels()[start + 19]));
                        }
                    }
                    found = true;
                }
            }
            assertTrue(found);
        }
    }

    @Test void closingTheApertureAndRemovingTheOnlyLightReturnTheInsetToBlack() {
        for (var quality : DiffuseField.Quality.values()) {
            var rooms = new VoxelTransportPacing.Rooms();
            rooms.set(7, 3, 7, VoxelTransport.INSET_TOP);
            var field = field(rooms, quality);
            rooms.shutter(true);
            field.restart(rooms, VoxelTransportPacing.SUN, new DirtyRegions().blockColumn(7, 7));
            solve(field);
            assertArrayEquals(new float[9], field.incident(7, 3, 7, 1));
            rooms.lamp(true);
            field.restart(rooms, VoxelTransportPacing.SUN, true);
            solve(field);
            assertTrue(field.incident(7, 3, 7, 1)[0] > 0);
            rooms.lamp(false);
            field.restart(rooms, VoxelTransportPacing.SUN, true);
            solve(field);
            assertArrayEquals(new float[9], field.incident(7, 3, 7, 1));
        }
    }
}
