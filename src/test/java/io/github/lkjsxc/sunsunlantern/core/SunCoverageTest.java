package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.VoxelTransport.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

final class SunCoverageTest {
    private static final Scene ROOF = new Scene() {
        public int cell(int x, int y, int z) {
            return y == 0 || (y == 3 && x < 1) ? DIFFUSE | 0xffffff : AIR;
        }
        public boolean openSky(int x, int y, int z) { return y > (x < 1 ? 3 : 0); }
        public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
    };

    private static Sun beam(double slope) {
        double y = 1 / Math.sqrt(1 + slope * slope);
        return new Sun(slope * y, y, 0, 1, 1, 1, 1, 0, 0, 0, 0);
    }

    @Test void movingRoofEdgeChangesOneSampleAtATime() {
        Ray ray = new Ray();
        float[] rgb = new float[3];
        int previous = 0;
        for (int key = 0; key <= 50; key++) {
            Sun sun = beam(key * .01);
            direct(ROOF, sun, ray, .5, point(0, 1), .5, 1, 0, rgb, 0);
            int count = Math.round(rgb[0] / (float) sun.y() * 5);
            assertTrue(count == previous || count == previous + 1);
            if (key == 0) assertEquals(0, count);
            previous = count;
            direct(ROOF, sun, ray, -10.5, point(0, 1), .5, 1, 0, rgb, 0);
            assertEquals(0f, rgb[0]);
            direct(ROOF, sun, ray, 10.5, point(0, 1), .5, 1, 0, rgb, 0);
            assertEquals((float) sun.y(), rgb[0]);
        }
        assertEquals(5, previous);
    }

    @Test void rangeLimitTieCanBlockOnlyTheCenterLane() {
        Scene wall = new Scene() {
            public int cell(int x, int y, int z) { return x >= 2 ? BLOCKER : AIR; }
            public boolean openSky(int x, int y, int z) { return true; }
            public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        double dx = .9999 / (56 + 2e-11), dy = 55.5 / (56 - 2e-11);
        Sun sun = new Sun(dx, dy, Math.sqrt(1 - dx * dx - dy * dy), 1, 1, 1, 1, 0, 0, 0, 0);
        Ray ray = new Ray();
        float[] rgb = new float[3];
        direct(wall, sun, ray, point(0, 1), .5, .5, 5, 0, rgb, 0);
        assertEquals(.8f * (float) dx, rgb[0]);
    }

    @Test void partlyLitPrimaryMatchesReferenceAndResumesOneCastPerStep() {
        Sun sun = beam(.24);
        Ray ray = new Ray();
        ray.primary.begin(ROOF, sun, ray, .5, point(0, 1), .5, 1, 0, List.of());
        assertEquals(1, ray.casts);
        while (!ray.primary.complete()) {
            long before = ray.casts;
            ray.primary.step(ROOF, ray);
            assertEquals(before + 1, ray.casts);
        }
        float[] direct = new float[3];
        ray.primary.write(direct, 0);
        assertTrue(ray.primary.sunlit());
        assertTrue(direct[0] > 0 && direct[0] < sun.y());
        var reference = new VoxelReference(ROOF, sun).converge(List.of(new VoxelReference.Face(0, 0, 0, 1)), 1024);
        assertEquals((double) direct[0], reference.incident()[0]);
        for (var quality : DiffuseField.Quality.values()) {
            var field = new DiffuseField(ROOF, new Domain(0, 0, 0, 4), sun, quality);
            while (!field.complete()) field.advance(quality.sliceNs);
            assertEquals(direct[0], field.incident(0, 0, 0, 1)[0]);
        }
    }
}
