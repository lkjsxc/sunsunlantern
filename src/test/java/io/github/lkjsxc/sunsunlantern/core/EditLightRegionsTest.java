package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.VoxelTransport.AIR;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransport.BLOCKER;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransport.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lkjsxc.sunsunlantern.core.EditLightRegions.Fallback;
import io.github.lkjsxc.sunsunlantern.core.EditLightRegions.Result;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class EditLightRegionsTest {
    private static final Domain DOMAIN = new Domain(-16, -8, -16, 32);
    private record Pos(int x, int y, int z) {}

    private static final class Room implements VoxelTransport.Scene {
        final Set<Pos> air = new HashSet<>(), sky = new HashSet<>(), lamps = new HashSet<>(), unknown = new HashSet<>();
        final Set<Pos> solidLamps = new HashSet<>();
        List<HeldLight> held = List.of();
        int reads;

        void air(int x, int y, int z) { air.add(new Pos(x, y, z)); }
        void sky(int x, int y, int z) { air(x, y, z); sky.add(new Pos(x, y, z)); }
        @Override public int cell(int x, int y, int z) {
            reads++;
            var pos = new Pos(x, y, z);
            return unknown.contains(pos) ? UNKNOWN : air.contains(pos) ? AIR
                : solidLamps.contains(pos) ? VoxelTransport.DIFFUSE : BLOCKER;
        }
        @Override public boolean openSky(int x, int y, int z) { return sky.contains(new Pos(x, y, z)); }
        @Override public int emission(int x, int y, int z) { return lamps.contains(new Pos(x, y, z)) ? 15 : 0; }
        @Override public List<HeldLight> heldLights() { return held; }
        @Override public List<Emitter> emitters(int x, int y, int z) { throw new AssertionError("unprepared scene"); }
    }

    private static boolean includes(Result result, int x, int y, int z) {
        return result.cells().get(DOMAIN.face(x, y, z, 0) / 6);
    }

    @Test void lastOfTwoClosuresReachesAroundABendAcrossSectionAndAtlasWrap() {
        var room = new Room();
        for (int x = -3; x <= 3; x++) room.air(x, 1, 0);
        for (int z = 0; z <= 5; z++) room.air(3, 1, z);
        room.sky(-5, 1, 0);
        room.sky(3, 1, 6);
        assertTrue(EditLightRegions.afterPlacement(room, DOMAIN, -4, 1, 0).cells().isEmpty());

        room.air.remove(new Pos(3, 1, 5));
        var closure = EditLightRegions.afterPlacement(room, DOMAIN, 3, 1, 5);
        assertEquals(Fallback.NONE, closure.fallback());
        assertTrue(includes(closure, -3, 0, 0)); // Ground under the far end of the bend
        assertTrue(includes(closure, 3, 1, 4)); // Air that was previously coarse or unpublished
        assertFalse(includes(closure, -5, 0, 0));
        assertFalse(includes(closure, 3, 0, 6));
    }

    @Test void diagonalSkyWitnessKeepsTheRoomAndBlockFaceAndHeldEmittersDoToo() {
        var room = new Room();
        room.air(0, 0, 0);
        room.sky(1, 1, 1);
        assertTrue(EditLightRegions.afterPlacement(room, DOMAIN, -1, 0, 0).cells().isEmpty());
        room.sky.clear();
        room.lamps.add(new Pos(0, -1, 0));
        // A non-solid source inside a transport blocker has no clear ray to the room.
        assertTrue(includes(EditLightRegions.afterPlacement(room, DOMAIN, -1, 0, 0), 0, 0, 0));
        room.solidLamps.add(new Pos(0, -1, 0)); // Exposed emitting face of a solid lamp
        assertTrue(EditLightRegions.afterPlacement(room, DOMAIN, -1, 0, 0).cells().isEmpty());
        room.lamps.clear();
        room.held = List.of(new HeldLight(0.6, 0.5, 0.1, 1, 1, 1, 12));
        assertTrue(EditLightRegions.afterPlacement(room, DOMAIN, -1, 0, 0).cells().isEmpty());
        room.held = List.of();
        room.lamps.add(new Pos(1, 1, 1)); // An emitting block treated as transport air
        assertTrue(EditLightRegions.afterPlacement(room, DOMAIN, -1, 0, 0).cells().isEmpty());
    }

    @Test void departingSolidLampCanIlluminateTwoDisjointExposedComponents() {
        var room = new Room();
        for (int x = -4; x <= 4; x++) {
            if (x != 0) room.air(x, 1, 0);
            room.air(x, 1, 3);
        }
        room.lamps.add(new Pos(0, 1, 0));
        room.lamps.add(new Pos(0, 1, 3));
        room.sky(0, 1, 6);
        var result = EditLightRegions.sourceInfluence(room, DOMAIN, 0, 1, 0);
        assertEquals(Fallback.NONE, result.fallback());
        assertTrue(includes(result, -4, 0, 0));
        assertTrue(includes(result, 4, 2, 0));
        assertTrue(includes(result, 0, 1, 0));
        assertFalse(includes(result, 0, 0, 3));
        assertFalse(includes(result, 0, 0, 6));
    }

    @Test void unknownOrBoundedSearchCannotLeaveACurrentReceiverUnrevoked() {
        var room = new Room();
        room.air(0, 0, 0);
        room.unknown.add(new Pos(1, 0, 0));
        var unknown = EditLightRegions.sourceInfluence(room, DOMAIN, 0, 0, 0);
        assertEquals(Fallback.UNKNOWN, unknown.fallback());
        assertEquals(32 * 32 * 32, unknown.cells().cardinality());
        room.unknown.clear();
        for (int x = 1; x <= 64; x++) room.air(x, 0, 0);
        var limit = EditLightRegions.afterPlacement(room, DOMAIN, -1, 0, 0);
        assertEquals(Fallback.LIMIT, limit.fallback());
        assertEquals(unknown.cells(), limit.cells());
    }

    @Test void searchCanLeaveTheDisplayAndReturnThroughAnotherPassageWithoutAliasingSlots() {
        var room = new Room();
        for (int x = 13; x <= 18; x++) {
            room.air(x, 0, -3);
            room.air(x, 0, 3);
        }
        for (int z = -3; z <= 3; z++) room.air(18, 0, z);
        var result = EditLightRegions.sourceInfluence(room, DOMAIN, 13, 0, -3);
        assertEquals(Fallback.NONE, result.fallback());
        assertTrue(includes(result, 13, -1, 3));
        assertFalse(includes(result, -14, -1, 3));
    }

    @Test void placementBatchReusesItsProvedAirAndUnionsEitherSideOfASharedWall() {
        var room = new Room();
        for (int x = -10; x <= 10; x++) {
            room.air(x, 0, 0);
            room.air(x, 0, 2);
            room.sky(x, 0, 4);
        }
        var batch = new EditLightRegions.Placements(room, DOMAIN);
        batch.add(-8, 0, -1);
        var first = batch.result();
        assertEquals(Fallback.NONE, first.fallback());
        assertTrue(includes(first, 0, 0, 1));
        assertFalse(includes(first, 0, -1, 2));

        int before = room.reads;
        batch.add(8, 0, -1);
        assertTrue(room.reads - before <= 28, "a proved component only needs the placement and seed reads");
        assertEquals(first.cells(), batch.result().cells());

        batch.add(0, 0, 1); // This solid was a receiver of the first component.
        var combined = batch.result();
        var expected = EditLightRegions.afterPlacement(room, DOMAIN, 0, 0, 1);
        expected.cells().or(first.cells());
        assertEquals(expected.cells(), combined.cells());
        assertTrue(includes(combined, 8, -1, 2));
        assertFalse(includes(first, 8, -1, 2)); // Earlier results own their snapshots.
        assertFalse(includes(combined, 0, -1, 4));
    }

    @Test void manyDisjointPlacementsShareOneBudgetAndStopProbingOnFallback() {
        var room = new Room();
        var batch = new EditLightRegions.Placements(room, DOMAIN);
        for (int i = 0; i < 350; i++) {
            int start = 5 * i;
            for (int x = start; x < start + 3; x++) {
                for (int z = 0; z < 3; z++) {
                    room.air(x, 0, z);
                    room.air(x, 1, z);
                }
            }
        }
        for (int i = 0; i < 350; i++) batch.add(5 * i, -1, 0);
        var result = batch.result();
        assertEquals(Fallback.LIMIT, result.fallback());
        assertEquals(32 * 32 * 32, result.cells().cardinality());
        int reads = room.reads;
        batch.add(1, 5, 2);
        assertEquals(reads, room.reads);
    }

    private record TwoRooms(boolean aperture, boolean firstLamp) implements VoxelTransport.Scene {
        private static final int STONE = VoxelTransport.DIFFUSE | 0x909090;
        private static final Emitter FIRST = new Emitter(3.5, 4.5, 4.5, 2, 1, 0.5f);
        private static final Emitter SECOND = new Emitter(13.5, 4.5, 4.5, 2, 1, 0.5f);
        private static final List<Emitter> BOTH = List.of(FIRST, SECOND), ONE = List.of(SECOND);

        @Override public int cell(int x, int y, int z) {
            if (y <= 1) return STONE;
            if (y > 7 || x < 1 || x > 15 || z < 2 || z > 9) return AIR;
            if (y == 7) return aperture && x == 3 && z == 4 ? AIR : STONE;
            if (x == 1 || x == 11 || x == 15 || z == 2 || z == 9) return STONE;
            return x == 6 && z <= 6 ? STONE : AIR;
        }

        @Override public boolean openSky(int x, int y, int z) {
            return y > 7 || y > 1 && (x < 1 || x > 15 || z < 2 || z > 9 || aperture && x == 3 && z == 4);
        }

        @Override public int emission(int x, int y, int z) {
            return y == 4 && z == 4 && (x == 13 || x == 3 && firstLamp) ? 15 : 0;
        }

        @Override public List<Emitter> emitters(int x, int y, int z) { return firstLamp ? BOTH : ONE; }
    }

    @Test void bothSolversBlackenBentWitnessAndKeepIndependentLampOnClosureAndRemoval() {
        var domain = new Domain(0, 0, 0, 16);
        var sun = new VoxelTransport.Sun(0, 1, 0, 1);
        var aperture = new TwoRooms(true, false);
        var lamps = new TwoRooms(false, true);
        var dark = new TwoRooms(false, false);
        var close = EditLightRegions.afterPlacement(dark, domain, 3, 7, 4);
        var remove = EditLightRegions.sourceInfluence(lamps, domain, 3, 4, 4);
        for (var result : List.of(close, remove)) {
            assertEquals(Fallback.NONE, result.fallback());
            assertTrue(result.cells().get(domain.face(8, 1, 4, 1) / 6));
            assertFalse(result.cells().get(domain.face(13, 1, 4, 1) / 6));
            assertFalse(result.cells().get(domain.face(8, 1, 13, 1) / 6));
        }
        for (var quality : DiffuseField.Quality.values()) {
            var closed = VoxelTransportCacheTest.solve(dark, domain, sun, quality);
            var witness = closed.incident(8, 1, 4, 1);
            assertArrayEquals(new float[9], witness);
            var independent = closed.incident(13, 1, 4, 1);
            assertTrue(independent[0] > 0);
            var meadow = closed.incident(8, 1, 13, 1);
            assertTrue(meadow[0] > 0);
            for (var initial : List.of(aperture, lamps)) {
                var lit = VoxelTransportCacheTest.solve(initial, domain, sun, quality);
                var before = lit.incident(8, 1, 4, 1);
                assertEquals(0.0f, before[0]);
                assertTrue(before[3] + before[6] > 0, quality + " " + initial);
                assertArrayEquals(independent, lit.incident(13, 1, 4, 1));
                if (initial.firstLamp()) assertArrayEquals(meadow, lit.incident(8, 1, 13, 1));
            }
        }
    }
}
