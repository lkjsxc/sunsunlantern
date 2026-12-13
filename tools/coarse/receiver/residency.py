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
    result[id] = lanternLiveCoverage(1.25, solved.w, int(GiLiveCamera.w), sun, vec3(0, 1, 0));
}
"""
    results = dispatch(source, len(samples))
    failures = [(sample, actual) for sample, actual in zip(samples, results) if abs(sample[4] - actual) > 1e-6]
    assert not failures, (len(failures), failures)
    print(f"{len(samples)} live coverage samples passed")


if __name__ == "__main__":
    evaluate()
