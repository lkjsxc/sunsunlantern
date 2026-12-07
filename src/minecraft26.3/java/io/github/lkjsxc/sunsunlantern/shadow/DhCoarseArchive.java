package io.github.lkjsxc.sunsunlantern.shadow;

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
import com.seibel.distanthorizons.core.config.Config;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/** Reads fine-detail DH terrain without borrowing either lighting thread. */
final class DhCoarseArchive {
    private record Position(int x, int z) {}
    private record Edit(long observed, long due, boolean retry) {}
    record Chunk(long ticket, int x, int z, int firstSection, int lastSection, long editTime,
                 List<CoarseScene.Image> sections) {}
    record Window(CoarseScene.Bounds bounds, int first, int last) {
        boolean coversColumn(int x, int z) {
            return bounds.containsColumn(x, z, 0)
                && !bounds.containsColumn(x, z, bounds.archiveMargin());
        }

        boolean covers(int x, int y, int z) {
            return y >= first && y < last && coversColumn(x, z);
        }
    }
    private static final int VERTICAL_MARGIN = 2;
    private static final long EDIT_DELAY = TimeUnit.MILLISECONDS.toNanos(200);
    private static final long EDIT_RETRY = TimeUnit.MILLISECONDS.toNanos(800);
    private static final long BACKGROUND_INTERVAL = TimeUnit.MILLISECONDS.toNanos(500);
    private static final boolean TRACE = Boolean.getBoolean("sunsunlantern.dhArchiveTrace");
    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "Sunsun Lantern DH snapshots");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private final ConcurrentLinkedQueue<Chunk> ready = new ConcurrentLinkedQueue<>();
    private volatile Read active;
    private Future<?> pending;
    private long ticket;
    private boolean registered;

    static boolean renderingEnabled() {
        return Config.Client.Advanced.Debugging.rendererMode.get() != EDhApiRendererMode.DISABLED
            && Config.Client.Advanced.Graphics.Experimental.renderingEngine.get() != EDhApiRenderingEngine.OPEN_GL;
    }

    boolean clear() {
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

    boolean request(ClientLevel client, CoarseScene.Bounds bounds, int cameraY) {
        int first = Math.max(bounds.y(), (cameraY >> 4) - VERTICAL_MARGIN);
        int last = Math.min(bounds.y() + bounds.height(), (cameraY >> 4) + VERTICAL_MARGIN + 1);
        var window = new Window(bounds, first, last);
        var before = active;
        if (before != null && window.equals(before.window)) return false;
        var proxy = DhApi.Delayed.worldProxy;
        var repo = DhApi.Delayed.terrainRepo;
        if (proxy == null || repo == null || !proxy.worldLoaded()) return clear();
        var server = Minecraft.getInstance().getSingleplayerServer();
        IDhApiLevelWrapper world = null;
        if (server != null) {
            var candidate = proxy.getSinglePlayerLevel();
            if (candidate != null && candidate.getWrappedMcObject() == client) world = candidate;
        } else for (var candidate : proxy.getAllLoadedLevelWrappers()) {
            if (candidate.getWrappedMcObject() == client) { world = candidate; break; }
        }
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
        var read = new Read(ticket, repo, world, server == null ? null : server.getLevel(client.dimension()), window);
        active = read;
        pending = WORKER.scheduleWithFixedDelay(read::step, 0, 40, TimeUnit.MILLISECONDS);
        return true;
    }

    Window window() {
        var read = active;
        return read == null ? null : read.window;
    }

    private final class Read {
        final long ticket;
        final IDhApiTerrainDataRepo repo;
        final IDhApiLevelWrapper level;
        final Object serverLevel;
        final Window window;
        final List<Position> ring;
        final ConcurrentHashMap<Position, Edit> edits = new ConcurrentHashMap<>();
        final HashMap<Position, List<CoarseScene.Image>> published = new HashMap<>();
        IDhApiTerrainDataCache warmCache;
        int nextWarm, nextBackgroundColumn;
        long nextBackground = System.nanoTime();
        boolean reportedFailure;

        Read(long ticket, IDhApiTerrainDataRepo repo, IDhApiLevelWrapper level, Object serverLevel,
             Window window) {
            this.ticket = ticket; this.repo = repo; this.level = level; this.serverLevel = serverLevel;
            this.window = window;
            var bounds = window.bounds;
            int x0 = bounds.x(), z0 = bounds.z();
            int x1 = x0 + bounds.width() - 1, z1 = z0 + bounds.depth() - 1;
            var positions = new ArrayList<Position>();
            for (int inset = 0; inset < bounds.archiveMargin(); inset++) {
                int minX = x0 + inset, maxX = x1 - inset;
                int minZ = z0 + inset, maxZ = z1 - inset;
                for (int x = minX; x <= maxX; x++) {
                    positions.add(new Position(x, minZ));
                    positions.add(new Position(x, maxZ));
                }
                for (int z = minZ + 1; z < maxZ; z++) {
                    positions.add(new Position(minX, z));
                    positions.add(new Position(maxX, z));
                }
            }
            int centerX = (x0 + x1) >> 1, centerZ = (z0 + z1) >> 1;
            positions.sort(Comparator.comparingInt(pos -> Math.abs(pos.x - centerX) + Math.abs(pos.z - centerZ)));
            ring = List.copyOf(positions);
        }

        void step() {
            if (active != this) return;
            try {
                long now = System.nanoTime();
                for (var entry : edits.entrySet()) {
                    var pos = entry.getKey();
                    var edit = entry.getValue();
                    if (now - edit.due < 0 || !edits.remove(pos, edit)) continue;
                    // A DH notification can precede the database commit; the second
                    // read catches a write still in progress at the first lookup.
                    if (!edit.retry) edits.putIfAbsent(pos, new Edit(edit.observed, now + EDIT_RETRY, true));
                    readFresh(pos, edit.observed);
                    return;
                }
                if (nextWarm < ring.size()) {
                    if (warmCache == null) warmCache = repo.createSoftCache();
                    var pos = ring.get(nextWarm++);
                    try {
                        if (!edits.containsKey(pos) && !published.containsKey(pos)) read(pos, warmCache, 0);
                    } finally {
                        if (nextWarm == ring.size()) closeWarmCache();
                    }
                    return;
                }
                if (now - nextBackground < 0) return;
                // Pace discovery of generated columns and retry data missing
                // during warm-up without repeating whole-ring refreshes.
                nextBackground = now + BACKGROUND_INTERVAL;
                var pos = ring.get(nextBackgroundColumn);
                nextBackgroundColumn = (nextBackgroundColumn + 1) % ring.size();
                if (!edits.containsKey(pos)) readFresh(pos, 0);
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

        private void readFresh(Position pos, long editTime) {
            try (var cache = repo.createSoftCache()) {
                read(pos, cache, editTime);
            }
        }

        private void read(Position pos, IDhApiTerrainDataCache cache, long editTime) {
            var result = repo.getAllTerrainDataAtChunkPos(level, pos.x, pos.z, cache);
            if (active != this || !result.success) return;
            var newest = edits.get(pos);
            if (newest != null && (editTime == 0 || newest.observed - editTime > 0)) return;
            var sections = result.payload == null ? List.<CoarseScene.Image>of()
                : decode(result.payload, pos, window.bounds.y() + window.bounds.height(), window.first, window.last);
            trace(pos, "query sections=" + sections.size() + " edit=" + (editTime != 0));
            var previous = published.get(pos);
            if (previous == null ? sections.isEmpty() : editTime == 0 && sameSections(sections, previous)) return;
            published.put(pos, sections);
            ready.add(new Chunk(ticket, pos.x, pos.z, window.first, window.last, editTime, sections));
        }
    }

    private static boolean sameSections(List<CoarseScene.Image> sections, List<CoarseScene.Image> previous) {
        if (sections.size() != previous.size()) return false;
        for (int i = 0; i < sections.size(); i++) {
            var next = sections.get(i);
            var old = previous.get(i);
            if (next.receivers() != old.receivers() || next.data().reuseGeometry(old.data()) != old.data()) return false;
        }
        return true;
    }

    Chunk poll() {
        Chunk chunk;
        while ((chunk = ready.poll()) != null && chunk.ticket != ticket) { }
        return chunk;
    }

    private static void trace(Position pos, String detail) {
        if (TRACE && pos.x == 1 && pos.z == 10) System.out.printf("DH ARCHIVE %s%n", detail);
    }

    private static List<CoarseScene.Image> decode(DhApiTerrainDataPoint[][][] data, Position pos,
                                                 int worldMax, int first, int last) {
        if (data.length != 16) return List.of();
        int sections = last - first, minY = first * 16, maxY = last * 16;
        int[][] cells = new int[sections][4096];
        boolean[] solid = new boolean[sections], receivers = new boolean[sections];
        var sources = new ArrayList<ArrayList<Source>>(sections);
        for (int sy = 0; sy < sections; sy++) sources.add(new ArrayList<>());
        var materials = new IdentityHashMap<BlockState, Integer>();
        var insets = new IdentityHashMap<BlockState, Boolean>();
        var blocksHeight = Heightmap.Types.MOTION_BLOCKING.isOpaque();
        int[] tops = new int[256], seen = new int[worldMax * 16 - minY];
        Arrays.fill(tops, Integer.MIN_VALUE);
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            if (data[x] == null || data[x].length != 16 || data[x][z] == null) {
                trace(pos, "missing column x=" + x + " z=" + z);
                return List.of();
            }
            int column = x + 16 * z;
            int count = 0, stamp = column + 1;
            for (var span : data[x][z]) {
                if (span == null) return List.of();
                int bottom = Math.max(minY, span.bottomYBlockPos);
                int top = Math.min(worldMax * 16, span.topYBlockPos);
                if (bottom >= top) continue;
                if (span.detailLevel != 0 || span.blockStateWrapper == null) {
                    trace(pos, "non-native span y=" + bottom + " to " + top);
                    return List.of();
                }
                for (int y = bottom; y < top; y++) {
                    int at = y - minY;
                    if (seen[at] == stamp) {
                        trace(pos, "overlapping span y=" + y);
                        return List.of();
                    }
                    seen[at] = stamp;
                }
                count += top - bottom;
                var wrapper = span.blockStateWrapper;
                if (wrapper.isAir()) continue;
                if (!(wrapper.getWrappedMcObject() instanceof BlockState state)) {
                    trace(pos, "unavailable native block state y=" + bottom);
                    return List.of();
                }
                if (blocksHeight.test(state)) tops[column] = Math.max(tops[column], top - 1);
                int material = materials.computeIfAbsent(state, key -> ShadowVolume.archivedTransportMaterial(key, insets));
                for (int y = Math.max(minY, bottom); y < Math.min(maxY, top); y++) {
                    int section = (y >> 4) - first;
                    cells[section][column + (y & 15) * 256] = material;
                    solid[section] |= material != VoxelTransport.AIR;
                    receivers[section] |= CoarseScene.receiver(material);
                    int emission = state.getLightEmission();
                    if (emission != 0) sources.get(section).add(TorchSources.from(state, (pos.x << 4) + x, y, (pos.z << 4) + z, emission));
                }
            }
            if (count != seen.length) {
                int firstMissing = 0;
                while (seen[firstMissing] == stamp) firstMissing++;
                trace(pos, "incomplete column x=" + x + " z=" + z + " has " + count + "/" + seen.length
                    + " positions, first missing y=" + (minY + firstMissing));
                return List.of();
            }
        }
        var images = new ArrayList<CoarseScene.Image>(sections);
        for (int section = 0; section < sections; section++) {
            if (!solid[section] && sources.get(section).isEmpty()) {
                images.add(CoarseScene.airSection(first + section, tops));
            } else {
                var list = sources.get(section);
                list.sort(Comparator.comparingInt(source -> (source.z() & 15) * 256 + (source.x() & 15) * 16 + (source.y() & 15)));
                var transport = new ShadowVolume.TransportSection(cells[section], tops, List.copyOf(list));
                images.add(new CoarseScene.Image(transport, receivers[section]));
            }
        }
        return List.copyOf(images);
    }
}
