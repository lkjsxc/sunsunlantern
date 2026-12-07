package io.github.lkjsxc.sunsunlantern.core;

/** Guarantees for a single borrowed far-terrain stage. */
public final class FarOptics {
    public static final int FAR_COLOR = 1, FAR_DEPTH = 2, FAR_WATER_MASK = 4, FAR_WATER_SURFACE = 8,
        OPAQUE_SNAPSHOT = 16, COMPOSITE_ORDER = 32, FOG_REPLACEMENT = 64, FINAL_DEPTH = 128;
    public static final int HAZE = FAR_COLOR | FAR_DEPTH | COMPOSITE_ORDER | FOG_REPLACEMENT;
    public static final int WATER = FAR_COLOR | FAR_DEPTH | COMPOSITE_ORDER
        | FAR_WATER_MASK | FAR_WATER_SURFACE | OPAQUE_SNAPSHOT;

    /** Same optical contract in both enabled tiers; tier selects only solver detail. */
    public enum DiffuseTier { OFF, FAST, FULL }

    public static DiffuseTier tier(boolean enabled, boolean full) {
        return !enabled ? DiffuseTier.OFF : full ? DiffuseTier.FULL : DiffuseTier.FAST;
    }

    public static final float EDGE_BLOCKS = 3, FULL_RADIUS = 0.25f, FAR_RADIUS = 0.5f;

    private static double smooth(double start, double end, double value) {
        double t = Math.clamp((value - start) / (end - start), 0, 1);
        return t*t*(3-2*t);
    }

    public static double coverage(int size, double edge, double radius) {
        return smooth(0, EDGE_BLOCKS, edge) * (1 - smooth(size * FULL_RADIUS, size * FAR_RADIUS, radius));
    }


    /** A frozen draw's two world-space collars. Equal endpoints keep exact coverage. */
    public record CollarFrame(VoxelTransport.Domain before, VoxelTransport.Domain after, float progress) {
        public CollarFrame {
            if (before == null || after == null || before.size() != after.size()
                || !Float.isFinite(progress) || progress < 0 || progress > 1) {
                throw new IllegalArgumentException("invalid domain collar");
            }
        }

        public double coverage(double x, double y, double z) {
            double a = collar(before, x, y, z);
            if (progress == 0 || before.equals(after)) return a;
            double b = collar(after, x, y, z);
            if (a == b || progress == 1) return b;
            return a + (b - a) * progress;
        }
    }

    public static double collar(VoxelTransport.Domain domain, double x, double y, double z) {
        double lx = x - domain.x(), ly = y - domain.y(), lz = z - domain.z(), size = domain.size();
        double edge = Math.min(Math.min(lx, size - lx),
            Math.min(Math.min(ly, size - ly), Math.min(lz, size - lz)));
        return smooth(0, EDGE_BLOCKS, edge);
    }

    public static double cameraCoverage(int size, double radius) {
        return 1 - smooth(size * FULL_RADIUS, size * FAR_RADIUS, radius);
    }

    /**
     * A move holds the displayed world collar until a complete ticket releases it.
     * A second move queues its latest completed target instead of restarting an
     * active blend. This bounds history at two domains without a discontinuity
     * from approximating an interrupted mixture by one of its endpoints.
     */
    public static final class Collar {
        private VoxelTransport.Domain requested, stable, target, completed;
        private double started;
        private float progress;

        public void domain(VoxelTransport.Domain next, boolean reset, double clock) {
            if (next == null) throw new IllegalArgumentException("missing domain");
            frame(clock);
            if (reset || stable == null) {
                requested = stable = next;
                target = completed = null;
                progress = 0;
            } else if (!next.equals(requested)) {
                requested = next;
                completed = null;
            }
        }

        /** A newer ticket supersedes a queued completion, but never a blend
         * which was already released against completed data. */
        public void pending(VoxelTransport.Domain domain) {
            if (domain.equals(requested)) completed = null;
        }

        public void complete(VoxelTransport.Domain domain, double clock) {
            frame(clock);
            if (!domain.equals(requested)) return;
            completed = domain;
            start(clock);
        }

        public void frame(double clock) {
            if (target != null) {
                progress = (float) Math.clamp(clock - started, 0, 1);
                if (progress == 1) {
                    stable = target;
                    target = null;
                    progress = 0;
                }
            }
            start(clock);
        }

        private void start(double clock) {
            if (target == null && completed != null && completed.equals(requested) && !completed.equals(stable)) {
                target = completed;
                started = clock;
                progress = 0;
            }
        }

        public CollarFrame snapshot() {
            return stable == null ? null : new CollarFrame(stable, target == null ? stable : target, progress);
        }
    }

    public enum Alpha { UNKNOWN, STRAIGHT, PREMULTIPLIED }
    public enum DepthRange {
        ZERO_TO_ONE(1, 0), MINUS_ONE_TO_ONE(2, -1);
        public final float scale, bias;

        DepthRange(float scale, float bias) {
            this.scale = scale;
            this.bias = bias;
        }
    }

    public static boolean has(int available, int required) {
        return (available & required) == required;
    }

    public static boolean canHaze(int caps, Alpha alpha, boolean hasVolume) {
        return hasVolume && (alpha == Alpha.STRAIGHT || alpha == Alpha.PREMULTIPLIED) && has(caps, HAZE);
    }

    private FarOptics() {}
}
