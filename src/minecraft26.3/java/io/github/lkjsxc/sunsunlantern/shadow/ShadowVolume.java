package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;

final class ShadowVolume {
    static final int WIDTH = 8;
    static final int HEIGHT = 6;
    static final int TILE_SIZE = 64;
    static final int ATLAS_COLUMNS = 16;
    static final int SLOT_COUNT = WIDTH * WIDTH * HEIGHT;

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

    // Visit the closest sections first and catch up over several ticks after teleports.
    private static final int[] CAPTURE_ORDER = IntStream.range(0, SLOT_COUNT).boxed()
        .sorted(Comparator.comparingInt(ShadowVolume::distanceFromCenter))
        .mapToInt(Integer::intValue).toArray();

    private final Section[] sections = new Section[SLOT_COUNT];
    private final boolean[] captureDirty = new boolean[SLOT_COUNT];
    private final boolean[] uploadDirty = new boolean[SLOT_COUNT];
    private ClientLevel level;
    private SectionPos origin;
    private boolean trackLights;
    private int sourceCount;
    private boolean lightGridDirty = true;

    private record Section(byte[] blocks, List<Source> sources) {}

    SectionPos origin() {
        return origin;
    }

    byte[] data(int slot) {
        return sections[slot] == null ? null : sections[slot].blocks();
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
                result.addAll(section.sources());
            }
        }
        return result;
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

    void tick(ClientLevel next, BlockPos camera, boolean torchLight) {
        if (level != next) {
            clear();
            level = next;
        }
        if (torchLight != trackLights) {
            trackLights = torchLight;
            Arrays.fill(captureDirty, true);
            lightGridDirty = true;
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
            if (!captureDirty[slot]) {
                continue;
            }
            captureDirty[slot] = false;
            setSection(slot, capture(x, y, z));
            if (++captured == 24 || System.nanoTime() >= deadline) {
                break;
            }
        }
    }

    void chunkChanged(ClientLevel changed, int x, int z) {
        if (changed != level || origin == null) {
            return;
        }
        for (int y = origin.y(); y < origin.y() + HEIGHT; y++) {
            dirty(changed, x, y, z);
        }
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
        var previous = sections[slot];
        var before = previous == null ? List.<Source>of() : previous.sources();
        var after = next == null ? List.<Source>of() : next.sources();
        sourceCount += after.size() - before.size();
        lightGridDirty |= !before.equals(after);
        byte[] previousBlocks = data(slot);
        byte[] nextBlocks = next == null ? null : next.blocks();
        uploadDirty[slot] |= !Arrays.equals(previousBlocks, nextBlocks);
        sections[slot] = next;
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
        var block = trackLights ? level.getChunkSource().getLightEngine().getLayerListener(LightLayer.BLOCK)
            .getDataLayerData(SectionPos.of(x, y, z)) : null;
        var bytes = new byte[4096 * 2];
        boolean hasLights = trackLights && !section.hasOnlyAir()
            && section.maybeHas(state -> state.getLightEmission() > 0);
        List<Source> sources = hasLights ? new ArrayList<>() : List.of();
        boolean empty = section.hasOnlyAir();
        boolean hasCasters = false;
        // X/Z fill a 16 x 16 plane. Four planes fit per row of 64 x 64 texture tiles.
        for (int oz = 0; oz < 16; oz++) {
            for (int ox = 0; ox < 16; ox++) {
                // Without a data layer, sky light is constant vertically within this section.
                int inherited = light == null
                    ? sky.getLightValue(cursor.set((x << 4) + ox, y << 4, (z << 4) + oz)) : 0;
                for (int oy = 0; oy < 16; oy++) {
                    var state = empty ? null : section.getBlockState(ox, oy, oz);
                    int type = empty ? OTHER : material(state);
                    int emission = hasLights ? state.getLightEmission() : 0;
                    if (emission > 0) {
                        sources.add(TorchSources.from(state, (x << 4) + ox, (y << 4) + oy, (z << 4) + oz, emission));
                    }
                    boolean solid = type >= OPAQUE;
                    hasCasters |= solid || type == LEAVES;
                    int skyLight = solid ? 0 : light == null ? inherited : light.get(ox, oy, oz);
                    int index = ox + ((oy & 3) << 4) + ((oz + ((oy >> 2) << 4)) << 6);
                    // Non-solid entries use two material bits and four sky bits. Solids start at 64.
                    bytes[2 * index] = (byte) (type | (skyLight << 2));
                    bytes[2 * index + 1] = (byte) ((block == null ? 0 : block.get(ox, oy, oz)) | (emission << 4));
                }
            }
        }
        if (hasCasters) {
            bytes[0] |= HAS_CASTERS;
        }
        return new Section(bytes, List.copyOf(sources));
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
