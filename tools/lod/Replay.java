package io.github.lkjsxc.sunsunlantern.shadow;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.repository.ServerPacksSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.tags.TagLoader;
import static io.github.lkjsxc.sunsunlantern.shadow.LodInput.*;

/** A paired capture benchmark, separate from the test and distribution source sets. */
public final class Replay {
    private static final ThreadMXBean BEAN = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    // Count unique retained primitive payloads. No guessed JVM header or list sizes.
    private static long payload(Map<Pos, Capture> resident) {
        var counted = new IdentityHashMap<Object, Boolean>();
        long bytes = 0;
        for (var capture : resident.values()) for (var image : capture.sections()) {
            var data = image.data();
            if (counted.put(data, true) != null) continue;
            if (counted.put(data.tops(), true) == null) bytes += 4L * data.tops().length;
            if (data.cells() != null && counted.put(data.cells(), true) == null) bytes += 4L * data.cells().length;
            if (data.palette() != null && counted.put(data.palette(), true) == null) bytes += 4L * data.palette().length;
            if (data.index() != null && counted.put(data.index(), true) == null) bytes += data.index().length;
        }
        return bytes;
    }

    private static void trial(Flight flight, Map<Pos, Patch> patches, boolean dh, int pair, boolean audit) {
        trial(flight, patches, dh, pair, audit, null);
    }

    private static List<Eligibility.Arm> trial(Flight flight, Map<Pos, Patch> patches, boolean dh,
                                                int pair, boolean audit, Set<Pos> eligible) {
        if (eligible != null && (!audit || pair != 0)) throw new IllegalArgumentException("eligibility is inventory audit only");
        var observations = new ArrayList<Eligibility.Arm>();
        var resident = new HashMap<Pos, Capture>();
        var source = new LodInput();
        var scene = new CoarseScene(1);
        long cpu = 0, wall = 0, allocated = 0, install = 0, peakBytes = 0;
        long valid = 0, requests = 0, movingValid = 0, movingRequests = 0;
        long initial = 0;
        int entered = 0, full = 0, initialFull = 0;
        for (var step : flight.steps()) {
            var b = step.bounds();
            Set<Pos> capturedKeys = eligible == null ? null : new HashSet<>();
            if (!step.entered().isEmpty()) {
                resident.keySet().removeIf(pos -> !b.containsColumn(pos.x(), pos.z(), 0));
                var captured = new Capture[step.entered().size()];
                entered += captured.length;
                long bytes0 = BEAN.getCurrentThreadAllocatedBytes();
                long cpu0 = BEAN.getCurrentThreadCpuTime();
                long t0 = System.nanoTime();
                for (int i = 0; i < captured.length; i++) {
                    Pos pos = step.entered().get(i);
                    Patch patch = patches.get(pos);
                    if (patch == null) continue;
                    captured[i] = dh ? Archive.dh(pos, patch) : source.capture(pos.x(), pos.z(), patch.blocks);
                }
                wall += System.nanoTime() - t0;
                cpu += BEAN.getCurrentThreadCpuTime() - cpu0;
                allocated += BEAN.getCurrentThreadAllocatedBytes() - bytes0;
                long t1 = System.nanoTime();
                scene.move(b, 165 >> 5);
                for (int i = 0; i < captured.length; i++) {
                    if (captured[i] == null) continue;
                    Pos pos = step.entered().get(i);
                    Flight.install(scene, b, pos, captured[i]);
                    full++;
                }
                scene.publish();
                install += System.nanoTime() - t1;
                if (step == flight.steps().getFirst()) { initial = wall; initialFull = full; }
                for (int i = 0; i < captured.length; i++) {
                    if (captured[i] == null) continue;
                    Pos pos = step.entered().get(i);
                    resident.put(pos, captured[i]);
                    if (capturedKeys != null) capturedKeys.add(pos);
                }
                if (audit) peakBytes = Math.max(peakBytes, payload(resident));
            }
            int count = Flight.known(step, resident, scene.snapshot());
            if (eligible != null) {
                var row = Eligibility.observe(step.receivers(), step.entered(), eligible, patches.keySet(),
                    capturedKeys, resident.keySet());
                if (row.known() != count) throw new AssertionError("known count mismatch");
                observations.add(row);
            }
            valid += (long) count * step.ticks();
            requests += (long) step.receivers().size() * step.ticks();
            movingValid += (long) count * step.flying();
            movingRequests += (long) step.receivers().size() * step.flying();
            if (audit && pair == 0) System.out.printf("step,%d,%s,%d,%d,%d,%d,%d,%d%n", flight.distance(), dh ? "dh" : "own",
                step.tick(), step.ticks(), step.flying(), step.entered().size(), count, step.receivers().size());
        }
        if (pair > 0 || audit) System.out.printf("trial,%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d%n",
            flight.distance(), dh ? "dh" : "own", pair, flight.poses(), entered, full, initialFull,
            wall, initial, cpu, allocated, install, peakBytes, valid, requests, movingValid, movingRequests, flight.steps().size());
        return observations;
    }

    static void headers(boolean vanilla) {
        System.out.printf("trial,distance,arm,pair,poses,entered,full,initialFull,wallNs,initialNs,cpuNs,allocatedBytes,installNs,peakPayloadBytes,validTicks,requestedTicks,movingValidTicks,movingRequestedTicks,steps%n");
        // Bootstrap prefixes println with a log record. Keep the CSV header as raw as its rows.
        if (!vanilla) System.out.printf("%s%n", Eligibility.header());
    }

    static void joined(Flight flight, Eligibility<Pos> eligibility, List<Eligibility.Arm> dh, List<Eligibility.Arm> own) {
        if (dh.size() != flight.steps().size() || own.size() != dh.size()) throw new AssertionError("missing inventory steps");
        for (int i = 0; i < dh.size(); i++) {
            var step = flight.steps().get(i);
            var row = eligibility.join(step.receivers());
            if (row.requested() != step.receivers().size() || row.dh() != dh.get(i).eligible()
                || row.own() != own.get(i).eligible()) throw new AssertionError("receiver join mismatch");
            System.out.printf("eligibility,%d,%d,%d,%d,%d,%s,%s,%s%n", flight.distance(), step.tick(), step.ticks(),
                step.flying(), row.requested(), row.csv(), dh.get(i).csv(), own.get(i).csv());
        }
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.ROOT);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // In 26.3 MOTION_BLOCKING reads block tags. A bare bootstrap makes even stone open to sky.
        try (var resources = new MultiPackResourceManager(PackType.SERVER_DATA,
                List.of(ServerPacksSource.createVanillaPackSource().fullResources()))) {
            var registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
            TagLoader.loadTagsForExistingRegistries(resources, registries).forEach(tags -> tags.apply());
        }
        if (!BEAN.isThreadAllocatedMemoryEnabled() || !BEAN.isCurrentThreadCpuTimeSupported())
            throw new IllegalStateException("Need thread allocation and CPU counters");
        var input = Path.of(args[0]);
        boolean vanilla = Files.isDirectory(input);
        var plan = Path.of(args[1]);
        var wide = Flight.read(plan, 64);
        long bytes0 = BEAN.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        var patches = vanilla ? Vanilla.read(input, wide) : Archive.read(input);
        System.out.printf("import,vanilla=%s,wallNs=%d,allocatedBytes=%d%n", vanilla, System.nanoTime() - start,
            BEAN.getCurrentThreadAllocatedBytes() - bytes0);
        Checks.inventory(patches);
        if (vanilla) Checks.standalone(patches, wide);
        var candidates = args.length == 4 ? Vanilla.read(Path.of(args[3]), wide) : patches;
        if (candidates != patches) Checks.inventory(candidates);
        var pairing = vanilla ? null : Checks.run(patches, candidates, wide);
        var paired = vanilla ? patches : pairing.paired();
        var pairedOwn = new HashMap<Pos, Patch>();
        for (Pos pos : paired.keySet()) pairedOwn.put(pos, candidates.get(pos));
        int pairs = Integer.parseInt(args[2]);
        headers(vanilla);
        for (int distance : new int[]{24, 64}) {
            var flight = Flight.read(plan, distance);
            // Audit separately from the measured trials. Zero = inventory, -1 = matched.
            if (vanilla) trial(flight, candidates, false, 0, true);
            else {
                var dh = trial(flight, patches, true, 0, true, pairing.eligibility().dh());
                var own = trial(flight, candidates, false, 0, true, pairing.eligibility().own());
                joined(flight, pairing.eligibility(), dh, own);
            }
            if (!vanilla) {
                trial(flight, paired, true, -1, true);
                trial(flight, pairedOwn, false, -1, true);
            }
            for (int pair = -2; pair <= pairs; pair++) {
                boolean firstDh = pair % 2 != 0;
                if (!vanilla && firstDh) trial(flight, paired, true, pair, false);
                trial(flight, pairedOwn, false, pair, false);
                if (!vanilla && !firstDh) trial(flight, paired, true, pair, false);
            }
        }
    }
}
