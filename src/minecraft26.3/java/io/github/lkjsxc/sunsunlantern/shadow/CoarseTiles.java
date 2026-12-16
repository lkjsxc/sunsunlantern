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
import java.util.BitSet;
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
 * the GPU a tile generally shows the last one. Inside block detail an ancestor
 * without a successor at Sun release withdraws both displayed endpoints. A tile that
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
 * block edit, then the others in a walk outward from the camera. Between repeated
 * edits to one shown tile, a nearby first table gets a turn. See
 * {@link #schedule}. Client sky first tables and ready repairs precede first tables at merged detail,
 * first tables at block detail, then refreshes. A block edited around the camera stops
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
        boolean column(int x, int z) { return x >= minX && x <= maxX && z >= minZ && z <= maxZ; }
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
     * What the solve lacked. Keep the coordinates, since a column outside render distance today may be
     * inside it on the next lap. Only the client disc counts against coverage. The archive alone supplies
     * the outer ring and the entire merged level.
     */
    static final class Missing {
        private final Plan plan;
        private final BitSet columns = new BitSet(0);
        final int absent, clipped, archived;

        Missing(Plan plan, CoarseScene.Snapshot scene) {
            this.plan = plan;
            if (scene.level() != 0) { absent = clipped = archived = 0; return; }
            Box sun = plan.sun, core = plan.core;
            int missing = 0, images = 0, index = 0;
            for (int z = sun.minZ; z <= sun.maxZ; z++) for (int x = sun.minX; x <= sun.maxX; x++, index++) {
                if (scene.clientColumn(x, z, sun.minY, sun.maxY)) continue;
                columns.set(index);
                if (!scene.expectsClient(x, z)) continue;
                missing++;
                if (core.column(x, z)) images += scene.archivedSections(x, z, core.minY, core.maxY);
            }
            absent = missing;
            archived = images;
            // Only horizontal clipping can be undone by a move. The top and bottom of the world stay put.
            int area = (core.maxX - core.minX + 1) * (core.maxZ - core.minZ + 1);
            clipped = (Key.SECTIONS * Key.SECTIONS - area) * (core.maxY - core.minY + 1);
        }

        boolean dependsOnDisc() { return clipped > 0 || !columns.isEmpty(); }

        boolean provisional(Plan wanted, CoarseScene.Snapshot scene) {
            Box core = wanted.core;
            if (clipped > 0 && !plan.core.contains(core)) {
                for (int z = core.minZ; z <= core.maxZ; z++) for (int x = core.minX; x <= core.maxX; x++)
                    if (!plan.core.column(x, z) && scene.expectsClient(x, z)) return true;
            }
            int width = plan.sun.maxX - plan.sun.minX + 1;
            for (int i = columns.nextSetBit(0); i >= 0; i = columns.nextSetBit(i + 1)) {
                int x = plan.sun.minX + i % width, z = plan.sun.minZ + i / width;
                if (wanted.sun.column(x, z) && scene.expectsClient(x, z)) return true;
            }
            return false;
        }

        /** Wait for the last missing column. A stream of individual arrivals must not take all the workers. */
        boolean ready(Plan wanted, CoarseScene.Snapshot scene) {
            if (!provisional(wanted, scene)) return false;
            Box sun = wanted.sun;
            for (int z = sun.minZ; z <= sun.maxZ; z++) for (int x = sun.minX; x <= sun.maxX; x++)
                if (scene.expectsClient(x, z) && !scene.clientColumn(x, z, sun.minY, sun.maxY)) return false;
            return true;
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
        final Missing missing;
        final long generation;
        // The Sun it is solved for.
        Sun sun;
        final CompletableFuture<Result> result = new CompletableFuture<>();
        // The tile that asked. One that left the domain and came back is another tile.
        Tile tile;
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
            missing = new Missing(plan, scene);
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

    static final class Tile {
        final Key key;
        int rank = -1;
        boolean inner, handedOff;
        // The plan and Sun of the solve whose result this tile shows, and the columns of its capture that the
        // solve's rays read.
        Plan solved;
        CoarseScene.Witness scene;
        // A staged table can wait for the Sun while the directory still shows a provisional one.
        Missing missing, displayed;
        // The token of the capture last found to hold the blocks of this tile's solve unchanged.
        Object unchanged;
        // The solve may already be staged for the next Sun while the directory still shows the old one.
        long generation, displayedGeneration, checkedGeneration;
        boolean empty;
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
        long priorGeneration;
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

    static class Store {
        private CoarseTileDirectory directory;
        private CoarseTiles cells;
        private GpuTexture keys, light;
        private GpuTextureView keysView, lightView;
        private double clockBase = Double.NaN;
        // Moves on when the directory is made again: every set forgets its tiles.
        private int epoch;

        Store() {}
        Store(CoarseTileDirectory directory) { this.directory = directory; }

        CommandEncoder encoder() { return RenderSystem.getDevice().createCommandEncoder(); }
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
                writeKeys(encoder(), staging, row, 1);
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
    private CoarseScene.Bounds orderBounds;
    // Reuse plans for unchanged receiver bounds. Making one anew for every check cost seven boxes a tile.
    private final HashMap<Key, Plan> plans = new HashMap<>();
    private Box plansFor;
    private Plan plan(Key key) {
        if (plansFor != orderReceivers) { plans.clear(); plansFor = orderReceivers; }
        Plan plan = plans.get(key);
        if (plan == null && !plans.containsKey(key)) plans.put(key, plan = Plan.of(key, orderReceivers));
        return plan;
    }
    private CoarseScene.Hole orderHole;
    private int orderX, orderY, orderZ;
    // Indices in the same nearest-first order. Only changed tiles rejoin the walk.
    private final BitSet skyFirst = new BitSet(), first = new BitSet(), buried = new BitSet(), refresh = new BitSet(),
        covered = new BitSet(), retry = new BitSet();
    private final ArrayList<Key> leadOrder = new ArrayList<>();
    private final ArrayList<Tile> innerOrder = new ArrayList<>();
    // Inner ranks whose children changed, or whose last appearance is still running.
    private final BitSet handoffs = new BitSet();
    private int nextHandoff;
    private boolean surfaceFirst, paused, waitingForCapture, waitingForWorker;
    private long waitedAt, retryAt = Long.MAX_VALUE;
    private long walkEnd, releasedFrom;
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
    private final Executor worker;
    private Job lastStarted;
    private Upload uploading;
    // The Suns of this frame's update, the display clock, and the tables written over the ones shown (giTiming).
    private CoarseScene capture;
    private CoarseScene.Snapshot captured;
    private Source shown, leading;
    private long now;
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
        this(level, store, jobs, WORKER);
    }

    CoarseTiles(int level, Store store, int jobs, Executor worker) {
        this.level = level; this.store = store; this.jobs = jobs; this.worker = worker;
        if (level > 0) store.cells = this;
    }

    boolean ready() { return !failed && store.keysView != null; }

    /**
     * Update merged cells first. The block-detail update then dispatches work for both sets.
     * @param shown the Sun the near field displays
     * @param leading the proposed or admitted Sun the near field will display next, or {@code shown}
     * @param releases the near field's accepted release of a generation, if any
     * @return false once the tile textures cannot be made or written. The store's resources are made first.
     */
    boolean update(CoarseScene capture, CoarseScene.Snapshot captured, Vec3 eye, Source shown, Source leading,
                   LongFunction<GiDisplayHistory.Release> releases, double clock,
                   Quality requested, ByteBuffer staging, long now) {
        if (failed) return false;
        try {
            if (epoch != store.epoch) { reset(); epoch = store.epoch; }
            if (quality != requested) { reset(); quality = requested; }
            if (store.directory == null) throw new IllegalStateException("tile store not made");
            store.begin(clock);
            boolean sunChanged = this.leading == null || this.leading.generation() != leading.generation();
            boolean released = this.shown != null && this.shown.generation() != shown.generation();
            boolean ownershipChanged = !java.util.Objects.equals(orderHole, captured.hole());
            if (released) releasedFrom = this.shown.generation();
            this.capture = capture; this.captured = captured;
            this.shown = shown; this.leading = leading; this.now = now; this.clock = clock;
            replaceStaging = staging;
            frameRows = (int) Math.clamp((now - lastUpdate) / 1_000_000, UPLOAD_ROWS, FRAME_ROWS);
            lastUpdate = now;
            boolean all = reorder(captured, eye);
            var changes = capture.takeChanged();
            if (!all) changed(sunChanged ? null : changes);
            boolean near = false;
            for (int[] section : capture.takeEdited()) near |= edited(section[0], section[1], section[2], now);
            if (near) hurry();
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
            if (released || ownershipChanged) checkAncestors(releases);
            show(releases);
            // Both sets have now accepted completions and retired old rows. Fill the shared pool once.
            if (level == 0) {
                CoarseTiles cells = store.cells != null && store.cells.captured != null ? store.cells : null;
                schedule(cells);
                if (cells != null) cells.handoff(this);
                if (TIMING && now - coverageLogged >= 1_000_000_000L) {
                    coverageLogged = now;
                    logCoverage();
                    if (cells != null) cells.logCoverage();
                }
            }
            return true;
        } catch (RuntimeException failure) {
            LanternClient.LOGGER.error("Tile diffuse transport failed at detail level {}; using native renderer routing",
                level, failure);
            reset(); failed = true;
            return false;
        }
    }

    private long coverageLogged;

    private boolean inClientDisc(Box core) {
        for (int z = core.minZ; z <= core.maxZ; z++) for (int x = core.minX; x <= core.maxX; x++)
            if (captured.expectsClient(x, z)) return true;
        return false;
    }

    // Inspect the dispatch gates without calling consider(), which can start a job or release a row.
    private String skyWait(Tile tile, Plan plan) {
        if (runningFor(tile.key) != null) return "running";
        if (uploading != null && uploading.tile == tile) return "upload";
        if (tile.stagedRow >= 0) return "staged";
        Box b = plan.sun;
        if (!capture.capturedAround(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ)) return "capture";
        if (tile.missing != null && tile.missing.provisional(plan, captured)
            && !tile.missing.ready(plan, captured)) return "client";
        int i = tile.rank;
        if (edited.contains(tile.key)) return "edit";
        if (skyFirst.get(i)) return "skyFirst";
        if (first.get(i)) return "first";
        if (refresh.get(i)) return "refresh";
        if (buried.get(i)) return "buried";
        if (retry.get(i)) return "retry";
        return tile.checked ? "checked" : "idle";
    }

    /** giTiming only: how many of the tiles that hold receivers show a table. */
    private void logCoverage() {
        int wanted = 0, shown = 0, sky = 0, skyShown = 0, provisional = 0, provisionalSky = 0;
        int inner = 0, innerShown = 0, handedOff = 0;
        StringBuilder waits = new StringBuilder();
        for (Key key : order) {
            Plan plan = plan(key);
            if (plan == null) continue;
            Box core = plan.core;
            if (!captured.hasReceivers(core.minX, core.minY, core.minZ, core.maxX, core.maxY, core.maxZ)) continue;
            wanted++;
            Tile tile = tiles.get(key);
            // A solve that found no face has nothing to show and is not waited for.
            boolean has = tile.row >= 0 && !tile.handedOff || tile.empty;
            if (tile.inner) {
                inner++;
                if (tile.handedOff) handedOff++;
                else if (tile.row >= 0) innerShown++;
            }
            if (has) shown++;
            boolean partial = has && tile.displayed != null && tile.displayed.provisional(plan, captured);
            if (partial) provisional++;
            if (captured.seesSky(core.minX, core.minZ, core.maxX, core.maxZ, core.maxY)) {
                sky++;
                if (partial) provisionalSky++;
                else if (has) skyShown++;
                if (level == 0 && (!has || partial) && inClientDisc(core)) {
                    waits.append(key.x).append(',').append(key.y).append(',').append(key.z)
                        .append(partial ? "/repair/" : "/new/").append(tile.rank).append('/')
                        .append(skyWait(tile, plan)).append(' ');
                }
            }
        }
        int tables = 0;
        for (Tile tile : tiles.values()) if (tile.row >= 0) tables++;
        int linked = 0; long bytes = 0;
        for (Tile tile : tiles.values()) if (tile.field != null) { linked++; bytes += tile.fieldBytes; }
        LanternClient.LOGGER.info("GI tile coverage ns={} level={} wanted={} shown={} running={} workers={} linked={} linkBytes={} linkCap={} usedRows={} rows={} replaced={} tables={} sky={} skyShown={} provisional={} provisionalSky={} inner={} innerShown={} handedOff={} discSkyWait=[{}]",
            now, level, wanted, shown, running.size(), jobs, linked, bytes, FIELD_BYTES,
            store.directory.usedRows(), store.directory.rows(), replaced, tables, sky, skyShown, provisional, provisionalSky,
            inner, innerShown, handedOff, waits);
    }

    /** Solves running or waiting on the worker. */
    int running() { return running.size(); }

    /** Solves started since the world loaded. */
    int started() { return started; }
    private int started;

    Job runningFor(Key key) {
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
        if (tile == null || tile != job.tile) return;
        if (tile.inner && job.generation != shown.generation() && job.generation != leading.generation()) {
            invalidate(tile);
            return;
        }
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
        if (row < 0 && atlas.faces() != 0 && !tile.inner) row = allocate(atlas.height(), tile, true);
        if (row < 0) {
            // No room for the proposed Sun alongside the current one. Keep the current ancestor
            // until release, when checkAncestors withdraws it and queues the now-missing table.
            if (tile.inner && tile.row >= 0 && tile.displayedGeneration == shown.generation()
                && job.generation != shown.generation()) {
                tile.field = null; tile.fieldBytes = 0;
                tile.checked = true; tile.checkedGeneration = job.generation;
                return;
            }
            // Nothing to show, or no room nearer than what is already shown.
            release(tile);
            settle(tile, job, done);
            if (TIMING) LanternClient.LOGGER.info("GI tile publish ns={} tile={} faces={} rows=0 workerNs={} relit={} absent={} clipped={} archived={}",
                now, job.key, atlas.faces(), done.workerNs(), done.relit(),
                job.missing.absent, job.missing.clipped, job.missing.archived);
            trimFields();
            return;
        }
        uploading = new Upload(tile, job, done, atlas, row);
        uploadedRows = 0; uploadNs = uploadPeakNs = 0;
    }

    void settle(Tile tile, Job job, Result done) {
        tile.celestial = done.celestialPeak();
        tile.empty = (done.atlas() != null ? done.atlas() : done.coarse()).faces() == 0;
        // A tile that leaves the Sun's steps out has no use for its ray links: at a render distance of 16 chunks
        // the caves' links filled the memory and eight sunlit tiles a step were solved whole for want of theirs.
        if (tile.celestial <= SUNLESS && !leads(tile.key)) { tile.field = null; tile.fieldBytes = 0; }
        tile.solved = job.plan; tile.generation = job.generation; tile.sun = job.sun;
        tile.missing = job.missing;
        if (tile.stagedRow < 0) tile.displayed = job.missing;
        // Plan.sun, the widest box the solve read.
        Box read = job.plan.sun;
        tile.scene = job.scene.witness(read.minX, read.minZ, read.maxX, read.maxZ); tile.unchanged = null;
        invalidate(tile);
    }

    /**
     * Whether a finished table may be written over the one its tile shows. With no rows left for a second
     * table, a tile that took a step of the Sun used to take the rows of the farthest tile that showed one: in a
     * view with more tiles than the texture holds, every step cost the farthest tiles their tables and a whole
     * solve each. The new table has the old one's height, is written whole within this frame and shows without
     * a fade. A tile around the camera never does this: it changes with the near field's release.
     */
    private boolean replaces(Tile tile, Job job, CoarseAtlas atlas) {
        return !tile.inner && atlas.faces() != 0 && tile.row >= 0 && tile.stagedRow < 0 && tile.rows == atlas.height()
            && !leads(tile.key) && (job.generation <= shown.generation() || job.generation == leading.generation());
    }

    private void replace(Tile tile, Job job, Result done, CoarseAtlas atlas, long now) {
        write(tile, atlas);
        settle(tile, job, done);
        tile.displayedGeneration = job.generation;
        if (level == 0 && store.cells != null) store.cells.childChanged(tile.key, false);
        replaced++;
        if (TIMING) LanternClient.LOGGER.info("GI tile publish ns={} tile={} faces={} rows={} workerNs={} relit={} usedRows={} generation={} replaced=true shift={} absent={} clipped={} archived={}",
            now, job.key, atlas.faces(), atlas.height(), done.workerNs(), done.relit(), store.directory.usedRows(), job.generation, tile.shift,
            job.missing.absent, job.missing.clipped, job.missing.archived);
        trimFields();
    }

    /** Writes a table over the first rows of the one the tile shows, within this frame, and shows it. */
    private void write(Tile tile, CoarseAtlas atlas) {
        var encoder = store.encoder();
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
        // Both sets share the texture. An inner table can borrow a farther ancestor's
        // rows, but never a block or outer table's rows (including a live fade).
        if (row < 0 && !evict && store.cells != null) row = store.cells.reclaimAncestors(rows, target);
        if (row >= 0 || target.inner) return row;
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
            evict(far, target);
            row = store.directory.allocate(rows);
        }
        return row;
    }

    private int reclaimAncestors(int rows, Tile target) {
        for (int i = innerOrder.size() - 1; i >= 0; i--) {
            Tile far = innerOrder.get(i);
            if (far == target) break;
            if (far.row < 0 && far.stagedRow < 0 && (uploading == null || uploading.tile != far))
                continue;
            evict(far, target);
            int row = store.directory.allocate(rows);
            if (row >= 0) return row;
        }
        return -1;
    }

    private void evict(Tile tile, Tile target) {
        Job job = runningFor(tile.key);
        if (job != null) {
            job.result.cancel(false);
            running.remove(job);
        }
        if (uploading != null && uploading.tile == tile) {
            store.directory.free(uploading.row, uploading.atlas.height());
            uploading = null;
        }
        release(tile);
        tile.solved = null; tile.scene = null; tile.field = null; tile.fieldBytes = 0;
        // Don't immediately solve a displaced table again in the same full directory.
        tile.checked = true; tile.checkedGeneration = leading.generation();
        if (TIMING) LanternClient.LOGGER.info("GI tile rows short: {} gave up its table for {}", tile.key, target.key);
    }

    private void release(Tile tile) {
        if (tile.stagedRow >= 0) store.directory.free(tile.stagedRow, tile.stagedRows);
        tile.stagedRow = -1; tile.stagedShift = 0; tile.missing = null; tile.empty = false;
        withdraw(tile);
    }

    /** Remove both displayed endpoints without discarding a whole table staged for a later release. */
    private void withdraw(Tile tile) {
        if (level == 0 && store.cells != null) store.cells.childChanged(tile.key, true);
        if (tile.row >= 0) store.directory.free(tile.row, tile.rows);
        if (tile.priorRow >= 0) store.directory.free(tile.priorRow, tile.priorRows);
        if (tile.spareRow >= 0) store.directory.free(tile.spareRow, tile.spareRows);
        store.directory.clear(level, tile.key.x, tile.key.y, tile.key.z);
        tile.row = tile.priorRow = tile.spareRow = -1; tile.rows = tile.faces = 0;
        tile.shift = 0; tile.lower = null; tile.displayed = null; tile.displayedGeneration = 0;
        tile.handedOff = false;
    }

    private void childChanged(Key child, boolean removed) {
        if (innerOrder.isEmpty()) return;
        Tile parent = tiles.get(new Key(child.x >> 1, child.y >> 1, child.z >> 1));
        if (parent == null || !parent.inner) return;
        if (removed && covered.get(parent.rank)) invalidate(parent);
        if (parent.row >= 0) revisit(parent);
    }

    private boolean anyDone() {
        for (Job job : running) if (job.result.isDone()) return true;
        return false;
    }

    private void upload(ByteBuffer staging, long now, long end) {
        if (uploadBudget <= 0 && System.nanoTime() >= end) return;
        var atlas = uploading.atlas;
        var encoder = store.encoder();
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
        if (TIMING) LanternClient.LOGGER.info("GI tile publish ns={} level={} tile={} faces={} rows={} workerNs={} relit={} solved={} fieldBytes={} usedRows={} generation={} uploadNs={} uploadPeakNs={} detail={} celestial={} shift={} phaseNs={} absent={} clipped={} archived={}",
            now, level, job.key, atlas.faces(), atlas.height(), uploading.done.workerNs(), uploading.done.relit(),
            uploading.done.field().faceCount(), tile.fieldBytes, store.directory.usedRows(), job.generation, uploadNs, uploadPeakNs,
            job.detail, uploading.done.celestialPeak(), tile.stagedShift, java.util.Arrays.toString(uploading.done.phaseNs()),
            job.missing.absent, job.missing.clipped, job.missing.archived);
        uploading = null;
        trimFields();
    }

    /** Only a release or a change of ownership can make an already displayed table stale.
     * An ancestor can be the previous receiver of an appearing block anywhere inside its tile. */
    private void checkAncestors(LongFunction<GiDisplayHistory.Release> releases) {
        if (innerOrder.isEmpty()) return;
        refresh.or(covered); covered.clear();
        long generation = shown.generation();
        var release = releases.apply(generation);
        boolean fading = release != null && clock < release.start() + release.duration();
        for (Tile tile : innerOrder) {
            if (tile.row < 0) continue;
            if (tile.displayedGeneration == generation) {
                // An outer table can enter the hole in the middle of a fade from a skipped Sun.
                if (tile.priorRow >= 0 && tile.priorGeneration != generation
                    && (!fading || tile.priorGeneration != releasedFrom)) retire(tile);
                continue;
            }
            // A ready successor may retain exactly the previous Sun as its shared fade endpoint.
            if (fading && tile.displayedGeneration == releasedFrom
                && tile.stagedRow >= 0 && tile.stagedGeneration == generation) continue;
            withdraw(tile);
            if (tile.stagedRow < 0) tile.generation = 0;
            invalidate(tile);
        }
    }

    /** Moves the directory to staged tables that may be shown, and returns the rows of finished fades. */
    private void show(LongFunction<GiDisplayHistory.Release> releases) {
        for (Tile tile : tiles.values()) {
            Key key = tile.key;
            if (tile.spareRow >= 0 && !leads(key)) {
                store.directory.free(tile.spareRow, tile.spareRows);
                tile.spareRow = -1;
            }
            if (tile.priorRow >= 0 && clock >= tile.priorEnd) retire(tile);
            if (tile.stagedRow < 0) continue;
            long generation = tile.stagedGeneration;
            if (generation > shown.generation() && generation != leading.generation()
                || tile.inner && generation < shown.generation()) {
                store.directory.free(tile.stagedRow, tile.stagedRows);
                tile.stagedRow = -1; tile.generation = 0;
                invalidate(tile);
                continue;
            }
            // An ancestor waits even for a first table. It can be read by a block face at any instant.
            if (generation > shown.generation() && (tile.inner || tile.row >= 0)) continue;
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
                tile.priorGeneration = tile.displayedGeneration;
                store.directory.prior(level, key.x, key.y, key.z, tile.row, tile.mask, tile.shift, store.clockMs(start),
                    Math.max(1, (int) Math.round(duration * 1000)));
            }
            if (tile.row < 0) {
                tile.appearStart = store.clockMs(clock); tile.appearMs = (int) Math.round(APPEAR * 1000);
            } else if (store.clockMs(clock) >= tile.appearStart + tile.appearMs) tile.appearMs = 0;
            tile.row = tile.stagedRow; tile.rows = tile.stagedRows; tile.faces = tile.stagedFaces;
            tile.mask = tile.stagedMask; tile.shift = tile.stagedShift;
            tile.displayed = tile.missing; tile.displayedGeneration = generation;
            tile.stagedRow = -1;
            if (!tile.handedOff) point(tile);
            if (tile.inner) revisit(tile);
            else if (level == 0 && store.cells != null) store.cells.childChanged(key, false);
            if (TIMING) LanternClient.LOGGER.info("GI tile show ns={} tile={} generation={} clock={} start={} duration={} fades={} level={} inner={}",
                now, key, generation, clock, start, duration, tile.priorRow >= 0, level, tile.inner);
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
        for (Key key : leadOrder) {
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

    /** Keeps the nearest-first order and drops tiles that left the receiver domain.
     * @return whether every rank was invalidated by a change of domain */
    private boolean reorder(CoarseScene.Snapshot captured, Vec3 eye) {
        Box receivers = Box.receivers(captured);
        var hole = captured.hole();
        int shift = 4 + level;
        int x = (int) Math.floor(eye.x) >> shift, y = (int) Math.floor(eye.y) >> shift, z = (int) Math.floor(eye.z) >> shift;
        boolean domainChanged = !receivers.equals(orderReceivers);
        boolean discChanged = level == 0 && !captured.captureBounds().equals(orderBounds);
        if (!domainChanged && !discChanged && x == orderX && y == orderY && z == orderZ
            && java.util.Objects.equals(hole, orderHole)) return false;
        int n = CoarseTileDirectory.SECTIONS;
        boolean moved = Math.floorDiv(x, n) != Math.floorDiv(orderX, n) || Math.floorDiv(y, n) != Math.floorDiv(orderY, n)
            || Math.floorDiv(z, n) != Math.floorDiv(orderZ, n);
        orderBounds = captured.captureBounds();
        if (domainChanged) orderReceivers = receivers;
        orderHole = hole; orderX = x; orderY = y; orderZ = z;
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
        clearWalk();
        for (int i = 0; i < order.size(); i++) {
            Key key = order.get(i);
            Tile tile = tiles.computeIfAbsent(key, Tile::new);
            tile.rank = i;
            boolean wasInner = tile.inner;
            tile.inner = hole != null && hole.contains(key.x * Key.SECTIONS, key.z * Key.SECTIONS);
            if (leads(key)) leadOrder.add(key);
            if (tile.inner) {
                innerOrder.add(tile);
                if (tile.row >= 0) revisit(tile);
            } else if (tile.handedOff) point(tile);
            if (discChanged && store.cells != null && tile.displayed != null && tile.displayed.dependsOnDisc())
                store.cells.childChanged(key, false);
            // The client disc moves inside aligned receivers. A previous miss can now count
            // despite unchanged geometry. Lower detail around the new camera needs another look too.
            if (domainChanged || wasInner != tile.inner || !tile.checked
                || discChanged && tile.missing != null && tile.missing.dependsOnDisc()
                || moved && (tile.shift != 0 || tile.stagedShift != 0)) invalidate(tile);
        }
        return domainChanged;
    }

    private void clearWalk() {
        skyFirst.clear(); first.clear(); buried.clear(); refresh.clear(); covered.clear(); retry.clear();
        handoffs.clear(); nextHandoff = 0;
        leadOrder.clear(); innerOrder.clear();
        waitingForCapture = waitingForWorker = false; retryAt = Long.MAX_VALUE;
    }

    private void invalidate(Tile tile) {
        tile.checked = false;
        int i = tile.rank;
        if (i < 0) return;
        boolean missing = tile.row < 0 && tile.stagedRow < 0;
        // Recheck when capture changes, including an already queued provisional table.
        if (level == 0 && store.cells != null && (missing || tile.missing != null && tile.missing.dependsOnDisc()))
            skyFirst.set(i);
        if (missing ? first.get(i) : refresh.get(i)) return;
        buried.clear(i); covered.clear(i); retry.clear(i);
        first.set(i, missing);
        refresh.set(i, !missing);
    }

    /** Has the tiles whose rays read a changed section looked at again; {@code null} is every tile.
     * The others keep what the last look found, so a change costs its neighbourhood and not the domain. */
    private void changed(List<int[]> sections) {
        if (sections == null) {
            for (Tile tile : tiles.values()) invalidate(tile);
            if (level == 0 && store.cells != null)
                for (Tile tile : store.cells.innerOrder) if (tile.row >= 0) store.cells.revisit(tile);
            return;
        }
        int n = CoarseTileDirectory.SECTIONS, side = COLLAR + SUN, below = COLLAR + LINK;
        for (int[] at : sections) {
            if (level == 0 && store.cells != null && !store.cells.innerOrder.isEmpty())
                store.cells.childChanged(new Key(Math.floorDiv(at[0], n), Math.floorDiv(at[1], n),
                    Math.floorDiv(at[2], n)), false);
            // Plan.sun, the widest box a tile reads: SUN sideways and up from its solve, LINK down.
            for (int y = Math.floorDiv(at[1] - side, n); y <= Math.floorDiv(at[1] + below, n); y++)
                for (int z = Math.floorDiv(at[2] - side, n); z <= Math.floorDiv(at[2] + side, n); z++)
                    for (int x = Math.floorDiv(at[0] - side, n); x <= Math.floorDiv(at[0] + side, n); x++) {
                        Tile tile = tiles.get(new Key(x, y, z));
                        if (tile != null) invalidate(tile);
                    }
        }
    }

    /** @return whether the edit is around the camera and may lead */
    private boolean edited(int sx, int sy, int sz, long now) {
        int n = CoarseTileDirectory.SECTIONS;
        var key = new Key(Math.floorDiv(sx, n), Math.floorDiv(sy, n), Math.floorDiv(sz, n));
        if (!edited.add(key)) return false;
        if (TIMING) LanternClient.LOGGER.info("GI tile edit ns={} tile={}", now, key);
        return leads(key) && editNs < NEAR_LEAD * EDIT_LEAD_NS;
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
    private void hurry() {
        hurried = true; hurryStart = now;
        // A free worker takes the edit; with none free the solve started last gives up its own.
        CoarseTiles cells = level == 0 ? store.cells : null;
        if (running.size() + (cells == null ? 0 : cells.running.size()) < jobs) return;
        if (cells != null && cells.interrupt(shown, leading, now, this)) return;
        interrupt(shown, leading, now, this);
    }

    private boolean interrupt(Source shown, Source leading, long now, CoarseTiles edits) {
        for (int i = running.size() - 1; i >= 0; i--) {
            Job job = running.get(i);
            if (job.result.isDone() || leads(job.key)
                && (job.edit || leading.generation() != shown.generation())) continue;
            if (job.edit) edited.add(job.key);
            long started = job.started;
            if (started != 0) edits.editNs += Math.max(0, System.nanoTime() - started);
            if (TIMING) LanternClient.LOGGER.info("GI tile stop ns={} tile={}", now, job.key);
            job.result.cancel(false);
            running.remove(i);
            if (tiles.get(job.key) == job.tile) invalidate(job.tile);
            return true;
        }
        return false;
    }

    enum Step { STARTED, WAITING, SHOWN, STIRRING, SETTLED, CHECKED }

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

    /** Job classes share the same worker slots. The first two walks use the same
     * nearest-first order, with buried tiles following the sky-exposed ones. */
    enum JobClass { LEAD, CLIENT_SKY, LEVEL_FIRST, BLOCK_FIRST, REFRESH, COVERED }
    private static final JobClass[] PRIORITY = JobClass.values();

    private void schedule(CoarseTiles cells) {
        int free = jobs - running.size() - (cells == null ? 0 : cells.running.size());
        if (free <= 0) return;
        beginWalk();
        if (cells != null) cells.beginWalk();
        for (JobClass priority : PRIORITY) {
            while (free > 0) {
                if (running.size() < jobs && start(priority, this)) free--;
                else if (paused) return;
                else if (cells != null && cells.running.size() < cells.jobs && cells.start(priority, this)) free--;
                else if (cells != null && cells.paused) return;
                else break;
            }
            if (free == 0) return;
        }
        if (running.isEmpty()) editNs = 0;
        if (cells != null && cells.running.isEmpty()) cells.editNs = 0;
    }

    private void beginWalk() {
        walkEnd = 0; paused = false;
        // No walk for unchanged, outstanding reads, or for a tile still waiting out an edit.
        // Finish a pass before retrying it so a stream of arrivals can't starve later ranks.
        if (!retry.isEmpty() && first.isEmpty() && buried.isEmpty()
            && (now >= retryAt || waitingForCapture && waitedAt != capture.readProgress()
                || waitingForWorker && !solvingAgain())) {
            waitingForCapture = waitingForWorker = false; retryAt = Long.MAX_VALUE;
            for (int i = retry.nextSetBit(0); i >= 0; i = retry.nextSetBit(i + 1)) invalidate(tiles.get(order.get(i)));
        }
        surfaceFirst = SURFACE_FIRST && !first.isEmpty() && captured.seesSky(orderX, orderZ, orderX, orderZ, orderY);
    }

    private boolean start(JobClass priority, CoarseTiles blocks) {
        return switch (priority) {
            case LEAD -> {
                // Only block detail's staged set gates admission.
                if (leading.generation() != shown.generation())
                    for (Key key : leadOrder)
                        if (consider(key, false) == Step.STARTED) yield true;
                yield startEdited();
            }
            case CLIENT_SKY -> level == 0 && walk(skyFirst, blocks);
            case LEVEL_FIRST, BLOCK_FIRST -> (priority == JobClass.LEVEL_FIRST) == (level > 0)
                && (walk(first, blocks) || !paused && walk(buried, blocks));
            case REFRESH -> walk(refresh, blocks);
            case COVERED -> level > 0 && walk(covered, blocks);
        };
    }

    // A missing column counts as open for conservative coverage reporting. For priority require
    // a captured sky receiver in the client disc, so archive gaps alone cannot delay all of DH.
    private boolean clientSky(Tile tile, Plan plan) {
        if (plan == null || tile.stagedRow >= 0) return false;
        if (tile.row >= 0 && (tile.missing == null || !tile.missing.ready(plan, captured))) return false;
        Box b = plan.core;
        for (int z = b.minZ; z <= b.maxZ; z++) for (int x = b.minX; x <= b.maxX; x++) {
            if (captured.expectsClient(x, z) && captured.clientColumn(x, z, b.minY, b.maxY)
                && captured.hasReceivers(x, b.minY, z, x, b.maxY, z)
                && captured.seesSky(x, z, x, z, b.maxY)) return true;
        }
        return false;
    }

    /** Consume only changed ranks. A timed-out class resumes before any lower class on the next frame. */
    private boolean walk(BitSet pending, CoarseTiles blocks) {
        if (pending.isEmpty()) return false;
        if (walkEnd == 0) walkEnd = System.nanoTime() + WALK_NS;
        for (int i = pending.nextSetBit(0); i >= 0; i = pending.nextSetBit(i + 1)) {
            pending.clear(i);
            Key key = order.get(i);
            Tile tile = tiles.get(key);
            // This extra pass shares the walk deadline. Unready ranks retain their ordinary turn.
            if (pending == skyFirst && !clientSky(tile, plan(key))) {
                if (System.nanoTime() >= walkEnd) { paused = true; break; }
                continue;
            }
            if (pending == skyFirst) { first.clear(i); refresh.clear(i); }
            // Test coverage at dispatch, not when the change was queued. A staged child has no directory entry.
            if (pending == refresh && tile.inner && tile.row >= 0 && blocks.coverage(key, false) >= 0) {
                covered.set(i);
            } else {
                // A ready provisional repair can also run while an edit is deferred by the lead budget.
                boolean edit = edited.contains(key);
                Step step = edit && (tile.missing == null || !tile.missing.ready(plan(key), captured))
                    ? Step.CHECKED : consider(key, pending == first);
                if (step == Step.STARTED) {
                    if (edit) edited.remove(key);
                    return true;
                }
                if (step == Step.SHOWN && pending == first) buried.set(i);
                else if (step == Step.WAITING && (uploading == null || uploading.tile != tile)) {
                    if (!waitingForCapture) waitedAt = capture.readProgress();
                    retry.set(i); waitingForCapture = true;
                } else if (step == Step.STIRRING) {
                    retry.set(i);
                    retryAt = Math.min(retryAt, Math.min(tile.stirredNs + STILL_NS, tile.waitingNs + STIR_NS));
                } else if (step == Step.SHOWN) {
                    retry.set(i); waitingForWorker = true;
                }
            }
            if (System.nanoTime() >= walkEnd) {
                paused = true;
                break;
            }
        }
        return false;
    }

    private void point(Tile tile) {
        Key key = tile.key;
        store.directory.set(level, key.x, key.y, key.z, tile.row, tile.mask, tile.shift, tile.appearStart, tile.appearMs);
        tile.handedOff = false;
    }

    private void revisit(Tile tile) {
        handoffs.set(tile.rank);
        nextHandoff = 0;
    }

    /**
     * The shader tries both levels for each candidate. At an exact block corner its first
     * candidate can miss the block yet hit a merged face before a later block candidate.
     * Leave the ancestor available for the full look-back blend, then return ownership to
     * block detail. Keep its rows and fade intact in case a child loses its table.
     */
    private void handoff(CoarseTiles blocks) {
        if (handoffs.isEmpty()) return;
        int time = store.clockMs(clock);
        if (time < nextHandoff) return;
        nextHandoff = Integer.MAX_VALUE;
        for (int i = handoffs.nextSetBit(0); i >= 0; i = handoffs.nextSetBit(i + 1)) {
            Tile tile = tiles.get(order.get(i));
            handoffs.clear(i);
            if (tile.row < 0) continue;
            int end = blocks.coverage(tile.key, true);
            if (end > time) {
                nextHandoff = Math.min(nextHandoff, end);
                handoffs.set(i);
            }
            boolean complete = end >= 0 && end <= time;
            if (complete == tile.handedOff) continue;
            Key key = tile.key;
            if (complete) {
                // A zero current entry hides both endpoints without dropping a live prior.
                store.directory.set(level, key.x, key.y, key.z, 0, -1, 0, 0);
                tile.handedOff = true;
            } else point(tile);
            if (TIMING) LanternClient.LOGGER.info("GI tile handoff ns={} tile={} complete={} clockMs={} endMs={}",
                now, key, complete, time, end);
        }
    }

    /** One level-1 tile spans two block tiles along each axis. Clip to the world's vertical range.
     * @return the last child appearance end, or -1 for incomplete coverage. Only actual tables
     * lower the scheduling priority. A captured child without receivers needs no appearance. */
    private int coverage(Key ancestor, boolean handoff) {
        int y0 = Math.max(2 * ancestor.y, Math.floorDiv(orderReceivers.minY, Key.SECTIONS));
        int y1 = Math.min(2 * ancestor.y + 1, Math.floorDiv(orderReceivers.maxY, Key.SECTIONS));
        int end = 0;
        for (int y = y0; y <= y1; y++)
            for (int z = 2 * ancestor.z; z <= 2 * ancestor.z + 1; z++)
                for (int x = 2 * ancestor.x; x <= 2 * ancestor.x + 1; x++) {
                    Tile tile = tiles.get(new Key(x, y, z));
                    if (tile == null) return -1;
                    if (tile.row < 0) {
                        if (!handoff) return -1;
                        // A solve with no exposed faces is complete too. A nonempty atlas
                        // that failed to obtain rows is missing and cannot pass this check.
                        Box b = plan(tile.key).core;
                        var empty = tile.empty && tile.generation == shown.generation() ? tile.scene : null;
                        if (!captured.needsNoTable(b.minX, b.minY, b.minZ, b.maxX, b.maxY, b.maxZ, empty)) return -1;
                    } else if (tile.displayedGeneration != shown.generation()) return -1;
                    if (handoff && tile.displayed != null && tile.displayed.provisional(plan(tile.key), captured))
                        return -1;
                    if (tile.row >= 0) end = Math.max(end, tile.appearStart + tile.appearMs);
                }
        return end;
    }

    /** A stream of edits to one tile can spend the entire near edit budget while a neighbour
     * still shows mesh light. Give one ready neighbour its first table between repeats. The edit
     * stays queued, so another change there cannot interrupt the neighbour or lose the edit's turn. */
    private boolean startNeighbour() {
        for (Key key : leadOrder) {
            if (edited.contains(key)) continue;
            Tile tile = tiles.get(key);
            if (tile != null && (tile.row >= 0 || tile.stagedRow >= 0)) continue;
            if (consider(key, true) == Step.STARTED) return true;
        }
        return false;
    }

    /** Starts the tile whose edit has waited longest and may lead. One whose capture is not
     * read yet goes back to the walk outward. */
    private boolean startEdited() {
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
                if (level == 0 && near && held != null && held.row >= 0 && lastStarted != null
                    && lastStarted.edit && lastStarted.tile == held && startNeighbour())
                    return true;
                Step step = consider(key, false);
                // Its blocks are still changing: it keeps its turn, as above.
                if (step == Step.STIRRING) continue;
                keys.remove();
                if (step == Step.WAITING) invalidate(held);
                if (step != Step.STARTED) continue;
                lastStarted.edit = true;
                return true;
            }
        }
        return false;
    }

    /** Starts the tile's solve if it needs one and everything its rays read has been captured.
     * @param firstOnly defer ordinary refreshes of distant shown tables until the second pass */
    private Step consider(Key key, boolean firstOnly) {
        Plan plan = plan(key);
        if (plan == null) return Step.CHECKED;
        Tile tile = tiles.get(key);
        return consider(tile, plan, capture, captured, leading, now, firstOnly, quality);
    }

    Step consider(Tile tile, Plan plan, CoarseScene capture, CoarseScene.Snapshot captured, Source target,
                  long now, boolean firstOnly, Quality quality) {
        Key key = tile.key;
        // Every tile is solved for the coming Sun as soon as it is proposed: a proposal is pinned until the near
        // field shows it, and a table that arrives before the release waits staged (show()). Waiting for the
        // release left the workers idle for a quarter to a half of a step that takes under a second.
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
        boolean repair = tile.missing != null && tile.missing.ready(plan, captured);
        Need need = repair ? Need.FRESH : tile.need(plan, captured, generation);
        // Shown at lower detail and now around the camera: solved again, for the table at block detail.
        boolean refine = tile.row >= 0 && tile.shift != 0 && tile.stagedRow < 0 && leads(key);
        if (need == Need.NONE && !refine) {
            tile.checked = true; tile.checkedGeneration = generation;
            return Step.SETTLED;
        }
        // A tile away from the camera that neither the beam nor the sky reaches, directly or bounced, has nothing
        // that moves with the Sun: its table holds lamps' light alone. Deep caves were 64 of the 214 solves a step
        // at a render distance of 16 chunks, and three in five of them whole solves for links that did not fit.
        if (!repair && !tile.inner && tile.sunOnly && !leads(key) && tile.celestial <= SUNLESS) {
            tile.checked = true; tile.checkedGeneration = generation;
            return Step.SETTLED;
        }
        // Only a tile whose links did not fit takes turns: with its links a step costs a twentieth of a solve.
        if (!tile.inner && need == Need.LOST && tile.sun != null && tile.row >= 0 && !leads(key)
            && waits(tile.sun, target.sun(), period(key), key.x * 31 + key.z * 17 + key.y)) {
            tile.checked = true; tile.checkedGeneration = generation;
            return Step.SETTLED;
        }
        // A partly read neighbourhood would stop rays early and publish shade that is not there.
        Box sunBox = plan.sun;
        if (!capture.capturedAround(sunBox.minX, sunBox.minY, sunBox.minZ, sunBox.maxX, sunBox.maxY, sunBox.maxZ))
            return Step.WAITING;
        boolean refreshShown = !repair && !leads(key) && (tile.row >= 0 || tile.stagedRow >= 0);
        if (firstOnly && refreshShown) return Step.SHOWN;
        // Nor is a tile under the ground seen from the land above it: it has the second time out too.
        if (surfaceFirst && firstOnly && !leads(key) && tile.buried(plan, captured)) return Step.SHOWN;
        boolean again = need == Need.FRESH && refreshShown;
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
        job.tile = tile; job.again = again; job.sun = target.sun();
        job.detail = blocks(key) <= DETAIL_BLOCKS;
        // A tile that shows block detail keeps it until the camera is KEEP tiles away.
        job.coarse = level == 0 ? COARSE : 0;
        job.far = !leads(key) && !(tile.row >= 0 && tile.shift == 0 && within(key, KEEP));
        if (TIMING && refine) LanternClient.LOGGER.info("GI tile refine ns={} tile={} need={}", now, key, need);
        running.add(job);
        lastStarted = job;
        job.submit(worker, prior, target.sun(), quality, buffers);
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
        order = List.of(); orderBounds = null; orderReceivers = null; orderHole = null;
        clearWalk();
        plans.clear(); plansFor = null; releasedFrom = 0;
        capture = null; captured = null; shown = leading = null; replaceStaging = null;
        failed = false;
    }
}
