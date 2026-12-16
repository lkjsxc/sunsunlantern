#ifndef LANTERN_LIVE_BEAM
#define LANTERN_LIVE_BEAM
// The Sun's beam around the camera, seen from every fragment in every frame.
//
// The solver keeps, for each face, whether the Sun it was solved for reached it. That Sun is some
// seconds old and its shadow is drawn in thirds of a face, so a shadow stood still and then stepped.
// Here the beam's share of a fragment is traced through the same blocks the solver reads, toward the
// Sun this frame has, and takes the place of the solved share. Stairs, slabs, fences and the like stop the
// ray at the boxes the solver knows them by. Light of the sky, bounced light and
// lamps stay as solved. The solver publishes the reach of the blockers it met. Keep a shadow
// that the live trace cannot fully account for, including one cast by the far heights.
#include <sunsunlantern:world_blocks.glsl>

const int LIVE_HAS_CASTERS = 128;
const int LIVE_CAPTURED = 128; // green byte, including air
const int LIVE_LEAVES = 2;
const float LIVE_RANGE = 52.0;
// In a cell's second byte: a block of boxes. The atlas holds each such cell's shape number below its
// occupancy tiles and column masks, and each shape's boxes below those (see ShadowRenderer).
const int LIVE_SHAPED = 64;
const int LIVE_SHAPE_TILES = 1632;
const int LIVE_SHAPE_TABLE = 3168;

ivec2 lanternLiveCell(ivec3 cell) {
    return worldVoxel(cell, GiLiveAtlas.xyz);
}

// Whether a ray is stopped by the boxes of a shaped cell between two distances along it. A box the ray
// starts inside is passed over: the fragment is part of it.
bool lanternLiveShape(ivec3 cell, vec3 start, vec3 direction, float from, float to) {
    ivec3 local = cell & 15;
    int slot = worldSectionSlot(cell, GiLiveAtlas.xyz);
    ivec2 texel = (ivec2(slot & 15, slot >> 4) << 6)
        + ivec2(local.x + ((local.y & 3) << 4), local.z + ((local.y >> 2) << 4) + LIVE_SHAPE_TILES);
    ivec2 word = ivec2(texelFetch(WorldBlocks, texel, 0).rg * 255.0 + 0.5);
    int number = word.x + 256 * word.y - 1;
    if (number < 0) return false;
    ivec2 entry = ivec2(32 * (number & 31), LIVE_SHAPE_TABLE + (number >> 5));
    int count = int(texelFetch(WorldBlocks, entry, 0).r * 255.0 + 0.5);
    vec3 origin = start - vec3(cell);
    vec3 inverse = 1.0 / mix(direction, vec3(0.00001), lessThan(abs(direction), vec3(0.00001)));
    for (int box = 0; box < count; box++) {
        vec2 a = texelFetch(WorldBlocks, entry + ivec2(1 + 3 * box, 0), 0).rg;
        vec2 b = texelFetch(WorldBlocks, entry + ivec2(2 + 3 * box, 0), 0).rg;
        vec2 c = texelFetch(WorldBlocks, entry + ivec2(3 + 3 * box, 0), 0).rg;
        vec3 low = vec3(a, b.x) * (255.0 / 240.0), high = vec3(b.y, c) * (255.0 / 240.0);
        if (all(greaterThan(origin, low - 0.01)) && all(lessThan(origin, high + 0.01))) continue;
        vec3 first = (low - origin) * inverse, second = (high - origin) * inverse;
        vec3 enter = min(first, second), leave = max(first, second);
        if (max(from, max(enter.x, max(enter.y, enter.z))) <= min(to, min(leave.x, min(leave.y, leave.z)))) return true;
    }
    return false;
}

int lanternLiveMaterial(int packed) {
    return (packed & OPAQUE) != 0 ? OPAQUE : packed & 3;
}

// A toroidal void-and-cluster rank tile indexes fixed samples on each block face.
const int LIVE_BLUE_NOISE[64] = int[64](
     7, 43,  5, 34, 13, 47,  3, 55,
    29, 49, 19, 62, 27, 51, 21, 36,
    15, 37, 10, 44,  2, 32, 11, 60,
     1, 56, 24, 54, 16, 57, 39, 46,
    20, 31, 41,  6, 35, 22,  4, 28,
     8, 48, 61, 17, 50, 45, 63, 52,
    38, 12, 26,  0, 30,  9, 14, 33,
    59, 23, 53, 40, 58, 25, 42, 18
);

float lanternLiveHash(ivec3 position) {
    uvec3 cell = uvec3(position);
    uint hash = (cell.x * 0x8da6b343u) ^ (cell.y * 0xd8163841u) ^ (cell.z * 0xcb1ab31fu);
    hash ^= hash >> 16;
    hash *= 0x7feb352du;
    hash ^= hash >> 15;
    return float(hash & 65535u) / 65535.0;
}

float lanternLiveCanopyNoise(ivec2 projectedBlock, vec2 subBlock, int frequency) {
    vec2 scaled = subBlock * float(frequency);
    ivec2 base = projectedBlock * frequency + ivec2(floor(scaled));
    vec2 blend = smoothstep(vec2(0), vec2(1), fract(scaled));
    float lower = mix(lanternLiveHash(ivec3(base, frequency)),
        lanternLiveHash(ivec3(base + ivec2(1, 0), frequency)), blend.x);
    float higher = mix(lanternLiveHash(ivec3(base + ivec2(0, 1), frequency)),
        lanternLiveHash(ivec3(base + ivec2(1, 1), frequency)), blend.x);
    return mix(lower, higher, blend.y);
}

float lanternLiveCanopy(vec3 start, vec3 sun) {
    // Project along the Sun so openings stay correlated between successive leaf cells.
    float worldHeight = start.y + float(GiLiveOrigin.y);
    vec2 projection = start.xz - sun.xz * (worldHeight / max(sun.y, 0.14));
    ivec2 projectedBlock = GiLiveOrigin.xz + ivec2(floor(projection));
    float porosity = lanternLiveCanopyNoise(projectedBlock, fract(projection), 3);
    // Dense leaf paths retain diffuse transmission, with brighter flecks at aligned gaps.
    return mix(0.16, 0.46, smoothstep(0.60, 0.80, porosity));
}

float lanternLivePhase(vec3 surface, vec3 axis) {
    ivec3 cell = ivec3(floor(fract(surface) * 8.0));
    ivec2 face = axis.x > 0.5 ? cell.zy : axis.y > 0.5 ? cell.xz : cell.xy;
    return (float(LIVE_BLUE_NOISE[face.x + 8 * face.y]) / 64.0 - 0.5) * 3.14159265;
}

// Both live rays contribute to this minimum. For a grazing hit the dependency
// begins on entry to the voxel being smoothed. A cleared section has no caster
// flag, so check its capture bit before skipping to its far boundary.
float lanternMissingEntry = 1e9;

bool lanternLiveShared(ivec3 side, int block, inout int flags) {
    if (!inVolume(side)) return false;
    ivec2 voxel = lanternLiveCell(side);
    flags &= voxel.g;
    return lanternLiveMaterial(voxel.r) == block;
}

// A ray represents part of the Sun's disc. Smooth grazing hits across the exposed faces of a
// voxel, but keep shared faces of the same material fully connected.
float lanternLiveCover(ivec3 cell, int block, vec3 enter, vec3 exit, float radius, float distance) {
    vec3 low = max(enter, exit);
    vec3 high = 1.0 - min(enter, exit);
    // The two distances sum to at least one and the radius never exceeds 0.45.
    // Only the nearer side can need a neighbour, even on a zero-length edge hit.
    vec3 gap = min(low, high);
    int flags = LIVE_CAPTURED;
    float result = 1.0;
    for (int axis = 0; axis < 3; ++axis) {
        if (gap[axis] < radius) {
            ivec3 neighbor = cell;
            neighbor[axis] += low[axis] < high[axis] ? -1 : 1;
            if (!lanternLiveShared(neighbor, block, flags)) {
                result *= smoothstep(0.0, radius, gap[axis]);
            }
        }
    }
    if ((flags & LIVE_CAPTURED) == 0) lanternMissingEntry = min(lanternMissingEntry, distance);
    return result;
}

// What stands between a place and the Sun: the share solid blocks hide, and the share leaves hide of
// the rest. The cell the ray starts in is no caster: a fragment inside a cell is part of its block.
vec2 lanternLiveTrace(vec3 start, vec3 direction) {
    ivec3 cell = ivec3(floor(start));
    ivec3 own = cell;
    bvec3 positive = greaterThan(direction, vec3(0));
    ivec3 stride = ivec3(mix(vec3(-1), vec3(1), positive));
    vec3 delta = 1.0 / max(abs(direction), vec3(0.00001));
    vec3 next = mix(fract(start), 1.0 - fract(start), positive) * delta;
    ivec3 lastSection = ivec3(-1);
    float distance = 0.0;
    float solid = 0.0;
    float leafPath = 0.0;
    for (int i = 0; i < 96 && distance < LIVE_RANGE && inVolume(cell); ++i) {
        ivec3 section = cell & ~15;
        if (any(notEqual(section, lastSection))) {
            lastSection = section;
            ivec2 header = lanternLiveCell(section);
            if ((header.g & LIVE_CAPTURED) == 0) lanternMissingEntry = min(lanternMissingEntry, distance);
            if ((header.r & LIVE_HAS_CASTERS) == 0) {
                ivec3 edge = section + ivec3(mix(vec3(0), vec3(15), positive));
                vec3 boundary = next + vec3(abs(edge - cell)) * delta;
                distance = min(boundary.x, min(boundary.y, boundary.z));
                if (distance >= LIVE_RANGE) {
                    break;
                }
                bvec3 crossed = lessThanEqual(boundary, vec3(distance));
                ivec3 atBoundary = ivec3(floor(start + direction * distance));
                cell = ivec3(mix(vec3(atBoundary), vec3(edge + stride), crossed));
                next = (vec3(cell) + vec3(positive) - start) * vec3(stride) * delta;
                continue;
            }
        }
        ivec2 voxel = lanternLiveCell(cell);
        int block = lanternLiveMaterial(voxel.r);
        float exitDistance = min(next.x, min(next.y, next.z));
        if ((block == OPAQUE || block == LIVE_LEAVES) && any(notEqual(cell, own))) {
            float radius = clamp(distance * 0.022, 0.005, 0.45);
            vec3 enter = start + direction * distance - vec3(cell);
            vec3 exit = start + direction * exitDistance - vec3(cell);
            float weight = 1.0 - smoothstep(35.0, LIVE_RANGE, distance);
            float hit = weight * lanternLiveCover(cell, block, enter, exit, radius, distance);
            if (block == OPAQUE) {
                solid += (1.0 - solid) * hit;
                if (solid > 0.97) {
                    break;
                }
            } else {
                leafPath += hit * (exitDistance - distance);
            }
        } else if ((voxel.g & LIVE_SHAPED) != 0 && lanternLiveShape(cell, start, direction, distance, exitDistance)) {
            solid += (1.0 - solid) * (1.0 - smoothstep(35.0, LIVE_RANGE, distance));
            if (solid > 0.97) {
                break;
            }
        }
        distance = exitDistance;
        // One face at a time: a ray through the edge two cells share would step past both of them.
        bvec3 crossed = next.x <= min(next.y, next.z) ? bvec3(true, false, false)
            : next.y <= next.z ? bvec3(false, true, false) : bvec3(false, false, true);
        cell += stride * ivec3(crossed);
        next += mix(vec3(0), delta, crossed);
    }
    // The live direction can leave the atlas sooner than the solved direction.
    if (!inVolume(cell)) lanternMissingEntry = min(lanternMissingEntry, distance);
    float canopy = smoothstep(0.03, 1.45, leafPath);
    return vec2(solid, (1.0 - solid) * canopy);
}

vec3 lanternLiveStart(vec3 at, vec3 facing) {
    return at + 0.025 * facing;
}

vec3 lanternLiveAxis(vec3 facing) {
    vec3 axis = abs(facing);
    return axis.x > max(axis.y, axis.z) ? vec3(1, 0, 0) : axis.y >= axis.z ? vec3(0, 1, 0) : vec3(0, 0, 1);
}

// Opposite points give an unbiased centre for every fragment. The diameter turns over the
// face. Rotate from zenith continuously, including through the old basis switch at y=0.95.
vec3 lanternLiveOffset(vec3 surface, vec3 sun, vec3 axis) {
    vec3 across = vec3(1.0, 0.0, 0.0) - (sun.x / (1.0 + sun.y)) * (sun + vec3(0, 1, 0));
    float phase = lanternLivePhase(surface, axis);
    return 0.025 * (cos(phase) * across + sin(phase) * cross(across, sun));
}

vec3 lanternLiveDirection(vec3 sun, vec3 offset, int ray) {
    return normalize(sun + (ray == 0 ? offset : -offset));
}

float lanternLiveVisibility(vec3 start, vec3 sun, vec3 surface, vec3 axis) {
    vec3 offset = lanternLiveOffset(surface, sun, axis);
    // Keep a single call site. Separate traces caused bright seams on software renderers.
    vec2 occlusion = vec2(0.0);
    for (int ray = 0; ray < 2; ray++) {
        occlusion += lanternLiveTrace(start, lanternLiveDirection(sun, offset, ray));
    }
    occlusion *= 0.5;
    float transmission = occlusion.y > 0.0 ? lanternLiveCanopy(start, sun) : 0.0;
    return max(0.0, 1.0 - occlusion.x - occlusion.y * (1.0 - transmission));
}

// A teleport clears entering sections before capture. Walk only the sections up to
// the retained blocker. A cleared slot cannot justify lifting the solved shadow.
bool lanternLiveCaptured(vec3 start, vec3 direction, float reach) {
    vec3 end = start + reach * direction;
    if (!inVolume(ivec3(floor(start))) || !inVolume(ivec3(floor(end)))) return false;
    ivec3 section = ivec3(start) >> 4;
    ivec3 last = ivec3(end) >> 4;
    for (;;) {
        if ((worldVoxel(section << 4, GiLiveAtlas.xyz).g & LIVE_CAPTURED) == 0) return false;
        if (all(equal(section, last))) return true;
        ivec3 step = sign(last - section);
        vec3 next = vec3((section + max(step, 0)) << 4);
        vec3 distance = abs(next - start) / max(abs(direction), vec3(0.000001));
        distance = mix(distance, vec3(1e9), equal(section, last));
        section += step * ivec3(lessThanEqual(distance, vec3(min(distance.x, min(distance.y, distance.z)))));
    }
}

// Coverage on which this frame's trace can replace the solved white beam. The solver
// already followed the centre and its thirds. Reach in pairs of blocks is the furthest
// blocker on those rays. 31 includes far heights, unsupported media and unknown exits.
// Keep the allowed coverage, coverage without local evidence and distance in
// blocks together until both rays have visited their sections and neighbours.
vec3 lanternLiveCoverage(float visibility, float share, int reach, vec3 solved) {
    if (visibility < 1.0 || visibility >= 5.0) return vec3(0.0);
    if (share >= 1.0 || reach == 0) return vec3(1.0, 1.0, 0.0);
    // When the Moon takes over, a solve for the Sun says nothing about its shadow.
    float agreed = smoothstep(0.978, 0.9976, dot(solved, GiLiveSun.xyz));
    float local = 0.0;
    float distance = 2.0 * float(reach);
    if (reach < 31 && agreed > 0.0) {
        vec3 at = GiLiveCamera.xyz + lanternGiPosition;
        vec3 end = at + distance * solved;
        vec3 edge = min(end, vec3(16 * SECTION_COUNTS) - end);
        local = smoothstep(1.0, 3.0, min(edge.x, min(edge.y, edge.z)));
        if (local > 0.0 && !lanternLiveCaptured(at, solved, distance)) local = 0.0;
    }
    return vec3(1.0 - agreed * (1.0 - local) * (1.0 - share), 1.0 - agreed * (1.0 - share), distance);
}

// One current-disc trace serves both endpoints, the near field and the tiles.
float lanternLiveSeen = -1.0;

// The near field has no white beam in its RGB. The tiles still hold their solved share.
// Apply the same taps to each endpoint's own reach before blending.
vec3 lanternLiveBeam(vec3 facing, vec3 lit, float held, vec3 prior, vec3 target, vec2 weights, vec3 beam) {
    if (GiLiveCamera.w <= 0.0 || max(beam.r, max(beam.g, beam.b)) <= 0.0) return vec3(0.0);
    float weight = GiLiveCamera.w * (1.0 - smoothstep(38.0, LIVE_RANGE, length(lanternGiPosition)));
    if (weight <= 0.0) return vec3(0.0);
    vec3 at = GiLiveCamera.xyz + lanternGiPosition;
    // Toward the last blocks the trace can read, the solved beam comes back.
    vec3 edges = min(at, vec3(16 * SECTION_COUNTS) - at);
    weight *= smoothstep(1.0, 9.0, min(edges.x, min(edges.y, edges.z)));
    if (weight <= 0.0) return vec3(0.0);
    float cosLive = max(0.0, dot(lit, GiLiveSun.xyz));
    float seen = 0.0;
    float allowed = dot(weights, vec2(prior.x, target.x));
    if (cosLive > 0.0 && allowed > 0.0) {
        // Distances are even integers in [0, 62]. Keep both exact in one register
        // across the trace. Each endpoint can lose only its own local contribution.
        float reach = prior.z + 64.0 * target.z;
        vec2 withheld = weights * vec2(prior.x - prior.y, target.x - target.y);
        if (lanternLiveSeen < 0.0) {
            lanternLiveSeen = lanternLiveVisibility(lanternLiveStart(at, facing), GiLiveSun.xyz, at,
                lanternLiveAxis(facing));
        }
        vec2 distances = vec2(mod(reach, 64.0), floor(reach / 64.0));
        vec2 blocked = step(vec2(lanternMissingEntry), distances);
        seen = lanternLiveSeen * max(0.0, allowed - dot(withheld, blocked));
    }
    return weight * beam * (seen * cosLive - held);
}
#endif
