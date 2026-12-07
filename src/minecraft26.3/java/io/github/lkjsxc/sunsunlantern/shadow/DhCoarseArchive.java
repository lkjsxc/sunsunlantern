package io.github.lkjsxc.sunsunlantern.shadow;

import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper;
import com.seibel.distanthorizons.api.objects.data.DhApiTerrainDataPoint;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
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
    record Chunk(long ticket, int x, int z, int firstSection, int lastSection, List<CoarseScene.Image> sections) {}
    private static final int VERTICAL_MARGIN = 2;
    private static final int REFRESH_SECONDS = 5;
    private static final boolean TRACE = Boolean.getBoolean("sunsunlantern.dhArchiveTrace");
    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "Sunsun Lantern DH snapshots");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private final ConcurrentLinkedQueue<Chunk> ready = new ConcurrentLinkedQueue<>();
    private Future<?> pending;
    private CoarseScene.Bounds target;
    private int firstSection, lastSection;
    private volatile long ticket;

    void clear() {
        ticket++;
        if (pending != null) pending.cancel(true);
        pending = null;
        target = null;
        ready.clear();
    }

    boolean request(ClientLevel client, CoarseScene.Bounds bounds, int cameraY) {
        int first = Math.max(bounds.y(), (cameraY >> 4) - VERTICAL_MARGIN);
        int last = Math.min(bounds.y() + bounds.height(), (cameraY >> 4) + VERTICAL_MARGIN + 1);
        if (bounds.equals(target) && first == firstSection && last == lastSection) return false;
        var proxy = DhApi.Delayed.worldProxy;
        var repo = DhApi.Delayed.terrainRepo;
        if (proxy == null || repo == null || !proxy.worldLoaded()) return false;
        var server = Minecraft.getInstance().getSingleplayerServer();
        IDhApiLevelWrapper world = null;
        if (server != null) {
            var candidate = proxy.getSinglePlayerLevel();
            if (candidate != null && candidate.getWrappedMcObject() == client) world = candidate;
        } else for (var candidate : proxy.getAllLoadedLevelWrappers()) {
            if (candidate.getWrappedMcObject() == client) { world = candidate; break; }
        }
        if (world == null || world.getMinHeight() != bounds.y() * 16) return false;

        clear();
        target = bounds;
        firstSection = first;
        lastSection = last;
        long request = ticket;
        var level = world;
        var ring = new ArrayList<Position>();
        int lastX = bounds.x() + bounds.width() - 1, lastZ = bounds.z() + bounds.depth() - 1;
        for (int x = bounds.x(); x <= lastX; x++) for (int z = bounds.z(); z <= lastZ; z++) {
            if (x == bounds.x() || z == bounds.z() || x == lastX || z == lastZ) ring.add(new Position(x, z));
        }
        int centerX = bounds.x() + bounds.width() / 2, centerZ = bounds.z() + bounds.depth() / 2;
        ring.sort(Comparator.comparingInt(pos -> Math.abs(pos.x - centerX) + Math.abs(pos.z - centerZ)));
        var published = new HashMap<Position, List<CoarseScene.Image>>();
        pending = WORKER.scheduleWithFixedDelay(() -> {
            // DH's soft cache can still return an older section after a write.
            try (var cache = repo.createSoftCache()) {
                for (var pos : ring) {
                    if (request != ticket || Thread.currentThread().isInterrupted()) return;
                    var result = repo.getAllTerrainDataAtChunkPos(level, pos.x, pos.z, cache);
                    var sections = result.success && result.payload != null
                        ? decode(result.payload, pos, bounds.y() + bounds.height(), first, last)
                        : List.<CoarseScene.Image>of();
                    trace(pos, "query=" + result.success + " sections=" + sections.size());
                    var previous = published.get(pos);
                    if (previous == null || !sameSections(sections, previous)) {
                        published.put(pos, sections);
                        ready.add(new Chunk(request, pos.x, pos.z, first, last, sections));
                    }
                }
            }
        }, 0, REFRESH_SECONDS, TimeUnit.SECONDS);
        return true;
    }

    boolean covers(int x, int y, int z) {
        return y >= firstSection && y < lastSection
            && (x == target.x() || x == target.x() + target.width() - 1
                || z == target.z() || z == target.z() + target.depth() - 1);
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
