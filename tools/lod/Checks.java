package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import net.minecraft.world.level.block.Blocks;
import static io.github.lkjsxc.sunsunlantern.shadow.LodInput.*;

final class Checks {
    private static void require(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static void fixture() {
        var air = Blocks.AIR.defaultBlockState();
        var rock = Blocks.STONE.defaultBlockState();
        Run[] bridge = {new Run(10, MAX, air), new Run(8, 10, rock), new Run(0, 8, air), new Run(MIN, 0, rock)};
        var blocks = new Run[1024][];
        Arrays.fill(blocks, bridge);
        blocks[1] = new Run[]{bridge[0], bridge[1], new Run(4, 8, air),
            new Run(3, 4, Blocks.TORCH.defaultBlockState()), new Run(0, 3, air), bridge[3]};
        var input = new LodInput();
        var capture = input.capture(-1, -1, blocks);
        var scene = new CoarseScene(1);
        var box = new CoarseScene.Bounds(-1, MIN >> 5, -1, 2, (MAX - MIN) >> 5, 1);
        scene.move(box, 0);
        Flight.install(scene, box, new Pos(-1, -1), capture);
        var s = scene.publish();
        require(s.cell(-16, 2, -16) == VoxelTransport.AIR && !s.openSky(-16, 2, -16), "under bridge");
        require(VoxelTransport.receives(s.cell(-16, 4, -16)) && s.openSky(-16, 5, -16), "bridge deck");
        require(s.cell(0, 5, -16) == VoxelTransport.UNKNOWN && !s.openSky(0, 5, -16), "unknown neighbour");
        var lights = capture.sections().get(-capture.first()).data().sources();
        require(lights.size() == 1 && lights.getFirst().x() == -16 && lights.getFirst().offsetX() == 192
            && lights.getFirst().y() == 1 && lights.getFirst().offsetY() == 212, "subcell light");
        for (Run[] invalid : new Run[][]{null, {}, {bridge[0], bridge[2], bridge[3]},
            {new Run(MIN - 1, MIN, air), bridge[0], bridge[1], bridge[2], bridge[3]},
            {bridge[0], bridge[1], bridge[1], bridge[2], bridge[3]}, {new Run(MIN, MAX, null)}}) {
            blocks[1023] = invalid;
            require(input.capture(-1, -1, blocks) == null, "incomplete child");
        }
        Arrays.fill(blocks, new Run[]{new Run(MIN, MAX, air)});
        var empty = input.capture(-1, -1, blocks);
        require(empty != null && empty.sections().stream().noneMatch(CoarseScene.Image::receivers), "known air");
        System.out.println("fixture,bridge,negative,torch,missing,gap,overlap,air,pass");
    }

    static void inventory(Map<Pos, Patch> patches) {
        var distribution = new java.util.TreeMap<String, Integer>();
        long blockRuns = 0, mergedRuns = 0;
        for (Patch patch : patches.values()) {
            int children = 0;
            for (Run[] column : patch.blocks) if (column != null) {
                children++;
                blockRuns += column.length;
            }
            for (Run[] column : patch.merged) if (column != null) mergedRuns += column.length;
            distribution.merge(children + "/" + patch.mergedColumns, 1, Integer::sum);
        }
        System.out.printf("source,blockRuns=%d,mergedRuns=%d,blockColumns/mergedColumns=%s%n", blockRuns, mergedRuns, distribution);
    }

    private static CoarseField solve(CoarseScene.Snapshot snapshot, Pos pos) {
        var prepared = snapshot.prepare(pos.x(), MIN >> 5, pos.z(), pos.x(), (MAX >> 5) - 1, pos.z());
        var bounds = new CoarseField.Bounds(pos.x() * 16, MIN >> 1, pos.z() * 16, 16, (MAX - MIN) >> 1, 16);
        var field = new CoarseField(prepared, bounds, new VoxelTransport.Sun(.6, .8, 0, 1), Quality.FULL, prepared.level());
        field.advance(Long.MAX_VALUE);
        require(field.complete(), "incomplete field");
        return field;
    }

    static void standalone(Map<Pos, Patch> patches, Flight flight) {
        fixture();
        var input = new LodInput();
        var step = flight.steps().getFirst();
        var scene = new CoarseScene(1);
        scene.move(step.bounds(), 5);
        for (Pos pos : step.entered()) {
            Patch p = patches.get(pos);
            if (p == null) continue;
            var capture = input.capture(pos.x(), pos.z(), p.blocks);
            require(capture != null, "incomplete vanilla run");
            Flight.install(scene, step.bounds(), pos, capture);
        }
        var snapshot = scene.publish();
        Pos sample = step.receivers().stream().filter(patches::containsKey).findFirst().orElseThrow();
        int faces = solve(snapshot, sample).faceCount();
        require(faces > 0, "no vanilla faces");
        System.out.printf("vanilla,patches=%d,sampleX=%d,sampleZ=%d,faces=%d%n", patches.size(), sample.x(), sample.z(), faces);
    }

    private record Face(int x, int y, int z, int normal) {}

    // Compare actual solver outputs on sampled receiver footprints, outside timed capture.
    private static void probes(Flight.Step step, CoarseScene.Snapshot dh, CoarseScene.Snapshot own, Map<Pos, Patch> paired) {
        var positions = step.receivers().stream().filter(paired::containsKey).toList();
        int dhFaces = 0, ownFaces = 0, shared = 0, changed = 0, samples = 0;
        double sum = 0, peak = 0;
        for (int i = 0; i < positions.size(); i += Math.ceilDiv(positions.size(), 24)) {
            var pos = positions.get(i);
            var a = solve(dh, pos);
            var b = solve(own, pos);
            dhFaces += a.faceCount();
            ownFaces += b.faceCount();
            samples++;
            var faces = new HashSet<Face>();
            for (var group : b.snapshot().samples()) for (var face : group.members())
                faces.add(new Face(face.x(), face.y(), face.z(), face.normal()));
            require(faces.size() == b.faceCount(), "distinct face count");
            for (var group : a.snapshot().samples()) for (var face : group.members()) {
                int px = face.x(), py = face.y(), pz = face.z(), normal = face.normal();
                if (!faces.contains(new Face(px, py, pz, normal))) continue;
                var left = a.incident(px, py, pz, normal);
                var right = b.incident(px, py, pz, normal);
                shared++;
                if (!Arrays.equals(left, right)) changed++;
                for (int k = 0; k < left.length; k++) {
                    double delta = Math.abs(left[k] - right[k]);
                    sum += delta;
                    peak = Math.max(peak, delta);
                }
            }
        }
        require(shared > 0 && Double.isFinite(sum), "no finite common solver probes");
        System.out.printf("solve,footprints=%d,dhFaces=%d,ownFaces=%d,shared=%d,changed=%d,meanAbs=%.9f,maxAbs=%.9f%n",
            samples, dhFaces, ownFaces, shared, changed, sum / (9 * shared), peak);
    }

    record Pairing(Map<Pos, Patch> paired, Eligibility<Pos> eligibility) {}

    static Pairing run(Map<Pos, Patch> patches, Map<Pos, Patch> candidates, Flight flight) {
        fixture();
        var paired = new HashMap<Pos, Patch>();
        var acceptedDh = new HashSet<Pos>();
        var completeDh = new HashSet<Pos>();
        var acceptedOwn = new HashSet<Pos>();
        // Candidate admission is exactly the complete-run predicate in LodInput.capture,
        // including candidates with no corresponding DH patch.
        for (var entry : candidates.entrySet())
            if (complete(entry.getValue().blocks)) acceptedOwn.add(entry.getKey());
        var input = new LodInput();
        var step = flight.steps().getFirst();
        var bounds = step.bounds();
        var left = new CoarseScene(1);
        var right = new CoarseScene(1);
        left.move(bounds, 5);
        right.move(bounds, 5);
        int dhFull = 0, dhLights = 0, ownLights = 0, lightDiffs = 0, levelDifferences = 0;
        int tops = 0, equalTops = 0, closeTops = 0;
        long compared = 0, materials = 0, occupancy = 0, sky = 0;
        for (var entry : patches.entrySet()) {
            Pos pos = entry.getKey();
            Patch p = entry.getValue();
            Capture dh = Archive.dh(pos, p);
            Patch child = candidates.get(pos);
            Capture own = child == null ? null : input.capture(pos.x(), pos.z(), child.blocks);
            if (dh != null) {
                dhFull++;
                acceptedDh.add(pos);
                if (complete(p.blocks)) completeDh.add(pos);
            }
            require((own != null) == acceptedOwn.contains(pos), "candidate admission mismatch");
            // Only pair footprints where DH also has complete support for its light list.
            if (dh == null || own == null || !completeDh.contains(pos)) continue;
            paired.put(pos, p);
            if (dh.first() != own.first()) levelDifferences++;
            var leftTops = dh.sections().getFirst().data().tops();
            var rightTops = own.sections().getFirst().data().tops();
            for (int i = 0; i < 256; i++) {
                tops++;
                if (leftTops[i] == rightTops[i]) equalTops++;
                if (Math.abs((long) leftTops[i] - rightTops[i]) <= 1) closeTops++;
            }
            for (int y = Math.max(dh.first(), own.first()); y < MAX >> 5; y++) {
                var a = dh.sections().get(y - dh.first()).data();
                var b = own.sections().get(y - own.first()).data();
                if (!a.sources().equals(b.sources())) {
                    require(patches != candidates, "same-input sources differ at " + pos);
                    lightDiffs++;
                }
                dhLights += a.sources().size();
                ownLights += b.sources().size();
                for (int i = 0; i < 4096; i++) {
                    compared++;
                    if (a.cell(i) != b.cell(i)) materials++;
                    if (VoxelTransport.open(a.cell(i)) != VoxelTransport.open(b.cell(i))) occupancy++;
                    int py = y * 16 + (i >> 8);
                    if ((a.tops()[i & 255] < py) != (b.tops()[i & 255] < py)) sky++;
                }
            }
            if (bounds.containsColumn(pos.x(), pos.z(), 0)) {
                Flight.install(left, bounds, pos, dh);
                Flight.install(right, bounds, pos, own);
            }
        }
        System.out.printf("inventory,patches=%d,dh=%d,paired=%d,firstDiff=%d,dhLights=%d,ownLights=%d,lightSectionDiff=%d%n",
            patches.size(), dhFull, paired.size(), levelDifferences, dhLights, ownLights, lightDiffs);
        System.out.printf("cells,total=%d,materialDiff=%d,openDiff=%d,skyDiff=%d,tops=%d,equalTops=%d,withinOneCell=%d%n",
            compared, materials, occupancy, sky, tops, equalTops, closeTops);
        probes(step, left.publish(), right.publish(), paired);
        return new Pairing(paired, new Eligibility<>(acceptedDh, acceptedOwn, completeDh));
    }
}
