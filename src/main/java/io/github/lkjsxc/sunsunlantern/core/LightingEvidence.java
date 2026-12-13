package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Ray;
import java.nio.IntBuffer;
import java.util.List;
import java.util.Objects;

/** Conservative physical block bounds of one row's queries. Include blocked paths so a
 * removed blocker triggers a rebuild. Sky queries also depend on all higher roof sections.
 * Two RGBA32UI texels per row. The enclosing immutable root binds the world and dimension. */
public record LightingEvidence(int geometryRevision, int farRevision, int x, int y, int z,
                               int maxX, int maxY, int maxZ, boolean roof, boolean far,
                               Visibility visibility, int proof) {
    public static final int BYTES = 32;
    public enum Visibility {
        CLEAR, BLOCKED, MIXED, PENDING, UNKNOWN, REFUSED;
        boolean incomplete() { return this == PENDING || this == UNKNOWN || this == REFUSED; }
    }

    /** A world/dimension epoch is never recycled across sessions. */
    public record Snapshot(long world, int geometry, int far) {}

    /** A frozen view of the canonical physical blocks. A coarse cell may only certify the
     * paths it actually proves. Unresolved cells remain absorbing and incomplete. */
    public interface Terrain {
        int PENDING = -2, REFUSED = -3;
        Snapshot snapshot();
        /** VoxelTransport material (including UNKNOWN), PENDING or REFUSED. */
        int cell(int x, int y, int z);
        /** Roof certificate at a physical endpoint. */
        Visibility sky(int x, int y, int z);
    }

    public LightingEvidence {
        Objects.requireNonNull(visibility);
        if (x > maxX || y > maxY || z > maxZ || (long) maxX - x > 255
            || (long) maxY - y > 255 || (long) maxZ - z > 255 || proof < 0)
            throw new IllegalArgumentException("invalid dependency bounds");
    }

    public boolean touches(DirtyRegions dirty) {
        return dirty.touches(x >> 4, y >> 4, z >> 4, maxX >> 4, roof ? Integer.MAX_VALUE : maxY >> 4, maxZ >> 4);
    }

    public void write(IntBuffer words) {
        int bounds = (maxX - x) | (maxY - y) << 8 | (maxZ - z) << 16 | (roof ? 1 << 24 : 0) | (far ? 1 << 25 : 0);
        words.put(geometryRevision).put(farRevision).put(x).put(y);
        words.put(z).put(bounds).put(visibility.ordinal()).put(proof);
    }

    public static LightingEvidence read(IntBuffer words) {
        int geometry = words.get(), far = words.get(), x = words.get(), y = words.get(), z = words.get();
        int bounds = words.get(), status = words.get(), proof = words.get();
        if ((bounds >>> 26) != 0 || status < 0 || status >= Visibility.values().length)
            throw new IllegalArgumentException("invalid certificate");
        return new LightingEvidence(geometry, far, x, y, z, Math.addExact(x, bounds & 255),
            Math.addExact(y, (bounds >>> 8) & 255), Math.addExact(z, (bounds >>> 16) & 255),
            (bounds & (1 << 24)) != 0, (bounds & (1 << 25)) != 0, Visibility.values()[status], proof);
    }

    /** A clear local result still requires far-height continuation. The query direction
     * belongs to the caller's frame. A certificate alone does not authorize angular reuse. */
    public static LightingEvidence localSun(Terrain terrain, SurfacePatch patch, double dx, double dy, double dz) {
        var trace = new Trace(terrain, patch);
        trace.sky(dx, dy, dz, VoxelTransport.SUN_REACH, true);
        return trace.freeze();
    }

    /** Worker-local recorder. Only the frozen certificate and certified coefficients escape.
     * Reuse the baseline shape, corner-contact, coloured glass and foliage tests at unit scale. */
    static final class Trace implements VoxelTransport.Scene {
        // Exactly representable even at the edge of the signed sixteenth-block coordinate range.
        private static final double OFFSET = 0x1p-24;
        private final Terrain terrain;
        private final SurfacePatch patch;
        private final Ray ray = new Ray();
        private int x = Integer.MAX_VALUE, y = Integer.MAX_VALUE, z = Integer.MAX_VALUE;
        private int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
        private Visibility unresolved, result;
        private boolean roof, far;
        private boolean skyComplete = true;

        boolean skyComplete() { return skyComplete; }

        Trace(Terrain terrain, SurfacePatch patch) {
            this.terrain = Objects.requireNonNull(terrain);
            this.patch = patch;
            cover(patch);
        }

        private void visit(int px, int py, int pz) {
            x = Math.min(x, px);
            y = Math.min(y, py);
            z = Math.min(z, pz);
            maxX = Math.max(maxX, px);
            maxY = Math.max(maxY, py);
            maxZ = Math.max(maxZ, pz);
        }

        private void cover(SurfacePatch face) {
            // Include the support itself and the air side, even at a signed block boundary.
            visit((face.x16() >> 4) - 1, (face.y16() >> 4) - 1, (face.z16() >> 4) - 1);
            visit((face.x16() + (face.nx() != 0 ? 0 : face.width16())) >> 4,
                  (face.y16() + (face.ny() != 0 ? 0 : face.nx() != 0 ? face.width16() : face.height16())) >> 4,
                  (face.z16() + (face.nz() != 0 ? 0 : face.height16())) >> 4);
        }

        @Override public int cell(int x, int y, int z) {
            visit(x, y, z);
            int material = terrain.cell(x, y, z);
            if (material >= 0) return material;
            unresolved = switch (material) {
                case Terrain.REFUSED -> Visibility.REFUSED;
                case Terrain.PENDING -> Visibility.PENDING;
                default -> Visibility.UNKNOWN;
            };
            // A hole inside the domain cannot use the baseline's open-sky exit shortcut.
            return VoxelTransport.BLOCKER;
        }

        @Override public boolean openSky(int x, int y, int z) {
            visit(x, y, z);
            roof = true;
            Visibility status = Objects.requireNonNull(terrain.sky(x, y, z));
            if (status != Visibility.CLEAR && status != Visibility.BLOCKED)
                unresolved = status == Visibility.MIXED ? Visibility.UNKNOWN : status;
            return status == Visibility.CLEAR;
        }

        @Override public List<Emitter> emitters(int x, int y, int z) { return List.of(); }

        private boolean record(boolean clear) {
            Visibility status = unresolved != null ? unresolved : clear ? Visibility.CLEAR : Visibility.BLOCKED;
            unresolved = null;
            if (result == null || status.incomplete() && status.ordinal() > result.ordinal())
                result = status;
            else if (status != result && !result.incomplete()) result = Visibility.MIXED;
            return status == Visibility.CLEAR;
        }

        private double cosine(double dx, double dy, double dz) {
            return patch.nx() * dx + patch.ny() * dy + patch.nz() * dz;
        }

        /** Endpoints are exact surface centers. Exclude only the endpoints, in physical units,
         * so a closed thin wall remains a blocker at every resolution. */
        private boolean segment(double dx, double dy, double dz, double length) {
            double ox = patch.x(), oy = patch.y(), oz = patch.z();
            dx /= length;
            dy /= length;
            dz /= length;
            return record(ray.cast(this, ox + OFFSET * dx, oy + OFFSET * dy, oz + OFFSET * dz,
                dx, dy, dz, length - 2 * OFFSET, false) == VoxelTransport.AIR);
        }

        Rgb gather(SurfacePatch donor, int reach, double share) {
            double dx = donor.x() - patch.x(), dy = donor.y() - patch.y(), dz = donor.z() - patch.z();
            double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (!VoxelTransport.diffuse(donor.material()) || length > reach || cosine(dx, dy, dz) <= 0
                || donor.nx() * dx + donor.ny() * dy + donor.nz() * dz >= 0) {
                record(false);
                return Rgb.BLACK;
            }
            cover(donor);
            if (!segment(dx, dy, dz, length)) return Rgb.BLACK;
            int m = donor.material();
            return new Rgb(share * VoxelTransport.albedo(m, 0) * ray.keptRed,
                           share * VoxelTransport.albedo(m, 1) * ray.keptGreen,
                           share * VoxelTransport.albedo(m, 2) * ray.keptBlue);
        }

        double point(double x, double y, double z, double reach) {
            double dx = x - patch.x(), dy = y - patch.y(), dz = z - patch.z();
            double squared = dx * dx + dy * dy + dz * dz, length = Math.sqrt(squared);
            double weight = SurfaceTransfer.pointWeight(squared, length == 0 ? 0 : cosine(dx, dy, dz) / length, reach);
            return weight > 0 && segment(dx, dy, dz, length) ? weight : 0;
        }

        /** A local Sun exit also requires the separate far-height check. No old source
         * direction or energy is retained in the certificate. */
        boolean sky(double dx, double dy, double dz, int reach, boolean sun) {
            double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (!(length > 0 && Double.isFinite(length))) throw new IllegalArgumentException("direction");
            if (dy <= 0 || cosine(dx, dy, dz) <= 0) return record(false);
            dx /= length;
            dy /= length;
            dz /= length;
            // Move along the ray and debit the offset from its reach. Otherwise an
            // axis-aligned ray samples the block immediately beyond the physical end.
            double ox = patch.x() + dx * OFFSET;
            double oy = patch.y() + dy * OFFSET;
            double oz = patch.z() + dz * OFFSET;
            double end = reach - OFFSET;
            int hit = sun
                ? ray.castSun(this, new VoxelTransport.Sun(dx, dy, dz, 1), ox, oy, oz, end, 1)
                : ray.cast(this, ox, oy, oz, dx, dy, dz, end, true);
            skyComplete &= unresolved == null;
            boolean clear = record(hit == VoxelTransport.SKY);
            far |= sun && clear;
            return clear;
        }

        LightingEvidence freeze() {
            Snapshot snapshot = terrain.snapshot();
            return new LightingEvidence(snapshot.geometry, snapshot.far, x, y, z, maxX, maxY, maxZ, roof, far,
                result == null ? Visibility.CLEAR : result, patch.id().slot());
        }
    }
}
