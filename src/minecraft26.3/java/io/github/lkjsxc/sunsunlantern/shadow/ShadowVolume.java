package io.github.lkjsxc.sunsunlantern.shadow;

import java.util.Arrays;
import java.util.Comparator;
import java.util.stream.IntStream;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LightLayer;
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
    private static final int OPAQUE = 2;
    private static final int LEAVES = 3;
    private static final int VEGETATED_SOLID = 4;
    private static final int POROUS = 5;
    private static final int LOW_ABSORPTION = 6;
    private static final int POROUS_PARTIAL = 7;
    private static final int HAS_CASTERS = 8;

    // Visit the closest sections first and catch up over several ticks after teleports.
    private static final int[] CAPTURE_ORDER = IntStream.range(0, SLOT_COUNT).boxed()
        .sorted(Comparator.comparingInt(ShadowVolume::distanceFromCenter))
        .mapToInt(Integer::intValue).toArray();

    private final byte[][] sections = new byte[SLOT_COUNT][];
    private final boolean[] captureDirty = new boolean[SLOT_COUNT];
    private final boolean[] uploadDirty = new boolean[SLOT_COUNT];
    private ClientLevel level;
    private SectionPos origin;

    SectionPos origin() {
        return origin;
    }

    byte[] data(int slot) {
        return sections[slot];
    }

    boolean takeUpload(int slot) {
        boolean dirty = uploadDirty[slot];
        uploadDirty[slot] = false;
        return dirty;
    }

    boolean belongsTo(ClientLevel candidate) {
        return level == candidate && origin != null;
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

    void tick(ClientLevel next, BlockPos camera) {
        if (level != next) {
            clear();
            level = next;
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
    }

    private void setSection(int slot, byte[] data) {
        if (!Arrays.equals(sections[slot], data)) {
            sections[slot] = data;
            uploadDirty[slot] = true;
        }
    }

    private byte[] capture(int x, int y, int z) {
        var chunk = level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
        if (chunk == null || y < level.getMinSectionY() || y > level.getMaxSectionY()) {
            return null;
        }

        var section = chunk.getSection(y - level.getMinSectionY());
        var sky = level.getChunkSource().getLightEngine().getLayerListener(LightLayer.SKY);
        var light = sky.getDataLayerData(SectionPos.of(x, y, z));
        var cursor = new BlockPos.MutableBlockPos();
        var bytes = new byte[4096];
        boolean empty = section.hasOnlyAir();
        boolean hasCasters = false;
        // X/Z fill a 16 x 16 plane. Four planes fit per row of 64 x 64 texture tiles.
        for (int oz = 0; oz < 16; oz++) {
            for (int ox = 0; ox < 16; ox++) {
                // Without a data layer, sky light is constant vertically within this section.
                int inherited = light == null
                    ? sky.getLightValue(cursor.set((x << 4) + ox, y << 4, (z << 4) + oz)) : 0;
                for (int oy = 0; oy < 16; oy++) {
                    int type = empty ? OTHER : material(section.getBlockState(ox, oy, oz));
                    boolean solid = type == OPAQUE || type == VEGETATED_SOLID || type == POROUS || type == LOW_ABSORPTION;
                    hasCasters |= solid || type == LEAVES;
                    int skyLight = solid ? 0 : light == null ? inherited : light.get(ox, oy, oz);
                    int index = ox + ((oy & 3) << 4) + ((oz + ((oy >> 2) << 4)) << 6);
                    bytes[index] = (byte) (type | (skyLight << 4));
                }
            }
        }
        if (hasCasters) {
            bytes[0] |= HAS_CASTERS;
        }
        return bytes;
    }

    static int material(BlockState state) {
        if (state.isSolidRender()) {
            if (state.is(Blocks.GRASS_BLOCK) || state.is(BlockTags.MOSS_BLOCKS)) {
                return VEGETATED_SOLID;
            }
            if (state.is(BlockTags.DIRT) || state.is(BlockTags.SAND) || state.is(BlockTags.WOOL)
                || state.is(Blocks.GRAVEL) || state.is(Blocks.MUD)
                || state.is(Blocks.MUDDY_MANGROVE_ROOTS) || state.is(Blocks.SOUL_SAND) || state.is(Blocks.SOUL_SOIL)) {
                return POROUS;
            }
            if (state.is(BlockTags.ICE) || state.is(BlockTags.COPPER) || state.is(Blocks.IRON_BLOCK)
                || state.is(Blocks.GOLD_BLOCK) || state.is(Blocks.NETHERITE_BLOCK)) {
                return LOW_ABSORPTION;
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
