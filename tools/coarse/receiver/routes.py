"""Exercise the coarse receiver priority order on headless Mesa. Run alongside probe.py."""
import re
from probe import HEADER, dispatch, shader


def candidates(shape, terrain, emitter):
    # A positive-X wall, crossed plant, inset top and shaped wall respectively.
    # A solved top on the cube vetoes using the ground, even if it is black.
    own, outside, inside = (8, 8, 5), (9, 8, 5), (7, 8, 5)
    top, below, deep = (8, 8, 1), (8, 7, 1), (8, 5, 1)
    if shape == 0:
        return [own, outside] + ([top, below] if terrain and not emitter else [])
    if shape == 1:
        return [below]
    if shape == 2:
        return [top, below]
    return [own] if emitter else [own, top, inside, below, deep]


def expected(shape, terrain, emitter, merged):
    for x, y, face in candidates(shape, terrain, emitter):
        veto = shape == 0 and face == 1 and y == 8
        for level in range(merged + 1):
            depths = 2 if y == 7 and shape != 2 else 1
            for depth in range(depths):
                yield 0 if veto else level * 10000 + (x >> level) * 100 + ((y >> level) - depth) * 10 + face


def run(terrain):
    source = HEADER + ("#define LANTERN_GI_TERRAIN\n" if terrain else "") + """
const vec3 lanternGiPosition = vec3(0);
vec2 lanternBlockSky;
const vec4 GiLiveCamera = vec4(0);
const ivec4 GiLiveAtlas = ivec4(0);
bool inVolume(ivec3 at) { return false; }
ivec2 worldVoxel(ivec3 at, ivec3 base) { return ivec2(0); }
uint worldSolidColumn(ivec3 at, ivec3 base) { return 0u; }
vec3 lanternLiveCoverage(float v, float w, int r, vec3 s) { return vec3(0); }
vec3 lanternLiveBeam(vec3 f, vec3 l, float h, vec3 p, vec3 t, vec2 w, vec3 b) { return vec3(0); }
int misses;
""" + shader("display_mapping.glsl")
    coarse = shader("coarse_diffuse.glsl")
    coarse = re.sub(r"layout\(std140\) uniform LanternCoarse \{(.*?)\};", r"\1", coarse, flags=re.S)
    # Return a unique lamp value for the first available cell after N misses.
    a = coarse.index("vec4 lanternCoarseCompleted(")
    b = coarse.index("vec4 lanternCoarseNeighbor(", a)
    source += coarse[:a] + """
vec4 lanternCoarseCompleted(int level, ivec3 cell, int face, vec3 albedo, int mode) {
    if (misses-- > 0) return vec4(0);
    return vec4(level * 10000 + cell.x * 100 + cell.y * 10 + face, 0, 0, 1);
}
""" + coarse[b:] + """
void main() {
    int id = int(gl_GlobalInvocationID.x);
    misses = id & 15;
    int shape = (id >> 4) & 3;
    lanternBlockSky = vec2((id >> 6) & 1);
    CoarseLevelOrigin = ivec4(0, 0, 0, id >> 7);
    CoarseLevelGrid = CoarseCamera = ivec4(0);
    // A crossed card without captured supports carries only the -1 offset.
    int face = shape == 1 ? 15 : shape == 2 ? 1 : 5;
    result[id] = lanternCoarseLookup(ivec3(8), vec3(0), vec3(1,0,0), face, shape == 0, shape == 1,
                                     shape == 2, vec3(1), vec3(1,0,0), 0).x;
}
"""
    for index, value in enumerate(dispatch(source, 256)):
        merged, emitter = index >> 7, terrain and bool(index & 64)
        shape, misses = (index >> 4) & 3, index & 15
        hits = list(expected(shape, terrain, emitter, merged))
        target = hits[misses] if misses < len(hits) else 0
        assert value == target, (terrain, merged, emitter, shape, misses, value, target)


if __name__ == "__main__":
    run(True)
    run(False)
    print("512 terrain and DH receiver searches passed")
