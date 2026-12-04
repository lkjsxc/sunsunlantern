package io.github.lkjsxc.sunsunlantern;

import io.github.lkjsxc.sunsunlantern.core.SunBounce;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

final class TerrainField {
    private static final int SECTION_FACES = 16 * 16 * 16 * SunBounce.FACES;
    static final TerrainField EMPTY = new TerrainField(new Long2ObjectOpenHashMap<>(), null);

    final Long2ObjectOpenHashMap<byte[]> sections;
    final LanternClient.BounceColor color;

    private TerrainField(Long2ObjectOpenHashMap<byte[]> sections, LanternClient.BounceColor color) {
        this.sections = sections;
        this.color = color;
    }

    static TerrainField from(byte[] data, BlockPos origin, int width, int height, int depth,
                             LanternClient.BounceColor color) {
        var sections = new Long2ObjectOpenHashMap<byte[]>();
        int offset = 0;
        for (int y = origin.getY(); y < origin.getY() + height; y++) {
            for (int z = origin.getZ(); z < origin.getZ() + depth; z++) {
                for (int x = origin.getX(); x < origin.getX() + width; x++) {
                    byte[] section = null;
                    for (int face = 0; face < SunBounce.FACES; face++) {
                        byte light = data[offset++];
                        if (light == 0) {
                            continue;
                        }
                        if (section == null) {
                            long key = SectionPos.asLong(x >> 4, y >> 4, z >> 4);
                            section = sections.computeIfAbsent(key, unused -> new byte[SECTION_FACES]);
                        }
                        section[index(x, y, z) + face] = light;
                    }
                }
            }
        }
        return new TerrainField(sections, color);
    }

    int light(BlockPos pos, int face) {
        byte[] section = sections.get(SectionPos.blockToSection(pos.asLong()));
        return section == null ? 0 : Byte.toUnsignedInt(section[index(pos.getX(), pos.getY(), pos.getZ()) + face]);
    }

    private static int index(int x, int y, int z) {
        return (((y & 15) * 16 + (z & 15)) * 16 + (x & 15)) * SunBounce.FACES;
    }
}
