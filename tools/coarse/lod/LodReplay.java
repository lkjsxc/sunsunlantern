package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.ReplayAudit.check;

import com.sun.management.ThreadMXBean;
import io.github.lkjsxc.sunsunlantern.shadow.Tape.Event;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.lang.instrument.Instrumentation;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Offline Stage 2 gate. A failed gate is a result. Invalid data, stale content and exceeded bounds throw. */
public final class LodReplay {
    private static final ThreadMXBean CPU = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static Instrumentation size;
    public static void premain(String options, Instrumentation instrumentation) { size = instrumentation; }

    // Count actual array capacity, map nodes, list backing, both publication generations, shared input,
    // and scratch once by identity. Follow instance fields only. Enum constants and VM roots are global.
    private static final ClassValue<List<Field>> REFERENCES = new ClassValue<>() {
        @Override protected List<Field> computeValue(Class<?> type) {
            var refs = new ArrayList<Field>();
            for (Class<?> c = type; c != null; c = c.getSuperclass()) for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                f.setAccessible(true);
                refs.add(f);
            }
            return refs;
        }
    };

    static long bytes(Object... roots) throws Exception {
        var seen = new IdentityHashMap<Object, Boolean>();
        var queue = new ArrayDeque<>(List.of(roots));
        long total = 0;
        while (!queue.isEmpty()) {
            var item = queue.removeLast();
            if (item instanceof Enum<?> || seen.put(item, true) != null) continue;
            total += size.getObjectSize(item);
            if (item instanceof Object[] children) {
                for (var child : children) if (child != null) queue.add(child);
            } else if (!item.getClass().isArray()) for (Field f : REFERENCES.get(item.getClass())) {
                var child = f.get(item);
                if (child != null) queue.add(child);
            }
        }
        return total;
    }

    private record Meter(long cpu, long alloc, long wall) {
        static Meter now() {
            return new Meter(CPU.getCurrentThreadCpuTime(), CPU.getCurrentThreadAllocatedBytes(), System.nanoTime());
        }
        Meter elapsed() {
            var end = now();
            return new Meter(end.cpu - cpu, end.alloc - alloc, end.wall - wall);
        }
    }

    private static final class Worker {
        final NativeColumns nativeData;
        long cpu, alloc, finish, late, revision;
        int peak;
        Worker(boolean candidate) { nativeData = candidate ? new NativeColumns() : null; }

        void process(List<Event> events, int start, int end) {
            var begin = Meter.now();
            peak = Math.max(peak, end - start);
            for (int i = start; i < end; i++) {
                var e = events.get(i);
                if (e.revision() <= revision) throw new AssertionError("worker order");
                revision = e.revision();
                if (nativeData != null && !nativeData.offer(e)) throw new AssertionError("worker rejected event");
            }
            if (nativeData != null) nativeData.drain();
            var cost = begin.elapsed();
            cpu += cost.cpu;
            alloc += cost.alloc;
            // Conservative one-worker service model. No batch can start before its last acquisition.
            finish = Math.max(finish, events.get(end - 1).time()) + cost.cpu;
            for (int i = start; i < end; i++) {
                var e = events.get(i);
                if (e.change() && e.deadline() != 0 && finish > e.deadline()) late++;
            }
        }
    }

    private static long phase(ExecutorService executor, Worker worker, SceneReplay scene, List<Event> events,
                              int first, int last, int radius, int pair, String phase) throws Exception {
        worker.cpu = worker.alloc = worker.late = worker.peak = 0;
        var begin = Meter.now();
        for (int i = first; i < last;) {
            int start = i;
            long deadline = events.get(i).deadline();
            do {
                var event = events.get(i++);
                if (event.kind() == Kind.PUBLISH || event.kind() == Kind.MOVE || event.kind() == Kind.RESET) break;
            } while (i < last && events.get(i).deadline() == deadline && i - start < NativeColumns.PENDING);
            int end = i;
            // One outstanding batch. Include render-side enqueue and handoff overhead. No I/O in either arm.
            executor.submit(() -> worker.process(events, start, end)).get();
            for (int j = start; j < end; j++) scene.apply(events.get(j));
        }
        var render = begin.elapsed();
        var nativeData = worker.nativeData;
        System.out.printf("cost radius=%d pair=%d arm=%s phase=%s events=%d workerNs=%d renderNs=%d "
            + "workerAlloc=%d renderAlloc=%d wallNs=%d batch=%d pending=%d queueBytes=%d stepNs=%d missed=%d%n",
            radius, pair, nativeData == null ? "dh" : "native", phase, last - first, worker.cpu, render.cpu,
            worker.alloc, render.alloc, render.wall, worker.peak, nativeData == null ? 0 : nativeData.peakQueue,
            nativeData == null ? 0 : nativeData.peakQueueBytes, nativeData == null ? 0 : nativeData.maxStep, worker.late);
        return render.cpu + worker.cpu;
    }

    private static long trial(ExecutorService executor, List<Event> events, int radius, int pair, boolean candidate)
            throws Exception {
        var scene = new SceneReplay();
        var worker = new Worker(candidate);
        int split = SceneReplay.incrementalStart(events);
        phase(executor, worker, scene, events, 0, split, radius, pair, "fill");
        return phase(executor, worker, scene, events, split, events.size(), radius, pair, "incremental");
    }

    private static List<Event> read(Path file, int radius, String arm) throws Exception {
        var begin = Meter.now();
        var events = Tape.read(file);
        var cost = begin.elapsed();
        System.out.printf("import radius=%d arm=%s bytes=%d events=%d cpuNs=%d wallNs=%d alloc=%d%n",
            radius, arm, Files.size(file), events.size(), cost.cpu, cost.wall, cost.alloc);
        return events;
    }

    private static boolean compare(Path dir, int radius, ExecutorService executor) throws Exception {
        var file = dir.resolve("corridor-" + radius + ".gz");
        var begin = Meter.now();
        Corridor.record(file, radius);
        var prep = begin.elapsed();
        System.out.printf("prepare radius=%d cpuNs=%d alloc=%d wallNs=%d%n", radius, prep.cpu, prep.alloc, prep.wall);
        var dh = read(file, radius, "dh");
        var nativeInput = read(file, radius, "native");
        check(dh.size() == nativeInput.size(), "import event count");
        new ReplayAudit().run(dh, dir.resolve("events-" + radius + ".tsv"), radius);
        double[] ratios = new double[5];
        for (int pair = 0; pair <= ratios.length; pair++) {
            boolean nativeFirst = (pair & 1) == 0;
            long first = trial(executor, nativeFirst ? nativeInput : dh, radius, pair, nativeFirst);
            long second = trial(executor, nativeFirst ? dh : nativeInput, radius, pair, !nativeFirst);
            if (pair > 0) ratios[pair - 1] = nativeFirst ? (double) first / second : (double) second / first;
        }
        System.out.println("ratios radius=" + radius + " incremental=" + Arrays.toString(ratios));
        Arrays.sort(ratios);
        double median = ratios[ratios.length / 2];
        System.out.printf("gate radius=%d median=%.4f cpu=%s%n", radius, median, median > 1.10 ? "ABORT" : "PASS");
        return median <= 1.10;
    }

    public static void main(String[] args) throws Exception {
        String path = System.getProperty("lodReplay", "");
        if (path.isBlank() || TerrainTrace.LIVE != null) throw new IllegalArgumentException("set -DlodReplay=NEW_DIR only");
        Path dir = Files.createDirectory(Path.of(path));
        System.out.printf("limits bytes=%d queueBytes=%d queue=%d stepCpuNs=%d evictions=%d sectionsHigh=%d "
            + "heap=%d workers=1 render=1 java=%s affinity=%s%n", NativeColumns.RESIDENT, NativeColumns.QUEUED,
            NativeColumns.PENDING, NativeColumns.CPU_NS, NativeColumns.EVICTIONS, NativeColumns.HEIGHT,
            Runtime.getRuntime().maxMemory(), Runtime.version(), Files.readAllLines(Path.of("/proc/self/status"))
                .stream().filter(s -> s.startsWith("Cpus_allowed_list")).findFirst().orElse("unknown"));
        check(CPU.isThreadCpuTimeEnabled() && CPU.isThreadAllocatedMemoryEnabled(), "CPU or allocation counters unavailable");
        ReducerChecks.run();
        String live = System.getProperty("lodLive", "");
        if (!live.isBlank()) {
            var events = read(Path.of(live), 0, "live");
            new ReplayAudit().run(events, dir.resolve("live.tsv"), 0);
            if (Boolean.getBoolean("lodOnlyLive")) return;
        }
        try (var executor = Executors.newSingleThreadExecutor()) {
            boolean ok24 = compare(dir, 24, executor);
            boolean ok64 = compare(dir, 64, executor);
            System.out.println(ok24 && ok64 ? "CPU gate passed" : "ABORT before Stage 3. Keep DH.");
        }
    }
}
