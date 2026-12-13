package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.Frame;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.FrameId;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch.State;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** FP64 reference for the encoded incident-light equation I = P + T I. Each evaluation starts
 * at this frame's primary. Completeness and numerical accuracy are independent gates. */
public final class ContinuousGiOracle {
    public record Sample(Rgb incident, State state, Rgb absoluteResidual) {}
    public record Result(FrameId id, Map<TransferReference, Sample> samples, int iterations,
                         double norm, double maxResidual, double errorBound, double inverseResidual) {
        public Result { samples = Map.copyOf(samples); }
    }
    public record Errors(double maximum, double p99, double rms, int failedChannels, int incompleteRows) {}

    private final SurfaceGraph graph;
    private final FrameId id;
    private final Field primary;
    private final List<List<Edge>> edges = new ArrayList<>();
    private final double norm;

    private record Edge(int donor, Rgb weight) {}
    private record Field(double[][] incident, boolean[] complete) {
        Field(int n) { this(new double[n][3], new boolean[n]); }
    }

    public ContinuousGiOracle(SurfaceGraph graph, Frame frame) {
        this.graph = graph;
        id = frame.id();
        int n = graph.rows().size();
        if (!graph.root().equals(id.root()) || frame.primary().size() != n)
            throw new IllegalArgumentException("incompatible frame");
        primary = new Field(n);
        double q = 0;
        for (int i = 0; i < n; i++) {
            var row = graph.rows().get(i);
            var input = frame.primary().get(row.patch().id());
            if (input == null) throw new IllegalArgumentException("missing primary or stale generation");
            primary.complete[i] = input.complete();
            for (int c = 0; c < 3; c++) primary.incident[i][c] = input.incident().channel(c);
            var links = new ArrayList<Edge>();
            Rgb sum = Rgb.BLACK;
            for (var edge : row.edges()) {
                sum = sum.plus(edge.coefficient());
                links.add(new Edge(graph.index(edge.donor()), edge.coefficient()));
            }
            edges.add(links);
            // Every half is a multiple of 2^-24, so sums through 0.9 are exact in FP64.
            q = Math.max(q, sum.max());
        }
        norm = q;
    }

    /** Stop only after each channel has settled locally and no more completeness flags move.
     * A global bright maximum must not terminate a still-dark corridor prematurely. */
    public Result solve() {
        var value = primary;
        for (int k = 1; k <= edges.size() + 1024; k++) {
            var next = step(value, null);
            boolean settled = Arrays.equals(next.complete, value.complete);
            for (int i = 0; settled && i < edges.size(); i++) {
                for (int c = 0; c < 3; c++) {
                    double now = next.incident[i][c];
                    if (Math.abs(now - value.incident[i][c]) > 2 * Math.ulp(now)) settled = false;
                }
            }
            if (settled) return measure(next, k, 0);
            value = next;
        }
        throw new ArithmeticException("unsettled reference");
    }

    public Result fresh() { return fresh(graph.quality().finalSweep(), List.of()); }

    /** Optional disjoint blocks, each containing up to eight rows. Unlisted rows use ordinary
     * Jacobi. With blocks, K counts external iterations after the initial M P. */
    public Result fresh(int iterations, List<List<TransferReference>> partition) {
        if (iterations < 1) throw new IllegalArgumentException("iteration count");
        var blocks = partition.isEmpty() ? null : new Blocks(partition);
        var value = primary;
        if (blocks != null) value = blocks.apply(primary);
        for (int k = 0; k < iterations; k++) value = step(value, blocks);
        return measure(value, iterations, blocks == null ? 0 : blocks.residual);
    }

    private Field step(Field previous, Blocks blocks) {
        var next = new Field(edges.size());
        for (int i = 0; i < edges.size(); i++) {
            next.complete[i] = primary.complete[i] && graph.rows().get(i).patch().state() == State.SOLVED;
            var sum = next.incident[i];
            System.arraycopy(primary.incident[i], 0, sum, 0, 3);
            for (var edge : edges.get(i)) {
                int j = edge.donor;
                if (blocks != null && blocks.owner[i] != null && blocks.owner[i] == blocks.owner[j]) continue;
                next.complete[i] &= previous.complete[j];
                for (int c = 0; c < 3; c++)
                    sum[c] = Math.fma(edge.weight.channel(c), previous.incident[j][c], sum[c]);
            }
        }
        return blocks == null ? next : blocks.apply(next);
    }

    /** Evaluate a raster readback against the original operator, even for accelerated passes. */
    public Result measure(FrameId frame, Map<TransferReference, Readback> values) {
        if (!id.equals(frame) || values.size() != edges.size()) throw new IllegalArgumentException("stale readback");
        var field = new Field(edges.size());
        for (var entry : values.entrySet()) {
            int i = graph.index(entry.getKey());
            var value = entry.getValue();
            for (int c = 0; c < 3; c++) field.incident[i][c] = value.incident.channel(c);
            field.complete[i] = value.complete;
        }
        return measure(field, 0, 0);
    }

    public record Readback(Rgb incident, boolean complete) {}

    private Result measure(Field field, int iterations, double inverseResidual) {
        double maximum = 0, upper = 0;
        var samples = new HashMap<TransferReference, Sample>();
        for (int i = 0; i < edges.size(); i++) {
            double[] residual = new double[3];
            for (int c = 0; c < 3; c++) {
                double sum = primary.incident[i][c], low = sum, high = sum;
                for (var edge : edges.get(i)) {
                    double t = edge.weight.channel(c), donor = field.incident[edge.donor][c];
                    if (t == 0 || donor == 0) continue;
                    sum = Math.fma(t, donor, sum);
                    // Outward rounding includes dot-product error in the residual bound.
                    low = Math.nextDown(Math.fma(t, donor, low));
                    high = Math.nextUp(Math.fma(t, donor, high));
                }
                double value = field.incident[i][c];
                residual[c] = Math.abs(sum - value);
                maximum = Math.max(maximum, residual[c]);
                double bound = Math.max(Math.abs(low - value), Math.abs(high - value));
                if (bound > 0) upper = Math.max(upper, Math.nextUp(bound));
            }
            var patch = graph.rows().get(i).patch();
            State state = patch.state();
            if (state == State.SOLVED && (!field.complete[i] || !primary.complete[i]))
                state = primary.complete[i] ? State.TOPOLOGY_PENDING : State.UNKNOWN_INPUT;
            var value = field.incident[i];
            samples.put(patch.id(), new Sample(new Rgb(value[0], value[1], value[2]), state,
                new Rgb(residual[0], residual[1], residual[2])));
        }
        double error = upper == 0 ? 0 : Math.nextUp(upper / (1 - norm));
        return new Result(id, samples, iterations, norm, maximum, error, inverseResidual);
    }

    public static double tolerance(double reference) {
        return 2e-4 + 0.02 * Math.max(Math.abs(reference), 0.01);
    }

    /** Statistics over the identical frame and receiver set. Coverage never shrinks to fit a candidate. */
    public static Errors compare(Result reference, Result candidate) {
        if (!reference.id.equals(candidate.id) || !reference.samples.keySet().equals(candidate.samples.keySet()))
            throw new IllegalArgumentException("different frames or physical owners");
        double[] errors = new double[3 * reference.samples.size()];
        if (errors.length == 0) return new Errors(0, 0, 0, 0, 0);
        int at = 0, failed = 0, incomplete = 0;
        double squares = 0;
        for (var entry : reference.samples.entrySet()) {
            var ref = entry.getValue();
            var test = candidate.samples.get(entry.getKey());
            if (ref.state != State.SOLVED || test.state != State.SOLVED) incomplete++;
            for (int c = 0; c < 3; c++) {
                double expected = ref.incident.channel(c);
                double error = Math.abs(expected - test.incident.channel(c));
                if (error > (expected == 0 ? 0 : tolerance(expected))) failed++;
                errors[at++] = error;
                squares += error * error;
            }
        }
        Arrays.sort(errors);
        return new Errors(errors[at - 1], errors[(int) Math.ceil(0.99 * at) - 1],
            Math.sqrt(squares / at), failed, incomplete);
    }

    private final class Blocks {
        private final Block[] owner = new Block[edges.size()];
        private final List<Block> blocks = new ArrayList<>();
        private double residual;

        Blocks(List<List<TransferReference>> partition) {
            for (var members : partition) {
                if (members.isEmpty() || members.size() > 8) throw new IllegalArgumentException("block size");
                int[] rows = members.stream().mapToInt(graph::index).toArray();
                var block = new Block(rows);
                for (int row : rows) {
                    if (owner[row] != null) throw new IllegalArgumentException("overlapping inverse blocks");
                    owner[row] = block;
                }
                blocks.add(block);
            }
            if (!(residual <= 1e-5)) throw new ArithmeticException("inverse residual");
        }

        Field apply(Field input) {
            var output = new Field(edges.size());
            for (int i = 0; i < edges.size(); i++) {
                if (owner[i] == null) {
                    output.incident[i] = input.incident[i];
                    output.complete[i] = input.complete[i];
                }
            }
            for (var block : blocks) block.apply(input, output);
            return output;
        }

        private final class Block {
            final int[] rows;
            final double[][][] inverse = new double[3][][];

            Block(int[] rows) {
                this.rows = rows;
                int n = rows.length;
                for (int c = 0; c < 3; c++) {
                    double[][] a = new double[n][n];
                    for (int i = 0; i < n; i++) {
                        a[i][i] = 1;
                        for (var edge : edges.get(rows[i])) {
                            for (int j = 0; j < n; j++) {
                                if (edge.donor == rows[j]) a[i][j] -= edge.weight.channel(c);
                            }
                        }
                    }
                    inverse[c] = invert(a);
                    for (int i = 0; i < n; i++) {
                        for (int j = 0; j < n; j++) {
                            double value = inverse[c][i][j];
                            if (!(value >= 0 && Double.isFinite(value))) throw new ArithmeticException("invalid inverse");
                            double diff = i == j ? -1 : 0;
                            for (int k = 0; k < n; k++) diff += a[i][k] * inverse[c][k][j];
                            residual = Math.max(residual, Math.abs(diff));
                        }
                    }
                }
            }

            void apply(Field input, Field output) {
                for (int i = 0; i < rows.length; i++) {
                    int row = rows[i];
                    output.complete[row] = true;
                    for (int c = 0; c < 3; c++) {
                        for (int j = 0; j < rows.length; j++) {
                            double weight = inverse[c][i][j];
                            if (weight == 0) continue;
                            int donor = rows[j];
                            output.complete[row] &= input.complete[donor];
                            output.incident[row][c] += weight * input.incident[donor][c];
                        }
                    }
                }
            }
        }
    }

    /** Gauss-Jordan without row exchanges. I-D is strictly diagonally dominant with positive
     * pivots, so disconnected sides retain exact structural zeros throughout elimination. */
    private static double[][] invert(double[][] a) {
        int n = a.length;
        double[][] work = new double[n][], inverse = new double[n][n];
        for (int i = 0; i < n; i++) {
            work[i] = a[i].clone();
            inverse[i][i] = 1;
        }
        for (int p = 0; p < n; p++) {
            double pivot = work[p][p];
            if (!(pivot > 0)) throw new ArithmeticException("invalid inverse pivot");
            for (int j = 0; j < n; j++) {
                work[p][j] /= pivot;
                inverse[p][j] /= pivot;
            }
            for (int i = 0; i < n; i++) {
                if (i == p) continue;
                double scale = work[i][p];
                for (int j = 0; j < n; j++) {
                    work[i][j] -= scale * work[p][j];
                    inverse[i][j] -= scale * inverse[p][j];
                }
            }
        }
        return inverse;
    }
}
