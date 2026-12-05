package io.github.lkjsxc.sunsunlantern.core;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Geometry witness for the two separate sky-open coloured floor apertures.
 * The transport scene uses representative map colours, not screenshot sampling. */
final class ColorApertureTest {
    private static final int STONE = VoxelTransport.DIFFUSE | 0x707070;
    private static final int RED = VoxelTransport.DIFFUSE | 0x993333;
    private static final int GREEN = VoxelTransport.DIFFUSE | 0x7fcc19;
    private record Room(boolean shut) implements VoxelTransport.Scene {
        @Override public int cell(int x, int y, int z) {
            if (x < 3 || x > 21 || z < 2 || z > 17 || y < 0 || y > 6) return VoxelTransport.AIR;
            if (y == 0) {
                if (z >= 3 && z <= 7 && x >= 4 && x <= 11) return RED;
                if (z >= 3 && z <= 7 && x >= 13 && x <= 20) return GREEN;
                return STONE;
            }
            if (!shut && y == 6 && z >= 3 && z <= 7
                && ((x >= 5 && x <= 10) || (x >= 14 && x <= 19))) return VoxelTransport.AIR;
            if (y == 6 || x == 3 || x == 21 || z == 2 || z == 17 || (x == 12 && z <= 7)) return STONE;
            return VoxelTransport.AIR;
        }
        @Override public boolean openSky(int x, int y, int z) {
            for (int yy = y; yy <= 6; yy++) if (cell(x, yy, z) != VoxelTransport.AIR) return false;
            return true;
        }
        @Override public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return List.of(); }
    }
    private static DiffuseField solve(Room room, DiffuseField.Quality quality) {
        var field = new DiffuseField(room, new VoxelTransport.Domain(-4, -10, -4, 32),
            new VoxelTransport.Sun(0, 1, 0, 1), quality);
        int slices = 0;
        while (!field.complete()) {
            assertTrue(field.advance(quality.sliceNs).size() <= 8);
            assertTrue(++slices < 30000, "solver must make bounded progress");
        }
        return field;
    }

    private static double[] wall(DiffuseField f, int x, int normal, int z) {
        var rgb = new double[3];
        for (int y = 1; y <= 3; y++) {
            var sample = f.incident(x, y, z, normal);
            for (int c = 0; c < 3; c++) rgb[c] += (sample[c + 3] + sample[c + 6]) / 3.0;
        }
        return rgb;
    }

    @Test void separatedColourSpillAtNoonAndBlackWhenShut() {
        for (var quality : DiffuseField.Quality.values()) {
            var open = solve(new Room(false), quality);
            assertTrue(open.incident(7, 0, 5, 1)[0] >= 1.0);
            assertTrue(open.incident(17, 0, 5, 1)[1] >= 0.96f);
            var red = wall(open, 3, 5, 5);
            var green = wall(open, 21, 4, 5);
            assertTrue(red[0] > 4 * Math.max(red[1], red[2]), "red indirect separation");
            assertTrue(green[1] > 2 * Math.max(green[0], green[2]), "green indirect separation");
            assertTrue(red[0] > wall(open, 3, 5, 10)[0], "red falloff");
            assertTrue(green[1] > wall(open, 21, 4, 10)[1], "green falloff");
            var closedRoom = new Room(true);
            var closed = solve(closedRoom, quality);
            for (int x = 3; x <= 21; x++) for (int y = 0; y <= 6; y++) for (int z = 2; z <= 17; z++) {
                if (!VoxelTransport.diffuse(closedRoom.cell(x, y, z))) continue;
                for (int n = 0; n < 6; n++) {
                    int px = x + VoxelTransport.DX[n], py = y + VoxelTransport.DY[n], pz = z + VoxelTransport.DZ[n];
                    if (px >= 4 && px <= 20 && py >= 1 && py <= 5 && pz >= 3 && pz <= 16
                        && closedRoom.cell(px, py, pz) == VoxelTransport.AIR)
                        assertArrayEquals(new float[9], closed.incident(x, y, z, n));
                }
            }
        }
    }
}
