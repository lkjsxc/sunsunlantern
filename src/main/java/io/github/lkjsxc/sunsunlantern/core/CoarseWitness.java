package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Spectrum;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** CPU decoding of selected uploaded coarse faces. This is neither GPU readback nor material shading. */
public final class CoarseWitness {
    private CoarseWitness() {}

    public record Point(int x, int y, int z, int normal) {
        public Point {
            if (normal < 0 || normal >= 6) throw new IllegalArgumentException("coarse witness normal must be 0..5");
        }

        public double distance(double eyeX, double eyeY, double eyeZ) {
            double dx = Math.abs(x + .5 + .5 * VoxelTransport.DX[normal] - eyeX);
            double dy = Math.abs(y + .5 + .5 * VoxelTransport.DY[normal] - eyeY);
            double dz = Math.abs(z + .5 + .5 * VoxelTransport.DZ[normal] - eyeZ);
            return Math.max(dx, Math.max(dy, dz));
        }
    }

    public record Rgb(double r, double g, double b) {
        static Rgb of(Spectrum value) { return new Rgb(value.r(), value.g(), value.b()); }
        static Rgb mix(Rgb a, Rgb b, double weight) {
            return new Rgb(a.r * (1 - weight) + b.r * weight,
                a.g * (1 - weight) + b.g * weight, a.b * (1 - weight) + b.b * weight);
        }
    }

    /** Emitter is a signed residual: it includes primary's floating-point rounding.
     * Incident is the full-float sum before half-float encoding; gpuIncident decodes the upload. */
    public record Light(Rgb sun, Rgb sky, Rgb emitter, Rgb firstBounce, Rgb higherBounce,
                        Rgb incident, Rgb emission, Rgb gpuIncident,
                        double skyVisibility, double skyClass, double sunlit, Light celestial) {
        public boolean positive() {
            return incident.r > 0 || incident.g > 0 || incident.b > 0
                || emission.r > 0 || emission.g > 0 || emission.b > 0;
        }

        Light sourceEdited(CoarseSourceEdits.Light edited) {
            var direct = unpack(edited, 1);
            var total = unpack(edited, 0);
            var point = new Rgb(direct.r - sun.r - sky.r, direct.g - sun.g - sky.g, direct.b - sun.b - sky.b);
            return new Light(sun, sky, point, unpack(edited, 2), unpack(edited, 3), total,
                edited.hidesEmission() ? new Rgb(0, 0, 0) : emission, total, skyVisibility, skyClass, sunlit, celestial);
        }

        private static Rgb unpack(CoarseSourceEdits.Light light, int layer) {
            return new Rgb(light.component(layer, 0), light.component(layer, 1), light.component(layer, 2));
        }

        static Light mix(Light a, Light b, double t) {
            return new Light(Rgb.mix(a.sun, b.sun, t), Rgb.mix(a.sky, b.sky, t),
                Rgb.mix(a.emitter, b.emitter, t), Rgb.mix(a.firstBounce, b.firstBounce, t),
                Rgb.mix(a.higherBounce, b.higherBounce, t), Rgb.mix(a.incident, b.incident, t),
                Rgb.mix(a.emission, b.emission, t), Rgb.mix(a.gpuIncident, b.gpuIncident, t),
                a.skyVisibility * (1 - t) + b.skyVisibility * t,
                a.skyClass * (1 - t) + b.skyClass * t, a.sunlit * (1 - t) + b.sunlit * t, null);
        }
    }

    public enum State { UNKNOWN, PENDING, CELESTIAL, RETAINED, BLENDING, SOLVED }
    public record Value(State state, Light light) {}

    /** Matches shader completion selection. In particular, solved black is never a missing value. */
    public static Value displayed(Light current, Light previous, boolean known, float weight) {
        if (!Float.isFinite(weight)) throw new IllegalArgumentException("invalid coarse transition weight");
        float t = Math.clamp(weight, 0, 1);
        if (current == null) {
            return previous == null ? new Value(known ? State.PENDING : State.UNKNOWN, null)
                : new Value(State.RETAINED, previous);
        }
        if (previous == null || t == 1) return new Value(State.SOLVED, current);
        if (t == 0) return new Value(State.RETAINED, previous);
        return new Value(State.BLENDING, Light.mix(previous, current, t));
    }

    /** A tiny primitive index avoids allocating one temporary key per world face during trace selection. */
    public static final class Selection {
        private final List<Point> points;
        private final int[] heads, next;
        public Selection(List<Point> points) {
            this.points = List.copyOf(points);
            int capacity = 1;
            while (capacity < (long) points.size() * 2) capacity = Math.multiplyExact(capacity, 2);
            heads = new int[capacity];
            next = new int[points.size()];
            Arrays.fill(heads, -1);
            for (int i = 0; i < points.size(); i++) {
                Point p = points.get(i);
                int slot = CoarseAtlas.hash(p.x, p.y, p.z, p.normal) & (capacity - 1);
                next[i] = heads[slot];
                heads[slot] = i;
            }
        }

        public List<Point> points() { return points; }

        /** Copies only selected full-float components and decoded upload values. No snapshot references survive. */
        public List<Light> capture(CoarseField.Snapshot snapshot, CoarseAtlas atlas) {
            var values = new Light[points.size()];
            if (!points.isEmpty() && snapshot != null && atlas != null) {
                var sun = snapshot.sun();
                for (var group : snapshot.samples()) for (var member : group.members()) {
                    int head = CoarseAtlas.hash(member.x(), member.y(), member.z(), member.normal()) & (heads.length - 1);
                    Light light = null;
                    for (int index = heads[head]; index >= 0; index = next[index]) {
                        var point = points.get(index);
                        if (point.x != member.x() || point.y != member.y() || point.z != member.z()
                            || point.normal != member.normal()) continue;
                        if (light == null) {
                            int slot = atlas.slot(point.x, point.y, point.z, point.normal);
                            if (slot < 0 || atlas.component(slot, 0, 3) < 1) break;
                            double cosine = VoxelTransport.DX[point.normal] * sun.x()
                                + VoxelTransport.DY[point.normal] * sun.y() + VoxelTransport.DZ[point.normal] * sun.z();
                            // Preserve Primary.begin's cast and multiplication order.
                            float solar = member.sunlit() ? (float) cosine * sun.power() : 0;
                            float sky = sun.skyPower() * member.skyVisibility();
                            var direct = new Rgb(solar * sun.red(), solar * sun.green(), solar * sun.blue());
                            var diffuse = new Rgb(sky * sun.skyRed(), sky * sun.skyGreen(), sky * sun.skyBlue());
                            var primary = member.primary();
                            var residual = new Rgb(primary.r() - direct.r - diffuse.r,
                                primary.g() - direct.g - diffuse.g, primary.b() - direct.b - diffuse.b);
                            var first = group.firstBounce();
                            var higher = group.higherBounce();
                            var total = new Rgb(primary.r() + first.r() + higher.r(),
                                primary.g() + first.g() + higher.g(), primary.b() + first.b() + higher.b());
                            var encoded = new Rgb(atlas.component(slot, 0, 0),
                                atlas.component(slot, 0, 1), atlas.component(slot, 0, 2));
                            var celestialPrimary = member.celestialPrimary();
                            var celestialFirst = group.celestialFirst();
                            var celestialHigher = group.celestialHigher();
                            var celestialIncident = new Rgb(
                                celestialPrimary.r() + celestialFirst.r() + celestialHigher.r(),
                                celestialPrimary.g() + celestialFirst.g() + celestialHigher.g(),
                                celestialPrimary.b() + celestialFirst.b() + celestialHigher.b());
                            var celestialEncoded = new Rgb(atlas.component(slot, 1, 3),
                                atlas.component(slot, 2, 3), atlas.component(slot, 3, 3));
                            var black = new Rgb(0, 0, 0);
                            var celestial = new Light(direct, diffuse, black, Rgb.of(celestialFirst),
                                Rgb.of(celestialHigher), celestialIncident, black, celestialEncoded,
                                member.skyVisibility(), member.skyClass(), member.sunlit() ? 1 : 0, null);
                            light = new Light(direct, diffuse, residual, Rgb.of(first), Rgb.of(higher),
                                total, Rgb.of(member.emitted()), encoded, member.skyVisibility(),
                                member.skyClass(), member.sunlit() ? 1 : 0, celestial);
                        }
                        values[index] = light;
                    }
                }
            }
            // Null entries mean unavailable, so List.copyOf cannot represent this result.
            return Collections.unmodifiableList(new ArrayList<>(Arrays.asList(values)));
        }
    }
}
