package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransportPacing.*;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransportCacheTest.*;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;

final class VoxelTransportHeldLightTest {
    private static final float[] BLACK = new float[9];

    private static HeldLight torch(double x) {
        return new HeldLight(x, 5.5, 7.5, 0.9f, 0.477f, 0.18f, 8);
    }

    @Test void movingHeldLightSharesBouncesWithoutRetracingOrLeakingThroughOneBlockWall() {
        for (var quality : Quality.values()) {
            var scene = new Rooms();
            scene.shutter(true);
            for (int y = 4; y <= 11; y++) for (int z = 4; z <= 11; z++) scene.set(8, y, z, WALL);
            var field = solve(scene, START, DARK, quality);
            long links = field.visibilityRebuilds(), rays = field.visibilityRays();
            long stamp = field.visibilityVersion(6, 3, 7, 1);
            float[] direct = new float[7], first = new float[7], higher = new float[7];
            for (int step = 0; step < direct.length; step++) {
                // Move in half-block increments inside the left compartment.
                scene.held(List.of(torch(4.5 + step * 0.5)));
                field.restart(scene, DARK, new DirtyRegions());
                finish(field, quality);
                float[] incident = field.incident(6, 3, 7, 1);
                direct[step] = incident[0];
                first[step] = incident[3];
                higher[step] = incident[6];
                assertTrue(direct[step] > 0 && first[step] > 0 && higher[step] > 0);
                assertArrayEquals(BLACK, field.incident(10, 3, 7, 1));
                assertArrayEquals(BLACK, field.incident(25, 3, 23, 1));
                assertEquals(stamp, field.visibilityVersion(6, 3, 7, 1));
                assertEquals(links, field.visibilityRebuilds());
                assertEquals(rays, field.visibilityRays());
                equalField(scene, START, solve(scene, START, DARK, quality), field);
            }
            for (int i = 1; i <= 4; i++) assertTrue(direct[i] > direct[i - 1]);
            assertTrue(direct[4] > direct[5] && direct[5] > direct[6]);
            assertEquals(direct[3], direct[5]);
            assertEquals(direct[2], direct[6]);
            for (int i = 1; i < direct.length; i++) {
                assertTrue(Math.abs(first[i] - first[i - 1]) < 0.08);
                assertTrue(Math.abs(higher[i] - higher[i - 1]) < 0.08);
            }
            System.out.printf("%s moving red primary %s first %s higher %s%n",
                quality, Arrays.toString(direct), Arrays.toString(first), Arrays.toString(higher));

            // Crossing into a separate compartment must remove all prior left-side radiance.
            scene.held(List.of(torch(10.5)));
            field.restart(scene, DARK, true);
            finish(field, quality);
            assertArrayEquals(BLACK, field.incident(6, 3, 7, 1));
            assertTrue(field.incident(10, 3, 7, 1)[0] > 0);
            equalField(scene, START, solve(scene, START, DARK, quality), field);

            // Interrupt a light-only generation; the latest position wins without retracing.
            scene.held(List.of(torch(5.5)));
            field.restart(scene, DARK, true);
            field.advance(0);
            scene.held(List.of(torch(100.5)));
            field.restart(scene, DARK, true);
            finish(field, quality);
            assertArrayEquals(BLACK, field.incident(6, 3, 7, 1));
            assertArrayEquals(BLACK, field.incident(10, 3, 7, 1));
            equalField(scene, START, solve(scene, START, DARK, quality), field);

            scene.held(List.of(torch(6.5)));
            field.restart(scene, DARK, true);
            finish(field, quality);
            assertTrue(field.incident(6, 3, 7, 1)[0] > 0);
            scene.held(List.of());
            field.restart(scene, DARK, true);
            finish(field, quality);
            assertArrayEquals(BLACK, field.incident(6, 3, 7, 1));
            assertArrayEquals(BLACK, field.incident(10, 3, 7, 1));
            equalField(scene, START, solve(scene, START, DARK, quality), field);
            assertEquals(links, field.visibilityRebuilds());
            assertEquals(rays, field.visibilityRays());
            System.out.printf(Locale.ROOT, "%s movement/unequip visibility rebuilds %d rays %d; blocked and cleared RGB all zero%n",
                quality, field.visibilityRebuilds() - links, field.visibilityRays() - rays);
        }
    }

    @Test void pointSourceInjectionIsIdenticalAtEqualReachAndRespectsCustomReach() {
        var scene = new Rooms();
        var light = new HeldLight(7.5, 5.5, 7.5, 0.75f, 0.4f, 0.2f, 12);
        scene.lights(List.of(new Emitter(light.x(), light.y(), light.z(), light.red(), light.green(), light.blue())));
        var ray = new VoxelTransport.Ray();
        var placed = new float[3];
        VoxelTransport.direct(scene, DARK, ray, 7.5, 4.0001, 7.5, 1, 0, placed, 0);
        assertTrue(placed[0] > 0);
        scene.lights(List.of());
        scene.held(List.of(light));
        var held = new float[3];
        VoxelTransport.direct(scene, DARK, ray, 7.5, 4.0001, 7.5, 1, 0, held, 0);
        assertArrayEquals(placed, held);
        scene.held(List.of(new HeldLight(light.x(), light.y(), light.z(), light.red(), light.green(), light.blue(), 1)));
        VoxelTransport.direct(scene, DARK, ray, 7.5, 4.0001, 7.5, 1, 0, held, 0);
        assertArrayEquals(new float[3], held);
    }

    @Test void heldInputIsBoundedAndSnapshottedBeforeWorkerSlices() {
        assertThrows(IllegalArgumentException.class, () -> new HeldLight(0, 0, 0, 1, 1, 1, 13));
        assertThrows(IllegalArgumentException.class, () -> new HeldLight(Double.NaN, 0, 0, 1, 1, 1, 12));
        assertThrows(IllegalArgumentException.class, () -> new HeldLight(0, 0, 0, 1, -1, 1, 12));
        var scene = new Rooms();
        var mutable = new ArrayList<HeldLight>();
        mutable.add(torch(6.5));
        scene.held(mutable);
        var field = new DiffuseField(scene, START, DARK, Quality.FAST);
        mutable.clear(); // The in-flight generation owns an immutable source snapshot.
        finish(field, Quality.FAST);
        assertTrue(field.incident(6, 3, 7, 1)[0] > 0);
        scene.held(List.of(torch(4.5), torch(5.5), torch(6.5)));
        assertThrows(IllegalArgumentException.class, () -> field.restart(scene, DARK, true));
        assertTrue(field.complete());
        assertTrue(field.incident(6, 3, 7, 1)[0] > 0);
        assertThrows(IllegalArgumentException.class, () -> new DiffuseField(scene, START, DARK));
    }

    @Test void sunTintAndPlacedSourcePositionChangeAreVisibilityNeutral() {
        for (var quality : Quality.values()) {
            var scene = new Rooms();
            var field = solve(scene, START, SUN, quality);
            long rays = field.visibilityRays(), links = field.visibilityRebuilds();
            var sunset = new Sun(0, 1, 0, 1, 0.9f, 0.45f, 0.18f);
            field.restart(scene, sunset, true);
            finish(field, quality);
            float[] tinted = field.incident(7, 3, 7, 1);
            assertTrue(tinted[0] > tinted[1] && tinted[1] > tinted[2]);
            equalField(scene, START, solve(scene, START, sunset, quality), field);
            scene.lights(List.of(new Emitter(6.5, 5.5, 7.5, 0.8f, 0.4f, 0.2f)));
            field.restart(scene, sunset, true);
            finish(field, quality);
            scene.lights(List.of(new Emitter(7.5, 5.5, 7.5, 0.4f, 0.2f, 0.1f)));
            field.restart(scene, sunset, true);
            finish(field, quality);
            equalField(scene, START, solve(scene, START, sunset, quality), field);
            assertEquals(rays, field.visibilityRays());
            assertEquals(links, field.visibilityRebuilds());
        }
    }
}
