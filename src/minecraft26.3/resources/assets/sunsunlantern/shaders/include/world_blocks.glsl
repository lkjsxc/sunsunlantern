uniform sampler2D WorldBlocks;

const ivec3 SECTION_COUNTS = ivec3(8, 6, 8);
const int OPAQUE = 64;

bool inVolume(ivec3 cell) {
    return all(greaterThanEqual(cell, ivec3(0))) && all(lessThan(cell, 16 * SECTION_COUNTS));
}

int worldSectionSlot(ivec3 cell, ivec3 atlasOffset) {
    ivec3 section = ((cell >> 4) + atlasOffset) % SECTION_COUNTS;
    return section.x + SECTION_COUNTS.x * (section.z + SECTION_COUNTS.z * section.y);
}

ivec2 worldVoxel(ivec3 cell, ivec3 atlasOffset) {
    ivec3 local = cell & 15;
    int slot = worldSectionSlot(cell, atlasOffset);
    ivec2 tile = ivec2(slot & 15, slot >> 4) << 6;
    ivec2 texel = tile + ivec2(local.x + ((local.y & 3) << 4), local.z + ((local.y >> 2) << 4));
    return ivec2(texelFetch(WorldBlocks, texel, 0).rg * 255.0 + 0.5);
}

// One bit for each solid block, bottom first. The caller checks the section bounds.
uint worldSolidColumn(ivec3 cell, ivec3 atlasOffset) {
    int slot = worldSectionSlot(cell, atlasOffset);
    ivec2 tile = (ivec2(slot & 63, slot >> 6) << 4) + ivec2(0, 1536);
    uvec2 bytes = uvec2(texelFetch(WorldBlocks, tile + (cell.xz & 15), 0).rg * 255.0 + 0.5);
    return bytes.x | (bytes.y << 8);
}

int blockSkylight(int packed) {
    int data = packed & 127;
    return data < OPAQUE ? data >> 2 : 0;
}
