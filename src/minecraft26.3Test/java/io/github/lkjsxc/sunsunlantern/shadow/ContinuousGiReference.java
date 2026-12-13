package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.ContinuousGiCodec.*;

import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph.FrameId;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;

/** Offline dense replay of the Slice 2 equation. Reads raw probe bytes only after the client exits.
 * The original operator never passes through binary16. The packed replay uses the actual upload words. */
final class ContinuousGiReference {
    final Data data;
    final int n;
    final int[] start, count, flags, donor;
    final double[] packed, frozen, original;
    final int[] component;
    private final double[] norm, packedNorm;

    ContinuousGiReference(Data data) {
        this.data = data;
        n = data.layout().rows();
        start = new int[n];
        count = new int[n];
        flags = new int[n];
        component = new int[n];
        norm = new double[n];
        packedNorm = new double[n];
        donor = new int[data.layout().edges()];
        packed = new double[donor.length * 3];
        original = new double[n * 4];
        frozen = new double[n * 4];
        var p = data.patches();
        var e = data.edges();
        for (int i = 0; i < n; i++) component[i] = i;
        for (int i = 0; i < n; i++) {
            start[i] = p.getInt(64 * i + 4);
            count[i] = p.getInt(64 * i + 8);
            flags[i] = p.getInt(64 * i + 12);
            for (int c = 0; c < 4; c++) {
                frozen[4 * i + c] = data.primary().getFloat(16 * i + 4 * c);
                original[4 * i + c] = c == 3 ? frozen[4 * i + 3] : data.sources()[3 * i + c];
            }
            for (int j = start[i]; j < start[i] + count[i]; j++) {
                int d = e.getInt(16 * j);
                boolean valid = e.getInt(16 * j + 4) == p.getInt(64 * d)
                    && (p.getInt(64 * d + 12) & (ACTIVE | NUMERIC | REVOKED)) == (ACTIVE | NUMERIC);
                donor[j] = valid ? d : -1;
                if (valid) {
                    int a = root(i), b = root(d);
                    component[Math.max(a, b)] = Math.min(a, b);
                }
                for (int c = 0; c < 3; c++)
                    packed[3 * j + c] = Float.float16ToFloat(e.getShort(16 * j + 8 + 2 * c));
            }
        }
        for (int i = 0; i < n; i++) {
            int a = component[i] = root(i);
            for (int c = 0; c < 3; c++) {
                double q = 0, pq = 0;
                for (int j = start[i]; j < start[i] + count[i]; j++) {
                    if (donor[j] < 0) continue;
                    q += data.physical()[3 * j + c];
                    pq += packed[3 * j + c];
                }
                norm[a] = Math.max(norm[a], q);
                packedNorm[a] = Math.max(packedNorm[a], pq);
            }
        }
    }

    private int root(int i) {
        while (i != component[i]) i = component[i] = component[component[i]];
        return i;
    }

    private static double round(double x, int bits) {
        if (bits == 16) return Float.float16ToFloat(Float.floatToFloat16((float) x));
        return bits == 32 ? (float) x : x;
    }

    private void step(double[] p, double[] t, double[] previous, double[] out, int bits) {
        for (int i = 0; i < n; i++) {
            int offset = 4 * i;
            double r = p[offset], g = p[offset + 1], b = p[offset + 2];
            double alpha = (flags[i] & LINKS) != 0 ? p[offset + 3] : 0;
            for (int j = start[i], end = j + count[i]; j < end; j++) {
                int d = 4 * donor[j];
                if (d < 0) {
                    alpha = 0;
                    continue;
                }
                alpha = Math.min(alpha, previous[d + 3]);
                if (bits == 0) {
                    r = Math.fma(t[3 * j], previous[d], r);
                    g = Math.fma(t[3 * j + 1], previous[d + 1], g);
                    b = Math.fma(t[3 * j + 2], previous[d + 2], b);
                } else {
                    r = (float) r + (float) t[3 * j] * (float) previous[d];
                    g = (float) g + (float) t[3 * j + 1] * (float) previous[d + 1];
                    b = (float) b + (float) t[3 * j + 2] * (float) previous[d + 2];
                }
            }
            out[offset] = round(r, bits);
            out[offset + 1] = round(g, bits);
            out[offset + 2] = round(b, bits);
            out[offset + 3] = alpha;
        }
    }

    record Field(double[] values, int iterations) {}

    Field solve(boolean decoded, int k, int bits) {
        var t = decoded ? packed : data.physical();
        var p = (decoded ? frozen : original).clone();
        if (bits != 0) for (int i = 0; i < p.length; i++) p[i] = round(p[i], bits);
        double[] a = p.clone(), b = new double[p.length];
        for (int step = 1; k < 0 || step <= k; step++) {
            step(p, t, a, b, bits);
            if (k < 0) {
                boolean settled = true;
                for (int i = 0; i < a.length; i++) {
                    if (b[i] + 1e-15 < a[i] && i % 4 != 3) throw new AssertionError("monotonicity");
                    if (Math.abs(b[i] - a[i]) > 2 * Math.ulp(b[i])) settled = false;
                }
                if (settled) return new Field(b, step);
                if (step > n + 1024) throw new AssertionError("did not settle");
            }
            var old = a;
            a = b;
            b = old;
        }
        return new Field(a, k);
    }

    private static double allowance(double x) {
        return 0.0002 + 0.02 * Math.max(Math.abs(x), 0.01);
    }

    private int compare(String key, String label, double[] got, double[] ref) {
        double[] errors = new double[3 * n], rgb = new double[3];
        double scaled = 0, squares = 0;
        int failed = 0, incomplete = 0, used = 0;
        for (int i = 0; i < n; i++) {
            if (flags[i] == 0) continue;
            if (ref[4 * i + 3] == 0) incomplete++;
            for (int c = 0; c < 3; c++) {
                double x = ref[4 * i + c], y = got[4 * i + c], delta = Math.abs(y - x);
                errors[used++] = delta;
                rgb[c] = Math.max(rgb[c], delta);
                squares += delta * delta;
                scaled = Math.max(scaled, delta / allowance(x));
                if (delta > allowance(x) || x == 0 && y != 0) failed++;
            }
        }
        Arrays.sort(errors, 0, used);
        System.out.printf(Locale.ROOT, "%s,%s,%d,%d,%d,%.10g,%.10g,%.10g,%.10g,%.10g,%.10g,%.10g%n",
            key, label, used, incomplete, failed, errors[used - 1], errors[(int) Math.ceil(0.99 * used) - 1],
            Math.sqrt(squares / used), scaled, rgb[0], rgb[1], rgb[2]);
        return failed;
    }

    private void residual(String key, double[] g, boolean decoded, boolean off, Path path) throws IOException {
        var t = decoded ? packed : data.physical();
        var p = off ? new double[4 * n] : decoded ? frozen : original;
        double[] next = new double[4 * n];
        step(p, t, g, next, 0);
        double[] maxima = new double[3 * n], peak = new double[n];
        double max = 0, scale = 0;
        for (int i = 0; i < n; i++) {
            int a = component[i];
            for (int c = 0; c < 3; c++) {
                int j = 4 * i + c;
                double delta = Math.abs(next[j] - g[j]);
                maxima[3 * a + c] = Math.max(maxima[3 * a + c], delta);
                peak[a] = Math.max(peak[a], Math.max(next[j], g[j]));
                scale = Math.max(scale, peak[a]);
                max = Math.max(max, delta);
            }
        }
        String operator = decoded ? "decoded" : "original";
        try (var out = Files.newBufferedWriter(path)) {
            out.write("component,q,r,g,b,bound\n");
            for (int a = 0; a < n; a++) {
                if (component[a] != a || flags[a] == 0) continue;
                double q = decoded ? packedNorm[a] : norm[a];
                double r = maxima[3 * a], g0 = maxima[3 * a + 1], b = maxima[3 * a + 2];
                out.write(a + "," + q + "," + r + "," + g0 + "," + b + ","
                    + bound(Math.max(r, Math.max(g0, b)), peak[a], q) + "\n");
            }
        }
        double q = decoded ? data.packedQ() : data.q();
        System.err.println(key + "," + operator + "," + q + "," + max + "," + bound(max, scale, q));
    }

    // At most 24 nonnegative FMAs and one subtraction. Allow 64 ulps at the larger endpoint
    // for roundoff (including the norm sum), then round the bound outwards.
    private static double bound(double residual, double peak, double q) {
        return Math.nextUp(Math.nextUp(residual + 64 * Math.ulp(peak))
            / Math.nextDown(1 - (q + 64 * Math.ulp(q))));
    }

    // The 780M color export can truncate positive half inputs. Keep O4 as the independent
    // nearest-even replay. Exact normal and subnormal inputs still have only one valid encoding.
    static boolean primaryMatches(double observed, double input, int bits) {
        double nearest = round(input, bits);
        if (observed == nearest) return true;
        if (bits != 16 || nearest <= input) return false;
        short down = (short) (Float.floatToFloat16((float) input) - 1);
        return observed == Float.float16ToFloat(down);
    }

    private double[] read(Path dir, int index, int step, ContinuousGiProbe.Job job, double[] reference, long generation)
        throws IOException {
        String base = index + "-" + step;
        long source = step == 1 ? ~data.id().sources() : data.id().sources();
        var id = new FrameId(data.id().root(), source, 3L * index + step + 1);
        String meta = Files.readString(dir.resolve(base + ".txt"));
        if (!meta.equals(data.digest() + " " + id + " generation=" + generation + " bank=" + ContinuousGi.bank(job.k()) + " K=" + job.k() + " bits=" + job.bits() + "\n"))
            throw new AssertionError("identity " + base);
        var buffer = ByteBuffer.wrap(Files.readAllBytes(dir.resolve(base + ".bin"))).order(ByteOrder.nativeOrder());
        double[] result = new double[4 * n];
        double limit = data.peak() / (1 - data.packedQ());
        for (int i = 0; i < result.length; i++) {
            double x = result[i] = job.bits() == 16 ? Float.float16ToFloat(buffer.getShort()) : buffer.getFloat();
            boolean alpha = i % 4 == 3;
            if (!alpha && step != 1 && job.k() == 0 && !primaryMatches(x, reference[i], job.bits()))
                throw new AssertionError("primary bank conversion " + i + " got " + x + " ref " + reference[i]);
            if (!Double.isFinite(x) || x < 0 || (alpha ? x != reference[i]
                : (step == 1 || reference[i] == 0) && x != 0 || x > limit + allowance(limit)))
                throw new AssertionError(base + " lane " + i + " got " + x + " ref " + reference[i]);
        }
        if (buffer.hasRemaining()) throw new AssertionError("extent");
        return result;
    }

    private int check(Path dir, Path out, int index, ContinuousGiProbe.Job job, Field o1, Field settled, long generation)
        throws IOException {
        String key = index + "," + job.name() + "," + job.bits() + "," + job.k();
        var o2 = solve(false, job.k(), 0).values;
        var o3 = solve(true, job.k(), 0).values;
        var o4 = solve(true, job.k(), job.bits()).values;
        var g = read(dir, index, 0, job, o3, generation);
        var off = read(dir, index, 1, job, o3, generation);
        if (!Arrays.equals(g, read(dir, index, 2, job, o3, generation))) throw new AssertionError("A-B-A");
        compare(key, "O2-O1", o2, o1.values);
        compare(key, "O3-O2", o3, o2);
        compare(key, "O4-O3", o4, o3);
        compare(key, "G-O4", g, o4);
        compare(key, "G-O1", g, o1.values);
        compare(key, "G-settledDecoded", g, settled.values);
        for (boolean decoded : new boolean[]{false, true}) {
            residual(key, g, decoded, false, out.resolve(index + "-" + decoded + ".csv"));
            residual(key + "-off", off, decoded, true, out.resolve(index + "-off-" + decoded + ".csv"));
        }
        return compare(key, "G-O3", g, o3);
    }

    public static void main(String[] args) throws IOException {
        Path dir = Path.of(args[0]), out = Files.createDirectories(Path.of(args[1]));
        var lines = Files.readAllLines(Path.of(args[2]));
        if (Integer.parseInt(Files.readString(dir.resolve("done")).trim()) != lines.size())
            throw new AssertionError("partial run");
        System.out.println("id,fixture,bits,k,comparison,channels,incomplete,failed,max,p99,rms,normalized,r,g,b");
        System.err.println("id,fixture,bits,k,operator,q,residual,bound");
        ContinuousGiReference reference = null;
        Field o1 = null, settled = null;
        int failed = 0;
        String previous = "";
        long generation = 0;
        ContinuousGiProbe.Job prior = null;
        for (int i = 0; i < lines.size(); i++) {
            var job = ContinuousGiProbe.Job.parse(lines.get(i));
            if (!job.diagnostic()) throw new IllegalArgumentException("readbacks only");
            if (!job.name().equals(previous)) {
                previous = job.name();
                reference = new ContinuousGiReference(ContinuousGiFixtures.build(previous, true));
                o1 = reference.solve(false, -1, 0);
                settled = reference.solve(true, -1, 0);
                var histogram = new int[25];
                for (int j = 0; j < reference.n; j++)
                    if (reference.flags[j] != 0) histogram[reference.count[j]]++;
                Files.writeString(out.resolve(previous + ".txt"), reference.data.digest() + " "
                    + reference.data.layout() + " histogram=" + Arrays.toString(histogram)
                    + " peak=" + reference.data.peak() + " settled=" + o1.iterations + "/" + settled.iterations + "\n");
            }
            if (!job.sameFixture(prior)) generation++;
            prior = job;
            failed += reference.check(dir, out, i, job, o1, settled, generation);
        }
        if (failed > 0) throw new AssertionError("storage failures " + failed);
    }
}
