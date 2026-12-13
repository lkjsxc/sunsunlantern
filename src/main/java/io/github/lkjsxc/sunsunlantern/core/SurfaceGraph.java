package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Snapshot;
import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Terrain;
import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Trace;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch.State;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** An immutable CPU reference partition. Only complete rows are published. All source-dependent
 * quantities belong to a separate frame. Slot numbers can be sparse and have no spatial meaning. */
public final class SurfaceGraph {
    /** The publisher assigns a fresh monotonic graph number for every changed partition or edge set. */
    public record Root(Snapshot terrain, long graph) {}
    public record FrameId(Root root, long sources, long frame) {}
    public record Row(SurfacePatch patch, List<SurfaceTransfer> edges, double sky,
                      boolean primaryComplete, LightingEvidence evidence) {
        public Row { edges = List.copyOf(edges); }
    }
    public record Primary(Rgb incident, boolean complete) {
        public Primary { Objects.requireNonNull(incident); }
    }
    public record Frame(FrameId id, Map<TransferReference, Primary> primary) {
        public Frame { primary = Map.copyOf(primary); }
    }
    public record Point(TransferReference id, double x, double y, double z, Rgb power, double reach) {
        public Point {
            Objects.requireNonNull(id);
            Objects.requireNonNull(power);
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || !(reach > 0 && reach <= VoxelTransport.MAX_HELD_REACH))
                throw new IllegalArgumentException("point source");
        }
    }

    private final Root root;
    private final Quality quality;
    private final Terrain terrain;
    private final List<Row> rows;
    private final Map<TransferReference, Integer> indices;
    private final Map<Bin, List<SurfacePatch>> owners;
    private record Bin(int normal, int plane16, int uSection, int vSection) {}

    private SurfaceGraph(long generation, Quality quality, Terrain terrain, List<Row> rows) {
        this.root = new Root(terrain.snapshot(), generation);
        this.quality = quality;
        this.terrain = terrain;
        this.rows = List.copyOf(rows);
        indices = new HashMap<>();
        owners = new HashMap<>();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            var face = row.patch;
            indices.put(face.id(), i);
            // Index physical support independently of the LOD or local port label.
            for (int u = face.u() >> 8; u <= (face.endU() - 1) >> 8; u++) {
                for (int v = face.v() >> 8; v <= (face.endV() - 1) >> 8; v++) {
                    var bin = new Bin(face.normal(), face.plane(), u, v);
                    var group = owners.computeIfAbsent(bin, key -> new ArrayList<>());
                    for (var other : group) {
                        if (face.overlaps(other)) throw new IllegalArgumentException("two active surface owners");
                    }
                    group.add(face);
                }
            }
            Rgb total = Rgb.BLACK;
            for (var edge : row.edges) total = total.plus(edge.coefficient());
            if (total.max() > 0.9) throw new IllegalArgumentException("encoded row exceeds diffuse bound");
        }
    }

    public Root root() { return root; }
    public Quality quality() { return quality; }
    public List<Row> rows() { return rows; }

    int index(TransferReference id) {
        Integer index = indices.get(id);
        if (index == null) throw new IllegalArgumentException("missing or retired patch " + id);
        return index;
    }

    /** Half-open hit ownership, in the same plane and tangent coordinates as SurfacePatch.
     * A null miss is unavailable, distinct from a valid receiver with zero incident light. */
    public TransferReference owner(int normal, int plane16, int u16, int v16) {
        var bin = new Bin(normal, plane16, u16 >> 8, v16 >> 8);
        for (var face : owners.getOrDefault(bin, List.of())) {
            if (u16 >= face.u() && u16 < face.endU() && v16 >= face.v() && v16 < face.endV()) return face.id();
        }
        return null;
    }

    /** Freeze current direct inputs. Supply one explicit value per receiver, excluding diffuse
     * sky and the point sources listed here. A missing entry is never interpreted as black. */
    public Frame frame(FrameId id, Map<TransferReference, Primary> direct, Rgb sky, List<Point> lights) {
        if (!root.equals(id.root) || !direct.keySet().equals(indices.keySet()))
            throw new IllegalArgumentException("stale root or incomplete primary");
        var sources = new HashSet<Integer>();
        for (var light : lights) {
            if (!sources.add(light.id.slot())) throw new IllegalArgumentException("duplicate source slot");
        }
        var result = new HashMap<TransferReference, Primary>();
        for (var row : rows) {
            var patch = row.patch;
            var input = direct.get(patch.id());
            Rgb value = input.incident.plus(sky.times(row.sky));
            boolean complete = input.complete && row.primaryComplete;
            if (!lights.isEmpty()) {
                var trace = new Trace(terrain, patch);
                for (var light : lights) {
                    double weight = trace.point(light.x, light.y, light.z, light.reach);
                    value = value.plus(light.power.times(weight));
                }
                complete &= !trace.freeze().visibility().incomplete();
            }
            result.put(patch.id(), new Primary(value, complete));
        }
        return new Frame(id, result);
    }

    /** Apply a complete delta before consuming the edited root. When the delta is uncertain,
     * pass DirtyRegions.all(). Keep fresh direct contributions while uncertified sky/edges are absent. */
    public SurfaceGraph edited(long generation, Terrain next, DirtyRegions changes) {
        Snapshot snapshot = next.snapshot();
        if (snapshot.world() != root.terrain.world() || generation <= root.graph)
            throw new IllegalArgumentException("wrong world or obsolete graph");
        var changed = new ArrayList<Row>();
        for (var row : rows) {
            var e = row.evidence;
            boolean revoked = e.touches(changes) || e.far() && e.farRevision() != snapshot.far();
            var proof = new LightingEvidence(snapshot.geometry(), snapshot.far(), e.x(), e.y(), e.z(),
                e.maxX(), e.maxY(), e.maxZ(), e.roof(), e.far(),
                revoked ? LightingEvidence.Visibility.UNKNOWN : e.visibility(), e.proof());
            changed.add(revoked ? new Row(row.patch.withState(State.REVOKED), List.of(), 0, false, proof)
                                : new Row(row.patch, row.edges, row.sky, row.primaryComplete, proof));
        }
        return new SurfaceGraph(generation, quality, next, changed);
    }

    /** Builds a deterministic center-sampled fixture from admitted patches and quadrature shares.
     * Unassigned shares represent absorption. A pending quadrature must be declared on the patch. */
    public static final class Builder {
        private final Terrain terrain;
        private final Quality quality;
        private final Map<TransferReference, Pending> rows = new LinkedHashMap<>();

        private static final class Pending {
            final SurfacePatch patch;
            final Trace trace;
            final List<SurfaceTransfer> edges = new ArrayList<>();
            double shares, skyShares, sky;

            Pending(Terrain terrain, SurfacePatch patch) {
                this.patch = patch;
                trace = new Trace(terrain, patch);
            }
        }

        public Builder(Terrain terrain, Quality quality, List<SurfacePatch> patches) {
            this.terrain = Objects.requireNonNull(terrain);
            this.quality = Objects.requireNonNull(quality);
            var slots = new HashSet<Integer>();
            for (var patch : patches) {
                if (!slots.add(patch.id().slot())) throw new IllegalArgumentException("duplicate slot");
                rows.put(patch.id(), new Pending(terrain, patch));
            }
        }

        private Pending require(TransferReference id) {
            var row = rows.get(id);
            if (row == null) throw new IllegalArgumentException("unresolved slot or generation " + id);
            return row;
        }

        private static double add(double sum, double share) {
            if (!(share >= 0 && sum + share <= 1 + 1e-12)) throw new IllegalArgumentException("quadrature mass");
            return sum + share;
        }

        public Builder gather(TransferReference receiver, TransferReference donor, double share) {
            var row = require(receiver);
            var source = require(donor).patch;
            if (source.state() == State.REVOKED) throw new IllegalArgumentException("revoked donor");
            row.shares = add(row.shares, share);
            Rgb t = row.trace.gather(source, quality.transportReach(), share);
            var edge = new SurfaceTransfer(donor, t, 0);
            if (edge.coefficient().max() > 0) row.edges.add(edge);
            return this;
        }

        public Builder sky(TransferReference receiver, double dx, double dy, double dz, double share) {
            var row = require(receiver);
            row.skyShares = add(row.skyShares, share);
            if (row.trace.sky(dx, dy, dz, quality.transportReach(), false)) row.sky += share;
            return this;
        }

        public SurfaceGraph build(long generation) {
            var result = new ArrayList<Row>();
            for (var row : rows.values()) {
                var patch = row.patch;
                var evidence = row.trace.freeze();
                boolean primaryComplete = row.trace.skyComplete()
                    && patch.state() != State.UNKNOWN_INPUT && patch.state() != State.REVOKED;
                if (evidence.visibility().incomplete() && patch.state() != State.REVOKED) {
                    patch = patch.withState(evidence.visibility() == LightingEvidence.Visibility.PENDING
                        ? State.TOPOLOGY_PENDING : State.UNKNOWN_INPUT);
                }
                boolean revoked = patch.state() == State.REVOKED;
                boolean primaryOnly = patch.state() == State.PRIMARY_ONLY;
                result.add(new Row(patch, revoked || primaryOnly ? List.of() : row.edges,
                    revoked ? 0 : row.sky, primaryComplete, evidence));
            }
            return new SurfaceGraph(generation, quality, terrain, result);
        }
    }
}
