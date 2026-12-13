package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;

/** Explicit development harness. No event subscription or pipeline registration in normal launches.
 * A plan line is "fixture bits K samples batch". Zero samples requests an untimed readback.
 * Negative K is the paired baseline. Batch > 1 only measures consecutive isolated GPU spans. */
final class ContinuousGiProbe implements AutoCloseable {
    private static final int WARMUP = 120, RING = 128, STRIDE = 10;
    private static final Path OUTPUT = Path.of("continuous-gi");
    private static final String PLAN = System.getProperty("sunsunlantern.giProbePlan");
    private static final int DELAY = Integer.getInteger("sunsunlantern.giProbeDelay", 5);
    private final List<Job> jobs;
    private final Sample[] ring = new Sample[RING];
    private final BufferedWriter trace;
    private int head, queued, index, issued, missed;
    private long generation, frame, started, previous, prepared;
    private GpuQueryPool queries;
    private GpuFence fence;
    private double period;
    private ContinuousGi fixture;
    private Job current;
    private CompletableFuture<ContinuousGiCodec.Data> building;
    private ContinuousGi.Submission read;
    private boolean finished;

    record Job(String name, int bits, int k, int samples, int batch) {
        Job {
            if (bits != 16 && bits != 32 || k < -1 || k > 8 || samples < 0 || samples > 10000
                || batch < 1 || batch > 24 || samples == 0 && (batch != 1 || k < 0))
                throw new IllegalArgumentException("invalid probe plan");
        }
        static Job parse(String line) {
            String[] fields = line.strip().split("\\s+");
            if (fields.length != 5) throw new IllegalArgumentException(line);
            return new Job(fields[0], Integer.parseInt(fields[1]), Integer.parseInt(fields[2]),
                Integer.parseInt(fields[3]), Integer.parseInt(fields[4]));
        }
        boolean diagnostic() { return samples == 0; }
        int total() { return diagnostic() ? 3 : samples + WARMUP; }
        boolean sameFixture(Job other) {
            return other != null && other.name.equals(name) && other.bits == bits && diagnostic() == other.diagnostic();
        }
    }

    private record Sample(long frame, int ordinal, long begin, long cpu, long interval) {}

    static void install() {
        try {
            var probe = new ContinuousGiProbe();
            LevelRenderEvents.END_MAIN.register(context -> probe.tick());
            ClientLifecycleEvents.CLIENT_STOPPING.register(client -> probe.close());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private ContinuousGiProbe() throws IOException {
        jobs = PLAN == null ? List.of(new Job("quad", 16, 3, 0, 1))
            : Files.readAllLines(Path.of(PLAN)).stream().map(Job::parse).toList();
        Files.createDirectories(OUTPUT);
        trace = Files.newBufferedWriter(OUTPUT.resolve("trace.tsv"));
        trace.write("job\tframe\tordinal\tbegin_ns\tsubmit_ns\tinterval_ns\tprimary_ns\ttransfer_ns\ttotal_ns\tpasses_ns\n");
    }

    private void tick() {
        if (finished) return;
        try {
            advance();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void advance() throws IOException {
        long now = System.nanoTime();
        if (started == 0) started = now;
        if (now - started < DELAY * 1_000_000_000L) return;
        if (queries == null) {
            var device = RenderSystem.getDevice();
            var info = device.getDeviceInfo();
            var limits = info.limits();
            period = info.timestampPeriod();
            if (!(period > 0 && Double.isFinite(period))) throw new IllegalStateException("no timestamp period");
            queries = device.createTimestampQueryPool(RING * STRIDE);
            Files.writeString(OUTPUT.resolve("device.txt"), info.backendName() + " " + info.name() + " "
                + info.driverInfo() + " nsPerTick=" + period + " " + limits + " int="
                + limits.maxTextureSizeForFormat(GpuFormat.RGBA32_SINT) + " fp16="
                + limits.maxTextureSizeForFormat(GpuFormat.RGBA16_FLOAT) + " fp32="
                + limits.maxTextureSizeForFormat(GpuFormat.RGBA32_FLOAT) + " debug=" + device.isDebuggingEnabled()
                + " heap=" + Runtime.getRuntime().maxMemory() + "\n");
        }
        if (current == null) {
            if (index == jobs.size()) {
                close();
                Files.writeString(OUTPUT.resolve("done"), index + "\n");
                if (PLAN != null) Minecraft.getInstance().stop();
                return;
            }
            current = jobs.get(index);
            issued = missed = 0;
            previous = 0;
            if (fixture == null) {
                prepared = now;
                String name = current.name;
                building = CompletableFuture.supplyAsync(() -> ContinuousGiFixtures.build(name, false));
            }
        }
        if (building != null) {
            if (!building.isDone()) return;
            long upload = System.nanoTime();
            var data = building.join();
            fixture = new ContinuousGi(data, ++generation, current.bits == 16, current.diagnostic());
            building = null;
            LanternClient.LOGGER.info("GI fixture {} generation={} id={} hash={} shape={} active={} degree={} q={} packedQ={} peak={} bytes={} upload={} prepare_ns={} encode_ns={}",
                current.name, generation, data.id(), data.digest(), data.layout(), data.active(), data.degree(), data.q(),
                data.packedQ(), data.peak(), data.layout().residentBytes(current.bits == 16), data.layout().uploadBytes(),
                upload - prepared, System.nanoTime() - upload);
            return;
        }
        drain();
        if (read != null) {
            byte[] result = fixture.poll(read);
            if (result == null) return;
            String file = index + "-" + (issued - 1);
            Files.write(OUTPUT.resolve(file + ".bin"), result);
            Files.writeString(OUTPUT.resolve(file + ".txt"), fixture.data.digest() + " " + read.key()
                + " generation=" + generation + " bank=" + read.bank() + " K=" + read.iterations()
                + " bits=" + current.bits + "\n");
            read = null;
        }
        if (fence != null) {
            if (queued != 0 || !fence.awaitCompletion(0)) return;
            fence.close();
            fence = null;
            trace.flush();
            LanternClient.LOGGER.info("GI finished {} {} issued={} missed={} generation={}", index, current,
                issued, missed, generation);
            if (++index == jobs.size() || !current.sameFixture(jobs.get(index))) {
                fixture.close();
                fixture = null;
            }
            current = null;
            return;
        }
        long interval = previous == 0 ? 0 : now - previous;
        previous = now;
        int count = Math.min(current.batch, current.total() - issued);
        for (int i = 0; i < count; i++) submit(i == 0 ? interval : 0);
        if (issued == current.total()) fence = RenderSystem.getDevice().createCommandEncoder().createFence();
    }

    private void submit(long interval) throws IOException {
        int slot = (head + queued) % RING;
        boolean instrument = queued < RING && current.k >= 0;
        long begin = System.nanoTime();
        frame++;
        if (current.k >= 0) {
            var result = fixture.evaluate(frame, current.k, !current.diagnostic() || issued != 1,
                instrument ? queries : null, slot * STRIDE);
            if (current.diagnostic()) read = result;
        }
        long elapsed = System.nanoTime() - begin;
        var sample = new Sample(frame, current.diagnostic() ? issued : issued - WARMUP, begin, elapsed, interval);
        issued++;
        if (instrument) {
            ring[slot] = sample;
            queued++;
        } else {
            if (current.k >= 0) missed++;
            write(sample, -1, -1, "");
        }
    }

    private void drain() throws IOException {
        while (queued > 0) {
            int start = head * STRIDE;
            if (queries.getValue(start + current.k + 1).isEmpty()) break;
            var times = queries.getValues(start, current.k + 2);
            for (var time : times) if (time.isEmpty()) return;
            var passes = new StringBuilder();
            for (int i = 2; i < times.length; i++) {
                if (i > 2) passes.append(',');
                passes.append(nanos(times[i].getAsLong() - times[i - 1].getAsLong()));
            }
            write(ring[head], nanos(times[1].getAsLong() - times[0].getAsLong()),
                nanos(times[times.length - 1].getAsLong() - times[1].getAsLong()), passes.toString());
            ring[head] = null;
            head = (head + 1) % RING;
            queued--;
        }
    }

    private long nanos(long ticks) {
        if (ticks < 0) throw new IllegalStateException("nonmonotonic GPU clock");
        return Math.round(ticks * period);
    }

    private void write(Sample sample, long primary, long transfer, String passes) throws IOException {
        trace.write(index + "\t" + sample.frame + "\t" + sample.ordinal + "\t" + sample.begin + "\t"
            + sample.cpu + "\t" + sample.interval + "\t" + primary + "\t" + transfer + "\t"
            + (primary + transfer) + "\t" + passes + "\n");
    }

    @Override public void close() {
        if (finished) return;
        finished = true;
        if (fence != null) fence.close();
        if (fixture != null) fixture.close();
        if (queries != null) queries.close();
        try {
            trace.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
