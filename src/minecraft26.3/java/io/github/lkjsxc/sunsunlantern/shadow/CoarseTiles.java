package io.github.lkjsxc.sunsunlantern.shadow;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.TextureUpload;
import io.github.lkjsxc.sunsunlantern.core.CelestialGiKey;
import io.github.lkjsxc.sunsunlantern.core.CelestialModel;
import io.github.lkjsxc.sunsunlantern.core.CoarseAtlas;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.CoarseFieldBuffers;
import io.github.lkjsxc.sunsunlantern.core.CoarseTileDirectory;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.GiCelestialAdmission.Source;
import io.github.lkjsxc.sunsunlantern.core.GiDisplayHistory;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.LongFunction;
import net.minecraft.world.phys.Vec3;

/**
 * The far field as world-anchored tiles. A tile is solved alone and stays
 * until something its own rays read has changed: crossing a
 * chunk border disturbs only the tiles at the edge of the captured domain, and
 * an edit only the tiles whose rays reach it. Until its new table is whole on
 * the GPU a tile shows the last one, so a change arrives as a short fade and
 * nothing goes dark or falls back to mesh light while it waits. A tile that
 * keeps its ray links follows the Sun for about a twentieth of the cost of a
 * fresh solve.
 *
 * <p>The tiles around the camera lead a Sun change. They solve for the proposed
 * Sun while the old one is still shown and keep the new table staged beside the
 * shown one; the proposal is admitted to the near field once they are staged,
 * and they fade to the staged table on the near field's own release, so near
 * and far change together. Farther tiles start on the proposed Sun behind them,
 * nearest first; a table that is whole before the release waits for it, and one
 * that arrives later fades from its old table at once. Every tile that kept
 * its ray links takes every step of the Sun; past {@link #DETAIL_BLOCKS} a
 * shadow's edge is no longer traced in thirds of a face. Only a tile whose
 * links did not fit in memory takes turns; see {@link #period}.
 *
 * <p>The worker takes the tiles a coming Sun waits for, then a tile that holds a
 * block edit, then the others in a walk outward from the camera; see
 * {@link #schedule}. Away from the camera a tile that shows nothing yet goes
 * before one that is only solved again. A block edited around the camera stops
 * another tile's solve and has the tables that follow it uploaded in a frame;
 * see {@link #hurry}.
 *
 * <p>A tile away from the camera that neither the beam nor the sky reaches (a cave under the ground)
 * is held at lower detail: the same solve, published with the faces of one direction in a cube of two
 * blocks sharing their mean light. Such tiles held two thirds of the rows at a render distance of 32
 * chunks, more than the texture has. Around the camera every tile is at block detail; see {@link #COARSE}.
 *
 * <p>With Distant Horizons the captured sections reach past render distance
 * (see {@link DhCoarseArchive}) and so do the tiles: its terrain reads the same
 * table. Past block detail Distant Horizons draws merged cells, two blocks on a
 * side at level one; a second set of tiles solves those cells with the same
 * transport, its rays ending after the same blocks, and shares this set's
 * textures (see {@link Store}).
 */
final class CoarseTiles {
    // In sections. A solve covers the tile and a collar whose faces give the tile
    // its bounce but are not published. An 18-block gather ray reads LINK sections
    // past the solve; the 56-block Sun ray reads SUN sideways and up.
    static final int COLLAR = 1, LINK = 2, SUN = 4;
    // Rows of a table written in one write, and in a frame at the least. A frame writes a row for each
    // millisecond the last one took, up to FRAME_ROWS: at three frames a second eight rows a frame held
    // every table for a second and more, longer than its solve, and the far tiles came a minute late.
    static final int UPLOAD_ROWS = 8, FRAME_ROWS = 64;
    // A frame's share of the walk outward, spent on tiles that have to be looked at again.
    private static final long WALK_NS = 250_000;
    private static final long EDIT_LEAD_NS = 2_000_000_000L;
    private static final int NEAR_LEAD = 3;
    /**
     * A tile away from the camera that shows a table is solved again for changed blocks once they have been
     * still this long, or have gone on changing for {@link #STIR_NS}. Water and lava finding their level in
     * caves the game has just made change a section every second or two; in a flight at a render distance of
     * 32 chunks half the solves of shown tiles came within five seconds of the same tile's last, one tile's 23
     * in a row, and every one of them was whole.
     */
    private static final long STILL_NS = 1_000_000L * Integer.getInteger("sunsunlantern.tileStillMs", 5000);
    private static final long STIR_NS = 4 * STILL_NS;
    // After an edit around the camera, tables are uploaded whole in a frame for this long:
    // the edited tile and the tiles around it that its light reaches.
    private static final long HURRY_NS = 2_000_000_000L;
    private static final long SLICE_NS = 500_000;
    /**
     * Whether a tile away from the camera that lies wholly under the ground waits for the lap's second time
     * out, behind every tile that has a cell under the open sky and shows nothing. The order is by distance
     * with height doubled, and at a render distance of 32 chunks the caves under the land in view were
     * solved before the land farther out. A camera that is itself under the ground keeps the order by distance:
     * what it sees is the cave.
     */
    private static final boolean SURFACE_FIRST =
        !"false".equals(System.getProperty("sunsunlantern.tileSurfaceFirst"));
    /** Tiles this many tiles from the camera's lead a Sun change. */
    private static final int LEAD = 1;
    /**
     * Display-clock units (0.5 s, the near field's fade for an edit) over which a table replaces the one shown
     * before it, when no release times the change. A tile keeps the rows of both tables for that long: at 0.93 s
     * a step of the Sun that every tile takes within two seconds filled 6016 of the texture's 6064 rows.
     */
    private static final double FADE = 0.5 * GiDisplayHistory.RATE;
    /** Display-clock units (1.85 s) over which a tile's first table replaces the light a mesh brought itself (Distant Horizons' own). */
    private static final double APPEAR = 1.85 * GiDisplayHistory.RATE;
    /**
     * Ray links kept for the next Sun: a twelfth of the heap, 128 MB at the least and 1 GB at the most.
     * Farther tiles give theirs up first and pay a fresh solve. It was an eighth while a link took four bytes;
     * with two, a tile's kept field is five eighths of what it was and a twelfth keeps the tiles an eighth did.
     * At a render distance of 32 chunks and 3 GB, a moving Sun's tiles keep 171 MB and none loses its links.
     */
    static final long FIELD_BYTES = Math.clamp(Long.getLong("sunsunlantern.tileLinkMb",
        Runtime.getRuntime().maxMemory() / 12 >> 20), 128, 1024) << 20;
    /**
     * Blocks from the camera's tile within which a shadow's edge is traced in thirds of a face (eight
     * more Sun rays for each face it crosses). A face is three pixels wide at 256 blocks on a screen
     * 1080 high; farther away a third of a face is under a pixel.
     */
    static final int DETAIL_BLOCKS = 256;
    /** A frame goes on writing finished tables for this long after its rows are spent. */
    private static final long UPLOAD_NS = 500_000;
    private static final boolean TIMING = Boolean.getBoolean("sunsunlantern.giTiming");
    /**
     * Tiles solved at once. A tile's solve reads only the capture it was given and publishes its own
     * core, so solves do not wait on one another. One thread filled the domain of the pack's distances
     * (about 300 tiles of 240 ms) a minute after joining and kept up with a camera only below ten blocks
     * a second; past that Distant Horizons' terrain showed the flat light it has without a tile. A
     * quarter of the processors, four at most, leaves the game's own meshing its threads.
     */
    static final int WORKERS = Math.clamp(Integer.getInteger("sunsunlantern.tileWorkers",
        Runtime.getRuntime().availableProcessors() / 4), 1, 4);
    private static final Executor WORKER = Executors.newFixedThreadPool(WORKERS, task -> {
        var thread = new Thread(task, "Sunsun Lantern tile diffuse field");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 2);
        return thread;
    });

    /** An inclusive range of sections. */
    record Box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        static Box receivers(CoarseScene.Snapshot scene) {
            return new Box(scene.sectionX(), scene.sectionY(), scene.sectionZ(),
                scene.sectionX() + scene.sectionWidth() - 1, scene.sectionY() + scene.sectionHeight() - 1,
                scene.sectionZ() + scene.sectionDepth() - 1);
        }
        boolean empty() { return maxX < minX || maxY < minY || maxZ < minZ; }
        Box grow(int sideways, int down, int up) {
            return new Box(minX - sideways, minY - down, minZ - sideways, maxX + sideways, maxY + up, maxZ + sideways);
        }
        Box intersect(Box other) {
            return new Box(Math.max(minX, other.minX), Math.max(minY, other.minY), Math.max(minZ, other.minZ),
                Math.min(maxX, other.maxX), Math.min(maxY, other.maxY), Math.min(maxZ, other.maxZ));
        }
        boolean contains(Box other) {
            return other.minX >= minX && other.minY >= minY && other.minZ >= minZ
                && other.maxX <= maxX && other.maxY <= maxY && other.maxZ <= maxZ;
        }
        CoarseField.Bounds blocks() {
            return new CoarseField.Bounds(minX << 4, minY << 4, minZ << 4,
                (maxX - minX + 1) << 4, (maxY - minY + 1) << 4, (maxZ - minZ + 1) << 4);
        }
    }

    record Key(int x, int y, int z) {
        static final int SECTIONS = CoarseTileDirectory.SECTIONS;
        Box sections() {
            return new Box(x * SECTIONS, y * SECTIONS, z * SECTIONS,
                x * SECTIONS + SECTIONS - 1, y * SECTIONS + SECTIONS - 1, z * SECTIONS + SECTIONS - 1);
        }
    }

    /** What one tile publishes, solves and reads inside the captured receiver domain. */
    record Plan(Box core, Box solve, Box link, Box sun) {
        static Plan of(Key key, Box receivers) {
            Box tile = key.sections(), core = tile.intersect(receivers);
            if (core.empty()) return null;
            Box solve = tile.grow(COLLAR, COLLAR, COLLAR).intersect(receivers);
            return new Plan(core, solve, solve.grow(LINK, LINK, LINK), solve.grow(SUN, LINK, SUN));
        }
    }

    /**
     * @param atlas the table at block detail, or null when only the other was made
     * @param coarse the table at lower detail, made when neither the beam nor the sky reaches the tile, or null
     */
    record Result(CoarseField field, CoarseAtlas atlas, CoarseAtlas coarse, long workerNs, boolean relit, long[] phaseNs) {
        float celestialPeak() { return (atlas != null ? atlas : coarse).celestialPeak(); }
    }

    static final class Job {
        final Key key;
        final Plan plan;
        final CoarseScene.Snapshot scene;
        final long generation;
        // The Sun it is solved for.
        Sun sun;
        final CompletableFuture<Result> result = new CompletableFuture<>();
        // The tile that asked. One that left the domain and came back is another tile.
        Tile tile;
        int revision;
        boolean handoff, obsolete;
        // Started ahead of the walk outward, for an edit.
        boolean edit;
        // A whole solve of a tile away from the camera that already shows a table.
        boolean again;
        // Whether shadow edges are traced in thirds of a face.
        boolean detail = true;
        // The shift of the lower detail it may be published at (see COARSE), or zero; and whether the tile was
        // away from the camera when the solve began, so that the table at block detail is made only if needed.
        int coarse;
        boolean far;
        // When the worker took it, or zero.
        volatile long started;

        Job(Key key, Plan plan, CoarseScene.Snapshot scene, long generation) {
            this.key = key; this.plan = plan; this.scene = scene; this.generation = generation;
        }

        /** A prior field is passed only when nothing its links read has changed. */
        void submit(Executor executor, CoarseField prior, Sun sun, Quality quality, CoarseFieldBuffers.Pool pool) {
            executor.execute(() -> {
                if (result.isCancelled()) return;
                try (var lease = pool.borrow()) {
                    long start = System.nanoTime();
                    started = start;
                    Box solve = plan.solve;
                    // Held lights stay with the near field: their reach ends inside it, and a
                    // moving hand would restart every nearby tile on each frame.
                    var prepared = scene.prepare(solve.minX, solve.minY, solve.minZ, solve.maxX, solve.maxY, solve.maxZ);
                    CoarseField field = prior;
                    if (field == null) field = new CoarseField(prepared, plan.solve.blocks(), sun, quality,
                        scene.level(), lease.buffers());
                    field.edgeDetail(detail);
                    if (prior != null) field.restart(prepared, sun, lease.buffers());
                    while (!field.complete()) {
                        if (result.isCancelled()) return;
                        field.advance(SLICE_NS);
                    }
                    long[] phaseNs = field.phaseNs();
                    while (!field.prepareSnapshot(SLICE_NS)) if (result.isCancelled()) return;
                    // Away from the camera the lower detail is made first: it tells whether the beam or the sky
                    // reaches the tile, and where neither does it is the table shown. Around the camera the
                    // table at block detail is shown and the other kept for when the camera has left.
                    CoarseAtlas atlas = null, lower = null;
                    var only = plan.core.blocks();
                    if (coarse > 0 && far) {
                        lower = build(new CoarseAtlas.Builder(field, prepared, only, coarse));
                        if (lower == null) return;
                        if (lower.faces() == 0 || lower.celestialPeak() > SUNLESS) lower = null;
                    }
                    if (lower == null) {
                        atlas = build(new CoarseAtlas.Builder(field, prepared, only));
                        if (atlas == null) return;
                        if (coarse > 0 && !far && atlas.faces() != 0 && atlas.celestialPeak() <= SUNLESS) {
                            lower = build(new CoarseAtlas.Builder(field, prepared, only, coarse));
                            if (lower == null) return;
                        }
                    }
                    field.park();
                    lease.recycle();
                    result.complete(new Result(field, atlas, lower, System.nanoTime() - start, prior != null, phaseNs));
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
        }

        /** @return the finished table, or null when the solve was stopped */
        private CoarseAtlas build(CoarseAtlas.Builder builder) {
            while (!builder.complete()) {
                if (result.isCancelled()) return null;
                builder.advance(SLICE_NS);
            }
            return builder.result();
        }
    }

    /** LOST: only the Sun changed, but the ray links were given up for memory, so the solve is whole. */
    enum Need { NONE, RELIGHT, LOST, FRESH }

    // settle() can describe a future Sun while the directory still points at an
    // earlier solve. Only the displayed table can cross the handoff.
    record Displayed(Plan plan, CoarseScene.Witness scene, long generation, int revision) {}

    static final class Tile {
        final Key key;
        int revision, solvedRevision;
        Displayed displayed;
        // While retained, one bit per chunk in each vertical half. A completed
        // chunk cannot fall back to the old table again if its new one is evicted.
        long[] handedOver;
        // The plan and Sun of the solve whose result this tile shows, and the columns of its capture that the
        // solve's rays read.
        Plan solved;
        CoarseScene.Witness scene;
        // The token of the capture last found to hold the blocks of this tile's solve unchanged.
        Object unchanged;
        long generation, checkedGeneration;
        // The Sun of that solve, and whether the last need() found nothing but the Sun changed.
        Sun sun;
        boolean sunOnly;
        // The most light from the beam or the sky any face of that solve holds (CoarseAtlas.celestialPeak).
        float celestial = Float.POSITIVE_INFINITY;
        // Needs nothing for checkedGeneration, and no section its rays read has changed since that was found.
        boolean checked;
        // Whether no cell of the tile is under the open sky, in the capture with this token.
        boolean buried;
        Object buriedIn;
        boolean buried(Plan plan, CoarseScene.Snapshot captured) {
            if (buriedIn != captured.token()) {
                Box core = plan.core;
                buried = !captured.seesSky(core.minX, core.minZ, core.maxX, core.maxZ, core.maxY);
                buriedIn = captured.token();
            }
            return buried;
        }
        CoarseField field;
        long fieldBytes;
        // Shown rows, the rows they are fading in from, and uploaded rows not yet shown.
        int row = -1, rows, faces, mask;
        // The detail of the shown table (the shift of CoarseTileDirectory's entry) and of the staged one.
        int shift, stagedShift;
        // Shown at block detail around the camera: the same solve's table at lower detail, written over it
        // once the camera has left.
        CoarseAtlas lower;
        int priorRow = -1, priorRows;
        double priorEnd;
        // The fade in which the first table replaced the mesh's own light, on the directory's clock.
        int appearStart, appearMs;
        int stagedRow = -1, stagedRows, stagedFaces, stagedMask;
        // Around the camera: the rows of the table shown before the one faded from, kept for the next. A fade
        // there lasts past the next step of the Sun, so a tile holds three tables; a run of rows for the third,
        // found anew at each step in a texture that far tables had filled, cost the farthest tiles theirs.
        int spareRow = -1, spareRows;
        long stagedGeneration;

        // Waiting to be solved again: the columns last looked at, the capture they were in, when they were
        // last found changed and when the wait began.
        CoarseScene.Witness stirred;
        Object stirredIn;
        long stirredNs, waitingNs;
        /** Whether the blocks the plan's rays read have been still for STILL_NS, or changing for STIR_NS. */
        boolean still(Plan plan, CoarseScene.Snapshot captured, long now) {
            Box sun = plan.sun;
            if (stirred == null) waitingNs = now;
            if (stirred == null || captured.token() != stirredIn && !captured.unchangedSince(stirred,
                sun.minX, sun.minY, sun.minZ, sun.maxX, sun.maxY, sun.maxZ)) {
                stirred = captured.witness(sun.minX, sun.minZ, sun.maxX, sun.maxZ);
                stirredNs = now;
            }
            stirredIn = captured.token();
            return now - stirredNs >= STILL_NS || now - waitingNs >= STIR_NS;
        }

        Tile(Key key) { this.key = key; }

        void displayed() {
            displayed = new Displayed(solved, scene, generation, solvedRevision);
        }

        Need need(Plan plan, CoarseScene.Snapshot captured, long sunGeneration) {
            sunOnly = false;
            if (solved == null || !solved.solve.contains(plan.solve)) return Need.FRESH;
            Box link = solved.link, sun = solved.sun;
            // The capture is the same object until a section changes: with nothing changed since the last step of
            // the Sun, the walk past 240 tiles reads no section at all. Reading them took it 0.3 s of frames.
            boolean sameBlocks = captured.token() == unchanged;
            if (!sameBlocks) {
                if (!captured.unchangedSince(scene, link.minX, link.minY, link.minZ, link.maxX, link.maxY, link.maxZ))
                    return Need.FRESH;
                sameBlocks = captured.unchangedSince(scene, sun.minX, sun.minY, sun.minZ, sun.maxX, sun.maxY, sun.maxZ);
                if (sameBlocks) unchanged = captured.token();
            }
            if (generation == sunGeneration && sameBlocks) return Need.NONE;
            sunOnly = sameBlocks;
            // The field may reach past a domain that has since shrunk; those faces are no longer drawn.
            if (field != null) return Need.RELIGHT;
            return sameBlocks ? Need.LOST : Need.FRESH;
        }
    }

    private record Upload(Tile tile, Job job, Result done, CoarseAtlas atlas, int row) {}

    /**
     * The textures and directory the tile sets share, and the clock their fades run on. Each set
     * borrows rows from the one table texture and writes its own directory blocks.
     */
    /** The light from a beam or a sky of strength one below which a tile away from the camera leaves the Sun's steps out. */
    private static final float SUNLESS = Float.parseFloat(System.getProperty("sunsunlantern.tileSunless", "0.002"));

    /**
     * The detail a tile that neither the beam nor the sky reaches is held at away from the camera: the faces
     * of one direction in a cube of {@code 1 << COARSE} blocks share one entry (zero: every face its own).
     * Such a tile lies under the ground and cannot be seen from under the sky; its light is lamps' and
     * lava's. At a render distance of 32 chunks with Distant Horizons these tiles held 21480 of the 26572
     * rows the tables needed, and the texture has 24576. Within {@link #LEAD} tiles of the camera, 64 blocks
     * at the least, a tile is at block detail: one the camera comes to is solved again, shows its lower
     * detail until that table is whole, and goes back to it without a solve when the camera is more than
     * {@link #KEEP} tiles away. Only block-detail tiles do this; Distant Horizons' merged cells keep the surface.
     */
    static final int COARSE = Math.clamp(Integer.getInteger("sunsunlantern.tileCoarse", 1), 0, 4);
    private static final int KEEP = 2;

    /** For tests: the tile texture is at most this high, as on a device with a small limit. */
    private static final int PAGE_ROWS = Integer.getInteger("sunsunlantern.tilePageRows", 0);

    static final class Store {
        private CoarseTileDirectory directory;
        private GpuTexture keys, light;
        private GpuTextureView keysView, lightView;
        private double clockBase = Double.NaN;
        // Moves on when the directory is made again: every set forgets its tiles.
        private int epoch;

        Store() {}
        Store(CoarseTileDirectory directory) { this.directory = directory; }

        GpuTextureView keysView() { return keysView; }
        GpuTextureView lightView() { return lightView; }
        long gpuBytes() { return directory == null ? 0 : (long) directory.rows() * CoarseAtlas.ROW_BYTES; }
        /** The display clock in the directory's fade units. */
        int clockMs(double clock) {
            return Double.isNaN(clockBase) ? 0 : (int) Math.round((clock - clockBase) * 1000);
        }
        void begin(double clock) { if (Double.isNaN(clockBase)) clockBase = clock; }

        /**
         * Rows for the tables of a domain {@code span} sections wide whose middle {@code resident} sections are
         * the game's own chunks. Tables are at most half full and round up to a power of two. A column of the
         * game's chunks holds its caves and filled 5.4 rows in the measured world, over half of them below
         * height zero; a column read from Distant Horizons, which keeps the surface, under one. A fade holds
         * two tables, and the tiles around the camera three. Sized for the Distant Horizons columns alone, a
         * render distance of 16 chunks needed 9300 rows at rest of the 6208 the texture had, and the far tiles
         * lost their tables a thousand times in ten minutes.
         */
        static int tableRows(int span, int resident) {
            resident = Math.clamp(resident, 0, span);
            int chunks = Math.ceilDiv(13 * resident * resident, 2) + span * span - resident * resident + 1024;
            return Math.max(Math.clamp(Math.ceilDiv(6 * span * span, 64) * 64, 1024, 4032), Math.ceilDiv(chunks, 64) * 64);
        }

        /** @param tables rows wanted for every set's tables, the directory not included */
        void resources(int tables) {
            int wanted = CoarseTileDirectory.ROWS + tables;
            var device = RenderSystem.getDevice();
            int limit = Math.min(device.getDeviceInfo().limits().maxTextureSizeForFormat(GpuFormat.RGBA32_SINT),
                device.getDeviceInfo().limits().maxTextureSizeForFormat(GpuFormat.RGBA16_FLOAT));
            if (limit < CoarseAtlas.WIDTH * CoarseAtlas.LAYERS || limit < CoarseTileDirectory.ROWS + 64)
                throw new IllegalStateException("tile texture exceeds " + limit);
            // Past the texture's height the rows go on in pages beside the first, as many as its width has room for.
            int most = (PAGE_ROWS > 0 ? Math.min(limit, PAGE_ROWS) : limit) / 64 * 64;
            int pages = Math.clamp(Math.ceilDiv(wanted, most), 1, limit / (CoarseAtlas.WIDTH * CoarseAtlas.LAYERS));
            int pageRows = Math.min(Math.ceilDiv(wanted, pages * 64) * 64, most), rows = pages * pageRows;
            if (directory != null && directory.rows() == rows && directory.pageRows() == pageRows) return;
            close();
            int usage = GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING;
            try {
                keys = device.createTexture("Sunsun Lantern tile world faces", usage,
                    GpuFormat.RGBA32_SINT, CoarseAtlas.WIDTH * pages, pageRows, 1, 1);
                light = device.createTexture("Sunsun Lantern tile transport", usage,
                    GpuFormat.RGBA16_FLOAT, CoarseAtlas.WIDTH * CoarseAtlas.LAYERS * pages, pageRows, 1, 1);
                keysView = device.createTextureView(keys); lightView = device.createTextureView(light);
            } catch (RuntimeException failure) {
                close();
                throw failure;
            }
            directory = new CoarseTileDirectory(rows, pageRows);
        }

        /** Writes whole rows of one table, or of the directory: they lie in one page. */
        void writeKeys(CommandEncoder encoder, ByteBuffer staging, int row, int count) {
            int page = row / directory.pageRows();
            TextureUpload.write(encoder, keys, staging, page * CoarseAtlas.WIDTH, row - page * directory.pageRows(),
                CoarseAtlas.WIDTH, count);
        }
        void writeLight(CommandEncoder encoder, ByteBuffer staging, int row, int count) {
            int page = row / directory.pageRows();
            TextureUpload.write(encoder, light, staging, page * CoarseAtlas.WIDTH * CoarseAtlas.LAYERS,
                row - page * directory.pageRows(), CoarseAtlas.WIDTH * CoarseAtlas.LAYERS, count);
        }

        /** Writes the directory rows the sets changed this frame. */
        void flush(ByteBuffer staging) {
            if (directory == null) return;
            for (int row = directory.takeDirtyRow(); row >= 0; row = directory.takeDirtyRow()) {
                staging.clear(); directory.row(staging, row);
                writeKeys(RenderSystem.getDevice().createCommandEncoder(), staging, row, 1);
            }
        }

        /** Forget every tile and keep the textures: the directory is cleared before the next draw. */
        void clear() {
            if (directory != null) directory = new CoarseTileDirectory(directory.rows(), directory.pageRows());
            clockBase = Double.NaN; epoch++;
        }

        void close() {
            directory = null; clockBase = Double.NaN; epoch++;
            if (keysView != null) { keysView.close(); keysView = null; }
            if (lightView != null) { lightView.close(); lightView = null; }
            if (keys != null) { keys.close(); keys = null; }
            if (light != null) { light.close(); light = null; }
        }
    }

    /** 0 for blocks; past it a cell is 2^level blocks on a side and a section 16 cells. */
    final int level;
    private final Store store;
    private int epoch = -1;
    private final Map<Key, Tile> tiles = new HashMap<>();
    private List<Key> order = List.of();
    private Box orderReceivers;
    // Each tile's plan for these receivers. Every frame asks for the plan of every tile in turn, and making
    // one anew each time was seven boxes a tile: tens of megabytes a second for the collector.
    private final HashMap<Key, Plan> plans = new HashMap<>();
    private Box plansFor;
    private Plan plan(Key key) {
        if (plansFor != orderReceivers) { plans.clear(); plansFor = orderReceivers; }
        Plan plan = plans.get(key);
        if (plan == null && !plans.containsKey(key)) plans.put(key, plan = Plan.of(key, orderReceivers));
        return plan;
    }
    private CoarseScene.Hole orderHole;
    // The walk outward goes on from the tile it last started and comes back to the camera
    // at the end, so a tile that keeps changing has one turn a lap and the far ones theirs.
    // It starts over when the shown Sun changes, the camera crosses a section, or a block
    // is edited beside the camera; and it goes back to the nearest tile that was waiting for
    // its capture once that is read.
    private int orderX, orderY, orderZ, cursor, lapStarts, retry = Integer.MAX_VALUE;
    // A lap goes out twice. First it starts the tiles around the camera and, farther out, only
    // tiles that show nothing: a far tile the camera is walking towards must not wait behind
    // nearer ones that are solved again for a chunk that loaded under them. Then it goes back to
    // the first shown tile that needs a solve. The tiles around the camera are never put off:
    // a block set there changes their light too.
    private boolean refresh, surfaceFirst;
    private int shownWaiting = Integer.MAX_VALUE;
    private long walkShown;
    // Tiles that hold a block edit not yet solved for, oldest first. They are solved before
    // the walk outward, those around the camera first, until they have had EDIT_LEAD_NS of
    // the worker while other tiles waited; around the camera, three times that. Water that
    // never stops flowing must hold up neither the Sun, the tiles still to come, another
    // tile's edit, nor a block the player sets.
    private final LinkedHashSet<Key> edited = new LinkedHashSet<>();
    private long editNs, hurryStart;
    private boolean hurried;
    private Quality quality;
    // Solves running or waiting on the worker, oldest first, and the one started last.
    private final ArrayList<Job> running = new ArrayList<>();
    private final int jobs;
    private Job lastStarted;
    private Upload uploading;
    // The Suns of this frame's update, the display clock, and the tables written over the ones shown (giTiming).
    private long shownGeneration, leadingGeneration;
    private double clock;
    private int replaced;
    private ByteBuffer replaceStaging;
    private int uploadedRows, frameRows = UPLOAD_ROWS, uploadBudget;
    private long lastUpdate;
    // giTiming only: the time all of a table's writes took, and its longest frame.
    private long uploadNs, uploadPeakNs;
    private boolean failed;

    /**
     * The arrays a solve works in, kept between solves: one bank for each worker, whichever set of tiles its
     * solve is for, since the sets share the workers. A bank grows to its worker's largest tile, 17 MB at a
     * render distance of 32, and several of its arrays are then more than half a heap region, which the
     * collector sets apart and frees only by marking the whole heap. The limit was once 24 MB for all of a
     * set's banks: banks past it were thrown away after every solve, 380 such arrays in a three minute
     * flight against 41 from the rest of the game, and the collector answered with ten full collections of
     * a third of a second each where the game alone has three.
     */
    private static final long BANK_BYTES = 32L << 20;
    private static CoarseFieldBuffers.Pool buffers = new CoarseFieldBuffers.Pool(WORKERS, WORKERS * BANK_BYTES);

    /** @param jobs solves this set may have running at once */
    CoarseTiles(int level, Store store, int jobs) {
        this.level = level; this.store = store; this.jobs = jobs;
    }

    boolean ready() { return !failed && store.keysView != null; }

    Tile tile(Key key) { return tiles.computeIfAbsent(key, Tile::new); }

    private static boolean inside(CoarseScene.Hole hole, Key key) {
        return hole != null && hole.contains(key.x * Key.SECTIONS, key.z * Key.SECTIONS);
    }

    /** Before either set publishes, prevent a late completion from crossing
     * the boundary. A stale first block solve must not retire the old table.
     * Ordinary replacements of shown block tables keep their edit policy. */
    void guard(CoarseTiles blocks, CoarseScene.Snapshot fine, CoarseScene.Snapshot merged) {
        if (epoch != store.epoch || blocks.epoch != store.epoch) return;
        guardJobs(merged.hole(), merged, this);
        blocks.guardJobs(merged.hole(), fine, this);
    }

    private void guardJobs(CoarseScene.Hole hole, CoarseScene.Snapshot captured, CoarseTiles parents) {
        for (Job job : running) guard(job, hole, captured, parents);
        if (uploading != null) {
            guard(uploading.job, hole, captured, parents);
            if (uploading.job.obsolete) {
                store.directory.free(uploading.row, uploading.atlas.height());
                uploading.tile.field = null;
                uploading.tile.fieldBytes = 0;
                uploading.tile.lower = null;
                uploading = null;
            }
        }
    }

    void guard(Job job, CoarseScene.Hole hole, CoarseScene.Snapshot captured, CoarseTiles parents) {
        if (job.obsolete) return;
        if (level == 1) {
            if (inside(hole, job.key)) job.obsolete = true;
            return;
        }
        if (!job.handoff) {
            if (job.tile.row >= 0 || hole == null) return;
            Key parent = new Key(job.key.x >> 1, job.key.y >> 1, job.key.z >> 1);
            Tile source = parents.tiles.get(parent);
            if (source == null || source.row < 0 || !inside(hole, parent)) return;
            job.handoff = true;
        }
        // The worker can finish between this check and acceptDone in the same frame.
        Box read = job.plan.sun;
        if (job.tile.revision != job.revision || job.scene != captured && !captured.matches(
            job.scene.witness(read.minX, read.minZ, read.maxX, read.maxZ), read)) job.obsolete = true;
    }

    interface Residency { boolean loaded(int sx, int sz); }

    /** After block publication and before the merged set's walk, keep only
     * already displayed rows. Neither a solve nor a partial upload qualifies. */
    void handoff(CoarseTiles blocks, Residency residency, CoarseScene.Snapshot fine,
                 CoarseScene.Snapshot merged, long generation) {
        if (epoch != store.epoch) return;
        var hole = merged.hole();
        if (hole == null && orderHole == null) return;
        for (Tile tile : tiles.values()) {
            Key key = tile.key;
            boolean inside = inside(hole, key);
            if (!inside && tile.handedOver == null) continue;
            Displayed source = tile.displayed;
            if (source == null && tile.stagedRow < 0) continue;
            boolean valid = source != null && source.generation == generation && source.revision == tile.revision
                && merged.matches(source.scene, source.plan.sun);
            if (!inside && valid) {
                store.directory.clearPrior(level, key.x, key.y, key.z);
                store.directory.set(level, key.x, key.y, key.z, tile.row, tile.mask, 0, 0);
                tile.handedOver = null;
                continue;
            }
            if (valid && tile.handedOver == null) tile.handedOver = new long[2];
            long lower = valid ? pending(blocks, residency, fine, merged, tile, 0) : 0;
            long upper = valid ? pending(blocks, residency, fine, merged, tile, 1) : 0;
            // The staged solve can be for a different Sun or different geometry.
            // The old table needs only its own witness, never links or fade rows.
            tile.solved = null; tile.scene = null; tile.field = null; tile.fieldBytes = 0;
            tile.stirred = null; tile.checked = false;
            if ((lower | upper) == 0) {
                release(tile);
                continue;
            }
            releaseAlternates(tile);
            store.directory.retain(key.x, key.y, key.z, tile.row, tile.mask, lower, upper);
        }
    }

    /** Four block tiles per half, sixteen independently resident chunks per tile. */
    private static long pending(CoarseTiles blocks, Residency residency, CoarseScene.Snapshot fine,
                                CoarseScene.Snapshot merged, Tile tile, int half) {
        Key key = tile.key;
        long mask = 0;
        int ty = key.y * 2 + half;
        for (int z = 0; z < 8; z += 4) for (int x = 0; x < 8; x += 4) {
            long chunks = 0;
            boolean unread = false;
            for (int dz = z; dz < z + 4; dz++) for (int dx = x; dx < x + 4; dx++) {
                long bit = 1L << (dx + 8 * dz);
                if ((tile.handedOver[half] & bit) != 0) continue;
                int sx = 8 * key.x + dx, sz = 8 * key.z + dz;
                if (!residency.loaded(sx, sz) || !merged.mergedReceivers(sx >> 1, ty * 2, sz >> 1)) continue;
                switch (fine.slice(sx, ty * 4, sz)) {
                    case UNREAD -> { chunks |= bit; unread = true; }
                    case RECEIVERS -> chunks |= bit;
                    case EMPTY, REVOKED -> { }
                }
            }
            if (chunks == 0) continue;
            var block = blocks.tiles.get(new Key(key.x * 2 + x / 4, ty, key.z * 2 + z / 4));
            if (!unread && block != null && block.displayed != null && block.displayed.revision == block.revision
                && block.displayed.generation >= tile.displayed.generation
                && block.displayed.plan.core.contains(block.key.sections().intersect(Box.receivers(fine)))
                && fine.matches(block.displayed.scene, block.displayed.plan.sun)) tile.handedOver[half] |= chunks;
            else mask |= chunks;
        }
        return mask;
    }

    /**
     * @param shown the Sun the near field displays
     * @param leading the proposed or admitted Sun the near field will display next, or {@code shown}
     * @param releases the near field's accepted release of a generation, if any
     * @param mayStart whether a solve may start: the block-detail tiles go first
     * @return false once the tile textures cannot be made or written. The store's resources are made first.
     */
    boolean update(CoarseScene capture, CoarseScene.Snapshot captured, Vec3 eye, Source shown, Source leading,
                   LongFunction<GiDisplayHistory.Release> releases, double clock,
                   Quality requested, ByteBuffer staging, long now, boolean mayStart) {
        if (failed) return false;
        try {
            if (epoch != store.epoch) { reset(); epoch = store.epoch; }
            if (quality != requested) { reset(); quality = requested; }
            if (store.directory == null) throw new IllegalStateException("tile store not made");
            store.begin(clock);
            this.clock = clock; shownGeneration = shown.generation(); leadingGeneration = leading.generation();
            replaceStaging = staging;
            frameRows = (int) Math.clamp((now - lastUpdate) / 1_000_000, UPLOAD_ROWS, FRAME_ROWS);
            lastUpdate = now;
            reorder(captured, eye);
            changed(capture.takeChanged());
            boolean near = false;
            for (int[] section : capture.takeEdited()) near |= edited(section[0], section[1], section[2], now);
            if (near) hurry(shown, leading, now);
            // A table that needs no rows is settled at once. Finished tables are written one after another
            // until the frame's rows are spent and UPLOAD_NS has passed: one table a frame held a step of
            // the Sun that the workers had solved in a second for the three and a half that 212 frames take.
            uploadBudget = hurried && now - hurryStart < HURRY_NS ? Integer.MAX_VALUE : frameRows;
            lower(now);
            long uploadEnd = System.nanoTime() + UPLOAD_NS;
            do {
                while (uploading == null && acceptDone(now)) { }
                if (uploading != null) upload(staging, now, uploadEnd);
            } while (uploading == null && anyDone());
            show(shown, leading, releases, clock, now);
            // The worker solves the next tiles while this one's table is uploaded.
            while (mayStart && running.size() < jobs && schedule(capture, captured, shown, leading, now)) { }
            if (TIMING && now - coverageLogged >= 1_000_000_000L) { coverageLogged = now; logCoverage(captured, now); }
            return true;
        } catch (RuntimeException failure) {
            LanternClient.LOGGER.error("Tile diffuse transport failed at detail level {}; using native renderer routing",
                level, failure);
            reset(); failed = true;
            return false;
        }
    }

    private long coverageLogged;

    /** giTiming only: how many of the tiles that hold receivers show a table. */
    private void logCoverage(CoarseScene.Snapshot captured, long now) {
        int wanted = 0, shown = 0, sky = 0, skyShown = 0;
        for (Key key : order) {
            Plan plan = plan(key);
            if (plan == null) continue;
            Box core = plan.core;
            if (!captured.hasReceivers(core.minX, core.minY, core.minZ, core.maxX, core.maxY, core.maxZ)) continue;
            wanted++;
            Tile tile = tiles.get(key);
            // A solve that found no face has nothing to show and is not waited for.
            boolean has = tile != null && (tile.row >= 0 || tile.solved != null);
            if (has) shown++;
            if (captured.seesSky(core.minX, core.minZ, core.maxX, core.maxZ, core.maxY)) { sky++; if (has) skyShown++; }
        }
        int tables = 0;
        for (Tile tile : tiles.values()) if (tile.row >= 0) tables++;
        int linked = 0; long bytes = 0;
        for (Tile tile : tiles.values()) if (tile.field != null) { linked++; bytes += tile.fieldBytes; }
        LanternClient.LOGGER.info("GI tile coverage ns={} level={} wanted={} shown={} running={} workers={} linked={} linkBytes={} linkCap={} usedRows={} rows={} replaced={} tables={} sky={} skyShown={}",
            now, level, wanted, shown, running.size(), jobs, linked, bytes, FIELD_BYTES,
            store.directory.usedRows(), store.directory.rows(), replaced, tables, sky, skyShown);
    }

    /** Solves running or waiting on the worker. */
    int running() { return running.size(); }

    /** Solves started since the world loaded. */
    int started() { return started; }
    private int started;

    private Job runningFor(Key key) {
        for (Job job : running) if (job.key.equals(key)) return job;
        return null;
    }

    /** Takes the oldest finished solve. @return whether there was one */
    private boolean acceptDone(long now) {
        for (int i = 0; i < running.size(); i++) {
            if (!running.get(i).result.isDone()) continue;
            accept(running.remove(i), now);
            return true;
        }
        return false;
    }

    private void accept(Job job, long now) {
        Result done = job.result.join();
        editNs = job.edit ? editNs + done.workerNs() : Math.max(0, editNs - done.workerNs());
        Tile tile = tiles.get(job.key);
        if (tile == null || tile != job.tile || job.obsolete) return;
        tile.field = done.field();
        tile.fieldBytes = done.field().approximateBytes();
        // Block detail around the camera, and for a tile that shows it until the camera is KEEP tiles away.
        boolean fine = done.coarse() == null
            || done.atlas() != null && (leads(job.key) || tile.row >= 0 && tile.shift == 0 && within(job.key, KEEP));
        CoarseAtlas atlas = fine ? done.atlas() : done.coarse();
        tile.lower = fine ? done.coarse() : null;
        int row = atlas.faces() == 0 ? -1 : allocate(atlas.height(), tile, false);
        if (row < 0 && replaces(tile, job, atlas)) {
            replace(tile, job, done, atlas, now);
            return;
        }
        if (row < 0 && atlas.faces() != 0) row = allocate(atlas.height(), tile, true);
        if (row < 0) {
            // Nothing to show, or no room nearer than what is already shown.
            release(tile);
            settle(tile, job, done);
            if (level == 0 && atlas.faces() == 0) tile.displayed();
            if (TIMING) LanternClient.LOGGER.info("GI tile publish ns={} tile={} faces={} rows=0 workerNs={} relit={}",
                now, job.key, atlas.faces(), done.workerNs(), done.relit());
            trimFields();
            return;
        }
        uploading = new Upload(tile, job, done, atlas, row);
        uploadedRows = 0; uploadNs = uploadPeakNs = 0;
    }

    private void settle(Tile tile, Job job, Result done) {
        tile.celestial = done.celestialPeak();
        // A tile that leaves the Sun's steps out has no use for its ray links: at a render distance of 16 chunks
        // the caves' links filled the memory and eight sunlit tiles a step were solved whole for want of theirs.
        if (tile.celestial <= SUNLESS && !leads(tile.key)) { tile.field = null; tile.fieldBytes = 0; }
        tile.solved = job.plan; tile.generation = job.generation; tile.sun = job.sun;
        tile.solvedRevision = job.revision;
        // Plan.sun, the widest box the solve read.
        Box read = job.plan.sun;
        tile.scene = job.scene.witness(read.minX, read.minZ, read.maxX, read.maxZ); tile.unchanged = null;
        tile.checked = false;
    }

    /**
     * Whether a finished table may be written over the one its tile shows. With no rows left for a second
     * table, a tile that took a step of the Sun used to take the rows of the farthest tile that showed one: in a
     * view with more tiles than the texture holds, every step cost the farthest tiles their tables and a whole
     * solve each. The new table has the old one's height, is written whole within this frame and shows without
     * a fade. A tile around the camera never does this: it changes with the near field's release.
     */
    private boolean replaces(Tile tile, Job job, CoarseAtlas atlas) {
        return atlas.faces() != 0 && tile.row >= 0 && tile.stagedRow < 0 && tile.rows == atlas.height()
            && !leads(tile.key) && (job.generation <= shownGeneration || job.generation == leadingGeneration);
    }

    private void replace(Tile tile, Job job, Result done, CoarseAtlas atlas, long now) {
        write(tile, atlas);
        settle(tile, job, done);
        tile.displayed();
        replaced++;
        if (TIMING) LanternClient.LOGGER.info("GI tile publish ns={} tile={} faces={} rows={} workerNs={} relit={} usedRows={} generation={} replaced=true shift={}",
            now, job.key, atlas.faces(), atlas.height(), done.workerNs(), done.relit(), store.directory.usedRows(), job.generation, tile.shift);
        trimFields();
    }

    /** Writes a table over the first rows of the one the tile shows, within this frame, and shows it. */
    private void write(Tile tile, CoarseAtlas atlas) {
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        for (int from = 0; from < atlas.height(); from += UPLOAD_ROWS) {
            int count = Math.min(UPLOAD_ROWS, atlas.height() - from);
            replaceStaging.clear(); atlas.keys(replaceStaging, from, count);
            store.writeKeys(encoder, replaceStaging, tile.row + from, count);
            replaceStaging.clear(); atlas.light(replaceStaging, from, count);
            store.writeLight(encoder, replaceStaging, tile.row + from, count);
        }
        tile.faces = atlas.faces(); tile.mask = atlas.mask(); tile.shift = shift(atlas);
        if (store.clockMs(clock) >= tile.appearStart + tile.appearMs) tile.appearMs = 0;
        store.directory.set(level, tile.key.x, tile.key.y, tile.key.z, tile.row, tile.mask, tile.shift,
            tile.appearStart, tile.appearMs);
    }

    /** The detail a table was made at: the lower detail's tables are the grouped ones. */
    private static int shift(CoarseAtlas atlas) { return atlas.grouped() ? COARSE : 0; }

    /**
     * A tile shown at block detail that the camera has left goes to the lower detail the same solve made:
     * the smaller table is written over the first rows of the shown one within a frame, one tile a frame,
     * and the other rows are given back. No solve, and no fade: it is the same light, over 64 blocks away.
     */
    private void lower(long now) {
        for (Tile tile : tiles.values()) {
            if (tile.lower == null || tile.row < 0 || tile.shift != 0 || tile.stagedRow >= 0
                || within(tile.key, KEEP) || uploading != null && uploading.tile == tile || runningFor(tile.key) != null)
                continue;
            var atlas = tile.lower;
            tile.lower = null;
            if (atlas.height() > tile.rows) continue;
            int rows = tile.rows;
            write(tile, atlas);
            tile.rows = atlas.height();
            if (rows > tile.rows) store.directory.free(tile.row + tile.rows, rows - tile.rows);
            // A tile that leaves the Sun's steps out has no use for its ray links; see settle().
            tile.field = null; tile.fieldBytes = 0;
            if (TIMING) LanternClient.LOGGER.info("GI tile lower ns={} tile={} faces={} rows={} from={} usedRows={}",
                now, tile.key, atlas.faces(), tile.rows, rows, store.directory.usedRows());
            return;
        }
    }

    /**
     * @param evict whether tiles farther than the target give up the tables they show for it
     */
    private int allocate(int rows, Tile target, boolean evict) {
        // A tile around the camera stages its next table in the rows of the one it showed before.
        if (target.spareRow >= 0) {
            int spare = target.spareRow;
            target.spareRow = -1;
            if (target.spareRows == rows) return spare;
            store.directory.free(spare, target.spareRows);
        }
        int row = store.directory.allocate(rows);
        // A fade gives up the table it is fading from, the farthest first, before any tile gives up the one it shows.
        for (int i = order.size() - 1; row < 0 && i >= 0; i--) {
            Tile far = tiles.get(order.get(i));
            // The fades around the camera run with the near field's, past the next step of the Sun: their rows
            // come back to the tile as its third table, and ending them early cost a far tile its table each step.
            if (far == null || far.priorRow < 0 || leads(far.key)) continue;
            store.directory.free(far.priorRow, far.priorRows);
            store.directory.clearPrior(level, far.key.x, far.key.y, far.key.z);
            far.priorRow = -1;
            if (TIMING) LanternClient.LOGGER.info("GI tile rows short: fade of {} ended early for {}", far.key, target.key);
            row = store.directory.allocate(rows);
        }
        if (!evict) return row;
        // Nearer tiles take the rows of the farthest ones.
        for (int i = order.size() - 1; row < 0 && i >= 0; i--) {
            Key key = order.get(i);
            if (key.equals(target.key)) break;
            Tile far = tiles.get(key);
            if (far == null || far.row < 0) continue;
            release(far);
            far.solved = null; far.scene = null; far.field = null; far.fieldBytes = 0;
            if (TIMING) LanternClient.LOGGER.info("GI tile rows short: {} gave up its table for {}", far.key, target.key);
            row = store.directory.allocate(rows);
        }
        return row;
    }

    private void release(Tile tile) {
        if (tile.row >= 0) store.directory.free(tile.row, tile.rows);
        releaseAlternates(tile);
        store.directory.clear(level, tile.key.x, tile.key.y, tile.key.z);
        tile.displayed = null;
        tile.handedOver = null;
        tile.row = -1; tile.rows = tile.faces = 0;
        tile.shift = tile.stagedShift = 0; tile.lower = null;
    }

    private void releaseAlternates(Tile tile) {
        if (tile.priorRow >= 0) store.directory.free(tile.priorRow, tile.priorRows);
        if (tile.stagedRow >= 0) store.directory.free(tile.stagedRow, tile.stagedRows);
        if (tile.spareRow >= 0) store.directory.free(tile.spareRow, tile.spareRows);
        tile.priorRow = tile.stagedRow = tile.spareRow = -1;
    }

    private boolean anyDone() {
        for (Job job : running) if (job.result.isDone()) return true;
        return false;
    }

    private void upload(ByteBuffer staging, long now, long end) {
        if (uploadBudget <= 0 && System.nanoTime() >= end) return;
        var atlas = uploading.atlas;
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        long began = TIMING ? System.nanoTime() : 0;
        do {
            int count = Math.min(UPLOAD_ROWS, atlas.height() - uploadedRows);
            staging.clear(); atlas.keys(staging, uploadedRows, count);
            store.writeKeys(encoder, staging, uploading.row + uploadedRows, count);
            staging.clear(); atlas.light(staging, uploadedRows, count);
            store.writeLight(encoder, staging, uploading.row + uploadedRows, count);
            uploadedRows += count; uploadBudget -= count;
        } while (uploadedRows < atlas.height() && (uploadBudget > 0 || System.nanoTime() < end));
        if (TIMING) {
            long spent = System.nanoTime() - began;
            uploadNs += spent; uploadPeakNs = Math.max(uploadPeakNs, spent);
        }
        if (uploadedRows < atlas.height()) return;
        // Whole and not yet shown: show() moves the directory, so a draw never reads a half-written table.
        Tile tile = uploading.tile;
        Job job = uploading.job;
        if (tile.stagedRow >= 0) store.directory.free(tile.stagedRow, tile.stagedRows);
        tile.stagedRow = uploading.row; tile.stagedRows = atlas.height(); tile.stagedFaces = atlas.faces();
        tile.stagedMask = atlas.mask(); tile.stagedShift = shift(atlas); tile.stagedGeneration = job.generation;
        settle(tile, job, uploading.done);
        if (TIMING) LanternClient.LOGGER.info("GI tile publish ns={} level={} tile={} faces={} rows={} workerNs={} relit={} solved={} fieldBytes={} usedRows={} generation={} uploadNs={} uploadPeakNs={} detail={} celestial={} shift={} phaseNs={}",
            now, level, job.key, atlas.faces(), atlas.height(), uploading.done.workerNs(), uploading.done.relit(),
            uploading.done.field().faceCount(), tile.fieldBytes, store.directory.usedRows(), job.generation, uploadNs, uploadPeakNs,
            job.detail, uploading.done.celestialPeak(), tile.stagedShift, java.util.Arrays.toString(uploading.done.phaseNs()));
        uploading = null;
        trimFields();
    }

    /** Moves the directory to staged tables that may be shown, and returns the rows of finished fades. */
    private void show(Source shown, Source leading, LongFunction<GiDisplayHistory.Release> releases,
                      double clock, long now) {
        for (Tile tile : tiles.values()) {
            Key key = tile.key;
            if (tile.spareRow >= 0 && !leads(key)) {
                store.directory.free(tile.spareRow, tile.spareRows);
                tile.spareRow = -1;
            }
            if (tile.priorRow >= 0 && clock >= tile.priorEnd) retire(tile);
            if (tile.stagedRow < 0) continue;
            long generation = tile.stagedGeneration;
            // A table for a Sun the near field has already left is still newer than
            // the one shown here, so it is shown and the tile is solved again.
            if (generation > shown.generation()) {
                if (generation != leading.generation()) {
                    // Solved for a Sun that was never shown and no longer will be.
                    store.directory.free(tile.stagedRow, tile.stagedRows);
                    tile.stagedRow = -1; tile.generation = 0; tile.checked = false;
                    continue;
                }
                // Ahead of the near field: wait for its release unless nothing is shown here yet.
                if (tile.row >= 0) continue;
            }
            double start = clock, duration = FADE;
            var release = releases.apply(generation);
            // The tiles around the camera change with the near field, over its release. A tile farther out joins a
            // release that is about to end and otherwise fades at once: an ordinary step of the Sun is released over
            // most of the time to the next one, and a tile keeps the rows of the table it fades from until the fade
            // ends. With every tile in a twelve-second fade the tables needed twice their rows, the texture ran
            // out, and a hundred far tiles a step lost the table they showed and came back from the mesh's light.
            if (release != null && release.duration() > 0 && clock < release.start() + release.duration()
                && (leads(key) || release.start() + release.duration() - clock <= 2 * FADE)) {
                start = release.start(); duration = release.duration();
            }
            if (tile.priorRow >= 0) retire(tile);
            if (tile.row >= 0) {
                tile.priorRow = tile.row; tile.priorRows = tile.rows; tile.priorEnd = start + duration;
                store.directory.prior(level, key.x, key.y, key.z, tile.row, tile.mask, tile.shift, store.clockMs(start),
                    Math.max(1, (int) Math.round(duration * 1000)));
            }
            if (tile.row < 0) {
                tile.appearStart = store.clockMs(clock); tile.appearMs = (int) Math.round(APPEAR * 1000);
            } else if (store.clockMs(clock) >= tile.appearStart + tile.appearMs) tile.appearMs = 0;
            tile.row = tile.stagedRow; tile.rows = tile.stagedRows; tile.faces = tile.stagedFaces;
            tile.mask = tile.stagedMask; tile.shift = tile.stagedShift;
            tile.stagedRow = -1;
            tile.displayed();
            store.directory.set(level, key.x, key.y, key.z, tile.row, tile.mask, tile.shift, tile.appearStart, tile.appearMs);
            if (TIMING) LanternClient.LOGGER.info("GI tile show ns={} tile={} generation={} clock={} start={} duration={} fades={}",
                now, key, generation, clock, start, duration, tile.priorRow >= 0);
        }
    }

    /** Ends a fade: the table faded from gives up its rows, or keeps them for the tile's next table. */
    private void retire(Tile tile) {
        if (leads(tile.key) && tile.spareRow < 0) { tile.spareRow = tile.priorRow; tile.spareRows = tile.priorRows; }
        else store.directory.free(tile.priorRow, tile.priorRows);
        store.directory.clearPrior(level, tile.key.x, tile.key.y, tile.key.z);
        tile.priorRow = -1;
    }

    private boolean leads(Key key) { return within(key, LEAD); }

    /** Whether the tile is at most this many tiles from the camera's, on every axis. */
    private boolean within(Key key, int tiles) {
        int n = CoarseTileDirectory.SECTIONS;
        return Math.abs(key.x - Math.floorDiv(orderX, n)) <= tiles && Math.abs(key.y - Math.floorDiv(orderY, n)) <= tiles
            && Math.abs(key.z - Math.floorDiv(orderZ, n)) <= tiles;
    }

    /**
     * Whether every tile around the camera that can be solved holds a whole,
     * uploaded table for this generation. A tile whose surroundings are still
     * being captured does not hold up the Sun, and neither does a later edit.
     */
    boolean staged(CoarseScene capture, CoarseScene.Snapshot captured, long generation) {
        if (!ready() || orderReceivers == null || !orderReceivers.equals(Box.receivers(captured))) return false;
        for (Key key : order) {
            if (!leads(key)) continue;
            Plan plan = plan(key);
            Box core = plan.core, sun = plan.sun;
            if (!captured.hasReceivers(core.minX, core.minY, core.minZ, core.maxX, core.maxY, core.maxZ)) continue;
            Tile tile = tiles.get(key);
            if (tile != null && tile.solved != null && tile.generation == generation) continue;
            boolean working = runningFor(key) != null || uploading != null && uploading.tile == tile;
            if (!working && !capture.capturedAround(sun.minX, sun.minY, sun.minZ, sun.maxX, sun.maxY, sun.maxZ)) continue;
            return false;
        }
        return true;
    }

    /** The angle the Sun's direction turns in one step of its key, in degrees. */
    static final double SUN_STEP = 360.0 * CelestialGiKey.TIME_STEP / CelestialModel.DAY_TICKS;

    /**
     * How many of the Sun's steps pass between two solves of a tile that only follows the Sun and has lost its links: one within
     * two tiles of the camera, one more for every 128 blocks beyond, four at the most. A shadow's edge
     * moves with the Sun's angle whatever the distance, and far away the same move covers fewer pixels;
     * the strength and colour of the light are exact in every frame at every distance (the tables keep
     * the Sun's, the sky's and the lamps' light apart). With every tile following every step the workers
     * were busy for 21 of each 6 s on four threads, and held to one worker four tiles in ten missed
     * steps at random, near ones too.
     * @param blocks from the camera's tile to this one, the larger of the two horizontal distances */
    static int period(int blocks) { return Math.clamp((blocks + 127) / 128, 1, 4); }

    /**
     * Whether a shown tile leaves this step of the Sun out. Tiles of one period take turns, so each step
     * has its share of them. A tile that is a whole period behind is solved whatever its turn, and so is
     * every tile after a jump of the clock or when the Sun and the Moon change places.
     * @param turn the tile's own place in the rota, any number */
    static boolean waits(Sun solved, Sun target, int period, int turn) {
        if (period <= 1 || solved.power() > 0 != target.power() > 0) return false;
        double dot = Math.clamp(solved.x() * target.x() + solved.y() * target.y() + solved.z() * target.z(), -1, 1);
        double angle = Math.toDegrees(Math.acos(dot));
        // The same direction is another change, of the weather: as before, every tile takes it.
        if (angle < SUN_STEP / 16 || angle > (period - 0.5) * SUN_STEP) return false;
        long step = Math.round(Math.toDegrees(Math.atan2(target.y(), target.x())) / SUN_STEP);
        return Math.floorMod(step + turn, period) != 0;
    }

    private int period(Key key) { return period(blocks(key)); }

    /** Blocks from the camera's tile to this one, the larger of the two horizontal distances. */
    private int blocks(Key key) {
        int n = CoarseTileDirectory.SECTIONS;
        int tiles = Math.max(Math.abs(key.x - Math.floorDiv(orderX, n)), Math.abs(key.z - Math.floorDiv(orderZ, n)));
        return tiles << CoarseTileDirectory.BLOCK_SHIFT + level;
    }

    private void trimFields() {
        long bytes = 0;
        for (Tile tile : tiles.values()) bytes += tile.fieldBytes;
        for (int i = order.size() - 1; bytes > FIELD_BYTES && i >= 0; i--) {
            Tile tile = tiles.get(order.get(i));
            if (tile == null || tile.field == null) continue;
            bytes -= tile.fieldBytes;
            tile.field = null; tile.fieldBytes = 0;
        }
    }

    /** Keeps the nearest-first order and drops tiles that left the receiver domain. */
    private void reorder(CoarseScene.Snapshot captured, Vec3 eye) {
        Box receivers = Box.receivers(captured);
        var hole = captured.hole();
        int shift = 4 + level;
        int x = (int) Math.floor(eye.x) >> shift, y = (int) Math.floor(eye.y) >> shift, z = (int) Math.floor(eye.z) >> shift;
        if (receivers.equals(orderReceivers) && java.util.Objects.equals(hole, orderHole)
            && x == orderX && y == orderY && z == orderZ) return;
        // A tile's boxes end at the domain's edge; tiles that leave the hole the finer set fills are looked at again.
        if (!receivers.equals(orderReceivers) || !java.util.Objects.equals(hole, orderHole)) changed(null);
        // The camera is in another tile: the tiles at lower detail that are now around it are looked at again.
        int n = CoarseTileDirectory.SECTIONS;
        if (Math.floorDiv(x, n) != Math.floorDiv(orderX, n) || Math.floorDiv(y, n) != Math.floorDiv(orderY, n)
            || Math.floorDiv(z, n) != Math.floorDiv(orderZ, n))
            for (Tile tile : tiles.values()) if (tile.shift != 0 || tile.stagedShift != 0) tile.checked = false;
        orderReceivers = receivers; orderHole = hole; orderX = x; orderY = y; orderZ = z;
        order = order(receivers, x, y, z);
        var live = new HashSet<>(order);
        edited.retainAll(live);
        tiles.values().removeIf(tile -> {
            if (live.contains(tile.key)) return false;
            release(tile);
            if (uploading != null && uploading.tile == tile) {
                store.directory.free(uploading.row, uploading.atlas.height());
                uploading = null;
            }
            return true;
        });
        walkFrom(0); retry = Integer.MAX_VALUE;
    }

    private void walkFrom(int index) {
        cursor = index; refresh = false; shownWaiting = Integer.MAX_VALUE;
    }

    /** Has the tiles whose rays read a changed section looked at again; {@code null} is every tile.
     * The others keep what the last look found, so a change costs its neighbourhood and not the domain. */
    private void changed(List<int[]> sections) {
        if (sections == null) {
            for (Tile tile : tiles.values()) tile.checked = false;
            return;
        }
        for (int[] at : sections) affected(at[0], at[1], at[2], false);
    }

    /** In block sections. This invalidates a handoff even when the merged archive
     * has yet to observe a client edit. It does not put a tile on the edit queue. */
    void revoke(int sx, int sy, int sz) {
        if (orderReceivers != null)
            affected(sx >> level, sy == CoarseScene.ALL_HEIGHTS ? sy : sy >> level, sz >> level, true);
    }

    private void affected(int sx, int sy, int sz, boolean revoke) {
        // Plan.sun, the widest box a tile reads: SUN sideways and up from its solve, LINK down.
        int n = CoarseTileDirectory.SECTIONS, side = COLLAR + SUN, below = COLLAR + LINK;
        int bottom = sy == CoarseScene.ALL_HEIGHTS ? orderReceivers.minY : sy - side;
        int top = sy == CoarseScene.ALL_HEIGHTS ? orderReceivers.maxY : sy + below;
        for (int y = Math.floorDiv(bottom, n); y <= Math.floorDiv(top, n); y++)
            for (int z = Math.floorDiv(sz - side, n); z <= Math.floorDiv(sz + side, n); z++)
                for (int x = Math.floorDiv(sx - side, n); x <= Math.floorDiv(sx + side, n); x++) {
                    Tile tile = tiles.get(new Key(x, y, z));
                    if (tile == null) continue;
                    if (revoke) tile.revision++;
                    else tile.checked = false;
                }
    }

    /** @return whether the edit is around the camera and may lead */
    private boolean edited(int sx, int sy, int sz, long now) {
        int n = CoarseTileDirectory.SECTIONS;
        var key = new Key(Math.floorDiv(sx, n), Math.floorDiv(sy, n), Math.floorDiv(sz, n));
        if (!edited.add(key)) return false;
        if (TIMING) LanternClient.LOGGER.info("GI tile edit ns={} tile={}", now, key);
        if (!leads(key) || editNs >= NEAR_LEAD * EDIT_LEAD_NS) return false;
        // The tiles its light reaches are the ones around the camera too.
        walkFrom(0);
        return true;
    }

    /**
     * A block was edited around the camera: a lamp taken away must not go on
     * lighting the floor while a cave far below is solved. The running solve of
     * another tile is stopped and its time counted against the edits' lead, so
     * water flowing beside the camera stops only so much. A solve for another
     * edit around the camera is left to finish, and so is one a coming Sun waits
     * for; a stopped solve for an edit farther away keeps its turn. Until
     * HURRY_NS has passed, a finished table is uploaded in one frame.
     */
    private void hurry(Source shown, Source leading, long now) {
        hurried = true; hurryStart = now;
        // A free worker takes the edit; with none free the solve started last gives up its own.
        if (running.size() < jobs) return;
        for (int i = running.size() - 1; i >= 0; i--) {
            Job job = running.get(i);
            if (job.result.isDone() || leads(job.key)
                && (job.edit || leading.generation() != shown.generation())) continue;
            if (job.edit) edited.add(job.key);
            long started = job.started;
            if (started != 0) editNs += Math.max(0, System.nanoTime() - started);
            if (TIMING) LanternClient.LOGGER.info("GI tile stop ns={} tile={}", now, job.key);
            job.result.cancel(false);
            running.remove(i);
            return;
        }
    }

    private enum Step { STARTED, WAITING, SHOWN, STIRRING, SETTLED, CHECKED }

    /**
     * Whether a tile away from the camera that already shows a table is being solved whole again for
     * changed blocks. One worker's time goes to such solves and the rest to tiles that show nothing
     * yet, to the Sun and to the tiles around the camera. A Sun change is not held to one worker: it
     * reaches every tile once and then stops, and held to one worker the far tiles took a step of
     * the Sun later than its six seconds, four in ten missed it, and a jump of the clock took 19 s. Water or lava that keeps flowing in a cave changes a section
     * every second or two for as long as the world is loaded, and every tile within its rays' reach
     * is then solved again: on a Radeon 780M host with four workers that took 395 s of worker time
     * in a run whose first solves took 65 s, three workers' worth while the camera stood still.
     */
    private boolean solvingAgain() {
        for (Job job : running) if (job.again && !job.result.isDone()) return true;
        return false;
    }

    /** @return whether a solve was started */
    private boolean schedule(CoarseScene capture, CoarseScene.Snapshot captured, Source shown, Source leading, long now) {
        // A coming Sun waits for the tiles around the camera and for nothing else.
        if (leading.generation() != shown.generation())
            for (Key key : order)
                if (leads(key) && consider(key, capture, captured, shown, leading, now, false) == Step.STARTED) return true;
        if (startEdited(capture, captured, shown, leading, now)) return true;
        surfaceFirst = SURFACE_FIRST && captured.seesSky(orderX, orderZ, orderX, orderZ, orderY);
        if (walkShown != leading.generation()) { walkShown = leading.generation(); walkFrom(0); }
        if (retry < cursor && capture.quiet()) { walkFrom(retry); retry = Integer.MAX_VALUE; }
        long deadline = System.nanoTime() + WALK_NS;
        while (cursor < order.size()) {
            Key key = order.get(cursor++);
            // Its turn is above.
            if (edited.contains(key)) continue;
            Step step = consider(key, capture, captured, shown, leading, now, !refresh);
            if (step == Step.STARTED) { lapStarts++; return true; }
            if (step == Step.WAITING) retry = Math.min(retry, cursor - 1);
            if (step == Step.SHOWN || step == Step.STIRRING) shownWaiting = Math.min(shownWaiting, cursor - 1);
            if (step != Step.CHECKED && System.nanoTime() >= deadline) break;
        }
        if (cursor < order.size()) return false;
        if (!refresh && shownWaiting != Integer.MAX_VALUE) {
            cursor = shownWaiting; refresh = true; shownWaiting = Integer.MAX_VALUE;
            return false;
        }
        // Nothing else was waiting.
        if (lapStarts == 0) editNs = 0;
        lapStarts = 0;
        walkFrom(0);
        return false;
    }

    /** Starts the tile whose edit has waited longest and may lead. One whose capture is not
     * read yet goes back to the walk outward. */
    private boolean startEdited(CoarseScene capture, CoarseScene.Snapshot captured, Source shown, Source leading,
                                long now) {
        if (edited.isEmpty()) return false;
        for (int pass = 0; pass < 2; pass++) {
            boolean near = pass == 0;
            if (editNs >= (near ? NEAR_LEAD : 1) * EDIT_LEAD_NS) continue;
            boolean again = !near && solvingAgain();
            for (var keys = edited.iterator(); keys.hasNext(); ) {
                Key key = keys.next();
                if (leads(key) != near) continue;
                // An edit whose tile is being solved or uploaded from blocks read before it, or that waits for
                // the one worker that solves shown tiles again, keeps its turn. Given back to the walk, a lamp-lit
                // hall built 270 blocks from the camera showed the table from before its lamps for 30 s at a
                // render distance of 32 chunks, while 131 tiles that showed nothing were solved, and was dark
                // for the first second and a half after the camera went in.
                Tile held = tiles.get(key);
                if (held != null && (runningFor(key) != null || uploading != null && uploading.tile == held
                    || again && (held.row >= 0 || held.stagedRow >= 0))) continue;
                Step step = consider(key, capture, captured, shown, leading, now, false);
                // Its blocks are still changing: it keeps its turn, as above.
                if (step == Step.STIRRING) continue;
                keys.remove();
                if (step == Step.WAITING) retry = 0;
                if (step != Step.STARTED) continue;
                lastStarted.edit = true;
                return true;
            }
        }
        return false;
    }

    /** Starts the tile's solve if it needs one and everything its rays read has been captured.
     * @param firstOnly leave a tile away from the camera that already shows a table for the lap's second time out */
    private Step consider(Key key, CoarseScene capture, CoarseScene.Snapshot captured, Source shown, Source leading,
                          long now, boolean firstOnly) {
        Plan plan = plan(key);
        if (plan == null) return Step.CHECKED;
        Tile tile = tile(key);
        if (tile.handedOver != null) return Step.CHECKED;
        // Every tile is solved for the coming Sun as soon as it is proposed: a proposal is pinned until the near
        // field shows it, and a table that arrives before the release waits staged (show()). Waiting for the
        // release left the workers idle for a quarter to a half of a step that takes under a second.
        Source target = leading;
        long generation = target.generation();
        if (tile.checked && tile.checkedGeneration == generation) return Step.CHECKED;
        // Its solve is under way: the walk goes on to the next tile.
        if (runningFor(key) != null) return Step.CHECKED;
        if (uploading != null && uploading.tile == tile) return Step.WAITING;
        Box core = plan.core;
        if (!captured.hasReceivers(core.minX, core.minY, core.minZ, core.maxX, core.maxY, core.maxZ)) {
            release(tile);
            tile.solved = null; tile.scene = null; tile.field = null; tile.fieldBytes = 0;
            tile.checked = true; tile.checkedGeneration = generation;
            return Step.SETTLED;
        }
        Need need = tile.need(plan, captured, generation);
        // Shown at lower detail and now around the camera: solved again, for the table at block detail.
        boolean refine = tile.row >= 0 && tile.shift != 0 && tile.stagedRow < 0 && leads(key);
        if (need == Need.NONE && !refine) {
            tile.checked = true; tile.checkedGeneration = generation;
            return Step.SETTLED;
        }
        // A tile away from the camera that neither the beam nor the sky reaches, directly or bounced, has nothing
        // that moves with the Sun: its table holds lamps' light alone. Deep caves were 64 of the 214 solves a step
        // at a render distance of 16 chunks, and three in five of them whole solves for links that did not fit.
        if (tile.sunOnly && !leads(key) && tile.celestial <= SUNLESS) {
            tile.checked = true; tile.checkedGeneration = generation;
            return Step.SETTLED;
        }
        // Only a tile whose links did not fit takes turns: with its links a step costs a twentieth of a solve.
        if (need == Need.LOST && tile.sun != null && tile.row >= 0 && !leads(key)
            && waits(tile.sun, target.sun(), period(key), key.x * 31 + key.z * 17 + key.y)) {
            tile.checked = true; tile.checkedGeneration = generation;
            return Step.SETTLED;
        }
        // A partly read neighbourhood would stop rays early and publish shade that is not there.
        Box sunBox = plan.sun;
        if (!capture.capturedAround(sunBox.minX, sunBox.minY, sunBox.minZ, sunBox.maxX, sunBox.maxY, sunBox.maxZ))
            return Step.WAITING;
        if (firstOnly && !leads(key) && (tile.row >= 0 || tile.stagedRow >= 0)) return Step.SHOWN;
        // Nor is a tile under the ground seen from the land above it: it has the second time out too.
        if (surfaceFirst && firstOnly && !leads(key) && tile.buried(plan, captured)) return Step.SHOWN;
        boolean again = need == Need.FRESH && !leads(key) && (tile.row >= 0 || tile.stagedRow >= 0);
        if (again && STILL_NS > 0 && !tile.still(plan, captured, now)) return Step.STIRRING;
        if (again && solvingAgain()) return Step.SHOWN;
        tile.stirred = null; tile.stirredIn = null;
        // A tile that only goes to block detail and kept its ray links is lit again from them.
        boolean relight = need == Need.RELIGHT || need == Need.NONE && tile.field != null;
        CoarseField prior = relight ? tile.field : null;
        if (relight) plan = tile.solved;
        tile.field = null; tile.fieldBytes = 0;
        if (TIMING) LanternClient.LOGGER.info("GI tile solve ns={} level={} tile={} need={} generation={} solve={} again={}",
            now, level, key, need, generation, plan.solve, again);
        started++;
        var job = new Job(key, plan, captured, generation);
        job.tile = tile; job.revision = tile.revision; job.again = again; job.sun = target.sun();
        job.detail = blocks(key) <= DETAIL_BLOCKS;
        // A tile that shows block detail keeps it until the camera is KEEP tiles away.
        job.coarse = level == 0 ? COARSE : 0;
        job.far = !leads(key) && !(tile.row >= 0 && tile.shift == 0 && within(key, KEEP));
        if (TIMING && refine) LanternClient.LOGGER.info("GI tile refine ns={} tile={} need={}", now, key, need);
        running.add(job);
        lastStarted = job;
        job.submit(WORKER, prior, target.sun(), quality, buffers);
        return Step.STARTED;
    }

    /** Every tile that holds receiver sections, nearest first. Height counts double:
     * the view is mostly sideways, and caves far below should not delay the surface. */
    static List<Key> order(Box receivers, int cameraX, int cameraY, int cameraZ) {
        int n = CoarseTileDirectory.SECTIONS;
        var keys = new ArrayList<Key>();
        for (int ty = Math.floorDiv(receivers.minY, n); ty <= Math.floorDiv(receivers.maxY, n); ty++)
            for (int tz = Math.floorDiv(receivers.minZ, n); tz <= Math.floorDiv(receivers.maxZ, n); tz++)
                for (int tx = Math.floorDiv(receivers.minX, n); tx <= Math.floorDiv(receivers.maxX, n); tx++)
                    keys.add(new Key(tx, ty, tz));
        keys.sort(Comparator.comparingLong(key -> {
            // Twice the distance from the camera section to the tile's centre.
            long dx = 2L * key.x * n + n - 1 - 2L * cameraX, dy = 2 * (2L * key.y * n + n - 1 - 2L * cameraY);
            long dz = 2L * key.z * n + n - 1 - 2L * cameraZ;
            return dx * dx + dy * dy + dz * dz;
        }));
        return keys;
    }

    /** Forget every tile and give back its rows; the store keeps its textures. */
    void reset() {
        for (Job job : running) job.result.cancel(false);
        running.clear(); lastStarted = null;
        // The other set's solves give their banks up too when they end: a reset is a new world or quality.
        buffers.close();
        buffers = new CoarseFieldBuffers.Pool(WORKERS, WORKERS * BANK_BYTES);
        if (store.directory != null && epoch == store.epoch) {
            for (Tile tile : tiles.values()) release(tile);
            if (uploading != null) store.directory.free(uploading.row, uploading.atlas.height());
        }
        uploading = null;
        tiles.clear(); edited.clear(); editNs = 0; hurried = false;
        order = List.of(); orderReceivers = null; orderHole = null; lapStarts = 0; walkShown = 0;
        retry = Integer.MAX_VALUE;
        walkFrom(0);
        failed = false;
    }
}
