"""Replay solved shade as sections on the retained and live Sun paths arrive."""
from probe import HEADER, dispatch, shader


def evaluate():
    # Position and blocker reach in pairs of blocks, followed by the solved
    # direction and fraction lit. Mask one section at a time, including air.
    samples = []

    def add(start, sun, reach, missing, expected, share=0, same_sun=True):
        samples.append((start, sun, reach, missing, expected, share, same_sun))

    here = (24, 24, 24)
    noon = (0, .9063, .4226)
    complete = (-1, -1, -1)
    add(here, noon, 2, complete, 1)
    add(here, noon, 2, (1, 1, 1), 0)
    add(here, noon, 2, (1, 1, 1), .4, share=.4)
    add(here, noon, 2, (1, 1, 1), 1, share=1)
    add(here, noon, 2, (1, 1, 1), 1, same_sun=False)
    add(here, noon, 31, complete, 0)
    add(here, noon, 0, (1, 1, 1), 1)
    for start, sun in [(here, (0, 1, 0)), ((56, 24, 24), (-1, 0, 0))]:
        for missing in (complete, (1, 1, 1), (1, 2, 1), (1, 3, 1)):
            if sun[0]:
                missing = missing[1], missing[0], missing[2]
            add(start, sun, 16, missing, float(missing == complete))
    for missing in (complete, (1, 1, 1), (1, 2, 1), (1, 2, 2), (1, 3, 2), (1, 3, 1)):
        add(here, noon, 16, missing, float(missing in (complete, (1, 3, 1))))

    # At noon the solved centre stays on one side of x=80. Only the positive
    # (then negative) disc sample enters the missing section before the roof.
    for start, missing in [((79.9375, 19, 64.75), (5, 2, 4)), ((80.0625, 19, 64.5), (4, 2, 4))]:
        add(start, noon, 16, missing, 0)
        add(start, noon, 16, missing, .25, share=.25)
        add(start, noon, 16, missing, 1, same_sun=False)
        add(start, noon, 16, complete, 1)
        add(start, noon, 6, missing, 1)  # Ends before entering the missing section.
    add((79.6875, 19, 64.625), noon, 16, (5, 2, 4), 0)
    add((79.6875, 19, 64.625), noon, 16, (5, 1, 4), 1)

    data = []
    for start, sun, reach, missing, _, share, same_sun in samples:
        for row in ((*start, reach), (*sun, share), (*missing, int(same_sun))):
            data.append("vec4(" + ",".join(map(str, row)) + ")")
    world = shader("world_blocks.glsl").split("ivec2 worldVoxel(")[0]
    # Desktop GLSL reserves the parameter name "packed".
    live = shader("live_beam.glsl").replace("packed", "word")
    source = HEADER + """
const vec4 data[] = vec4[](""" + ",\n".join(data) + """);
const vec3 lanternGiPosition = vec3(0);
const ivec4 GiLiveAtlas = ivec4(0), GiLiveOrigin = ivec4(0);
vec4 GiLiveCamera, GiLiveSun;
ivec3 missing;
""" + world + """
ivec2 worldVoxel(ivec3 cell, ivec3 base) {
    return ivec2(0, (cell >> 4) == missing ? 0 : 128);
}
""" + live + """
void main() {
    int id = int(gl_GlobalInvocationID.x);
    GiLiveCamera = data[id * 3];
    vec4 solved = data[id * 3 + 1], mask = data[id * 3 + 2];
    missing = ivec3(mask.xyz);
    vec3 sun = normalize(solved.xyz);
    GiLiveSun = vec4(mask.w == 1 ? sun : -sun, 0);
    vec3 up = vec3(0, 1, 0), at = GiLiveCamera.xyz;
    vec3 coverage = lanternLiveCoverage(1.25, solved.w, int(GiLiveCamera.w), sun);
    lanternLiveVisibility(lanternLiveStart(at, up), GiLiveSun.xyz, at, up);
    result[id] = lanternMissingEntry <= coverage.z ? coverage.y : coverage.x;
}
"""
    results = dispatch(source, len(samples))
    failures = [(sample, actual) for sample, actual in zip(samples, results) if abs(sample[4] - actual) > 1e-6]
    assert not failures, (len(failures), failures)
    print(f"{len(samples)} live coverage samples passed")


def neighbors():
    # Noon, four-block retained reach. Both live rays stay west of x=80
    # over that distance, but smoothing the roof can read across the seam.
    world = shader("world_blocks.glsl").split("ivec2 worldVoxel(")[0]
    live = shader("live_beam.glsl").replace("packed", "word")
    source = HEADER + """
const ivec4 GiLiveAtlas = ivec4(0), GiLiveOrigin = ivec4(0);
const vec4 GiLiveCamera = vec4(65, 49, 72, 1), GiLiveSun = vec4(0, .906307787, .422618262, 0);
vec3 lanternGiPosition;
int state;
""" + world + """
ivec2 worldVoxel(ivec3 cell, ivec3 base) {
    ivec3 section = cell >> 4;
    bool east = section == ivec3(5, 1, 4);
    if (east && state == 0) return ivec2(0);
    bool roof = cell.y == 22 && cell.z >= 63 && cell.z <= 68 &&
        (cell.x == 79 || (cell.x == 80 && state != 2));
    bool header = cell == (cell & ~15) && (section == ivec3(4, 1, 4) || (east && state == 1));
    return ivec2(header ? 128 : roof ? OPAQUE : 0, 128);
}
""" + live + """
void main() {
    int id = int(gl_GlobalInvocationID.x);
    state = id % 3; // cleared, joined roof, captured air
    int test = id / 3;
    lanternGiPosition = vec3(test == 1 ? 79.5 : 79.975, 19, 64.28) - GiLiveCamera.xyz;
    vec3 up = vec3(0, 1, 0), solved = vec3(0, .906319857, .422592402);
    vec3 target = lanternLiveCoverage(1.7080078, test == 2 ? .25 : 0., 2, solved);
    vec3 prior = lanternLiveCoverage(1.7080078, 0., 1, solved);
    vec2 weights = test == 3 ? vec2(.75, .25) : vec2(0, 1);
    float beam = lanternLiveBeam(up, up, 0., prior, target, weights, vec3(1)).x;
    result[id] = test == 1 ? (lanternMissingEntry <= target.z ? target.y : target.x) : beam;
}
"""
    edge = .538528
    expected = [0, 0, edge, 1, 1, 1, .25 * edge, 0, edge, .75 * edge, 0, edge]
    for i, value in enumerate(dispatch(source, len(expected))):
        assert abs(value - expected[i]) < 1e-5, (i, value, expected[i])
    print(f"{len(expected)} material neighbour samples passed")


def grazing():
    # A disc ray skims either end of each axis, then two and three faces at once.
    # Missing neighbours must be recorded even when another face removes all light.
    world = shader("world_blocks.glsl").split("ivec2 worldVoxel(")[0]
    live = shader("live_beam.glsl").replace("packed", "word")
    source = HEADER + """
const ivec4 GiLiveAtlas = ivec4(0), GiLiveOrigin = ivec4(0);
const vec4 GiLiveCamera = vec4(0), GiLiveSun = vec4(0);
const vec3 lanternGiPosition = vec3(0);
ivec3 missing;
""" + world + """
ivec2 worldVoxel(ivec3 cell, ivec3 base) {
    return cell == missing ? ivec2(0) : ivec2(0, 128);
}
""" + live + """
void main() {
    int id = int(gl_GlobalInvocationID.x);
    int axis = (id / 2) % 3;
    bool upper = (id & 1) != 0;
    ivec3 cell = ivec3(32);
    missing = cell;
    missing[axis] += upper ? 1 : -1;
    vec3 at = vec3(.5);
    at[axis] = upper ? .875 : .125;
    if (id >= 6) at[(axis + 1) % 3] = .125;
    if (id >= 12) at[(axis + 2) % 3] = .875;
    if (id >= 18) at[(axis + 1) % 3] = 0.;
    if (id >= 24) at[axis] = .5;
    float cover = lanternLiveCover(cell, LIVE_LEAVES, at, at, .25, 7.);
    result[id] = cover + (lanternMissingEntry == 7. ? 1. : 0.);
}
"""
    expected = [1.5, 1.25, 1.125, 1., 0.]
    for i, value in enumerate(dispatch(source, 6 * len(expected))):
        assert value == expected[i // 6], (i, value, expected[i // 6])
    print("30 grazing face samples passed")


def beyond():
    # Every solved sample meets a blocker within two blocks. This fragment
    # misses it, and both live rays first enter the cleared section after two.
    world = shader("world_blocks.glsl").split("ivec2 worldVoxel(")[0]
    live = shader("live_beam.glsl").replace("packed", "word")
    source = HEADER + """
const ivec4 GiLiveAtlas = ivec4(0), GiLiveOrigin = ivec4(0);
const vec4 GiLiveCamera = vec4(72, 49, 72, 1);
const vec4 GiLiveSun = vec4(-.951056516, .280064508, .130596225, 0);
const vec3 lanternGiPosition = vec3(65.96, 19, 64.98) - GiLiveCamera.xyz;
int state;
""" + world + """
ivec2 worldVoxel(ivec3 cell, ivec3 base) {
    ivec3 section = cell >> 4;
    bool west = section == ivec3(3, 1, 4);
    if (west && state == 0) return ivec2(0);
    bool opaque = cell == ivec3(64, 19, 64) || (state == 1 && cell == ivec3(63, 19, 65));
    bool header = cell == (cell & ~15) && (section == ivec3(4, 1, 4) || (west && state == 1));
    return ivec2(header ? 128 : opaque ? OPAQUE : 0, 128);
}
""" + live + """
void main() {
    int id = int(gl_GlobalInvocationID.x);
    state = id % 3; // missing, restored opaque, restored air
    int test = id / 3;
    vec3 up = vec3(0, 1, 0), solved = vec3(-.95112389, .279830307, .13060768);
    float share = test == 1 ? .25 : test == 2 ? 1. : 0.;
    vec3 cov = lanternLiveCoverage(1.75, share, test == 3 ? 0 : 1, test == 4 ? -solved : solved);
    float held = share * solved.y;
    float value = held + lanternLiveBeam(up, up, held, vec3(0), cov, vec2(0, 1), vec3(1)).x;
    result[id] = value;
}
"""
    unit = .28006452
    expected = [unit, 0, unit] * 5
    for i, value in enumerate(dispatch(source, len(expected))):
        assert abs(value - expected[i]) < 1e-5, (i, value, expected[i])
    print(f"{len(expected)} direct samples passed beyond the solved reach")


if __name__ == "__main__":
    evaluate()
    neighbors()
    grazing()
    beyond()
