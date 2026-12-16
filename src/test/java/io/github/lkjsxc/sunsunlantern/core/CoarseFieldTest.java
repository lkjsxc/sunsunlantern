package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.CoarseField.Bounds;
import io.github.lkjsxc.sunsunlantern.core.CoarseField.Sample;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

final class CoarseFieldTest {
    private static final int WHITE = VoxelTransport.DIFFUSE | 0xd0d0d0;
    private static final Sun BEAM = new Sun(0, 1, 0, 1, 1, 1, 1, 0, 0, 0, 0);
    private static final Sun SKY = new Sun(0, 1, 0, 0, 0, 0, 0, 1, 1, 1, 1);
    private static final Sun DARK = new Sun(0, 1, 0, 0);
    private static final Bounds SMALL = new Bounds(-4, -4, -4, 12, 12, 12);

    private record Cell(int x, int y, int z) {}

    private static class World implements Scene {
        final Map<Cell, Integer> blocks = new HashMap<>();
        final Bounds loaded = new Bounds(-32, -32, -32, 64, 64, 64);
        List<Emitter> lights = List.of();

        void set(int x, int y, int z, int material) { blocks.put(new Cell(x, y, z), material); }

        void floor(int y) {
            for (int z = 0; z < 2; z++) for (int x = 0; x < 2; x++) set(x, y, z, WHITE);
        }

        @Override public int cell(int x, int y, int z) {
            return loaded.contains(x, y, z)
                ? blocks.getOrDefault(new Cell(x, y, z), VoxelTransport.AIR) : VoxelTransport.UNKNOWN;
        }

        @Override public boolean openSky(int x, int y, int z) {
            if (!loaded.contains(x, y, z)) return false;
            for (var entry : blocks.entrySet()) {
                Cell cell = entry.getKey();
                if (cell.x == x && cell.z == z && cell.y >= y && entry.getValue() != VoxelTransport.AIR)
                    return false;
            }
            return true;
        }

        @Override public List<Emitter> emitters(int x, int y, int z) { return lights; }
    }

    private static CoarseField solve(Scene scene, Bounds bounds, Sun sun, Quality quality) {
        var field = new CoarseField(scene, bounds, sun, quality);
        finish(field);
        return field;
    }

    private static void finish(CoarseField field) {
        int slices = 0;
        while (!field.complete()) {
            field.advance(1_000_000);
            assertTrue(++slices < 100_000, "coarse solve starved");
        }
    }

    private static Sample sample(CoarseField field, int x, int y, int z, int normal) {
        return field.snapshot().samples().stream().filter(s -> s.normal() == normal
            && s.members().stream().anyMatch(m -> m.x() == x && m.y() == y && m.z() == z))
            .findFirst().orElseThrow();
    }

    private static DiffuseField near(Scene scene, Domain bounds, Sun sun, Quality quality) {
        var field = new DiffuseField(scene, bounds, sun, quality);
        while (!field.complete()) field.advance(quality.sliceNs);
        return field;
    }

    @Test void floatingCalciteUndersideReceivesBouncedSkyAcrossTheTileBoundary() {
        for (int sheet : new int[] {190, 192}) {
            var scene = new World() {
                boolean underSheet(int x, int z) { return x >= -8 && x <= 7 && z >= 428 && z <= 433; }
                @Override public int cell(int x, int y, int z) {
                    return y == 181 || y == sheet && underSheet(x, z) ? WHITE : VoxelTransport.AIR;
                }
                @Override public boolean openSky(int x, int y, int z) {
                    return y > 181 && (y > sheet || !underSheet(x, z));
                }
            };
            // Sky only. The downward face sees the snow by bounce, not direct sunlight.
            var exact = near(scene, new Domain(-16, 174, 408, 32), SKY, Quality.FULL);
            // Level zero solves one section beyond its 64-block core on each side.
            var tile = solve(scene, new Bounds(-16, (sheet & ~63) - 16, 368, 96, 96, 96), SKY, Quality.FULL);
            float nearSky = exact.incident(0, sheet, 430, 0)[5];
            float tileSky = tile.incident(0, sheet, 430, 0)[5];
            System.out.printf("calcite y=%d underside sky near=%f tile=%f%n", sheet, nearSky, tileSky);
            assertTrue(nearSky > 0, "near at " + sheet);
            assertTrue(tileSky > 0, "tile at " + sheet);
        }
    }

    @Test void invalidBoundsCannotOverflowTheScanCounter() {
        assertThrows(IllegalArgumentException.class, () -> new Bounds(0, 0, 0, 0, 1, 1));
        assertThrows(IllegalArgumentException.class,
            () -> new Bounds(-1, -1, -1, 2_000_000_000, 2_000_000_000, 2_000_000_000));
        assertThrows(ArithmeticException.class, () -> new Bounds(Integer.MAX_VALUE, 0, 0, 2, 1, 1));
    }

    @Test void allNormalsUseWorldAnchoredNegativePatches() {
        var scene = new World();
        for (int y = -2; y <= -1; y++) for (int z = -2; z <= -1; z++)
            for (int x = -2; x <= -1; x++) scene.set(x, y, z, WHITE);
        for (var quality : Quality.values()) {
            var field = solve(scene, SMALL, SKY, quality);
            assertEquals(6, field.groupCount());
            assertEquals(24, field.faceCount());
            assertEquals(6, field.snapshot().samples().stream().map(Sample::normal).distinct().count());
            for (var patch : field.snapshot().samples()) {
                assertEquals(15, patch.mask());
                assertEquals(4, patch.members().size());
                for (var member : patch.members()) {
                    var key = CoarseField.key(member.x(), member.y(), member.z(), member.normal());
                    assertEquals(patch.anchorX(), key.x());
                    assertEquals(patch.anchorY(), key.y());
                    assertEquals(patch.anchorZ(), key.z());
                    assertEquals(CoarseField.lane(member.x(), member.y(), member.z(), member.normal()), member.lane());
                    assertTrue(member.x() < 0 && member.y() < 0 && member.z() < 0);
                }
            }
        }
    }

    @Test void diagonalReceiversDoNotMergeThroughAnAbsentAirConnection() {
        var scene = new World();
        scene.set(0, 0, 0, WHITE);
        scene.set(1, 0, 1, WHITE);
        var field = solve(scene, SMALL, BEAM, Quality.FAST);
        var first = sample(field, 0, 0, 0, 1);
        var second = sample(field, 1, 0, 1, 1);
        assertEquals(1, first.mask());
        assertEquals(8, second.mask());
        assertNotEquals(first, second);
    }

    @Test void thinRoofAndStackedPlanesKeepTheirOwnTracedPrimary() {
        var scene = new World();
        scene.floor(0);
        scene.floor(2);
        for (var quality : Quality.values()) {
            var field = solve(scene, SMALL, BEAM, quality);
            var floor = sample(field, 0, 0, 0, 1);
            var roof = sample(field, 0, 2, 0, 1);
            assertEquals(0, floor.anchorY());
            assertEquals(2, roof.anchorY());
            assertEquals(15, floor.mask());
            assertEquals(15, roof.mask());
            for (int z = 0; z < 2; z++) for (int x = 0; x < 2; x++) {
                assertEquals(0, field.incident(x, 0, z, 1)[0]);
                assertEquals(1, field.incident(x, 2, z, 1)[0]);
            }
            assertFalse(floor.sunlit());
            assertTrue(roof.sunlit());
        }
    }

    @Test void singleRoofBlockSplitsCoveredAndUncoveredFloor() {
        var scene = new World();
        scene.floor(0);
        scene.set(0, 2, 0, WHITE);
        for (var quality : Quality.values()) {
            var field = solve(scene, SMALL, BEAM, quality);
            assertEquals(1, sample(field, 0, 0, 0, 1).mask());
            assertEquals(14, sample(field, 1, 0, 0, 1).mask());
            assertEquals(0, field.incident(0, 0, 0, 1)[0]);
            assertEquals(1, field.incident(1, 0, 0, 1)[0]);
        }
    }

    @Test void eachMemberRetainsExactDirectionalAndEmitterOcclusion() {
        var scene = new World();
        scene.floor(0);
        scene.set(2, 2, 0, WHITE);
        var slant = new Sun(0.6, 0.8, 0, 1, 1, 1, 1, 0, 0, 0, 0);
        for (var quality : Quality.values()) {
            var field = solve(scene, SMALL, slant, quality);
            var patch = sample(field, 0, 0, 0, 1);
            assertEquals(15, patch.mask());
            assertEquals(patch, sample(field, 1, 0, 0, 1));
            assertTrue(field.incident(0, 0, 0, 1)[0] > 0);
            assertEquals(0, field.incident(1, 0, 0, 1)[0]);
            assertTrue(patch.members().stream().anyMatch(m -> m.x() == 0 && m.z() == 0 && m.sunlit()));
            assertTrue(patch.members().stream().anyMatch(m -> m.x() == 1 && m.z() == 0 && !m.sunlit()));

            scene.lights = List.of(new Emitter(3.5, 5, 0.5, 2, 1, 0.2f));
            field.restart(scene, DARK);
            finish(field);
            assertTrue(field.incident(0, 0, 0, 1)[0] > 0);
            assertEquals(0, field.incident(1, 0, 0, 1)[0]);
            scene.lights = List.of();
        }
    }

    @Test void representativeSkyUsesTheNearQuadratureIncludingMixedSky() {
        var scene = new VoxelTransportPacing.Rooms();
        var bounds = new Bounds(0, 0, 0, 32, 32, 32);
        for (var quality : Quality.values()) {
            var coarse = solve(scene, bounds, SKY, quality);
            var exact = near(scene, VoxelTransportPacing.START, SKY, quality);
            int mixed = 0;
            for (var patch : coarse.snapshot().samples()) {
                float[] expected = exact.incident(patch.representativeX(), patch.representativeY(),
                    patch.representativeZ(), patch.normal());
                assertEquals(expected[0], patch.primary().r());
                assertEquals(expected[1], patch.primary().g());
                assertEquals(expected[2], patch.primary().b());
                if (patch.skyVisibility() > 0 && patch.skyVisibility() < 1) mixed++;
            }
            assertTrue(mixed > 0);
            assertTrue(coarse.groupCount() < coarse.faceCount());
            assertTrue(coarse.visibilityRays() < exact.visibilityRays());
        }
    }

    @Test void partiallyOccludedUpwardPatchKeepsItsMemberSkyGradient() {
        var scene = new World();
        scene.floor(0);
        for (int z = 2; z < 8; z++) {
            for (int x = -4; x < 6; x++) scene.set(x, 3, z, WHITE);
        }
        for (var quality : Quality.values()) {
            var coarse = solve(scene, SMALL, SKY, quality);
            var exact = near(scene, new Domain(-4, -4, -4, 16), SKY, quality);
            var patch = sample(coarse, 0, 0, 0, 1);
            assertEquals(patch, sample(coarse, 0, 0, 1, 1));
            float front = exact.incident(0, 0, 0, 1)[0];
            float back = exact.incident(0, 0, 1, 1)[0];
            assertTrue(front < 1 && front > back);
            assertEquals(front, coarse.incident(0, 0, 0, 1)[0]);
            assertEquals(back, coarse.incident(0, 0, 1, 1)[0]);
            var members = patch.members();
            assertEquals(front, members.stream().filter(m -> m.x() == 0 && m.z() == 0).findFirst().orElseThrow().skyVisibility());
            assertEquals(back, members.stream().filter(m -> m.x() == 0 && m.z() == 1).findFirst().orElseThrow().skyVisibility());
        }
    }

    @Test void firstBounceUsesActualHitMaterialAndExactHitMemberPrimary() {
        var scene = new VoxelTransportPacing.Rooms();
        scene.lights(List.of(new Emitter(7.5, 5.5, 7.5, 1.4f, 0.7f, 0.25f)));
        // Neighboring faces share incident radiance but retain different donor reflectance.
        scene.set(3, 6, 6, VoxelTransport.DIFFUSE | 0xe03020);
        scene.set(3, 6, 7, VoxelTransport.DIFFUSE | 0x20c0e0);
        var bounds = new Bounds(0, 0, 0, 32, 32, 32);
        for (var quality : Quality.values()) {
            var coarse = solve(scene, bounds, DARK, quality);
            var exact = near(scene, VoxelTransportPacing.START, DARK, quality);
            double bounce = 0;
            for (var patch : coarse.snapshot().samples()) {
                float[] expected = exact.incident(patch.representativeX(), patch.representativeY(),
                    patch.representativeZ(), patch.normal());
                // The solved bounce; the snapshot shows it averaged with the patches beside it.
                float[] solved = coarse.incident(patch.representativeX(), patch.representativeY(),
                    patch.representativeZ(), patch.normal());
                assertEquals(expected[3], solved[3]);
                assertEquals(expected[4], solved[4]);
                assertEquals(expected[5], solved[5]);
                bounce += patch.firstBounce().r();
            }
            assertTrue(bounce > 0);
            assertArrayEquals(new float[9], coarse.incident(25, 3, 23, 1));
        }
    }

    /** A wall in shade beside sunlit ground, with or without a post standing in the way of one bounce ray. */
    private static final class Yard implements Scene {
        boolean post, sealed;
        @Override public int cell(int x, int y, int z) {
            if (x < -24 || x >= 16 || z < -24 || z >= 24 || y < -2 || y >= 30) return VoxelTransport.UNKNOWN;
            if (y == 0 || x == 8 && y >= 1 && y <= 6) return WHITE;
            if (post && y >= 1 && y <= 3 && x >= 2 && x <= 3 && (z == 0 || z == 1)) return WHITE;
            // A closed box whose floor is the yard's floor: the wall stands on the cells between.
            if (sealed && x >= -20 && x <= -14 && z >= -3 && z <= 3 && y <= 5
                && (x == -20 || x == -14 || z == -3 || z == 3 || y == 5)) return WHITE;
            return VoxelTransport.AIR;
        }
        @Override public boolean openSky(int x, int y, int z) {
            for (int h = y; h < 30; h++) if (cell(x, h, z) != VoxelTransport.AIR) return false;
            return true;
        }
        @Override public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
    }

    private static float shownBounce(CoarseField field, int x, int y, int z, int normal) {
        Sample sample = sample(field, x, y, z, normal);
        return sample.firstBounce().g() + sample.higherBounce().g();
    }

    @Test void snapshotAveragesBounceAcrossTouchingPatchesOfAPlane() {
        var bounds = new Bounds(-24, -2, -24, 40, 12, 48);
        var low = new Sun(0.5, 0.866, 0, 1, 1, 0.96f, 0.87f, 0.11f, 0.65f, 0.81f, 1);
        var yard = new Yard();
        var open = solve(yard, bounds, low, Quality.FULL);
        yard.post = true;
        var blocked = solve(yard, bounds, low, Quality.FULL);
        // The solve loses most of a patch's bounce to the post, and its neighbours lose none.
        float worstSolved = 1, worstShown = 1;
        for (int y = 2; y <= 6; y++) for (int z = -12; z < 12; z++) {
            float[] with = blocked.incident(8, y, z, 4), without = open.incident(8, y, z, 4);
            worstSolved = Math.min(worstSolved, (with[4] + with[7]) / (without[4] + without[7]));
            worstShown = Math.min(worstShown, shownBounce(blocked, 8, y, z, 4) / shownBounce(open, 8, y, z, 4));
        }
        assertTrue(worstSolved < 0.45, "solved " + worstSolved);
        assertTrue(worstShown > 0.5, "shown " + worstShown);
        // Sun, sky and emitter light at a face are not averaged.
        for (var s : blocked.snapshot().samples()) for (var m : s.members()) {
            float[] solved = blocked.incident(m.x(), m.y(), m.z(), m.normal());
            assertEquals(solved[1], m.primary().g());
        }
    }

    @Test void snapshotAveragingDoesNotCarryLightIntoASealedRoom() {
        var yard = new Yard();
        yard.sealed = true;
        var field = solve(yard, new Bounds(-24, -2, -24, 40, 12, 48),
            new Sun(0.5, 0.866, 0, 1, 1, 0.96f, 0.87f, 0.11f, 0.65f, 0.81f, 1), Quality.FULL);
        int inside = 0;
        for (var s : field.snapshot().samples()) for (var m : s.members()) {
            if (m.x() <= -20 || m.x() >= -14 || m.z() <= -3 || m.z() >= 3 || m.y() > 5) continue;
            if (m.x() + VoxelTransport.DX[m.normal()] <= -20 || m.x() + VoxelTransport.DX[m.normal()] >= -14) continue;
            if (m.z() + VoxelTransport.DZ[m.normal()] <= -3 || m.z() + VoxelTransport.DZ[m.normal()] >= 3) continue;
            if (m.y() + VoxelTransport.DY[m.normal()] >= 5 || m.y() + VoxelTransport.DY[m.normal()] <= 0) continue;
            inside++;
            assertEquals(0, s.firstBounce().g() + s.higherBounce().g() + m.primary().g(), m.toString());
        }
        assertTrue(inside > 20);
        // The floor just outside the box is lit, so there was light to carry.
        assertTrue(shownBounce(field, -22, 0, 0, 1) > 0);
    }

    @Test void warmRestartRetainsTopologyAndMatchesAColdSolve() {
        var scene = new VoxelTransportPacing.Rooms();
        var bounds = new Bounds(0, 0, 0, 32, 32, 32);
        for (var quality : Quality.values()) {
            var field = solve(scene, bounds, BEAM, quality);
            var old = field.snapshot();
            long visibility = field.visibilityRays();
            scene.lamp(true);
            var tilted = new Sun(0.6, 0.8, 0, 1);
            field.restart(scene, tilted);
            assertFalse(field.complete());
            assertThrows(IllegalStateException.class, field::snapshot);
            assertArrayEquals(new float[9], field.incident(7, 3, 7, 1));
            finish(field);
            var cold = solve(scene, bounds, tilted, quality);
            assertEquals(visibility, field.visibilityRays());
            assertEquals(cold.snapshot(), field.snapshot());
            for (var patch : field.snapshot().samples()) for (var member : patch.members())
                assertArrayEquals(cold.incident(member.x(), member.y(), member.z(), member.normal()),
                    field.incident(member.x(), member.y(), member.z(), member.normal()));
            assertEquals(BEAM, old.sun());
            assertThrows(UnsupportedOperationException.class, () -> old.samples().clear());
            assertThrows(UnsupportedOperationException.class, () -> old.samples().getFirst().members().clear());
            scene.lamp(false);
        }
    }

    @Test void reusedBuffersForgetOpenPathsWhenTheRoofClosesAndTheLampIsRemoved() {
        var bounds = new Bounds(0, 0, 0, 16, 16, 16);
        for (var quality : Quality.values()) {
            var scene = new VoxelTransportPacing.Rooms();
            var buffers = new CoarseFieldBuffers();
            var open = new CoarseField(scene, bounds, VoxelTransportPacing.SUN, quality, 0, buffers);
            finish(open);
            assertTrue(open.incident(7, 3, 7, 1)[0] > 0);
            open.park();

            scene.shutter(true);
            var closed = new CoarseField(scene, bounds, VoxelTransportPacing.SUN, quality, 0, buffers);
            finish(closed);
            assertArrayEquals(new float[9], closed.incident(7, 3, 7, 1));
            assertEquals(solve(scene, bounds, VoxelTransportPacing.SUN, quality).snapshot(), closed.snapshot());

            scene.lamp(true);
            closed.restart(scene, VoxelTransportPacing.SUN);
            finish(closed);
            assertTrue(closed.incident(7, 3, 7, 1)[0] > 0);
            closed.park();
            scene.lamp(false);
            closed.restart(scene, VoxelTransportPacing.SUN, buffers);
            finish(closed);
            assertArrayEquals(new float[9], closed.incident(7, 3, 7, 1));
            assertEquals(solve(scene, bounds, VoxelTransportPacing.SUN, quality).snapshot(), closed.snapshot());
        }
    }

    @Test void fieldKeepsItsLinksAfterReleasingTheSnapshot() {
        var scene = new VoxelTransportPacing.Rooms();
        var bounds = new Bounds(0, 0, 0, 32, 32, 32);
        var full = solve(scene, bounds, BEAM, Quality.FULL);
        var lean = solve(scene, bounds, BEAM, Quality.FULL);
        assertEquals(full.snapshot(), lean.snapshot());
        long kept = lean.approximateBytes(), visibility = lean.visibilityRays();
        lean.releaseSnapshot();
        assertTrue(lean.approximateBytes() < kept);
        assertEquals(full.snapshot(), lean.snapshot());
        lean.releaseSnapshot();
        scene.lamp(true);
        var tilted = new Sun(0.6, 0.8, 0, 1);
        lean.restart(scene, tilted);
        finish(lean);
        assertEquals(visibility, lean.visibilityRays());
        assertEquals(solve(scene, bounds, tilted, Quality.FULL).snapshot(), lean.snapshot());
        scene.lamp(false);
    }

    @Test void zeroBudgetYieldsAfterAtMostOneRayAndPreservesTheResult() {
        var scene = new World();
        scene.floor(0);
        scene.set(2, 2, 0, WHITE);
        scene.lights = List.of(new Emitter(3.5, 5, 0.5, 2, 1, 0.2f));
        var bounds = new Bounds(0, 0, 0, 4, 4, 4);
        for (var quality : Quality.values()) {
            var field = new CoarseField(scene, bounds, BEAM, quality);
            LongSupplier clock = new LongSupplier() {
                long ticks;
                @Override public long getAsLong() { return ++ticks; }
            };
            int steps = 0;
            while (!field.complete()) {
                long before = field.primaryRays() + field.visibilityRays();
                field.advance(0, clock);
                assertTrue(field.primaryRays() + field.visibilityRays() - before <= 1);
                assertTrue(++steps < 50_000);
            }
            assertEquals(solve(scene, bounds, BEAM, quality).snapshot(), field.snapshot());
        }
    }

    @Test void regionalCaptureScansOnlyReceiverSectionsAndClipsToBounds() {
        var scene = new World();
        scene.floor(0);
        CoarseField.RegionalScene regional = new CoarseField.RegionalScene() {
            @Override public List<Bounds> receiverRegions() {
                return List.of(new Bounds(0, 0, 0, 2, 1, 2), new Bounds(100, 100, 100, 16, 16, 16));
            }
            @Override public int cell(int x, int y, int z) { return scene.cell(x, y, z); }
            @Override public boolean openSky(int x, int y, int z) { return scene.openSky(x, y, z); }
            @Override public List<Emitter> emitters(int x, int y, int z) { return scene.emitters(x, y, z); }
        };
        var bounds = new Bounds(-32, -32, -32, 64, 64, 64);
        var field = solve(regional, bounds, BEAM, Quality.FAST);
        assertEquals(4, field.knownCells());
        assertEquals(0, field.unknownCells());
        assertEquals(16, field.faceCount());
        assertEquals(15, sample(field, 0, 0, 0, 1).mask());
    }

    /** A roofed room open at its far end: floor at y 0, back wall at x -1, opening at x depth. */
    private static World room(int depth, int height, int width) {
        var world = new World();
        for (int x = -1; x < depth + 8; x++) for (int z = -1; z <= width; z++) {
            world.set(x, 0, z, WHITE);
            if (x >= depth) continue;
            world.set(x, height + 1, z, WHITE);
            for (int y = 1; y <= height; y++) if (x < 0 || z < 0 || z == width) world.set(x, y, z, WHITE);
        }
        return world;
    }

    private static float backWallSky(World world, int level) {
        var field = new CoarseField(world, new Bounds(-4, -4, -4, 36, 20, 20), SKY, Quality.FULL, level);
        finish(field);
        return sample(field, -1, 1, 0, 5).members().stream().filter(m -> m.x() == -1 && m.y() == 1 && m.z() == 0)
            .findFirst().orElseThrow().primary().r();
    }

    @Test void mergedCellsEndTheirRaysAfterTheSameBlocks() {
        // Twenty blocks deep: the 18-block gather ends under the roof, and the back wall has no sky.
        assertEquals(0, backWallSky(room(20, 12, 12), 0));
        // The same room in two-block cells. Read as blocks it is ten deep and the wall sees out.
        World cells = room(10, 6, 6);
        assertTrue(backWallSky(cells, 0) > 0);
        assertEquals(0, backWallSky(cells, 1));
        // A room six blocks deep is open to the sky at either detail.
        assertTrue(backWallSky(room(6, 12, 12), 0) > 0);
        assertTrue(backWallSky(room(3, 6, 6), 1) > 0);
    }

    private static float floorLight(World world, int level, int x) {
        var field = new CoarseField(world, new Bounds(-8, -4, -8, 40, 24, 24), DARK, Quality.FULL, level);
        finish(field);
        return sample(field, x, 0, 0, 1).members().stream().filter(m -> m.x() == x && m.y() == 0 && m.z() == 0)
            .findFirst().orElseThrow().primary().r();
    }

    @Test void aPointLightReachesTheSameBlocksInMergedCells() {
        // A torch four blocks over a floor, and the same in two-block cells: two cells over it.
        var blocks = new World();
        for (int x = -2; x < 30; x++) for (int z = -2; z < 4; z++) blocks.set(x, 0, z, WHITE);
        blocks.lights = List.of(new Emitter(1, 5, 1, 2, 1, 0.2f));
        var cells = new World();
        for (int x = -1; x < 15; x++) for (int z = -1; z < 2; z++) cells.set(x, 0, z, WHITE);
        cells.lights = List.of(new Emitter(0.5, 3, 0.5, 2, 1, 0.2f));
        // Under the torch the cell's face is lit as the block's is, not four times as much.
        float block = floorLight(blocks, 0, 0), cell = floorLight(cells, 1, 0);
        assertTrue(block > 0);
        assertEquals(block, cell, 0.15f * block);
        // Ten blocks along the floor the light still arrives; at fourteen it has ended, in cells as in blocks.
        assertTrue(floorLight(blocks, 0, 10) > 0);
        assertTrue(floorLight(cells, 1, 5) > 0);
        assertEquals(0, floorLight(blocks, 0, 14));
        assertEquals(0, floorLight(cells, 1, 7));
        // Read as blocks, the cells' torch would be nearer and brighter.
        assertTrue(floorLight(cells, 0, 0) > 2 * block);
    }

    private static int sunDetail(CoarseField field, int x, int y, int z, int normal) {
        return sample(field, x, y, z, normal).members().stream()
            .filter(m -> m.x() == x && m.y() == y && m.z() == z).findFirst().orElseThrow().sunDetail();
    }

    @Test void aFaceTheShadowEdgeCrossesHoldsWhereTheSunReachesIt() {
        var world = new World();
        for (int z = -8; z < 16; z++) {
            for (int x = -8; x < 16; x++) world.set(x, 0, z, WHITE);
            world.set(2, 1, z, WHITE);
            world.set(2, 2, z, WHITE);
        }
        // The wall's top edge at x = 3, y = 3 shades the floor out to x = 3 + 2 / 1.25 = 4.6.
        double length = Math.sqrt(1 + 1.25 * 1.25);
        var sun = new Sun(-1 / length, 1.25 / length, 0, 1, 1, 1, 1, 0, 0, 0, 0);
        var field = solve(world, new Bounds(-4, -4, -4, 16, 12, 16), sun, Quality.FULL);
        var edge = sample(field, 4, 0, 3, 1).members().stream().filter(m -> m.x() == 4 && m.z() == 3).findFirst().orElseThrow();
        assertFalse(edge.sunlit());
        // Its centre, x = 4.5, is in shade; the third of the face from x = 4.67 is in the Sun.
        assertEquals(1 << 2 | 1 << 5 | 1 << 8, edge.sunDetail());
        // The lit face beside it is lit all over, and a face with no edge beside it is not traced.
        assertEquals(0, sunDetail(field, 5, 0, 3, 1));
        assertEquals(0, sunDetail(field, 3, 0, 3, 1));
        assertEquals(0, sunDetail(field, 8, 0, 3, 1));
        // A warm restart under another Sun traces the edge again.
        double low = Math.sqrt(1 + 1.5 * 1.5);
        field.restart(world, new Sun(-1.5 / low, 1 / low, 0, 1, 1, 1, 1, 0, 0, 0, 0));
        finish(field);
        // Shade now reaches x = 3 + 2 * 1.5 = 6: face 5 is whole in shade and face 6 whole in the Sun.
        assertEquals(0, sunDetail(field, 4, 0, 3, 1));
        assertEquals(0, sunDetail(field, 5, 0, 3, 1));
        assertEquals(0, sunDetail(field, 6, 0, 3, 1));
        // Far away the edge is not traced: the face keeps its centre's answer and every other light.
        field.restart(world, sun);
        finish(field);
        assertEquals(1 << 2 | 1 << 5 | 1 << 8, sunDetail(field, 4, 0, 3, 1));
        field.edgeDetail(false);
        field.restart(world, sun);
        finish(field);
        assertEquals(0, sunDetail(field, 4, 0, 3, 1));
        assertFalse(sample(field, 4, 0, 3, 1).members().stream().anyMatch(m -> m.x() == 4 && m.z() == 3 && m.sunlit()));
        assertTrue(field.incident(5, 0, 3, 1)[0] > 0.5f);
        assertEquals(0, field.incident(4, 0, 3, 1)[0]);
    }

    @Test void aWarmRestartGivesWhatAFreshSolveGives() {
        // Faces, groups and links live in primitive arrays that a restart reuses; lamps change the logical order width.
        var world = new World();
        for (int z = -6; z < 10; z++) for (int x = -6; x < 10; x++) world.set(x, 0, z, WHITE);
        for (int y = 1; y < 4; y++) for (int z = 0; z < 5; z++) world.set(3, y, z, VoxelTransport.DIFFUSE | 0xc04020);
        for (int x = 0; x < 3; x++) world.set(x, 3, 2, VoxelTransport.LEAVES);
        Bounds bounds = new Bounds(-4, -2, -4, 12, 8, 12);
        var first = new Sun(0.5, 0.8, 0.33, 1);
        var second = new Sun(-0.6, 0.7, 0.39, 1);
        var field = solve(world, bounds, first, Quality.FAST);
        field.snapshot();
        field.releaseSnapshot();
        long kept = field.approximateBytes();
        world.lights = List.of(new Emitter(1.5, 1.5, 1.5, 1.4f, 0.7f, 0.25f));
        field.restart(world, second);
        finish(field);
        assertSameLight(solve(world, bounds, second, Quality.FAST), field, bounds);
        field.releaseSnapshot();
        long highWater = field.approximateBytes();
        assertTrue(highWater >= kept);
        world.lights = List.of();
        field.restart(world, first);
        finish(field);
        assertSameLight(solve(world, bounds, first, Quality.FAST), field, bounds);
        // An active bank intentionally keeps its largest transient capacity.
        // Returning to the smaller logical stride cannot grow it, nor can
        // another lamp transition. The parked-field test below separately
        // checks that a tile retains only its topology.
        field.releaseSnapshot();
        assertEquals(highWater, field.approximateBytes());
        world.lights = List.of(new Emitter(1.5, 1.5, 1.5, 1.4f, 0.7f, 0.25f));
        field.restart(world, second);
        finish(field);
        assertSameLight(solve(world, bounds, second, Quality.FAST), field, bounds);
        field.releaseSnapshot();
        assertEquals(highWater, field.approximateBytes());
        assertTrue(highWater < 400L * field.faceCount(), highWater + " bytes for " + field.faceCount() + " faces");
        field.park();
        assertTrue(field.approximateBytes() < kept);
    }

    @Test void aParkedFieldLitAgainGivesWhatAFreshSolveGives() {
        var world = new World();
        for (int z = -6; z < 10; z++) for (int x = -6; x < 10; x++) world.set(x, 0, z, WHITE);
        for (int y = 1; y < 4; y++) for (int z = 0; z < 5; z++) world.set(3, y, z, VoxelTransport.DIFFUSE | 0xc04020);
        for (int x = 0; x < 3; x++) world.set(x, 3, 2, VoxelTransport.LEAVES);
        Bounds bounds = new Bounds(-4, -2, -4, 12, 8, 12);
        var first = new Sun(0.5, 0.8, 0.33, 1);
        var second = new Sun(-0.6, 0.7, 0.39, 1);
        var field = solve(world, bounds, first, Quality.FAST);
        field.snapshot();
        field.releaseSnapshot();
        long kept = field.approximateBytes();
        field.park();
        long parked = field.approximateBytes();
        // The light of the last Sun was more than half of what the field kept.
        assertTrue(2 * parked < kept, parked + " of " + kept + " bytes");
        world.lights = List.of(new Emitter(1.5, 1.5, 1.5, 1.4f, 0.7f, 0.25f));
        field.restart(world, second);
        finish(field);
        assertSameLight(solve(world, bounds, second, Quality.FAST), field, bounds);
        // Parked a second time, and without lamps: the links are the same ones.
        field.park();
        assertEquals(parked, field.approximateBytes());
        world.lights = List.of();
        field.restart(world, first);
        finish(field);
        assertSameLight(solve(world, bounds, first, Quality.FAST), field, bounds);
    }

    private static void assertSameLight(CoarseField fresh, CoarseField warm, Bounds bounds) {
        assertEquals(fresh.faceCount(), warm.faceCount());
        var expected = fresh.snapshot().samples();
        var actual = warm.snapshot().samples();
        assertEquals(expected, actual);
        for (int y = bounds.y(); y < bounds.y() + bounds.height(); y++)
            for (int normal = 0; normal < 6; normal++)
                assertArrayEquals(fresh.incident(1, y, 1, normal), warm.incident(1, y, 1, normal));
    }

    @Test void lowSunLeavingTheCaptureSidewaysNeedsACertifiedOpenEdge() {
        // 13 degrees above the horizon: the ray leaves the 64-block capture after 33 of its 56 blocks.
        var low = new Sun(0.9686, 0.2254, 0.1051, 1);
        var blocked = new World();
        blocked.floor(0);
        assertFalse(sample(solve(blocked, SMALL, low, Quality.FULL), 0, 0, 0, 1).sunlit());
        var open = new World() {
            @Override public boolean openSkyEdge(int x, int y, int z, int nextX, int nextZ) {
                return !loaded.contains(nextX, y, nextZ) && openSky(x, y, z);
            }
        };
        open.floor(0);
        assertTrue(sample(solve(open, SMALL, low, Quality.FULL), 0, 0, 0, 1).sunlit());
        // A roof over the last known cell is not an open edge.
        for (int z = -4; z < 8; z++) open.set(31, 20, z, WHITE);
        assertFalse(sample(solve(open, SMALL, low, Quality.FULL), 0, 0, 0, 1).sunlit());
    }

    @Test void missingVoxelsCannotProvideSkyOrInventReceivers() {
        Scene unknown = new Scene() {
            @Override public int cell(int x, int y, int z) { return VoxelTransport.UNKNOWN; }
            @Override public boolean openSky(int x, int y, int z) { return false; }
            @Override public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
        };
        var field = solve(unknown, new Bounds(0, 0, 0, 4, 4, 4), SKY, Quality.FAST);
        assertEquals(0, field.groupCount());
        assertEquals(0, field.knownCells());
        assertEquals(64, field.unknownCells());
        assertEquals(0, field.primaryRays() + field.visibilityRays());
        assertTrue(field.snapshot().samples().isEmpty());
    }

    @Test void snapshotSelfEmissionUsesTheExistingLinearPalette() {
        World scene = new World() {
            @Override public int emission(int x, int y, int z) {
                return x == 0 && y == 0 && z == 0 ? 15 | (1 << 4) : 0;
            }
        };
        scene.set(0, 0, 0, WHITE);
        var field = solve(scene, SMALL, DARK, Quality.FAST);
        var member = sample(field, 0, 0, 0, 1).members().getFirst();
        assertEquals(VoxelTransport.emitterTint(1, 0), member.emitted().r());
        assertEquals(VoxelTransport.emitterTint(1, 1), member.emitted().g());
        assertEquals(VoxelTransport.emitterTint(1, 2), member.emitted().b());
    }

    @Test void snapshotFreezingYieldsAndMatchesUninterruptedEndpoint() {
        World scene = new World();
        for (int z = -4; z < 8; z++) for (int x = -4; x < 8; x++) scene.set(x, 0, z, WHITE);
        scene.floor(3);
        var field = solve(scene, SMALL, SKY, Quality.FAST);
        var expected = solve(scene, SMALL, SKY, Quality.FAST).snapshot();
        var clock = new java.util.concurrent.atomic.AtomicLong();
        int slices = 0;
        while (!field.prepareSnapshot(1, clock::getAndIncrement)) assertTrue(++slices < 1000);
        // The clock is read after every 64 patches of each of the three passes; no record is made here.
        assertTrue(field.groupCount() >= 64);
        assertEquals(3 * (field.groupCount() / 64), slices);
        assertEquals(expected, field.snapshot());
    }
}
