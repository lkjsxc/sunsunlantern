package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.LIVE;

import com.seibel.distanthorizons.core.config.Config;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainProvider.Chunk;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.multiplayer.ClientLevel;

/**
 * Reads the merged cells Distant Horizons draws at one detail level past block detail, for a
 * {@link CoarseScene} in cell units. One read is a stored section of 64 by 64 cells, sixteen chunks
 * of cells (see {@link DhCoarseArchive#readLevel}); every chunk of a read is reported, empty when
 * Distant Horizons holds nothing there, so a tile can wait for the cells around it. When the window
 * moves only the sections holding columns that entered it are read. Once every section has been tried
 * one is read again each second, nearest first, for terrain Distant Horizons has generated or changed
 * since; the scene keeps a section whose cells come back the same.
 */
final class DhLevelArchive implements TerrainProvider.Level {
    @FunctionalInterface
    interface Sections {
        DhCoarseArchive.Decoded[] read(int x, int z, int min, int max) throws Exception;
    }

    private record Section(int x, int z) {}
    private static final long STEP_NS = TimeUnit.MILLISECONDS.toNanos(8);
    private static final long BACKGROUND_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private static final ScheduledExecutorService WORKER = Executors.newSingleThreadScheduledExecutor(task -> {
        var thread = new Thread(task, "Sunsun Lantern DH cells");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private final int level;
    private final ConcurrentLinkedQueue<Chunk> ready = new ConcurrentLinkedQueue<>();
    private volatile Read active;
    private Future<?> pending;
    private long ticket;

    DhLevelArchive(int level) { this.level = level; }

    /**
     * Blocks from the camera out to which Distant Horizons draws cells of this level, or zero when it
     * draws none. It chooses a level for a whole section of 64 cells by the distance to the section's
     * centre: this level from {@code 16 * unit * base^level} blocks, the next from {@code base} times
     * that (LodQuadTree.calcDetailLevelFromDistance). So a section of this level begins up to half its
     * diagonal nearer than that distance, and one that begins inside Distant Horizons' render
     * distance is drawn whole, up to a section past it.
     */
    @Override public int reach() {
        var quality = Config.Client.Advanced.Graphics.Quality.horizontalQuality.get();
        if (Config.Client.Advanced.Graphics.Quality.maxHorizontalResolution.get().detailLevel != 0) return 0;
        return reach(level, 16.0 * quality.distanceUnitInBlocks, quality.quadraticBase,
            Config.Client.Advanced.Graphics.Quality.lodChunkRenderDistanceRadius.get() * 16);
    }

    static int reach(int level, double unit, double base, int drawn) {
        int section = 64 << level;
        int outer = (int) (unit * Math.pow(base, level + 1));
        return drawn > nearest(level, unit, base) ? Math.min(outer, drawn + section) : 0;
    }

    /** The nearest blocks, along x or z, at which a section of this level can begin. */
    static int nearest(int level, double unit, double base) {
        return (int) Math.floor(unit * Math.pow(base, level) / Math.sqrt(2)) - (32 << level);
    }

    @Override public int nearest() {
        var quality = Config.Client.Advanced.Graphics.Quality.horizontalQuality.get();
        return nearest(level, 16.0 * quality.distanceUnitInBlocks, quality.quadraticBase);
    }

    @Override public void clear() {
        if (active == null) return;
        active = null;
        ticket++;
        if (pending != null) pending.cancel(false);
        pending = null;
        ready.clear();
    }

    /** Reads the cells of {@code bounds}, in cell sections, from here on. */
    @Override public void request(ClientLevel client, CoarseScene.Bounds bounds) {
        var before = active;
        if (before != null && before.client == client && before.worldMin == bounds.y()
            && before.worldMax == bounds.y() + bounds.height()) {
            before.window = bounds;
            return;
        }
        var world = DhCoarseArchive.findLevel(client);
        if (world == null) { clear(); return; }
        var read = begin(client, bounds, (x, z, min, max) -> DhCoarseArchive.readLevel(world, level, x, z, min, max));
        pending = WORKER.scheduleWithFixedDelay(read::step, 0, 40, TimeUnit.MILLISECONDS);
    }

    Read begin(ClientLevel client, CoarseScene.Bounds bounds, Sections sections) {
        clear();
        var read = new Read(ticket, client, sections, bounds);
        active = read;
        return read;
    }

    @Override public Chunk poll() {
        Chunk chunk;
        while ((chunk = ready.poll()) != null && chunk.ticket() != ticket) { }
        return chunk;
    }

    final class Read {
        final long ticket;
        final ClientLevel client;
        final Sections sections;
        final int worldMin, worldMax;
        volatile CoarseScene.Bounds window;
        // Worker only: the window the order was made for, sections still to read nearest first, and read ones.
        CoarseScene.Bounds applied;
        List<Section> order = List.of();
        final HashSet<Section> read = new HashSet<>();
        int first, nextBackground;
        long backgroundDue;
        boolean reportedFailure;
        int refused;

        private Read(long ticket, ClientLevel client, Sections sections, CoarseScene.Bounds window) {
            this.ticket = ticket; this.client = client; this.sections = sections; this.window = window;
            worldMin = window.y(); worldMax = window.y() + window.height();
        }

        private static boolean covers(CoarseScene.Bounds bounds, int x, int z) {
            return bounds != null && x >= bounds.x() && x < bounds.x() + bounds.width()
                && z >= bounds.z() && z < bounds.z() + bounds.depth();
        }

        /** Sections holding a column that entered the window are read again; the ones that left are forgotten. */
        private void move(CoarseScene.Bounds next) {
            var sections = new ArrayList<Section>();
            for (int sz = Math.floorDiv(next.z(), 4); sz <= Math.floorDiv(next.z() + next.depth() - 1, 4); sz++)
                for (int sx = Math.floorDiv(next.x(), 4); sx <= Math.floorDiv(next.x() + next.width() - 1, 4); sx++) {
                    var section = new Section(sx, sz);
                    boolean entered = false;
                    for (int c = 0; c < 16 && !entered; c++) {
                        int x = sx * 4 + (c & 3), z = sz * 4 + (c >> 2);
                        entered = covers(next, x, z) && !covers(applied, x, z);
                    }
                    if (entered) read.remove(section);
                    sections.add(section);
                }
            int centerX = next.x() * 2 + next.width(), centerZ = next.z() * 2 + next.depth();
            sections.sort(Comparator.comparingInt(at -> Math.max(Math.abs(at.x * 8 + 4 - centerX), Math.abs(at.z * 8 + 4 - centerZ))));
            read.retainAll(sections);
            order = List.copyOf(sections);
            applied = next;
            first = nextBackground = 0;
        }

        void step() {
            if (active != this) return;
            try {
                var next = window;
                if (next != applied) move(next);
                long start = System.nanoTime();
                while (first < order.size()) {
                    // Refused and failed reads keep their place for a later pass.
                    var section = order.get(first++);
                    if (read.contains(section)) continue;
                    if (!readSection(section)) return;
                    if (System.nanoTime() - start > STEP_NS) return;
                }
                first = 0;
                if (order.isEmpty() || start - backgroundDue < 0) return;
                backgroundDue = start + BACKGROUND_INTERVAL;
                var section = order.get(nextBackground);
                nextBackground = (nextBackground + 1) % order.size();
                if (read.contains(section)) readSection(section);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                if (!reportedFailure) {
                    LanternClient.LOGGER.warn("Distant Horizons cell read failed at level {}; keeping its own light there",
                        level, failure);
                    reportedFailure = true;
                }
            }
        }

        /** @return false when Distant Horizons refused. Retry on the next pass. */
        private boolean readSection(Section section) throws Exception {
            var chunks = sections.read(section.x, section.z, worldMin, worldMax);
            if (active != this) return false;
            if (chunks == null) {
                if (LIVE != null) LIVE.mark(Kind.REFUSED, level, section.x * 4, worldMin, section.z * 4, 4);
                refused++;
                return false;
            }
            read.add(section);
            var bounds = applied;
            for (int c = 0; c < 16; c++) {
                int x = section.x * 4 + (c & 3), z = section.z * 4 + (c >> 2);
                if (!covers(bounds, x, z)) continue;
                var decoded = chunks[c];
                // An empty read clears what the column held.
                int first = decoded.sections().isEmpty() ? worldMin : decoded.first();
                int last = decoded.sections().isEmpty() ? worldMax : first + decoded.sections().size();
                ready.add(new Chunk(ticket, x, z, first, last, 0, decoded.sections()));
            }
            return true;
        }
    }
}
