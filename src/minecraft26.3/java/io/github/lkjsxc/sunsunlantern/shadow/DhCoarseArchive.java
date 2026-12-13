package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.LIVE;

import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.enums.config.EDhApiRenderingEngine;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiRendererMode;
import com.seibel.distanthorizons.api.interfaces.data.IDhApiTerrainDataCache;
import com.seibel.distanthorizons.api.interfaces.data.IDhApiTerrainDataRepo;
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper;
import com.seibel.distanthorizons.api.methods.events.DhApiEventRegister;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiChunkModifiedEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiEventParam;
import com.seibel.distanthorizons.api.objects.data.DhApiTerrainDataPoint;
import com.seibel.distanthorizons.core.api.external.methods.data.DhApiTerrainDataCache;
import com.seibel.distanthorizons.core.api.internal.SharedApi;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.util.DhApiTerrainDataPointUtil;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.core.level.IDhLevel;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainProvider.Chunk;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainProvider.Window;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongFunction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Reads block-detail Distant Horizons terrain for every receiver column, without
 * borrowing either lighting thread. A column the client holds keeps the client's
 * blocks; the read fills the rest, which includes the corners of the resident
 * square: the server sends a circle of chunks, so those never come.
 *
 * <p>One read lasts as long as the world does. When the camera crosses a chunk
 * only the columns that entered the ring are read; a column is read from two
 * sections under its lowest sky-blocking top to the top of the world, so a far
 * hill is held whatever height the camera is at. The first read of a column is
 * always reported, with no sections when Distant Horizons has nothing for it,
 * so that a tile can wait for the ring around it and then be solved once. A
 * read Distant Horizons refuses because its world is not open yet is no first
 * read: the column is asked for again until one is answered.
 */
final class DhCoarseArchive implements TerrainProvider.Blocks {
    record Position(int x, int z) {}
    private record Edit(long observed, long due, boolean retry) {}
    record Decoded(int first, List<CoarseScene.Image> sections) {}
    private static final Decoded NONE = new Decoded(0, List.of());
    /** Sections kept under a column's lowest top: the walls of a drop that deep are lit. */
    private static final int DEPTH = 2;
    private static final long EDIT_DELAY = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long EDIT_RETRY = TimeUnit.MILLISECONDS.toNanos(800);
    private static final long BACKGROUND_INTERVAL = TimeUnit.MILLISECONDS.toNanos(500);
    /** First reads, or edits read again, in one 40 ms step of the worker. */
    private static final long STEP_NS = TimeUnit.MILLISECONDS.toNanos(8);
    /** How long a ring waits for Distant Horizons to answer its first read. */
    private static final long READY_NS = TimeUnit.SECONDS.toNanos(60);
    private static final boolean TRACE = Boolean.getBoolean("sunsunlantern.dhArchiveTrace");
    /** For measuring: a fixed ring width, or zero to follow Distant Horizons' settings. */
    private static final int RINGS = Integer.getInteger("sunsunlantern.dhArchiveRings", 0);
    /** The widest ring by default. On a Radeon 780M a frame took the same time at 1, 8 and 16 chunks
     * (about 2 ms over the measured ocean), and 16 settled as fast as 8. Wider is not measured. */
    private static final int MAX_RINGS = 16;
    private static final boolean LEVEL_PROBE = Boolean.getBoolean("sunsunlantern.dhLevelProbe");
    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "Sunsun Lantern DH snapshots");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });
    // Block and merged-cell workers share only fully constructed arrays.
    private static final HashMap<Integer, int[]> UNIFORM = new HashMap<>();

    private static int[] uniform(int[] cells) {
        synchronized (UNIFORM) {
            var prior = UNIFORM.get(cells[0]);
            if (prior != null) return prior;
            if (UNIFORM.size() < 64) UNIFORM.put(cells[0], cells);
            return cells;
        }
    }

    private final ConcurrentLinkedQueue<Chunk> ready = new ConcurrentLinkedQueue<>();
    private volatile Read active;
    private Future<?> pending;
    private long ticket;
    private boolean registered;

    /**
     * How many chunk columns past the resident margin to read. Distant Horizons draws whole blocks out
     * to a distance set by its horizontal quality and merged cells beyond, whose faces are not the
     * block faces the tiles hold; and it draws nothing past its own render distance.
     */
    @Override public int rings(int renderDistance) {
        if (RINGS > 0) return Math.min(RINGS, 24);
        var quality = Config.Client.Advanced.Graphics.Quality.horizontalQuality.get();
        if (Config.Client.Advanced.Graphics.Quality.maxHorizontalResolution.get().detailLevel != 0) return 1;
        int blocks = (int) (quality.distanceUnitInBlocks * quality.quadraticBase);
        int drawn = Config.Client.Advanced.Graphics.Quality.lodChunkRenderDistanceRadius.get();
        return Math.clamp(Math.min(blocks, drawn) - (Math.max(1, renderDistance) + 1), 1, MAX_RINGS);
    }

    static boolean renderingEnabled() {
        return Config.Client.Advanced.Debugging.rendererMode.get() != EDhApiRendererMode.DISABLED
            && Config.Client.Advanced.Graphics.Experimental.renderingEngine.get() != EDhApiRenderingEngine.OPEN_GL;
    }

    @Override public boolean clear() {
        var before = active;
        if (before == null) return false;
        active = null;
        ticket++;
        pending.cancel(false);
        pending = null;
        WORKER.execute(before::closeWarmCache);
        ready.clear();
        return true;
    }

    /** @return whether the ring changed: archived sections outside it are then stale */
    @Override public boolean request(ClientLevel client, CoarseScene.Bounds bounds) {
        var window = new Window(bounds);
        var before = active;
        if (before != null && window.equals(before.window)) return false;
        var proxy = DhApi.Delayed.worldProxy;
        var repo = DhApi.Delayed.terrainRepo;
        if (proxy == null || repo == null || !proxy.worldLoaded()) return clear();
        if (before != null && before.client == client && before.repo == repo
            && before.window.bounds().y() == bounds.y() && before.window.bounds().height() == bounds.height()) {
            before.window = window;
            before.moves.add(window);
            return true;
        }
        var server = Minecraft.getInstance().getSingleplayerServer();
        IDhApiLevelWrapper world = findLevel(client);
        if (world == null || world.getMinHeight() != bounds.y() * 16) return clear();
        clear();
        if (!registered) {
            registered = DhApiEventRegister.on(DhApiChunkModifiedEvent.class, new DhApiChunkModifiedEvent() {
                @Override public void onChunkModified(DhApiEventParam<EventParam> event) {
                    var read = active;
                    var chunk = event.value;
                    if (read == null || chunk.levelWrapper != read.level && (read.serverLevel == null
                        || chunk.levelWrapper.getWrappedMcObject() != read.serverLevel)) return;
                    if (read.window.coversColumn(chunk.chunkX, chunk.chunkZ)) {
                        long now = System.nanoTime();
                        read.edits.put(new Position(chunk.chunkX, chunk.chunkZ), new Edit(now, now + EDIT_DELAY, false));
                    }
                }
            }).success;
        }
        if (LEVEL_PROBE) {
            var probed = world;
            int cellMin = Math.floorDiv(bounds.y(), 2), cellMax = Math.ceilDiv(bounds.y() + bounds.height(), 2);
            int centerX = (bounds.x() + bounds.width() / 2) >> 3, centerZ = (bounds.z() + bounds.depth() / 2) >> 3;
            WORKER.schedule(() -> probeLevel(probed, centerX, centerZ, cellMin, cellMax), 20, TimeUnit.SECONDS);
        }
        var read = new Read(ticket, client, repo, world, server == null ? null : server.getLevel(client.dimension()), window);
        active = read;
        pending = WORKER.scheduleWithFixedDelay(read::step, 0, 40, TimeUnit.MILLISECONDS);
        return true;
    }

    /** Distant Horizons' wrapper of the client's world, or null while it has none open. */
    static IDhApiLevelWrapper findLevel(ClientLevel client) {
        var proxy = DhApi.Delayed.worldProxy;
        if (proxy == null || !proxy.worldLoaded()) return null;
        if (Minecraft.getInstance().getSingleplayerServer() != null) {
            var candidate = proxy.getSinglePlayerLevel();
            return candidate != null && candidate.getWrappedMcObject() == client ? candidate : null;
        }
        for (var candidate : proxy.getAllLoadedLevelWrappers())
            if (candidate.getWrappedMcObject() == client) return candidate;
        return null;
    }

    /** For the timing log: reads Distant Horizons refused, first reads that found nothing and that found
     * terrain, and the paced reads after them. */
    @Override public String counts() {
        var read = active;
        return read == null ? "" : "refused=" + read.refused + " firstEmpty=" + read.firstEmpty + " firstFull="
            + read.firstFull + " againTried=" + read.againTried + " againFound=" + read.againFound;
    }

    @Override public Window window() {
        var read = active;
        return read == null ? null : read.window;
    }

    private final class Read {
        final long ticket;
        final ClientLevel client;
        final IDhApiTerrainDataRepo repo;
        final IDhApiLevelWrapper level;
        final Object serverLevel;
        // The ring the client thread last asked for, and every ring it asked for in order:
        // a column that left and came back between two steps must be read again.
        volatile Window window;
        final ConcurrentLinkedQueue<Window> moves = new ConcurrentLinkedQueue<>();
        final ConcurrentHashMap<Position, Edit> edits = new ConcurrentHashMap<>();
        // Worker only.
        final HashMap<Position, Decoded> published = new HashMap<>();
        final HashSet<Position> attempted = new HashSet<>();
        List<Position> ring = List.of();
        IDhApiTerrainDataCache warmCache;
        int nextWarm, nextBackgroundColumn;
        long nextBackground = System.nanoTime();
        boolean reportedFailure;
        // Distant Horizons has answered a read. For some seconds after the world opens it refuses them all,
        // and a column refused then is not one it has nothing for: it is asked for again, not reported.
        boolean answered;
        final long began = System.nanoTime();
        // For the timing log.
        volatile int refused, firstEmpty, firstFull, againTried, againFound;

        Read(long ticket, ClientLevel client, IDhApiTerrainDataRepo repo, IDhApiLevelWrapper level, Object serverLevel,
             Window window) {
            this.ticket = ticket; this.client = client; this.repo = repo; this.level = level;
            this.serverLevel = serverLevel; this.window = window;
            moves.add(window);
        }

        /** Nearest first, as tiles are solved. Columns already read keep what was published for them. */
        private void move(Window next) {
            var bounds = next.bounds();
            var positions = new ArrayList<Position>();
            for (int z = bounds.z(); z < bounds.z() + bounds.depth(); z++)
                for (int x = bounds.x(); x < bounds.x() + bounds.width(); x++)
                    if (next.coversColumn(x, z)) positions.add(new Position(x, z));
            int centerX = bounds.x() + bounds.width() / 2, centerZ = bounds.z() + bounds.depth() / 2;
            positions.sort(Comparator.comparingInt(pos -> Math.max(Math.abs(pos.x - centerX), Math.abs(pos.z - centerZ))));
            ring = List.copyOf(positions);
            published.keySet().removeIf(pos -> !next.coversColumn(pos.x, pos.z));
            attempted.removeIf(pos -> !next.coversColumn(pos.x, pos.z));
            nextWarm = nextBackgroundColumn = 0;
        }

        void step() {
            if (active != this) return;
            try {
                for (Window next = moves.poll(); next != null; next = moves.poll()) move(next);
                if (ring.isEmpty()) return;
                long now = System.nanoTime();
                // Columns that have had no read come before the edits: the tiles around such a column wait for it,
                // and none waits for an edit. Distant Horizons reports every chunk the client loads as modified,
                // and with the edits first, one a step, a flight at a render distance of 32 chunks left 2,607
                // columns of the ring unread 25 s after it ended, behind 4,018 edits, and 155 tiles showing nothing.
                if (nextWarm < ring.size()) {
                    try {
                        while (nextWarm < ring.size() && System.nanoTime() - now < STEP_NS) {
                            var pos = ring.get(nextWarm++);
                            if (attempted.contains(pos)) continue;
                            if (warmCache == null) warmCache = repo.createSoftCache();
                            read(pos, warmCache, 0);
                            // Refused: the same column again at the next step.
                            if (!attempted.contains(pos)) { nextWarm--; break; }
                        }
                    } finally {
                        if (nextWarm >= ring.size()) closeWarmCache();
                    }
                    return;
                }
                boolean edited = false;
                for (var entry : edits.entrySet()) {
                    var pos = entry.getKey();
                    var edit = entry.getValue();
                    if (now - edit.due < 0 || !edits.remove(pos, edit)) continue;
                    // A DH notification can precede the database commit; the second
                    // read catches a write still in progress at the first lookup.
                    if (!edit.retry) edits.putIfAbsent(pos, new Edit(edit.observed, now + EDIT_RETRY, true));
                    readFresh(pos, edit.observed);
                    edited = true;
                    if (System.nanoTime() - now >= STEP_NS) break;
                }
                if (edited) return;
                if (now - nextBackground < 0) return;
                // Pace discovery of generated columns and retry data missing
                // during warm-up without repeating whole-ring refreshes.
                nextBackground = now + BACKGROUND_INTERVAL;
                // Distant Horizons may still be loading its data when the ring is first read. Columns it then
                // had nothing for come one after another, and at one each interval the tiles around them
                // were solved again for minutes: a step that finds new data is followed by the next at once.
                for (int tried = 0; tried < ring.size() && System.nanoTime() - now < STEP_NS; tried++) {
                    var pos = ring.get(nextBackgroundColumn);
                    nextBackgroundColumn = (nextBackgroundColumn + 1) % ring.size();
                    if (edits.containsKey(pos)) continue;
                    againTried++;
                    if (readFresh(pos, 0)) { againFound++; nextBackground = now; }
                }
            } catch (RuntimeException failure) {
                if (!reportedFailure) {
                    LanternClient.LOGGER.warn("Distant Horizons terrain read failed; retaining mesh lighting for missing data", failure);
                    reportedFailure = true;
                }
            }
        }

        void closeWarmCache() {
            if (warmCache == null) return;
            try { warmCache.close(); }
            finally { warmCache = null; }
        }

        /** @return whether the column's sections changed */
        private boolean readFresh(Position pos, long editTime) {
            try (var cache = repo.createSoftCache()) {
                return read(pos, cache, editTime);
            }
        }

        private boolean read(Position pos, IDhApiTerrainDataCache cache, long editTime) {
            boolean first = attempted.add(pos);
            boolean reported = false, held = false;
            try {
                var data = readChunk(level, pos.x, pos.z, cache);
                if (active != this) return false;
                if (data == null) {
                    if (LIVE != null) LIVE.mark(Kind.REFUSED, 0, pos.x, window.bounds().y(), pos.z);
                    refused++;
                    if (first && !answered && System.nanoTime() - began < READY_NS) { attempted.remove(pos); held = true; }
                    return false;
                }
                answered = true;
                var newest = edits.get(pos);
                if (newest != null && (editTime == 0 || newest.observed - editTime > 0)) return false;
                var bounds = window.bounds();
                var decoded = data == NOTHING ? NONE : decode(data, pos, bounds.y(), bounds.y() + bounds.height());
                trace(pos, "query sections=" + decoded.sections.size() + " edit=" + (editTime != 0));
                if (first) { if (decoded.sections.isEmpty()) firstEmpty++; else firstFull++; }
                var previous = published.get(pos);
                if (previous == null ? decoded.sections.isEmpty() : editTime == 0 && same(decoded, previous)) return false;
                published.put(pos, decoded);
                // Data that can no longer be used takes the sections it gave before with it.
                var range = decoded.sections.isEmpty() && previous != null ? previous : decoded;
                ready.add(new Chunk(ticket, pos.x, pos.z, range.first, range.first + range.sections.size(),
                    editTime, decoded.sections));
                reported = true;
                return true;
            } finally {
                // Nothing to show for the column, yet whoever waits for the ring must hear of it.
                if (first && !reported && !held && active == this) ready.add(new Chunk(ticket, pos.x, pos.z, 0, 0, 0, List.of()));
            }
        }
    }

    static boolean same(Decoded next, Decoded previous) {
        if (next.first != previous.first || next.sections.size() != previous.sections.size()) return false;
        for (int i = 0; i < next.sections.size(); i++) {
            var section = next.sections.get(i);
            var old = previous.sections.get(i);
            if (section.receivers() != old.receivers() || section.data().reuseGeometry(old.data()) != old.data()) return false;
        }
        return true;
    }

    @Override public Chunk poll() {
        Chunk chunk;
        while ((chunk = ready.poll()) != null && chunk.ticket() != ticket) { }
        return chunk;
    }

    private static void trace(Position pos, String detail) {
        if (TRACE && pos.x == 1 && pos.z == 10) System.out.printf("DH ARCHIVE %s%n", detail);
    }

    /**
     * A stored section on the calling thread. A closed level or failed read returns null.
     * A successfully read absent section has isEmpty set.
     * Its own asynchronous read, which the public terrain calls wait on too, is queued behind the loading of
     * the terrain it draws: of its thread allowance that work takes every thread that comes free for as long
     * as any is queued. After a teleport on a software renderer with an allowance of two, every read asked
     * for here waited more than three minutes, and no tile around the new place was solved in that time. The
     * readers here are threads of the lowest priority of their own.
     */
    private static FullDataSourceV2 stored(IDhLevel dhLevel, long position) {
        return dhLevel.getFullDataProvider().get(position);
    }

    private static final DhApiTerrainDataPoint[][][] NOTHING = new DhApiTerrainDataPoint[0][][];

    /**
     * A chunk's block-detail columns, [x][z], as the public call for a chunk gives them, but read by
     * {@link #stored}; {@link #NOTHING} when no column holds anything, null when Distant Horizons has no
     * level open yet. The cache holds the stored sections, each 4 by 4 chunks, for the chunks read next.
     */
    private static DhApiTerrainDataPoint[][][] readChunk(IDhApiLevelWrapper apiLevel, int chunkX, int chunkZ,
                                                         IDhApiTerrainDataCache cache) {
        var world = SharedApi.getAbstractDhWorld();
        if (world == null || !(apiLevel instanceof ILevelWrapper wrapper) || !(cache instanceof DhApiTerrainDataCache held))
            return null;
        var dhLevel = world.getLevel(wrapper);
        if (dhLevel == null) return null;
        long position = DhSectionPos.encode((byte) 6, chunkX >> 2, chunkZ >> 2);
        var source = held.get(position);
        if (source == null) {
            source = stored(dhLevel, position);
            if (source == null) return null;
            // The cache closes what it holds.
            held.add(position, source);
        }
        if (source.isEmpty) return NOTHING;
        int minY = apiLevel.getMinHeight(), baseX = (chunkX & 3) * 16, baseZ = (chunkZ & 3) * 16;
        var data = new DhApiTerrainDataPoint[16][16][];
        boolean any = false;
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            var column = source.tryGetColumnAtRelPos(baseX + x, baseZ + z);
            int size = column == null ? 0 : column.size();
            var spans = new DhApiTerrainDataPoint[size];
            for (int i = 0; i < size; i++)
                spans[i] = DhApiTerrainDataPointUtil.createApiDatapoint(minY, source.mapping, (byte) 0, column.getLong(i));
            data[x][z] = spans;
            any |= size > 0;
        }
        return any ? data : NOTHING;
    }

    /**
     * The merged columns Distant Horizons draws at a detail level past block detail, one stored section of
     * 64 by 64 cells at a time: the public terrain calls only return blocks. The 16 chunks of cells come
     * back row by row (index x + 4 z), each NONE when the section holds nothing. Null if the
     * geometry or any of its block-detail source sections could not be read.
     *
     * @param sectionX section index in 64-cell units, @param worldMin and worldMax in sections of cells
     */
    static Decoded[] readLevel(IDhApiLevelWrapper apiLevel, int level, int sectionX, int sectionZ, int worldMin,
                               int worldMax) throws InterruptedException, ExecutionException {
        var world = SharedApi.getAbstractDhWorld();
        if (world == null || !(apiLevel instanceof ILevelWrapper wrapper)) return null;
        var dhLevel = world.getLevel(wrapper);
        if (dhLevel == null) return null;
        return readLevel(position -> stored(dhLevel, position), apiLevel.getMinHeight(), apiLevel.getMaxHeight(),
            level, sectionX, sectionZ, worldMin, worldMax);
    }

    static Decoded[] readLevel(LongFunction<FullDataSourceV2> stored, int minY, int height, int level,
                               int sectionX, int sectionZ, int worldMin, int worldMax) {
        long position = DhSectionPos.encode((byte) (6 + level), sectionX, sectionZ);
        var source = stored.apply(position);
        var chunks = new Decoded[16];
        Arrays.fill(chunks, NONE);
        if (source == null) return null;
        try {
            if (source.isEmpty) return chunks;
            var lights = levelSources(stored, level, sectionX, sectionZ, minY, height);
            if (lights == null) return null;
            for (int chunk = 0; chunk < 16; chunk++) {
                int baseX = (chunk & 3) * 16, baseZ = (chunk >> 2) * 16;
                var data = new DhApiTerrainDataPoint[16][16][];
                boolean any = false;
                for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
                    var column = source.tryGetColumnAtRelPos(baseX + x, baseZ + z);
                    int size = column == null ? 0 : column.size();
                    var spans = new DhApiTerrainDataPoint[size];
                    for (int i = 0; i < size; i++)
                        spans[i] = DhApiTerrainDataPointUtil.createApiDatapoint(minY, source.mapping, (byte) level, column.getLong(i));
                    data[x][z] = spans;
                    any |= size > 0;
                }
                var pos = new Position(sectionX * 4 + (chunk & 3), sectionZ * 4 + (chunk >> 2));
                if (any) chunks[chunk] = decode(data, pos, worldMin, worldMax, level, lights.get(chunk));
            }
            return chunks;
        } finally {
            source.close();
        }
    }

    private static final byte MATERIAL = 1, EXPLICIT_AIR = 2, BLOCKS_HEIGHT = 3;

    /** DH 3.3.4 stored air can end at 385 or 448 in a 384-block world starting at -64.
     * Only clip that explicit ceiling air. In-world coverage must still be exact. */
    private static boolean addSpan(ArchiveColumn column, long point, byte kind, int minY, int height) {
        int bottom = FullDataPointUtil.getBottomY(point), length = FullDataPointUtil.getHeight(point);
        int top = bottom + length;
        if (kind == EXPLICIT_AIR && bottom < height && top > height
            && (top == height + 1 || top == (long) height - minY)) length = height - bottom;
        return column.add(bottom, length, kind > 0, kind == BLOCKS_HEIGHT);
    }

    /**
     * The light blocks under one section of merged cells, for each of its 16 chunks of cells. Distant
     * Horizons keeps the most common block of a merged cell, so a torch is not in the cells it draws;
     * it is in the block-detail data they were merged from, which is read here: 4^level sections. A
     * light is given in cells, at the place in its cell where the block stands.
     */
    private static List<List<Source>> levelSources(LongFunction<FullDataSourceV2> stored, int level,
                                                   int sectionX, int sectionZ, int minY, int height) {
        var lights = new ArrayList<List<Source>>(16);
        for (int chunk = 0; chunk < 16; chunk++) lights.add(new ArrayList<>());
        int side = 1 << level;
        var evidence = new ArchiveColumn(height);
        for (int child = 0; child < side * side; child++) {
            int blockX = (sectionX * side + child % side) * 64, blockZ = (sectionZ * side + child / side) * 64;
            var blocks = stored.apply(DhSectionPos.encode((byte) 6, blockX >> 6, blockZ >> 6));
            // The merged material cannot tell us that a minority light disappeared.
            // Discard the entire attempt if even one required child refused.
            if (blocks == null) return null;
            try {
                if (blocks.isEmpty) continue;
                var states = new BlockState[blocks.mapping.getMaxValidId() + 1];
                var kinds = new byte[states.length];
                boolean any = false;
                for (int id = 0; id < states.length; id++) {
                    var wrapper = blocks.mapping.getBlockStateWrapper(id);
                    if (wrapper == null) continue;
                    if (wrapper.isAir()) kinds[id] = EXPLICIT_AIR;
                    else if (wrapper.getWrappedMcObject() instanceof BlockState state) {
                        kinds[id] = MATERIAL;
                        if (state.getLightEmission() > 0) { states[id] = state; any = true; }
                    }
                }
                if (!any) continue;
                for (int x = 0; x < 64; x++) for (int z = 0; z < 64; z++) {
                    var column = blocks.tryGetColumnAtRelPos(x, z);
                    if (column == null) continue;
                    evidence.reset();
                    boolean emits = false;
                    for (int i = 0; i < column.size(); i++) {
                        long point = column.getLong(i);
                        int id = FullDataPointUtil.getId(point);
                        if (!addSpan(evidence, point, id >= 0 && id < kinds.length ? kinds[id] : 0, minY, height)) break;
                        emits |= states[id] != null;
                    }
                    if (!emits || !evidence.complete()) continue;
                    for (int i = 0; i < column.size(); i++) {
                        long point = column.getLong(i);
                        int id = FullDataPointUtil.getId(point);
                        var state = states[id];
                        if (state == null) continue;
                        int bottom = minY + FullDataPointUtil.getBottomY(point), top = bottom + FullDataPointUtil.getHeight(point);
                        int cellX = (blockX + x) >> level, cellZ = (blockZ + z) >> level;
                        var list = lights.get(((cellX >> 4) & 3) + 4 * ((cellZ >> 4) & 3));
                        for (int y = bottom; y < top; y++) {
                            var block = TorchSources.from(state, blockX + x, y, blockZ + z, state.getLightEmission());
                            list.add(TerrainSection.atLevel(block, level));
                        }
                    }
                }
            } finally {
                blocks.close();
            }
        }
        return lights;
    }

    /**
     * The tops of one stored section of merged cells, for far shadows: for each of its 64 by 64 columns the
     * height above the world's floor of the highest surface that stops the Sun and stands on the ground
     * ({@link io.github.lkjsxc.sunsunlantern.core.FarShadowField#standingTop}), x + 64 * z, or
     * {@link io.github.lkjsxc.sunsunlantern.core.FarShadowField#NONE}.
     *
     * @return null when Distant Horizons refused the read, and all NONE when it holds nothing there
     */
    static float[] readTops(IDhApiLevelWrapper apiLevel, int level, int sectionX, int sectionZ)
            throws InterruptedException, ExecutionException {
        var world = SharedApi.getAbstractDhWorld();
        if (world == null || !(apiLevel instanceof ILevelWrapper wrapper)) return null;
        var dhLevel = world.getLevel(wrapper);
        if (dhLevel == null) return null;
        int minY = apiLevel.getMinHeight(), height = apiLevel.getMaxHeight();
        return tops(stored(dhLevel, DhSectionPos.encode((byte) (6 + level), sectionX, sectionZ)), minY, height);
    }

    static float[] tops(FullDataSourceV2 source, int minY, int worldHeight) {
        if (source == null) return null;
        float[] tops = new float[64 * 64];
        Arrays.fill(tops, io.github.lkjsxc.sunsunlantern.core.FarShadowField.NONE);
        try {
            if (source.isEmpty) return tops;
            var blocksHeight = Heightmap.Types.MOTION_BLOCKING.isOpaque();
            // Zero until classified, -1 for an invalid mapping.
            byte[] kinds = new byte[source.mapping.getMaxValidId() + 1];
            var evidence = new ArchiveColumn(worldHeight);
            for (int z = 0; z < 64; z++) for (int x = 0; x < 64; x++) {
                var column = source.tryGetColumnAtRelPos(x, z);
                if (column == null) continue;
                evidence.reset();
                for (int i = 0; i < column.size(); i++) {
                    long point = column.getLong(i);
                    int id = FullDataPointUtil.getId(point);
                    boolean inRange = id >= 0 && id < kinds.length;
                    if (inRange && kinds[id] == 0) {
                        var block = source.mapping.getBlockStateWrapper(id);
                        if (block == null) kinds[id] = -1;
                        else if (block.isAir()) kinds[id] = EXPLICIT_AIR;
                        else if (block.getWrappedMcObject() instanceof BlockState state)
                            kinds[id] = blocksHeight.test(state) ? BLOCKS_HEIGHT : MATERIAL;
                        else kinds[id] = -1;
                    }
                    if (!addSpan(evidence, point, inRange ? kinds[id] : 0, minY, worldHeight)) break;
                }
                tops[x + 64 * z] = evidence.standingTop();
            }
            return tops;
        } finally {
            source.close();
        }
    }

    /** Development check of readLevel: level 1 sections around a section of 128 blocks, counted to the log. */
    private static void probeLevel(IDhApiLevelWrapper world, int centerX, int centerZ, int cellMin, int cellMax) {
        for (int dz = -3; dz <= 3; dz++) for (int dx = -3; dx <= 3; dx++) {
            long start = System.nanoTime();
            try {
                var chunks = readLevel(world, 1, centerX + dx, centerZ + dz, cellMin, cellMax);
                int full = 0, sections = 0, solid = 0;
                if (chunks != null) for (var chunk : chunks) {
                    if (!chunk.sections.isEmpty()) full++;
                    for (var image : chunk.sections) {
                        sections++;
                        if (image.receivers()) solid++;
                    }
                }
                LanternClient.LOGGER.info("GI level probe L1 section {} {} chunks={} sections={} receiving={} ms={}",
                    centerX + dx, centerZ + dz, chunks == null ? "refused" : full, sections, solid,
                    (System.nanoTime() - start) / 1_000_000);
            } catch (Exception failure) {
                LanternClient.LOGGER.warn("GI level probe L1 section {} {} failed", centerX + dx, centerZ + dz, failure);
            }
        }
    }

    /** @param worldMin the world's lowest section, @param worldMax the section past its highest */
    private static Decoded decode(DhApiTerrainDataPoint[][][] data, Position pos, int worldMin, int worldMax) {
        return decode(data, pos, worldMin, worldMax, 0, List.of());
    }

    /**
     * Distant Horizons merges 2^level by 2^level columns into one and keeps block heights. Here a cell is
     * 2^level blocks on every side, solid when any block in it is; pos, worldMin and worldMax are in cells.
     * A merged cell's own block gives no light there: {@code lights} are the light blocks of the block
     * detail under the chunk, in cells (see {@link #levelSources}).
     */
    static Decoded decode(DhApiTerrainDataPoint[][][] data, Position pos, int worldMin, int worldMax, int level,
                          List<Source> lights) {
        if (data.length != 16) return NONE;
        int ceiling = (worldMax * 16) << level;
        var blocksHeight = Heightmap.Types.MOTION_BLOCKING.isOpaque();
        int[] tops = new int[256];
        Arrays.fill(tops, Integer.MIN_VALUE);
        int lowest = Integer.MAX_VALUE;
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            if (data[x] == null || data[x].length != 16 || data[x][z] == null) {
                trace(pos, "missing column x=" + x + " z=" + z);
                return NONE;
            }
            int column = x + 16 * z;
            for (var span : data[x][z]) {
                if (span == null) return NONE;
                var wrapper = span.blockStateWrapper;
                if (wrapper == null || wrapper.isAir() || span.bottomYBlockPos >= Math.min(ceiling, span.topYBlockPos)) continue;
                if (wrapper.getWrappedMcObject() instanceof BlockState state && blocksHeight.test(state))
                    tops[column] = Math.max(tops[column], (Math.min(ceiling, span.topYBlockPos) - 1) >> level);
            }
            if (tops[column] != Integer.MIN_VALUE) lowest = Math.min(lowest, tops[column]);
        }
        // A column with nothing under the sky is open from the bottom of the world.
        int first = lowest == Integer.MAX_VALUE ? worldMin : Math.clamp((lowest >> 4) - DEPTH, worldMin, worldMax - 1);
        int sections = worldMax - first, minY = (first * 16) << level;
        int[][] cells = new int[sections][];
        byte[][] evidence = LIVE == null ? null : new byte[sections][];
        boolean[] receivers = new boolean[sections];
        var sources = new ArrayList<ArrayList<Source>>(sections);
        for (int sy = 0; sy < sections; sy++) sources.add(new ArrayList<>());
        var materials = new IdentityHashMap<BlockState, Integer>();
        var insets = new IdentityHashMap<BlockState, Boolean>();
        int[] seen = new int[ceiling - minY];
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            int column = x + 16 * z;
            int count = 0, stamp = column + 1;
            for (var span : data[x][z]) {
                int bottom = Math.max(minY, span.bottomYBlockPos);
                int top = Math.min(ceiling, span.topYBlockPos);
                if (bottom >= top) continue;
                if (span.detailLevel != level || span.blockStateWrapper == null) {
                    trace(pos, "non-native span y=" + bottom + " to " + top);
                    return NONE;
                }
                for (int y = bottom; y < top; y++) {
                    int at = y - minY;
                    if (seen[at] == stamp) {
                        trace(pos, "overlapping span y=" + y);
                        return NONE;
                    }
                    seen[at] = stamp;
                }
                count += top - bottom;
                var wrapper = span.blockStateWrapper;
                if (wrapper.isAir()) continue;
                if (!(wrapper.getWrappedMcObject() instanceof BlockState state)) {
                    trace(pos, "unavailable native block state y=" + bottom);
                    return NONE;
                }
                int material = materials.computeIfAbsent(state, key -> ShadowVolume.archivedTransportMaterial(key, insets));
                int emission = level == 0 ? state.getLightEmission() : 0;
                if (LIVE != null) {
                    byte flag = TerrainTrace.flag(state);
                    for (int y = bottom >> level; flag != 0 && y <= (top - 1) >> level; y++) {
                        int sy = (y >> 4) - first;
                        if (evidence[sy] == null) evidence[sy] = new byte[4096];
                        evidence[sy][column + (y & 15) * 256] = flag;
                    }
                }
                if (material == VoxelTransport.AIR && emission == 0) continue;
                for (int y = bottom >> level; y <= (top - 1) >> level; y++) {
                    int section = (y >> 4) - first;
                    if (material != VoxelTransport.AIR) {
                        if (cells[section] == null) cells[section] = new int[4096];
                        cells[section][column + (y & 15) * 256] = material;
                        receivers[section] |= CoarseScene.receiver(material);
                    }
                    if (emission != 0) sources.get(section).add(TorchSources.from(state, (pos.x << 4) + x, y, (pos.z << 4) + z, emission));
                }
            }
            if (count != seen.length) {
                int firstMissing = 0;
                while (seen[firstMissing] == stamp) firstMissing++;
                trace(pos, "incomplete column x=" + x + " z=" + z + " has " + count + "/" + seen.length
                    + " positions, first missing y=" + (minY + firstMissing));
                return NONE;
            }
        }
        for (var light : lights) {
            int section = (light.y() >> 4) - first;
            if (section >= 0 && section < sections) sources.get(section).add(light);
        }
        var images = new ArrayList<CoarseScene.Image>(sections);
        for (int section = 0; section < sections; section++) {
            var list = sources.get(section);
            if (cells[section] == null && list.isEmpty()) {
                images.add(CoarseScene.airSection(first + section, tops));
                if (LIVE != null) LIVE.remember(images.getLast().data(), evidence[section]);
                continue;
            }
            list.sort(Comparator.comparingInt(source -> (source.z() & 15) * 256 + (source.x() & 15) * 16 + (source.y() & 15)));
            int[] own = cells[section] == null ? new int[4096] : cells[section];
            boolean uniform = true;
            for (int i = 1; uniform && i < 4096; i++) uniform = own[i] == own[0];
            if (uniform) own = uniform(own);
            images.add(new CoarseScene.Image(uniform ? new ShadowVolume.TransportSection(own, tops, list)
                : ShadowVolume.TransportSection.pack(own, tops, list), receivers[section]));
            if (LIVE != null) LIVE.remember(images.getLast().data(), evidence[section]);
        }
        return new Decoded(first, List.copyOf(images));
    }
}
