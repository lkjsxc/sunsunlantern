package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Column;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions.Section;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Coarse receiver-section dependencies. The wrapper observes the same original
 * voxel reads as transport, including conservative ray contacts and sky heights.
 * Collapsing faces to sections can revoke extra faces, never omit a dependency. */
public final class CoarseDependencies implements Scene {
    private static final class Reads {
        final Set<Section> sections = new HashSet<>(), donors = new HashSet<>();
        final Set<Column> sky = new HashSet<>();
    }
    private record Frozen(Set<Section> sections, Set<Column> sky, Set<Section> donors) {}

    private Scene source;
    private final Map<Section, Reads> receivers = new HashMap<>(), primary = new HashMap<>();
    private boolean primaryMode;
    private Reads active;
    private Section target, lastSection;
    private Column lastSky;

    CoarseDependencies(Scene source) { this.source = source; }

    void source(Scene next) {
        source = next;
        // Topology is reusable, but a new Sun/held source has new primary rays.
        // Old endpoints retain their frozen copies; history does not grow here.
        primary.clear(); primaryMode = false;
        active = null; target = lastSection = null; lastSky = null;
    }

    void primary() {
        if (primaryMode) return;
        primaryMode = true; active = null; target = lastSection = null; lastSky = null;
    }

    void receiver(int x, int y, int z) {
        int sx = x >> 4, sy = y >> 4, sz = z >> 4;
        if (target != null && target.x() == sx && target.y() == sy && target.z() == sz) return;
        target = new Section(sx, sy, sz);
        active = (primaryMode ? primary : receivers).computeIfAbsent(target, ignored -> new Reads());
        active.sections.add(target);
        lastSection = null; lastSky = null;
    }

    private void section(int sx, int sy, int sz) {
        if (active == null) return;
        if (lastSection != null && lastSection.x() == sx && lastSection.y() == sy && lastSection.z() == sz) return;
        lastSection = new Section(sx, sy, sz);
        active.sections.add(lastSection);
    }

    @Override public int cell(int x, int y, int z) {
        section(x >> 4, y >> 4, z >> 4);
        return source.cell(x, y, z);
    }
    @Override public boolean openSky(int x, int y, int z) {
        if (active != null) {
            int sx = x >> 4, sz = z >> 4;
            if (lastSky == null || lastSky.x() != sx || lastSky.z() != sz) {
                lastSky = new Column(sx, sz);
                active.sky.add(lastSky);
            }
        }
        return source.openSky(x, y, z);
    }
    @Override public List<Emitter> emitters(int x, int y, int z) {
        // CoarseScene indexes emitters from the 3x3x3 neighboring sections.
        // Record the empty bins too, so a changed source list is observable.
        for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++)
            section((x >> 4) + dx, (y >> 4) + dy, (z >> 4) + dz);
        return source.emitters(x, y, z);
    }
    @Override public int emission(int x, int y, int z) {
        section(x >> 4, y >> 4, z >> 4);
        return source.emission(x, y, z);
    }
    @Override public List<HeldLight> heldLights() { return source.heldLights(); }

    void held(List<HeldLight> lights, double x, double y, double z) {
        for (var light : lights) {
            double dx = light.x() - x, dy = light.y() - y, dz = light.z() - z;
            if (dx * dx + dy * dy + dz * dz < light.reach() * light.reach())
                section((int) Math.floor(light.x()) >> 4, (int) Math.floor(light.y()) >> 4,
                    (int) Math.floor(light.z()) >> 4);
        }
    }

    void donor(int x, int y, int z) {
        if (active != null) active.donors.add(new Section(x >> 4, y >> 4, z >> 4));
    }

    Snapshot snapshot(int sweeps) {
        var frozen = new HashMap<Section, Frozen>();
        receivers.forEach((section, reads) -> {
            var sourceReads = primary.get(section);
            var sections = new HashSet<>(reads.sections); var sky = new HashSet<>(reads.sky);
            if (sourceReads != null) { sections.addAll(sourceReads.sections); sky.addAll(sourceReads.sky); }
            frozen.put(section, new Frozen(Set.copyOf(sections), Set.copyOf(sky), Set.copyOf(reads.donors)));
        });
        return new Snapshot(Map.copyOf(frozen), sweeps);
    }

    long approximateBytes() {
        long bytes = 128;
        for (var reads : receivers.values())
            bytes += 192L + 48L * (reads.sections.size() + reads.sky.size() + reads.donors.size());
        for (var reads : primary.values())
            bytes += 192L + 48L * (reads.sections.size() + reads.sky.size());
        return bytes;
    }

    /** Immutable evidence for one completed endpoint. */
    public static final class Snapshot {
        private final Map<Section, Frozen> receivers;
        private final int sweeps;
        private Snapshot(Map<Section, Frozen> receivers, int sweeps) {
            this.receivers = receivers; this.sweeps = sweeps;
        }
        private Set<Section> affected(DirtyRegions dirty) {
            var affected = new HashSet<Section>();
            if (dirty.isEmpty()) return affected;
            if (dirty.everything()) { affected.addAll(receivers.keySet()); return affected; }
            receivers.forEach((receiver, reads) -> {
                boolean hit = reads.sections.stream().anyMatch(s -> dirty.sections().contains(s)
                    || dirty.columns().contains(new Column(s.x(), s.z())));
                if (!hit) hit = reads.sky.stream().anyMatch(dirty.columns()::contains);
                if (hit) affected.add(receiver);
            });
            // One synchronous expansion per Jacobi order. A section can contain
            // several groups; this deliberately overestimates their connectivity.
            for (int order = 0; order < sweeps; order++) {
                var prior = Set.copyOf(affected);
                receivers.forEach((receiver, reads) -> {
                    if (!prior.contains(receiver) && reads.donors.stream().anyMatch(prior::contains))
                        affected.add(receiver);
                });
                if (affected.size() == prior.size()) break;
            }
            return affected;
        }
        public Coverage coverage() { return new Coverage(this); }
        public long approximateBytes() {
            long bytes = 64;
            for (var reads : receivers.values())
                bytes += 128L + 40L * (reads.sections.size() + reads.sky.size() + reads.donors.size());
            return bytes;
        }
    }

    /** Render-thread validity belongs to an endpoint, not to its current/previous
     * role. It moves with that endpoint across publication and is never reset by
     * capture churn. A replacement starts with its own fresh coverage. */
    public static final class Coverage {
        private final Snapshot dependencies;
        private final Set<Section> revoked = new HashSet<>();
        private Coverage(Snapshot dependencies) { this.dependencies = dependencies; }
        public boolean revoke(DirtyRegions dirty) { return revoked.addAll(dependencies.affected(dirty)); }
        public boolean valid(int sx, int sy, int sz) { return !revoked.contains(new Section(sx, sy, sz)); }
        public long approximateBytes() { return dependencies.approximateBytes() + 48L * revoked.size(); }
    }

    /** Removing a held source must also revoke its older displayed positions.
     * Without hand identity either retained source may be the removed item. */
    public static DirtyRegions heldRemoval(List<HeldLight> before, List<HeldLight> after,
                                           List<HeldLight> current, List<HeldLight> previous) {
        var dirty = DirtyRegions.empty();
        if (before.size() <= after.size()) return dirty;
        for (var lights : List.of(before, current, previous)) for (var light : lights)
            dirty.block((int) Math.floor(light.x()), (int) Math.floor(light.y()), (int) Math.floor(light.z()));
        return dirty;
    }

    /** R8 word: known=1, current revoked=2, previous revoked=4. Unknown sections
     * cannot expose a retained endpoint outside the currently addressable capture. */
    public static void mask(byte[] known, int x, int y, int z, int width, int height, int depth,
                            Coverage current, Coverage previous) {
        if (known.length != width * height * depth) throw new IllegalArgumentException("wrong coarse mask size");
        for (int dy = 0; dy < height; dy++) for (int dz = 0; dz < depth; dz++) for (int dx = 0; dx < width; dx++) {
            int at = dx + width * (dz + depth * dy);
            if (known[at] == 0) continue;
            int sx = x + dx, sy = y + dy, sz = z + dz;
            known[at] = (byte) (1 | (current != null && !current.valid(sx, sy, sz) ? 2 : 0)
                | (previous != null && !previous.valid(sx, sy, sz) ? 4 : 0));
        }
    }
}
