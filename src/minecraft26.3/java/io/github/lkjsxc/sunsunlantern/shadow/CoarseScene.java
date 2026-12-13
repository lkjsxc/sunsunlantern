package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.LIVE;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.CoarseField;
import io.github.lkjsxc.sunsunlantern.core.CoarseLinkCache;
import io.github.lkjsxc.sunsunlantern.core.OpenAirSections;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainProvider.Availability;
import io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.Kind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

/** Incremental original-voxel capture over render distance and its resident margin.
 * Published columns and sections are immutable. This never changes the near scene.
 *
 * <p>At a detail level past zero the capture holds the provider's merged cells,
 * 2^level blocks on a side, in cell units (see {@link #updateLevel}); the columns
 * the block-detail tiles already serve are left out of its receivers, tile by tile (see {@link Hole}). */
final class CoarseScene {
    /** A frame's time for reading sections, used only while some wait. At half a millisecond the read fell 5,000 to
     * 18,000 sections behind the chunks arriving at a render distance of 32 chunks, every frame at its deadline,
     * while the tiles around them waited with the workers idle: over a flight of 150 s the tiles that see the sky
     * showed no table for 17,000 tile-seconds, at this for 7,400 and 8,100, and at one millisecond for 9,800. */
    private static final long CAPTURE_NS = 1_500_000;
    private static final boolean TIMING = Boolean.getBoolean("sunsunlantern.giTiming");
    private static final int TILE = io.github.lkjsxc.sunsunlantern.core.CoarseTileDirectory.SECTIONS;
    private static final int[] AIR = new int[4096], OPEN_TOPS = new int[256];
    static final long LINK_BYTES = 8L << 20;
    // Only canonical OPEN can answer yes at a sky edge. Its nine horizontal answers
    // select one of these identities, independently of the size and history of the capture.
    private static final Object[] OPEN_TOKENS = new Object[1 << 9];
    private static final ShadowVolume.TransportSection OPEN;
    static {
        Arrays.setAll(OPEN_TOKENS, ignored -> new Object());
        Arrays.fill(OPEN_TOPS, Integer.MIN_VALUE);
        OPEN = new ShadowVolume.TransportSection(AIR, OPEN_TOPS, List.of());
    }
    // A cache entry can outlive this image. Its identity must never refer back to the data.
    private static final class LinkIdentity {
        private static final int KNOWN = 1, INCOMPLETE = 2;
        private volatile int state;

        Object token(ShadowVolume.TransportSection data) {
            // Check on first worker use, outside the capture budget. Concurrent checks of
            // the same immutable geometry always agree. Packed images need only a palette scan.
            if (state == 0) {
                boolean known = !data.anyCell(cell -> cell == VoxelTransport.UNKNOWN);
                for (int top : data.tops()) if (top == Integer.MAX_VALUE) known = false;
                state = known ? KNOWN : INCOMPLETE;
            }
            return state == KNOWN ? this : null;
        }
    }

    record Image(ShadowVolume.TransportSection data, boolean receivers, boolean archived, LinkIdentity identity)
            implements TerrainSection {
        @Override public int cell(int index) { return data.cell(index); }
        @Override public int top(int column) { return data.tops()[column]; }
        @Override public List<Source> sources() { return data.sources(); }

        Image(ShadowVolume.TransportSection data, boolean receivers) { this(data, receivers, false); }
        Image(ShadowVolume.TransportSection data, boolean receivers, boolean archived) {
            this(withHeights(data), receivers, archived, data == OPEN ? null : new LinkIdentity());
        }
        Image asArchived() { return new Image(data, receivers, true, identity); }

        // A missing height closes the cold query and prevents reuse. MIN_VALUE is valid:
        // the complete archive can report no motion-blocking surface in a column.
        private static ShadowVolume.TransportSection withHeights(ShadowVolume.TransportSection data) {
            int[] tops = data.tops();
            if (tops != null && tops.length == 256) return data;
            int[] complete = new int[256];
            Arrays.fill(complete, Integer.MAX_VALUE);
            if (tops != null && tops.length < 256) System.arraycopy(tops, 0, complete, 0, tops.length);
            return data.with(complete, data.sources());
        }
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
        // A ring at least a tile wide ends on whole tiles, so the tiles at its edge change when
        // the camera has crossed a tile and not at every chunk.
        private boolean tiled() { return archiveMargin >= TILE; }
        int receiverX() { return tiled() ? Math.floorDiv(x + TILE - 1, TILE) * TILE : x + support; }
        int receiverZ() { return tiled() ? Math.floorDiv(z + TILE - 1, TILE) * TILE : z + support; }
        int receiverWidth() { return (tiled() ? Math.floorDiv(x + width, TILE) * TILE : x + width - support) - receiverX(); }
        int receiverDepth() { return (tiled() ? Math.floorDiv(z + depth, TILE) * TILE : z + depth - support) - receiverZ(); }
        /** Blocks along x or z that receivers reach from the camera, wherever it stands in its chunk and tile. */
        int reach() { return (width - 1) / 2 - (tiled() ? TILE - 1 : support) << 4; }
        boolean receiverColumn(int sx, int sz) {
            int rx = receiverX(), rz = receiverZ();
            return sx >= rx && sx < rx + receiverWidth() && sz >= rz && sz < rz + receiverDepth();
        }
        boolean containsColumn(int sx, int sz, int margin) {
            return sx >= x + margin && sx < x + width - margin
                && sz >= z + margin && sz < z + depth - margin;
        }
        CoarseField.Bounds blocks() {
            return new CoarseField.Bounds(receiverX() << 4, y << 4, receiverZ() << 4,
                receiverWidth() << 4, height << 4, receiverDepth() << 4);
        }
    }
    /** Columns of sections, inclusive, whose receivers a finer capture holds. */
    record Hole(int minX, int minZ, int maxX, int maxZ) {
        boolean contains(int sx, int sz) { return sx >= minX && sx <= maxX && sz >= minZ && sz <= maxZ; }
    }
    final int level;
    private Hole hole;
    private final TerrainProvider provider;
    private final TerrainProvider.Level levelArchive;
    private ClientLevel world;
    private Bounds bounds;
    // The archive window and its columns whose first read has been applied.
    private TerrainProvider.Window archiveWindow;
    private BitSet archiveRead = new BitSet();
    private int archiveColumns;
    private Column[] columns;
    private ChunkAccess[] chunks;
    private long[] unloadedAt;
    private final BitSet dirty = new BitSet();
    private final TerrainProvider.Blocks archive;
    private final Map<Integer, int[]> uniformCells = new HashMap<>();
    // A state's transport material, read once for the world. No block's map colour
    // depends on where it stands; the archive reads materials without a position too.
    private final IdentityHashMap<BlockState, Integer> materials = new IdentityHashMap<>();
    private int[] order = new int[0];
    private int scan, receivers;
    private Capture capture;
    // Only one capture writes at a time. A new read overwrites all 4096 cells before
    // finish, even if the previous read was abandoned mid-section.
    private int[] captureScratch;
    private CoarseLinkCache links;
    private boolean changed;
    /** For the timing log: archive sections that replaced another, and ones that came again unchanged. */
    private long archiveSet, archiveSame, loggedSet, loggedSame;
    private Snapshot snapshot;
    private long loggedNs;
    private int loggedDirty, loggedArchive;
    // Sections a block edit touched: not yet in a snapshot, and in one but not yet taken.
    private final ArrayList<int[]> edited = new ArrayList<>(), publishedEdits = new ArrayList<>();
    private static final int EDITS = 256, CHANGES = 512;
    // Sections whose content changed, the same way; past CHANGES, everything is taken to have.
    private final ArrayList<int[]> changedSections = new ArrayList<>(), publishedChanges = new ArrayList<>();
    private boolean changedEverything = true, publishedEverything = true;

    CoarseScene() { this(0); }

    CoarseScene(int level) { this(level, TerrainProviders.ACTIVE); }

    CoarseScene(int level, TerrainProvider provider) {
        this.level = level;
        this.provider = provider;
        archive = level == 0 && provider != null ? provider.blocks() : null;
        levelArchive = level > 0 && provider != null ? provider.cells(level) : null;
    }

    Snapshot snapshot() { return snapshot; }

    /** The sections block edits have touched since the last call, each {x, y, z}, all
     * of them in the published snapshot. Past {@link #EDITS} the oldest are forgotten:
     * the order of solving is all they decide. */
    List<int[]> takeEdited() {
        if (publishedEdits.isEmpty()) return List.of();
        var taken = List.copyOf(publishedEdits);
        publishedEdits.clear();
        return taken;
    }

    /** The sections whose content has changed since the last call, each {x, y, z}, all of
     * them in the published snapshot; {@code null} when any section may have. */
    List<int[]> takeChanged() {
        if (publishedEverything) {
            publishedEverything = false; publishedChanges.clear();
            return null;
        }
        if (publishedChanges.isEmpty()) return List.of();
        var taken = List.copyOf(publishedChanges);
        publishedChanges.clear();
        return taken;
    }

    private void noteChange(int column, int sy) {
        if (changedEverything) return;
        if (changedSections.size() == CHANGES) { changedEverything = true; changedSections.clear(); return; }
        changedSections.add(new int[] {bounds.x + column % bounds.width, sy, bounds.z + column / bounds.width});
    }

    private void noteEdit(int sx, int sy, int sz) {
        if (!edited.isEmpty()) {
            int[] last = edited.getLast();
            if (last[0] == sx && last[1] == sy && last[2] == sz) return;
        }
        if (edited.size() == EDITS) edited.removeFirst();
        edited.add(new int[] {sx, sy, sz});
    }

    void clear() {
        if (LIVE != null) LIVE.mark(level == 0 ? Kind.RESET : Kind.CLEAR, level, 0, 0, 0);
        if (archive != null) archive.clear();
        if (levelArchive != null) levelArchive.clear();
        hole = null;
        world = null; bounds = null; columns = null; chunks = null; unloadedAt = null;
        archiveWindow = null; archiveRead = new BitSet();
        dirty.clear(); uniformCells.clear(); materials.clear();
        capture = null; captureScratch = null; snapshot = null;
        edited.clear(); publishedEdits.clear();
        changedSections.clear(); publishedChanges.clear(); changedEverything = publishedEverything = true;
        order = new int[0]; scan = receivers = 0;
        links = null; changed = true;
    }

    Bounds blockBounds(BlockPos camera, int renderDistance, int minY, int maxY, boolean readArchive) {
        int archiveMargin = readArchive ? archive.rings(renderDistance) : 0;
        // The ring ends on whole tiles: read far enough that it is never narrower than asked.
        if (archiveMargin >= TILE) archiveMargin += TILE - 1;
        int radius = Math.max(1, renderDistance) + 1 + archiveMargin;
        int support = provider != null && provider.residentReceivers() ? 0 : 1;
        return new Bounds((camera.getX() >> 4) - radius, minY, (camera.getZ() >> 4) - radius,
            2 * radius + 1, maxY - minY + 1, 2 * radius + 1, support, archiveMargin);
    }

    Snapshot update(ClientLevel level, ShadowVolume near, BlockPos camera, int renderDistance) {
        if (world != level) { clear(); world = level; }
        boolean readArchive = archive != null && provider.enabled();
        if (!readArchive && archive != null && archive.clear()) discardArchivedOutside(null);
        if (!readArchive) archiveWindow = null;
        Bounds next = blockBounds(camera, renderDistance, level.getMinSectionY(), level.getMaxSectionY(), readArchive);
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
        // Mandatory metadata checks cannot starve capture progress, and block
        // copying yields every 64 voxels.
        long deadline = System.nanoTime() + CAPTURE_NS;
        if (LIVE != null) LIVE.frame(this.level, camera.getX(), camera.getY(), camera.getZ(), deadline);
        if (readArchive) readArchive(level, deadline);
        while (System.nanoTime() < deadline) {
            if (capture != null) {
                if (!capture.advance(level, deadline)) break;
                set(capture.column, capture.sy, capture.finish());
                capture = null;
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
                set(column, sy, new Image(borrowed, borrowed.anyCell(CoarseScene::receiver)));
                continue;
            }
            int[] tops = columns[column].tops;
            if (tops == null) {
                tops = readTops(chunk);
                columns[column] = new Column(columns[column].images, tops);
            }
            var section = chunk.getSection(sy - level.getMinSectionY());
            if (section.hasOnlyAir()) set(column, sy, airSection(sy, tops));
            else capture = new Capture(column, sx, sy, sz, section, tops);
        }
        if (TIMING && deadline - loggedNs > 1_000_000_000L) {
            int waiting = dirty.cardinality();
            if (waiting != loggedDirty) io.github.lkjsxc.sunsunlantern.LanternClient.LOGGER.info(
                "GI capture ns={} waiting={} sections={}", deadline, waiting, bounds.sections());
            int read = archiveRead.cardinality();
            if (archiveWindow != null && read != loggedArchive) io.github.lkjsxc.sunsunlantern.LanternClient.LOGGER.info(
                "GI archive ns={} read={} rings={} width={}", deadline, read, bounds.archiveMargin, bounds.width);
            if (archiveSet != loggedSet || archiveSame != loggedSame) io.github.lkjsxc.sunsunlantern.LanternClient.LOGGER.info(
                "GI archive sections ns={} set={} same={} {}", deadline, archiveSet, archiveSame,
                archive == null ? "" : archive.counts());
            loggedNs = deadline; loggedDirty = waiting; loggedArchive = read; loggedSet = archiveSet; loggedSame = archiveSame;
        }
        return publish();
    }

    void readArchive(ClientLevel level, long deadline) {
        if (archive.request(level, bounds)) discardArchivedOutside(archive.window());
        var window = archive.window();
        if (window != archiveWindow) {
            archiveWindow = window; archiveColumns = 0;
            if (window != null) for (int i = 0; i < columns.length; i++)
                if (window.coversColumn(bounds.x + i % bounds.width, bounds.z + i / bounds.width)) archiveColumns++;
        }
        drain(deadline);
    }

    /** Both details publish the same immutable images. Completion permits solving around unknowns,
     * but only a section with actual data may supply terrain or sources. */
    void drain(long deadline) {
        TerrainProvider.Archive reader = level == 0 ? archive : levelArchive;
        while (System.nanoTime() < deadline) {
            var distant = reader.poll();
            var availability = Availability.of(distant);
            if (availability == Availability.PENDING) {
                if (LIVE != null) LIVE.mark(Kind.PENDING, level, 0, 0, 0);
                break;
            }
            int column = column(distant.x(), distant.z());
            // A read started before a move may finish after its column left the window.
            if (column < 0 || level == 0 && (archiveWindow == null
                || !archiveWindow.coversColumn(distant.x(), distant.z()))) continue;
            if (availability == Availability.ACKNOWLEDGED) {
                if (LIVE != null) LIVE.mark(Kind.ACKNOWLEDGED, level, distant.x(), distant.firstSection(), distant.z());
                archiveRead.set(column);
                continue;
            }
            int first = distant.firstIn(bounds), end = distant.endIn(bounds);
            if (first >= end) continue;
            archiveRead.set(column);
            var sections = distant.sections();
            for (int sy = first; sy < end; sy++) {
                var prior = columns[column].images[sy - bounds.y];
                var section = availability == Availability.WITHDRAWN ? null : sections.get(sy - distant.firstSection());
                // Fill an uncaptured resident section. Once captured, keep even an unloaded client's
                // image until the archive supplies actual terrain from an edit observed after unload.
                if (level == 0 && prior != null && !prior.archived && (section == null || unloadedAt[column] == 0
                    || distant.editTime() - unloadedAt[column] <= 0)) continue;
                if (prior != null && (level > 0 || prior.archived) && section != null
                    && prior.receivers == section.receivers && section.data.reuseGeometry(prior.data) == prior.data) {
                    archiveSame++;
                    continue;
                }
                archiveSet++;
                set(column, sy, section == null ? null : section.asArchived(), distant.editTime());
            }
        }
    }

    /**
     * The merged cells of this capture's level around the camera, out to the provider's reach.
     * Every column comes from the archive. {@code inner}, the block-detail capture, keeps the
     * receivers of the tiles it covers whole.
     *
     * @return null when the provider draws no cells at this level
     */
    Snapshot updateLevel(ClientLevel client, BlockPos camera, Snapshot inner) {
        if (world != client) { clear(); world = client; }
        int reach = inner == null || levelArchive == null || !provider.enabled() ? 0 : levelArchive.reach();
        if (reach <= 0) {
            if (bounds != null) { clear(); world = client; }
            return null;
        }
        int shift = 4 + level, scale = 1 << level;
        // Bounds.reach() gives up the three sections a tile's alignment may cost.
        int radius = Math.ceilDiv(reach, 16 << level) + TILE - 1;
        int minY = Math.floorDiv(inner.sectionY(), scale);
        int maxY = Math.ceilDiv(inner.sectionY() + inner.sectionHeight(), scale);
        // A margin past half the width: no column is the client's, and every receiver column is read.
        Bounds next = new Bounds((camera.getX() >> shift) - radius, minY, (camera.getZ() >> shift) - radius,
            2 * radius + 1, maxY - minY, 2 * radius + 1, 0, radius + 1);
        if (!next.equals(bounds)) move(next, camera.getY() >> shift);
        Hole nextHole = levelHole(level, camera.getX(), camera.getZ(), levelArchive.nearest(),
            new int[] {inner.sectionX(), inner.sectionZ(), inner.sectionWidth(), inner.sectionDepth()});
        receiverHole(nextHole);
        levelArchive.request(client, bounds);
        long deadline = System.nanoTime() + CAPTURE_NS;
        if (LIVE != null) LIVE.frame(this.level, camera.getX(), camera.getY(), camera.getZ(), deadline);
        drain(deadline);
        if (TIMING && deadline - loggedNs > 1_000_000_000L) {
            int read = archiveRead.cardinality();
            if (read != loggedArchive || archiveSet != loggedSet) io.github.lkjsxc.sunsunlantern.LanternClient.LOGGER.info(
                "GI level {} capture ns={} read={} columns={} set={} same={} receivers={} hole={}", level, deadline, read,
                columns.length, archiveSet, archiveSame, receivers, hole);
            loggedNs = deadline; loggedArchive = read; loggedSet = archiveSet; loggedSame = archiveSame;
        }
        return publish(inner);
    }

    /**
     * The tiles of a level that leave their receivers to the block-detail capture: those it covers
     * whole and that lie wholly nearer than {@code nearest} blocks, along x and z, where the provider
     * cannot yet draw this level's cells. Nearer than that every face is a block's. Past it
     * a section may be merged cells whose faces the block-detail tiles do not hold, though the camera
     * is still inside their reach.
     *
     * @param inner the block-detail receivers' section x, z, width and depth, or null
     */
    static Hole levelHole(int level, int cameraX, int cameraZ, int nearest, int[] inner) {
        if (inner == null || inner[2] <= 0 || inner[3] <= 0) return null;
        int tile = (TILE * 16) << level;
        int tx0 = Math.max(Math.ceilDiv(inner[0] << 4, tile), Math.ceilDiv(cameraX - nearest, tile));
        int tx1 = Math.min(Math.floorDiv(inner[0] + inner[2] << 4, tile), Math.floorDiv(cameraX + nearest, tile)) - 1;
        int tz0 = Math.max(Math.ceilDiv(inner[1] << 4, tile), Math.ceilDiv(cameraZ - nearest, tile));
        int tz1 = Math.min(Math.floorDiv(inner[1] + inner[3] << 4, tile), Math.floorDiv(cameraZ + nearest, tile)) - 1;
        return tx1 >= tx0 && tz1 >= tz0 ? new Hole(tx0 * TILE, tz0 * TILE, (tx1 + 1) * TILE - 1, (tz1 + 1) * TILE - 1) : null;
    }

    void receiverHole(Hole nextHole) {
        if (!java.util.Objects.equals(nextHole, hole)) { hole = nextHole; changed = true; }
    }

    Snapshot publish() { return publish(null); }

    // Both detail levels of a world share one budget. Freeze the cache with the capture:
    // an old worker may prepare its tile even after clear() has switched worlds.
    Snapshot publish(Snapshot inner) {
        if (LIVE != null) {
            if (hole == null) LIVE.mark(Kind.PUBLISH, level, 0, 0, 0);
            else LIVE.mark(Kind.PUBLISH, level, 0, 0, 0, hole.minX, hole.minZ, hole.maxX, hole.maxZ);
        }
        if (inner != null) links = inner.links;
        if (links == null) links = new CoarseLinkCache(LINK_BYTES);
        if (snapshot == null || changed || snapshot.links != links) {
            snapshot = new Snapshot(level, links, bounds, columns.clone(), receivers, null, hole);
            changed = false;
            publishedEverything |= changedEverything || publishedChanges.size() + changedSections.size() > CHANGES;
            if (!publishedEverything) publishedChanges.addAll(changedSections);
            changedSections.clear(); changedEverything = false;
        }
        if (!edited.isEmpty()) {
            publishedEdits.addAll(edited); edited.clear();
            if (publishedEdits.size() > EDITS) publishedEdits.subList(0, publishedEdits.size() - EDITS).clear();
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
                if (level > 0) {
                    if (!archiveRead.get(column)) return false;
                    continue;
                }
                if (chunks[column] == null) {
                    // A tile solved before the ring around it was read would be solved again for each column.
                    if (archiveWindow != null && archiveWindow.coversColumn(sx, sz) && !archiveRead.get(column)) return false;
                    continue;
                }
                if (capture != null && capture.column == column && capture.sy >= y0 && capture.sy <= y1) return false;
                for (int y = y0; y <= y1; y++) if (dirty.get(index(column, y))) return false;
            }
        return true;
    }

    /** Nothing resident is left to read, and the ring has had its first read. */
    boolean quiet() {
        if (level > 0) return archiveRead.cardinality() >= columns.length;
        return capture == null && dirty.isEmpty() && (archiveWindow == null || archiveRead.cardinality() >= archiveColumns);
    }

    void chunkChanged(ClientLevel level, int sx, int sz, boolean unloaded) {
        if (level != world || bounds == null) return;
        int column = column(sx, sz);
        if (column >= 0) refreshColumn(column, unloaded);
    }

    private void refreshColumn(int column, boolean unloaded) {
        if (LIVE != null) LIVE.mark(unloaded ? Kind.UNLOAD : Kind.LOAD, level,
            bounds.x + column % bounds.width, bounds.y, bounds.z + column / bounds.width);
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
        if (column < 0) return;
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
        long observed = LIVE == null ? 0 : System.nanoTime();
        noteEdit(pos.getX() >> 4, editedY, pos.getZ() >> 4);
        if (capture != null && capture.column == column && (edit.height() || capture.sy == editedY)) {
            dirty.set(index(column, capture.sy)); capture = null; scan = 0;
        }
        int at = (pos.getX() & 15) + 16 * (pos.getZ() & 15);
        int cellIndex = at + 256 * (pos.getY() & 15);
        int[] updatedTops = columns[column].tops;
        if (edit.height() && updatedTops != null) {
            updatedTops = updatedTops.clone(); updatedTops[at] = top;
            columns[column] = new Column(columns[column].images, updatedTops); changed = true;
        }
        for (int sy = bounds.y; sy < bounds.y + bounds.height; sy++) {
            if (sy != editedY && !edit.height()) continue;
            var image = columns[column].images[sy - bounds.y];
            if (image == null) { dirty.set(index(column, sy)); scan = 0; continue; }
            var previous = image.data;
            int[] tops = previous.tops();
            List<Source> sources = previous.sources();
            boolean cellChanged = false;
            if (sy == editedY) {
                int cell = previous.cell(cellIndex);
                if (cell != edit.before() && cell != edit.after()) {
                    set(column, sy, REVOKED_IMAGE, observed); dirty.set(index(column, sy)); scan = 0; continue;
                }
                cellChanged = cell != edit.after();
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
            if (edit.height() && !sameHeight(sy, tops[at], top)) {
                tops = updatedTops == null ? tops.clone() : updatedTops;
                tops[at] = top;
            }
            if (cellChanged || tops != previous.tops() || sources != previous.sources()) {
                var data = cellChanged ? previous.withCell(cellIndex, edit.after(), tops, sources)
                    : previous.with(tops, sources);
                if (LIVE != null) LIVE.patch(previous, data, sy == editedY ? cellIndex : -1, LIVE.edited);
                set(column, sy, new Image(data, image.receivers || receiver(edit.after())), observed);
            }
        }
    }

    static Image airSection(int sy, int[] tops) {
        return tops != null && tops.length == 256 && OpenAirSections.entirelyAbove(sy, tops) ? OPEN_IMAGE
            : new Image(new ShadowVolume.TransportSection(AIR, tops, List.of()), false);
    }

    static boolean receiver(int cell) { return VoxelTransport.receives(cell); }
    private static int sourceOrder(Source s) { return (s.z() & 15) * 256 + (s.x() & 15) * 16 + (s.y() & 15); }
    private static int[] readTops(ChunkAccess chunk) {
        var tops = new int[256];
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            tops[x + 16 * z] = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
        }
        return tops;
    }

    void move(Bounds next, int cameraY) {
        if (LIVE != null) LIVE.mark(Kind.MOVE, level, next.x, next.y, next.z, next.width, next.height,
            next.depth, next.support, next.archiveMargin, cameraY);
        Column[] old = columns;
        ChunkAccess[] oldChunks = chunks;
        long[] oldUnloadedAt = unloadedAt;
        Bounds prior = bounds;
        if (capture != null) dirty.set(index(capture.column, capture.sy));
        BitSet pending = (BitSet) dirty.clone();
        var nextColumns = new Column[next.width * next.depth];
        var nextChunks = new ChunkAccess[nextColumns.length];
        var nextUnloadedAt = new long[nextColumns.length];
        var nextArchiveRead = new BitSet(nextColumns.length);
        dirty.clear();
        for (int i = 0; i < nextColumns.length; i++) {
            int x = next.x + i % next.width, z = next.z + i / next.width;
            int from = prior == null ? -1 : column(x, z);
            if (from >= 0 && prior.y == next.y && prior.height == next.height) {
                nextColumns[i] = old[from]; nextChunks[i] = oldChunks[from];
                nextUnloadedAt[i] = oldUnloadedAt[from];
                // discardArchivedOutside clears the columns that left the ring.
                if (archiveRead.get(from)) nextArchiveRead.set(i);
                for (int y = 0; y < next.height; y++)
                    if (pending.get(from + old.length * y)) dirty.set(i + nextColumns.length * y);
            } else nextColumns[i] = new Column(new Image[next.height], null);
        }
        bounds = next; columns = nextColumns; chunks = nextChunks; unloadedAt = nextUnloadedAt; capture = null;
        archiveRead = nextArchiveRead;
        receivers = 0;
        for (int i = 0; i < columns.length; i++) for (int y = 0; y < bounds.height; y++) {
            var image = columns[i].images[y];
            if (image == null || image.data == REVOKED_IMAGE.data) dirty.set(i + columns.length * y);
            if (image != null && image.receivers && receiverColumn(i)) receivers++;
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
        scan = 0; changed = true;
        // A domain that only slid keeps its sections: the ones that come in are noted as they are
        // read, and one that has left changes nothing a tile still reads. The tiles look at
        // everything again by themselves when their own box moves.
        if (prior == null || prior.y != next.y || prior.height != next.height) changedEverything = true;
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
    void discardArchivedOutside(TerrainProvider.Window window) {
        for (int column = 0; column < columns.length; column++) {
            int x = bounds.x + column % bounds.width, z = bounds.z + column / bounds.width;
            if (window != null && window.coversColumn(x, z)) continue;
            archiveRead.clear(column);
            // Inside the ring a column is the client's from here on, but its chunk may not have come or been
            // read yet. What the archive held stays until each section is captured: dropped at once it
            // left a hole, and the tiles around were solved with it and showed its shade until the chunk came.
            if (window != null && window.bounds().containsColumn(x, z, window.bounds().archiveMargin())) continue;
            for (int sy = bounds.y; sy < bounds.y + bounds.height; sy++) {
                var image = columns[column].images[sy - bounds.y];
                if (image != null && image.archived) set(column, sy, null);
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
    void set(int column, int sy, Image next) { set(column, sy, next, 0); }

    private void set(int column, int sy, Image next, long observed) {
        int y = sy - bounds.y;
        Image before = columns[column].images[y];
        if (before == next) return;
        if (before != null && next != null) {
            // Unchanged content keeps its identity: tiles compare sections by it.
            var data = reuseGeometry(sy, next, before);
            if (data == before.data && next.receivers == before.receivers && before.archived == next.archived) return;
            // Sources are read afresh. A change to them alone keeps the gather identity.
            if (sameTransportGeometry(data, before.data)) {
                if (LIVE != null && data != next.data) LIVE.patch(next.data, data, -1, (byte) 0);
                next = new Image(data, next.receivers, next.archived, before.identity);
            }
        }
        if (receiverColumn(column)) {
            if (before != null && before.receivers) receivers--;
            if (next != null && next.receivers) receivers++;
        }
        if (LIVE != null) LIVE.write(next == null ? Kind.WITHDRAWN
            : next == REVOKED_IMAGE ? Kind.REVOKED : Kind.CAPTURED, level,
            bounds.x + column % bounds.width, sy, bounds.z + column / bounds.width, observed, next, null);
        var images = columns[column].images.clone(); images[y] = next;
        columns[column] = new Column(images, columns[column].tops);
        changed = true; noteChange(column, sy);
    }

    private static boolean sameTransportGeometry(ShadowVolume.TransportSection first, ShadowVolume.TransportSection second) {
        return first.sharesCells(second) && first.tops() == second.tops() && (first == OPEN) == (second == OPEN);
    }

    // Two heights above the section both close its sky, but a missing one cannot certify a gather.
    private static boolean sameHeight(int sy, int a, int b) {
        if (a == Integer.MAX_VALUE || b == Integer.MAX_VALUE) return a == b;
        int floor = (sy << 4) - 1;
        return Math.clamp(a, floor, floor + 16) == Math.clamp(b, floor, floor + 16);
    }

    private static ShadowVolume.TransportSection reuseGeometry(int sy, Image next, Image before) {
        var previous = before.data;
        boolean archived = next.archived || before.archived;
        if (archived && (next.data == OPEN) != (previous == OPEN)) return next.data;
        var data = next.data.reuseGeometry(previous);
        if (!archived || sameTransportGeometry(data, previous) || !data.sameCells(previous)) return data;

        // DH only decodes heights within and above its vertical window. The
        // resident heightmap may locate a surface far below an archived one.
        // A section's openSky queries cannot distinguish either height there.
        var tops = data.tops();
        var oldTops = previous.tops();
        for (int i = 0; i < tops.length; i++) if (!sameHeight(sy, tops[i], oldTops[i])) return data;
        return data.sources().equals(previous.sources()) ? previous
            : previous.with(oldTops, data.sources());
    }

    /** Partial captures stay private until all 4096 voxels have been read. */
    private final class Capture {
        final int column, sx, sy, sz;
        final LevelChunkSection section;
        final int[] tops, cells;
        final ArrayList<Source> sources = new ArrayList<>();
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockState last;
        int cursor, first, lastCell;
        boolean uniform = true, receivers;
        Capture(int column, int sx, int sy, int sz, LevelChunkSection section, int[] tops) {
            this.column = column; this.sx = sx; this.sy = sy; this.sz = sz; this.section = section; this.tops = tops;
            if (captureScratch == null) captureScratch = new int[4096];
            cells = captureScratch;
        }
        boolean advance(ClientLevel level, long deadline) {
            while (cursor < 4096) {
                if ((cursor & 63) == 0 && System.nanoTime() >= deadline) return false;
                int y = cursor & 15, x = cursor >> 4 & 15, z = cursor >> 8;
                var state = section.getBlockState(x, y, z);
                if (state != last) {
                    Integer known = materials.get(state);
                    if (known == null) {
                        pos.set((sx << 4) + x, (sy << 4) + y, (sz << 4) + z);
                        materials.put(state, known = ShadowVolume.transportMaterial(state, level, pos));
                    }
                    last = state; lastCell = known;
                }
                int cell = lastCell;
                cells[x + 16 * (z + 16 * y)] = cell;
                if (LIVE != null) LIVE.scratch[x + 16 * (z + 16 * y)] = TerrainTrace.flag(state);
                if (cursor == 0) first = cell; else if (cell != first) uniform = false;
                receivers |= receiver(cell);
                int emission = state.getLightEmission();
                if (emission > 0) sources.add(TorchSources.from(state, (sx << 4) + x, (sy << 4) + y, (sz << 4) + z, emission));
                cursor++;
            }
            return true;
        }
        Image finish() {
            int[] data = cells;
            if (uniform) {
                if (first == VoxelTransport.AIR) data = AIR;
                else if (uniformCells.containsKey(first)) data = uniformCells.get(first);
                else if (uniformCells.size() < 64) uniformCells.put(first, data);
            }
            var transport = uniform ? new ShadowVolume.TransportSection(data, tops, sources)
                : ShadowVolume.TransportSection.pack(data, tops, sources);
            // A new uniform material (even past the cache limit) or a failed pack
            // transfers the array to the immutable section. Never write it again.
            if (transport.cells() == cells) captureScratch = null;
            if (LIVE != null) LIVE.remember(transport, LIVE.scratch.clone());
            return new Image(transport, receivers);
        }
    }

    /**
     * The columns of a capture that a tile's rays read, kept to find later whether a newer capture changed
     * them. A tile that kept the capture itself kept every section of it: in a flight at a render distance
     * of 32 chunks the tiles held 87 MB of sections that the newest capture had left behind.
     */
    static final class Witness {
        private final int x, y, z, width, height, depth;
        private final Column[] columns;
        private Witness(int x, int y, int z, int width, int height, int depth, Column[] columns) {
            this.x = x; this.y = y; this.z = z; this.width = width; this.height = height; this.depth = depth;
            this.columns = columns;
        }
        private Column column(int sx, int sz) {
            int cx = sx - x, cz = sz - z;
            return cx < 0 || cz < 0 || cx >= width || cz >= depth ? null : columns[cx + width * cz];
        }
        private Image section(int sx, int sy, int sz) {
            var column = column(sx, sz);
            int cy = sy - y;
            return column == null || cy < 0 || cy >= height ? null : column.images[cy];
        }
    }

    static final class Snapshot implements CoarseLinkCache.Scene {
        private final Object token = new Object();
        private final int level;
        private final CoarseLinkCache links;
        private final Bounds sectionBounds;
        private final Column[] columns;
        private final int receivers;
        private final Map<Integer, List<Emitter>> nearby;
        private final Hole hole;
        private volatile List<CoarseField.Bounds> regions;
        private Snapshot(int level, CoarseLinkCache links, Bounds bounds, Column[] columns, int receivers,
                         Map<Integer, List<Emitter>> nearby, Hole hole) {
            this.level = level; this.links = links; this.sectionBounds = bounds;
            this.columns = columns; this.receivers = receivers; this.nearby = nearby; this.hole = hole;
        }
        /** The capture's detail level: its cells are 2^level blocks on a side. */
        int level() { return level; }
        /** Columns whose receivers a finer capture holds, or null. */
        Hole hole() { return hole; }
        /** Raw capture extent. Its centre and archive margin determine the client disc before tile alignment. */
        Bounds captureBounds() { return sectionBounds; }
        CoarseField.Bounds bounds() { return sectionBounds.blocks(); }
        int sectionX() { return sectionBounds.receiverX(); }
        int sectionY() { return sectionBounds.y; }
        int sectionZ() { return sectionBounds.receiverZ(); }
        int sectionWidth() { return sectionBounds.receiverWidth(); }
        int sectionHeight() { return sectionBounds.height; }
        int sectionDepth() { return sectionBounds.receiverDepth(); }
        /** Sections along x or z of the game's own chunks, excluding archive coverage. */
        int residentWidth() { return sectionBounds.width - 2 * sectionBounds.archiveMargin; }
        /** The client asks for a disc. The square's corners and the outer archive ring may never get a chunk. */
        boolean expectsClient(int x, int z) {
            var b = sectionBounds;
            // update() adds one column of ray support beyond the render distance.
            return level() == 0 && ChunkTrackingView.isInViewDistance(b.x + b.width / 2, b.z + b.depth / 2,
                residentWidth() / 2 - 1, x, z);
        }

        /** Retained client images still count after an unload. A revoked section is unknown until recaptured. */
        boolean clientColumn(int x, int z, int minY, int maxY) {
            var column = column(x, z);
            if (column == null) return false;
            int first = Math.max(0, minY - sectionBounds.y);
            int last = Math.min(column.images.length - 1, maxY - sectionBounds.y);
            for (int i = first; i <= last; i++) {
                var image = column.images[i];
                if (image == null || image.data == REVOKED_IMAGE.data || image.archived) return false;
            }
            return true;
        }

        int archivedSections(int x, int z, int minY, int maxY) {
            int count = 0;
            for (int y = minY; y <= maxY; y++) {
                var image = section(x, y, z);
                if (image != null && image.archived) count++;
            }
            return count;
        }
        int receiverSections() { return receivers; }
        /** The reach of the tiles in blocks when using the archive, otherwise zero. */
        int archiveReach() { return sectionBounds.archiveMargin > 0 ? sectionBounds.reach() : 0; }

        private boolean hasReceivers(int x, int y, int z) {
            if (!sectionBounds.receiverColumn(x, z) || hole != null && hole.contains(x, z)) return false;
            var image = section(x, y, z);
            return image != null && image.receivers;
        }

        /** Binds emitters for a solve whose receivers lie in an inclusive range of
         * sections. A tile reads the lights around it, not those of the whole domain. */
        Snapshot prepare(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            if (nearby != null) return this;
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
                if (image == null || image.sources().isEmpty()) continue;
                var expanded = new ArrayList<Emitter>();
                for (var source : image.sources()) add(expanded, source);
                for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
                    int tx = x + dx, ty = y + dy, tz = z + dz;
                    if (tx < x0 || ty < y0 || tz < z0 || tx > x1 || ty > y1 || tz > z1) continue;
                    int at = tx + bounds.width * (tz + bounds.depth * ty);
                    lists.computeIfAbsent(at, ignored -> new ArrayList<>()).addAll(expanded);
                }
            }
            var frozen = new HashMap<Integer, List<Emitter>>();
            lists.forEach((key, value) -> frozen.put(key, List.copyOf(value)));
            var result = new Snapshot(level, links, bounds, columns, receivers, Map.copyOf(frozen), hole);
            // The receiver sections of the solve's own box, in the order receiverRegions() lists them: a solve
            // keeps only those inside its bounds. Each tile's solve used to list the receiver sections of the
            // whole domain, and a tile that kept its ray links kept the list (1.3 million entries at a render
            // distance of 32 chunks).
            var found = new ArrayList<CoarseField.Bounds>();
            int rx = bounds.receiverX() - bounds.x, rz = bounds.receiverZ() - bounds.z;
            for (int y = y0; y <= y1; y++)
                for (int z = Math.max(z0, rz); z <= Math.min(z1, rz + bounds.receiverDepth() - 1); z++)
                    for (int x = Math.max(x0, rx); x <= Math.min(x1, rx + bounds.receiverWidth() - 1); x++) {
                if (hole != null && hole.contains(bounds.x + x, bounds.z + z)) continue;
                var image = columns[x + bounds.width * z].images[y];
                if (image != null && image.receivers) found.add(new CoarseField.Bounds(
                    (bounds.x + x) << 4, (bounds.y + y) << 4, (bounds.z + z) << 4, 16, 16, 16));
            }
            result.regions = List.copyOf(found);
            return result;
        }

        private Image section(int sx, int sy, int sz) {
            var b = sectionBounds;
            int x = sx - b.x, y = sy - b.y, z = sz - b.z;
            return x < 0 || y < 0 || z < 0 || x >= b.width || y >= b.height || z >= b.depth
                ? null : columns[x + b.width * z].images[y];
        }
        /** Shared section identity for consumers of this snapshot. Missing and revoked cells are unavailable. */
        TerrainSection terrain(int sx, int sy, int sz) {
            var image = section(sx, sy, sz);
            return image == null || image.data == REVOKED_IMAGE.data ? null : image;
        }
        private Column column(int sx, int sz) {
            var b = sectionBounds;
            int x = sx - b.x, z = sz - b.z;
            return x < 0 || z < 0 || x >= b.width || z >= b.depth ? null : columns[x + b.width * z];
        }
        /** This capture and no other; it holds nothing. */
        Object token() { return token; }
        /**
         * Whether a cell of these columns' sections up to section {@code maxY} may lie under the open sky: the
         * ground of some column is below that section's top, or the section is not read.
         */
        boolean seesSky(int minX, int minZ, int maxX, int maxZ, int maxY) {
            int top = (maxY << 4) + 15;
            for (int sz = minZ; sz <= maxZ; sz++) for (int sx = minX; sx <= maxX; sx++) {
                var image = section(sx, maxY, sz);
                if (image == null || image.data == OPEN || image.data == REVOKED_IMAGE.data) return true;
                for (int height : image.data.tops()) if (top > height) return true;
            }
            return false;
        }
        /** What {@link #unchangedSince} needs of this capture for a range of columns, and no more of it. */
        Witness witness(int minX, int minZ, int maxX, int maxZ) {
            var b = sectionBounds;
            int x = Math.max(minX, b.x), z = Math.max(minZ, b.z);
            int width = Math.max(0, Math.min(maxX, b.x + b.width - 1) - x + 1);
            int depth = Math.max(0, Math.min(maxZ, b.z + b.depth - 1) - z + 1);
            var kept = new Column[width * depth];
            for (int i = 0; i < kept.length; i++) kept[i] = column(x + i % width, z + i / width);
            return new Witness(x, b.y, z, width, b.height, depth, kept);
        }
        /** As for the columns of {@code other} that the range reads. */
        boolean unchangedSince(Snapshot other, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            if (other == this) return true;
            return other != null && unchangedSince(other.witness(minX, minZ, maxX, maxZ), minX, minY, minZ, maxX, maxY, maxZ);
        }
        /** Whether a solve from the capture of {@code other} still holds here: every
         * section of the range that this capture has is the one it read. A section
         * this capture no longer addresses has left the domain and changes nothing. */
        boolean unchangedSince(Witness other, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            if (other == null) return false;
            for (int sz = minZ; sz <= maxZ; sz++) for (int sx = minX; sx <= maxX; sx++) {
                // A column is the same object until one of its sections changes, also when the domain slides.
                var column = column(sx, sz);
                if (column == null || column == other.column(sx, sz)) continue;
                for (int sy = minY; sy <= maxY; sy++) {
                    var a = section(sx, sy, sz);
                    if (a == null) continue;
                    var b = other.section(sx, sy, sz);
                    if (a != b && (b == null || a.data != b.data || a.receivers != b.receivers)) return false;
                }
            }
            return true;
        }
        boolean hasReceivers(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            for (int sz = minZ; sz <= maxZ; sz++) for (int sx = minX; sx <= maxX; sx++)
                for (int sy = minY; sy <= maxY; sy++) if (hasReceivers(sx, sy, sz)) return true;
            return false;
        }
        @Override public List<CoarseField.Bounds> receiverRegions() {
            var result = regions;
            if (result == null) {
                var b = sectionBounds;
                var found = new ArrayList<CoarseField.Bounds>(receivers);
                int x0 = b.receiverX() - b.x, z0 = b.receiverZ() - b.z;
                for (int y = 0; y < b.height; y++) for (int z = z0; z < z0 + b.receiverDepth(); z++)
                    for (int x = x0; x < x0 + b.receiverWidth(); x++) {
                    if (hole != null && hole.contains(b.x + x, b.z + z)) continue;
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
            return image.cell((x & 15) + 16 * ((z & 15) + 16 * (y & 15)));
        }
        @Override public boolean openSky(int x, int y, int z) {
            var image = section(x >> 4, y >> 4, z >> 4);
            return image != null && y > image.top((x & 15) + 16 * (z & 15));
        }
        @Override public CoarseLinkCache linkCache() { return links; }

        @Override public Object linkToken(int sx, int sy, int sz) {
            var image = section(sx, sy, sz);
            if (image == null) return null;
            if (image.data != OPEN) return image.identity.token(image.data);

            // A horizontal DDA step can cross both axes or stay in the same column.
            // All nine answers are constant over this section, but can change on a slide
            // or even when an archive image arrives far above the gather's vertical halo.
            int mask = 0;
            for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++)
                mask = (mask << 1) | (skyEdge(image, sx, sy, sz, sx + dx, sz + dz) ? 1 : 0);
            return OPEN_TOKENS[mask];
        }

        @Override public boolean openSkyEdge(int x, int y, int z, int nextX, int nextZ) {
            int sx = x >> 4, sy = y >> 4, sz = z >> 4;
            var image = section(sx, sy, sz);
            return image != null && image.data == OPEN && skyEdge(image, sx, sy, sz, nextX >> 4, nextZ >> 4);
        }
        private boolean skyEdge(Image image, int sx, int sy, int sz, int tx, int tz) {
            var b = sectionBounds;
            if (!b.containsColumn(tx, tz, 0) || !b.receiverColumn(tx, tz) && b.tiled()) return true;
            if (b.archiveMargin == 0 || b.containsColumn(tx, tz, b.archiveMargin)) return false;
            // The ray only calls this on missing voxels. An unfinished archive
            // ring must preserve the certified edge of the client capture.
            if (!image.archived && section(tx, sy, tz) == null && b.containsColumn(sx, sz, b.archiveMargin)) return true;
            // The provider has nothing for the column and draws nothing there: no wall stands at
            // the end of what it holds. (A tile waits until the ring around it has been read.)
            for (var other : columns[tx - b.x + b.width * (tz - b.z)].images) if (other != null) return false;
            return true;
        }
        @Override public int emission(int x, int y, int z) {
            var image = section(x >> 4, y >> 4, z >> 4);
            if (image == null) return 0;
            // By index: this is asked for every face, and an iterator each time was garbage for the collector.
            var sources = image.sources();
            int count = sources.size();
            if (level == 0) {
                for (int i = 0; i < count; i++) {
                    var source = sources.get(i);
                    if (source.x() == x && source.y() == y && source.z() == z) return source.emission() | source.palette() << 4;
                }
                return 0;
            }
            // A merged cell is drawn as its most common block: it glows when half its blocks or more do.
            int glowing = 0, emission = 0;
            for (int i = 0; i < count; i++) {
                var source = sources.get(i);
                if (source.surface() && source.x() == x && source.y() == y && source.z() == z) {
                    glowing++;
                    emission = source.emission() | source.palette() << 4;
                }
            }
            return 2 * glowing >= 1 << 3 * level ? emission : 0;
        }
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
            float power = VoxelTransport.LAMP_POWER * source.emission() / 15.0f;
            float red = power * VoxelTransport.emitterTint(source.palette(), 0);
            float green = power * VoxelTransport.emitterTint(source.palette(), 1), blue = power * VoxelTransport.emitterTint(source.palette(), 2);
            if (level > 0) {
                addMerged(emitters, source, x, y, z, red, green, blue);
                return;
            }
            if (!source.surface()) {
                emitters.add(new Emitter(x, y, z, red, green, blue, source.x(), source.y(), source.z()));
                return;
            }
            int open = openSides(source.x(), source.y(), source.z());
            for (int face = 0; face < 6; face++) {
                int dx = VoxelTransport.DX[face], dy = VoxelTransport.DY[face], dz = VoxelTransport.DZ[face];
                if (VoxelTransport.open(cell(source.x() + dx, source.y() + dy, source.z() + dz))) {
                    emitters.add(new Emitter(x + dx * .51, y + dy * .51, z + dz * .51, red / open, green / open, blue / open,
                        source.x(), source.y(), source.z()));
                }
            }
        }
        /** How many sides of a cell are open: a glowing block shares its light among them. */
        private int openSides(int x, int y, int z) {
            int open = 0;
            for (int face = 0; face < 6; face++) {
                if (VoxelTransport.open(cell(x + VoxelTransport.DX[face], y + VoxelTransport.DY[face], z + VoxelTransport.DZ[face]))) open++;
            }
            return open;
        }
        /**
         * A light in merged cells. Its cell is solid when any block in it is, the wall a torch hangs on
         * or the floor it stands on, and a ray to a point inside a solid cell is stopped. Such a torch
         * shines from just past the open side of its cell that it stands nearest to, which is its own
         * side of the wall; a glowing block shines from every open side of its cell, as from every open
         * face of the block. With no open side the light is shut in and gives none.
         */
        private void addMerged(List<Emitter> emitters, Source source, double x, double y, double z,
                               float red, float green, float blue) {
            int cx = source.x(), cy = source.y(), cz = source.z();
            if (!source.surface() && VoxelTransport.open(cell(cx, cy, cz))) {
                emitters.add(new Emitter(x, y, z, red, green, blue, cx, cy, cz));
                return;
            }
            int nearest = -1, open = source.surface() ? openSides(cx, cy, cz) : 0;
            double distance = Double.MAX_VALUE;
            for (int face = 0; face < 6; face++) {
                int dx = VoxelTransport.DX[face], dy = VoxelTransport.DY[face], dz = VoxelTransport.DZ[face];
                if (!VoxelTransport.open(cell(cx + dx, cy + dy, cz + dz))) continue;
                if (source.surface()) {
                    emitters.add(past(face, x, y, z, cx, cy, cz, red / open, green / open, blue / open));
                    continue;
                }
                double away = dx != 0 ? (dx > 0 ? cx + 1 - x : x - cx) : dy != 0 ? (dy > 0 ? cy + 1 - y : y - cy)
                    : dz > 0 ? cz + 1 - z : z - cz;
                if (away < distance) { distance = away; nearest = face; }
            }
            if (nearest >= 0) emitters.add(past(nearest, x, y, z, cx, cy, cz, red, green, blue));
        }
        /** The point moved just past a face of its cell. */
        private static Emitter past(int face, double x, double y, double z, int cx, int cy, int cz,
                                    float red, float green, float blue) {
            int dx = VoxelTransport.DX[face], dy = VoxelTransport.DY[face], dz = VoxelTransport.DZ[face];
            if (dx != 0) x = dx > 0 ? cx + 1.01 : cx - 0.01;
            if (dy != 0) y = dy > 0 ? cy + 1.01 : cy - 0.01;
            if (dz != 0) z = dz > 0 ? cz + 1.01 : cz - 0.01;
            return new Emitter(x, y, z, red, green, blue);
        }
    }
}
