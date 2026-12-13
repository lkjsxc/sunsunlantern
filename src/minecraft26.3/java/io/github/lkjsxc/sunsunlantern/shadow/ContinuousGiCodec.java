package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import io.github.lkjsxc.sunsunlantern.core.TransferReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Single-use, slot-addressed upload builder. The logical SurfacePatch.Layout is not the texture ABI. */
final class ContinuousGiCodec {
    static final int ACTIVE = 1, NUMERIC = 2, PRIMARY = 4, LINKS = 8, REVOKED = 16,
        PENDING = 32, PRIMARY_ONLY = 64, UNKNOWN = 128;
    static final int MAX_DEGREE = 24, FRAME_BYTES = 96;

    record Layout(int width, int height, int edges) {
        Layout {
            if (width < 1 || width > 1024 || height < 1 || height > 256
                || edges < 0 || edges > (long) width * height * MAX_DEGREE)
                throw new IllegalArgumentException("unsupported extent");
        }
        int rows() { return width * height; }
        int patchWidth() { return width * 4; }
        int edgeWidth() { return Math.min(2048, Math.max(edges, 1)); }
        int edgeHeight() { return Math.max(1, (edges + edgeWidth() - 1) / edgeWidth()); }
        int edgeBytes() { return Math.toIntExact(16L * edgeWidth() * edgeHeight()); }
        long uploadBytes() { return 80L * rows() + edgeBytes(); }
        long residentBytes(boolean half) { return uploadBytes() + (half ? 24L : 48L) * rows(); }
    }

    /** The separate CPU arrays retain original values, including underflowed dependencies. */
    record Data(SurfaceGraph.FrameId id, Layout layout, int active, int degree, double q, double packedQ,
                double peak, ByteBuffer patches, ByteBuffer edges, ByteBuffer primary,
                double[] physical, double[] sources, String digest) {
        void validateRange(boolean half) {
            if (!(peak / (1 - packedQ) <= (half ? 65504 : Float.MAX_VALUE) * 0.98))
                throw new IllegalArgumentException("insufficient bank headroom");
        }

        void uniform(ByteBuffer bytes, SurfaceGraph.FrameId key, int iteration, float gain) {
            if (!key.root().equals(id.root()) || key.frame() < id.frame()
                || !(gain == 0 || gain == 1) || key.sources() != (gain == 0 ? ~id.sources() : id.sources()))
                throw new IllegalArgumentException("stale fixture");
            var terrain = key.root().terrain();
            // Geometry and far are two independent u32 words in the 64-bit geometry identity.
            pair(bytes, terrain.world());
            bytes.putInt(terrain.geometry()).putInt(terrain.far());
            pair(bytes, key.root().graph());
            pair(bytes, key.sources());
            pair(bytes, key.frame());
            bytes.putInt(iteration).putInt(layout.rows());
            bytes.putInt(layout.width).putInt(layout.height).putInt(layout.edges).putInt(degree);
            bytes.putInt(layout.patchWidth()).putInt(layout.edgeWidth()).putInt(active).putInt(1);
            bytes.putFloat(gain).putFloat(0).putFloat(0).putFloat(0).flip();
        }

        private static void pair(ByteBuffer bytes, long value) {
            bytes.putInt((int) value).putInt((int) (value >>> 32));
        }
    }

    private final Layout layout;
    private final ByteBuffer patches, edges, primary;
    private final double[] physical, sources;
    private int active, degree, next, end, start;
    private double q, packedQ, peak;
    private Rgb sum = Rgb.BLACK, packedSum = Rgb.BLACK;
    private boolean sealed;

    ContinuousGiCodec(Layout layout, boolean reference) {
        this.layout = layout;
        patches = storage(layout.rows() * 64);
        edges = storage(layout.edgeBytes());
        primary = storage(layout.rows() * 16);
        physical = reference ? new double[layout.edges * 3] : null;
        sources = reference ? new double[layout.rows() * 3] : null;
    }

    private static ByteBuffer storage(int bytes) {
        return ByteBuffer.allocate(bytes).order(ByteOrder.nativeOrder());
    }

    private static ByteBuffer freeze(ByteBuffer bytes) {
        return bytes.asReadOnlyBuffer().clear().order(ByteOrder.nativeOrder());
    }

    void row(SurfacePatch p, int proof, int count, SurfaceGraph.Primary input, boolean available) {
        int slot = p.id().slot();
        if (sealed || next != end || count < 0 || count > MAX_DEGREE || count > layout.edges - next
            || slot >= layout.rows() || patches.getInt(slot * 64) != 0 || p.id().generation() == 0 || proof < 0)
            throw new IllegalArgumentException("invalid patch or CSR range");
        int status = switch (p.state()) {
            case SOLVED -> LINKS;
            case PRIMARY_ONLY -> PRIMARY_ONLY;
            case TOPOLOGY_PENDING -> PENDING;
            case UNKNOWN_INPUT -> UNKNOWN;
            case REVOKED -> REVOKED;
        };
        if (status == REVOKED && available || (status == REVOKED || status == PRIMARY_ONLY) && count != 0
            || !available && (input.complete() || input.incident().max() != 0)
            || !available && status != UNKNOWN && status != REVOKED || status == UNKNOWN && input.complete())
            throw new IllegalArgumentException("inconsistent row status");
        int rowFlags = ACTIVE | status | (available ? NUMERIC : 0) | (input.complete() ? PRIMARY : 0)
            | p.level() << 8 | p.normal() << 11;
        patches.position(64 * slot);
        patches.putInt(p.id().generation()).putInt(next).putInt(count).putInt(rowFlags);
        patches.putInt(p.x16()).putInt(p.y16()).putInt(p.z16()).putInt(p.width16() - 1 | (p.height16() - 1) << 8);
        patches.putInt(p.material()).putInt(p.port()).putInt(p.revision()).putInt(proof);
        // Frozen P is a slot-indexed pool. There are no source lists or coarser parents in this experiment.
        patches.putInt(slot).putInt(available ? 1 : 0).putInt(-1).putFloat((float) p.area());
        var value = input.incident();
        if (sources != null) save(sources, slot, value);
        primary.position(16 * slot);
        primary.putFloat((float) value.r()).putFloat((float) value.g()).putFloat((float) value.b())
            .putFloat(input.complete() ? 1 : 0);
        peak = Math.max(peak, value.max());
        start = next;
        end = next + count;
        active++;
        degree = Math.max(degree, count);
        sum = packedSum = Rgb.BLACK;
    }

    private static void save(double[] values, int index, Rgb rgb) {
        values[3 * index] = rgb.r();
        values[3 * index + 1] = rgb.g();
        values[3 * index + 2] = rgb.b();
    }

    void edge(TransferReference donor, Rgb weight) {
        int mask = (weight.r() > 0 ? 1 : 0) | (weight.g() > 0 ? 2 : 0) | (weight.b() > 0 ? 4 : 0);
        if (sealed || next >= end || mask == 0 || donor.slot() >= layout.rows() || donor.generation() == 0)
            throw new IllegalArgumentException("invalid transfer");
        for (int i = start; i < next; i++)
            if (edges.getInt(16 * i) == donor.slot()) throw new IllegalArgumentException("duplicate donor");
        if (physical != null) save(physical, next, weight);
        var edge = new SurfaceTransfer(donor, weight, mask);
        sum = sum.plus(weight);
        packedSum = packedSum.plus(edge.coefficient());
        q = Math.max(q, sum.max());
        packedQ = Math.max(packedQ, packedSum.max());
        if (q > 0.9 + 1e-12 || packedQ > 0.9) throw new IllegalArgumentException("non-passive row");
        edge.write(edges.asIntBuffer());
        edges.position(16 * ++next);
    }

    Data finish(SurfaceGraph.FrameId id) {
        return finish(id, false);
    }

    /** One deliberately stale high-bit reference, only after validating the actual graph. */
    Data finish(SurfaceGraph.FrameId id, boolean injectMismatch) {
        if (sealed || next != end || next != layout.edges || active == 0 || id.root().terrain() == null)
            throw new IllegalArgumentException("unfinished fixture");
        for (int i = 0; i < next; i++) {
            int donor = edges.getInt(16 * i);
            if (patches.getInt(64 * donor) != edges.getInt(16 * i + 4))
                throw new IllegalArgumentException("retired donor");
        }
        sealed = true;
        if (injectMismatch) edges.putInt(4, edges.getInt(4) ^ Integer.MIN_VALUE);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var bytes : new ByteBuffer[]{patches, edges, primary}) digest.update(freeze(bytes));
            return new Data(id, layout, active, degree, q, packedQ, peak, freeze(patches), freeze(edges),
                freeze(primary), physical, sources, HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
