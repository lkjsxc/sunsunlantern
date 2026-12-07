#ifndef LANTERN_COARSE_DIFFUSE
#define LANTERN_COARSE_DIFFUSE
#include <sunsunlantern:display_mapping.glsl>

// Fixed inspection transfer; no adaptive mapping.
vec3 giToLinear(vec3 s) { return lanternSRGBToLinear(s); }
vec3 giToDisplay(vec3 linear) { return lanternLinearToSRGB(linear); }

layout(std140) uniform LanternCoarse {
    ivec4 CoarseGrid; // known section width, height, depth, enabled
    ivec4 CoarseMasks; // current hash mask, previous hash mask, inspection, previous enabled
    ivec4 CoarseOrigin; // known section origin, exact face mask flags
    ivec4 CoarseCamera; // integer world eye; retain exact block coordinates near world limits
    vec4 CoarseFraction; // fractional eye, completed-endpoint transition
    vec4 CoarsePrimary;
    vec4 CoarseBeam;
    vec4 CoarseSkyLight;
    ivec4 CoarseSourceEdits; // current and previous byte offsets and hash masks
    vec4 CoarseMesh; // twilight weight for the coarse mesh fallback
    ivec4 CoarseTiles; // tile table bound, display clock in ms, whole-domain tables lag the shown Sun
};
uniform isampler2D LanternCoarseKeys;
uniform isampler2D LanternCoarsePreviousKeys;
uniform sampler2D LanternCoarseLight;
uniform sampler2D LanternCoarsePreviousLight;
uniform sampler2D LanternCoarseKnown;
// One table for every world-anchored tile. Its first 64 rows are a directory in
// two blocks of 32: a tile's first row, its hash mask plus one, and whether it
// follows every edit; then the table it is fading in from, with the fade's
// start and length in milliseconds.
uniform isampler2D LanternCoarseTileKeys;
uniform sampler2D LanternCoarseTileLight;

uint lanternCoarseHash(ivec3 cell, int face) {
    uint h = uint(cell.x) * 73856093u ^ uint(cell.y) * 19349663u
        ^ uint(cell.z) * 83492791u ^ uint(face + 1) * 1640531513u;
    return h ^ (h >> 16u);
}

int lanternCoarseMaskByte(int index) {
    return int(round(255.0 * texelFetch(LanternCoarseKnown, ivec2(index & 511, index >> 9), 0).r));
}

int lanternCoarseState(ivec3 cell) {
    ivec3 section = (cell >> 4) - CoarseOrigin.xyz;
    if (any(lessThan(section, ivec3(0))) || any(greaterThanEqual(section, CoarseGrid.xyz))) return 0;
    int sectionIndex = section.x + CoarseGrid.x * (section.z + CoarseGrid.z * section.y);
    ivec3 tile = (cell >> 2) & 3;
    int local = tile.x + 4 * (tile.z + 4 * tile.y);
    int index = sectionIndex * 22 + local / 3;
    int packed = lanternCoarseMaskByte(index);
    return (packed & 129) | ((packed >> (2 * (local % 3))) & 6);
}

bool lanternCoarseRevoked(int maskOffset, uint slot) {
    if (maskOffset < 0) return false;
    int bits = lanternCoarseMaskByte(maskOffset + int(slot >> 3u));
    return (bits & (1 << (slot & 7u))) != 0;
}

uint lanternCoarseShort(int index) {
    return uint(lanternCoarseMaskByte(index)) | (uint(lanternCoarseMaskByte(index + 1)) << 8u);
}

int lanternCoarseSourceEdit(ivec2 table, uint slot, out bool hidesEmission) {
    hidesEmission = false;
    if (table.y < 0) return -1;
    uint index = (slot * 0x9e3779b9u >> 7u) & uint(table.y);
    for (int probe = 0; probe <= table.y; ++probe) {
        int offset = table.x + int(index) * 28;
        uint key = lanternCoarseShort(offset) | (lanternCoarseShort(offset + 2) << 16u);
        if (key == 0u) break;
        if ((key & 0x7fffffffu) == slot + 1u) {
            hidesEmission = (key >> 31u) != 0u;
            return offset + 4;
        }
        index = (index + 1u) & uint(table.y);
    }
    return -1;
}

vec3 lanternCoarseEditedRgb(int offset) {
    // Coarse terrain shaders use GLSL 330, which has no core half unpack.
    uvec3 halfRgb = uvec3(lanternCoarseShort(offset), lanternCoarseShort(offset + 2), lanternCoarseShort(offset + 4));
    uvec3 exponent = halfRgb >> 10u, mantissa = halfRgb & 1023u;
    vec3 subnormal = vec3(mantissa) * (1.0 / 16777216.0);
    vec3 normal = uintBitsToFloat(((exponent + 112u) << 23u) | (mantissa << 13u));
    return mix(normal, subnormal, equal(exponent, uvec3(0u)));
}

// Alpha is negative for revoked faces, zero for missing faces, one for faces
// excluded from filtering, and sky class plus one for eligible faces.
vec4 lanternCoarseEndpoint(isampler2D keys, sampler2D light, int mask, int firstRow,
                           ivec3 cell, int face, vec3 albedo, int mode, bool revoked,
                           int faceMask, int sourceMask, ivec2 edits) {
    if (mask < 0) return vec4(0.0);
    uint slot = lanternCoarseHash(cell, face) & uint(mask);
    for (int probe = 0; probe < 32; probe++) {
        ivec2 at = ivec2(int(slot & 511u), firstRow + int(slot >> 9u));
        ivec4 key = texelFetch(keys, at, 0);
        if (key.w == 0) break;
        if ((key.w & 7) == face + 1 && all(equal(key.xyz, cell))) {
            if (revoked || lanternCoarseRevoked(faceMask, slot)) return vec4(0.0, 0.0, 0.0, -1.0);
            ivec2 base = ivec2(at.x * 5, at.y);
            vec4 incident = texelFetch(light, base, 0);
            if (incident.a < 1.0) return vec4(0.0);
            if (mode == 5) {
                return vec4(vec3(incident.a - (incident.a >= 3.0 ? 3.0 : 1.0)), 1.0);
            }
            if (mode == 7) {
                vec3 axis = face < 2 ? vec3(0,1,0) : face < 4 ? vec3(0,0,1) : vec3(1,0,0);
                vec3 normal = ((face & 1) == 0 ? -1.0 : 1.0) * axis;
                return vec4(0.35 + 0.35 * axis + 0.10 * normal, 1.0);
            }
            if (lanternCoarseRevoked(sourceMask, slot)) {
                // The retained atmospheric sum has no separate inspection layers.
                if (mode != 0) return vec4(0.0, 0.0, 0.0, 1.0);
                vec3 celestial = vec3(texelFetch(light, base + ivec2(1, 0), 0).a,
                    texelFetch(light, base + ivec2(2, 0), 0).a, texelFetch(light, base + ivec2(3, 0), 0).a);
                return vec4(giToLinear(albedo) * celestial, 1.0);
            }
            int layer = mode >= 1 && mode <= 4 ? max(1, mode - 1) : 0;
            bool hidesEmission;
            int edited = lanternCoarseSourceEdit(edits, slot, hidesEmission);
            bool emissive = (key.w & 8) != 0 && !hidesEmission;
            vec3 value = edited >= 0 ? lanternCoarseEditedRgb(edited + layer * 6)
                : layer == 0 ? incident.rgb : texelFetch(light, base + ivec2(layer, 0), 0).rgb;
            if (mode == 0 || mode == 1) {
                value = giToLinear(albedo) * value;
                if (emissive) value += texelFetch(light, base + ivec2(4, 0), 0).rgb;
            }
            float filterClass = mode == 0 && incident.a < 3.0 && !emissive ? incident.a + 1.0 : 1.0;
            return vec4(value, filterClass);
        }
        slot = (slot + 1u) & uint(mask);
    }
    return vec4(0.0);
}

// The face's own tile. A tile that has just been solved again fades in from
// the table it showed before, as the whole-domain endpoints do.
vec4 lanternCoarseTile(ivec3 cell, int face, vec3 albedo, int mode, out bool fresh) {
    fresh = false;
    if (CoarseTiles.x == 0) return vec4(0.0);
    ivec3 tile = cell >> 6;
    int index = (tile.x & 31) + 32 * ((tile.z & 31) + 32 * (tile.y & 15));
    ivec2 at = ivec2(index & 511, index >> 9);
    ivec4 entry = texelFetch(LanternCoarseTileKeys, at, 0);
    if (entry.y == 0) return vec4(0.0);
    fresh = entry.z != 0;
    vec4 solved = lanternCoarseEndpoint(LanternCoarseTileKeys, LanternCoarseTileLight,
        entry.y - 1, entry.x, cell, face, albedo, mode, false, -1, -1, ivec2(-1));
    if (solved.a <= 0.0) return solved;
    ivec4 prior = texelFetch(LanternCoarseTileKeys, at + ivec2(0, 32), 0);
    if (prior.y == 0) return solved;
    float weight = clamp(float(CoarseTiles.y - prior.z) / float(prior.w), 0.0, 1.0);
    if (weight >= 1.0) return solved;
    vec4 before = lanternCoarseEndpoint(LanternCoarseTileKeys, LanternCoarseTileLight,
        prior.y - 1, prior.x, cell, face, albedo, mode, false, -1, -1, ivec2(-1));
    if (before.a <= 0.0) return solved;
    return vec4(mix(before.rgb, solved.rgb, weight), solved.a == before.a ? solved.a : 1.0);
}

vec4 lanternCoarseCompleted(ivec3 cell, int face, vec3 albedo, int mode, int state) {
    // Retained endpoints cover only currently addressable sections. Revocation
    // gates each endpoint before fallback, including the previous-only case.
    if ((state & 1) == 0) return vec4(0.0);
    // A tile solved after every edit in its reach leads: it follows the Sun
    // within seconds, where a whole-domain table needs most of a minute.
    bool fresh;
    vec4 solved = lanternCoarseTile(cell, face, albedo, mode, fresh);
    if (fresh && solved.a > 0.0) return solved;
    ivec4 offsets = ivec4(-1);
    if ((state & 128) != 0) {
        int next = CoarseGrid.x * CoarseGrid.y * CoarseGrid.z * 22;
        for (int plane = 0; plane < 4; ++plane) {
            if ((CoarseOrigin.w & (1 << plane)) == 0) continue;
            offsets[plane] = next;
            next += ((plane < 2 ? CoarseMasks.x : CoarseMasks.y) + 1) / 8;
        }
    }
    ivec4 edits = (state & 128) == 0 ? ivec4(-1) : CoarseSourceEdits;
    vec4 current = lanternCoarseEndpoint(LanternCoarseKeys, LanternCoarseLight,
        CoarseMasks.x, 0, cell, face, albedo, mode, (state & 2) != 0, offsets.x, offsets.y, edits.xy);
    vec4 previous = CoarseMasks.w == 0 ? vec4(0.0)
        : lanternCoarseEndpoint(LanternCoarsePreviousKeys, LanternCoarsePreviousLight,
            CoarseMasks.y, 0, cell, face, albedo, mode, (state & 4) != 0, offsets.z, offsets.w, edits.zw);
    // The tile is older than an edit in its reach. The whole-domain tables know
    // which faces that edit touched and carry source corrections, so they come
    // first while they hold the shown Sun. A face they supply was not revoked.
    if (current.a > 0.0 || previous.a > 0.0) {
        if (CoarseTiles.z != 0 && solved.a > 0.0) return solved;
        if (current.a > 0.0 && previous.a > 0.0) {
            float filterClass = current.a == previous.a ? current.a : 1.0;
            return vec4(mix(previous.rgb, current.rgb, CoarseFraction.w), filterClass);
        }
        return current.a > 0.0 ? current : previous;
    }
    // A darkening edit still wins: a revoked face takes no table older than it.
    vec4 none = vec4(0.0, 0.0, 0.0, min(current.a, previous.a));
    if (none.a < 0.0 || (state & 6) != 0) return none;
    return solved.a > 0.0 ? solved : none;
}

vec4 lanternCoarseNeighbor(ivec3 cell, int face, vec3 albedo, float filterClass) {
    vec4 sampleValue = lanternCoarseCompleted(cell, face, albedo, 0, lanternCoarseState(cell));
    // Patches count sky hits over ray sets of different sizes, so one open
    // wall reports 31/60 beside 12/24. Requiring equal classes left a hard
    // edge between such rows. Blend fully up to two rays in 24 apart and not
    // at all from a quarter of the sky, where a roof edge really begins.
    float alike = 1.0 - smoothstep(1.0 / 12.0, 0.25, abs(sampleValue.a - filterClass));
    return vec4(sampleValue.rgb, sampleValue.a > 1.0 ? alike : 0.0);
}

vec3 lanternCoarseInterpolate(vec4 incident, vec3 local, vec3 axis, ivec3 cell, int face, vec3 albedo) {
    // Shaded, stable coplanar faces exchange light in proportion to how
    // alike their sky classes are. Keep edit masks and direct sun sharp.
    ivec3 u = axis.x > 0.5 ? ivec3(0, 1, 0) : ivec3(1, 0, 0);
    ivec3 v = axis.z > 0.5 ? ivec3(0, 1, 0) : ivec3(0, 0, 1);
    vec3 center = fract(local) - 0.5;
    vec2 delta = vec2(dot(center, vec3(u)), dot(center, vec3(v)));
    u *= delta.x < 0.0 ? -1 : 1;
    v *= delta.y < 0.0 ? -1 : 1;
    vec2 weight = abs(delta);
    vec4 sideU = lanternCoarseNeighbor(cell + u, face, albedo, incident.a);
    vec4 sideV = lanternCoarseNeighbor(cell + v, face, albedo, incident.a);
    vec3 left = mix(incident.rgb, sideV.rgb, weight.y * sideV.a);
    vec3 right = sideU.rgb;
    if (sideU.a * sideV.a > 0.0) {
        vec4 diagonal = lanternCoarseNeighbor(cell + u + v, face, albedo, incident.a);
        right = mix(right, diagonal.rgb, weight.y * diagonal.a);
    }
    return mix(left, right, weight.x * sideU.a);
}

vec3 lanternMeshSky(vec3 reflectance, vec3 normal, float sky) {
    float facing = 0.625 + 0.375 * normal.y;
    return reflectance * CoarseSkyLight.rgb * (CoarseSkyLight.w * sky * sky * facing);
}

float lanternMeshNightWeight(vec2 blockSky) {
    // Keep native block lighting where an uncaptured mesh supplies it.
    return CoarseMesh.x * (1.0 - smoothstep(0.0, 4.0 / 15.0, blockSky.x));
}

vec3 lanternMeshNight(vec3 albedo, vec3 normal, float meshSky) {
    float sky = clamp(meshSky, 0.0, 1.0);
    // Approximate the high moon only for fully open, upward-facing mesh.
    float overhead = smoothstep(0.5, 0.8, CoarsePrimary.y) * max(0.0, normal.y);
    float beam = CoarsePrimary.w * max(0.0, CoarsePrimary.y) * overhead * smoothstep(13.0 / 15.0, 1.0, sky);
    vec3 reflectance = giToLinear(albedo);
    return lanternMeshSky(reflectance, normal, sky) + reflectance * CoarseBeam.rgb * beam;
}

// Normal terrain and DH both sample the same world-space completed faces.
// Position is camera relative; integer eye coordinates are added after floor.
vec3 lanternCoarseValue(vec3 albedo, vec3 normal, vec3 position, int mode, out bool useMesh) {
    useMesh = false;
    if (CoarseGrid.w == 0) {
        useMesh = mode == 0;
        return vec3(0.0);
    }
    vec3 local = position + CoarseFraction.xyz;
    vec3 axis = abs(normal);
    int face = axis.y > 0.99 ? int(normal.y > 0.0) : axis.z > 0.99 ? 2 + int(normal.z > 0.0)
        : axis.x > 0.99 ? 4 + int(normal.x > 0.0) : -1;
    bool fullFace = face >= 0 && dot(axis, abs(local - round(local))) <= 0.025;
    bool crossed = face < 0 && axis.y < 0.05;
    ivec3 cell = CoarseCamera.xyz + ivec3(floor(fullFace ? local - 0.025 * normal : local));
    if (!fullFace && !crossed && normal.y < 0.99) {
        useMesh = mode == 0 && (lanternCoarseState(cell) & 6) == 0;
        return vec3(0.0);
    }
    if (!fullFace) {
        face = 1;
        normal = vec3(0.0, 1.0, 0.0);
        if (crossed) cell.y--;
    }
    for (int depth = 0; depth < 2; depth++) {
        int state = lanternCoarseState(cell);
        vec4 completed = lanternCoarseCompleted(cell, face, albedo, mode, state);
        if (completed.a > 0.0) {
            vec3 solved = fullFace && completed.a > 1.0
                ? lanternCoarseInterpolate(completed, local, axis, cell, face, albedo) : completed.rgb;
            return solved;
        }
        // A darkening edit wins over a still-bright renderer mesh. This also
        // stops a crossed quad from finding old light below revoked support.
        if (completed.a < 0.0 || (state & 6) != 0) return vec3(0.0);
        if (!crossed || depth == 1) {
            useMesh = mode == 0;
            return vec3(0.0);
        }
        cell.y--;
    }
    return vec3(0.0);
}

vec3 lanternCoarseInspect(vec3 albedo, vec3 normal, vec3 position, int mode) {
    bool useMesh;
    vec3 value = lanternCoarseValue(albedo, normal, position, mode, useMesh);
    return mode >= 1 && mode <= 4 ? giToDisplay(value) : value;
}
#endif
