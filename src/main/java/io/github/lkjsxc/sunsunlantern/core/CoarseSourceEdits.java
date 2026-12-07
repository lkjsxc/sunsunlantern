package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Voxel;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Spectrum;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** The immutable attribution used to remove point light without re-tracing geometry. */
final class CoarseSourceEdits {
    private static final int ENTRY_BYTES = 28;

    record Face(int slot, CoarseField.Member member, CoarseField.Sample group) {
        void index(Map<Voxel, List<Face>> bySource) {
            var sources = new HashSet<>(member.placed().keySet());
            sources.addAll(group.placedFinal().keySet());
            if (member.emission() != 0) sources.add(new Voxel(member.x(), member.y(), member.z()));
            for (var source : sources) bySource.computeIfAbsent(source, ignored -> new ArrayList<>()).add(this);
        }

        short[] without(Set<Voxel> removed, boolean held) {
            var direct = remaining(member.celestialPrimary(), member.primary(), member.placed(), removed, held);
            var first = remaining(group.celestialFirst(), group.firstBounce(), group.placedFirst(), removed, held);
            var last = remaining(add(group.celestialFirst(), group.celestialHigher()),
                add(group.firstBounce(), group.higherBounce()), group.placedFinal(), removed, held);
            var result = new short[12];
            for (int channel = 0; channel < 3; channel++) {
                float higher = Math.max(0, last[channel] - first[channel]);
                result[channel] = Float.floatToFloat16(direct[channel] + first[channel] + higher);
                result[channel + 3] = Float.floatToFloat16(direct[channel]);
                result[channel + 6] = Float.floatToFloat16(first[channel]);
                result[channel + 9] = Float.floatToFloat16(higher);
            }
            return result;
        }

        boolean hidesEmission(Set<Voxel> removed) {
            return member.emission() != 0 && removed.contains(new Voxel(member.x(), member.y(), member.z()));
        }
    }

    static Spectrum add(Spectrum a, Spectrum b) {
        return new Spectrum(a.r() + b.r(), a.g() + b.g(), a.b() + b.b());
    }

    private static float[] remaining(Spectrum sky, Spectrum mixed, Map<Voxel, Spectrum> placed,
                                     Set<Voxel> removed, boolean held) {
        float[] result = held ? new float[]{mixed.r(), mixed.g(), mixed.b()} : new float[]{sky.r(), sky.g(), sky.b()};
        for (var entry : placed.entrySet()) {
            if (removed.contains(entry.getKey()) != held) continue;
            var rgb = entry.getValue();
            float sign = held ? -1 : 1;
            result[0] += sign * rgb.r();
            result[1] += sign * rgb.g();
            result[2] += sign * rgb.b();
        }
        result[0] = Math.max(sky.r(), result[0]);
        result[1] = Math.max(sky.g(), result[1]);
        result[2] = Math.max(sky.b(), result[2]);
        return result;
    }

    record Light(short[] values, boolean hidesEmission) {
        float component(int layer, int channel) {
            return Float.float16ToFloat(values[layer * 3 + channel]);
        }
    }

    static final class Publication {
        private final Set<Voxel> removed = new HashSet<>();
        private final Map<Integer, Light> replacements = new HashMap<>();

        boolean remove(Map<Voxel, List<Face>> bySource, Set<Voxel> sources, boolean held, Consumer<Voxel> affected) {
            var changed = new HashMap<Integer, Face>();
            for (var source : sources) if (removed.add(source))
                for (var face : bySource.getOrDefault(source, List.of())) changed.put(face.slot(), face);
            for (var face : changed.values()) {
                replacements.put(face.slot(), new Light(face.without(removed, held), face.hidesEmission(removed)));
                affected.accept(new Voxel(face.member.x(), face.member.y(), face.member.z()));
            }
            return !changed.isEmpty();
        }

        Light light(int slot) { return replacements.get(slot); }
        boolean isEmpty() { return replacements.isEmpty(); }

        int mask() {
            return isEmpty() ? -1 : Integer.highestOneBit(2 * replacements.size() - 1) * 2 - 1;
        }

        int bytes() { return (mask() + 1) * ENTRY_BYTES; }

        /** Slot + 1, followed by half-float RGB in atlas layer order. Zero is empty. */
        void write(ByteBuffer target) {
            if (isEmpty()) return;
            int mask = mask(), start = target.position(), bytes = bytes();
            var littleEndian = target.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            for (int offset = 0; offset < bytes; offset += ENTRY_BYTES) littleEndian.putInt(start + offset, 0);
            replacements.forEach((slot, light) -> {
                int index = (slot * 0x9e3779b9 >>> 7) & mask;
                int offset = start + index * ENTRY_BYTES;
                while (littleEndian.getInt(offset) != 0) {
                    index = (index + 1) & mask;
                    offset = start + index * ENTRY_BYTES;
                }
                littleEndian.putInt(offset, (slot + 1) | (light.hidesEmission ? Integer.MIN_VALUE : 0));
                for (int channel = 0; channel < light.values.length; channel++)
                    littleEndian.putShort(offset + Integer.BYTES + channel * Short.BYTES, light.values[channel]);
            });
            target.position(start + bytes);
        }
    }
}
