package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.core.FarOptics.DiffuseTier;
import io.github.lkjsxc.sunsunlantern.core.FarOptics.CollarFrame;
import io.github.lkjsxc.sunsunlantern.core.GiTracePlane;
import io.github.lkjsxc.sunsunlantern.core.GiDisplayHistory;
import io.github.lkjsxc.sunsunlantern.core.SunDetail;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.concurrent.ArrayBlockingQueue;
import net.minecraft.client.multiplayer.ClientLevel;

/** Opt-in proof harness. The writer replays accepted packed texture ranges in submission order. */
final class GiFrameTrace {
    private record Span(short[] upward, int x, int row) {}
    private record DetailPatch(int face, short[] layers) {}

    static final class Frame {
        long number, time, interval, workerNs = -1, uploadNs = -1, visibility = -1, source = -1;
        int bands, cells, radianceBytes, radianceWrites, maskBytes, sweep = -1, workerSweeps = -1;
        String event, emitterChange = "NONE";
        DiffuseTier tier;
        Domain domain;
        CollarFrame collar;
        double cameraX, cameraY, cameraZ;
        float displayClock, displayPhase;
        final float[] tags = new float[GiDisplayHistory.SUN_GROUPS], weights = new float[GiDisplayHistory.SUN_GROUPS];
        final Sun[] detailSuns = new Sun[SunDetail.KEYS];
        final SunDetail.Region[] detailRegions = new SunDetail.Region[SunDetail.KEYS];
        long detailRays = -1, detailCandidates = -1, detailCertified = -1, coreBytes = -1;
        long sunReuses, clearedSunFaces, clearedSunWords, historyDetailBytes, memoryNs;
        int mixedFaces = -1;
        ArrayList<DetailPatch> detailPatches;
        boolean changing, bound, sunChange, geometryChange, recentered, complete;
        ArrayList<Span> spans;
        byte[] mask;
    }

    private static final Frame STOP = new Frame();
    private final int size, x0, y, z0, width, depth;
    private final Path target;
    private final GiTracePlane plane;
    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(64);
    private final Thread writer;
    private Frame frame;
    private ClientLevel world;
    private long frames, previousTime;
    private volatile boolean failed;

    static GiFrameTrace open(int size) {
        String path = System.getProperty("sunsunlantern.giTrace");
        if (path == null || path.isBlank()) return null;
        try {
            String[] grid = System.getProperty("sunsunlantern.giTraceGrid", "").split(",", -1);
            if (grid.length != 3 && grid.length != 5) {
                throw new IllegalArgumentException("Set -Dsunsunlantern.giTraceGrid=x,y,z[,width,depth] (receiver block coordinates)");
            }
            int x = Integer.parseInt(grid[0]), y = Integer.parseInt(grid[1]), z = Integer.parseInt(grid[2]);
            int width = grid.length == 5 ? Integer.parseInt(grid[3]) : 16;
            int depth = grid.length == 5 ? Integer.parseInt(grid[4]) : 16;
            if (width < 1 || width > size || depth < 1 || depth > size) {
                throw new IllegalArgumentException("Trace dimensions must be between 1 and " + size);
            }
            Path target = Path.of(path).toAbsolutePath();
            Files.createDirectories(target.getParent());
            if (Files.exists(target)) throw new IOException("Trace already exists: " + target);
            return new GiFrameTrace(size, x, y, z, width, depth, target);
        } catch (IOException | RuntimeException failure) {
            LanternClient.LOGGER.error("Cannot start GI trace", failure);
            return null;
        }
    }

    private GiFrameTrace(int size, int x, int y, int z, int width, int depth, Path target) {
        this.size = size;
        x0 = x;
        this.y = y;
        z0 = z;
        this.width = width;
        this.depth = depth;
        this.target = target;
        plane = new GiTracePlane(size, y);
        writer = Thread.ofPlatform().name("Sunsun Lantern GI trace").daemon(true).start(this::write);
    }

    Frame begin(ClientLevel level, DiffuseTier tier, double cameraX, double cameraY, double cameraZ) {
        if (failed || level == null) return null;
        frame = new Frame();
        frame.number = ++frames;
        frame.time = System.nanoTime();
        frame.interval = level == world ? frame.time - previousTime : 0;
        frame.event = level == world ? "" : "join";
        previousTime = frame.time;
        world = level;
        frame.tier = tier;
        frame.cameraX = cameraX;
        frame.cameraY = cameraY;
        frame.cameraZ = cameraZ;
        return frame;
    }

    void radiance(ShortBuffer packed, int atlasX, int row, int width) {
        if (frame == null) return;
        short[] upward = plane.capture(packed, row, width);
        if (upward == null) return;
        if (frame.spans == null) frame.spans = new ArrayList<>();
        frame.spans.add(new Span(upward, atlasX, row));
    }

    void detailPatch(int face, short[] layers) {
        if (frame == null) return;
        if (frame.detailPatches == null) frame.detailPatches = new ArrayList<>();
        frame.detailPatches.add(new DetailPatch(face, layers.clone()));
    }

    void mask(ByteBuffer pixels) {
        if (frame == null) return;
        frame.mask = new byte[size * size];
        pixels.get(Math.floorMod(y, size) * size * size, frame.mask);
    }

    void end(boolean bound) {
        if (frame == null) return;
        frame.bound = bound;
        if (!queue.offer(frame)) {
            failed = true;
            LanternClient.LOGGER.error("GI trace writer fell behind at frame {}; recording is incomplete", frame.number);
        }
        frame = null;
    }

    private void write() {
        // A run interrupted or truncated must never look like a completed trace.
        Path partial = target.resolveSibling(target.getFileName() + ".partial");
        try {
            try (BufferedWriter out = Files.newBufferedWriter(partial, StandardOpenOption.CREATE_NEW)) {
                out.write("frame,time_ns,interval_ns,event,quality,domain_x,domain_y,domain_z,bands,sweep,worker_ns,upload_ns,"
                    + "x,y,z,state,center_y,mean_y,coverage,bounce1_y,bounce2_y,center_r,center_g,center_b,"
                    + "target_center_y,target_mean_y,local_center_y,local_mean_y,transition_coverage,transition_weight,displayed_target_indirect_y,detail_word,previous_detail_word,detail_fade,previous_detail_fade,detail_mean_difference,previous_detail_mean_difference,display_clock,display_phase,"
                    + "bound,sun_change,geometry_change,emitter_change,recentered,visibility,source,cells,worker_sweeps,complete,radiance_bytes,radiance_writes,mask_bytes,changing_pipeline,detail_rays,detail_candidates,detail_certified,mixed_faces,core_bytes,history_detail_bytes,sun_key_reuses,cleared_sun_faces,cleared_sun_words,memory_accounting_ns,collar_before_x,collar_before_y,collar_before_z,collar_after_x,collar_after_y,collar_after_z,collar_progress\n");
                while (true) {
                    Frame f = queue.take();
                    if (f == STOP) break;
                    if (f.spans != null) for (Span span : f.spans) {
                        plane.radiance(span.upward(), span.x(), span.row());
                    }
                    // Key retirement follows this draw's accepted spans, before its uniform snapshot.
                    if (f.detailPatches != null) for (DetailPatch patch : f.detailPatches) plane.detailPatch(patch.face(), patch.layers());
                    if (f.mask != null) plane.maskSlice(f.mask);
                    writeFrame(out, f);
                    out.flush();
                }
            }
            if (!failed) {
                Files.move(partial, target);
                LanternClient.LOGGER.info("GI trace complete: {} world frames in {}", frames, target);
            }
        } catch (IOException | RuntimeException | InterruptedException failure) {
            failed = true;
            LanternClient.LOGGER.error("GI trace incomplete at {}", partial, failure);
        }
    }

    private void writeFrame(BufferedWriter out, Frame f) throws IOException {
        String origin = f.domain == null ? ",," : f.domain.x() + "," + f.domain.y() + "," + f.domain.z();
        String prefix = f.number + "," + f.time + "," + f.interval + "," + f.event + "," + f.tier + "," + origin
            + "," + f.bands + "," + f.sweep + "," + f.workerNs + "," + f.uploadNs + ",";
        String suffix = "," + f.displayClock + "," + f.displayPhase + "," + f.bound + "," + f.sunChange + "," + f.geometryChange + "," + f.emitterChange + ","
            + f.recentered + "," + f.visibility + "," + f.source + "," + f.cells + "," + f.workerSweeps + "," + f.complete
            + "," + f.radianceBytes + "," + f.radianceWrites + "," + f.maskBytes + "," + f.changing
            + "," + f.detailRays + "," + f.detailCandidates + "," + f.detailCertified + "," + f.mixedFaces
            + "," + f.coreBytes + "," + f.historyDetailBytes + "," + f.sunReuses + "," + f.clearedSunFaces + "," + f.clearedSunWords + "," + f.memoryNs + collarColumns(f.collar) + "\n";
        plane.collar(f.collar);
        plane.sunRelease(f.tags, f.weights);
        plane.detailSuns(f.detailSuns);
        plane.detailRegions(f.detailRegions);
        for (int dz = 0; dz < depth; dz++) {
            for (int dx = 0; dx < width; dx++) {
                int x = x0 + dx, z = z0 + dz;
                var s = plane.sample(f.domain, x, z, f.cameraX, f.cameraY, f.cameraZ, f.displayPhase);
                out.write(prefix);
                out.write(x + "," + y + "," + z + "," + s.state() + ",");
                if (Float.isNaN(s.centerY())) {
                    out.write(",,0,,,,,"); // unavailable legacy samples, coverage zero
                    out.write(",".repeat(7)); // unavailable presentation/target fields
                } else {
                    out.write(s.centerY() + "," + s.meanY() + "," + s.coverage() + "," + s.bounce1Y()
                        + "," + s.bounce2Y() + "," + s.red() + "," + s.green() + "," + s.blue()
                        + "," + s.targetCenterY() + "," + s.targetMeanY() + "," + s.localCenterY() + "," + s.localMeanY()
                        + "," + s.transitionCoverage() + "," + s.transitionWeight() + "," + s.displayedTargetIndirectY());
                }
                out.write("," + plane.detailWord(x, z, false) + "," + plane.detailWord(x, z, true)
                    + "," + plane.detailFade(x, z, false) + "," + plane.detailFade(x, z, true)
                    + "," + plane.detailMeanDifference(x, z, false) + "," + plane.detailMeanDifference(x, z, true));
                out.write(suffix);
            }
        }
    }

    private static String collarColumns(CollarFrame collar) {
        if (collar == null) return ",,,,,,,";
        var a = collar.before();
        var b = collar.after();
        return "," + a.x() + "," + a.y() + "," + a.z()
            + "," + b.x() + "," + b.y() + "," + b.z() + "," + collar.progress();
    }

    void close() {
        try {
            // An I/O failure can terminate the consumer while its queue still contains frames.
            while (writer.isAlive() && !queue.offer(STOP, 100, java.util.concurrent.TimeUnit.MILLISECONDS)) {}
            writer.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LanternClient.LOGGER.error("Interrupted while closing GI trace {}", target);
        }
    }
}
