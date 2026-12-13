package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.FarShadowField;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Event;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Input;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Key;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Untimed, event-by-event comparison against dense immutable inputs. Write a row only after equality. */
final class ReplayAudit {
    private record Fingerprint(Input input, long material, long source, long sky, long revision, int candidates) {}
    private final SceneReplay control = new SceneReplay();
    private final NativeColumns nativeData = new NativeColumns();
    private final Map<Key, Fingerprint> known = new HashMap<>();
    private final Map<Key, Long> requested = new HashMap<>();
    private record Standing(long digest, int knownCells) {}
    private final Map<Key, Standing> tops = new HashMap<>();
    private final int[] area = new int[2];
    private final Set<Key> entered = new HashSet<>(), changed = new HashSet<>();
    private final CoarseScene.Hole[] holes = new CoarseScene.Hole[2];
    private long sections, material, sources, sky, revisions, standing, far, candidates, water, emitters;
    private long firstTime = -1, latestFirst, commonBytes, nativeBytes, unionBytes, heightChanges;
    private int peakSections, peakFar, maxX, moves, checks, published, farCount;
    private final int[] solid = new int[1024];

    static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static long mix(long h, long v) { return Long.rotateLeft(h ^ v, 27) * 0x9e3779b97f4a7c15L; }
    private static Key column(Key k) { return new Key(k.level(), k.x(), 0, k.z()); }

    private Fingerprint inspect(Event e, NativeColumns.Page page) {
        var input = e.input();
        var image = input.image();
        check(page != null && page.id() == input.id() && page.geometry() == input.geometry()
            && page.revision() == e.revision() && page.acquired() == e.time() && page.edit() == e.edit()
            && page.archived() == image.archived() && page.receivers() == image.receivers(), "identity or clock");
        check(page.sources().equals(image.sources()), "physical lights");
        long mat = e.key().hashCode(), blockers = mat, lamps = mat;
        int receivers = 0;
        for (int i = 0; i < 4096; i++) {
            int cell = image.cell(i), flag = input.flag(i);
            check(page.cell(i) == cell && page.flag(i) == flag, "material, fluid or opacity");
            mat = mix(mat, Integer.toUnsignedLong(cell) | (long) flag << 32);
            if ((flag & 15) != 0) water++;
            if (VoxelTransport.receives(cell)) receivers++;
        }
        if (e.key().level() == 0) for (int p = 0; p < 512; p++) {
            long expected = 0;
            for (int n = 0; n < 8; n++) {
                int x = (p % 8) * 2 + n % 2, z = (p / 8 % 8) * 2 + n / 2 % 2, y = (p / 64) * 2 + n / 4;
                int i = x + z * 16 + y * 256;
                long sample = Integer.toUnsignedLong(image.cell(i)) | ((long) input.flag(i) << 32);
                if (n == 0) expected = sample;
                else if (expected != sample) { expected = NativeColumns.REFINE; break; }
            }
            check(expected == page.parents()[p], "two-block parent");
        }
        for (int c = 0; c < 256; c++) {
            check(image.top(c) == page.top(c), "sky evidence");
            blockers = mix(blockers, page.top(c));
        }
        for (var s : page.sources()) {
            emitters++;
            for (int value : new int[]{s.x(), s.y(), s.z(), s.offsetX(), s.offsetY(), s.offsetZ(), s.emission(),
                s.palette(), s.flame() ? 1 : 0, s.support().ordinal(), s.surface() ? 1 : 0, s.spill().ordinal()})
                lamps = mix(lamps, value);
        }
        return new Fingerprint(input, mat, lamps, blockers, mix(e.revision(), input.geometry()), receivers);
    }

    private void toggle(Key key, Fingerprint f) {
        sections ^= mix(key.hashCode(), f.input.id());
        material ^= f.material;
        sky ^= f.sky;
        sources ^= f.source;
        revisions ^= f.revision;
    }

    private void change(Event e) {
        Key key = e.key();
        var before = known.remove(key);
        if (before != null) {
            toggle(key, before);
            if (control.receiver(key, holes[key.level()])) candidates -= before.candidates;
        }
        var page = nativeData.page(key);
        if (e.input() == null) {
            check(page == null, "stale revocation");
            requested.put(key, e.time());
        } else {
            var f = inspect(e, page);
            if (before == null) {
                firstTime = page.acquired() - requested.getOrDefault(key, e.time());
                check(firstTime >= 0 && firstTime == e.time() - requested.getOrDefault(key, e.time()), "first known");
                latestFirst = Math.max(firstTime, latestFirst);
                if (moves > 1 && key.level() == 0 && key.x() > maxX) entered.add(column(key));
            }
            known.put(key, f);
            toggle(key, f);
            if (control.receiver(key, holes[key.level()])) candidates += f.candidates;
        }
        changed.add(key);
        if (before != null || e.input() != null) checkStanding(key);
    }

    // Compute the control independently from single-cell blockers, including floating roofs.
    private void checkStanding(Key key) {
        var b = control.bounds[key.level()];
        var stack = new Input[b.height()];
        var column = column(key);
        forgetStanding(column);
        for (int y = 0; y < b.height(); y++) {
            var f = known.get(new Key(key.level(), key.x(), b.y() + y, key.z()));
            if (f == null) {
                for (int c = 0; c < 256; c++)
                    check(Float.isNaN(nativeData.standing(key, c)), "missing interval was filled");
                return;
            }
            stack[y] = f.input;
        }
        long digest = column.hashCode();
        int complete = 0;
        for (int c = 0; c < 256; c++) {
            int count = 0;
            boolean unknown = false;
            for (int y = b.height() * 16 - 1; y >= 0; y--) {
                int i = c + 256 * (y & 15);
                var page = stack[y / 16];
                if (page.image().cell(i) == VoxelTransport.UNKNOWN) { unknown = true; break; }
                if ((page.flag(i) & 16) != 0) {
                    solid[count * 2] = (b.y() * 16 + y) << key.level();
                    solid[count * 2 + 1] = (b.y() * 16 + y + 1) << key.level();
                    count++;
                }
            }
            float expected = unknown ? Float.NaN : count == 0 ? FarShadowField.NONE : FarShadowField.standingTop(solid, count);
            check(Float.compare(expected, nativeData.standing(key, c)) == 0, "standing height");
            if (!unknown) complete++;
            digest = mix(digest, Float.floatToIntBits(expected));
        }
        tops.put(column, new Standing(digest, complete));
        area[key.level()] += complete << (2 * key.level());
        standing ^= digest;
        heightChanges++;
    }

    private void forgetStanding(Key column) {
        var previous = tops.remove(column);
        if (previous == null) return;
        standing ^= previous.digest;
        area[column.level()] -= previous.knownCells << (2 * column.level());
    }

    private void move(Event e, CoarseScene.Bounds prior) {
        var b = control.bounds[e.key().level()];
        boolean reset = e.kind() == Kind.RESET;
        int level = e.key().level();
        if (reset) Arrays.fill(holes, null);
        else if (b == null) holes[level] = null;
        boolean drop = reset || b == null || prior == null || b.y() != prior.y() || b.height() != prior.height();
        requested.keySet().removeIf(k -> reset || k.level() == level && (drop || !k.inside(b)));
        for (var it = known.entrySet().iterator(); it.hasNext();) {
            var item = it.next();
            Key key = item.getKey();
            if (reset || key.level() == level && (drop || !key.inside(b))) {
                toggle(key, item.getValue());
                forgetStanding(column(key));
                it.remove();
            } else check(nativeData.page(key).id() == item.getValue().input.id(), "lost overlap");
        }
        changed.removeIf(k -> reset || k.level() == level && (drop || !k.inside(b)));
        if (b != null) {
            if (level == 0 && ++moves == 1) maxX = b.x() + b.width() - 1;
            for (int z = b.z(); z < b.z() + b.depth(); z++) for (int x = b.x(); x < b.x() + b.width(); x++)
                if (drop || !prior.containsColumn(x, z, 0)) for (int y = b.y(); y < b.y() + b.height(); y++)
                    requested.put(new Key(level, x, y, z), e.time());
        }
        recount();
    }

    private void recount() {
        candidates = 0;
        known.forEach((k, v) -> { if (control.receiver(k, holes[k.level()])) candidates += v.candidates; });
    }

    private void publish(Event e) {
        int level = e.key().level();
        var a = e.extra();
        var hole = a.length == 0 ? null : new CoarseScene.Hole(a[0], a[1], a[2], a[3]);
        if (!java.util.Objects.equals(hole, holes[level])) { holes[level] = hole; recount(); }
        var snapshot = control.scenes[level].snapshot();
        check(java.util.Objects.equals(hole, snapshot.hole()), "receiver hole");
        for (var it = changed.iterator(); it.hasNext();) {
            var k = it.next();
            if (k.level() != level) continue;
            var image = snapshot.terrain(k.x(), k.y(), k.z());
            var page = nativeData.page(k);
            check((image == null) == (page == null), "publication coverage");
            if (page != null) {
                check(page.sources().equals(image.sources()) && image.receivers() == page.receivers()
                    && image.archived() == page.archived(), "publication metadata");
                for (int i = 0; i < 4096; i++) check(image.cell(i) == page.cell(i), "publication material");
                for (int c = 0; c < 256; c++) check(image.top(c) == page.top(c), "publication sky");
            }
            it.remove();
            published++;
        }
    }

    private void heights(Event e) {
        farCount = 0;
        far = 0;
        for (var pair : control.heights.entrySet()) {
            var actual = nativeData.far(pair.getKey());
            check(Arrays.equals(actual, pair.getValue()), "lost far-height input");
            long h = pair.getKey().hashCode();
            for (float value : actual) {
                if (value != FarShadowField.NONE) farCount++;
                h = mix(h, Float.floatToIntBits(value));
            }
            far ^= h;
        }
        if (e.kind() == Kind.RESET) check(nativeData.far(e.key()) == null, "stale far tile");
        peakFar = Math.max(peakFar, farCount);
    }

    private void memory() throws Exception {
        long shared = LodReplay.bytes(control);
        long combined = LodReplay.bytes(control, nativeData);
        commonBytes = Math.max(commonBytes, shared);
        nativeBytes = Math.max(nativeBytes, LodReplay.bytes(nativeData));
        unionBytes = Math.max(unionBytes, combined);
        check(nativeBytes <= NativeColumns.RESIDENT, "retained-byte limit");
    }

    void run(List<Event> events, Path path, int radius) throws Exception {
        int split = SceneReplay.incrementalStart(events);
        try (var out = new PrintWriter(Files.newBufferedWriter(path))) {
            out.println("revision\ttime\tdeadline\tedit\tworld\tkind\tlevel\tx\ty\tz\timage\tgeometry\tsections\tcompleteStacks\tareaL0\tareaL1\tfirstNs\tsectionHash\tmaterialHash\tsourceHash\tskyHash\tstandingHash\trevisionHash\treceiverCells\tfarCount\tfarHash");
            for (int i = 0; i < events.size(); i++) {
                var e = events.get(i);
                Key k = e.key();
                if (i == split || i == events.size() - 1 || (e.kind() == Kind.RESET || e.kind() == Kind.CLEAR) && !known.isEmpty()
                    || radius != 0 && moves == 145 && e.kind() == Kind.MOVE) memory();
                var prior = k.level() < 2 ? control.bounds[k.level()] : null;
                control.apply(e);
                check(nativeData.offer(e), "canonical event rejected " + e.revision());
                nativeData.drain();
                firstTime = -1;
                if (e.change()) change(e);
                switch (e.kind()) {
                    case RESET, CLEAR, MOVE -> move(e, prior);
                    case PUBLISH -> publish(e);
                    default -> {}
                }
                if (e.kind() == Kind.HEIGHT || e.kind() == Kind.HEIGHT_PENDING || e.kind() == Kind.HEIGHT_WINDOW
                        || e.kind() == Kind.RESET) heights(e);
                check(known.size() == nativeData.size(), "available section count");
                peakSections = Math.max(peakSections, known.size());
                var in = e.input();
                out.println(e.revision()+"\t"+e.time()+"\t"+e.deadline()+"\t"+e.edit()+"\t"+e.generation()+"\t"+e.kind()
                    +"\t"+k.level()+"\t"+k.x()+"\t"+k.y()+"\t"+k.z()+"\t"+(in == null ? 0 : in.id())
                    +"\t"+(in == null ? 0 : in.geometry())+"\t"+known.size()+"\t"+tops.size()+"\t"+area[0]+"\t"+area[1]+"\t"+firstTime+"\t"+sections
                    +"\t"+material+"\t"+sources+"\t"+sky+"\t"+standing+"\t"+revisions+"\t"+candidates+"\t"+farCount+"\t"+far);
                checks++;
            }
            if (out.checkError()) throw new AssertionError("missing audit rows");
        }
        if (radius != 0) check(entered.size() == 432 && heightChanges > 0 && water > 0 && emitters > 0,
            "invalid corridor " + entered.size());
        check(peakSections > 0 && published > 0 && peakFar > 0, "absent terrain or far heights");
        System.out.printf("audit radius=%d events=%d published=%d newColumns=%d maxFirstNs=%d peakSections=%d "
            + "wetCells=%d sources=%d completeStacks=%d peakFar=%d controlBytes=%d nativeBytes=%d unionBytes=%d "
            + "charged=%d evicted=%d maxEvicted=%d rebuilt=%d parents=%d tops=%d%n", radius, checks, published,
            entered.size(), latestFirst, peakSections, water, emitters, heightChanges, peakFar, commonBytes, nativeBytes,
            unionBytes, nativeData.peakBytes, nativeData.evicted, nativeData.maxEvicted, nativeData.rebuilt,
            nativeData.reduced, nativeData.recomputed);
    }
}
