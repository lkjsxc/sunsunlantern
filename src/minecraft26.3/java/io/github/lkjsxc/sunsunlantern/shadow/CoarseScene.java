package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions;
import io.github.lkjsxc.sunsunlantern.core.OpenAirSections;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.far.DistantHorizonsSupport;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

/** Incremental original-voxel capture over render distance and its resident margin.
 * Published columns and sections are immutable. This never changes the near scene. */
final class CoarseScene {
    private static final long CAPTURE_NS = 500_000;
    private static final int RAY_ONLY_MARGIN = DistantHorizonsSupport.available() ? 0 : 1;
    private static final int[] AIR = new int[4096], OPEN_TOPS = new int[256];
    private static final ShadowVolume.TransportSection OPEN;
    static {
        Arrays.fill(OPEN_TOPS, Integer.MIN_VALUE);
        OPEN = new ShadowVolume.TransportSection(AIR, OPEN_TOPS, List.of());
    }
    record Image(ShadowVolume.TransportSection data, boolean receivers, boolean archived) {
        Image(ShadowVolume.TransportSection data, boolean receivers) { this(data, receivers, false); }
    }
    private record Column(Image[] images, int[] tops) {}
    private static final Image OPEN_IMAGE = new Image(OPEN, false);
    private static final Image REVOKED_IMAGE;
    static {
        int[] cells = new int[4096], tops = new int[256];
        Arrays.fill(cells, VoxelTransport.UNKNOWN); Arrays.fill(tops, Integer.MAX_VALUE);
        REVOKED_IMAGE = new Image(new ShadowVolume.TransportSection(cells, tops, List.of()), false);
    }
    record Bounds(int x, int y, int z, int width, int height, int depth, int support, int archiveMargin) {
        Bounds(int x, int y, int z, int width, int height, int depth) {
            this(x, y, z, width, height, depth, 0);
        }
        Bounds(int x, int y, int z, int width, int height, int depth, int support) {
            this(x, y, z, width, height, depth, support, 0);
        }
        int sections() { return width * height * depth; }
        int receiverWidth() { return width - 2 * support; }
        int receiverDepth() { return depth - 2 * support; }
        boolean receiverColumn(int sx, int sz) {
            return containsColumn(sx, sz, support);
        }
        boolean containsColumn(int sx, int sz, int margin) {
            return sx >= x + margin && sx < x + width - margin
                && sz >= z + margin && sz < z + depth - margin;
        }
        CoarseField.Bounds blocks() {
            return new CoarseField.Bounds((x + support) << 4, y << 4, (z + support) << 4,
                receiverWidth() << 4, height << 4, receiverDepth() << 4);
        }
    }
    record Stats(long captureNs, int capturedSections, int sharedSections, int knownSections,
                 int receiverSections, int requestedSections, long geometryRevision, long sourceRevision,
                 long revocationRevision) {}

    private ClientLevel world;
    private Bounds bounds;
    private Column[] columns;
    private ChunkAccess[] chunks;
    private long[] unloadedAt;
    private final BitSet dirty = new BitSet();
    private final DhCoarseArchive archive = DistantHorizonsSupport.available()
        && Boolean.parseBoolean(System.getProperty("sunsunlantern.dhArchive", "true")) ? new DhCoarseArchive() : null;
    private final Map<Integer, int[]> uniformCells = new HashMap<>();
    private int[] order = new int[0];
    private int scan, known, receivers;
    private Capture capture;
    private long generation, geometryRevision, sourceRevision, revocationRevision, receiverMaskRevision, revision;
    private boolean changed;
    private DirtyRegions revocations = DirtyRegions.empty();
    private Snapshot snapshot;
    private Stats stats = new Stats(0, 0, 0, 0, 0, 0, 0, 0, 0);

    Snapshot snapshot() { return snapshot; }
    Stats stats() { return stats; }
    boolean hasRevocations() { return !revocations.isEmpty(); }
    DirtyRegions takeRevocations() {
        var result = revocations; revocations = DirtyRegions.empty(); return result;
    }

    void clear() {
        if (archive != null) archive.clear();
        world = null; bounds = null; columns = null; chunks = null; unloadedAt = null;
        dirty.clear(); uniformCells.clear(); capture = null; snapshot = null;
        revocations = DirtyRegions.empty();
        order = new int[0]; scan = known = receivers = 0;
        generation++; geometryRevision++; sourceRevision++; revocationRevision++; revision++; changed = true;
    }

    Snapshot update(ClientLevel level, ShadowVolume near, BlockPos camera, int renderDistance,
                    List<HeldLight> held, Snapshot... retained) {
        long start = System.nanoTime();
        if (world != level) { clear(); world = level; }
        // DH can draw receiver faces outside normal render distance. Reuse the
        // resident margin for them as well as for rays, with no extra chunk loads.
        boolean readArchive = archive != null && DhCoarseArchive.renderingEnabled();
        if (!readArchive && archive != null && archive.clear()) discardArchivedOutside(null);
        int archiveMargin = readArchive ? 1 : 0;
        int radius = Math.max(1, renderDistance) + 1 + archiveMargin, minY = level.getMinSectionY();
        Bounds next = new Bounds((camera.getX() >> 4) - radius, minY, (camera.getZ() >> 4) - radius,
            2 * radius + 1, level.getMaxSectionY() - minY + 1, 2 * radius + 1, RAY_ONLY_MARGIN, archiveMargin);
        if (!next.equals(bounds)) move(next, camera.getY() >> 4);
        near.sealTransportEdits();
        // Residency is not geometry. Keep immutable coverage across unloads and
        // compare a newly resident column against it before revoking any light.
        for (int i = 0; i < columns.length; i++) {
            var chunk = level.getChunkSource().getChunk(bounds.x + i % bounds.width,
                bounds.z + i / bounds.width, ChunkStatus.FULL, false);
            if (chunk != chunks[i]) {
                refreshColumn(i, chunk == null);
                chunks[i] = chunk;
            }
        }
        int copied = 0, shared = 0;
        // Mandatory metadata checks cannot starve capture progress. Stats include
        // both costs, and block copying yields every 64 voxels.
        long deadline = System.nanoTime() + CAPTURE_NS;
        if (readArchive) {
            if (archive.request(level, bounds, camera.getY())) discardArchivedOutside(archive.window());
            while (System.nanoTime() < deadline) {
                var distant = archive.poll();
                if (distant == null) break;
                int column = column(distant.x(), distant.z());
                if (column < 0 || chunks[column] != null) continue;
                var sections = distant.sections();
                for (int sy = distant.firstSection(); sy < distant.lastSection(); sy++) {
                    var prior = columns[column].images[sy - bounds.y];
                    var section = sections.isEmpty() ? null : sections.get(sy - distant.firstSection());
                    // An unloaded client snapshot remains authoritative until the
                    // archive can supply a native result from a later DH edit.
                    if (prior != null && !prior.archived && (section == null || unloadedAt[column] == 0
                        || distant.editTime() - unloadedAt[column] <= 0)) continue;
                    set(column, sy, section == null ? null : new Image(section.data, section.receivers, true), retained);
                    copied++;
                }
            }
        }
        while (System.nanoTime() < deadline) {
            if (capture != null) {
                if (!capture.advance(level, deadline)) break;
                set(capture.column, capture.sy, capture.finish(uniformCells), retained);
                capture = null; copied++;
                continue;
            }
            int slot = nextDirty();
            if (slot < 0) break;
            dirty.clear(slot);
            int dy = slot / columns.length, column = slot % columns.length;
            int sx = bounds.x + column % bounds.width, sy = bounds.y + dy, sz = bounds.z + column / bounds.width;
            var chunk = chunks[column];
            if (chunk == null) continue;
            var borrowed = near.sharedTransport(level, sx, sy, sz);
            if (borrowed != null) {
                boolean hasReceiver = false;
                for (int cell : borrowed.cells()) if (receiver(cell)) { hasReceiver = true; break; }
                set(column, sy, new Image(borrowed, hasReceiver), retained);
                shared++;
                continue;
            }
            int[] tops = columns[column].tops;
            if (tops == null) {
                tops = readTops(chunk);
                columns[column] = new Column(columns[column].images, tops);
            }
            var section = chunk.getSection(sy - level.getMinSectionY());
            if (section.hasOnlyAir()) {
                set(column, sy, airSection(sy, tops), retained);
                copied++;
            } else capture = new Capture(column, sx, sy, sz, section, tops);
        }
        publish();
        List<HeldLight> validHeld = held;
        if (!held.isEmpty()) {
            var valid = new ArrayList<HeldLight>(held.size());
            for (var light : held) if (snapshot.cell((int) Math.floor(light.x()), (int) Math.floor(light.y()),
                (int) Math.floor(light.z())) == VoxelTransport.AIR) valid.add(light);
            validHeld = List.copyOf(valid);
        }
        if (!snapshot.held.equals(validHeld)) {
            sourceRevision++;
            snapshot = new Snapshot(this, generation, ++revision, geometryRevision, sourceRevision, revocationRevision, receiverMaskRevision,
                bounds, snapshot.columns, List.copyOf(validHeld), known, receivers,
                snapshot.nearby != null ? snapshot.nearby : snapshot.prepared == null ? null : snapshot.prepared.nearby);
        }
        stats = new Stats(System.nanoTime() - start, copied, shared, known, receivers, bounds.sections(),
            geometryRevision, sourceRevision, revocationRevision);
        return snapshot;
    }

    Snapshot publish() {
        if (snapshot == null || changed) {
            var oldHeld = snapshot == null ? List.<HeldLight>of() : snapshot.held;
            snapshot = new Snapshot(this, generation, ++revision, geometryRevision, sourceRevision, revocationRevision, receiverMaskRevision,
                bounds, columns.clone(), oldHeld, known, receivers, null);
            changed = false;
        }
        return snapshot;
    }

    /** Every resident section in the inclusive range has been read.
     * Absent chunks stay unknown; rays stop there in every solve. */
    boolean capturedAround(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (bounds == null) return false;
        int y0 = Math.max(minY, bounds.y), y1 = Math.min(maxY, bounds.y + bounds.height - 1);
        for (int sz = Math.max(minZ, bounds.z); sz <= Math.min(maxZ, bounds.z + bounds.depth - 1); sz++)
            for (int sx = Math.max(minX, bounds.x); sx <= Math.min(maxX, bounds.x + bounds.width - 1); sx++) {
                int column = column(sx, sz);
                if (chunks[column] == null) continue;
                if (capture != null && capture.column == column && capture.sy >= y0 && capture.sy <= y1) return false;
                for (int y = y0; y <= y1; y++) if (dirty.get(index(column, y))) return false;
            }
        return true;
    }

    void chunkChanged(ClientLevel level, int sx, int sz, boolean unloaded) {
        if (level != world || bounds == null) return;
        int column = column(sx, sz);
        if (column >= 0) refreshColumn(column, unloaded);
    }

    private void refreshColumn(int column, boolean unloaded) {
        if (capture != null && capture.column == column) capture = null;
        for (int y = bounds.y; y < bounds.y + bounds.height; y++)
            dirty.set(index(column, y), !unloaded);
        if (unloaded) {
            if (unloadedAt[column] == 0) unloadedAt[column] = System.nanoTime();
        } else {
            // Recheck height metadata on reload even when the materials compare equal.
            unloadedAt[column] = 0;
            columns[column] = new Column(columns[column].images, null);
        }
        scan = 0;
    }

    /** Apply confirmed edits to immutable copies before the next draw. */
    void blockEdited(ClientLevel level, BlockPos pos, GiScene.Edit edit) {
        if (level != world || bounds == null) return;
        int column = column(pos.getX() >> 4, pos.getZ() >> 4);
        if (column < 0) {
            if (edit.geometry()) revocations.voxel(pos.getX(), pos.getY(), pos.getZ());
            if (edit.removedSource()) revocations.sourceVoxel(pos.getX(), pos.getY(), pos.getZ());
            if (edit.height()) revocations.blockColumn(pos.getX(), pos.getZ());
            return;
        }
        var chunk = level.getChunkSource().getChunk(pos.getX() >> 4, pos.getZ() >> 4, ChunkStatus.FULL, false);
        if (chunk == null) { invalidateColumn(column); return; }
        int top = edit.height() ? chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, pos.getX() & 15, pos.getZ() & 15) : 0;
        blockEdited(pos, edit, top);
    }

    /** The decoded edit and height are independent of chunk residency. */
    void blockEdited(BlockPos pos, GiScene.Edit edit, int top) {
        if (bounds == null) return;
        int column = column(pos.getX() >> 4, pos.getZ() >> 4);
        if (column < 0) return;
        int editedY = pos.getY() >> 4;
        var editedVoxel = DirtyRegions.empty();
        if (edit.geometry()) editedVoxel.voxel(pos.getX(), pos.getY(), pos.getZ());
        if (edit.removedSource()) editedVoxel.sourceVoxel(pos.getX(), pos.getY(), pos.getZ());
        // An older atlas can still have read this block after its capture
        // shifted out of the local sampled sections.
        revocations.addAll(editedVoxel);
        if (capture != null && capture.column == column && (edit.height() || capture.sy == editedY)) {
            dirty.set(index(column, capture.sy)); capture = null; scan = 0;
        }
        int at = (pos.getX() & 15) + 16 * (pos.getZ() & 15);
        int cellIndex = at + 256 * (pos.getY() & 15);
        int[] updatedTops = columns[column].tops;
        int editedLayer = editedY - bounds.y;
        if (edit.height() && updatedTops == null
            && (editedLayer < 0 || editedLayer >= bounds.height || columns[column].images[editedLayer] == null))
            revocations.blockColumn(pos.getX(), pos.getZ());
        if (edit.height() && updatedTops != null) {
            updatedTops = updatedTops.clone(); updatedTops[at] = top;
            columns[column] = new Column(columns[column].images, updatedTops); changed = true;
        }
        for (int sy = bounds.y; sy < bounds.y + bounds.height; sy++) {
            if (sy != editedY && !edit.height()) continue;
            var image = columns[column].images[sy - bounds.y];
            if (image == null) { dirty.set(index(column, sy)); scan = 0; continue; }
            var previous = image.data;
            int[] cells = previous.cells(), tops = previous.tops();
            List<Source> sources = previous.sources();
            if (sy == editedY) {
                if (cells[cellIndex] != edit.before() && cells[cellIndex] != edit.after()) {
                    set(column, sy, REVOKED_IMAGE); dirty.set(index(column, sy)); scan = 0; continue;
                }
                if (cells[cellIndex] != edit.after()) { cells = cells.clone(); cells[cellIndex] = edit.after(); }
                if (edit.source() != null || !sources.isEmpty()) {
                    var nextSources = new ArrayList<>(sources);
                    nextSources.removeIf(s -> s.x() == pos.getX() && s.y() == pos.getY() && s.z() == pos.getZ());
                    if (edit.source() != null) {
                        int offset = 0;
                        while (offset < nextSources.size() && sourceOrder(nextSources.get(offset)) < sourceOrder(edit.source())) offset++;
                        nextSources.add(offset, edit.source());
                    }
                    if (!nextSources.equals(sources)) sources = List.copyOf(nextSources);
                }
            }
            var changes = DirtyRegions.empty();
            if (sy == editedY) changes.addAll(editedVoxel);
            if (edit.height()) {
                int floor = (sy << 4) - 1;
                int oldTop = Math.clamp(tops[at], floor, floor + 16), newTop = Math.clamp(top, floor, floor + 16);
                if (oldTop != newTop) {
                    for (int y = Math.min(oldTop, newTop) + 1; y <= Math.max(oldTop, newTop); y++)
                        changes.skyVoxel(pos.getX(), y, pos.getZ());
                    tops = updatedTops == null ? tops.clone() : updatedTops;
                    tops[at] = top;
                }
            }
            if (cells != previous.cells() || tops != previous.tops() || sources != previous.sources()) {
                set(column, sy, new Image(new ShadowVolume.TransportSection(cells, tops, sources),
                    image.receivers || receiver(edit.after())), changes);
            }
        }
    }

    static Image airSection(int sy, int[] tops) {
        return OpenAirSections.entirelyAbove(sy, tops) ? OPEN_IMAGE
            : new Image(new ShadowVolume.TransportSection(AIR, tops, List.of()), false);
    }

    static boolean receiver(int cell) { return cell >= VoxelTransport.DIFFUSE || cell == VoxelTransport.INSET_TOP; }
    private static int sourceOrder(Source s) { return (s.z() & 15) * 256 + (s.x() & 15) * 16 + (s.y() & 15); }
    private static int[] readTops(ChunkAccess chunk) {
        var tops = new int[256];
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            tops[x + 16 * z] = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
        }
        return tops;
    }

    void move(Bounds next, int cameraY) {
        Column[] old = columns;
        ChunkAccess[] oldChunks = chunks;
        long[] oldUnloadedAt = unloadedAt;
        Bounds prior = bounds;
        if (capture != null) dirty.set(index(capture.column, capture.sy));
        BitSet pending = (BitSet) dirty.clone();
        var nextColumns = new Column[next.width * next.depth];
        var nextChunks = new ChunkAccess[nextColumns.length];
        var nextUnloadedAt = new long[nextColumns.length];
        dirty.clear();
        for (int i = 0; i < nextColumns.length; i++) {
            int x = next.x + i % next.width, z = next.z + i / next.width;
            int from = prior == null ? -1 : column(x, z);
            if (from >= 0 && prior.y == next.y && prior.height == next.height) {
                nextColumns[i] = old[from]; nextChunks[i] = oldChunks[from];
                nextUnloadedAt[i] = oldUnloadedAt[from];
                for (int y = 0; y < next.height; y++)
                    if (pending.get(from + old.length * y)) dirty.set(i + nextColumns.length * y);
            } else nextColumns[i] = new Column(new Image[next.height], null);
        }
        bounds = next; columns = nextColumns; chunks = nextChunks; unloadedAt = nextUnloadedAt; capture = null;
        known = receivers = 0;
        for (int i = 0; i < columns.length; i++) for (int y = 0; y < bounds.height; y++) {
            var image = columns[i].images[y];
            if (image == null || image.data == REVOKED_IMAGE.data) dirty.set(i + columns.length * y);
            if (image != null) {
                known++;
                if (image.receivers && receiverColumn(i)) receivers++;
            }
        }
        // Counting sort avoids boxing section coordinates on each chunk crossing.
        int max = Math.max(bounds.width, Math.max(Math.abs(cameraY - bounds.y),
            Math.abs(bounds.y + bounds.height - 1 - cameraY)) * 3);
        int[] counts = new int[max + 1];
        for (int i = 0; i < bounds.sections(); i++) counts[distance(i, cameraY)]++;
        int sum = 0;
        for (int i = 0; i < counts.length; i++) { int n = counts[i]; counts[i] = sum; sum += n; }
        order = new int[bounds.sections()];
        for (int i = 0; i < order.length; i++) order[counts[distance(i, cameraY)]++] = i;
        scan = 0; geometryRevision++; receiverMaskRevision++; revision++; changed = true;
    }
    private int distance(int slot, int cameraY) {
        int x = slot % bounds.width, z = slot / bounds.width % bounds.depth;
        int y = slot / columns.length + bounds.y;
        int horizontal = Math.max(Math.abs(x - bounds.width / 2), Math.abs(z - bounds.depth / 2));
        int vertical = y - cameraY;
        // Nearest first, as tiles are solved; a tile waits for every section its rays
        // can read. Sections far above or below the eye wait for the visible horizon.
        return Math.max(horizontal, Math.abs(vertical) * (vertical >= -CoarseTiles.SUN && vertical <= 2 * CoarseTiles.SUN ? 1 : 3));
    }
    private int nextDirty() {
        if (dirty.isEmpty()) return -1;
        while (scan < order.length) { int at = order[scan++]; if (dirty.get(at)) return at; }
        scan = 0;
        return -1;
    }
    private int column(int sx, int sz) {
        int x = sx - bounds.x, z = sz - bounds.z;
        return x < 0 || z < 0 || x >= bounds.width || z >= bounds.depth ? -1 : x + bounds.width * z;
    }
    private int index(int column, int sy) { return column + columns.length * (sy - bounds.y); }
    private boolean receiverColumn(int column) {
        return bounds.receiverColumn(bounds.x + column % bounds.width, bounds.z + column / bounds.width);
    }
    void discardArchivedOutside(DhCoarseArchive.Window window) {
        // The active receiver mask will drop evicted sections. Their absence
        // from a moved read window is not evidence that any blocks changed.
        var edits = window == null ? null : DirtyRegions.empty();
        for (int column = 0; column < columns.length; column++) {
            int x = bounds.x + column % bounds.width, z = bounds.z + column / bounds.width;
            for (int sy = bounds.y; sy < bounds.y + bounds.height; sy++) {
                var image = columns[column].images[sy - bounds.y];
                if (image != null && image.archived && (window == null || !window.covers(x, sy, z)))
                    set(column, sy, null, edits);
            }
        }
    }
    private void invalidateColumn(int column) {
        if (capture != null && capture.column == column) capture = null;
        for (int y = bounds.y; y < bounds.y + bounds.height; y++) {
            if (columns[column].images[y - bounds.y] != null) set(column, y, REVOKED_IMAGE);
            dirty.set(index(column, y));
        }
        if (columns[column].tops != null) { columns[column] = new Column(columns[column].images, null); changed = true; }
        scan = 0;
    }
    void set(int column, int sy, Image next, Snapshot... retained) {
        set(column, sy, next, null, retained);
    }

    private void set(int column, int sy, Image next, DirtyRegions precise, Snapshot... retained) {
        int y = sy - bounds.y;
        Image before = columns[column].images[y];
        if (before == next) return;
        if (before != null && next != null) {
            var data = reuseGeometry(sy, next, before);
            next = new Image(data, next.receivers, next.archived);
            if (data == before.data && next.receivers == before.receivers) {
                if (before.archived != next.archived) {
                    var images = columns[column].images.clone(); images[y] = next;
                    columns[column] = new Column(images, columns[column].tops);
                    if (receiverColumn(column)) receiverMaskRevision++;
                    changed = true;
                }
                return;
            }
        }
        boolean visible = receiverColumn(column);
        if (before != null) { known--; if (before.receivers && visible) receivers--; }
        if (next != null) { known++; if (next.receivers && visible) receivers++; }
        boolean geometry = before == null || next == null || before.data.cells() != next.data.cells()
            || before.data.tops() != next.data.tops();
        boolean sources = before == null ? next != null && !next.data.sources().isEmpty()
            : next == null ? !before.data.sources().isEmpty() : !before.data.sources().equals(next.data.sources());
        noteRevocation(bounds.x + column % bounds.width, sy, bounds.z + column / bounds.width,
            before, next, precise, retained);
        var images = columns[column].images.clone(); images[y] = next;
        columns[column] = new Column(images, columns[column].tops);
        if (geometry) geometryRevision++;
        if (sources) sourceRevision++;
        if (visible && (((before == null) != (next == null))
            || (before != null && before.archived) || (next != null && next.archived))) receiverMaskRevision++;
        revision++; changed = true;
    }

    private void noteRevocation(int sx, int sy, int sz, Image before, Image next,
                                DirtyRegions precise, Snapshot[] retained) {
        boolean revoked = false;
        if (precise != null) {
            if (before != null && !precise.isEmpty()) {
                revocations.addAll(precise);
                revoked = true;
            }
        } else if (before != null) {
            revoked = revokeSectionChange(sx, sy, sz, before, next);
        } else if (next != null) {
            // Discovery extends the next solve without retiring the pinned one.
            // A recenter can drop local capture while an older solve still knows
            // this coordinate, so compare its evidence when the section returns.
            for (var snapshot : retained) {
                if (snapshot == null) continue;
                var prior = snapshot.section(sx, sy, sz);
                if (prior == null || prior.data == REVOKED_IMAGE.data) continue;
                var compared = new Image(reuseGeometry(sy, next, prior), next.receivers, next.archived);
                revoked |= revokeSectionChange(sx, sy, sz, prior, compared);
                if (compared.data.tops() != prior.data.tops()) break;
            }
        }
        if (revoked) revocationRevision++;
    }

    private boolean revokeSectionChange(int sx, int sy, int sz, Image before, Image next) {
        if (next != null && before.receivers == next.receivers) {
            if (before.data == next.data) return false;
            if ((before.archived || next.archived) && sameTransportGeometry(before.data, next.data)) {
                // The archive supplies whole sections even for source-only edits.
                // Remove the captured emitters while retaining the old sky and terrain light.
                boolean removed = false;
                for (var source : before.data.sources()) {
                    if (next.data.sources().contains(source)) continue;
                    revocations.sourceVoxel(source.x(), source.y(), source.z());
                    removed = true;
                }
                return removed;
            }
        }
        revocations.section(sx, sy, sz);
        if (next == null || before.data.tops() != next.data.tops()) revocations.column(sx, sz);
        return true;
    }

    private static boolean sameTransportGeometry(ShadowVolume.TransportSection first, ShadowVolume.TransportSection second) {
        return first.cells() == second.cells() && first.tops() == second.tops() && (first == OPEN) == (second == OPEN);
    }

    private static ShadowVolume.TransportSection reuseGeometry(int sy, Image next, Image before) {
        var previous = before.data;
        boolean archived = next.archived || before.archived;
        if (archived && (next.data == OPEN) != (previous == OPEN)) return next.data;
        var data = next.data.reuseGeometry(previous);
        if (!archived || sameTransportGeometry(data, previous) || !Arrays.equals(data.cells(), previous.cells())) return data;

        // DH only decodes heights within and above its vertical window. The
        // resident heightmap may locate a surface far below an archived one.
        // A section's openSky queries cannot distinguish either height there.
        int floor = (sy << 4) - 1, ceiling = floor + 16;
        var tops = data.tops();
        var oldTops = previous.tops();
        for (int i = 0; i < tops.length; i++) {
            if (Math.clamp(tops[i], floor, ceiling) != Math.clamp(oldTops[i], floor, ceiling)) return data;
        }
        return data.sources().equals(previous.sources()) ? previous
            : new ShadowVolume.TransportSection(previous.cells(), oldTops, data.sources());
    }

    /** Partial captures stay private until all 4096 voxels have been read. */
    private static final class Capture {
        final int column, sx, sy, sz;
        final LevelChunkSection section;
        final int[] tops, cells = new int[4096];
        final ArrayList<Source> sources = new ArrayList<>();
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int cursor, first;
        boolean uniform = true, receivers;
        Capture(int column, int sx, int sy, int sz, LevelChunkSection section, int[] tops) {
            this.column = column; this.sx = sx; this.sy = sy; this.sz = sz; this.section = section; this.tops = tops;
        }
        boolean advance(ClientLevel level, long deadline) {
            while (cursor < 4096) {
                if ((cursor & 63) == 0 && System.nanoTime() >= deadline) return false;
                int y = cursor & 15, x = cursor >> 4 & 15, z = cursor >> 8;
                var state = section.getBlockState(x, y, z);
                pos.set((sx << 4) + x, (sy << 4) + y, (sz << 4) + z);
                int cell = ShadowVolume.transportMaterial(state, level, pos);
                cells[x + 16 * (z + 16 * y)] = cell;
                if (cursor == 0) first = cell; else if (cell != first) uniform = false;
                receivers |= receiver(cell);
                int emission = state.getLightEmission();
                if (emission > 0) sources.add(TorchSources.from(state, pos.getX(), pos.getY(), pos.getZ(), emission));
                cursor++;
            }
            return true;
        }
        Image finish(Map<Integer, int[]> shared) {
            int[] data = cells;
            if (uniform) {
                if (first == VoxelTransport.AIR) data = AIR;
                else if (shared.containsKey(first)) data = shared.get(first);
                else if (shared.size() < 64) shared.put(first, data);
            }
            return new Image(new ShadowVolume.TransportSection(data, tops, List.copyOf(sources)), receivers);
        }
    }

    static final class Snapshot implements CoarseField.RegionalScene {
        private final CoarseScene owner;
        private final long generation, revision, geometryRevision, sourceRevision, revocationRevision, receiverMaskRevision;
        private final Bounds sectionBounds;
        private final Column[] columns;
        private final List<HeldLight> held;
        private final int known, receivers;
        private final Map<Integer, List<Emitter>> nearby;
        private volatile List<CoarseField.Bounds> regions;
        private volatile Snapshot prepared;
        private volatile long measuredBytes = -1;
        private Snapshot(CoarseScene owner, long generation, long revision, long geometryRevision, long sourceRevision,
                         long revocationRevision, long receiverMaskRevision, Bounds bounds, Column[] columns, List<HeldLight> held,
                         int known, int receivers, Map<Integer, List<Emitter>> nearby) {
            this.owner = owner; this.generation = generation; this.revision = revision;
            this.geometryRevision = geometryRevision; this.sourceRevision = sourceRevision;
            this.revocationRevision = revocationRevision; this.receiverMaskRevision = receiverMaskRevision;
            this.sectionBounds = bounds;
            this.columns = columns; this.held = held; this.known = known; this.receivers = receivers; this.nearby = nearby;
        }
        CoarseField.Bounds bounds() { return sectionBounds.blocks(); }
        int sectionX() { return sectionBounds.x + sectionBounds.support; }
        int sectionY() { return sectionBounds.y; }
        int sectionZ() { return sectionBounds.z + sectionBounds.support; }
        int sectionWidth() { return sectionBounds.receiverWidth(); }
        int sectionHeight() { return sectionBounds.height; }
        int sectionDepth() { return sectionBounds.receiverDepth(); }
        long revision() { return revision; }
        long geometryRevision() { return geometryRevision; }
        long sourceRevision() { return sourceRevision; }
        long revocationRevision() { return revocationRevision; }
        int knownSections() { return known; }
        int receiverSections() { return receivers; }
        boolean sameGeometry(Snapshot other) {
            return other != null && owner == other.owner && generation == other.generation
                && geometryRevision == other.geometryRevision;
        }
        boolean sameReceiverMask(Snapshot other) {
            return other != null && owner == other.owner && generation == other.generation
                && receiverMaskRevision == other.receiverMaskRevision;
        }

        boolean losesRetainedReceivers(Snapshot retained, Snapshot replacement) {
            if (sectionBounds.archiveMargin == 0 || sameReceiverMask(replacement)
                || retained.revocationRevision != revocationRevision) return false;
            for (var region : retained.receiverRegions()) {
                int x = region.x() >> 4, y = region.y() >> 4, z = region.z() >> 4;
                if (hasReceivers(x, y, z) && !replacement.hasReceivers(x, y, z)) return true;
            }
            return false;
        }

        private boolean hasReceivers(int x, int y, int z) {
            if (!sectionBounds.receiverColumn(x, z)) return false;
            var image = section(x, y, z);
            return image != null && image.receivers;
        }

        Snapshot prepare() {
            if (nearby != null) return this;
            if (prepared != null) return prepared;
            var b = sectionBounds;
            var result = prepare(b.x, b.y, b.z, b.x + b.width - 1, b.y + b.height - 1, b.z + b.depth - 1);
            prepared = result;
            return result;
        }

        /** As {@link #prepare()}, for a solve whose receivers lie in an inclusive range of
         * sections. A tile reads the lights around it, not those of the whole domain. */
        Snapshot prepare(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            if (nearby != null) return this;
            if (prepared != null) return prepared;
            Bounds bounds = sectionBounds;
            int x0 = Math.max(0, minX - bounds.x), y0 = Math.max(0, minY - bounds.y), z0 = Math.max(0, minZ - bounds.z);
            int x1 = Math.min(bounds.width - 1, maxX - bounds.x), y1 = Math.min(bounds.height - 1, maxY - bounds.y);
            int z1 = Math.min(bounds.depth - 1, maxZ - bounds.z);
            var lists = new HashMap<Integer, ArrayList<Emitter>>();
            // Traversal and source expansion match GiScene's source order.
            for (int y = Math.max(0, y0 - 1); y <= Math.min(bounds.height - 1, y1 + 1); y++)
                for (int z = Math.max(0, z0 - 1); z <= Math.min(bounds.depth - 1, z1 + 1); z++)
                    for (int x = Math.max(0, x0 - 1); x <= Math.min(bounds.width - 1, x1 + 1); x++) {
                var image = columns[x + bounds.width * z].images[y];
                if (image == null || image.data.sources().isEmpty()) continue;
                var expanded = new ArrayList<Emitter>();
                for (var source : image.data.sources()) add(expanded, source);
                for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                    int tx = x + dx, ty = y + dy, tz = z + dz;
                    if (tx < x0 || ty < y0 || tz < z0 || tx > x1 || ty > y1 || tz > z1) continue;
                    int at = tx + bounds.width * (tz + bounds.depth * ty);
                    lists.computeIfAbsent(at, ignored -> new ArrayList<>()).addAll(expanded);
                }
            }
            var frozen = new HashMap<Integer, List<Emitter>>();
            lists.forEach((key, value) -> frozen.put(key, List.copyOf(value)));
            var result = new Snapshot(owner, generation, revision, geometryRevision, sourceRevision, revocationRevision, receiverMaskRevision,
                bounds, columns, held, known, receivers, Map.copyOf(frozen));
            result.regions = regions;
            return result;
        }

        private Image section(int sx, int sy, int sz) {
            var b = sectionBounds;
            int x = sx - b.x, y = sy - b.y, z = sz - b.z;
            return x < 0 || y < 0 || z < 0 || x >= b.width || y >= b.height || z >= b.depth
                ? null : columns[x + b.width * z].images[y];
        }
        /** Whether a solve from {@code other} still holds here: every section of the
         * range that this capture has is the one it read. A section this capture
         * no longer addresses has left the domain and changes nothing. */
        boolean unchangedSince(Snapshot other, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            if (other == this) return true;
            if (other == null) return false;
            for (int sz = minZ; sz <= maxZ; sz++) for (int sx = minX; sx <= maxX; sx++)
                for (int sy = minY; sy <= maxY; sy++) {
                    var a = section(sx, sy, sz);
                    if (a == null) continue;
                    var b = other.section(sx, sy, sz);
                    if (a != b && (b == null || a.data != b.data || a.receivers != b.receivers)) return false;
                }
            return true;
        }
        boolean hasReceivers(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            for (int sz = minZ; sz <= maxZ; sz++) for (int sx = minX; sx <= maxX; sx++)
                for (int sy = minY; sy <= maxY; sy++) if (hasReceivers(sx, sy, sz)) return true;
            return false;
        }
        boolean knownSection(int sx, int sy, int sz) {
            return sectionBounds.receiverColumn(sx, sz) && section(sx, sy, sz) != null;
        }

        void writeKnown(byte[] target, Snapshot current, Snapshot previous) {
            var b = sectionBounds;
            int width = b.receiverWidth(), depth = b.receiverDepth();
            if (target.length != width * b.height * depth) throw new IllegalArgumentException("wrong section mask size");
            for (int y = 0; y < b.height; y++) for (int z = 0; z < depth; z++) for (int x = 0; x < width; x++) {
                int column = x + b.support + b.width * (z + b.support);
                var image = columns[column].images[y];
                int sx = b.x + b.support + x, sy = b.y + y, sz = b.z + b.support + z;
                // Keep the mesh lighting until an atlas has solved this archive geometry.
                boolean covered = image != null && (!image.archived || containsGeometry(current, sx, sy, sz, image)
                    || containsGeometry(previous, sx, sy, sz, image));
                target[x + width * (z + depth * y)] = (byte) (covered ? 1 : 0);
            }
        }
        private static boolean containsGeometry(Snapshot snapshot, int sx, int sy, int sz, Image image) {
            if (snapshot == null) return false;
            var captured = snapshot.section(sx, sy, sz);
            return captured != null && captured.receivers == image.receivers && sameTransportGeometry(captured.data, image.data);
        }
        @Override public List<CoarseField.Bounds> receiverRegions() {
            var result = regions;
            if (result == null) {
                var b = sectionBounds;
                var found = new ArrayList<CoarseField.Bounds>(receivers);
                for (int y = 0; y < b.height; y++) for (int z = b.support; z < b.depth - b.support; z++)
                    for (int x = b.support; x < b.width - b.support; x++) {
                    var image = columns[x + b.width * z].images[y];
                    if (image != null && image.receivers) found.add(new CoarseField.Bounds(
                        (b.x + x) << 4, (b.y + y) << 4, (b.z + z) << 4, 16, 16, 16));
                }
                regions = result = List.copyOf(found);
            }
            return result;
        }
        @Override public int cell(int x, int y, int z) {
            int sx = x >> 4, sz = z >> 4;
            var image = section(sx, y >> 4, sz);
            if (image == null) return VoxelTransport.UNKNOWN;
            return image.data.cells()[(x & 15) + 16 * ((z & 15) + 16 * (y & 15))];
        }
        @Override public boolean openSky(int x, int y, int z) {
            var image = section(x >> 4, y >> 4, z >> 4);
            return image != null && y > image.data.tops()[(x & 15) + 16 * (z & 15)];
        }
        @Override public boolean openSkyEdge(int x, int y, int z, int nextX, int nextZ) {
            int sx = x >> 4, sz = z >> 4;
            var image = section(sx, y >> 4, sz);
            if (image == null || image.data != OPEN) return false;
            var b = sectionBounds;
            int tx = nextX >> 4, tz = nextZ >> 4;
            if (!b.containsColumn(tx, tz, 0)) return true;
            // The ray only calls this on missing voxels. An unfinished archive
            // ring must preserve the certified edge of the client capture.
            return b.archiveMargin != 0 && !image.archived && section(tx, y >> 4, tz) == null
                && b.containsColumn(sx, sz, b.archiveMargin) && !b.containsColumn(tx, tz, b.archiveMargin);
        }
        @Override public int emission(int x, int y, int z) {
            var image = section(x >> 4, y >> 4, z >> 4);
            if (image != null) for (var source : image.data.sources()) {
                if (source.x() == x && source.y() == y && source.z() == z) return source.emission() | source.palette() << 4;
            }
            return 0;
        }
        @Override public List<HeldLight> heldLights() { return held; }

        @Override public List<Emitter> emitters(int x, int y, int z) {
            if (nearby == null) throw new IllegalStateException("prepare coarse snapshot before solving");
            var b = sectionBounds;
            int dx = (x >> 4) - b.x, dy = (y >> 4) - b.y, dz = (z >> 4) - b.z;
            if (dx < 0 || dy < 0 || dz < 0 || dx >= b.width || dy >= b.height || dz >= b.depth) return List.of();
            return nearby.getOrDefault(dx + b.width * (dz + b.depth * dy), List.of());
        }
        private void add(List<Emitter> emitters, Source source) {
            double x = source.x() + source.offsetX() / 256.0, y = source.y() + source.offsetY() / 256.0;
            double z = source.z() + source.offsetZ() / 256.0;
            float power = 2.2f * source.emission() / 15.0f;
            float red = power * VoxelTransport.emitterTint(source.palette(), 0);
            float green = power * VoxelTransport.emitterTint(source.palette(), 1), blue = power * VoxelTransport.emitterTint(source.palette(), 2);
            if (!source.solid()) {
                emitters.add(new Emitter(x, y, z, red, green, blue, source.x(), source.y(), source.z()));
                return;
            }
            for (int face = 0; face < 6; face++) {
                int dx = VoxelTransport.DX[face], dy = VoxelTransport.DY[face], dz = VoxelTransport.DZ[face];
                if (cell(source.x() + dx, source.y() + dy, source.z() + dz) == VoxelTransport.AIR) {
                    emitters.add(new Emitter(x + dx * .51, y + dy * .51, z + dz * .51, red / 6, green / 6, blue / 6,
                        source.x(), source.y(), source.z()));
                }
            }
        }
        /** Referenced bytes; deduplicates shared air, uniform voxels and heights.
         * Call outside frame/worker timing intervals. Shared near data is included. */
        long measuredBytes() {
            return measuredBytes >= 0 ? measuredBytes : prepared == null ? -1 : prepared.measuredBytes;
        }
        long bufferBytes() {
            if (measuredBytes >= 0) return measuredBytes;
            var arrays = new IdentityHashMap<int[], Boolean>();
            long bytes = 8L * columns.length;
            for (var column : columns) {
                bytes += 8L * column.images.length;
                if (column.tops != null) arrays.put(column.tops, Boolean.TRUE);
                for (var image : column.images) if (image != null) {
                    arrays.put(image.data.cells(), Boolean.TRUE); arrays.put(image.data.tops(), Boolean.TRUE);
                    bytes += 64L + 64L * image.data.sources().size();
                }
            }
            for (var array : arrays.keySet()) bytes += 4L * array.length;
            if (nearby != null) for (var list : nearby.values()) bytes += 32L + 8L * list.size();
            measuredBytes = bytes;
            return bytes;
        }
    }
}
