package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransportPacing.*;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelReference.Face;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;

final class VoxelNearFieldTest {
    private static final Sun DARK = new Sun(0, 1, 0, 0);
    private static final double[] BLACK = new double[9];

    private static void finish(DiffuseField field, Quality quality) {
        int calls = 0;
        while (!field.complete()) {
            assertTrue(field.advance(quality.sliceNs).size() <= 8);
            assertTrue(++calls < 25000);
        }
    }

    private static DiffuseField solve(Rooms scene, Sun sun, Quality quality) {
        var field = new DiffuseField(scene, START, sun, quality);
        finish(field, quality);
        return field;
    }

    private static double[] patch(DiffuseField field, List<Face> faces) {
        var rgb = new double[9];
        for (var f : faces) {
            var value = field.incident(f.x(), f.y(), f.z(), f.normal());
            for (int c = 0; c < 9; c++) rgb[c] += value[c] / (double) faces.size();
        }
        return rgb;
    }

    private static double error(double[] actual, double[] expected) {
        double delta = 0, energy = 0;
        for (int c = 0; c < 9; c++) {
            delta += Math.pow(actual[c] - expected[c], 2);
            energy += expected[c] * expected[c];
        }
        return Math.sqrt(delta / energy);
    }

    private static void reference(String name, Quality quality, double[] got,
                                  VoxelReference.Patch expected, double tolerance) {
        double relative = error(got, expected.incident());
        System.out.printf(Locale.ROOT, "%s %s relative %.9f reference convergence %.9f samples %d actual %s reference %s%n",
            quality, name, relative, expected.relativeChange(), expected.samples(), Arrays.toString(got),
            Arrays.toString(expected.incident()));
        assertTrue(expected.relativeChange() < 0.02, "reference did not converge");
        assertTrue(relative < tolerance, "near field vector error " + relative);
    }

    @Test void classificationIsSelectiveAndTracksNeighborSectionEdits() {
        for (var quality : Quality.values()) {
            var scene = new Rooms();
            // Isolated top face just before a section boundary: no receiver-side obstacle.
            scene.set(15, 16, 16, WALL);
            var field = solve(scene, SUN, quality);
            int ordinary = field.visibilitySamples(15, 16, 16, 1);
            assertEquals(quality == Quality.FAST ? 12 : 24, ordinary);
            long old = field.visibilityVersion(15, 16, 16, 1);
            scene.set(17, 17, 16, WALL); // two-voxel tangent, across section boundary
            field.restart(scene, SUN, new DirtyRegions().block(17, 17, 16));
            finish(field, quality);
            int near = field.visibilitySamples(15, 16, 16, 1);
            assertTrue(near > ordinary);
            assertTrue(field.visibilityVersion(15, 16, 16, 1) > old);
            scene.set(16, 17, 16, WALL); // one-voxel tangent
            field.restart(scene, SUN, new DirtyRegions().block(16, 17, 16));
            finish(field, quality);
            int corner = field.visibilitySamples(15, 16, 16, 1);
            assertTrue(corner >= near && corner <= 60);
            assertArrayEquals(solve(scene, SUN, quality).incident(15, 16, 16, 1),
                field.incident(15, 16, 16, 1));
            long rays = field.visibilityRays(), rebuilds = field.visibilityRebuilds();
            field.restart(scene, TILTED, DirtyRegions.empty());
            finish(field, quality);
            assertEquals(rays, field.visibilityRays());
            assertEquals(rebuilds, field.visibilityRebuilds());
            scene.set(16, 17, 16, VoxelTransport.AIR);
            scene.set(17, 17, 16, VoxelTransport.AIR);
            field.restart(scene, TILTED, new DirtyRegions().block(16, 17, 16).block(17, 17, 16));
            finish(field, quality);
            assertEquals(ordinary, field.visibilitySamples(15, 16, 16, 1));
            assertArrayEquals(solve(scene, TILTED, quality).incident(15, 16, 16, 1),
                field.incident(15, 16, 16, 1));
            System.out.printf("%s ordinary/near/corner angular samples %d/%d/%d%n", quality, ordinary, near, corner);
        }
    }

    @Test void fastShelteredFloorResolvesLateralSkyAcrossTheRoofEdge() {
        var scene = new Rooms();
        for (int x = 0; x < 27; x++) for (int z = 3; z <= 29; z++) scene.set(x, 23, z, WALL);
        for (int x = 21; x <= 23; x++) scene.set(x, 16, 16, WALL);
        var field = solve(scene, SUN, Quality.FAST);
        // Cosine-weighted fractions visible at 12-block reach, 5.5, 4.5 and 3.5
        // blocks inside a straight edge six blocks above the receiver.
        double[] visible = {0.1485, 0.1891, 0.2398};
        for (int i = 0; i < visible.length; i++) {
            float skyBlue = field.incident(21 + i, 16, 16, 1)[2];
            assertEquals(visible[i], skyBlue / SUN.skyPower(), 0.04);
        }
        scene.set(21, 23, 16, VoxelTransport.AIR);
        field.restart(scene, SUN, new DirtyRegions().blockColumn(21, 16));
        finish(field, Quality.FAST);
        assertEquals(12, field.visibilitySamples(21, 16, 16, 1));
        assertArrayEquals(solve(scene, SUN, Quality.FAST).incident(21, 16, 16, 1),
            field.incident(21, 16, 16, 1));
    }

    @Test void finiteRoofSkyProfileIsMonotoneAtBothReaches() {
        var scene = new Rooms();
        // The roof is six blocks above the face. Two low transverse rows interrupt
        // grazing rays. Geometry outside the display domain still occludes sky.
        for (int x = 0; x < 32; x++) for (int z = 0; z < 32; z++) {
            scene.set(x, 16, z, WALL);
            if (x < 16) scene.set(x, 23, z, WALL);
            if (z == 8 || z == 24) scene.set(x, 17, z, WALL);
        }
        var domain = new VoxelTransport.Domain(8, 16, 13, 7);
        var skyOnly = new Sun(0, 1, 0, 0, 0, 0, 0, 1, 1, 1, 1);
        for (var quality : Quality.values()) {
            // Independent 65,536-direction ray/box integral at z=16, including
            // the vertical sky test in the terminal column at the reach cap.
            double[] reference = quality == Quality.FAST
                ? new double[] {.15555, .16193, .17307, .19246, .23755, .29922, .37201}
                : new double[] {.21190, .21941, .23605, .26283, .30089, .35173, .41447};
            var field = new DiffuseField(scene, domain, skyOnly, quality);
            finish(field, quality);
            for (int z = 13; z <= 19; z++) {
                float previous = 0;
                for (int x = 8; x <= 14; x++) {
                    float sky = field.incident(x, 16, z, 1)[2];
                    assertTrue(sky >= previous, quality + " reversal at " + x + "," + z);
                    if (z == 16) assertEquals(reference[x - 8], sky, 0.02, quality + " at x=" + x);
                    previous = sky;
                }
            }
            // The removed column is across the z=15/16 section seam from these faces.
            float[] closed = new float[7];
            for (int x = 8; x <= 14; x++) closed[x - 8] = field.incident(x, 16, 15, 1)[2];
            scene.set(9, 23, 16, VoxelTransport.AIR);
            field.restart(scene, skyOnly, new DirtyRegions().blockColumn(9, 16));
            finish(field, quality);
            var fresh = new DiffuseField(scene, domain, skyOnly, quality);
            finish(fresh, quality);
            boolean openedAcrossSeam = false;
            for (int x = 8; x <= 14; x++) {
                if (field.incident(x, 16, 15, 1)[2] > closed[x - 8]) openedAcrossSeam = true;
            }
            assertTrue(openedAcrossSeam, quality + " opening missed the neighboring section");
            for (int z = 13; z <= 19; z++) for (int x = 8; x <= 14; x++) {
                assertArrayEquals(fresh.incident(x, 16, z, 1), field.incident(x, 16, z, 1));
            }
            scene.set(9, 23, 16, WALL);
        }
    }


    @Test void interruptedMixedSkyResumesAtTheNextRay() {
        var scene = new Rooms();
        for (int x = 0; x < 16; x++) for (int z = 0; z < 32; z++) scene.set(x, 23, z, WALL);
        scene.set(12, 16, 16, VoxelTransport.INSET_TOP);
        var domain = new VoxelTransport.Domain(12, 16, 16, 1);
        for (var quality : Quality.values()) {
            var field = new DiffuseField(scene, domain, SUN, quality);
            // Both tiers have 24 donor directions on this isolated sheltered top.
            // Interrupt after the first additional ray and change only daylight.
            while (field.visibilityRays() < 25 && !field.complete()) field.advance(0);
            assertEquals(25, field.visibilityRays());
            assertEquals(-1, field.visibilityVersion(12, 16, 16, 1));
            field.restart(scene, TILTED, DirtyRegions.empty());
            finish(field, quality);
            var fresh = new DiffuseField(scene, domain, TILTED, quality);
            finish(fresh, quality);
            assertEquals(fresh.visibilityRays(), field.visibilityRays());
            assertArrayEquals(fresh.incident(12, 16, 16, 1), field.incident(12, 16, 16, 1));
        }
    }


    @Test void oneVoxelRoofApertureClosesWithoutLeakOrStaleBounce() {
        var scene = new Rooms();
        // A one-air-voxel ceiling passage directly above the floor. Remove the
        // original high roof so sky samples through this slit are not dominated
        // by a second, unrelated long-range rare-event aperture.
        for (int x = 4; x <= 11; x++) for (int z = 4; z <= 11; z++) {
            scene.set(x, 12, z, VoxelTransport.AIR);
            scene.set(x, 5, z, WALL);
        }
        scene.set(7, 5, 7, VoxelTransport.AIR);
        var lit = List.of(new Face(7, 3, 7, 1));
        var around = List.of(new Face(6, 3, 7, 1), new Face(8, 3, 7, 1),
            new Face(7, 3, 6, 1), new Face(7, 3, 8, 1));
        var reference = new VoxelReference(scene, SUN).converge(around, 65_536);
        for (var quality : Quality.values()) {
            var field = solve(scene, SUN, quality);
            double[] open = patch(field, around);
            assertTrue(patch(field, lit)[0] > 0.9);
            // The four neighboring floor faces face the ceiling across one air cell.
            for (var f : around) {
                assertEquals(quality == Quality.FAST ? 36 : 60,
                    field.visibilitySamples(f.x(), f.y(), f.z(), f.normal()));
            }
            assertTrue(Arrays.stream(open).allMatch(v -> Double.isFinite(v) && v >= 0));
            assertTrue(open[3] + open[6] > 0);
            reference("one-voxel-aperture", quality, open, reference, quality == Quality.FAST ? 0.15 : 0.05);
            scene.set(7, 5, 7, WALL);
            field.restart(scene, SUN, new DirtyRegions().blockColumn(7, 7));
            // No old generation's possibly lit face may be observed before recompute.
            assertArrayEquals(BLACK, patch(field, around));
            finish(field, quality);
            assertArrayEquals(BLACK, patch(field, lit));
            assertArrayEquals(BLACK, patch(field, around));
            scene.set(7, 5, 7, VoxelTransport.AIR);
            field.restart(scene, SUN, new DirtyRegions().blockColumn(7, 7));
            finish(field, quality);
            assertArrayEquals(open, patch(field, around));
        }
    }

    @Test void redWallBounceAroundOneBlockDividerAndSealedCorner() {
        var scene = new Rooms();
        scene.shutter(true);
        // Full-height single-voxel divider; two-block passage at the far end.
        for (int y = 4; y <= 11; y++) for (int z = 4; z <= 9; z++) scene.set(7, y, z, WALL);
        for (int y = 4; y <= 8; y++) for (int x = 5; x <= 6; x++)
            scene.set(x, y, 12, VoxelTransport.DIFFUSE | 0xff2020);
        scene.lights(List.of(new Emitter(5.5, 5.5, 7.5, 1.4f, 1.4f, 1.4f)));
        var receivers = List.of(new Face(8, 3, 7, 1), new Face(8, 3, 8, 1),
            new Face(9, 3, 7, 1), new Face(9, 3, 8, 1));
        var ref = new VoxelReference(scene, DARK).converge(receivers, 65_536);
        for (var quality : Quality.values()) {
            var field = solve(scene, DARK, quality);
            var open = patch(field, receivers);
            assertArrayEquals(new double[3], Arrays.copyOf(open, 3));
            assertTrue(open[3] + open[6] > open[4] + open[7]);
            assertTrue(open[6] > 0);
            reference("red-wall-divider", quality, open, ref, quality == Quality.FAST ? 0.25 : 0.20);
            for (int y = 4; y <= 11; y++) for (int z = 10; z <= 11; z++) scene.set(7, y, z, WALL);
            field.restart(scene, DARK, new DirtyRegions().blockColumn(7, 10).blockColumn(7, 11));
            finish(field, quality);
            assertArrayEquals(BLACK, patch(field, receivers));
            for (int y = 4; y <= 11; y++) for (int z = 10; z <= 11; z++)
                scene.set(7, y, z, VoxelTransport.AIR);
            field.restart(scene, DARK, new DirtyRegions().blockColumn(7, 10).blockColumn(7, 11));
            finish(field, quality);
            assertArrayEquals(open, patch(field, receivers));
        }
    }
}
