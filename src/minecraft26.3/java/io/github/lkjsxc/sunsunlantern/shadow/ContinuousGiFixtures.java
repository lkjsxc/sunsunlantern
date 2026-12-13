package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField;
import io.github.lkjsxc.sunsunlantern.core.LightingEvidence;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.Primary;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch.State;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import io.github.lkjsxc.sunsunlantern.core.TransferReference;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** Frozen inputs shared by the opt-in runner and offline readback verification. */
final class ContinuousGiFixtures {
    static final long SEED = 0x7355a41e65804ba3L;
    private static final LightingEvidence.Snapshot SNAPSHOT = new LightingEvidence.Snapshot(SEED, 23, -1);
    private static final int WHITE = VoxelTransport.DIFFUSE | 0xffffff;

    private ContinuousGiFixtures() {}

    private static TransferReference ref(int slot) {
        return new TransferReference(slot, switch (slot) {
            case 0 -> Integer.MIN_VALUE;
            case 1 -> -1;
            default -> slot + 1;
        });
    }

    private static SurfacePatch patch(int slot, State state) {
        return new SurfacePatch(ref(slot), slot * 16, -512, -64, 1, 0, 16, 16, WHITE, 1, 23, state);
    }

    private static SurfaceGraph.FrameId frame(long graph) {
        return new SurfaceGraph.FrameId(new SurfaceGraph.Root(SNAPSHOT, graph), SEED + graph, 1);
    }

    static ContinuousGiCodec.Data build(String name, boolean reference) {
        return switch (name) {
            case "one", "quad", "reverse", "status", "stale", "slow", "corridor", "boundary" ->
                small(name, reference);
            case "endpoints" -> endpoints(reference);
            case "rooms" -> rooms(reference);
            default -> {
                var fields = name.split("-");
                if (fields.length != 3 || !(fields[0].equals("local") || fields[0].equals("far")))
                    throw new IllegalArgumentException(name);
                int rows = Math.multiplyExact(Integer.parseInt(fields[1]), 1024);
                int d = Integer.parseInt(fields[2]);
                if (Integer.bitCount(rows) != 1 || rows < 65536 || d < 1 || d > 24)
                    throw new IllegalArgumentException(name);
                yield stress(rows, d, fields[0].equals("far"), reference);
            }
        };
    }

    private static ContinuousGiCodec.Data small(String name, boolean reference) {
        int width = switch (name) {
            case "one" -> 1;
            case "quad", "reverse", "slow" -> 2;
            case "boundary" -> 1024;
            default -> 4;
        };
        int n = width == 1024 ? 131072 : width * width;
        int count = switch (name) {
            case "one" -> 0;
            case "status" -> 6;
            case "slow" -> 2;
            case "corridor" -> n - 1;
            case "boundary" -> 2051;
            default -> n;
        };
        var codec = new ContinuousGiCodec(new ContinuousGiCodec.Layout(width, n / width, count), reference);
        for (int i = 0; i < n; i++) {
            if (name.equals("boundary") && i >= count && i != n - 1 && i != 65536) continue;
            State state = State.SOLVED;
            boolean available = true;
            Rgb value = new Rgb(0.375 + i % 19, (i + 1) * 0.00001, (i % 5) * 0.65);
            int donor = i < count ? (i + 1) % n : -1;
            Rgb weight = new Rgb(0.231, 0.445, 0.713);
            switch (name) {
                case "quad", "reverse" -> {
                    int j = name.equals("quad") ? i : 3 - i;
                    value = new Rgb(1 << j, j == 3 ? 4096 : 0.00125, j == 0 ? 0x1p-24 : j * 0.3);
                    weight = new Rgb(0.125, 0x1p-24, 0x1p-14);
                }
                case "slow" -> {
                    value = i < 2 ? new Rgb(1, 1, 1) : Rgb.BLACK;
                    if (i < 2) donor = 1 - i;
                    weight = new Rgb(0.9, 0.9, 0.9);
                }
                case "corridor" -> {
                    value = i == n - 1 ? new Rgb(4, 1, 0.02) : Rgb.BLACK;
                    weight = new Rgb(0.89, 0.71, 0.57);
                }
                case "boundary" -> {
                    if (i == 2047) donor = 65536;
                    if (i == 2048 || i == 2050) donor = n - 1;
                }
                case "status" -> {
                    if (i == 12 || i == 14) continue;
                    state = switch (i) {
                        case 6, 7 -> State.UNKNOWN_INPUT;
                        case 8 -> State.PRIMARY_ONLY;
                        case 9 -> State.TOPOLOGY_PENDING;
                        case 10 -> State.REVOKED;
                        default -> State.SOLVED;
                    };
                    available = i != 7 && i != 10;
                    if (!available || i == 11 || i < 6) value = Rgb.BLACK;
                    if (i < 6) donor = i + 6;
                    if (i == 0) weight = new Rgb(0x1p-30, 0, 0);
                }
            }
            codec.row(patch(i, state), i, donor < 0 ? 0 : 1,
                new Primary(value, available && state != State.UNKNOWN_INPUT), available);
            if (donor >= 0) codec.edge(ref(donor), weight);
        }
        return codec.finish(frame(Integer.toUnsignedLong(name.hashCode())), name.equals("stale"));
    }

    private static ContinuousGiCodec.Data stress(int n, int d, boolean far, boolean reference) {
        var codec = new ContinuousGiCodec(new ContinuousGiCodec.Layout(1024, n / 1024, n * d), reference);
        var weight = new Rgb(0.895 / d, 0.673 / d, 0.451 / d);
        for (int i = 0; i < n; i++) {
            var value = new Rgb(0.05 + (i % 113) / 91.0, 0.1 + (i % 53) / 51.0, 0.01 + (i % 239) / 239.0);
            codec.row(patch(i, State.SOLVED), i, d, new Primary(value, true), true);
            // An odd stride is a permutation modulo a power of two. No duplicate or self donors.
            long a = SEED + i * 0x9e3779b97f4a7c15L;
            a = (a ^ a >>> 30) * 0xbf58476d1ce4e5b9L;
            int stride = far ? (int) (a ^ a >>> 27) | 1 : 1;
            for (int j = 1; j <= d; j++) codec.edge(ref((i + j * stride) & (n - 1)), weight);
        }
        return codec.finish(frame(((long) n << 16) | d * 2L | (far ? 1 : 0)));
    }

    private record Terrain(boolean chambers) implements LightingEvidence.Terrain {
        public LightingEvidence.Snapshot snapshot() { return SNAPSHOT; }
        public int cell(int x, int y, int z) {
            if (!chambers) return y == -32 + 18 + (x + 3) - 1 ? WHITE : 0;
            return y < 0 || y >= 5 || x % 9 == 8 || z % 9 == 8 ? WHITE : 0;
        }
        public LightingEvidence.Visibility sky(int x, int y, int z) { return LightingEvidence.Visibility.CLEAR; }
    }

    private static ContinuousGiCodec.Data endpoints(boolean reference) {
        var faces = new ArrayList<SurfacePatch>();
        for (int i = 0; i < 3; i++) faces.add(new SurfacePatch(ref(i), (i - 3) * 16, -512, -64, 1, 0,
            16, 16, WHITE, 1, 23, State.SOLVED));
        var builder = new SurfaceGraph.Builder(new Terrain(false), DiffuseField.Quality.FULL, faces);
        var direct = new HashMap<TransferReference, Primary>();
        for (var face : faces) {
            builder.sky(face.id(), 0, 1, 0, 1);
            direct.put(face.id(), new Primary(Rgb.BLACK, true));
        }
        var graph = builder.build(1);
        var source = graph.frame(frame(1), direct, new Rgb(0.65, 0.81, 1), List.of());
        var codec = new ContinuousGiCodec(new ContinuousGiCodec.Layout(2, 2, 0), reference);
        for (var row : graph.rows()) {
            if (row.sky() != (row.patch().id().slot() == 0 ? 0 : 1)) throw new AssertionError("ray endpoint");
            codec.row(row.patch(), row.evidence().proof(), 0, source.primary().get(row.patch().id()), true);
        }
        return codec.finish(source.id());
    }

    /** Slice 2 traces all sixteen ceiling/floor gathers, including those blocked by one-block walls.
     * Opaque walls and clear air only, so the pre-quantization weight is exactly share times albedo.
     * The fixed 8x8 rooms alternate between sourced and sealed black. No survivor renormalization. */
    private static ContinuousGiCodec.Data rooms(boolean reference) {
        int side = 256, n = 2 * side * side;
        var patches = new ArrayList<SurfacePatch>(n);
        var weights = new Rgb[n];
        var direct = new HashMap<TransferReference, Primary>();
        for (int i = 0; i < n; i++) {
            int x = i / 2 % side, z = i / 2 / side, room = x / 8 + 32 * (z / 8);
            int material = VoxelTransport.DIFFUSE | ((i & 1) == 0 ? 0xbd9971 : 0xdfe5ee);
            patches.add(new SurfacePatch(ref(i), (x + x / 8) * 16, (i & 1) * 80, (z + z / 8) * 16,
                (i & 1) ^ 1, 0, 16, 16, material, room, 23, State.SOLVED));
            weights[i] = new Rgb(VoxelTransport.albedo(material, 0) / 16.0,
                VoxelTransport.albedo(material, 1) / 16.0, VoxelTransport.albedo(material, 2) / 16.0);
            boolean lit = room % 2 == 0 && (i & 1) == 0 && (x & 7) < 4;
            direct.put(ref(i), new Primary(lit ? new Rgb(0.91, 0.65, 0.43) : Rgb.BLACK, true));
        }
        var builder = new SurfaceGraph.Builder(new Terrain(true), DiffuseField.Quality.FULL, patches);
        for (int i = 0; i < n; i++) {
            int x = i / 2 % side, z = i / 2 / side;
            for (int dz = -1; dz <= 2; dz++) for (int dx = -1; dx <= 2; dx++) {
                if (x + dx < 0 || z + dz < 0 || x + dx >= side || z + dz >= side) continue;
                builder.gather(ref(i), ref((i ^ 1) + 2 * (dx + side * dz)), 1.0 / 16);
            }
        }
        var graph = builder.build(2);
        var source = graph.frame(frame(2), direct, Rgb.BLACK, List.of(
            new SurfaceGraph.Point(ref(0), 3.5, 3, 3.5, new Rgb(4, 3, 1), 12)));
        int e = graph.rows().stream().mapToInt(row -> row.edges().size()).sum();
        var codec = new ContinuousGiCodec(new ContinuousGiCodec.Layout(1024, 128, e), reference);
        for (var row : graph.rows()) {
            codec.row(row.patch(), row.evidence().proof(), row.edges().size(), source.primary().get(row.patch().id()), true);
            for (var edge : row.edges()) codec.edge(edge.donor(), weights[edge.donor().slot()]);
        }
        return codec.finish(source.id());
    }
}
