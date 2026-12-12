package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.CoarseTileDirectory;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static io.github.lkjsxc.sunsunlantern.shadow.LodInput.*;

/** Replay the requested footprints, independently of worker scheduling and game frame rate. */
record Flight(int distance, List<Step> steps, int poses) {
    record Step(int tick, int ticks, int flying, CoarseScene.Bounds bounds, CoarseScene.Hole hole,
                List<Pos> entered, List<Pos> receivers) {}
    private record Pose(int tick, int x, int z) {}

    static Flight read(Path file, int distance) throws IOException {
        var poses = new ArrayList<Pose>();
        int start = -1, end = -1, stop = -1;
        for (String line : Files.readAllLines(file)) {
            String[] row = line.split("\\s+");
            int tick = Integer.parseInt(row[0]);
            if (row[1].equals("stop")) stop = tick;
            if (row[1].equals("mark") && row[2].equals("fly-pace-start")) start = tick;
            if (row[1].equals("mark") && row[2].equals("fly-pace-end")) end = tick;
            if (row[1].equals("command") && row[2].equals("tp") && row[3].equals("@s")) {
                poses.add(new Pose(tick, (int) Math.floor(Double.parseDouble(row[4])), (int) Math.floor(Double.parseDouble(row[6]))));
            }
        }
        if (poses.isEmpty() || start < 0 || end <= start || stop <= end) throw new IOException("Expected the fly plan");
        double unit = 12 * 16, base = 2; // MEDIUM in DH 3.3.4, also used for the vanilla control.
        int nearest = DhLevelArchive.nearest(1, unit, base);
        int reach = DhLevelArchive.reach(1, unit, base, distance * 16);
        int radius = Math.ceilDiv(reach, 32) + CoarseTileDirectory.SECTIONS - 1;
        var steps = new ArrayList<Step>();
        CoarseScene.Bounds prior = null;
        for (int i = 0; i < poses.size(); i++) {
            Pose p = poses.get(i);
            int next = i + 1 < poses.size() ? poses.get(i + 1).tick : stop;
            int moving = Math.max(0, Math.min(next, end) - Math.max(p.tick, start));
            if (next <= p.tick) throw new IOException("Non-increasing fly plan");
            var bounds = new CoarseScene.Bounds((p.x >> 5) - radius, MIN >> 5, (p.z >> 5) - radius,
                2 * radius + 1, (MAX - MIN) >> 5, 2 * radius + 1, 0, radius + 1);
            // With RD32 and MEDIUM, the L0 radius is 32 + 1 client margin + 1 archive ring.
            var hole = CoarseScene.levelHole(1, p.x, p.z, nearest, new int[]{(p.x >> 4) - 34, (p.z >> 4) - 34, 69, 69});
            if (bounds.equals(prior) && java.util.Objects.equals(hole, steps.getLast().hole)) {
                var last = steps.removeLast();
                steps.add(new Step(last.tick, last.ticks + next - p.tick, last.flying + moving, bounds, hole, last.entered, last.receivers));
                continue;
            }
            var entered = new ArrayList<Pos>();
            var receivers = new ArrayList<Pos>();
            for (int z = bounds.z(); z < bounds.z() + bounds.depth(); z++)
                for (int x = bounds.x(); x < bounds.x() + bounds.width(); x++) {
                    var pos = new Pos(x, z);
                    if (prior == null || !prior.containsColumn(x, z, 0)) entered.add(pos);
                    if (bounds.receiverColumn(x, z) && (hole == null || !hole.contains(x, z))) receivers.add(pos);
                }
            steps.add(new Step(p.tick, next - p.tick, moving, bounds, hole, entered, receivers));
            prior = bounds;
        }
        return new Flight(distance, steps, poses.size());
    }

    static void install(CoarseScene scene, CoarseScene.Bounds bounds, Pos pos, Capture capture) {
        int column = pos.x() - bounds.x() + (pos.z() - bounds.z()) * bounds.width();
        int y = capture.first();
        for (var image : capture.sections()) {
            scene.set(column, y++, new CoarseScene.Image(image.data(), image.receivers(), true));
        }
    }

    // The uppermost cell must be known on a captured footprint, even if it is certified air.
    static int known(Step step, Map<Pos, Capture> resident, CoarseScene.Snapshot snapshot) {
        int valid = 0;
        for (var pos : step.receivers) {
            int x = pos.x() * 16, z = pos.z() * 16;
            boolean present = snapshot.cell(x, (MAX >> 1) - 1, z) != VoxelTransport.UNKNOWN;
            if (resident.containsKey(pos) != present || !present && snapshot.openSky(x, (MAX >> 1) - 1, z))
                throw new AssertionError("Capture/unknown mismatch at " + pos);
            if (present) valid++;
        }
        return valid;
    }
}
