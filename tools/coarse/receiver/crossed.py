"""Check coarse crossed-card lighting against exact receiver and history values."""
import re
import struct
from enum import IntFlag, auto
from probe import HEADER, read_buffer, shader


class Case(IntFlag):
    BLACK_FLOOR = auto()
    BLACK_ROOF = auto()
    NO_ATLAS = auto()
    CLEARED = auto()
    PENDING_TILE = auto()
    FROM_ROOF = auto()
    FROM_FLOOR = auto()
    PARTIAL_FLOOR = auto()


def source(rows):
    # Run the real section addressing, marker, search and exchange. Substitute
    # synthetic column texels, directory entries and lamp-only receivers.
    world = shader("world_blocks.glsl").replace("packed", "word")
    world = re.sub(r"texelFetch\(WorldBlocks, (.*?), 0\)", r"readWorld(\1)", world)
    coarse = re.sub(r"layout\(std140\) uniform LanternCoarse \{(.*?)\};", r"\1",
                    shader("coarse_diffuse.glsl"), flags=re.S)
    start = coarse.index("// The texel of a table")
    end = coarse.index("// The face's own tile")
    coarse = coarse[:start] + """
vec4 lanternCoarseTable(int detail, int row, ivec3 cell, int face, vec3 albedo, int mode) {
    int level = row == 2 ? 1 : 0;
    if (level != int(merged) || any(notEqual(cell.xz, ivec2(7, 350) >> level))) return vec4(0);
    if ((flags & FROM_ROOF) != 0 && face != (row == 0 ? 1 : 0)) return vec4(0);
    if ((flags & FROM_FLOOR) != 0 && face != (row == 0 ? 0 : 1)) return vec4(0);
    int dy = face == 1 ? ground : roof;
    if (dy == 0 || cell.y != (CoarseCamera.y + dy) >> level) return vec4(0);
    return receiverLight(dy, face);
}
ivec4 directory(ivec2 at) {
    int row = at.y >> 5;
    if ((flags & PENDING_TILE) != 0) return ivec4(0);
    if ((flags & (FROM_ROOF | FROM_FLOOR)) != 0 && row == 1) return ivec4(1, 512, 0, 1000);
    // With a single support, publish only its tile at x=7 and z=350.
    if (ground == 0 || roof == 0) {
        int level = row == 2 ? 1 : 0;
        int tileY = ((CoarseCamera.y + ground + roof) >> (6 + level)) & 15;
        if (at != ivec2((350 >> (6 + level)) * 32, 32 * row + 2 * tileY)) return ivec4(0);
    }
    return (row & 1) != 0 ? ivec4(0) : ivec4(row, 512, 0, 0);
}
// As in CoarseAtlas.reach, the marker extends just one cell below a face.
ivec3 lanternCoarseSlot(int mask, int row, ivec3 cube, int face, int group) {
    int level = row == 2 ? 1 : 0;
    int layers = 0;
    for (int i = 0; i < 8; i++) {
        int y = 8 * cube.y + i;
        int below = ((CoarseCamera.y + ground) >> level) - y;
        int above = ((CoarseCamera.y + roof) >> level) - y;
        if ((ground != 0 && below >= -5 && below <= 1) || (roof != 0 && above >= -5 && above <= 1))
            layers |= 1 << (16 + i);
    }
    return ivec3(0, 0, layers);
}
""" + coarse[end:]
    coarse = re.sub(r"texelFetch\(LanternCoarseKeys, (.*?), 0\)", r"directory(\1)", coarse)
    switches = "".join(f"const int {case.name} = {case.value};\n" for case in Case)
    return HEADER + switches + """
#define LANTERN_GI_TERRAIN
const ivec4 data[] = ivec4[](""" + ",\n".join(rows) + """);
vec3 lanternGiPosition;
vec2 lanternBlockSky = vec2(0);
vec4 GiLiveCamera;
const ivec4 GiLiveAtlas = ivec4(6, 4, 6, 0);
int ground, roof, separator, flags;
int masks, voxels;
bool merged;
float beamY;
vec4 receiverLight(int dy, int face) {
    if (face == 1 && dy == ground && ground != 0) return vec4((flags & BLACK_FLOOR) == 0 ? .25 : 0, 0, 0, 1);
    if (face == 0 && dy == roof && roof != 0) return vec4((flags & BLACK_ROOF) == 0 ? .5 : 0, 0, 0, 1);
    return vec4(0);
}
vec4 readWorld(ivec2 at) {
    if (at.y < 1536) {
        voxels++;
        return vec4(0, (flags & CLEARED) == 0 ? 128.0 / 255.0 : 0.0, 0, 0);
    }
    masks++;
    // The middle section wraps from slot 5 to 0. Check the physical
    // coordinates so a wrong address cannot silently read the same mask.
    if (at.x != 8 || (at.y & 15) != 8) return vec4(0);
    int bottom = (((at.y - 1536) / 16 + 2) % 6) * 16;
    if ((flags & CLEARED) != 0 && bottom == 32) return vec4(0);
    int bits = 0;
    for (int i = 0; i < 16; i++) {
        int dy = bottom + i - int(GiLiveCamera.y);
        bool floorSolid = dy == ground && (flags & PARTIAL_FLOOR) == 0;
        if (dy != 0 && (floorSolid || dy == roof || dy == separator)) bits |= 1 << i;
    }
    return vec4(bits & 255, bits >> 8, 0, 0) / 255.0;
}
vec3 lanternLiveCoverage(float v, float w, int r, vec3 s) { return vec3(1); }
vec3 lanternLiveBeam(vec3 f, vec3 lit, float h, vec3 p, vec3 t, vec2 w, vec3 b) {
    if (GiLiveCamera.w > 0.0) beamY = lit.y;
    return vec3(0);
}
""" + world + shader("display_mapping.glsl") + coarse + """
void main() {
    int id = int(gl_GlobalInvocationID.x);
    ivec4 sampleData = data[2 * id];
    ivec4 options = data[2 * id + 1];
    int y = sampleData.x;
    ground = sampleData.y;
    roof = sampleData.z;
    separator = sampleData.w;
    flags = options.x;
    merged = options.y != 0;
    vec3 normal = vec3(.70710678, 0, (id & 1) == 0 ? .70710678 : -.70710678);
    lanternGiPosition = vec3(-24.5, 0, 0);
    GiLiveCamera = vec4(65, 32.5 + (y & 15), 40.5, (flags & NO_ATLAS) == 0 ? 1 : 0);
    CoarseCamera = ivec4(32, y, 350, 0);
    CoarseOrigin = ivec4(0, -8, 0, 500);
    CoarseLevelOrigin = ivec4(0, -8, 0, int(merged));
    CoarseGrid = CoarseLevelGrid = ivec4(32, 32, 32, 0);
    CoarseFraction = vec4(0, .5, .5, 0);
    CoarsePrimary = CoarseSkyLight = CoarseBeam = vec4(0);
    LanternReceiver hit;
    masks = voxels = 0;
    beamY = 0;
    vec3 value = lanternCoarseValue(vec3(1), normal, lanternGiPosition, 0, hit);
    result[5 * id] = float(hit.state);
    result[5 * id + 1] = hit.shown;
    result[5 * id + 2] = value.r;
    result[5 * id + 3] = beamY;
    result[5 * id + 4] = float(lanternCoarseLookingBack);
    if (masks > 2 || voxels > 1) result[5 * id] = -1;
}
"""


def run():
    rows, expected = [], []
    # Each receiver returns state, displayed share, red radiance, the last
    # live lighting direction along Y and whether it read the prior table.
    missing = (0, 0, 0, 0, 0)
    floor = (3, 1, .25, 1, 0)
    roof = (3, 1, .5, -1, 0)

    def add(y, below, above, result, *, separator=0, flags=0, merged=False):
        rows.append(f"ivec4({y}, {below}, {above}, {separator}), ivec4({int(flags)}, {int(merged)}, 0, 0)")
        expected.append(result)

    # All possible support pairs. A floor has priority over a closer ceiling.
    for below in range(-4, 1):
        for above in range(5):
            add(160, below, above, floor if below else roof if above else missing)
    for height in range(1, 5):
        for y in [*range(-16, 0), 63 + height, 64 - height]:
            add(y, -height, 0, floor)
            add(y, 0, height, roof)
    for barrier in range(1, 4):
        add(160, -4, 0, missing, separator=-barrier)
        add(175, 0, 4, missing, separator=barrier)
        add(160, -4, 3, roof, separator=-barrier)
    add(160, -2, 0, missing, separator=-1)
    add(160, -4, 1, (3, 1, 0, 1, 0), flags=Case.BLACK_FLOOR)  # black floor wins
    add(175, 0, 4, (3, 1, 0, -1, 0), flags=Case.BLACK_ROOF)
    add(160, -5, 5, missing)
    add(175, 0, 4, (1, 0, 0, 0, 0), flags=Case.PENDING_TILE)
    add(160, -3, 1, missing, flags=Case.NO_ATLAS)  # outside the atlas
    add(160, -2, 1, (3, 1, .25, 0, 0), flags=Case.NO_ATLAS)
    add(160, -2, 1, floor, flags=Case.PARTIAL_FLOOR)  # partial floor
    add(160, -3, 1, roof, flags=Case.PARTIAL_FLOOR)
    add(160, -4, 0, missing, flags=Case.CLEARED)  # cleared section
    add(175, 0, 4, missing, flags=Case.CLEARED)
    add(163, -4, 0, floor, merged=True)
    add(161, 0, 4, roof, merged=True)
    add(164, -3, 0, missing, separator=-2, merged=True)
    add(163, -3, 0, missing, separator=-1, merged=True)
    # Half exchanges carry both hits, including a solved black predecessor.
    for flags, light, direction in [
        (Case.FROM_ROOF, .375, -1), (Case.FROM_ROOF | Case.BLACK_ROOF, .125, -1),
        (Case.FROM_FLOOR, .375, 1), (Case.FROM_FLOOR | Case.BLACK_FLOOR, .25, 1),
    ]:
        add(162, -3, 3, (3, 1, light, direction, 1), flags=flags)

    record = struct.Struct("5f")
    for settled in (False, True):
        code = source(rows)
        if settled:
            code = code.replace(HEADER, HEADER + "#define LANTERN_GI_SETTLED\n")
        values = read_buffer(code, len(rows), 5)
        for i, target in enumerate(expected):
            actual = values[record.size * i:record.size * (i + 1)]
            assert actual == record.pack(*target), (rows[i], record.unpack(actual), target)
    print(f"{len(rows)} coarse receiver byte comparisons passed in both variants")


if __name__ == "__main__":
    run()
