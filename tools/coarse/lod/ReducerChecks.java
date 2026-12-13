package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.ReplayAudit.check;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Support;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Event;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Input;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Key;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

final class ReducerChecks {
    private static final int STONE = VoxelTransport.DIFFUSE | 0x999999;
    private static final Key KEY = new Key(0, -1, 0, 0);
    private static final Source TORCH = new Source(-3, 1, 5, 128, 168, 128, 14, 1, true, Support.DOWN, false, Spill.POINT);
    private final NativeColumns db = new NativeColumns();
    private int rev;

    private Event next(Kind kind, Input input) {
        rev++;
        return new Event(kind, rev * 20L, 1, rev, KEY, 0, 100000,
            kind == Kind.MOVE ? new int[]{1, 1, 1, 0, 0, 0} : new int[0], input, null);
    }
    private Input input(int[] cells, int[] tops, byte[] flags, List<Source> sources) {
        return new Input(rev + 1, rev + 1, new CoarseScene.Image(
            ShadowVolume.TransportSection.pack(cells, tops, sources), true, true), flags);
    }

    static void run() {
        new ReducerChecks().exercise();
        System.out.println("checks negative minority edits unload withdrawal queue stale reset black lit miss random=256 passed");
    }

    private void exercise() {
        db.offer(next(Kind.RESET, null));
        db.offer(next(Kind.MOVE, null));
        int[] cells = new int[4096], tops = new int[256];
        byte[] flags = new byte[4096];
        Arrays.fill(cells, 0, 256, STONE);
        for (int x = 4; x <= 10; x++) for (int z = 4; z <= 10; z++) {
            tops[x + 16 * z] = 5;
            for (int y = 1; y <= 5; y++) if (x == 4 || x == 10 || z == 4 || z == 10 || y == 5)
                cells[x + 16 * z + 256 * y] = STONE;
        }
        for (int i = 0; i < cells.length; i++) if (cells[i] == STONE) flags[i] = 16;
        var room = input(cells, tops, flags, List.of());
        var first = next(Kind.CAPTURED, room);
        db.offer(first);
        db.offer(next(Kind.CAPTURED, room));
        check(db.coalesced == 1 && db.queued() == 1, "pending coalescing");
        db.drain();
        var page = db.page(KEY);
        check(page.runs()[0].length == 2, "equal material run");
        black(room.image());
        int[] recovered = new int[4096];
        Arrays.setAll(recovered, page::cell);
        black(new CoarseScene.Image(ShadowVolume.TransportSection.pack(recovered, page.tops(), page.sources()), true));
        var merged = TerrainSection.atLevel(TORCH, 1);
        check(merged.x() == -2 && merged.centerX() * 2 == TORCH.centerX(), "negative subcell");
        long parents = db.reduced, heights = db.recomputed;
        var lit = input(cells, tops, flags, List.of(TORCH));
        db.offer(next(Kind.CAPTURED, lit));
        db.offer(next(Kind.CAPTURED, room));
        check(db.page(KEY).sources().equals(List.of(TORCH)), "lost emitter admission");
        db.offer(next(Kind.CAPTURED, lit));
        check(db.page(KEY).sources().isEmpty(), "skipped emitter removal");
        db.offer(next(Kind.UNLOAD, null));
        check(db.page(KEY).sources().equals(List.of(TORCH)) && db.reduced == parents
            && db.recomputed == heights, "unload or source-only churn");
        db.offer(next(Kind.REVOKED, null));
        db.offer(next(Kind.CAPTURED, room));
        check(db.size() == 0, "revocation overwritten");
        db.drain();
        check(!db.offer(first), "late old revision");
        parents = db.reduced;
        heights = db.recomputed;
        page = db.page(KEY);
        cells[0] = VoxelTransport.AIR;
        flags = flags.clone();
        flags[0] = 0;
        db.offer(next(Kind.CAPTURED, input(cells, tops, flags, List.of())));
        db.drain();
        check(db.reduced == parents + 1 && db.recomputed == heights + 1, "one-column invalidation");
        check(page.cell(0) == STONE && page.runs()[1] == db.page(KEY).runs()[1], "immutable overlap");

        var random = new Random(1214);
        for (int n = 0; n < 256; n++) {
            flags = flags.clone();
            for (int j = 0; j < 8; j++) {
                int i = 256 * random.nextInt(16) + random.nextInt(4);
                cells[i] = random.nextInt(8) - 1;
                flags[i] = (byte) random.nextInt(25);
            }
            db.offer(next(Kind.CAPTURED, input(cells, tops, flags, List.of())));
            db.drain();
            var current = db.page(KEY);
            for (int i = 0; i < 4096; i++) check(cells[i] == current.cell(i) && flags[i] == current.flag(i), "span edit");
        }
        db.offer(next(Kind.WITHDRAWN, null));
        db.drain();
        check(db.page(KEY) == null && !db.offer(first), "stale resurrection");
        db.offer(new Event(Kind.RESET, 0, 2, ++rev, KEY, 0, 0, null, null, null));
        check(!db.offer(next(Kind.CAPTURED, lit)) && db.size() == 0, "stale world");
    }

    private static void black(CoarseScene.Image room) {
        var scene = new CoarseScene(0, null);
        scene.move(new CoarseScene.Bounds(-1, 0, 0, 1, 1, 1), 0);
        scene.set(0, 0, room);
        var capture = scene.publish().prepare(-1, 0, 0, -1, 0, 0);
        var field = new CoarseField(capture, capture.bounds(), new Sun(0, 1, 0, 1), Quality.FULL);
        while (!field.complete()) field.advance(1_000_000);
        field.snapshot();
        var builder = new CoarseAtlas.Builder(field, capture);
        while (!builder.complete()) builder.advance(1_000_000);
        var atlas = builder.result();
        int hit = atlas.slot(-9, 0, 7, 1);
        check(hit >= 0, "solved black miss");
        for (int layer = 0; layer < 3; layer++) check(atlas.component(hit, layer, 0) == 0, "black");
        check(atlas.component(atlas.slot(-3, 0, 5, 1), 0, 0) > 0, "lit");
        check(atlas.slot(-9, 1, 7, 1) == -1, "absent");
    }
}
