package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Snapshot;
import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Terrain;
import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Visibility;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.FrameId;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.Primary;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch.State;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class ContinuousGiFixtures {
    static final int WHITE = VoxelTransport.DIFFUSE | 0xffffff;
    static final Rgb ONE = new Rgb(1, 1, 1);
    static final TransferReference A = new TransferReference(83, 1), B = new TransferReference(7, 2);
    static final TransferReference C = new TransferReference(2, 3), D = new TransferReference(8, 4);
    static final Terrain AIR = terrain(1, (x, y, z) -> 0);

    interface Cells { int at(int x, int y, int z); }

    static Terrain terrain(int geometry, Cells cells) {
        return new Terrain() {
            public Snapshot snapshot() { return new Snapshot(42, geometry, 7); }
            public int cell(int x, int y, int z) { return cells.at(x, y, z); }
            public Visibility sky(int x, int y, int z) { return Visibility.CLEAR; }
        };
    }

    static SurfacePatch face(TransferReference id, int x, int y, int z, int normal, int level) {
        return new SurfacePatch(id, x * 16, y * 16, z * 16, normal, level, 16, 16, WHITE, 1, 1, State.SOLVED);
    }

    static FrameId id(SurfaceGraph graph, long n) { return new FrameId(graph.root(), n, n); }

    static Map<TransferReference, Primary> primary(SurfaceGraph graph, Map<TransferReference, Rgb> sources) {
        var result = new HashMap<TransferReference, Primary>();
        for (var row : graph.rows()) {
            var key = row.patch().id();
            result.put(key, new Primary(sources.getOrDefault(key, Rgb.BLACK), true));
        }
        return result;
    }

    static ContinuousGiOracle oracle(SurfaceGraph graph, Map<TransferReference, Rgb> sources) {
        return new ContinuousGiOracle(graph, graph.frame(id(graph, 1), primary(graph, sources), Rgb.BLACK, List.of()));
    }
}
