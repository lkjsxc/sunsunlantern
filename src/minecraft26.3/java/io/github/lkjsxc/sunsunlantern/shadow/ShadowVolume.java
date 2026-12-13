package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.TerrainTrace.LIVE;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.LightEnclosure;
import io.github.lkjsxc.sunsunlantern.core.OpenAirSections;
import io.github.lkjsxc.sunsunlantern.core.LightEnclosure.Cell;
import io.github.lkjsxc.sunsunlantern.core.ToneMapping;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;

final class ShadowVolume implements OpenAirSections.Source<ShadowVolume.TransportSection> {
    static final int WIDTH = 8;
    static final int HEIGHT = 6;
    static final int TILE_SIZE = 64;
    static final int ATLAS_COLUMNS = 16;
    static final int SLOT_COUNT = WIDTH * WIDTH * HEIGHT;
    static final int ATLAS_HEIGHT = TILE_SIZE * SLOT_COUNT / ATLAS_COLUMNS;
    static final int MASK_COLUMNS = TILE_SIZE * ATLAS_COLUMNS / 16;

    private static final int OTHER = 0;
    private static final int PLANT = 1;
    private static final int LEAVES = 2;
    private static final int POROUS_PARTIAL = 3;
    private static final int OPAQUE = 64;
    private static final int VEGETATED_SOLID = 65;
    private static final int POROUS = 66;
    private static final int LOW_ABSORPTION = 67;
    private static final int PUDDLE_STONE = 68;
    private static final int PUDDLE_BRICK = 69;
    private static final int PUDDLE_EARTH = 70;
    private static final int HAS_CASTERS = 128;
    private static final int CAPTURED = 128;
    /** In a cell's second byte: the cell holds a block of boxes, whose number is in {@link #shapes}. */
    private static final int SHAPED_CELL = 64;
    /** The shapes the occupancy atlas has room to describe. */
    static final int LIVE_SHAPES = 2048;
    // These materials also work when a multiplayer server supplies only vanilla block tags.
    private static final Set<Block> PUDDLE_STONE_BLOCKS = Set.of(
        Blocks.COBBLESTONE, Blocks.MOSSY_COBBLESTONE, Blocks.COBBLED_DEEPSLATE,
        Blocks.SMOOTH_STONE, Blocks.POLISHED_GRANITE, Blocks.POLISHED_DIORITE, Blocks.POLISHED_ANDESITE,
        Blocks.POLISHED_DEEPSLATE, Blocks.POLISHED_TUFF, Blocks.CALCITE,
        Blocks.SANDSTONE, Blocks.CUT_SANDSTONE, Blocks.SMOOTH_SANDSTONE,
        Blocks.RED_SANDSTONE, Blocks.CUT_RED_SANDSTONE, Blocks.SMOOTH_RED_SANDSTONE,
        Blocks.BLACKSTONE, Blocks.POLISHED_BLACKSTONE);
    private static final Set<Block> PUDDLE_BRICK_BLOCKS = Set.of(
        Blocks.BRICKS, Blocks.MUD_BRICKS, Blocks.DEEPSLATE_BRICKS, Blocks.CRACKED_DEEPSLATE_BRICKS,
        Blocks.DEEPSLATE_TILES, Blocks.CRACKED_DEEPSLATE_TILES, Blocks.TUFF_BRICKS, Blocks.CHISELED_TUFF_BRICKS,
        Blocks.RESIN_BRICKS, Blocks.CHISELED_RESIN_BRICKS, Blocks.PRISMARINE_BRICKS,
        Blocks.POLISHED_BLACKSTONE_BRICKS, Blocks.CRACKED_POLISHED_BLACKSTONE_BRICKS,
        Blocks.NETHER_BRICKS, Blocks.CRACKED_NETHER_BRICKS, Blocks.CHISELED_NETHER_BRICKS, Blocks.RED_NETHER_BRICKS,
        Blocks.END_STONE_BRICKS, Blocks.QUARTZ_BRICKS);

    // Block states own immutable occlusion shapes. Classify a partial state's boxes once on the client thread.
    private static final IdentityHashMap<BlockState, Boolean> INSET_TOPS = new IdentityHashMap<>();
    private static final int[] MAP_REFLECTANCE = new int[256];

    static {
        for (int code = 0; code < MAP_REFLECTANCE.length; code++) {
            float linear = ToneMapping.srgbToLinear(code / 255.0f);
            // Map colors approximate terrain reflectance. Lift midtones and keep the
            // endpoints so the transport core can apply its normal absorption cap.
            float reflectance = linear * (1 + 0.6f * (1 - linear));
            MAP_REFLECTANCE[code] = Math.round(255 * ToneMapping.linearToSrgb(reflectance));
        }
    }

    // Visit the closest sections first and catch up over several ticks after teleports.
    private static final int[] CAPTURE_ORDER = IntStream.range(0, SLOT_COUNT).boxed()
        .sorted(Comparator.comparingInt(ShadowVolume::distanceFromCenter))
        .mapToInt(Integer::intValue).toArray();

    private final Section[] sections = new Section[SLOT_COUNT];
    private final boolean[] captureDirty = new boolean[SLOT_COUNT];
    private final boolean[] awaitingLight = new boolean[SLOT_COUNT];
    private final boolean[] transportDirty = new boolean[SLOT_COUNT];
    private final java.util.BitSet editableCells = new java.util.BitSet(SLOT_COUNT);
    private final java.util.BitSet editableTops = new java.util.BitSet(SLOT_COUNT);

    // A packet can change thousands of blocks in one section between renders.
    // Once the capture hands references to a worker, its arrays become immutable.
    void sealTransportEdits() {
        editableCells.clear();
        editableTops.clear();
    }
    private final boolean[] uploadDirty = new boolean[SLOT_COUNT];
    private final LightEnclosure enclosure = new LightEnclosure();
    private ClientLevel level;
    private SectionPos origin;
    private boolean trackLights;
    private boolean trackTransport;
    private int sourceCount;
    private boolean lightGridDirty = true;

    // shapes: for each cell two bytes, the number of its shape and one, or nothing; null without shaped cells.
    private record Section(byte[] blocks, byte[] columnMasks, byte[] shapes, List<Source> sources, boolean hasLantern,
                           TransportSection transport) {}

    /**
     * A section's transport materials, heights and lights. The far capture holds tens of thousands of these
     * (at a render distance of 32 chunks about 54 000, 0.9 GB as arrays of ints, and the heap of 3 GB was
     * full), so the sections it reads itself are packed: {@code cells} is null, {@code palette} lists the
     * materials the section holds and {@code index} has for each cell its place in that list (see
     * {@link #pack}), in 1, 2, 4 or 8 bits: 2 to the power {@code bits}, the fewest that count the list, low
     * bits first in a byte. The near field's sections are never packed: it reads and edits {@code cells} in place.
     */
    record TransportSection(int[] cells, int[] tops, List<Source> sources, byte[] index, int[] palette, int bits) {
        TransportSection { sources = List.copyOf(sources); }
        TransportSection(int[] cells, int[] tops, List<Source> sources) { this(cells, tops, sources, null, null, 0); }

        /** Packed when the section holds at most 256 materials; else the cells as they are. */
        static TransportSection pack(int[] cells, int[] tops, List<Source> sources) {
            int[] palette = new int[16];
            byte[] index = new byte[cells.length];
            int count = 0, last = 0, lastAt = -1;
            for (int i = 0; i < cells.length; i++) {
                int cell = cells[i];
                if (lastAt < 0 || cell != last) {
                    int at = 0;
                    while (at < count && palette[at] != cell) at++;
                    if (at == count) {
                        if (count == 256) return new TransportSection(cells, tops, sources);
                        if (count == palette.length) palette = Arrays.copyOf(palette, 2 * count);
                        palette[count++] = cell;
                    }
                    last = cell; lastAt = at;
                }
                index[i] = (byte) lastAt;
            }
            int bits = count <= 2 ? 0 : count <= 4 ? 1 : count <= 16 ? 2 : 3;
            if (bits < 3) {
                // Cells a byte, and the bits of one.
                int each = 8 >> bits, width = 1 << bits;
                byte[] narrow = new byte[(cells.length + each - 1) / each];
                for (int i = 0; i < cells.length; i++) narrow[i / each] |= (byte) (index[i] << i % each * width);
                index = narrow;
            }
            return new TransportSection(null, tops, sources, index, Arrays.copyOf(palette, count), bits);
        }

        boolean packed() { return index != null; }
        private int cellCount() { return index != null ? index.length << 3 - bits : cells.length; }
        int cell(int at) {
            if (index == null) return cells[at];
            int toByte = 3 - bits;
            return palette[index[at >> toByte] >> ((at & (1 << toByte) - 1) << bits) & (1 << (1 << bits)) - 1];
        }
        /** The cells as an array of their own, which the caller may change. */
        int[] unpacked() {
            if (index == null) return cells.clone();
            int[] result = new int[index.length << 3 - bits];
            for (int i = 0; i < result.length; i++) result[i] = cell(i);
            return result;
        }
        /** Whether any cell satisfies the test; a packed section asks its few materials. */
        boolean anyCell(java.util.function.IntPredicate test) {
            for (int cell : index != null ? palette : cells) if (test.test(cell)) return true;
            return false;
        }
        /** Whether both hold the very same arrays of cells. */
        boolean sharesCells(TransportSection other) {
            return index != null ? index == other.index && palette == other.palette : other.index == null && cells == other.cells;
        }
        boolean sameCells(TransportSection other) {
            if (sharesCells(other)) return true;
            if (index == null && other.index == null) return Arrays.equals(cells, other.cells);
            int length = cellCount();
            if (length != other.cellCount()) return false;
            for (int i = 0; i < length; i++) if (cell(i) != other.cell(i)) return false;
            return true;
        }
        /** This section's cells with other heights and lights. */
        TransportSection with(int[] tops, List<Source> sources) {
            return new TransportSection(cells, tops, sources, index, palette, bits);
        }
        /** This section with one cell changed, in arrays of its own. */
        TransportSection withCell(int at, int cell, int[] tops, List<Source> sources) {
            int[] changed = unpacked();
            changed[at] = cell;
            // Packed again whole: the change may bring a material that needs more bits a cell, or the 257th.
            return index == null ? new TransportSection(changed, tops, sources) : pack(changed, tops, sources);
        }
        TransportSection reuseGeometry(TransportSection other) {
            if (other == null || !sameCells(other) || !Arrays.equals(tops, other.tops)) return this;
            return sources.equals(other.sources) ? other : other.with(other.tops, sources);
        }
    }

    private static final TransportSection OPEN_AIR;
    static {
        int[] tops = new int[256];
        Arrays.fill(tops, Integer.MIN_VALUE);
        OPEN_AIR = new TransportSection(new int[4096], tops, List.of());
    }

    void copyTransportColumn(int x, int y, int z, int height, TransportSection[] target, int offset, int stride) {
        int min = 0, max = -1;
        if (trackTransport && origin != null && contains(origin, x, origin.y(), z)) {
            min = Math.max(origin.y(), level.getMinSectionY());
            max = Math.min(origin.y() + HEIGHT - 1, level.getMaxSectionY());
        }
        OpenAirSections.copyColumn(this, x, y, z, height, min, max, OPEN_AIR, target, offset, stride);
    }

    /** A section the volume has a place for once its tick has followed this camera, as against
     * one outside it or outside the world. While copyTransportColumn gives null for such a
     * section it is still to be read. The volume moves on the client tick; a frame drawn after
     * a teleport and before that tick sees the old box, and must not take the new one for empty. */
    static boolean followsTransport(ClientLevel level, BlockPos camera, int x, int y, int z) {
        int dx = x - (camera.getX() >> 4) + WIDTH / 2, dy = y - (camera.getY() >> 4) + HEIGHT / 2;
        int dz = z - (camera.getZ() >> 4) + WIDTH / 2;
        return dx >= 0 && dx < WIDTH && dy >= 0 && dy < HEIGHT && dz >= 0 && dz < WIDTH
            && y >= level.getMinSectionY() && y <= level.getMaxSectionY();
    }

    /** Borrow only an actual current captured coordinate, never a toroidal alias.
     * The caller seals transport edits before publishing these references. */
    TransportSection sharedTransport(ClientLevel expected, int x, int y, int z) {
        if (expected != level || !trackTransport || !contains(origin, x, y, z)) return null;
        return capturedSection(x, y, z);
    }

    @Override
    public TransportSection capturedSection(int x, int y, int z) {
        int slot = slot(x, y, z);
        var section = sections[slot];
        if (section == null || transportDirty[slot]) return null;
        // A lamp can change a section without changing its transport material or the heightmap.
        return captureDirty[slot] && section.transport() == OPEN_AIR ? null : section.transport();
    }

    @Override
    public int firstOpenSection(int x, int z) {
        var chunk = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
        if (chunk == null) return Integer.MAX_VALUE;
        int first = chunk.getSectionYFromSectionIndex(chunk.getHighestFilledSectionIndex() + 1);
        int limit = origin.y() + HEIGHT;
        if (first >= limit || !chunk.hasPrimedHeightmap(Heightmap.Types.MOTION_BLOCKING)) return Integer.MAX_VALUE;
        // Section contents and heightmaps arrive separately. Read existing tops without priming a new map.
        var tops = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.MOTION_BLOCKING);
        return OpenAirSections.firstOpen(first, limit, tops::getHighestTaken);
    }

    void transportChanged(ClientLevel changed, int x, int y, int z) {
        if (changed == level && contains(origin, x, y, z)) {
            transportDirty[slot(x, y, z)] = true;
            dirty(changed, x, y, z);
        }
    }

    /** Update the immutable transport image before the next draw. Occupancy, material and
     * source edits touch one voxel. Only its X/Z height can change in the other sections.
     * Regular capture still refreshes the unrelated shadow/lightmap channels on their tick. */
    void blockEdited(ClientLevel changed, BlockPos pos, GiScene.Edit edit) {
        int before = edit.before(), after = edit.after();
        boolean height = edit.height();
        if (changed != level || origin == null || !trackTransport) return;
        int sx = pos.getX() >> 4, sz = pos.getZ() >> 4, editedY = pos.getY() >> 4;
        if (!contains(origin, sx, origin.y(), sz)) return;
        var chunk = level.getChunkSource().getChunk(sx, sz, ChunkStatus.FULL, false);
        if (chunk == null) {
            transportColumnChanged(level, sx, sz);
            return;
        }
        int column = (pos.getX() & 15) + 16 * (pos.getZ() & 15);
        int cell = column + 256 * (pos.getY() & 15);
        int top = height ? chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, pos.getX() & 15, pos.getZ() & 15) : 0;
        for (int sy = origin.y(); sy < origin.y() + HEIGHT; sy++) {
            if (sy != editedY && !height) continue;
            int slot = slot(sx, sy, sz);
            var section = sections[slot];
            if (section == null || section.transport() == null || transportDirty[slot]) {
                transportChanged(level, sx, sy, sz);
                continue;
            }
            var old = section.transport();
            int[] cells = old.cells(), tops = old.tops();
            var sources = old.sources();
            if (sy == editedY) {
                if (cells[cell] != before && cells[cell] != after) {
                    // A previously unobserved change needs a complete new capture.
                    transportChanged(level, sx, sy, sz);
                    continue;
                }
                if (cells[cell] != after) {
                    if (!editableCells.get(slot)) cells = cells.clone();
                    editableCells.set(slot);
                    cells[cell] = after;
                }
                var source = edit.source();
                if (source != null || !sources.isEmpty()) {
                    var updated = new ArrayList<>(sources);
                    updated.removeIf(s -> s.x() == pos.getX() && s.y() == pos.getY() && s.z() == pos.getZ());
                    if (source != null) {
                        // capture() enumerates z, then x, then y. Keep the solver's
                        // floating-point source accumulation deterministic on recapture.
                        int at = 0;
                        while (at < updated.size() && sourceOrder(updated.get(at)) < sourceOrder(source)) at++;
                        updated.add(at, source);
                    }
                    if (!updated.equals(sources)) sources = List.copyOf(updated);
                }
            }
            int floor = (sy << 4) - 1;
            if (height && Math.clamp(tops[column], floor, floor + 16) != Math.clamp(top, floor, floor + 16)) {
                if (!editableTops.get(slot)) tops = tops.clone();
                editableTops.set(slot);
                tops[column] = top;
            }
            if (old.cells() != cells || old.tops() != tops || old.sources() != sources) {
                var patched = new TransportSection(cells, tops, sources);
                if (LIVE != null) LIVE.patch(old, patched, sy == editedY ? cell : -1, LIVE.edited);
                // The shadow grid owns its source list and consumes it when capture() runs.
                sections[slot] = new Section(section.blocks(), section.columnMasks(), section.shapes(), section.sources(), section.hasLantern(), patched);
            } else if (LIVE != null && sy == editedY && editableCells.get(slot)) {
                // Until sealTransportEdits(), further edits may mutate the same private array.
                LIVE.patch(old, old, cell, LIVE.edited);
            }
            if (sy == editedY || editableTops.get(slot)) dirty(level, sx, sy, sz);
        }
    }

    private static int sourceOrder(Source s) { return (s.z() & 15) * 256 + (s.x() & 15) * 16 + (s.y() & 15); }

    void transportColumnChanged(ClientLevel changed, int x, int z) {
        if (changed != level || origin == null) return;
        for (int y = origin.y(); y < origin.y() + HEIGHT; y++) transportChanged(changed, x, y, z);
    }

    SectionPos origin() {
        return origin;
    }

    byte[] data(int slot) {
        return sections[slot] == null ? null : sections[slot].blocks();
    }

    byte[] shapes(int slot) {
        return sections[slot] == null ? null : sections[slot].shapes();
    }

    byte[] columnMasks(int slot) {
        return sections[slot] == null ? null : sections[slot].columnMasks();
    }

    boolean takeUpload(int slot) {
        boolean dirty = uploadDirty[slot];
        uploadDirty[slot] = false;
        return dirty;
    }

    boolean belongsTo(ClientLevel candidate) {
        return level == candidate && origin != null;
    }

    boolean hasSources() {
        return sourceCount > 0;
    }

    boolean takeLightGridUpdate() {
        boolean dirty = lightGridDirty;
        lightGridDirty = false;
        return dirty;
    }

    List<Source> sources() {
        var result = new ArrayList<Source>();
        for (var section : sections) {
            if (section != null) {
                for (var source : section.sources()) {
                    if (source.spill() == Spill.VERTICAL && enclosure.enclosed(source.x(), source.y(), source.z(), this::spillCell)) {
                        source = new Source(source.x(), source.y(), source.z(), source.offsetX(), source.offsetY(),
                            source.offsetZ(), source.emission(), source.palette(), source.flame(), source.support(),
                            source.surface(), Spill.ENCLOSED_VERTICAL);
                    }
                    result.add(source);
                }
            }
        }
        return result;
    }

    private Cell spillCell(int x, int y, int z) {
        int sx = x >> 4, sy = y >> 4, sz = z >> 4;
        if (!contains(origin, sx, sy, sz)) {
            return Cell.SKYLIT_OR_UNKNOWN;
        }
        byte[] blocks = data(slot(sx, sy, sz));
        if (blocks == null) {
            return Cell.SKYLIT_OR_UNKNOWN;
        }
        int packed = blocks[2 * blockIndex(x & 15, y & 15, z & 15)] & 127;
        if (packed >= OPAQUE) {
            return Cell.OPAQUE;
        }
        return packed >> 2 >= 12 ? Cell.SKYLIT_OR_UNKNOWN : Cell.OPEN;
    }

    void clear() {
        if (origin == null) {
            return;
        }
        level = null;
        origin = null;
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            setSection(slot, null);
        }
    }

    void tick(ClientLevel next, BlockPos camera, boolean torchLight, boolean transport) {
        if (level != next) {
            clear();
            level = next;
        }
        if (torchLight != trackLights) {
            trackLights = torchLight;
            Arrays.fill(captureDirty, true);
            lightGridDirty = true;
        }
        if (transport != trackTransport) {
            trackTransport = transport;
            Arrays.fill(captureDirty, true);
            Arrays.fill(transportDirty, true);
        }
        int x = (camera.getX() >> 4) - WIDTH / 2;
        int y = (camera.getY() >> 4) - HEIGHT / 2;
        int z = (camera.getZ() >> 4) - WIDTH / 2;
        if (origin == null || origin.x() != x || origin.y() != y || origin.z() != z) {
            moveTo(SectionPos.of(x, y, z));
        }

        long deadline = System.nanoTime() + 1_000_000;
        int captured = 0;
        for (int offset : CAPTURE_ORDER) {
            x = origin.x() + offsetX(offset);
            y = origin.y() + offsetY(offset);
            z = origin.z() + offsetZ(offset);
            int slot = slot(x, y, z);
            if (awaitingLight[slot] && skyLightArrived(x, z)) {
                captureDirty[slot] = true;
            }
            if (!captureDirty[slot]) {
                continue;
            }
            captureDirty[slot] = false;
            var section = capture(x, y, z);
            // A chunk is announced before its light is installed, and installing it raises no light update.
            // A section read in between holds darkness: read it again once the light is there.
            awaitingLight[slot] = section != null && !skyLightArrived(x, z);
            setSection(slot, section);
            transportDirty[slot] = false;
            if (++captured == 24 || System.nanoTime() >= deadline) {
                break;
            }
        }
    }

    private boolean skyLightArrived(int x, int z) {
        return level.getChunkSource().getLightEngine().lightOnInColumn(SectionPos.getZeroNode(x, z));
    }

    void chunkChanged(ClientLevel changed, int x, int z) {
        transportColumnChanged(changed, x, z);
    }

    void dirty(ClientLevel changed, int x, int y, int z) {
        if (changed == level && contains(origin, x, y, z)) {
            captureDirty[slot(x, y, z)] = true;
        }
    }

    private void moveTo(SectionPos next) {
        for (int offset : CAPTURE_ORDER) {
            int x = next.x() + offsetX(offset);
            int y = next.y() + offsetY(offset);
            int z = next.z() + offsetZ(offset);
            if (!contains(origin, x, y, z)) {
                int slot = slot(x, y, z);
                setSection(slot, null);
                captureDirty[slot] = true;
            }
        }
        origin = next;
        lightGridDirty = true;
    }

    private void setSection(int slot, Section next) {
        editableCells.clear(slot);
        editableTops.clear(slot);
        var previous = sections[slot];
        var before = previous == null ? List.<Source>of() : previous.sources();
        var after = next == null ? List.<Source>of() : next.sources();
        sourceCount += after.size() - before.size();
        lightGridDirty |= !before.equals(after);
        byte[] previousBlocks = data(slot), previousShapes = shapes(slot);
        byte[] nextBlocks = next == null ? null : next.blocks();
        sections[slot] = next;
        if (!Arrays.equals(previousBlocks, nextBlocks) || !Arrays.equals(previousShapes, shapes(slot))) {
            uploadDirty[slot] = true;
            lightGridDirty |= sourceCount > 0 && lanternNearSection(slot);
        }
    }

    private boolean lanternNearSection(int changed) {
        // A source's 16-block receiver bound reaches only one section in either direction.
        // Matching wrapped slots may over-invalidate at the volume boundary.
        for (int y = offsetY(changed) - 1; y <= offsetY(changed) + 1; y++) {
            for (int z = offsetZ(changed) - 1; z <= offsetZ(changed) + 1; z++) {
                for (int x = offsetX(changed) - 1; x <= offsetX(changed) + 1; x++) {
                    var section = sections[slot(x, y, z)];
                    if (section != null && section.hasLantern()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static int blockIndex(int x, int y, int z) {
        return x + ((y & 3) << 4) + ((z + ((y >> 2) << 4)) << 6);
    }

    private Section capture(int x, int y, int z) {
        var chunk = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
        if (chunk == null || y < level.getMinSectionY() || y > level.getMaxSectionY()) {
            return null;
        }

        var section = chunk.getSection(y - level.getMinSectionY());
        var sky = level.getChunkSource().getLightEngine().getLayerListener(LightLayer.SKY);
        var light = sky.getDataLayerData(SectionPos.of(x, y, z));
        var cursor = new BlockPos.MutableBlockPos();
        var bytes = new byte[4096 * 2];
        var columnMasks = new byte[16 * 16 * 2];
        byte[] shapes = null;
        boolean empty = section.hasOnlyAir();
        byte[] evidence = LIVE != null && trackTransport && !empty ? new byte[4096] : null;
        int[] cells = !trackTransport ? null : empty ? OPEN_AIR.cells() : new int[4096];
        int[] tops = cells == null ? null : new int[256];
        boolean hasLights = (trackLights || cells != null) && !empty
            && section.maybeHas(state -> state.getLightEmission() > 0);
        List<Source> sources = hasLights ? new ArrayList<>() : List.of();
        boolean hasCasters = false;
        // X/Z fill a 16 x 16 plane. Four planes fit per row of 64 x 64 texture tiles.
        for (int oz = 0; oz < 16; oz++) {
            for (int ox = 0; ox < 16; ox++) {
                // Without a data layer, sky light is constant vertically within this section.
                int inherited = light == null
                    ? sky.getLightValue(cursor.set((x << 4) + ox, y << 4, (z << 4) + oz)) : 0;
                int solidMask = 0;
                if (tops != null) {
                    tops[ox + 16 * oz] = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, ox, oz);
                }
                for (int oy = 0; oy < 16; oy++) {
                    var state = empty ? null : section.getBlockState(ox, oy, oz);
                    int type = empty ? OTHER : material(state);
                    int emission = hasLights ? state.getLightEmission() : 0;
                    if (emission > 0) {
                        sources.add(TorchSources.from(state, (x << 4) + ox, (y << 4) + oy, (z << 4) + oz, emission));
                    }
                    boolean solid = type >= OPAQUE;
                    if (solid) {
                        solidMask |= 1 << oy;
                    }
                    hasCasters |= solid || type == LEAVES;
                    int skyLight = solid ? 0 : light == null ? inherited : light.get(ox, oy, oz);
                    int index = blockIndex(ox, oy, oz);
                    int shaped = 0;
                    if (cells != null && !empty) {
                        cursor.set((x << 4) + ox, (y << 4) + oy, (z << 4) + oz);
                        int material = transportMaterial(type, state, level, cursor);
                        cells[ox + 16 * (oz + 16 * oy)] = material;
                        if (LIVE != null) evidence[ox + 16 * (oz + 16 * oy)] = TerrainTrace.flag(state);
                        int number = solid || type == LEAVES || material == VoxelTransport.AIR ? -1 : liveShape(state, material);
                        if (number >= 0) {
                            if (shapes == null) shapes = new byte[4096 * 2];
                            shapes[2 * index] = (byte) (number + 1);
                            shapes[2 * index + 1] = (byte) ((number + 1) >> 8);
                            shaped = SHAPED_CELL;
                            hasCasters = true;
                        }
                    }
                    // Non-solid entries use two material bits and four sky bits. Solids start at 64.
                    bytes[2 * index] = (byte) (type | (skyLight << 2));
                    // Cleared atlas slots have no light data. Keep loaded darkness distinguishable from them.
                    bytes[2 * index + 1] = (byte) (CAPTURED | shaped | emission);
                }
                int column = 2 * (ox + 16 * oz);
                columnMasks[column] = (byte) solidMask;
                columnMasks[column + 1] = (byte) (solidMask >> 8);
            }
        }
        if (hasCasters) {
            bytes[0] |= HAS_CASTERS;
        }
        var immutableSources = List.copyOf(sources);
        TransportSection transport = null;
        if (empty && tops != null && OpenAirSections.entirelyAbove(y, tops)) {
            transport = OPEN_AIR;
        } else if (cells != null) {
            transport = new TransportSection(cells, tops, immutableSources);
            var previous = sections[slot(x, y, z)];
            if (previous != null) transport = transport.reuseGeometry(previous.transport());
            if (LIVE != null) LIVE.remember(transport, evidence);
        }
        return new Section(bytes, columnMasks, shapes, immutableSources,
            sources.stream().anyMatch(source -> source.spill() == Spill.VERTICAL), transport);
    }

    static int transportMaterial(BlockState state, ClientLevel level, BlockPos pos) {
        return transportMaterial(material(state), state, level, pos);
    }

    static int surfaceColor(BlockState state, BlockGetter level, BlockPos pos) {
        return state.getMapColor(level, pos).calculateARGBColor(MapColor.Brightness.HIGH) & 0xffffff;
    }

    private static int transportMaterial(int type, BlockState state, ClientLevel level, BlockPos pos) {
        return transportMaterial(type, state, level, pos, INSET_TOPS);
    }

    static int archivedTransportMaterial(BlockState state, IdentityHashMap<BlockState, Boolean> insets) {
        return transportMaterial(material(state), state, EmptyBlockGetter.INSTANCE, BlockPos.ZERO, insets);
    }

    private static int transportMaterial(int type, BlockState state, BlockGetter level, BlockPos pos,
                                         IdentityHashMap<BlockState, Boolean> insets) {
        if (type >= OPAQUE) {
            int rgb = surfaceColor(state, level, pos);
            int red = MAP_REFLECTANCE[(rgb >>> 16) & 255];
            int green = MAP_REFLECTANCE[(rgb >>> 8) & 255];
            int blue = MAP_REFLECTANCE[rgb & 255];
            return VoxelTransport.DIFFUSE | (red << 16) | (green << 8) | blue;
        }
        if (!state.getFluidState().isEmpty()) return VoxelTransport.BLOCKER;
        if (type == LEAVES) return VoxelTransport.LEAVES;
        int partial = partialMaterial(state);
        if (partial != VoxelTransport.AIR) return partial;
        if (!state.canOcclude()) return CASTERS.computeIfAbsent(state, ShadowVolume::caster);
        if (insets.computeIfAbsent(state, ShadowVolume::insetTop)) return VoxelTransport.INSET_TOP;
        return SHAPES.computeIfAbsent(state, ShadowVolume::shape);
    }

    private static final java.util.concurrent.ConcurrentHashMap<BlockState, Integer> SHAPES = new java.util.concurrent.ConcurrentHashMap<>();

    private static final IdentityHashMap<BlockState, Integer> LIVE_SHAPE_NUMBERS = new IdentityHashMap<>();
    private static final float[] WHOLE_CELL = {0, 0, 0, 1, 1, 1};

    /**
     * The number of the boxes that stand for a block in the trace of the live Sun, or -1 for a block it passes.
     * A block the solver stops rays at whole (tinted glass, a shape of too many boxes) is the whole cell; a
     * lower slab, which the solver takes for a cube, is its own box here. Water, ice and stained glass are
     * no boxes: their shade stays as solved.
     */
    private static int liveShape(BlockState state, int material) {
        int number = VoxelTransport.shapeNumber(material);
        if (number < 0) {
            if (material != VoxelTransport.BLOCKER && material != VoxelTransport.INSET_TOP
                && material != VoxelTransport.SHAPED || !state.getFluidState().isEmpty()) return -1;
            number = LIVE_SHAPE_NUMBERS.computeIfAbsent(state, key -> {
                var boxes = key.getOcclusionShape().toAabbs();
                boolean whole = material == VoxelTransport.BLOCKER || boxes.isEmpty() || boxes.size() > 8;
                return VoxelTransport.shapeNumber(VoxelTransport.shape(whole ? WHOLE_CELL : boxes(boxes)));
            });
        }
        return number < LIVE_SHAPES ? number : -1;
    }

    private static final java.util.concurrent.ConcurrentHashMap<BlockState, Integer> CASTERS = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * A block the game does not count as hiding its neighbours but that is still a thing in the way: iron
     * bars, a chain, a door, a chest, pointed dripstone. It stops light at the boxes one bumps into and is
     * not itself lit as a cube. Glass and its panes are clear, a block that gives light stays the open cell
     * its light shines from, and a barrier is not there to the eye.
     */
    private static int caster(BlockState state) {
        Block block = state.getBlock();
        if (state.getLightEmission() > 0 || block instanceof HalfTransparentBlock || state.is(Blocks.BARRIER)
            || block instanceof IronBarsBlock && state.getSoundType() == SoundType.GLASS) return VoxelTransport.AIR;
        var boxes = state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).toAabbs();
        if (boxes.isEmpty() || boxes.size() > 8) return VoxelTransport.AIR;
        // Dripstone and bamboo stand a little off centre, differently in each place; one answer serves the
        // block everywhere, so it is the centred one.
        var offset = state.getOffset(BlockPos.ZERO);
        return VoxelTransport.shape(boxes(boxes.stream().map(box -> box.move(-offset.x, -offset.y, -offset.z)).toList()), false);
    }

    /** The block's boxes for the ray caster: a fence stops a ray at its post and rails, not as a whole cube. */
    private static int shape(BlockState state) {
        var boxes = state.getOcclusionShape().toAabbs();
        if (boxes.isEmpty() || boxes.size() > 8) return VoxelTransport.SHAPED;
        return VoxelTransport.shape(boxes(boxes));
    }

    private static float[] boxes(List<net.minecraft.world.phys.AABB> boxes) {
        float[] values = new float[6 * boxes.size()];
        for (int i = 0; i < boxes.size(); i++) {
            var box = boxes.get(i);
            double[] v = {box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ};
            // A fence's collision reaches above its cell; what is drawn does not.
            for (int a = 0; a < 6; a++) values[6 * i + a] = (float) Math.clamp(v[a], 0, 1);
        }
        return values;
    }

    /** See-through full blocks that hold back part of the Sun, as leaves do. Plain glass stays clear and
     * tinted glass stops it. Stained glass also colours what it passes by its dye; the others do not. */
    private static int partialMaterial(BlockState state) {
        if (state.is(Blocks.TINTED_GLASS)) return VoxelTransport.BLOCKER;
        if (state.is(Blocks.ICE) || state.is(Blocks.FROSTED_ICE)) return VoxelTransport.ICE;
        if (state.is(Blocks.HONEY_BLOCK)) return VoxelTransport.HONEY;
        if (state.is(Blocks.SLIME_BLOCK)) return VoxelTransport.SLIME;
        if (state.getBlock() instanceof StainedGlassBlock glass) {
            return VoxelTransport.stainedGlass(glass.getColor().getTextureDiffuseColor());
        }
        return VoxelTransport.AIR;
    }

    private static boolean insetTop(BlockState state) {
        var boxes = state.getOcclusionShape().toAabbs();
        if (boxes.size() != 1) return false;
        var box = boxes.getFirst();
        return box.minX == 0 && box.maxX == 1 && box.minZ == 0 && box.maxZ == 1
            && box.minY == 0 && box.maxY > 0 && box.maxY < 1;
    }

    static int material(BlockState state) {
        if (state.isSolidRender()) {
            if (state.is(Blocks.GRASS_BLOCK) || state.is(BlockTags.MOSS_BLOCKS)) {
                return VEGETATED_SOLID;
            }
            if (state.is(BlockTags.DIRT) || state.is(Blocks.GRAVEL) || state.is(Blocks.MUD)) {
                return PUDDLE_EARTH;
            }
            if (state.is(BlockTags.SAND) || state.is(BlockTags.WOOL)
                || state.is(Blocks.MUDDY_MANGROVE_ROOTS) || state.is(Blocks.SOUL_SAND) || state.is(Blocks.SOUL_SOIL)) {
                return POROUS;
            }
            if (state.is(BlockTags.ICE) || state.is(BlockTags.COPPER) || state.is(Blocks.IRON_BLOCK)
                || state.is(Blocks.GOLD_BLOCK) || state.is(Blocks.NETHERITE_BLOCK)) {
                return LOW_ABSORPTION;
            }
            if (state.is(BlockTags.STONE_BRICKS) || PUDDLE_BRICK_BLOCKS.contains(state.getBlock())) {
                return PUDDLE_BRICK;
            }
            if (state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.PLANKS)
                || PUDDLE_STONE_BLOCKS.contains(state.getBlock())) {
                return PUDDLE_STONE;
            }
            return OPAQUE;
        }
        if (state.is(BlockTags.LEAVES)) {
            return LEAVES;
        }
        if (state.is(Blocks.DIRT_PATH) || state.is(Blocks.MUD)) {
            return POROUS_PARTIAL;
        }
        if (state.getBlock() instanceof VegetationBlock || state.is(Blocks.MOSS_CARPET)
            || state.is(Blocks.PALE_MOSS_CARPET) || state.is(Blocks.PALE_HANGING_MOSS) || state.is(Blocks.VINE)) {
            return PLANT;
        }
        return OTHER;
    }

    private static boolean contains(SectionPos min, int x, int y, int z) {
        return min != null && x >= min.x() && x < min.x() + WIDTH
            && y >= min.y() && y < min.y() + HEIGHT && z >= min.z() && z < min.z() + WIDTH;
    }

    private static int slot(int x, int y, int z) {
        return Math.floorMod(x, WIDTH) + WIDTH * (Math.floorMod(z, WIDTH) + WIDTH * Math.floorMod(y, HEIGHT));
    }

    private static int offsetX(int offset) {
        return offset % WIDTH;
    }

    private static int offsetY(int offset) {
        return offset / (WIDTH * WIDTH);
    }

    private static int offsetZ(int offset) {
        return offset / WIDTH % WIDTH;
    }

    private static int distanceFromCenter(int offset) {
        return Math.abs(offsetX(offset) - WIDTH / 2) + Math.abs(offsetY(offset) - HEIGHT / 2)
            + Math.abs(offsetZ(offset) - WIDTH / 2);
    }
}
