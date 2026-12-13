package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Half-open sided rectangle. Anchor is the least corner in signed sixteenths of a block.
 * Tangents are the two world axes in XYZ order after removing the normal axis.
 * Normal indices follow VoxelTransport (down, up, north, south, west, east).
 * The provider certifies compatible connected support within a patch and assigns its air-side port. */
public record SurfacePatch(TransferReference id, int x16, int y16, int z16, int normal, int level,
                           int width16, int height16, int material, int port, int revision, State state) {
    public enum State { PRIMARY_ONLY, TOPOLOGY_PENDING, UNKNOWN_INPUT, REVOKED, SOLVED }

    public SurfacePatch {
        Objects.requireNonNull(id);
        Objects.requireNonNull(state);
        if (normal < 0 || normal >= 6 || level < 0 || level > 3
            || width16 < 1 || height16 < 1 || width16 > (32 << level) || height16 > (32 << level))
            throw new IllegalArgumentException("invalid surface support");
        Math.addExact(normal >= 4 ? y16 : x16, width16);
        Math.addExact(normal == 2 || normal == 3 ? y16 : z16, height16);
    }

    public int cellBlocks() { return 1 << level; }
    public int nx() { return VoxelTransport.DX[normal]; }
    public int ny() { return VoxelTransport.DY[normal]; }
    public int nz() { return VoxelTransport.DZ[normal]; }
    public double area() { return width16 * height16 / 256.0; }
    public double x() { return x16 / 16.0 + (nx() == 0 ? width16 / 32.0 : 0); }
    public double y() { return y16 / 16.0 + (ny() != 0 ? 0 : (nx() != 0 ? width16 : height16) / 32.0); }
    public double z() { return z16 / 16.0 + (nz() == 0 ? height16 / 32.0 : 0); }

    int plane() { return nx() != 0 ? x16 : ny() != 0 ? y16 : z16; }
    int u() { return nx() != 0 ? y16 : x16; }
    int v() { return nz() != 0 ? y16 : z16; }
    int endU() { return u() + width16; }
    int endV() { return v() + height16; }

    boolean overlaps(SurfacePatch other) {
        return normal == other.normal && plane() == other.plane()
            && u() < other.endU() && other.u() < endU() && v() < other.endV() && other.v() < endV();
    }

    SurfacePatch withState(State next) {
        return new SurfacePatch(id, x16, y16, z16, normal, level, width16, height16, material, port, revision, next);
    }

    /** A transition can commit only as a whole. Until then the original partition stays active. */
    private void checkCover(List<SurfacePatch> children) {
        if (state != State.SOLVED) throw new IllegalArgumentException("unavailable parent");
        double sum = 0;
        for (int i = 0; i < children.size(); i++) {
            var child = children.get(i);
            if (child.level >= level || child.normal != normal || child.plane() != plane()
                || child.material != material || child.port != port || child.state != State.SOLVED
                || child.u() < u() || child.endU() > endU() || child.v() < v() || child.endV() > endV())
                throw new IllegalArgumentException("incompatible support");
            for (int j = 0; j < i; j++) {
                var previous = children.get(j);
                if (child.overlaps(previous) || child.id.slot() == previous.id.slot())
                    throw new IllegalArgumentException("duplicate child");
            }
            sum += child.area();
        }
        if (sum != area()) throw new IllegalArgumentException("incomplete cover");
    }

    public Rgb restrict(List<SurfacePatch> children, Map<TransferReference, Rgb> incident) {
        checkCover(children);
        Rgb sum = Rgb.BLACK;
        for (var child : children) sum = sum.plus(incident.get(child.id).times(child.area()));
        return sum.times(1 / area());
    }

    public Map<TransferReference, Rgb> prolong(List<SurfacePatch> children, Rgb incident) {
        checkCover(children);
        var result = new HashMap<TransferReference, Rgb>();
        for (var child : children) result.put(child.id, incident);
        return Map.copyOf(result);
    }

    /** Four RGBA32UI texels. The patch slot is the address, the world epoch is in the root. */
    public record Layout(SurfacePatch patch, int edgeStart, int edgeCount, int sourceStart, int sourceCount,
                         int parent, int certificate) {
        public static final int BYTES = 64;

        public Layout {
            Objects.requireNonNull(patch);
            if (edgeStart < 0 || edgeCount < 0 || sourceStart < 0 || sourceCount < 0
                || parent < -1 || certificate < 0) throw new IllegalArgumentException("invalid pool range");
            Math.addExact(edgeStart, edgeCount);
            Math.addExact(sourceStart, sourceCount);
        }

        private int packedNormal() {
            return (patch.nx() & 255) | (patch.ny() & 255) << 8 | (patch.nz() & 255) << 16;
        }

        public void write(IntBuffer words) {
            int flags = patch.state.ordinal() | patch.level << 3 | patch.normal << 5
                | (patch.width16 - 1) << 8 | (patch.height16 - 1) << 16;
            words.put(patch.x16).put(patch.y16).put(patch.z16).put(flags);
            words.put(patch.material).put(patch.port).put(patch.revision).put(patch.id.generation());
            words.put(edgeStart).put(edgeCount).put(sourceStart).put(sourceCount);
            words.put(parent).put(certificate).put(packedNormal()).put(Float.floatToIntBits((float) patch.area()));
        }

        public static Layout read(int slot, IntBuffer words) {
            int x = words.get(), y = words.get(), z = words.get(), flags = words.get();
            int material = words.get(), port = words.get(), revision = words.get(), generation = words.get();
            if ((flags >>> 24) != 0 || (flags & 7) >= State.values().length)
                throw new IllegalArgumentException("invalid patch flags");
            var patch = new SurfacePatch(new TransferReference(slot, generation), x, y, z,
                (flags >>> 5) & 7, (flags >>> 3) & 3, 1 + ((flags >>> 8) & 255), 1 + (flags >>> 16),
                material, port, revision, State.values()[flags & 7]);
            var layout = new Layout(patch, words.get(), words.get(), words.get(), words.get(), words.get(), words.get());
            if (words.get() != layout.packedNormal() || Float.intBitsToFloat(words.get()) != patch.area())
                throw new IllegalArgumentException("inconsistent surface geometry");
            return layout;
        }
    }
}
