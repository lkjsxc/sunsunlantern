package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.FarShadowField;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Event;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Input;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Key;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Single-owner experiment. Section boundaries are independently replaceable pages of vertical runs.
 * A mixed 2x2x2 parent refers back to its eight exact children, never an averaged opaque voxel. */
final class NativeColumns {
    static final long RESIDENT = 192L << 20, QUEUED = 16L << 20, CPU_NS = 25_000_000L;
    static final int PENDING = 256, EVICTIONS = 65536, HEIGHT = 32;
    static final long REFINE = Long.MIN_VALUE;
    private static final ThreadMXBean CPU = ManagementFactory.getThreadMXBean();
    private static final long[] AIR = {16L << 40};
    private static final long[][] OPEN = new long[256][];
    private static final long[] OPEN_PARENTS = new long[512];
    static { Arrays.fill(OPEN, AIR); }

    private record Column(int level, int x, int z) {
        Column(Key k) { this(k.level(), k.x(), k.z()); }
    }

    record Page(int id, int geometry, long revision, long acquired, long edit, boolean archived,
                boolean receivers, List<Source> sources, int[] tops, long[][] runs, long[] parents,
                long bytes) implements TerrainSection {
        @Override public int top(int column) { return tops[column]; }
        @Override public int cell(int index) { return (int) sample(runs, index); }
        int flag(int index) { return (int) (sample(runs, index) >>> 32); }
    }

    private static final class Stack {
        final Page[] pages;
        final float[] standing = new float[256];
        int count;
        Stack(int height) {
            pages = new Page[height];
            Arrays.fill(standing, Float.NaN);
        }
    }

    private final Map<Column, Stack> columns = new HashMap<>();
    private final Map<Key, Event> pending = new LinkedHashMap<>();
    private final CoarseScene.Bounds[] windows = new CoarseScene.Bounds[2];
    private final BitSet dirtyParents = new BitSet(512), dirtyTops = new BitSet(256);
    private final long[] scratch = new long[16];
    private final int[] solid = new int[HEIGHT * 32];
    private int generation, pages;
    private long latest, queued;
    // Include directory capacity, scratch and the queue's maximum backing table, even when empty.
    private long charged = 3L << 20;
    // Independent far-height tiles can cover ground for which no complete block stack was received.
    private float[][] far = new float[64][];
    private Key origin;

    float[] far(Key k) {
        int slot = slot(k);
        return slot < 0 ? null : far[slot];
    }

    private int slot(Key k) {
        if (origin == null || k.level() != origin.level() || k.y() != origin.y()) return -1;
        int x = k.x() - origin.x(), z = k.z() - origin.z();
        return (x | z) < 0 || x >= 8 || z >= 8 ? -1 : x + 8 * z;
    }

    private void heights(Event e) {
        Key key = e.key();
        if (e.kind() == Kind.HEIGHT) {
            int slot = slot(key);
            if (slot >= 0) far[slot] = e.heights();
        } else {
            if (e.extra()[0] != 8) throw new IllegalStateException("far window size");
            float[][] next = new float[64][];
            for (int i = 0; i < 64; i++) next[i] = far(new Key(key.level(), key.x() + i % 8, key.y(), key.z() + i / 8));
            origin = key;
            far = next;
        }
    }

    long peakBytes, peakQueueBytes, maxStep, rebuilt, reduced, recomputed, evicted;
    int peakQueue, maxEvicted, coalesced, rejected;

    Page page(Key key) {
        Stack stack = columns.get(new Column(key));
        return stack == null ? null : stack.pages[key.y() - windows[key.level()].y()];
    }

    float standing(Key key, int column) {
        Stack stack = columns.get(new Column(key));
        return stack == null ? Float.NaN : stack.standing[column];
    }

    int size() { return pages; }
    int queued() { return pending.size(); }

    // All calls arrive in recorder order. A monotonic fence also covers deleted keys and moved windows
    // without an unbounded tombstone table. Never combine across a removal, withdrawal or world fence.
    boolean offer(Event e) {
        if (e.revision() <= latest || (e.kind() == Kind.RESET ? e.generation() <= generation
                : e.generation() != generation)) {
            rejected++;
            return false;
        }
        latest = e.revision();
        if (!e.change()) {
            drain();
            if (e.kind() == Kind.MOVE || e.kind() == Kind.CLEAR || e.kind() == Kind.RESET
                    || e.kind() == Kind.HEIGHT || e.kind() == Kind.HEIGHT_WINDOW) {
                long start = CPU.getCurrentThreadCpuTime();
                if (e.kind() == Kind.HEIGHT || e.kind() == Kind.HEIGHT_WINDOW) heights(e);
                else move(e);
                checkStep(start);
            }
            return true;
        }
        if (!e.key().inside(windows[e.key().level()])) { rejected++; return false; }
        var previous = pending.get(e.key());
        if (previous != null) {
            if (previous.input() == null || e.input() == null || previous.edit() != 0 || e.edit() != 0
                || !previous.input().image().sources().equals(e.input().image().sources())) {
                drain();
            } else {
                pending.remove(e.key());
                queued -= cost(previous);
                coalesced++;
            }
        }
        long cost = cost(e);
        if (pending.size() == PENDING || queued + cost > QUEUED) drain();
        if (cost > QUEUED) throw new IllegalStateException("pending byte limit");
        pending.put(e.key(), e);
        queued += cost;
        peakQueue = Math.max(peakQueue, pending.size());
        peakQueueBytes = Math.max(peakQueueBytes, queued);
        return true;
    }

    private static long cost(Event e) {
        return e.input() == null ? 512 : 24576L + e.input().image().sources().size() * 96L;
    }

    void drain() {
        while (!pending.isEmpty()) {
            long start = CPU.getCurrentThreadCpuTime();
            var it = pending.values().iterator();
            Event e = it.next();
            it.remove();
            queued -= cost(e);
            update(e);
            checkStep(start);
        }
    }

    private void checkStep(long start) {
        maxStep = Math.max(maxStep, CPU.getCurrentThreadCpuTime() - start);
        if (maxStep > CPU_NS) throw new IllegalStateException("worker step CPU exceeded " + maxStep);
    }

    private void move(Event e) {
        int level = e.key().level();
        var next = e.kind() == Kind.MOVE ? e.bounds() : null;
        if (next != null && (next.height() > HEIGHT || next.height() <= 0))
            throw new IllegalStateException("vertical range");
        var prior = windows[level];
        boolean reset = e.kind() == Kind.RESET;
        int removed = 0;
        for (var it = columns.entrySet().iterator(); it.hasNext();) {
            var pair = it.next();
            var key = pair.getKey();
            if (!reset && (key.level != level || next != null && prior.y() == next.y()
                && prior.height() == next.height() && next.containsColumn(key.x, key.z, 0))) continue;
            for (var page : pair.getValue().pages) if (page != null) {
                charged -= page.bytes;
                removed++;
            }
            charged -= 2048;
            it.remove();
        }
        if (removed > EVICTIONS) throw new IllegalStateException("eviction limit");
        pages -= removed;
        evicted += removed;
        maxEvicted = Math.max(maxEvicted, removed);
        if (reset) {
            generation = e.generation();
            Arrays.fill(windows, null);
            Arrays.fill(far, null);
            origin = null;
        } else windows[level] = next;
    }

    private void update(Event e) {
        var k = e.key();
        var key = new Column(k);
        var bounds = windows[k.level()];
        int y = k.y() - bounds.y();
        var stack = columns.get(key);
        if (stack == null && e.input() == null) return;
        if (stack == null) {
            if (charged + 2048 > RESIDENT) throw new IllegalStateException("column limit");
            stack = new Stack(bounds.height());
            columns.put(key, stack);
            charged += 2048;
        }
        var old = stack.pages[y];
        if (old == null && e.input() == null) return;
        dirtyTops.clear();
        var below = y == 0 ? null : stack.pages[y - 1];
        var page = e.input() == null ? null : build(e, old, below);
        long next = charged - (old == null ? 0 : old.bytes) + (page == null ? 0 : page.bytes);
        if (old == null && pages == EVICTIONS || next > RESIDENT) throw new IllegalStateException("resident limit " + next);
        if (old != null) { stack.count--; pages--; }
        if (page != null) { stack.count++; pages++; }
        charged = next;
        peakBytes = Math.max(peakBytes, charged);
        stack.pages[y] = page;
        if (stack.count == 0) {
            columns.remove(key);
            charged -= 2048;
        } else if (stack.count != stack.pages.length) {
            if (page == null) Arrays.fill(stack.standing, Float.NaN);
        } else {
            if (old == null) dirtyTops.set(0, 256);
            for (int c = dirtyTops.nextSetBit(0); c >= 0; c = dirtyTops.nextSetBit(c + 1)) {
                stack.standing[c] = standing(stack, c, k.level(), bounds.y());
                recomputed++;
            }
        }
    }

    private Page build(Event e, Page old, Page below) {
        var input = e.input();
        var image = input.image();
        // Canonical OPEN has a shared sky array and no payload. A replacement of non-air
        // still has to invalidate parents and standing tops, so it follows the normal path.
        if (input.geometry() == 0 && input.flags() == null && (old == null || old.runs == OPEN))
            return new Page(input.id(), 0, e.revision(), e.time(), e.edit(), image.archived(), false,
                image.sources(), image.data().tops(), OPEN, OPEN_PARENTS, 192);
        // Trusted image IDs are unique over the recording. Reserve the full cost on each
        // reference so eviction can release either page independently.
        var same = old == null ? below : old;
        if (same != null && same.id == input.id())
            return new Page(same.id, same.geometry, e.revision(), e.time(), e.edit(), same.archived,
                same.receivers, same.sources, same.tops, same.runs, same.parents, same.bytes);
        boolean fine = e.key().level() == 0;
        long[][] runs = old == null ? OPEN : old.runs;
        long[] parents = old == null ? OPEN_PARENTS : old.parents;
        boolean copied = false;
        dirtyParents.clear();
        long bytes = 1536L + 96L * image.sources().size();
        for (int c = 0; c < 256; c++) {
            long[] previous = runs[c];
            long[] column = reduce(input, c, previous);
            if (column != previous) {
                if (!copied) { runs = runs.clone(); copied = true; }
                // Count shared neighbours only once. Non-adjacent aliases are charged separately.
                runs[c] = c > 0 && Arrays.equals(column, runs[c - 1]) ? runs[c - 1] : column;
            }
            if (column != AIR && (c == 0 || runs[c - 1] != runs[c])) bytes += 32L + 8L * column.length;
        }
        if (fine && !dirtyParents.isEmpty()) {
            parents = parents.clone();
            for (int p = dirtyParents.nextSetBit(0); p >= 0; p = dirtyParents.nextSetBit(p + 1)) {
                parents[p] = parent(runs, p);
                reduced++;
            }
        }
        if (runs != OPEN) bytes += 2080;
        if (parents != OPEN_PARENTS) bytes += 4128;
        return new Page(input.id(), input.geometry(), e.revision(), e.time(), e.edit(), image.archived(),
            image.receivers(), image.sources(), image.data().tops(), runs, parents, bytes);
    }

    private static long value(long run) { return run & ((1L << 40) - 1); }
    private static int end(long run) { return (int) (run >>> 40); }
    private static long sample(long[][] runs, int index) {
        for (long run : runs[index & 255]) if ((index >>> 8) < end(run)) return value(run);
        throw new AssertionError("column gap");
    }

    private long[] reduce(Input input, int c, long[] previous) {
        int r = 0, count = 0;
        boolean changed = false;
        for (int y = 0; y < 16; y++) {
            int i = c + 256 * y;
            long next = Integer.toUnsignedLong(input.image().cell(i)) | ((long) input.flag(i) << 32);
            if (y == end(previous[r])) r++;
            long prior = value(previous[r]);
            if (prior != next) {
                changed = true;
                dirtyParents.set((c >> 1 & 7) + (c >> 5) * 8 + (y >> 1) * 64);
                if (((prior ^ next) & (16L << 32)) != 0 || (int) prior == VoxelTransport.UNKNOWN
                    || (int) next == VoxelTransport.UNKNOWN) dirtyTops.set(c);
            }
            if (changed) {
                if (count == 0 && y > 0) {
                    System.arraycopy(previous, 0, scratch, 0, r + 1);
                    count = r + 1;
                    if (r > 0 && end(previous[r - 1]) == y) count--;
                    else scratch[count - 1] = prior | ((long) y << 40);
                }
                if (count == 0 || value(scratch[count - 1]) != next) count++;
                scratch[count - 1] = next | ((long) (y + 1) << 40);
            }
        }
        if (!changed) return previous;
        rebuilt++;
        return count == 1 && scratch[0] == AIR[0] ? AIR : Arrays.copyOf(scratch, count);
    }

    private static long parent(long[][] runs, int p) {
        int i = 2 * (p & 7) + 32 * (p >> 3 & 7) + 512 * (p >> 6);
        long first = sample(runs, i);
        for (int n = 1; n < 8; n++)
            if (sample(runs, i + (n & 1) + 8 * (n & 2) + 64 * (n & 4)) != first) return REFINE;
        return first;
    }

    // Only a complete vertical interval certifies a standing top. Unknown and known-empty differ.
    private float standing(Stack stack, int c, int level, int floor) {
        int count = 0;
        for (int s = stack.pages.length - 1; s >= 0; s--) {
            var runs = stack.pages[s].runs[c];
            for (int i = runs.length - 1; i >= 0; i--) {
                long run = runs[i];
                if ((int) run == VoxelTransport.UNKNOWN) return Float.NaN;
                if ((run & (16L << 32)) == 0) continue;
                solid[2 * count] = (16 * (floor + s) + (i == 0 ? 0 : end(runs[i - 1]))) << level;
                solid[2 * count + 1] = (16 * (floor + s) + end(run)) << level;
                count++;
            }
        }
        return count == 0 ? FarShadowField.NONE : FarShadowField.standingTop(solid, count);
    }
}
