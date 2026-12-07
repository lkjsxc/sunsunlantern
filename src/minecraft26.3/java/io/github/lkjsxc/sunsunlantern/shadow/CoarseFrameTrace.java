package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseDependencies;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.CoarseWitness;
import io.github.lkjsxc.sunsunlantern.core.CoarseWitness.Light;
import io.github.lkjsxc.sunsunlantern.core.CoarseWitness.Point;
import io.github.lkjsxc.sunsunlantern.core.CoarseWitness.Rgb;
import io.github.lkjsxc.sunsunlantern.core.CoarseWitness.State;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Optional CPU publication trace. Components precede texture/tint/exposure/fog.
 * The *_gpu_incident_* columns decode uploaded half floats, not GPU readback.
 * Upload/GPU byte counts cover texture payloads. CPU bytes estimate retained storage,
 * not a complete heap upper bound or worker peak. Unknown mesh fallback is never estimated here. */
final class CoarseFrameTrace {
    record Endpoint(long ticket, long epoch, long startedNs, Sun sun, Quality quality, List<Light> values) {}

    /** Owned by the render thread until record(), then exclusively by the writer. Negative metrics are unavailable. */
    static final class Frame {
        long number, time, interval;
        double cameraX, cameraY, cameraZ;
        Quality quality;
        Sun requestedSun; // Issued near-owner Sun, paired with nearGeneration.
        long nearGeneration = -1, workerTicket = -1, workerStartedNs = -1;
        long workerNs = -1, workerSliceNs = -1, workerSlices = -1, workerMaxSliceNs = -1, encodeNs = -1;
        long captureNs = -1, geometryRevision = -1, sourceRevision = -1, revocationRevision = -1;
        int copiedSections = -1, sharedSections = -1, knownSections = -1, receiverSections = -1, requestedSections = -1;
        long uploadBytes = -1, cpuBytes = -1, captureBytes = -1, gpuBytes = -1;
        float blend = 1;
        boolean prepared, bound, published, complete, replacementPending;
        private Endpoint current, previous;
        private boolean[] known;
        private CoarseDependencies.Coverage.State[] currentState, previousState;
        private Light[] currentLight, previousLight;

        void capture(CoarseScene.Stats stats) {
            if (stats == null) return;
            captureNs = stats.captureNs();
            copiedSections = stats.capturedSections();
            sharedSections = stats.sharedSections();
            knownSections = stats.knownSections();
            receiverSections = stats.receiverSections();
            requestedSections = stats.requestedSections();
            geometryRevision = stats.geometryRevision();
            sourceRevision = stats.sourceRevision();
            revocationRevision = stats.revocationRevision();
        }
    }

    private final Path target, partial;
    private final CoarseWitness.Selection selection;
    private final boolean[] seenAvailable, seenLight, wasSettled;
    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(64);
    private final Frame stop = new Frame();
    private final Thread writer;
    private long frames, previousTime, witnessEpoch = Long.MIN_VALUE;
    private volatile boolean failed, closing;

    static CoarseFrameTrace open() {
        String file = System.getProperty("sunsunlantern.giCoarseTrace");
        if (file == null || file.isBlank()) return null;
        try {
            var points = new ArrayList<Point>();
            String specification = System.getProperty("sunsunlantern.giCoarsePoints", "").trim();
            if (!specification.isEmpty()) for (String item : specification.split(";", -1)) {
                String[] fields = item.trim().split(",", -1);
                if (fields.length != 4) throw new IllegalArgumentException("giCoarsePoints requires x,y,z,normal;...");
                points.add(new Point(Integer.parseInt(fields[0].trim()), Integer.parseInt(fields[1].trim()),
                    Integer.parseInt(fields[2].trim()), Integer.parseInt(fields[3].trim())));
            }
            Path target = Path.of(file).toAbsolutePath();
            Files.createDirectories(target.getParent());
            if (Files.exists(target)) throw new IOException("Coarse trace already exists: " + target);
            return new CoarseFrameTrace(target, points);
        } catch (IOException | RuntimeException failure) {
            LanternClient.LOGGER.error("Cannot start coarse GI trace", failure);
            return null;
        }
    }

    private CoarseFrameTrace(Path target, List<Point> points) throws IOException {
        this.target = target;
        partial = target.resolveSibling(target.getFileName() + ".partial");
        selection = new CoarseWitness.Selection(points);
        seenAvailable = new boolean[points.size()];
        seenLight = new boolean[points.size()];
        wasSettled = new boolean[points.size()];
        BufferedWriter output = Files.newBufferedWriter(partial, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        writer = Thread.ofPlatform().name("Sunsun Lantern coarse trace").daemon(true).unstarted(() -> write(output));
        try {
            writer.start();
        } catch (RuntimeException failure) {
            output.close();
            throw failure;
        }
    }

    /** Call once when a completed GPU endpoint is published, only when open() returned non-null. */
    Endpoint endpoint(long ticket, long epoch, long startedNs, CoarseField.Snapshot snapshot, CoarseAtlas atlas) {
        if (failed || closing || snapshot == null || atlas == null) return null;
        try {
            return new Endpoint(ticket, epoch, startedNs, snapshot.sun(), snapshot.quality(),
                selection.capture(snapshot, atlas));
        } catch (RuntimeException failure) {
            fail("Cannot select coarse GI witnesses", failure);
            return null;
        }
    }

    Frame begin(long now, double cameraX, double cameraY, double cameraZ, Quality quality) {
        if (failed || closing) return null;
        var frame = new Frame();
        frame.number = ++frames; frame.time = now;
        frame.interval = previousTime == 0 ? 0 : now - previousTime;
        previousTime = now;
        frame.cameraX = cameraX; frame.cameraY = cameraY; frame.cameraZ = cameraZ; frame.quality = quality;
        return frame;
    }

    void record(Frame frame, CoarseScene.Snapshot capture, Endpoint current, Endpoint previous,
                CoarseDependencies.Coverage currentCoverage, CoarseDependencies.Coverage previousCoverage) {
        if (frame == null || failed || closing) return;
        try {
            frame.current = current; frame.previous = previous;
            if (!selection.points().isEmpty()) {
                frame.known = new boolean[selection.points().size()];
                frame.currentState = new CoarseDependencies.Coverage.State[frame.known.length];
                frame.previousState = new CoarseDependencies.Coverage.State[frame.known.length];
                frame.currentLight = new Light[frame.known.length];
                frame.previousLight = new Light[frame.known.length];
                for (int i = 0; i < frame.known.length; i++) {
                    var point = selection.points().get(i);
                    int x = point.x() >> 4, y = point.y() >> 4, z = point.z() >> 4;
                    frame.known[i] = capture != null && capture.knownSection(x, y, z);
                    frame.currentState[i] = endpointState(frame.known[i], currentCoverage, point);
                    frame.previousState[i] = endpointState(frame.known[i], previousCoverage, point);
                    frame.currentLight[i] = endpointLight(current, i, frame.currentState[i], currentCoverage, point);
                    frame.previousLight[i] = endpointLight(previous, i, frame.previousState[i], previousCoverage, point);
                }
            }
            if (!queue.offer(frame)) fail("Coarse GI trace writer fell behind at frame " + frame.number, null);
        } catch (RuntimeException failure) {
            fail("Cannot record coarse GI trace frame", failure);
        }
    }

    private static CoarseDependencies.Coverage.State endpointState(boolean known,
                                                                  CoarseDependencies.Coverage coverage, Point point) {
        if (!known) return CoarseDependencies.Coverage.State.MISSING;
        return coverage == null ? CoarseDependencies.Coverage.State.FULL
            : coverage.state(point.x(), point.y(), point.z(), point.normal());
    }

    private static Light endpointLight(Endpoint endpoint, int index, CoarseDependencies.Coverage.State state,
                                       CoarseDependencies.Coverage coverage, Point point) {
        if (endpoint == null || state == CoarseDependencies.Coverage.State.MISSING) return null;
        Light light = endpoint.values.get(index);
        if (state == CoarseDependencies.Coverage.State.CELESTIAL) return light == null ? null : light.celestial();
        return coverage == null ? light : coverage.sourceEditedLight(light, point);
    }

    private void fail(String message, Throwable failure) {
        failed = true;
        if (failure == null) LanternClient.LOGGER.error("{}; recording remains incomplete at {}", message, partial);
        else LanternClient.LOGGER.error(message + "; recording remains incomplete at " + partial, failure);
    }

    private void write(BufferedWriter output) {
        try {
            try (output) {
                output.write(header());
                output.newLine();
                while (true) {
                    Frame frame = queue.take();
                    if (frame == stop) break;
                    writeFrame(output, frame);
                    if ((frame.number & 31) == 0) output.flush();
                }
            }
            if (!failed) {
                Files.move(partial, target);
                LanternClient.LOGGER.info("Coarse GI trace complete: {} prepared frames in {}", frames, target);
            }
        } catch (IOException | RuntimeException | InterruptedException failure) {
            fail("Coarse GI trace writer stopped", failure);
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
        } finally {
            queue.clear();
        }
    }

    private static String header() {
        var row = new Row();
        row.names("frame,time_ns,interval_ns,quality,camera_x,camera_y,camera_z,prepared,bound,published,worker_complete,replacement_pending,"
            + "near_celestial_generation,current_ticket,current_epoch,current_started_ns,previous_ticket,previous_epoch,previous_started_ns,blend,"
            + "geometry_revision,source_revision,revocation_revision,capture_ns,copied_sections,shared_sections,known_sections,receiver_sections,requested_sections,"
            + "worker_ticket,worker_started_ns,worker_total_ns,worker_last_slice_ns,worker_slice_count,worker_max_slice_ns,worker_encode_ns,"
            + "texture_upload_bytes,retained_cpu_bytes_estimate,capture_referenced_bytes,gpu_texture_bytes");
        for (String endpoint : new String[]{"requested", "current", "previous"}) {
            for (String field : new String[]{"x", "y", "z", "power", "red", "green", "blue", "sky_power", "sky_red", "sky_green", "sky_blue"}) {
                row.add(endpoint + "_source_" + field);
            }
        }
        row.names("point,x,y,z,normal,distance_chebyshev,known,state,first_available,first_light,settled,settled_now");
        for (String endpoint : new String[]{"display", "current", "previous"}) {
            for (String component : new String[]{"sun", "sky", "emitter_residual", "bounce1", "bounce_higher", "incident", "self_emission", "gpu_incident"}) {
                for (String channel : new String[]{"r", "g", "b"}) row.add(endpoint + "_" + component + "_" + channel);
            }
            row.add(endpoint + "_sky_visibility"); row.add(endpoint + "_sky_class"); row.add(endpoint + "_sun_visible");
        }
        return row.toString();
    }

    private void writeFrame(BufferedWriter output, Frame frame) throws IOException {
        var prefix = new Row();
        prefix.add(frame.number); prefix.add(frame.time); prefix.add(frame.interval); prefix.add(frame.quality);
        prefix.add(frame.cameraX); prefix.add(frame.cameraY); prefix.add(frame.cameraZ);
        prefix.add(frame.prepared); prefix.add(frame.bound); prefix.add(frame.published); prefix.add(frame.complete); prefix.add(frame.replacementPending);
        prefix.metric(frame.nearGeneration);
        endpointIdentity(prefix, frame.current); endpointIdentity(prefix, frame.previous);
        prefix.add(frame.blend);
        prefix.metric(frame.geometryRevision); prefix.metric(frame.sourceRevision); prefix.metric(frame.revocationRevision);
        prefix.metric(frame.captureNs); prefix.metric(frame.copiedSections); prefix.metric(frame.sharedSections);
        prefix.metric(frame.knownSections); prefix.metric(frame.receiverSections); prefix.metric(frame.requestedSections);
        prefix.metric(frame.workerTicket); prefix.metric(frame.workerStartedNs); prefix.metric(frame.workerNs);
        prefix.metric(frame.workerSliceNs); prefix.metric(frame.workerSlices); prefix.metric(frame.workerMaxSliceNs); prefix.metric(frame.encodeNs);
        prefix.metric(frame.uploadBytes); prefix.metric(frame.cpuBytes); prefix.metric(frame.captureBytes); prefix.metric(frame.gpuBytes);
        source(prefix, frame.requestedSun);
        source(prefix, frame.current == null ? null : frame.current.sun);
        source(prefix, frame.previous == null ? null : frame.previous.sun);
        if (selection.points().isEmpty()) {
            var row = new Row(prefix);
            for (int i = 0; i < 7; i++) row.add(null);
            row.add("metrics");
            for (int i = 0; i < 4; i++) row.add(null);
            light(row, null); light(row, null); light(row, null);
            output.write(row.toString()); output.newLine();
            return;
        }
        long epoch = frame.current != null ? frame.current.epoch : frame.previous != null ? frame.previous.epoch : witnessEpoch;
        if (epoch != witnessEpoch) {
            java.util.Arrays.fill(seenAvailable, false);
            java.util.Arrays.fill(seenLight, false);
            java.util.Arrays.fill(wasSettled, false);
            witnessEpoch = epoch;
        }
        for (int i = 0; i < selection.points().size(); i++) {
            var point = selection.points().get(i);
            Light current = frame.currentLight[i];
            Light previous = frame.previousLight[i];
            var displayed = CoarseWitness.displayed(current, previous, frame.known[i], frame.blend);
            State state = displayed.state();
            if (state == State.SOLVED && frame.replacementPending) state = State.RETAINED;
            boolean currentOnlyCelestial = current != null && frame.currentState[i] == CoarseDependencies.Coverage.State.CELESTIAL;
            boolean previousOnlyCelestial = previous != null && frame.previousState[i] == CoarseDependencies.Coverage.State.CELESTIAL;
            if (currentOnlyCelestial && (previous == null || previousOnlyCelestial) || current == null && previousOnlyCelestial)
                state = State.CELESTIAL;
            boolean available = displayed.light() != null;
            boolean positive = available && displayed.light().positive();
            boolean settled = state == State.SOLVED && !frame.replacementPending;
            var row = new Row(prefix);
            row.add(i); row.add(point.x()); row.add(point.y()); row.add(point.z()); row.add(point.normal());
            row.add(point.distance(frame.cameraX, frame.cameraY, frame.cameraZ)); row.add(frame.known[i]); row.add(state);
            row.add(available && !seenAvailable[i]); row.add(positive && !seenLight[i]);
            row.add(settled); row.add(settled && !wasSettled[i]);
            seenAvailable[i] |= available; seenLight[i] |= positive; wasSettled[i] = settled;
            light(row, displayed.light()); light(row, current); light(row, previous);
            output.write(row.toString()); output.newLine();
        }
    }

    private static void endpointIdentity(Row row, Endpoint endpoint) {
        if (endpoint == null) { row.add(null); row.add(null); row.add(null); return; }
        row.add(endpoint.ticket); row.add(endpoint.epoch); row.add(endpoint.startedNs);
    }

    private static void source(Row row, Sun sun) {
        if (sun == null) { for (int i = 0; i < 11; i++) row.add(null); return; }
        row.add(sun.x()); row.add(sun.y()); row.add(sun.z()); row.add(sun.power());
        row.add(sun.red()); row.add(sun.green()); row.add(sun.blue()); row.add(sun.skyPower());
        row.add(sun.skyRed()); row.add(sun.skyGreen()); row.add(sun.skyBlue());
    }

    private static void light(Row row, Light light) {
        if (light == null) { for (int i = 0; i < 27; i++) row.add(null); return; }
        rgb(row, light.sun()); rgb(row, light.sky()); rgb(row, light.emitter()); rgb(row, light.firstBounce());
        rgb(row, light.higherBounce()); rgb(row, light.incident()); rgb(row, light.emission()); rgb(row, light.gpuIncident());
        row.add(light.skyVisibility()); row.add(light.skyClass()); row.add(light.sunlit());
    }

    private static void rgb(Row row, Rgb rgb) { row.add(rgb.r()); row.add(rgb.g()); row.add(rgb.b()); }

    private static final class Row {
        private final StringBuilder text;
        private int columns;
        Row() { text = new StringBuilder(1536); }
        Row(Row prefix) { text = new StringBuilder(prefix.text); columns = prefix.columns; }
        private void separator() { if (columns++ > 0) text.append(','); }
        void add(Object value) { separator(); if (value != null) text.append(value); }
        void add(long value) { separator(); text.append(value); }
        void add(double value) { separator(); text.append(value); }
        void add(float value) { separator(); text.append(value); }
        void add(boolean value) { separator(); text.append(value); }
        void metric(long value) { if (value < 0) add(null); else add(value); }
        void names(String names) { for (String name : names.split(",")) add(name); }
        @Override public String toString() { return text.toString(); }
    }

    void close() {
        if (closing) return;
        closing = true;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            while (writer.isAlive() && !queue.offer(stop, 100, TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() >= deadline) break;
            }
            long remaining = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
            writer.join(remaining);
            if (writer.isAlive()) {
                fail("Timed out closing coarse GI trace", null);
                writer.interrupt();
            }
        } catch (InterruptedException interrupted) {
            fail("Interrupted closing coarse GI trace", interrupted);
            writer.interrupt();
            Thread.currentThread().interrupt();
        }
    }
}
