"""Run the near and coarse terrain receiver searches on a synthetic vertical column."""
from enum import IntFlag
from math import isclose
import re
from probe import HEADER, dispatch, shader


class Case(IntFlag):
    BLACK_FLOOR = 1
    BLACK_ROOF = 2
    NO_ATLAS = 4
    CLEARED = 8
    PENDING_CELL = 16
    PENDING_TILE = 32
    FROM_ROOF = 64
    FROM_FLOOR = 128
    OUTSIDE_NEAR = 256
    LOWER_EDGE = 512
    PARTIAL_FLOOR = 1024
    BOTTOM = 2048
    EMITTER = 4096


def source(rows):
    # Leave both search loops, face orientation, coverage, validity and display
    # handoff intact. Replace fragment derivatives, atlas storage and live rays.
    gi = re.sub(r"layout\(location = \d+\) in ", "", shader("gi_terrain.glsl"))
    gi = re.sub(r"layout\(std140\) uniform LanternGi \{(.*?)\};", r"\1", gi, flags=re.S)
    gi = gi.replace("normalize(cross(dFdx(lanternGiPosition), dFdy(lanternGiPosition)))", "cardNormal")
    gi = re.sub(r"texelFetch\((LanternRadiance(?:Valid)?), ", r"read\1(", gi)
    split = gi.index("ivec3 lanternGiSlot(")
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
    switches = "".join(f"const int {case.name} = {int(case)};\n" for case in Case)
    return HEADER + switches + """
#define LANTERN_EDGE_BLOCKS 3.0
#define LANTERN_FULL_RADIUS 0.25
#define LANTERN_FAR_RADIUS 0.5
const ivec4 data[] = ivec4[](""" + ",\n".join(rows) + """);
""" + gi[:split] + """
vec3 cardNormal;
int ground, roof, separator, revoked, flags;
int masks, voxels;
bool merged;
float beamY;
vec4 receiverLight(int dy, int face) {
    if (face == 1 && dy == ground && ground != 0) return vec4((flags & BLACK_FLOOR) == 0 ? .25 : 0, 0, 0, 1);
    if (face == 0 && dy == roof && roof != 0) return vec4((flags & BLACK_ROOF) == 0 ? .5 : 0, 0, 0, 1);
    return vec4(0);
}
vec4 readLanternRadianceValid(ivec2 at, int lod) {
    if (revoked != 0 && at.y / 32 - int(GiCameraInDomain.y) == revoked)
        return vec4((flags & PENDING_CELL) == 0 ? 1.0 / 255.0 : 0.0);
    return vec4(1);
}
vec4 readLanternRadiance(ivec2 at, int lod) {
    if (at.x / 42 != 16 || (at.y & 31) != 16) return vec4(0);
    vec4 value = receiverLight(at.y / 32 - int(GiCameraInDomain.y), (at.x / 7) % 6);
    return at.x % 7 == 0 || at.x % 7 == 3 ? value : vec4(0);
}
vec4 readWorld(ivec2 at) {
    if (at.y < 1536) {
        voxels++;
        int material = (flags & EMITTER) != 0 ? 129 : 128;
        return vec4(0, (flags & CLEARED) == 0 ? material / 255.0 : 0.0, 0, 0);
    }
    masks++;
    // The middle section wraps from slot 5 to 0. Decode the physical
    // coordinates rather than returning the correct column for every texel.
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
""" + world + shader("display_mapping.glsl") + coarse + gi[split:] + """
void main() {
    int id = int(gl_GlobalInvocationID.x);
    ivec4 sampleData = data[id & ~1], options = data[id | 1];
    int y = sampleData.x;
    ground = sampleData.y;
    roof = sampleData.z;
    separator = sampleData.w;
    revoked = options.x;
    flags = options.y;
    merged = options.z != 0;
    bool wall = options.w == 4 || options.w == 5;
    cardNormal = options.w == 0 ? vec3(.70710678, 0, .70710678)
        : options.w == 1 ? vec3(.70710678, 0, -.70710678)
        : wall ? vec3(1, 0, 0)
        : vec3(0, options.w == 2 ? 1 : -1, 0);
    float distanceX = (id & 1) == 0 ? 6.0 : 24.5;
    lanternGiPosition = vec3(-distanceX, -.5 * cardNormal.y, 0);
    GiCameraInDomain = vec4(16.5 + distanceX, 16.5, 16.5, 0);
    if ((flags & OUTSIDE_NEAR) != 0) GiCameraInDomain.x = 36.5 + distanceX;
    if ((flags & LOWER_EDGE) != 0) GiCameraInDomain.y = 1.5;
    if ((flags & BOTTOM) != 0) GiCameraInDomain.y = .5;
    GiOptions = ivec4(32, 0, 0, 0);
    GiLiveCamera = vec4(40.5 + distanceX, 32.5 + (y & 15), 40.5, (flags & NO_ATLAS) == 0 ? 1 : 0);
    GiLiveAtlas = ivec4(6, 4, 6, 0);
    GiPrimary = GiBeam = GiSkyLight = GiCollarBefore = GiCollarAfter = vec4(0);
    CoarseCamera = ivec4(32, y, 350, 0);
    CoarseOrigin = ivec4(0, -8, 0, 500);
    CoarseLevelOrigin = ivec4(0, -8, 0, int(merged));
    CoarseGrid = CoarseLevelGrid = ivec4(32, 32, 32, 0);
    CoarseFraction = vec4(0, .5, .5, 0);
    if (options.w == 4) {
        // A flush wall. Shape 5 has the same normal half a block inside.
        GiCameraInDomain.x += .5;
        CoarseFraction.x += .5;
    }
    CoarsePrimary = CoarseSkyLight = CoarseBeam = vec4(0);
    LanternReceiver hit;
    masks = voxels = 0;
    beamY = 0;
    vec3 value;
    if ((id & 1) == 0) value = lanternDiffuse(vec3(1), hit);
    else value = lanternCoarseValue(vec3(1), cardNormal, lanternGiPosition, 0, hit);
    // Keep black hits, mesh fallbacks, partial displays, support normals
    // and different amounts of lamp light distinguishable in one float.
    result[id] = 1000 * hit.state + 100 * hit.shown + 10 * beamY + 4 * value.r;
    // A pending first floor still allows a later hit. Revocation stops even
    // when the first floor has no receiver in the table.
    bool firstDone = revoked == -1 ? (flags & PENDING_CELL) == 0 : ground == -1;
    bool skip = options.w >= 2 || (flags & NO_ATLAS) != 0
        || ((id & 1) == 0 && ((flags & OUTSIDE_NEAR) != 0 || firstDone));
    if (wall) {
        // A wall missing its own receiver checks the material before borrowing.
        if (masks != 0 || voxels != 1) result[id] = -1;
    } else if (masks > 2 || voxels > 1 || (skip && masks + voxels != 0))
        result[id] = -10 * masks - voxels;
}
"""


def run(settled=False):
    rows, expected = [], []
    floor, ceiling, missing, pending, revoked = 3111, 3092, 0, 1000, 2100

    def add(name, y, below, above, target, *, barrier=0, revoke=0, flags=0, merged=False, coarse=None, shape=0):
        rows.extend((f"ivec4({y}, {below}, {above}, {barrier})",
                     f"ivec4({revoke}, {int(flags)}, {int(merged)}, {shape})"))
        expected.extend([(name, "near", target), (name, "coarse", target if coarse is None else coarse)])

    # The roof and floor of the dripstone room are at y=165 and 159.
    # Keep an already solved floor even where a ceiling is now in reach.
    for height in range(1, 5):
        add(f"cane {height}", 159 + height, -height, 0, floor)
        add(f"rising dripstone {height}", 159 + height, -height, 6 - height, floor, shape=1)
        add(f"hanging dripstone {height}", 165 - height, 0, height, ceiling, shape=1)
        add(f"room {height}", 165 - height, height - 6, height, ceiling if height == 1 else floor)
        add(f"roof across tile {height}", 64 - height, 0, height, ceiling)
        add(f"floor across tile {height}", 63 + height, -height, 0, floor)
        for y in range(-16, 0):
            add(f"floor {height} at {y}", y, -height, 0, floor)
            add(f"ceiling {height} at {y}", y, 0, height, ceiling)
    for barrier in range(1, 4):
        add(f"floor separator {barrier}", 160, -4, 0, missing, barrier=-barrier)
        add(f"roof separator {barrier}", 175, 0, 4, missing, barrier=barrier)
        add(f"ceiling despite blocked floor {barrier}", 160, -4, 3, ceiling, barrier=-barrier)
    add("solid top", 160, -1, 1, floor, shape=2)
    add("solid underside", 164, -1, 1, ceiling, shape=3)
    add("black solid top", 160, -1, 1, 3110, flags=Case.BLACK_FLOOR, shape=2)
    add("black solid underside", 164, -1, 1, 3090, flags=Case.BLACK_ROOF, shape=3)
    for shape, name in [(4, "flush wall"), (5, "shaped wall")]:
        add(name + " borrows ground", 160, -2, 0, 3101, shape=shape)
        add(name + " skips revoked fallback", 160, -2, 0, 3101, shape=shape, revoke=-1)
        add(name + " keeps emitter", 160, -2, 0, missing, shape=shape, flags=Case.EMITTER)
    add("floor behind unsolved solid", 160, -2, 0, missing, barrier=-1)
    add("black floor before ceiling", 160, -2, 1, 3110, flags=Case.BLACK_FLOOR)
    add("black distant floor before ceiling", 160, -4, 1, 3110, flags=Case.BLACK_FLOOR)
    add("black roof", 175, 0, 4, 3090, flags=Case.BLACK_ROOF)
    add("nothing in range", 160, -5, 5, missing)
    add("revoked floor", 160, -4, 1, revoked, revoke=-4, coarse=floor)
    add("revoked ceiling", 175, 0, 4, revoked, revoke=4, coarse=ceiling)
    add("revoked below", 160, -4, 1, revoked, revoke=-1, coarse=floor)
    add("revoked behind separator", 160, -2, 3, ceiling, barrier=-1, revoke=-2)
    add("pending first then second", 160, -2, 1, floor, revoke=-1, flags=Case.PENDING_CELL)
    add("pending first then ceiling", 160, -1, 3, ceiling, revoke=-1, flags=Case.PENDING_CELL, coarse=floor)
    add("pending first then miss", 160, 0, 0, pending, revoke=-1, flags=Case.PENDING_CELL, coarse=missing)
    add("pending floor", 160, -4, 0, pending, revoke=-4, flags=Case.PENDING_CELL, coarse=floor)
    add("pending roof", 175, 0, 4, pending, revoke=4, flags=Case.PENDING_CELL, coarse=ceiling)
    add("pending tile", 175, 0, 4, ceiling, flags=Case.PENDING_TILE, coarse=pending)
    add("no occupancy", 160, -3, 1, missing, flags=Case.NO_ATLAS)
    add("old second hit without occupancy", 160, -2, 1, 3101, flags=Case.NO_ATLAS)
    add("old second hit on a partial floor", 160, -2, 1, floor, flags=Case.PARTIAL_FLOOR)
    add("no extension to a partial floor", 160, -3, 1, ceiling, flags=Case.PARTIAL_FLOOR)
    add("outside near domain", 160, -4, 0, missing, flags=Case.OUTSIDE_NEAR, coarse=floor)
    add("lower collar sees ceiling", 160, 0, 3, 3042, flags=Case.LOWER_EDGE, coarse=ceiling)
    # At y=.5 even the first floor is out of bounds. The three-block collar
    # shows smoothstep(0, 3, .5) = 2/27 of the solved ceiling here.
    add("bottom cell sees ceiling", 160, 0, 3, 3000 + 100 * 2 / 27 - 8, flags=Case.BOTTOM, coarse=ceiling)
    add("cleared section", 160, -4, 0, missing, flags=Case.CLEARED)
    add("cleared before roof", 175, 0, 4, missing, flags=Case.CLEARED)
    add("cleared same section", 168, -4, 4, missing, flags=Case.CLEARED)
    add("merged ground", 163, -4, 0, floor, merged=True)
    add("merged roof", 161, 0, 4, ceiling, merged=True)
    add("merged first solid", 164, -3, 0, missing, barrier=-2, merged=True)
    add("merged separator", 163, -3, 0, missing, barrier=-1, merged=True)
    # The previous table may have borrowed the opposite face. The half
    # exchange must carry both values even when the previous one was black.
    add("roof to floor", 162, -3, 3, floor, flags=Case.FROM_ROOF, coarse=3091.5)
    add("black roof to floor", 162, -3, 3, floor, flags=Case.FROM_ROOF | Case.BLACK_ROOF, coarse=3090.5)
    add("floor to roof", 162, -3, 3, floor, flags=Case.FROM_FLOOR, coarse=3111.5)
    add("black floor to roof", 162, -3, 3, 3110, flags=Case.FROM_FLOOR | Case.BLACK_FLOOR, coarse=3111)
    code = source(rows)
    if settled:
        code = code.replace(HEADER, HEADER + "#define LANTERN_GI_SETTLED\n")
    results = dispatch(code, len(expected))
    failed = [(name, path, target, value) for (name, path, target), value in zip(expected, results)
              if not isclose(target, value, abs_tol=.001)]
    assert not failed, (len(failed), len(expected), failed)
    print(f"{len(expected)} near and coarse receiver samples passed ({'settled' if settled else 'history'})")


if __name__ == "__main__":
    run()
    run(settled=True)
