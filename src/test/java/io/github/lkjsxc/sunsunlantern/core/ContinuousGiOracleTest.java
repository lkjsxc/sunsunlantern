package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.ContinuousGiFixtures.*;
import static io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb.BLACK;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.ContinuousGiOracle.Readback;
import io.github.lkjsxc.sunsunlantern.core.ContinuousGiOracle.Result;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.Builder;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.Primary;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch.State;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

final class ContinuousGiOracleTest {
    private static SurfaceGraph pair(Quality quality, double share) {
        return new Builder(AIR, quality, List.of(face(A, 0, 0, 0, 5, 0), face(B, 5, 0, 0, 4, 3)))
            .gather(A, B, share).gather(B, A, share).build(1);
    }

    private static Rgb at(Result result, TransferReference id) { return result.samples().get(id).incident(); }

    @ParameterizedTest @EnumSource(Quality.class)
    void analyticWhiteRoomNeedsMoreThanTheNominalOrders(Quality quality) {
        var graph = pair(quality, 1);
        var solver = oracle(graph, Map.of(A, ONE, B, ONE));
        var ref = solver.solve();
        var prefix = solver.fresh();
        double q = 0.89990234375, analytic = 1 / (1 - q);
        int k = quality == Quality.FAST ? 4 : 6;
        assertEquals(q, ref.norm());
        assertEquals(k, prefix.iterations());
        assertEquals(analytic, at(ref, A).r(), 1e-13);
        assertTrue(ref.maxResidual() < 1e-14);
        assertTrue(ref.errorBound() < 1e-12);
        assertTrue(at(ref, A).max() <= 10);
        assertEquals((1 - Math.pow(q, k + 1)) * analytic, at(prefix, B).g(), 2e-15);
        var errors = ContinuousGiOracle.compare(ref, prefix);
        assertEquals(6, errors.failedChannels());
        assertEquals(0, errors.incompleteRows());
        assertEquals(errors.maximum(), errors.rms(), 1e-14);
        assertEquals(errors.maximum(), errors.p99());
        assertEquals(Math.pow(q, k + 1), prefix.maxResidual(), 2e-15);
        assertTrue(analytic - at(prefix, A).r() <= prefix.errorBound());
        var accelerated = solver.fresh(k, List.of(List.of(A, B)));
        assertEquals(0, ContinuousGiOracle.compare(ref, accelerated).failedChannels());
        assertTrue(accelerated.inverseResidual() <= 1e-14);
        assertTrue(accelerated.maxResidual() < 1e-14);
        assertTrue(accelerated.errorBound() < 1e-12);
        assertThrows(IllegalArgumentException.class, () -> solver.fresh(k, List.of(List.of(A, B), List.of(B))));
    }

    @Test void rgbDonorReflectanceIsAppliedOnceWithLinearSuperposition() {
        int orange = VoxelTransport.DIFFUSE | 0xff8000;
        var donor = new SurfacePatch(B, 64, 0, 0, 4, 1, 16, 16, orange, 1, 1, State.SOLVED);
        var graph = new Builder(AIR, Quality.FULL, List.of(face(A, 0, 0, 0, 5, 1), donor))
            .gather(A, B, 0.5).gather(B, A, 0.75).build(1);
        var t = graph.rows().getFirst().edges().getFirst().coefficient();
        assertEquals(0.449951171875, t.r());
        assertTrue(t.g() > 0 && t.g() < t.r());
        assertEquals(0, t.b());
        var red = new Rgb(1, 0.2, 0);
        var blue = new Rgb(0.01, 0.3, 1);
        var left = oracle(graph, Map.of(A, red)).solve();
        var right = oracle(graph, Map.of(B, blue)).solve();
        var both = oracle(graph, Map.of(A, red, B, blue));
        var sum = both.solve();
        for (var key : List.of(A, B)) {
            for (int c = 0; c < 3; c++) {
                double value = at(sum, key).channel(c);
                assertTrue(value >= at(left, key).channel(c) && value >= at(right, key).channel(c));
                assertEquals(at(left, key).plus(at(right, key)).channel(c), value, 2e-14);
                assertTrue(value <= 10);
            }
        }
        assertEquals(0, at(sum, A).b());
        assertEquals(1, at(sum, B).b());
        assertEquals(0, ContinuousGiOracle.compare(sum, both.fresh(4, List.of(List.of(A, B)))).failedChannels());
        assertThrows(IllegalArgumentException.class, () -> new Builder(AIR, Quality.FAST,
            List.of(face(A, 0, 0, 0, 5, 1), donor)).gather(A, B, 0.7).gather(A, B, 0.4));
    }

    @Test void sourceAtoBtoARecomputesEveryRowAndRejectsLateReadback() {
        var graph = pair(Quality.FAST, 0.5);
        var lit = primary(graph, Map.of(A, ONE));
        var dark = primary(graph, Map.of());
        var first = new ContinuousGiOracle(graph, graph.frame(id(graph, 1), lit, BLACK, List.of())).fresh();
        var next = new ContinuousGiOracle(graph, graph.frame(id(graph, 2), dark, BLACK, List.of()));
        var off = next.fresh();
        for (var sample : off.samples().values()) assertEquals(BLACK, sample.incident());
        assertEquals(0, off.errorBound());
        var backToA = new SurfaceGraph.FrameId(graph.root(), 1, 3);
        var third = new ContinuousGiOracle(graph, graph.frame(backToA, lit, BLACK, List.of())).fresh();
        assertEquals(first.samples(), third.samples());
        assertNotEquals(first.id(), third.id());
        assertThrows(IllegalArgumentException.class, () -> ContinuousGiOracle.compare(first, third));
        var readback = Map.of(A, new Readback(new Rgb(1e-8, 0, 0), true), B, new Readback(BLACK, false));
        assertThrows(IllegalArgumentException.class, () -> next.measure(first.id(), readback));
        var actual = next.measure(off.id(), readback);
        assertEquals(1e-8, actual.maxResidual());
        assertTrue(actual.errorBound() >= actual.maxResidual());
        var errors = ContinuousGiOracle.compare(off, actual);
        assertEquals(1, errors.incompleteRows());
        assertEquals(1, errors.failedChannels()); // Even below the usual dark floor.
        assertEquals(4e-4, ContinuousGiOracle.tolerance(0));
        assertEquals(0.0402, ContinuousGiOracle.tolerance(2), 1e-16);
    }

    @Test void incompletenessTravelsAlongTheActualLinksEvenWhenAllValuesAreZero() {
        var chain = new ArrayList<SurfacePatch>();
        var ids = new ArrayList<TransferReference>();
        for (int i = 0; i < 8; i++) {
            boolean left = i % 2 == 0;
            var key = new TransferReference(i, 1);
            ids.add(key);
            chain.add(face(key, left ? 0 : 3, i, 0, left ? 5 : 4, i % 4));
        }
        var builder = new Builder(AIR, Quality.FAST, chain);
        for (int i = 0; i < 7; i++) builder.gather(ids.get(i), ids.get(i + 1), 1);
        var graph = builder.build(1);
        var missing = primary(graph, Map.of());
        missing.put(ids.getLast(), new Primary(BLACK, false));
        var solver = new ContinuousGiOracle(graph, graph.frame(id(graph, 1), missing, BLACK, List.of()));
        var prefix = solver.fresh();
        var settled = solver.solve();
        var accelerated = solver.fresh(1, List.of(ids.subList(0, 4), ids.subList(4, 8)));
        for (int i = 0; i < 8; i++) {
            var key = ids.get(i);
            assertEquals(i < 3, prefix.samples().get(key).state() == State.SOLVED);
            assertEquals(i == 7 ? State.UNKNOWN_INPUT : State.TOPOLOGY_PENDING, settled.samples().get(key).state());
            assertEquals(accelerated.samples().get(key).state(), settled.samples().get(key).state());
            assertEquals(BLACK, at(accelerated, key));
        }
        var current = oracle(graph, Map.of(ids.getLast(), ONE));
        assertEquals(BLACK, at(current.fresh(6, List.of()), ids.getFirst()));
        var ref = current.solve();
        assertTrue(at(ref, ids.getFirst()).r() > 0.4);
        assertTrue(ContinuousGiOracle.compare(ref, current.fresh()).failedChannels() > 0);
        var twoBlocks = current.fresh(1, List.of(ids.subList(0, 4), ids.subList(4, 8)));
        assertEquals(0, ContinuousGiOracle.compare(ref, twoBlocks).failedChannels());
        assertTrue(twoBlocks.maxResidual() < 1e-14);
    }

    @Test void primaryOnlyDonorContributesACurrentLowerEstimateWithoutCertifyingItsMissingBounces() {
        var receiver = face(A, 0, 0, 0, 5, 0);
        var donor = face(B, 3, 0, 0, 4, 1).withState(State.PRIMARY_ONLY);
        var graph = new Builder(AIR, Quality.FULL, List.of(receiver, donor)).gather(A, B, 1).build(1);
        var current = oracle(graph, Map.of(B, ONE));
        var result = current.fresh();
        assertEquals(State.PRIMARY_ONLY, result.samples().get(B).state());
        assertEquals(State.TOPOLOGY_PENDING, result.samples().get(A).state());
        assertEquals(0.89990234375, at(result, A).r());
        assertEquals(result.samples(), current.solve().samples());
        assertEquals(result.samples(), current.fresh(1, List.of(List.of(A, B))).samples());
    }
}
