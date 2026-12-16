"""Run the real GLSL lookup and display against synthetic table hits on headless Mesa."""
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import re
import struct

ROOT = Path(__file__).resolve().parents[3]
INCLUDE = ROOT / "src/minecraft26.3/resources/assets/sunsunlantern/shaders/include"
HEADER = """#version 450 core
layout(local_size_x = 1) in;
layout(std430, binding = 0) buffer Output { float result[]; };
"""


def read_buffer(source, invocations, width):
    count = invocations * width
    with TemporaryDirectory() as tmp:
        program = Path(tmp) / "compute"
        run(["cc", Path(__file__).with_name("compute.c"), "-lEGL", "-lGL", "-o", program], check=True)
        probe = run([program, str(count), str(invocations)], input=source.encode(), stdout=-1, check=True)
        assert len(probe.stdout) == count * 4
        return probe.stdout


def dispatch(source, count):
    return struct.unpack(f"{count}f", read_buffer(source, count, 1))


def shader(name):
    return re.sub(r"#include .*", "", (INCLUDE / name).read_text())


def evaluate(samples):
    # Each row contains direct and outward borrowed top-face lamp light. A negative
    # value is a missing entry. Layer 0 is fine, layer 1 merges two blocks.
    rows = []
    for current, previous, merged, first, near, weight in samples:
        for row in (current, previous, merged):
            rows.append(f"vec2({row[0]}, {row[1]})" if row is not None else "vec2(-2)")
        rows.append(f"vec2({near + 10 * first}, {weight})")
    source = HEADER + """
#define LANTERN_GI_TERRAIN
const vec2 data[] = vec2[](""" + ",\n".join(rows) + """);
int slot;
const vec3 lanternGiPosition = vec3(4.5, 5, 4.5);
const vec2 lanternBlockSky = vec2(0.5);
const ivec4 GiLiveAtlas = ivec4(0);
const vec4 GiLiveCamera = vec4(0), GiBeam = vec4(1);
bool inVolume(ivec3 at) { return false; }
ivec2 worldVoxel(ivec3 at, ivec3 base) { return ivec2(0); }
uint worldSolidColumn(ivec3 at, ivec3 base) { return 0u; }
vec3 lanternLiveCoverage(float v, float w, int r, vec3 s) { return vec3(0); }
vec3 lanternLiveBeam(vec3 f, vec3 l, float h, vec3 p, vec3 t, vec2 w, vec3 b) { return vec3(0); }
float lanternFarSunlit(vec3 p, vec3 n) { return 1.0; }
""" + shader("display_mapping.glsl")
    coarse = shader("coarse_diffuse.glsl")
    coarse = re.sub(r"layout\(std140\) uniform LanternCoarse \{(.*?)\};", r"\1", coarse, flags=re.S)
    a = coarse.index("uniform isampler2D LanternCoarseKeys;")
    b = coarse.index("// Availability", a)
    coarse = coarse[:a] + """
ivec4 directory(ivec2 at) {
    int row = at.y >> 5;
    if (at.x != 0 || row > 2 || data[slot + row].x == -2) return ivec4(0);
    bool fade = row == 1 || (row == 0 && data[slot + 3].x >= 10);
    return ivec4(row, 512, 0, fade ? 1000 : 0);
}
""" + coarse[b:]
    # Stub only physical storage, marker and live rays. Keep the production
    # candidate order, directory exchange, interpolation, coverage and mapping.
    a = coarse.index("// The texel of a table")
    b = coarse.index("// The face's own tile", a)
    coarse = coarse[:a] + """
vec4 lanternCoarseTable(int detail, int row, ivec3 cell, int face, vec3 albedo, int mode) {
    ivec3 at = ivec3(4) >> (row == 2 ? 1 : 0);
    if (face != 1 || any(notEqual(at.xz, cell.xz)) || cell.y < at.y || cell.y > at.y + 1) return vec4(0);
    float v = data[slot + row][cell.y - at.y];
    if (v < 0.0) return vec4(0);
    lanternCoarseLamps = vec3(v);
    return vec4(vec3(v), 2);
}
""" + coarse[b:]
    coarse = re.sub(r"texelFetch\(LanternCoarseKeys, (.*?), 0\)", r"directory(\1)", coarse)
    a = coarse.index("bool lanternCoarseNone")
    b = coarse.index("// A captured tile", a)
    coarse = coarse[:a] + "bool lanternCoarseEmpty(ivec3 cell) { return false; }\n" + coarse[b:]
    source += coarse + shader("mesh_light.glsl") + """
void main() {
    int id = int(gl_GlobalInvocationID.x);
    slot = 4 * id;
    int nearState = int(data[slot + 3].x) % 10;
    CoarseOrigin = ivec4(0, 0, 0, int(1000 * data[slot + 3].y));
    CoarseLevelOrigin = ivec4(0, 0, 0, 1);
    CoarseGrid = CoarseLevelGrid = ivec4(4, 4, 4, 0);
    CoarseCamera = ivec4(0);
    CoarseFraction = CoarseMesh = CoarsePrimary = CoarseBeam = CoarseSkyLight = vec4(0);
    LanternReceiver local = LanternReceiver(nearState, float(nearState == LANTERN_SOLVED));
    result[id] = lanternReceiverDisplay(vec3(1), vec3(0,1,0), vec3(0.8), vec3(0), local).x;
}
"""
    return dispatch(source, len(samples))


if __name__ == "__main__":
    absent, black, borrowed = (-1, -1), (0, -1), (-1, 0)
    samples = []
    expected = []
    for prior, merged, near, mesh in [
            (absent, black, 0, False), (borrowed, None, 0, False), (None, black, 0, False),
            (absent, None, 0, True), (None, None, 0, True), (absent, black, 2, False),
            (absent, black, 3, False)]:
        for weight in (0, .25, .5, .75, 1):
            samples.append((black, prior, merged, prior is None, near, weight))
            expected.append(.8 * (1 - weight) if mesh else 0)
    for sample, value, target in zip(samples, evaluate(samples), expected):
        assert value == 0 if target == 0 else abs(value - target) < 1e-6, (sample, value, target)
    print(f"{len(samples)} receiver handoff samples passed")
