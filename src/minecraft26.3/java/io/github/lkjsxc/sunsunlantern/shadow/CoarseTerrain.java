package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import io.github.lkjsxc.sunsunlantern.InspectionLayer;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.atmosphere.ViewCelestial;
import io.github.lkjsxc.sunsunlantern.core.CelestialUniforms;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.GiDisplayHistory;
import io.github.lkjsxc.sunsunlantern.core.GiCelestialAdmission;
import io.github.lkjsxc.sunsunlantern.core.GiCelestialAdmission.Source;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/** Shared voxel transport with fewer radiance samples, solved in world-anchored
 * tiles. A tile shows its last table, exactly black receivers included, until a
 * newer one is whole on the GPU. */
public final class CoarseTerrain {
    public static final BindGroupLayout LAYOUT = BindGroupLayout.builder()
        .withUniform("LanternCoarse", UniformType.UNIFORM_BUFFER)
        .withUniform("LanternCoarseKeys", UniformType.COMBINED_IMAGE_SAMPLER)
        .withUniform("LanternCoarseLight", UniformType.COMBINED_IMAGE_SAMPLER).build();
    private static final CoarseScene CAPTURE = new CoarseScene(0, CoarseTerrain::revoke);
    private static final boolean DISTANT = io.github.lkjsxc.sunsunlantern.far.DistantHorizonsSupport.available();
    private static final boolean TIMING = Boolean.getBoolean("sunsunlantern.giTiming");
    private static final int UPLOAD_ROWS = 8;
    /** Blocks over which Distant Horizons terrain gives up the tiles' light for its own before the tiles end. */
    private static final int REACH_FADE = 32;
    /** For captures: Distant Horizons terrain shows no tile, only the light it has without one. */
    private static final boolean TILES_HIDDEN = Boolean.getBoolean("sunsunlantern.dhTilesHidden");
    private static ClientLevel world;
    private static double displayClock;
    private static final GiCelestialAdmission SOURCES = new GiCelestialAdmission();
    private static final java.util.Map<Long, GiDisplayHistory.Release> RELEASES = new java.util.HashMap<>();
    record CelestialInput(long generation, Sun sun, int time, int rain, int thunder) {}
    private static CelestialInput admittedInput, proposalInput;
    private static long proposalStartedNs;
    private static boolean prepared, unavailable;
    private static GpuBufferSlice frame;
    private static Vec3 eye;
    private static Sun viewSun;
    private static Source requestedSource;
    private static Quality requestedQuality;
    private static CoarseScene.Snapshot captured;
    private static ByteBuffer staging;
    private static final CoarseTiles.Store STORE = new CoarseTiles.Store();
    private static final CoarseTiles TILES = new CoarseTiles(0, STORE, CoarseTiles.WORKERS);
    // Distant Horizons' merged cells past block detail: level one, two blocks on a side.
    private static final boolean LEVELS = Boolean.parseBoolean(System.getProperty("sunsunlantern.dhLevels", "true"));
    /** Debugging: faces lit from the level tiles are tinted magenta. */
    private static final boolean LEVEL_TINT = Boolean.getBoolean("sunsunlantern.dhLevelTint");
    private static final int LEVEL = 1;
    /** Testing: the rows of every tile set's tables together, to see a view with more tiles than the texture holds. */
    private static final int TABLE_ROWS = Integer.getInteger("sunsunlantern.tileRows", 0);
    private static final CoarseScene LEVEL_CAPTURE = new CoarseScene(LEVEL);
    private static final CoarseTiles LEVEL_TILES = new CoarseTiles(LEVEL, STORE,
        Math.clamp(Integer.getInteger("sunsunlantern.levelWorkers", CoarseTiles.WORKERS), 1, CoarseTiles.WORKERS));
    private static CoarseScene.Snapshot levelCaptured;
    private static boolean levelFailed, levelShown;
    /** Block-detail solves between two level solves while the block-detail tiles stay busy. */
    private static final int LEVEL_TURN = 3;
    private static int blockStartedAtLevelTurn;
    // The Sun the near field displays: the admitted one once its release is accepted.
    private static Source tileShown;

    private CoarseTerrain() {}

    /** Prepare a pinned celestial proposal before issuing it to near publication.
     * Ordinary near edits keep using the admitted Sun while the tiles catch up. */
    static CelestialInput admit(ClientLevel level, ShadowVolume volume, BlockPos block,
                                Quality quality, Sun desired, int time, int rain, int thunder, double clock) {
        if (world != level || requestedQuality != null && requestedQuality != quality) {
            clear(); world = level;
        }
        requestedQuality = quality; displayClock = clock;
        if (!unavailable) captured = CAPTURE.update(level, volume, block,
            Minecraft.getInstance().options.getEffectiveRenderDistance());
        if (!unavailable && LEVELS && !levelFailed && captured != null && captured.archiveReach() > 0)
            levelCaptured = LEVEL_CAPTURE.updateLevel(level, block, captured);
        else levelCaptured = null;
        // The far terrain's heights belong to the Sun: a solve's Sun ray goes on over them.
        if (DISTANT && captured != null) {
            int reach = 8 * Math.max(captured.sectionWidth(), captured.sectionDepth());
            if (levelCaptured != null)
                reach = Math.max(reach, 8 * Math.max(levelCaptured.sectionWidth(), levelCaptured.sectionDepth()) << LEVEL);
            desired = FarShadows.attach(level, block, desired, reach);
        }
        Source before = SOURCES.admitted();
        var release = before == null ? null : RELEASES.get(before.generation());
        SOURCES.request(desired, release != null && release.weight(clock) >= 1);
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
            // The tiles around the camera hold the proposed Sun whole on the GPU.
            if (captured != null && TILES.staged(CAPTURE, captured, proposal.generation())
                && SOURCES.admitReady(proposal.generation())) {
                admittedInput = proposalInput; proposalInput = null;
                if (TIMING) LanternClient.LOGGER.info("GI coarse celestial admitted ns={} generation={} prepareNs={} time={}",
                    System.nanoTime(), proposal.generation(), System.nanoTime() - proposalStartedNs, admittedInput.time());
            }
        }
        return admittedInput;
    }

    static void released(long generation, GiDisplayHistory.Release release) {
        if (release != null && RELEASES.putIfAbsent(generation, release) == null && TIMING)
            LanternClient.LOGGER.info("GI shared celestial release ns={} generation={} start={} duration={}",
                System.nanoTime(), generation, release.start(), release.duration());
    }

    /** Cold near bands have no global final-release phase. Tiles that show an
     * older Sun fade from the first accepted cold band. */
    static void coldAvailable(long generation, io.github.lkjsxc.sunsunlantern.core.GiPublication.Ticket ticket,
                              double clock) {
        if (tileShown == null || tileShown.generation() == generation || RELEASES.containsKey(generation)) return;
        RELEASES.put(generation, new GiDisplayHistory.Release(ticket, clock, 1, 0));
        if (TIMING) LanternClient.LOGGER.info("GI coarse cold completion fade ns={} generation={} start={}",
            System.nanoTime(), generation, clock);
    }

    /**
     * Rows for the level tiles of a domain this many of their sections wide: 2048 at the pack's Distant
     * Horizons distance (39 sections; about 1550 rows hold tables there), more when the player sets a
     * longer one, up to the 55 sections level one reaches at medium quality.
     */
    static int levelRows(int span) { return Math.clamp(Math.ceilDiv(7 * span * span, 5 * 64) * 64, 2048, 5120); }

    private static void revoke(int sx, int sy, int sz) {
        if (levelCaptured == null) return;
        TILES.revoke(sx, sy, sz);
        LEVEL_TILES.revoke(sx, sy, sz);
    }

    static void blockEdited(ClientLevel level, BlockPos pos, GiScene.Edit edit) {
        // Capture coalesces the edits from the tick; a tile whose rays read an
        // edited section is solved again and shows its last table until then.
        CAPTURE.blockEdited(level, pos, edit);
    }
    static void chunkChanged(ClientLevel level, int x, int z, boolean unloaded) {
        CAPTURE.chunkChanged(level, x, z, unloaded);
    }

    static void prepare(ClientLevel level, Vec3 camera, Sun sun, Quality quality, double clock) {
        if (sun == null || captured == null || world != level || requestedQuality != quality) { end(); return; }
        prepared = true; frame = null; eye = camera; viewSun = sun;
        requestedSource = SOURCES.proposal() == null ? SOURCES.admitted() : SOURCES.proposal();
        displayClock = clock;
        if (unavailable) { end(); return; }
        if (DISTANT) FarShadows.update(level);
        if (staging == null) staging = MemoryUtil.memAlloc(UPLOAD_ROWS * CoarseAtlas.WIDTH * CoarseAtlas.LAYERS * 8);
        Source admitted = SOURCES.admitted();
        if (tileShown == null || RELEASES.containsKey(admitted.generation())) tileShown = admitted;
        long now = System.nanoTime();
        try {
            int tables = CoarseTiles.Store.tableRows(Math.max(captured.sectionWidth(), captured.sectionDepth()),
                    captured.residentWidth())
                + (levelCaptured == null ? 0
                    : levelRows(Math.max(levelCaptured.sectionWidth(), levelCaptured.sectionDepth())));
            STORE.resources(TABLE_ROWS > 0 ? TABLE_ROWS / 64 * 64 : tables);
        } catch (RuntimeException failure) {
            LanternClient.LOGGER.error("Tile textures could not be made; using native renderer routing", failure);
            TILES.reset(); LEVEL_TILES.reset(); STORE.close(); unavailable = true; end();
            return;
        }
        if (levelCaptured != null) LEVEL_TILES.guard(TILES, captured, levelCaptured);
        if (!TILES.update(CAPTURE, captured, eye, tileShown, requestedSource, RELEASES::get, displayClock,
            requestedQuality, staging, now, true)) {
            TILES.reset(); LEVEL_TILES.reset(); STORE.close(); unavailable = true; end();
            return;
        }
        if (levelCaptured != null) {
            LEVEL_TILES.handoff(TILES, CAPTURE::loaded, captured, levelCaptured, tileShown.generation());
            // The block-detail tiles have the workers first. A level solve starts while they leave a worker
            // free, or after LEVEL_TURN of theirs: at a wide render distance a moving camera keeps them solving,
            // and merged cells inside their reach would otherwise keep Distant Horizons' own light.
            int levelBefore = LEVEL_TILES.started();
            boolean turn = TILES.running() < CoarseTiles.WORKERS
                || TILES.started() - blockStartedAtLevelTurn >= LEVEL_TURN;
            if (!LEVEL_TILES.update(LEVEL_CAPTURE, levelCaptured, eye, tileShown, requestedSource, RELEASES::get,
                displayClock, requestedQuality, staging, now, turn)) {
                LEVEL_TILES.reset(); levelFailed = true; levelCaptured = null;
            }
            if (LEVEL_TILES.started() != levelBefore) blockStartedAtLevelTurn = TILES.started();
            levelShown = levelCaptured != null;
        } else if (levelShown) { LEVEL_TILES.reset(); levelShown = false; }
        STORE.flush(staging);
        RELEASES.keySet().removeIf(generation -> generation != SOURCES.admitted().generation()
            && generation != requestedSource.generation() && generation != tileShown.generation());
    }

    static boolean unavailable() { return unavailable; }
    public static boolean ready() { return prepared && !unavailable && TILES.ready(); }

    public static void bind(RenderPass pass) {
        var device = RenderSystem.getDevice();
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        if (frame == null) try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(176);
            bytes.putInt(captured.sectionWidth()).putInt(captured.sectionHeight()).putInt(captured.sectionDepth())
                .putInt(InspectionLayer.current().ordinal());
            bytes.putInt(captured.sectionX()).putInt(captured.sectionY()).putInt(captured.sectionZ())
                .putInt(STORE.clockMs(displayClock));
            int x = (int) Math.floor(eye.x), y = (int) Math.floor(eye.y), z = (int) Math.floor(eye.z);
            bytes.putInt(x).putInt(y).putInt(z).putInt(0);
            bytes.putFloat((float) (eye.x - x)).putFloat((float) (eye.y - y)).putFloat((float) (eye.z - z)).putFloat(0);
            // A tile's table keeps its light for sources of strength one, in its own Sun's direction: the
            // frame's Sun gives the strength. The mesh fallback takes the near owner's quantized direction.
            CelestialUniforms.primary(bytes, viewSun, ViewCelestial.active() ? ViewCelestial.state().transport() : viewSun,
                ViewCelestial.gain());
            float night = ViewCelestial.active() ? ViewCelestial.state().terrainNightWeight() : 0;
            bytes.putFloat(night);
            // The reach fade ends the outermost tile set. Distant Horizons' mesh past the tiles takes
            // the same open-sky model by day.
            var level = levelShown ? levelCaptured : null;
            float reach = level != null ? level.archiveReach() << LEVEL : captured.archiveReach();
            bytes.putFloat(TILES_HIDDEN ? 1 : reach).putFloat(TILES_HIDDEN ? 0.5f : REACH_FADE)
                .putFloat(ViewCelestial.active() ? 1 - night : 0);
            if (level != null) {
                bytes.putInt(level.sectionWidth()).putInt(level.sectionHeight()).putInt(level.sectionDepth())
                    .putInt(LEVEL_TINT ? 1 : 0);
                bytes.putInt(level.sectionX()).putInt(level.sectionY()).putInt(level.sectionZ()).putInt(LEVEL);
            } else bytes.putInt(0).putInt(0).putInt(0).putInt(0).putInt(0).putInt(0).putInt(0).putInt(0);
            bytes.flip();
            frame = device.createCommandEncoder().transientMemory().uploadGpu(bytes,
                device.getDeviceInfo().limits().minUniformOffsetAlignment(), GpuBuffer.USAGE_UNIFORM);
        }
        pass.setUniform("LanternCoarse", frame);
        pass.setUniform("LanternCoarseKeys", STORE.keysView(), nearest);
        pass.setUniform("LanternCoarseLight", STORE.lightView(), nearest);
    }
    static void end() { prepared = false; frame = null; }
    static void clear() {
        end();
        TILES.reset(); LEVEL_TILES.reset(); STORE.clear();
        LEVEL_CAPTURE.clear(); levelCaptured = null; levelFailed = levelShown = false;
        world = null; requestedQuality = null; viewSun = null; eye = null;
        captured = null; unavailable = false; requestedSource = null; tileShown = null;
        admittedInput = proposalInput = null; SOURCES.clear(); RELEASES.clear(); CAPTURE.clear();
        if (DISTANT) FarShadows.clear();
    }
    static void close() {
        clear();
        if (DISTANT) FarShadows.close();
        STORE.close();
        if (staging != null) { MemoryUtil.memFree(staging); staging = null; }
    }
}
