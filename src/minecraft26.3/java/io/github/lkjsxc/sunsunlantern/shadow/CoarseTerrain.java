package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.InspectionLayer;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.atmosphere.ViewCelestial;
import io.github.lkjsxc.sunsunlantern.core.CelestialUniforms;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseDependencies;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.GiDisplayHistory;
import io.github.lkjsxc.sunsunlantern.core.GiCelestialAdmission;
import io.github.lkjsxc.sunsunlantern.core.GiCelestialAdmission.Source;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.LockSupport;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/** Shared voxel transport with fewer radiance samples. Replacement uploads retain
 * the previous complete world-face table, including exactly black receivers. */
public final class CoarseTerrain {
    public static final BindGroupLayout LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternCoarse", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternCoarseKeys", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternCoarseLight", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternCoarsePreviousKeys", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternCoarsePreviousLight", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternCoarseKnown", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternCoarseTileKeys", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternCoarseTileLight", UniformType.COMBINED_IMAGE_SAMPLER).build();
    private static final CoarseScene CAPTURE = new CoarseScene();
    private static final CoarseFrameTrace TRACE = CoarseFrameTrace.open();
    private static CoarseFrameTrace.Frame traceFrame;
    private static CoarseScene.Snapshot traceCapture;
    private static CoarseFrameTrace.Endpoint traceCurrent, tracePrevious;
    private static CoarseDependencies.Coverage traceCurrentCoverage, tracePreviousCoverage;
    private static long uploadedBytes;
    private static boolean published;
    private static final boolean TIMING = Boolean.getBoolean("sunsunlantern.giTiming");
    private static final long SLICE_NS = 500_000;
    private static final Executor WORKER = Executors.newSingleThreadExecutor(task -> {
        var thread = new Thread(task, "Sunsun Lantern coarse diffuse field");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 2);
        return thread;
    });
    private static final int UPLOAD_ROWS = 8;
    private static final int MOVING_UPLOAD_ROWS = 48;
    private static final long MOVING_UPLOAD_INTERVAL_NS = 800_000_000;
    private static final int RETAINED_VIEW_MARGIN = 16;
    private static final long MOTION_GRACE_NS = 350_000_000;
    private static final long MOVING_WORKER_PAUSE_NS = 200_000;
    private static volatile boolean paceWorker;
    private static final int MASK_WIDTH = 512;
    private static ClientLevel world;
    private static long epoch, sequence;
    private static boolean knownDirty;
    private static Atlas knownCurrent, knownPrevious;
    private static double displayClock, geometryTransitionStart;
    private static GiDisplayHistory.Release transition;
    private static final GiCelestialAdmission SOURCES = new GiCelestialAdmission();
    private static final java.util.Map<Long, GiDisplayHistory.Release> RELEASES = new java.util.HashMap<>();
    record CelestialInput(long generation, Sun sun, int time, int rain, int thunder) {}
    private static CelestialInput admittedInput, proposalInput;
    private static long proposalStartedNs;
    private static boolean prepared, unavailable;
    private static float frameBlend;
    private static GpuBufferSlice frame;
    private static Vec3 eye;
    private static long lastHorizontalMotion, lastAtlasUpload;
    private static Sun viewSun;
    private static long viewGeneration;
    private static Source requestedSource;
    private static Quality requestedQuality;
    private static CoarseScene.Snapshot captured, knownSnapshot;
    private static Work work, waiting;
    private static Job pending;
    private static WorkerStats observed;
    private static Atlas current, previous, uploading, empty;
    private static GpuTexture known;
    private static GpuTextureView knownView;
    private static int knownWidth, knownHeight;
    private static ByteBuffer staging, knownStaging;

    // The same transport in world-anchored tiles, which a chunk crossing or a
    // distant edit leaves alone. The shader reads them for faces that neither
    // whole-domain endpoint supplies.
    private static final CoarseTiles TILES = new CoarseTiles();
    // The Sun the near field displays: the admitted one once its release is accepted.
    private static Source tileShown;

    static final class Work {
        final long epoch, sequence, startedNs;
        final Source source;
        final CoarseScene.Snapshot scene;
        final Sun sun;
        final Quality quality;
        final CoarseField field;
        long elapsedNs, lastSliceNs, slices, maxSliceNs, encodeNs;
        long coreBytes = -1, snapshotBytes, captureBytes = -1;
        CoarseFrameTrace.Endpoint trace;
        CoarseField.Snapshot snapshot;
        CoarseDependencies.Snapshot dependencies;
        CoarseAtlas.Builder builder;
        boolean done;
        Work(long epoch, long sequence, long startedNs, CoarseScene.Snapshot scene,
             Source source, Quality quality, CoarseField field) {
            this.epoch = epoch; this.sequence = sequence; this.startedNs = startedNs;
            this.scene = scene; this.source = source; this.sun = source.sun(); this.quality = quality; this.field = field;
        }

        void advance(long start) {
            if (!field.complete()) field.advance(remaining(start));
            if (!field.complete()) return;
            long encodeStart = System.nanoTime();
            if (remaining(start) > 0 && field.prepareSnapshot(remaining(start))) {
                if (snapshot == null) {
                    snapshot = field.snapshot();
                    dependencies = field.dependencies();
                }
                if (builder == null) builder = new CoarseAtlas.Builder(snapshot, scene, field.faceCount());
                if (remaining(start) > 0) builder.advance(remaining(start));
                done = builder.complete();
            }
            encodeNs += System.nanoTime() - encodeStart;
        }

        private static long remaining(long start) {
            return Math.max(0, SLICE_NS - (System.nanoTime() - start));
        }
    }
    private record WorkerStats(long ticket, long startedNs, long elapsedNs, long sliceNs, long slices,
                               long maxSliceNs, long encodeNs, boolean complete) {
        WorkerStats(Work work) {
            this(work.sequence, work.startedNs, work.elapsedNs, work.lastSliceNs, work.slices,
                work.maxSliceNs, work.encodeNs, work.done);
        }
    }
    /** One immutable render-thread capture runs to completion, independent of frame cadence. */
    static final class Job {
        final CoarseScene.Snapshot target;
        final Source source;
        final CompletableFuture<Work> result = new CompletableFuture<>();
        volatile WorkerStats stats;

        Job(CoarseScene.Snapshot target, Source source) {
            this.target = target; this.source = source;
        }

        void submit(Executor executor, Work prior, long revision, long key, long now, Quality quality) {
            executor.execute(() -> {
                if (result.isCancelled()) return;
                try {
                    long start = System.nanoTime();
                    var prepared = target.prepare();
                    CoarseField field;
                    if (prior != null && prior.epoch == revision && prior.quality == quality
                        && prior.scene.sameGeometry(prepared) && prior.scene.bounds().equals(prepared.bounds())) {
                        field = prior.field;
                        field.restart(prepared, source.sun());
                    } else field = new CoarseField(prepared, prepared.bounds(), source.sun(), quality);
                    var next = new Work(revision, key, now, prepared, source, quality, field);
                    if (TIMING || TRACE != null) next.captureBytes = prepared.bufferBytes();

                    while (!result.isCancelled()) {
                        next.advance(start);
                        long elapsed = System.nanoTime() - start;
                        next.lastSliceNs = elapsed;
                        next.elapsedNs += elapsed;
                        next.maxSliceNs = Math.max(next.maxSliceNs, elapsed);
                        next.slices++;
                        if (TRACE != null) stats = new WorkerStats(next);
                        if (next.done) {
                            if (TIMING || TRACE != null) {
                                next.snapshotBytes = 272L * next.snapshot.groupCount() + 112L * next.field.faceCount();
                                next.coreBytes = next.field.approximateBytes() - next.snapshotBytes
                                    - next.dependencies.approximateBytes();
                            }
                            if (TRACE != null) next.trace = TRACE.endpoint(next.sequence, next.epoch, next.startedNs,
                                next.snapshot, next.builder.result());
                            result.complete(next);
                            return;
                        }
                        if (paceWorker) LockSupport.parkNanos(MOVING_WORKER_PAUSE_NS);
                        start = System.nanoTime();
                    }
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
        }

        void cancel() { result.cancel(false); }
    }

    private static final class Atlas implements AutoCloseable {
        final CoarseAtlas data;
        final Source source;
        final CoarseScene.Snapshot scene;
        final CoarseFrameTrace.Endpoint trace;
        final CoarseDependencies.Coverage coverage;
        final GpuTexture keys, light;
        final GpuTextureView keysView, lightView;
        int rows;
        Atlas(CoarseAtlas data, Work work) {
            this.data = data;
            this.source = work == null ? null : work.source;
            this.scene = work == null ? null : work.scene;
            this.trace = work == null ? null : work.trace;
            this.coverage = work == null ? null : work.dependencies.coverage(data);
            var device = RenderSystem.getDevice();
            checkTexture(GpuFormat.RGBA32_SINT, CoarseAtlas.WIDTH, data.height());
            checkTexture(GpuFormat.RGBA16_FLOAT, CoarseAtlas.WIDTH * CoarseAtlas.LAYERS, data.height());
            int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
            GpuTexture k = null, l = null;
            GpuTextureView kv = null, lv = null;
            try {
                k = device.createTexture("Sunsun Lantern coarse world faces", usage,
                    GpuFormat.RGBA32_SINT, CoarseAtlas.WIDTH, data.height(), 1, 1);
                l = device.createTexture("Sunsun Lantern coarse transport", usage,
                    GpuFormat.RGBA16_FLOAT, CoarseAtlas.WIDTH * CoarseAtlas.LAYERS, data.height(), 1, 1);
                kv = device.createTextureView(k); lv = device.createTextureView(l);
            } catch (RuntimeException failure) {
                if (lv != null) lv.close(); if (kv != null) kv.close();
                if (l != null) l.close(); if (k != null) k.close();
                throw failure;
            }
            keys = k; light = l; keysView = kv; lightView = lv;
        }
        boolean upload(int budget) {
            int count = Math.min(budget, data.height() - rows);
            if (count == 0) return true;
            var encoder = RenderSystem.getDevice().createCommandEncoder();
            staging.clear(); data.keys(staging, rows, count);
            TextureUpload.write(encoder, keys, staging, 0, rows, CoarseAtlas.WIDTH, count);
            staging.clear(); data.light(staging, rows, count);
            TextureUpload.write(encoder, light, staging, 0, rows, CoarseAtlas.WIDTH * CoarseAtlas.LAYERS, count);
            uploadedBytes += (long) count * CoarseAtlas.ROW_BYTES;
            rows += count;
            return rows == data.height();
        }
        @Override public void close() { keysView.close(); lightView.close(); keys.close(); light.close(); }
    }
    private CoarseTerrain() {}

    /** Prepare a pinned celestial proposal before issuing it to near publication.
     * Ordinary near edits keep using the admitted Sun while coarse work catches up. */
    static CelestialInput admit(ClientLevel level, ShadowVolume volume, BlockPos block, List<HeldLight> held,
                                Quality quality, Sun desired, int time, int rain, int thunder, double clock) {
        if (world != level || requestedQuality != null && requestedQuality != quality) {
            clear(); world = level;
        }
        requestedQuality = quality; displayClock = clock;
        // Reload comparison and held-source removal must retire stale uploads
        // before one can justify admitting the next celestial generation.
        if (!unavailable) capture(level, volume, block, held);
        Source before = SOURCES.admitted();
        var release = before == null ? null : RELEASES.get(before.generation());
        // The tiles carry a Sun change; a whole-domain table that walking or a
        // flowing cave keeps from finishing no longer holds the next one back.
        boolean predecessorSettled = TILES.ready() || current == null || before != null
            && current.source.generation() == before.generation() && progress() >= 1;
        boolean settled = predecessorSettled && release != null && release.weight(clock) >= 1;
        SOURCES.request(desired, settled);
        if (admittedInput == null) {
            var first = SOURCES.admitted();
            admittedInput = new CelestialInput(first.generation(), first.sun(), time, rain, thunder);
        }
        var proposal = SOURCES.proposal();
        if (proposal != null) {
            if (proposalInput == null || proposalInput.generation() != proposal.generation()) {
                proposalInput = new CelestialInput(proposal.generation(), proposal.sun(), time, rain, thunder);
                proposalStartedNs = System.nanoTime();
                if (TIMING) LanternClient.LOGGER.info("GI coarse celestial proposal ns={} generation={} time={} rain={} thunder={}",
                    proposalStartedNs, proposal.generation(), time, rain, thunder);
            }
            boolean whole = !CAPTURE.hasRevocations() && uploading != null && uploading.rows == uploading.data.height()
                && uploading.source.generation() == proposal.generation() && progress() >= 1;
            boolean tiles = !whole && captured != null && TILES.staged(CAPTURE, captured, proposal.generation());
            if ((whole || tiles) && SOURCES.admitReady(proposal.generation())) {
                admittedInput = proposalInput; proposalInput = null;
                if (TIMING) LanternClient.LOGGER.info("GI coarse celestial admitted ns={} generation={} prepareNs={} time={} by={}",
                    System.nanoTime(), proposal.generation(), System.nanoTime() - proposalStartedNs, admittedInput.time(),
                    whole ? "whole" : "tiles");
            }
        }
        return admittedInput;
    }

    private static void capture(ClientLevel level, ShadowVolume volume, BlockPos block, List<HeldLight> held) {
        var before = captured;
        captured = CAPTURE.update(level, volume, block,
            Minecraft.getInstance().options.getEffectiveRenderDistance(), held,
            current == null ? null : current.scene, previous == null ? null : previous.scene,
            work == null ? null : work.scene, pending == null ? null : pending.target);
        var dirty = CAPTURE.takeRevocations();
        if (before != null) dirty.addAll(CoarseDependencies.heldRemoval(before.heldLights(), captured.heldLights(),
            current == null ? List.of() : current.scene.heldLights(),
            previous == null ? List.of() : previous.scene.heldLights()));
        revoke(dirty);
    }

    static void released(long generation, GiDisplayHistory.Release release) {
        if (release != null && RELEASES.putIfAbsent(generation, release) == null && TIMING)
            LanternClient.LOGGER.info("GI shared celestial release ns={} generation={} start={} duration={}",
                System.nanoTime(), generation, release.start(), release.duration());
    }

    /** Cold near bands have no global final-release phase. Preserve a coarse
     * predecessor with a fresh fade from the first accepted cold band. */
    static void coldAvailable(long generation, io.github.lkjsxc.sunsunlantern.core.GiPublication.Ticket ticket,
                              double clock) {
        if (current == null || current.source.generation() == generation || RELEASES.containsKey(generation)) return;
        RELEASES.put(generation, new GiDisplayHistory.Release(ticket, clock, 1, 0));
        if (TIMING) LanternClient.LOGGER.info("GI coarse cold completion fade ns={} generation={} start={}",
            System.nanoTime(), generation, clock);
    }

    static void blockEdited(ClientLevel level, BlockPos pos, GiScene.Edit edit) {
        // Capture coalesces the edits from the tick and retires stale results
        // before it admits a celestial generation or draws either endpoint.
        CAPTURE.blockEdited(level, pos, edit);
    }
    static void chunkChanged(ClientLevel level, int x, int z, boolean unloaded) {
        CAPTURE.chunkChanged(level, x, z, unloaded);
    }
    private static void retireWork() {
        epoch++;
        if (pending != null) { pending.cancel(); pending = null; }
        if (uploading != null) { uploading.close(); uploading = null; }
        waiting = null; work = null; observed = null;
    }
    private static void revoke(DirtyRegions dirty) {
        if (dirty.isEmpty()) return;
        if (TIMING) LanternClient.LOGGER.info("GI coarse revoke ns={} {}", System.nanoTime(), dirty);
        // A tile solved before this change stays on screen for faces nothing else
        // supplies, but may no longer stand in for a revoked one. No tile solve is
        // cancelled: stopping on each step of a nearby flow would never let one end.
        TILES.revoke(dirty);
        retireWork();
        if (current != null && current.coverage.revoke(dirty)) knownDirty = true;
        if (previous != null && previous.coverage.revoke(dirty)) knownDirty = true;
    }
    private static void invalidate() {
        TILES.reset();
        retireWork();
        if (current != null) { current.close(); current = null; }
        if (previous != null) { previous.close(); previous = null; }
        knownDirty = true;
    }

    static void prepare(ClientLevel level, Vec3 camera, Sun sun, long generation,
                        Quality quality, double clock) {
        if (sun == null || captured == null || world != level || requestedQuality != quality) { end(); return; }
        long now = System.nanoTime();
        if (eye != null && (eye.x != camera.x || eye.z != camera.z)) lastHorizontalMotion = now;
        prepared = true; frame = null; uploadedBytes = 0; published = false; eye = camera; viewSun = sun; viewGeneration = generation; requestedQuality = quality;
        requestedSource = SOURCES.proposal() == null ? SOURCES.admitted() : SOURCES.proposal();
        displayClock = clock;

        if (unavailable) { end(); return; }
        try { resources(); }
        catch (RuntimeException failure) {
            invalidate(); unavailable = true; end();
            LanternClient.LOGGER.error("Coarse diffuse resources unavailable; keeping native renderer routing", failure);
            return;
        }
        if (previous != null && progress() >= 1) { previous.close(); previous = null; }
        if (pending != null && pending.result.isDone()) {
            try {
                Work result = pending.result.join();
                if (result.epoch == epoch) {
                    work = waiting = result;
                    observed = pending.stats;
                }
            } catch (RuntimeException failure) {
                LanternClient.LOGGER.error("Coarse diffuse transport failed", failure);
                work = null;
            }
            pending = null;
        }
        if (uploading == null && waiting != null && previous == null) {
            var atlas = waiting.builder.result();
            try { uploading = new Atlas(atlas, waiting); }
            catch (RuntimeException failure) {
                LanternClient.LOGGER.error("Coarse atlas allocation unsupported; using native renderer routing. faces={} height={} bytes={}",
                    atlas.faces(), atlas.height(), atlas.bufferBytes(), failure);
                invalidate(); unavailable = true; end(); return;
            }
            waiting = null;
        }
        Source admitted = SOURCES.admitted();
        if (tileShown == null || RELEASES.containsKey(admitted.generation())) tileShown = admitted;
        boolean tileUpload = TILES.update(CAPTURE, captured, eye, tileShown, requestedSource, RELEASES::get,
            displayClock, requestedQuality,
            Minecraft.getInstance().options.getEffectiveRenderDistance(), staging, now);
        boolean uploaded = false;
        // Batch speculative updates while moving to avoid submitting two
        // texture copies on every frame.
        boolean moving = lastHorizontalMotion != 0 && now - lastHorizontalMotion < MOTION_GRACE_NS;
        boolean retainDuringUpload = current != null && !current.coverage.hasRevocations() && SOURCES.proposal() == null
            && current.scene.heldLights().equals(captured.heldLights());
        paceWorker = moving && retainDuringUpload;
        boolean batchUploads = paceWorker && retainedView(current.scene.bounds(), camera);
        if (uploading != null && !tileUpload) try {
            if (uploading.rows == uploading.data.height()) uploaded = true;
            else if (!batchUploads || lastAtlasUpload == 0 || now - lastAtlasUpload >= MOVING_UPLOAD_INTERVAL_NS) {
                uploaded = uploading.upload(batchUploads ? MOVING_UPLOAD_ROWS : UPLOAD_ROWS);
                lastAtlasUpload = now;
            }
        }
        catch (RuntimeException failure) {
            LanternClient.LOGGER.error("Coarse atlas upload failed; using native renderer routing", failure);
            invalidate(); unavailable = true; end(); return;
        }
        if (uploaded) {
            long sourceGeneration = uploading.source.generation();
            boolean firstSource = current == null && sourceGeneration == generation;
            boolean sameSource = current != null && current.source.generation() == sourceGeneration;
            var accepted = RELEASES.get(sourceGeneration);
            if (sameSource && captured.losesRetainedReceivers(current.scene, uploading.scene)) {
                // An archive solve can finish after the camera returns to sections
                // that this solve never captured. Keep their atlas until a fresh solve.
                uploading.close(); uploading = null;
            } else if (firstSource || sameSource || accepted != null) {
                previous = current; current = uploading; uploading = null; published = true;
                transition = firstSource || sameSource ? null : accepted;
                geometryTransitionStart = displayClock;
                if (TIMING) {
                    var done = work;
                    LanternClient.LOGGER.info("GI coarse publish ns={} key={} epoch={} faces={} groups={} knownSections={} workerNs={} slices={} maxSliceNs={} encodeNs={} captureNs={} captureBytes={} cpuBytes={} gpuBytes={} firstLightNs={}",
                        now, done.sequence, done.epoch, current.data.faces(), done.snapshot.groupCount(),
                        captured.knownSections(), done.elapsedNs, done.slices, done.maxSliceNs, done.encodeNs,
                        CAPTURE.stats().captureNs(), done.captureBytes, referencedBytes(), gpuBytes(), now - done.startedNs);
                }
            } else if (sourceGeneration != requestedSource.generation()) {
                // The near owner superseded this source before accepting it.
                uploading.close(); uploading = null; work = null;
            }
        }
        frameBlend = progress();
        if (pending == null && waiting == null && uploading == null
            && (captured.receiverSections() != 0 || current != null || SOURCES.proposal() != null)) {
            boolean changed = work == null || !work.scene.sameGeometry(captured)
                || !work.scene.heldLights().equals(captured.heldLights())
                || work.source.generation() != requestedSource.generation()
                || work.scene.sourceRevision() != captured.sourceRevision();
            if (changed) {
                pending = new Job(captured, requestedSource);
                pending.submit(WORKER, work, epoch, ++sequence, now, requestedQuality);
            }
        }
        RELEASES.keySet().removeIf(source -> !liveSource(source));
        // Endpoint roles may have changed above. Publish their exact validity
        // bits together, before the first draw using those roles.
        try { uploadKnown(); }
        catch (RuntimeException failure) {
            invalidate(); unavailable = true; end();
            LanternClient.LOGGER.error("Coarse validity upload failed; using native renderer routing", failure);
            return;
        }
        trace(now);
    }

    private static boolean retainedView(CoarseField.Bounds bounds, Vec3 camera) {
        int x = (int) Math.floor(camera.x), y = (int) Math.floor(camera.y), z = (int) Math.floor(camera.z);
        return bounds.contains(x - RETAINED_VIEW_MARGIN, y, z - RETAINED_VIEW_MARGIN)
            && bounds.contains(x + RETAINED_VIEW_MARGIN, y, z + RETAINED_VIEW_MARGIN);
    }

    private static void trace(long now) {
        if (TRACE == null) return;
        traceFrame = TRACE.begin(now, eye.x, eye.y, eye.z, requestedQuality);
        if (traceFrame == null) return;
        traceFrame.capture(CAPTURE.stats());
        traceFrame.requestedSun = viewSun; traceFrame.nearGeneration = viewGeneration;
        traceFrame.prepared = prepared; traceFrame.published = published; traceFrame.blend = frameBlend;
        var stats = pending == null ? observed : pending.stats;
        traceFrame.complete = stats != null && stats.complete;
        traceFrame.replacementPending = pending != null || waiting != null || uploading != null
            || SOURCES.proposal() != null;
        traceFrame.uploadBytes = uploadedBytes; traceFrame.gpuBytes = gpuBytes();
        traceFrame.captureBytes = captured.measuredBytes(); traceFrame.cpuBytes = referencedBytes();
        if (stats != null) {
            traceFrame.workerTicket = stats.ticket; traceFrame.workerStartedNs = stats.startedNs;
            traceFrame.workerNs = stats.elapsedNs; traceFrame.workerSliceNs = stats.sliceNs;
            traceFrame.workerSlices = stats.slices; traceFrame.workerMaxSliceNs = stats.maxSliceNs;
            traceFrame.encodeNs = stats.encodeNs;
        }
        traceCapture = captured; traceCurrent = current == null ? null : current.trace;
        tracePrevious = previous == null ? null : previous.trace;
        traceCurrentCoverage = current == null ? null : current.coverage;
        tracePreviousCoverage = previous == null ? null : previous.coverage;
    }

    /** Quiescent retained-storage estimate. Individual shared capture sections
     * may be counted twice. Object and driver overhead are omitted. */
    private static long referencedBytes() {
        if (pending != null || captured.measuredBytes() < 0) return -1;
        long bytes = captured.measuredBytes() + (staging == null ? 0 : staging.capacity())
            + (knownStaging == null ? 0 : knownStaging.capacity());
        var works = new java.util.IdentityHashMap<Work, Boolean>();
        var fields = new java.util.IdentityHashMap<CoarseField, Boolean>();
        var captures = new java.util.IdentityHashMap<CoarseScene.Snapshot, Boolean>();
        var dependencyStorage = new java.util.IdentityHashMap<Object, Boolean>();
        captures.put(captured, Boolean.TRUE);
        if (work != null) works.put(work, Boolean.TRUE);
        if (waiting != null) works.put(waiting, Boolean.TRUE);
        for (Atlas atlas : new Atlas[] {current, previous, uploading, empty}) {
            if (atlas == null) continue;
            bytes += atlas.data.bufferBytes();
            if (atlas.coverage != null) bytes += atlas.coverage.referencedBytes(dependencyStorage);
            if (atlas.scene != null && captures.put(atlas.scene, Boolean.TRUE) == null)
                bytes += atlas.scene.measuredBytes();
        }
        if (waiting != null) bytes += waiting.builder.result().bufferBytes();
        for (Work value : works.keySet()) {
            if (value.coreBytes < 0) return -1;
            if (fields.put(value.field, Boolean.TRUE) == null) bytes += value.coreBytes;
            bytes += value.snapshotBytes + value.dependencies.referencedBytes(dependencyStorage);
            if (captures.put(value.scene, Boolean.TRUE) == null) bytes += value.captureBytes;
        }
        return bytes;
    }

    private static boolean liveSource(long generation) {
        return SOURCES.admitted() != null && SOURCES.admitted().generation() == generation
            || SOURCES.proposal() != null && SOURCES.proposal().generation() == generation
            || pending != null && pending.source.generation() == generation
            || work != null && work.source.generation() == generation
            || current != null && current.source.generation() == generation
            || previous != null && previous.source.generation() == generation
            || uploading != null && uploading.source.generation() == generation
            || waiting != null && waiting.source.generation() == generation;
    }

    private static void checkTexture(GpuFormat format, int width, int height) {
        int limit = RenderSystem.getDevice().getDeviceInfo().limits().maxTextureSizeForFormat(format);
        if (width <= 0 || height <= 0 || width > limit || height > limit)
            throw new IllegalArgumentException("Coarse texture " + format + " " + width + "x" + height + " exceeds " + limit);
    }

    private static void resources() {
        if (staging == null) staging = MemoryUtil.memAlloc(MOVING_UPLOAD_ROWS * CoarseAtlas.WIDTH * CoarseAtlas.LAYERS * 8);
        if (empty == null) { empty = new Atlas(new CoarseAtlas(List.of()), null); empty.upload(1); }
    }
    private static void uploadKnown() {
        if (!knownDirty && knownCurrent == current && knownPrevious == previous
            && knownSnapshot != null && knownSnapshot.sameReceiverMask(captured)) { knownSnapshot = captured; return; }
        int sections = captured.sectionWidth() * captured.sectionHeight() * captured.sectionDepth();
        var currentCoverage = current == null ? null : current.coverage;
        var previousCoverage = previous == null ? null : previous.coverage;
        int maskBytes = Math.multiplyExact(sections, CoarseDependencies.MASK_BYTES_PER_SECTION)
            + CoarseDependencies.maskBytes(currentCoverage) + CoarseDependencies.maskBytes(previousCoverage);
        int width = MASK_WIDTH, height = Math.ceilDiv(maskBytes, width);
        int size = Math.multiplyExact(width, height);
        checkTexture(GpuFormat.R8_UNORM, width, height);
        if (known == null || knownWidth != width || knownHeight != height) {
            var device = RenderSystem.getDevice();
            var texture = device.createTexture("Sunsun Lantern captured coarse sections",
                GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING, GpuFormat.R8_UNORM, width, height, 1, 1);
            GpuTextureView view;
            try { view = device.createTextureView(texture); }
            catch (RuntimeException failure) { texture.close(); throw failure; }
            if (known != null) { knownView.close(); known.close(); }
            known = texture; knownView = view; knownWidth = width; knownHeight = height;
        }
        if (knownStaging == null || knownStaging.capacity() < size) {
            if (knownStaging != null) MemoryUtil.memFree(knownStaging);
            knownStaging = MemoryUtil.memAlloc(size);
        }
        byte[] available = new byte[sections];
        captured.writeKnown(available, current == null ? null : current.scene, previous == null ? null : previous.scene);
        knownStaging.clear().limit(size);
        CoarseDependencies.mask(available, captured.sectionX(), captured.sectionY(), captured.sectionZ(),
            captured.sectionWidth(), captured.sectionHeight(), captured.sectionDepth(), knownStaging,
            currentCoverage, previousCoverage);
        while (knownStaging.hasRemaining()) knownStaging.put((byte) 0);
        knownStaging.flip();
        TextureUpload.write(RenderSystem.getDevice().createCommandEncoder(), known, knownStaging, 0, 0, width, height);
        uploadedBytes += size;
        knownSnapshot = captured; knownCurrent = current; knownPrevious = previous; knownDirty = false;
    }
    private static float progress() {
        return previous == null ? 1 : transition != null ? transition.weight(displayClock)
            : (float) Math.clamp(displayClock - geometryTransitionStart, 0, 1);
    }
    static boolean unavailable() { return unavailable; }
    public static boolean ready() { return prepared && !unavailable && knownView != null && empty != null; }

    public static void bind(RenderPass pass) {
        if (traceFrame != null) traceFrame.bound = true;
        var device = RenderSystem.getDevice();
        var encoder = device.createCommandEncoder();
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        Atlas a = current == null ? empty : current, b = previous == null ? empty : previous;
        if (frame == null) try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(176);
            bytes.putInt(captured.sectionWidth()).putInt(captured.sectionHeight()).putInt(captured.sectionDepth()).putInt(1);
            bytes.putInt(current == null ? -1 : current.data.mask()).putInt(previous == null ? -1 : previous.data.mask())
                .putInt(InspectionLayer.current().ordinal()).putInt(previous == null ? 0 : 1);
            int masks = 0;
            if (current != null) {
                if (current.coverage.faceMaskBytes() > 0) masks |= 1;
                if (current.coverage.sourceMaskBytes() > 0) masks |= 2;
            }
            if (previous != null) {
                if (previous.coverage.faceMaskBytes() > 0) masks |= 4;
                if (previous.coverage.sourceMaskBytes() > 0) masks |= 8;
            }
            bytes.putInt(captured.sectionX()).putInt(captured.sectionY()).putInt(captured.sectionZ()).putInt(masks);
            int x = (int) Math.floor(eye.x), y = (int) Math.floor(eye.y), z = (int) Math.floor(eye.z);
            bytes.putInt(x).putInt(y).putInt(z).putInt(0);
            bytes.putFloat((float) (eye.x - x)).putFloat((float) (eye.y - y)).putFloat((float) (eye.z - z))
                .putFloat(frameBlend);
            // Both jobs receive the near owner's quantized key. A retained atlas
            // already contains evaluated light from its immutable ticket Sun.
            CelestialUniforms.primary(bytes, viewSun, ViewCelestial.gain());
            int sectionBytes = captured.sectionWidth() * captured.sectionHeight() * captured.sectionDepth()
                * CoarseDependencies.MASK_BYTES_PER_SECTION;
            var aCoverage = current == null ? null : current.coverage;
            var bCoverage = previous == null ? null : previous.coverage;
            int edits = sectionBytes + (aCoverage == null ? 0 : aCoverage.faceMaskBytes() + aCoverage.sourceMaskBytes())
                + (bCoverage == null ? 0 : bCoverage.faceMaskBytes() + bCoverage.sourceMaskBytes());
            bytes.putInt(edits).putInt(aCoverage == null ? -1 : aCoverage.sourceEditMask());
            bytes.putInt(edits + (aCoverage == null ? 0 : aCoverage.sourceEditBytes()))
                .putInt(bCoverage == null ? -1 : bCoverage.sourceEditMask());
            bytes.putFloat(ViewCelestial.active() ? ViewCelestial.state().terrainNightWeight() : 0);
            bytes.putFloat(0).putFloat(0).putFloat(0);
            // A whole-domain table solved for another Sun than the one shown yields to a tile.
            boolean lags = current != null && tileShown != null
                && current.source.generation() != tileShown.generation();
            bytes.putInt(TILES.ready() ? 1 : 0).putInt(TILES.clockMs(displayClock)).putInt(lags ? 1 : 0).putInt(0);
            bytes.flip();
            frame = encoder.transientMemory().uploadGpu(bytes,
                device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        }
        pass.setUniform("LanternCoarse", frame);
        pass.setUniform("LanternCoarseKeys", a.keysView, nearest);
        pass.setUniform("LanternCoarseLight", a.lightView, nearest);
        pass.setUniform("LanternCoarsePreviousKeys", b.keysView, nearest);
        pass.setUniform("LanternCoarsePreviousLight", b.lightView, nearest);
        pass.setUniform("LanternCoarseKnown", knownView, nearest);
        pass.setUniform("LanternCoarseTileKeys", TILES.ready() ? TILES.keysView() : empty.keysView, nearest);
        pass.setUniform("LanternCoarseTileLight", TILES.ready() ? TILES.lightView() : empty.lightView, nearest);
    }
    static long gpuBytes() {
        return (current == null ? 0 : current.data.bufferBytes())
            + (previous == null ? 0 : previous.data.bufferBytes())
            + TILES.gpuBytes()
            + (uploading == null ? 0 : uploading.data.bufferBytes())
            + (empty == null ? 0 : empty.data.bufferBytes()) + (long) knownWidth * knownHeight;
    }
    static void end() {
        if (traceFrame != null) TRACE.record(traceFrame, traceCapture, traceCurrent, tracePrevious,
            traceCurrentCoverage, tracePreviousCoverage);
        traceFrame = null; traceCapture = null; traceCurrent = tracePrevious = null;
        traceCurrentCoverage = tracePreviousCoverage = null;
        prepared = false; frame = null;
    }
    static void clear() {
        end(); invalidate();
        world = null; requestedQuality = null; viewSun = null; viewGeneration = 0;
        eye = null; lastHorizontalMotion = lastAtlasUpload = 0; paceWorker = false;
        captured = knownSnapshot = null; knownCurrent = knownPrevious = null; unavailable = false; requestedSource = null; transition = null;
        tileShown = null;
        admittedInput = proposalInput = null; SOURCES.clear(); RELEASES.clear(); CAPTURE.clear();
    }
    static void close() {
        clear();
        TILES.close();
        if (TRACE != null) TRACE.close();
        if (empty != null) { empty.close(); empty = null; }
        if (known != null) { knownView.close(); known.close(); known = null; knownView = null; }
        if (staging != null) { MemoryUtil.memFree(staging); staging = null; }
        if (knownStaging != null) { MemoryUtil.memFree(knownStaging); knownStaging = null; }
    }
}
