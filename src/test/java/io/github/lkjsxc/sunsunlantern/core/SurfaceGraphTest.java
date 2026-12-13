package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.ContinuousGiFixtures.*;
import static io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality.FAST;
import static io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality.FULL;
import static io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb.BLACK;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Snapshot;
import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Terrain;
import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Trace;
import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Visibility;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.Builder;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.Point;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch.State;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class SurfaceGraphTest {
    @ParameterizedTest @ValueSource(ints = {0, 1, 2, 3})
    void physicalReachIsIndependentOfReceiverAndDonorLevel(int level) {
        var origin = face(A, -18, -17, 3, 5, level);
        for (var quality : List.of(FAST, FULL)) {
            int reach = quality == FAST ? 12 : 18;
            for (int offset : List.of(0, 1)) {
                var donor = face(B, -18 + reach + offset, -17, 3, 4, (level + 1) % 4);
                var graph = new Builder(AIR, quality, List.of(origin, donor)).gather(A, B, 1).build(1);
                assertEquals(offset == 0 ? 1 : 0, graph.rows().getFirst().edges().size());
            }
            var floor = face(C, -3, -32, -4, 1, level);
            for (boolean sun : List.of(true, false)) {
                int distance = sun ? 56 : reach;
                for (int offset : List.of(-1, 0, 1)) {
                    var terrain = terrain(1, (x, y, z) -> y == -32 + distance + offset ? WHITE : 0);
                    var trace = new Trace(terrain, floor);
                    var proof = sun ? LightingEvidence.localSun(terrain, floor, 0, 1, 0)
                        : new Builder(terrain, quality, List.of(floor)).sky(C, 0, 1, 0, 1)
                            .build(1).rows().getFirst().evidence();
                    assertEquals(offset >= 0 ? Visibility.CLEAR : Visibility.BLOCKED, proof.visibility());
                    assertEquals(sun && offset >= 0, proof.far());
                }
            }
        }
        for (double reach : List.of(5.5, 12.0)) {
            double expected = Math.pow(1 - 16 / (reach * reach), 2) / (16 + 0.35);
            var trace = new Trace(AIR, origin);
            assertEquals(expected, trace.point(-14, -16.5, 3.5, reach), 1e-16);
            assertEquals(0, trace.point(-18 + reach, -16.5, 3.5, reach));
            assertEquals(0, trace.point(-19, -16.5, 3.5, reach));
        }
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, 2, 3})
    void oneBlockSharedWallSeparatesSourcedAndDarkRoomsInsideAnEightBlockCell(int level) {
        var wall = terrain(1, (x, y, z) ->
            x < -7 || x >= -1 || x == -5 || y != 0 || z != 0 ? WHITE : 0);
        var left = face(A, -7, 0, 0, 5, level);
        var right = face(B, -5, 0, 0, 4, level);
        var other = new SurfacePatch(C, -64, 0, 0, 5, level, 16, 16, WHITE, 2, 1, State.SOLVED);
        var end = face(D, -1, 0, 0, 4, level);
        var graph = new Builder(wall, FULL, List.of(left, right, other, end))
            .gather(A, B, 0.5).gather(A, D, 0.5).gather(B, A, 1)
            .gather(C, D, 1).gather(D, C, 0.5).gather(D, A, 0.5).sky(A, 1, 1, 0, 1).build(1);
        assertEquals(1, graph.rows().getFirst().edges().size());
        assertEquals(0, graph.rows().getFirst().sky());
        assertTrue(graph.rows().getFirst().edges().getFirst().coefficient().max() <= 0.45);
        var direct = primary(graph, Map.of());
        var lamp = new Point(A, -6, 0.5, 0.5, ONE, 12);
        var frame = graph.frame(id(graph, 1), direct, ONE, List.of(lamp));
        var oracle = new ContinuousGiOracle(graph, frame);
        for (var output : List.of(oracle.solve(), oracle.fresh(), oracle.fresh(4, List.of(List.of(A, B, C, D))))) {
            assertTrue(output.samples().get(B).incident().r() > 0);
            for (var key : List.of(C, D)) {
                assertEquals(BLACK, output.samples().get(key).incident());
                assertEquals(State.SOLVED, output.samples().get(key).state());
            }
        }
        var off = graph.frame(id(graph, 2), direct, ONE, List.of());
        for (var sample : new ContinuousGiOracle(graph, off).fresh().samples().values()) {
            assertEquals(BLACK, sample.incident());
            assertEquals(State.SOLVED, sample.state());
        }
        assertThrows(IllegalArgumentException.class, () -> graph.frame(id(graph, 3), direct, ONE, List.of(lamp, lamp)));
    }

    @Test void blockerAndRoofRevokeBeforeTheFirstEditedDrawAndReopeningRebuilds() {
        var floor = face(A, -17, -2, 1, 1, 3);
        var left = face(B, -17, -1, 2, 5, 0);
        var right = face(C, 1, -1, 2, 4, 2);
        var remote = face(D, 512, 0, -512, 1, 3);
        var faces = List.of(floor, left, right, remote);
        var graph = new Builder(AIR, FULL, faces).sky(A, 0, 1, 0, 1).gather(B, C, 1)
            .gather(C, B, 1).sky(D, 0, 1, 0, 1).build(1);
        var direct = primary(graph, Map.of(C, ONE));
        var old = graph.frame(id(graph, 1), direct, ONE, List.of());
        var before = new ContinuousGiOracle(graph, old).fresh();
        assertEquals(ONE, before.samples().get(A).incident());
        assertTrue(before.samples().get(B).incident().r() > 0);
        var wall = terrain(2, (x, y, z) -> x == -7 && z == 2 ? WHITE : 0);
        var edits = DirtyRegions.empty().voxel(-7, -1, 2).voxel(-17, 300, 1);
        var next = graph.edited(2, wall, edits);
        var after = new ContinuousGiOracle(next, next.frame(id(next, 2), direct, ONE, List.of())).fresh();
        for (var key : List.of(A, B, C)) {
            assertEquals(State.REVOKED, after.samples().get(key).state());
            assertTrue(next.rows().get(next.index(key)).edges().isEmpty());
        }
        assertEquals(BLACK, after.samples().get(A).incident());
        assertEquals(BLACK, after.samples().get(B).incident());
        assertEquals(ONE, after.samples().get(C).incident()); // Current internal source survives.
        assertEquals(before.samples().get(D), after.samples().get(D));
        assertThrows(IllegalArgumentException.class, () -> new ContinuousGiOracle(next, old));
        assertEquals(before, new ContinuousGiOracle(graph, old).fresh());
        var blocked = new Builder(wall, FULL, faces).gather(B, C, 1).build(3);
        assertEquals(Visibility.BLOCKED, blocked.rows().get(1).evidence().visibility());
        assertEquals(State.REVOKED, blocked.edited(4, AIR, edits).rows().get(1).patch().state());
        assertEquals(State.SOLVED, graph.rows().getFirst().patch().state());
        for (var row : next.edited(5, AIR, DirtyRegions.all()).rows()) assertEquals(State.REVOKED, row.patch().state());
    }

    @Test void diagonalContactShapeAndTintUseCanonicalBlockEvidence() {
        var origin = face(A, 0, 0, 0, 5, 0);
        var diagonal = face(B, 4, 2, 0, 4, 1);
        var corner = terrain(1, (x, y, z) -> x == 0 && y == 1 ? WHITE : 0);
        assertEquals(BLACK, new Trace(corner, origin).gather(diagonal, 12, 1));
        assertTrue(new Trace(AIR, origin).gather(diagonal, 12, 1).max() > 0);
        var opposite = face(B, 4, 0, 0, 4, 1);
        int plate = VoxelTransport.shape(new float[] {0.45f, 0, 0, 0.55f, 1, 1});
        var thin = terrain(1, (x, y, z) -> x == 2 ? plate : 0);
        assertEquals(BLACK, new Trace(thin, origin).gather(opposite, 12, 1));
        int filter = VoxelTransport.stainedGlass(0xff0000);
        var glass = terrain(1, (x, y, z) -> x == 2 ? filter : 0);
        Rgb t = new Trace(glass, origin).gather(opposite, 12, 1);
        assertTrue(t.r() > 0 && t.r() < 0.9);
        assertEquals(0, t.g());
        assertEquals(0, t.b());
    }

    @Test void pendingRefusedUnknownAndAuthoritativeBlackRemainDifferent() {
        var faces = List.of(face(A, 0, 0, 0, 1, 2), face(B, 0, 3, 0, 0, 2));
        var cases = Map.of(Terrain.PENDING, Visibility.PENDING, Terrain.REFUSED, Visibility.REFUSED,
            VoxelTransport.UNKNOWN, Visibility.UNKNOWN, VoxelTransport.BLOCKER, Visibility.BLOCKED);
        for (var entry : cases.entrySet()) {
            var view = terrain(1, (x, y, z) -> y == 1 ? entry.getKey() : 0);
            var graph = new Builder(view, FULL, faces).gather(A, B, 1).sky(A, 0, 1, 0, 1).build(1);
            assertEquals(entry.getValue(), graph.rows().getFirst().evidence().visibility());
            var frame = graph.frame(id(graph, 1), primary(graph, Map.of(B, ONE)), ONE, List.of());
            assertEquals(entry.getValue() == Visibility.BLOCKED, frame.primary().get(A).complete());
            var sample = new ContinuousGiOracle(graph, frame).solve().samples().get(A);
            assertEquals(BLACK, sample.incident());
            assertEquals(switch (entry.getValue()) {
                case PENDING -> State.TOPOLOGY_PENDING;
                case BLOCKED -> State.SOLVED;
                default -> State.UNKNOWN_INPUT;
            }, sample.state());
        }
    }

    @Test void restrictionAndProlongationNeedOneExactConnectedCover() {
        var parent = new SurfacePatch(C, -272, 32, -16, 1, 2, 64, 16, WHITE, 3, 9, State.SOLVED);
        var one = new SurfacePatch(A, -272, 32, -16, 1, 0, 16, 16, WHITE, 3, 9, State.SOLVED);
        var three = new SurfacePatch(B, -256, 32, -16, 1, 1, 48, 16, WHITE, 3, 9, State.SOLVED);
        var children = List.of(one, three);
        var graph = new Builder(AIR, FAST, children).build(1);
        assertEquals(A, graph.owner(1, 32, -257, -1));
        assertEquals(B, graph.owner(1, 32, -256, -1));
        assertNull(graph.owner(1, 32, -208, -1));
        assertNull(graph.owner(0, 32, -257, -1));
        assertEquals(ONE, parent.restrict(children, parent.prolong(children, ONE)));
        assertEquals(ONE, parent.restrict(children, Map.of(A, ONE, B, BLACK)).times(parent.area()));
        assertThrows(IllegalArgumentException.class, () -> new Builder(AIR, FAST, List.of(parent, one)).build(2));
        assertThrows(IllegalArgumentException.class, () -> parent.prolong(List.of(one), ONE));
        assertThrows(IllegalArgumentException.class, () -> parent.prolong(List.of(one, three.withState(State.REVOKED)), ONE));
        for (var incompatible : List.of(
                new SurfacePatch(B, -256, 32, -16, 0, 1, 48, 16, WHITE, 3, 9, State.SOLVED),
                new SurfacePatch(B, -256, 32, -16, 1, 1, 48, 16, WHITE, 2, 9, State.SOLVED),
                new SurfacePatch(B, -256, 48, -16, 1, 1, 48, 16, WHITE, 3, 9, State.SOLVED))) {
            assertThrows(IllegalArgumentException.class, () -> parent.prolong(List.of(one, incompatible), ONE));
        }
        assertEquals(B, graph.owner(1, 32, -256, -1)); // Interrupted transition left the children installed.
    }

    @Test void slotReuseWorldSwitchAndPartialPublicationFailClosed() {
        var left = face(A, -2, 0, 0, 5, 0);
        var right = face(B, 0, 0, 0, 4, 0);
        var graph = new Builder(AIR, FAST, List.of(left, right)).gather(A, B, 1).build(1);
        var old = graph.frame(id(graph, 1), primary(graph, Map.of(B, ONE)), BLACK, List.of());
        var recycled = B;
        for (int i = 0; i < 1000; i++) recycled = recycled.reuse();
        var moved = face(recycled, 29_999_999, -64, -29_999_999, 4, 2);
        var builder = new Builder(AIR, FAST, List.of(left, moved));
        assertThrows(IllegalArgumentException.class, () -> builder.gather(A, B, 1));
        var next = builder.build(2);
        assertThrows(IllegalArgumentException.class, () -> new ContinuousGiOracle(next, old));
        assertThrows(IllegalArgumentException.class, () -> next.frame(id(next, 2), old.primary(), BLACK, List.of()));
        assertThrows(IllegalArgumentException.class, () -> next.frame(id(next, 2), Map.of(), BLACK, List.of()));
        assertThrows(IllegalStateException.class, () -> new TransferReference(3, -1).reuse());
        var foreign = new Terrain() {
            public Snapshot snapshot() { return new Snapshot(43, 1, 7); }
            public int cell(int x, int y, int z) { return 0; }
            public Visibility sky(int x, int y, int z) { return Visibility.CLEAR; }
        };
        var world = new Builder(foreign, FAST, List.of(left, right)).build(1);
        assertThrows(IllegalArgumentException.class, () -> new ContinuousGiOracle(world, old));
        assertThrows(IllegalArgumentException.class, () -> graph.edited(3, foreign, DirtyRegions.all()));
        assertThrows(UnsupportedOperationException.class, () -> graph.rows().getFirst().edges().clear());
    }
}
