#ifndef LANTERN_COARSE_DIFFUSE
#define LANTERN_COARSE_DIFFUSE
#include <sunsunlantern:display_mapping.glsl>

// Fixed inspection transfer; no adaptive mapping.
vec3 giToLinear(vec3 s) { return lanternSRGBToLinear(s); }
// A glowing face shows its own texture, as bright on average as the light the solver sends out from it.
// The solved glow is one colour a face: added as it is, it covered the texture and paled the block by day.
// 0.4 is the mean linear luminance of a typical glowing block's texture (glowstone 0.33, shroomlight 0.44).
vec3 lanternGlow(vec3 emitted, vec3 reflectance) {
    return reflectance * (dot(emitted, vec3(0.2126, 0.7152, 0.0722)) / 0.4);
}
vec3 giToDisplay(vec3 linear) { return lanternLinearToSRGB(linear); }

layout(std140) uniform LanternCoarse {
    ivec4 CoarseGrid; // captured section width, height, depth; inspection layer
    ivec4 CoarseOrigin; // captured section origin; display clock in ms
    ivec4 CoarseCamera; // integer world eye; retain exact block coordinates near world limits
    vec4 CoarseFraction; // fractional eye
    vec4 CoarsePrimary; // the solved Sun's direction; the beam's power this frame
    vec4 CoarseBeam; // the beam's colour this frame; exposure gain
    vec4 CoarseSkyLight; // the sky's colour and power this frame
    vec4 CoarseMesh; // twilight weight for the coarse mesh fallback; blocks the tiles reach past render distance; fade width;
                     // daylight weight for Distant Horizons' mesh past the tiles
    ivec4 CoarseLevelGrid; // merged-cell tiles: captured cell-section width, height, depth; 1 tints their faces
    ivec4 CoarseLevelOrigin; // their cell-section origin; their detail level, zero when there are none
};
// One table for every world-anchored tile. Its first 128 rows are a directory in
// blocks of 32, two for each detail level: a tile's first row, its hash mask plus
// one and the start and length of its first fade in; then the table it is fading
// in from, with that fade's start and length in milliseconds. A level's tiles are
// cubes of 64 of its cells, and its keys are cell positions. The low nine bits of
// the mask plus one are the table's detail: zero, or the shift to the cubes of
// cells whose faces of one direction share an entry (a far tile that neither the
// beam nor the sky reaches).
uniform isampler2D LanternCoarseKeys;
uniform sampler2D LanternCoarseLight;

uint lanternCoarseHash(ivec3 cell, int face) {
    uint h = uint(cell.x) * 73856093u ^ uint(cell.y) * 19349663u
        ^ uint(cell.z) * 83492791u ^ uint(face + 1) * 1640531513u;
    return h ^ (h >> 16u);
}

// Availability is independent of RGB and of the share on screen. A solved
// receiver can be black or just starting to appear. Revocation owns the
// entire pixel, even outside the near collar, until the edit is confirmed.
const int LANTERN_MISSING = 0;
const int LANTERN_PENDING = 1;
const int LANTERN_REVOKED = 2;
const int LANTERN_SOLVED = 3;
struct LanternReceiver {
    int state;
    float shown;
};

// Only the source block keeps its mesh light. The captured byte is the
// ShadowVolume presence bit, shape flag and four emission bits. Outside that
// atlas a bright mesh is still our only evidence for a torch or lantern.
bool lanternMeshEmitter(vec3 normal) {
#if !defined(LANTERN_GI_TERRAIN) || defined(LANTERN_GI_ENTITY)
    return false;
#else
    ivec3 at = ivec3(floor(GiLiveCamera.xyz + lanternGiPosition - 0.025 * normal));
    if (GiLiveCamera.w > 0.0 && inVolume(at)) {
        int flags = worldVoxel(at, GiLiveAtlas.xyz).g;
        if ((flags & 128) != 0) return (flags & 15) != 0;
    }
    return lanternBlockSky.x > 13.5 / 15.0;
#endif
}

// Signed offsets to the first solid below and above a crossed quad, or zero
// with no support within four blocks. An absent face alone cannot certify air.
ivec2 lanternCrossedSupports() {
#if defined(LANTERN_GI_TERRAIN) && !defined(LANTERN_GI_ENTITY)
    ivec3 at = ivec3(floor(GiLiveCamera.xyz + lanternGiPosition));
    if (GiLiveCamera.w <= 0.0 || !inVolume(at)) return ivec2(0);
    int y = at.y & 15;
    uint column = worldSolidColumn(at, GiLiveAtlas.xyz) << 4;
    if (y < 4 || y >= 12) {
        // Cleared slots have zero masks. Never reach a neighbouring section
        // through one, even when the neighbour already has a solved face.
        ivec3 other = at + ivec3(0, y < 4 ? -16 : 16, 0);
        if (inVolume(other) && (worldVoxel(at, GiLiveAtlas.xyz).g & 128) != 0) {
            uint beside = worldSolidColumn(other, GiLiveAtlas.xyz);
            column |= y < 4 ? beside >> 12 : beside << 20;
        }
    }
    column >>= y; // bit 4 is the card, bits 0..3 below and 5..8 above
    int below = (column & 8u) != 0u ? -1 : (column & 4u) != 0u ? -2
              : (column & 2u) != 0u ? -3 : (column & 1u) != 0u ? -4 : 0;
    int above = (column & 32u) != 0u ? 1 : (column & 64u) != 0u ? 2
              : (column & 128u) != 0u ? 3 : (column & 256u) != 0u ? 4 : 0;
    return ivec2(below, above);
#else
    return ivec2(0);
#endif
}

// Keep the two original upward faces first, including non-cube supports.
// Only a miss can add the more distant floor, then the ceiling's underside.
ivec2 lanternCrossedExtra(ivec2 supports) {
    return supports.x < -2 ? supports : ivec2(supports.y, 0);
}

// Alpha is zero for missing faces, one for faces excluded from filtering, and
// the face's class plus one for eligible faces: [2, 3] in shade, [4, 5] in the beam, [6, 7] in a beam
// coloured by glass.
// The 3 by 3 Sun mask of the face lanternCoarseTable last found, or zero: bit x + 3 y across the face is
// set where the Sun reaches it, and bit 4 is the centre, whose light the table holds.
int lanternCoarseSunMask = 0;
// While a tile fades to a newly solved table: the mask of the table it showed before and how far the fade is.
int lanternCoarsePriorMask = 0;
float lanternCoarseFade = 1.0;
// Appearance travels with the winning table, including a borrowed face or a
// merged-cell hit inside the bounds of a still pending block-detail tile.
float lanternCoarseAppearance = 1.0;
int lanternCoarseArrival = 0;
// For a newly found face, repeat the receiver search against the directory
// just before that arrival. The previous winner can be a different face or level.
bool lanternCoarseLookingBack = false;
int lanternCoarseCutoff = 0;
// Inverse stereographic projection. The disk at (4, 0) is the lower
// hemisphere. Both fields use the same encoding, see GiSunDirection.
vec3 lanternSolvedDirection(vec2 uv) {
    bool lower = uv.x > 2.0;
    if (lower) uv.x -= 4.0;
    float r2 = dot(uv, uv);
    return vec3(2.0 * uv.x, lower ? r2 - 1.0 : 1.0 - r2, 2.0 * uv.y) / (1.0 + r2);
}

// Visibility class, blocker bound and source direction of each table.
vec4 lanternCoarseSun = vec4(0.0), lanternCoarsePriorSun = vec4(0.0);
// What lamps gave the face lanternCoarseCompleted last found, before the face reflects it.
vec3 lanternCoarseLamps = vec3(0.0);
#ifdef LANTERN_GI_TERRAIN
// Solved white beam to remove and coverage for each endpoint. Glass keeps its own beam.
vec4 lanternCoarseDirect = vec4(0.0), lanternCoarsePriorDirect = vec4(0.0);
vec4 lanternCoarseCoverage(vec4 endpoint, float difference, vec3 solved, float cosine) {
    if (endpoint.x >= 5.0) return vec4(0.0);
    float share = clamp(float(endpoint.x >= 3.0) + difference, 0.0, 1.0);
    return vec4(share * cosine, lanternLiveCoverage(endpoint.x, share, int(endpoint.y), solved));
}
#endif

// The texel of a table's entry and its flags, or x below zero. group is 8192 for the entry of a cube of
// cells (its position the key) and zero for a single face's.
// Faces of one direction side by side in their plane share a block of sixteen entries, four by four as they
// lie, four texels square in a table of four rows or more: neighbouring fragments read neighbouring texels.
// The hash is of the block, and each later try moves the whole block. As CoarseAtlas.place.
ivec3 lanternCoarseSlot(int mask, int firstRow, ivec3 cell, int face, int group) {
    ivec2 low = (face < 2 ? cell.xz : face < 4 ? cell.xy : cell.zy) & 3;
    ivec3 dropped = face < 2 ? ivec3(2, 0, 2) : face < 4 ? ivec3(2, 2, 0) : ivec3(0, 2, 2);
    uint h = lanternCoarseHash(cell >> dropped, face);
    uint step = ((h >> 11u) << 1u) | 1u, blocks = uint(mask + 1) >> 4u;
    int pageRows = textureSize(LanternCoarseKeys, 0).y;
    for (int probe = 0; probe < 32; probe++) {
        uint block = (h + uint(probe) * step) & (blocks - 1u);
        uint slot = mask >= 2047 ? ((block >> 7u) * 4u + uint(low.y)) * 512u + (block & 127u) * 4u + uint(low.x)
            : block * 16u + uint(4 * low.y + low.x);
        // Past the texture's height the rows go on in pages 512 texels wide beside the first.
        int row = firstRow + int(slot >> 9u);
        int page = row / pageRows;
        ivec2 at = ivec2(page * 512 + int(slot & 511u), row - page * pageRows);
        ivec4 key = texelFetch(LanternCoarseKeys, at, 0);
        if (key.w == 0) break;
        if ((key.w & 8199) == (face + 1 | group) && all(equal(key.xyz, cell))) return ivec3(at, key.w);
    }
    return ivec3(-1);
}

// detail is a directory entry's second value: the hash mask plus one and, in its low nine bits, the shift.
vec4 lanternCoarseTable(int detail, int firstRow, ivec3 cell, int face, vec3 albedo, int mode) {
    lanternCoarseSunMask = 0;
    int mask = (detail & ~511) - 1, shift = detail & 511;
    ivec3 hit = lanternCoarseSlot(mask, firstRow, cell >> shift, face, shift > 0 ? 8192 : 0);
    // A face that glows has its own entry beside its cube's.
    if (shift > 0 && hit.x >= 0 && (hit.z & 16384) != 0) {
        ivec3 own = lanternCoarseSlot(mask, firstRow, cell, face, 0);
        if (own.x >= 0) hit = own;
    }
    if (hit.x >= 0) {
        {
            ivec2 at = hit.xy;
            ivec4 key = ivec4(0, 0, 0, hit.z);
            ivec2 base = ivec2(at.x * 5, at.y);
            vec4 incident = texelFetch(LanternCoarseLight, base, 0);
            if (incident.a < 1.0) return vec4(0.0);
            vec4 beam = texelFetch(LanternCoarseLight, base + ivec2(1, 0), 0);
            vec4 sky = texelFetch(LanternCoarseLight, base + ivec2(2, 0), 0);
            lanternCoarseSun = vec4(incident.a, float((key.w >> 15) & 31), beam.a, sky.a);
            if (mode == 5) {
                return vec4(vec3(incident.a - (incident.a >= 5.0 ? 5.0 : incident.a >= 3.0 ? 3.0 : 1.0)), 1.0);
            }
            if (mode == 7) {
                vec3 axis = face < 2 ? vec3(0,1,0) : face < 4 ? vec3(0,0,1) : vec3(1,0,0);
                vec3 normal = ((face & 1) == 0 ? -1.0 : 1.0) * axis;
                return vec4(0.35 + 0.35 * axis + 0.10 * normal, 1.0);
            }
            int layer = mode >= 1 && mode <= 4 ? max(1, mode - 1) : 0;
            bool emissive = (key.w & 8) != 0;
            lanternCoarseSunMask = (key.w >> 4) & 511;
            // A table keeps a face's light by its source: the beam's and the sky's for a source of strength
            // one, and lamps'. Its light now is those at this frame's strengths; see lanternSourced.
            vec3 fromBeam = layer > 1 ? vec3(0.0)
                : CoarsePrimary.w * CoarseBeam.rgb * beam.rgb;
            vec3 fromSky = layer == 1 || layer == 3 ? vec3(0.0)
                : CoarseSkyLight.w * CoarseSkyLight.rgb * sky.rgb;
            vec3 fromLamps = layer == 1 || layer == 2 ? vec3(0.0)
                : texelFetch(LanternCoarseLight, base + ivec2(3, 0), 0).rgb;
            vec3 value = fromBeam + fromSky + fromLamps;
            lanternCoarseLamps = fromLamps;
            if (mode == 0 || mode == 1) {
                value = giToLinear(albedo) * value;
                if (emissive) value += lanternGlow(texelFetch(LanternCoarseLight, base + ivec2(4, 0), 0).rgb, giToLinear(albedo));
            }
            float filterClass = mode == 0 && !emissive ? incident.a + 1.0 : 1.0;
            return vec4(value, filterClass);
        }
    }
    return vec4(0.0);
}

// The face's own tile, inside the captured sections. A tile that has just been
// solved again fades in from the table it showed before.
bool lanternCoarseInside(int level, ivec3 cell) {
    ivec3 section = (cell >> 4) - (level == 0 ? CoarseOrigin.xyz : CoarseLevelOrigin.xyz);
    return all(greaterThanEqual(section, ivec3(0)))
        && all(lessThan(section, level == 0 ? CoarseGrid.xyz : CoarseLevelGrid.xyz));
}

ivec2 lanternCoarseEntry(int level, ivec3 cell) {
    ivec3 tile = cell >> 6;
    int index = (tile.x & 31) + 32 * ((tile.z & 31) + 32 * (tile.y & 15));
    return ivec2(index & 511, (index >> 9) + 64 * min(level, 1));
}

vec4 lanternCoarseCompleted(int level, ivec3 cell, int face, vec3 albedo, int mode) {
    lanternCoarseFade = 1.0;
    lanternCoarseLamps = vec3(0.0);
    if (!lanternCoarseInside(level, cell)) return vec4(0.0);
    ivec2 at = lanternCoarseEntry(level, cell);
    ivec4 entry = texelFetch(LanternCoarseKeys, at, 0);
    if (entry.y == 0) return vec4(0.0);
    ivec4 prior;
    if (lanternCoarseLookingBack) {
        prior = texelFetch(LanternCoarseKeys, at + ivec2(0, 32), 0);
        if (entry.w > 0 && entry.z >= lanternCoarseCutoff) return vec4(0.0);
        if (prior.y != 0 && prior.z >= lanternCoarseCutoff) {
            entry.xy = prior.xy;
            prior.y = 0;
        }
    }
    vec4 solved = lanternCoarseTable(entry.y, entry.x, cell, face, albedo, mode);
    if (solved.a <= 0.0) return solved;
    lanternCoarseArrival = entry.z;
    lanternCoarseAppearance = entry.w > 0 ? clamp(float(CoarseOrigin.w - entry.z) / float(entry.w), 0.0, 1.0) : 1.0;
    vec4 sun = lanternCoarseSun;
    // The shadow's edge fades with the light: each table's edge at the share its light has.
    int sunMask = lanternCoarseSunMask;
    if (!lanternCoarseLookingBack) prior = texelFetch(LanternCoarseKeys, at + ivec2(0, 32), 0);
    if (prior.y == 0) return solved;
    float weight = clamp(float(CoarseOrigin.w - prior.z) / float(prior.w), 0.0, 1.0);
    if (weight >= 1.0) return solved;
    vec3 lamps = lanternCoarseLamps;
    vec4 before = lanternCoarseTable(prior.y, prior.x, cell, face, albedo, mode);
    lanternCoarsePriorSun = lanternCoarseSun;
    lanternCoarseSun = sun;
    lanternCoarsePriorMask = lanternCoarseSunMask;
    lanternCoarseSunMask = sunMask;
    if (before.a <= 0.0) {
        // Only this table lacked the face. Check the other receivers before
        // assigning the missing share to the mesh.
        if (weight < lanternCoarseAppearance) {
            lanternCoarseArrival = prior.z;
            lanternCoarseAppearance = weight;
        }
        lanternCoarseLamps = lamps;
        return solved;
    }
    lanternCoarseLamps = mix(lanternCoarseLamps, lamps, weight);
    lanternCoarseFade = weight;
    return vec4(mix(before.rgb, solved.rgb, weight), solved.a == before.a ? solved.a : 1.0);
}

// A face beside this one and how far the two share their light; -1 without such a face, or where it glows.
vec4 lanternCoarseNeighbor(int level, ivec3 cell, int face, vec3 albedo, float filterClass) {
    vec4 sampleValue = lanternCoarseCompleted(level, cell, face, albedo, 0);
    // Patches count sky hits over ray sets of different sizes, so one open
    // wall reports 31/60 beside 12/24. Requiring equal classes left a hard
    // edge between such rows. Blend fully up to two rays in 24 apart and not
    // at all from a quarter of the sky, where a roof edge really begins.
    float alike = 1.0 - smoothstep(1.0 / 12.0, 0.25, abs(sampleValue.a - filterClass));
    // The beam is one value on every face of an orientation it reaches, so two such faces
    // exchange light whatever their sky classes and the beam stays exact. A face in the beam
    // and a face in shade are a whole class apart and never blend: the shadow edge stays sharp.
    if (filterClass >= 4.0) alike = float(sampleValue.a >= 4.0);
    // A beam coloured by glass is its own face's alone: such a face exchanges with none.
    if (filterClass >= 6.0 || sampleValue.a >= 6.0) alike = 0.0;
    return vec4(sampleValue.rgb, sampleValue.a > 1.0 ? alike : -1.0);
}

vec3 lanternCoarseInterpolate(int level, vec4 incident, vec3 local, vec3 axis, ivec3 cell, int face, vec3 albedo) {
    // Stable coplanar faces exchange light: in shade in proportion to how alike
    // their sky classes are, in the beam with every face in the beam.
    ivec3 u = axis.x > 0.5 ? ivec3(0, 1, 0) : ivec3(1, 0, 0);
    ivec3 v = axis.z > 0.5 ? ivec3(0, 1, 0) : ivec3(0, 0, 1);
    vec3 center = fract(local) - 0.5;
    vec2 delta = vec2(dot(center, vec3(u)), dot(center, vec3(v)));
    u *= delta.x < 0.0 ? -1 : 1;
    v *= delta.y < 0.0 ? -1 : 1;
    vec2 weight = abs(delta);
    // What lamps gave has no edge where the sky's share changes: a lamp's light falls off evenly over a floor
    // whatever sky each square sees. Shared by class alone, the floor before a lit doorway was drawn in
    // squares, each of one brightness. Every solved face of the direction that does not glow shares the
    // lamps' part (open), as lanternLampShare does around the camera; the rest shares by class (held).
    vec3 lamps = lanternCoarseLamps;
    vec4 sideU = lanternCoarseNeighbor(level, cell + u, face, albedo, incident.a);
    vec3 lampsU = lanternCoarseLamps;
    vec4 sideV = lanternCoarseNeighbor(level, cell + v, face, albedo, incident.a);
    vec3 lampsV = lanternCoarseLamps;
    vec2 open = vec2(float(sideU.a >= 0.0), float(sideV.a >= 0.0));
    vec2 held = max(vec2(sideU.a, sideV.a), 0.0);
    vec3 left = mix(incident.rgb, sideV.rgb, weight.y * held.y);
    vec3 right = sideU.rgb;
    float full = min(held.x, held.y);
    // Without lamps the corner matters only where both sides share by class.
    bool lit = lamps.r + lamps.g + lamps.b + lampsU.r + lampsU.g + lampsU.b + lampsV.r + lampsV.g + lampsV.b > 0.0;
    float corner = -1.0;
    vec3 lampsD = vec3(0.0);
    if (open.x * open.y > 0.0 && (lit || full > 0.0)) {
        vec4 diagonal = lanternCoarseNeighbor(level, cell + u + v, face, albedo, incident.a);
        corner = diagonal.a;
        lampsD = lanternCoarseLamps;
        if (full > 0.0) right = mix(right, diagonal.rgb, weight.y * max(corner, 0.0));
        full = min(full, corner);
    }
    vec3 light = mix(left, right, weight.x * held.x);
    // Where every neighbour shares fully the lamps' part is shared already.
    if (lit && full < 0.999) {
        vec3 rightHeld = lampsU, rightOpen = lampsU;
        if (corner >= 0.0) {
            if (held.x * held.y > 0.0) rightHeld = mix(lampsU, lampsD, weight.y * corner);
            rightOpen = mix(lampsU, lampsD, weight.y);
        }
        light += giToLinear(albedo) * (mix(mix(lamps, lampsV, weight.y * open.y), rightOpen, weight.x * open.x)
            - mix(mix(lamps, lampsV, weight.y * held.y), rightHeld, weight.x * held.x));
    }
    return light;
}

// One third of a face, or of the face beside it when the place is past the face's edge: lit or not. beside
// holds the masks of the faces of the same plane on the sides the point is nearer, along U, along V and
// across the corner, each -1 where there is no such face; the edge third of the nearest face that is there
// stands in for a missing one.
float lanternMaskBit(int mask, ivec3 beside, ivec2 at) {
    bvec2 past = bvec2(at.x < 0 || at.x > 2, at.y < 0 || at.y > 2);
    ivec2 held = clamp(at, ivec2(0), ivec2(2));
    ivec2 across = ivec2(at.x < 0 ? 2 : at.x > 2 ? 0 : at.x, at.y < 0 ? 2 : at.y > 2 ? 0 : at.y);
    int from = mask;
    ivec2 third = held;
    if (past.x && past.y && beside.z >= 0) { from = beside.z; third = across; }
    else if (past.x && beside.x >= 0) { from = beside.x; third = ivec2(across.x, held.y); }
    else if (past.y && beside.y >= 0) { from = beside.y; third = ivec2(held.x, across.y); }
    return float((from >> (third.x + 3 * third.y)) & 1);
}

// How much of the beam reaches a point of a face whose nine thirds are each lit or not (bit 0 the low corner,
// rows of three): the bits stand at the centres of the thirds, and the edge between lit and unlit runs where the
// value between them passes one half, about a pixel of a block texture soft. A shadow's edge then crosses the
// face as a line, and one unlit third among lit ones is a round spot, where taking the bit of the third
// itself drew squares. In the outer sixth of a face the value runs on to the thirds of the face beside it,
// so the line goes on across the faces' border; with no face beside, the edge third is held to the border,
// which drew a step at every border the edge crossed.
float lanternMaskCover(int mask, vec2 q, ivec3 beside) {
    vec2 p = q * 3.0 - 0.5;
    ivec2 low = ivec2(floor(p));
    vec2 f = p - vec2(low);
    float value = mix(
        mix(lanternMaskBit(mask, beside, low), lanternMaskBit(mask, beside, low + ivec2(1, 0)), f.x),
        mix(lanternMaskBit(mask, beside, low + ivec2(0, 1)), lanternMaskBit(mask, beside, low + ivec2(1, 1)), f.x),
        f.y);
    return smoothstep(0.4, 0.6, value);
}

float lanternMaskCover(int mask, vec2 q) { return lanternMaskCover(mask, q, ivec3(-1)); }

// The sides of a face a point of it is nearer than a sixth of a block, along U and V: -1, 0 or 1.
ivec2 lanternMaskSides(vec2 q) {
    return ivec2(greaterThan(q, vec2(5.0 / 6.0))) - ivec2(lessThan(q, vec2(1.0 / 6.0)));
}

ivec3 lanternFaceNormal(int face) {
    int sign = (face & 1) == 0 ? -1 : 1;
    return face < 2 ? ivec3(0, sign, 0) : face < 4 ? ivec3(0, 0, sign) : ivec3(sign, 0, 0);
}

// Filter and relight only the winning face, after the priority search.
// Keep interpolation out of the loop over candidate cells and detail levels.
vec4 lanternCoarseShade(vec4 completed, int level, ivec3 at, vec3 local, vec3 axis, int face, bool fullFace,
                        vec3 albedo, int mode) {
    vec3 scaled = (local + vec3(CoarseCamera.xyz & ((1 << level) - 1))) / float(1 << level);
    int sunMask = lanternCoarseSunMask, priorMask = lanternCoarsePriorMask;
    float fade = lanternCoarseFade;
    float appearance = lanternCoarseAppearance;
    int arrival = lanternCoarseArrival;
    vec4 sun = lanternCoarseSun, priorSun = lanternCoarsePriorSun;
    vec3 normal = vec3(lanternFaceNormal(face));
    vec3 current = lanternSolvedDirection(sun.zw);
    vec3 previous = fade < 1.0 ? lanternSolvedDirection(priorSun.zw) : current;
    float cosine = max(0.0, dot(normal, current));
    float oldCosine = max(0.0, dot(normal, previous));
    float currentDelta = 0.0, priorDelta = 0.0;
    if (fade >= 1.0) priorMask = sunMask;
    vec3 value = fullFace && completed.a > 1.0
        ? lanternCoarseInterpolate(level, completed, scaled, axis, at, face, albedo) : completed.rgb;
    // A face the shadow's edge crosses: the beam is put where the Sun reaches the face, by its
    // thirds (lanternMaskCover), as lanternSunDetail does around the camera.
    if ((sunMask | priorMask) != 0 && fullFace && mode == 0) {
        vec2 plane = face >= 4 ? scaled.yz : face >= 2 ? scaled.xy : scaled.xz;
        vec2 q = fract(plane);
        currentDelta = lanternMaskCover(sunMask, q) - float((sunMask >> 4) & 1);
        priorDelta = lanternMaskCover(priorMask, q) - float((priorMask >> 4) & 1);
        float difference = mix(priorDelta * oldCosine, currentDelta * cosine, fade);
        value = max(vec3(0.0), value + giToLinear(albedo)
            * (difference * CoarsePrimary.w) * CoarseBeam.rgb);
    }
    lanternCoarseAppearance = appearance;
    lanternCoarseArrival = arrival;
    lanternCoarseFade = fade;
    lanternCoarseSun = sun;
    lanternCoarsePriorSun = priorSun;
#ifdef LANTERN_GI_TERRAIN
    lanternCoarseDirect = lanternCoarseCoverage(sun, currentDelta, current, cosine);
    lanternCoarsePriorDirect = vec4(0.0);
    if (fade < 1.0) {
        lanternCoarsePriorDirect = lanternCoarseCoverage(priorSun, priorDelta, previous, oldCosine);
        lanternCoarseDirect.x = mix(lanternCoarsePriorDirect.x, lanternCoarseDirect.x, fade);
    }
#endif
    return vec4(value, completed.a);
}

// Whether a fragment at this cell of a level can find no face there. Every receiver it may read lies within
// a cell to each side, one above and five below: in the cell's own tile or, at a tile's border, one beside
// it. Each of those tiles either has no table, or its table says so: it keeps an entry (direction 6, one
// past a face's) for each cube of eight cells with a cell in reach of one of its faces, with a bit from
// bit 16 up for each layer of the cube that holds such a cell. See CoarseAtlas.MARKER.
bool lanternCoarseNone(int level, ivec3 cell) {
    ivec3 low = (cell - ivec3(1, 5, 1)) >> 6, high = (cell + 1) >> 6;
    for (int z = low.z; z <= high.z; z++) for (int y = low.y; y <= high.y; y++) for (int x = low.x; x <= high.x; x++) {
        ivec4 entry = texelFetch(LanternCoarseKeys, lanternCoarseEntry(level, ivec3(x, y, z) << 6), 0);
        if (entry.y == 0) continue;
        ivec3 marker = lanternCoarseSlot((entry.y & ~511) - 1, entry.x, cell >> 3, 6, 0);
        if (marker.x >= 0 && ((marker.z >> (16 + (cell.y & 7))) & 1) != 0) return false;
    }
    return true;
}

// The same for both details. A seabed's faces under water are never solved: asking for each receiver in
// turn, at both details, cost a frame over an ocean at a long render distance more than everything else
// the tiles do.
bool lanternCoarseEmpty(ivec3 cell) {
    int level = CoarseLevelOrigin.w;
    return lanternCoarseNone(0, cell) && (level <= 0 || lanternCoarseNone(level, cell >> level));
}

// A captured tile without a published table is pending. Even a complete
// table may omit a face (covered blocks, seabeds). Both need a mesh until
// there is a matching face. A solve in flight keeps any old table usable.
LanternReceiver lanternCoarseMiss(ivec3 cell) {
    int level = lanternCoarseInside(0, cell) ? 0 : CoarseLevelOrigin.w;
    ivec3 at = cell >> level;
    bool pending = lanternCoarseInside(level, at)
        && texelFetch(LanternCoarseKeys, lanternCoarseEntry(level, at), 0).y == 0;
    return LanternReceiver(pending ? LANTERN_PENDING : LANTERN_MISSING, 0.0);
}

// Enumerate cells in the same priority order for the displayed and previous
// directory. A check for a cube's own top can stop borrowing without a hit.
bool lanternCoarseCandidate(int attempt, ivec3 cell, int face, bool fullFace, bool crossed, bool insetTop,
                            vec3 normal, out ivec3 at, out int side, out bool deeper, out bool checkTop) {
    const ivec3 down = ivec3(0, -1, 0);
    at = cell;
    side = face;
    deeper = false;
    checkTop = false;
    if (crossed) {
#if defined(LANTERN_GI_TERRAIN) && !defined(LANTERN_GI_ENTITY)
        // Sign extend the selected four-bit offset. The fourth field is zero.
        int dy = (face << (28 - 4 * attempt)) >> 28;
#else
        // Without the block atlas only the first floor is available.
        int dy = attempt == 0 ? -1 : 0;
#endif
        at.y += dy;
        side = int(dy < 0);
        deeper = attempt == 0;
        return dy != 0;
    }
    if (fullFace) {
        if (attempt == 0) return true;
        if (attempt == 1) {
            at += lanternFaceNormal(face);
            return true;
        }
#ifdef LANTERN_GI_TERRAIN
        // Doors and cauldrons can borrow from the ground. A cube with a
        // solved top keeps its mesh, as do emitters and DH cubes.
        side = 1;
        if (attempt == 2) {
            checkTop = true;
            return !lanternMeshEmitter(normal);
        }
        at += down;
        deeper = true;
        return attempt == 3;
#else
        return false;
#endif
    }
    if (insetTop) {
        side = 1;
        if (attempt == 1) at += down;
        return attempt < 2;
    }
    // A shaped surface tries its own face, top, inward neighbour, then
    // the three cells below it. Emitters keep their own light on a miss.
    if (attempt == 0) return true;
    if (attempt == 2) {
        at -= lanternFaceNormal(face);
        return true;
    }
    side = 1;
    if (attempt == 1) return !lanternMeshEmitter(normal);
    deeper = attempt == 3;
    at += deeper ? down : 3 * down;
    return true;
}

vec4 lanternCoarseLookup(ivec3 cell, vec3 local, vec3 axis, int face, bool fullFace, bool crossed,
                         bool insetTop, vec3 albedo, vec3 normal, int mode) {
    vec4 found = vec4(0.0);
    int level, side;
    ivec3 hit;
    bool direct;
    for (int attempt = 0; attempt < 5; attempt++) {
        ivec3 at;
        bool deeper, checkTop;
        if (!lanternCoarseCandidate(attempt, cell, face, fullFace, crossed, insetTop, normal,
                                    at, side, deeper, checkTop)) break;
        // Try both depths within each detail level before moving on.
        for (int detail = 0; detail < 2; detail++) {
            level = detail == 0 ? 0 : CoarseLevelOrigin.w;
            hit = at >> level;
            for (int depth = 0; depth < 2; depth++) {
                found = lanternCoarseCompleted(level, hit, side, albedo, mode);
                // Never step past a solid, even when one cell spans several blocks.
#if defined(LANTERN_GI_TERRAIN) && !defined(LANTERN_GI_ENTITY)
                if (found.a > 0.0 || !deeper
                    || (crossed && face < 0 && ((cell.y + (face >> 28)) >> level) == hit.y)) break;
#else
                if (found.a > 0.0 || !deeper) break;
#endif
                hit.y--;
            }
            if (found.a > 0.0 || CoarseLevelOrigin.w <= 0) break;
        }
        if (found.a > 0.0) {
            if (checkTop) return vec4(0.0);
            direct = fullFace && attempt == 0;
            break;
        }
    }
    if (found.a <= 0.0) return found;
    found = lanternCoarseShade(found, level, hit, local, axis, side, direct, albedo, mode);
    if (level != 0 && (CoarseLevelGrid.w & 1) != 0) found.rgb *= vec3(1.0, 0.35, 1.0);
    bool turned = !crossed && side != face;
    // As lanternDiffuse does: in the top's beam the face takes the Sun at its own angle. A class of four
    // or more is a face in the beam.
    if (turned && mode == 0 && found.a >= 4.0) {
        vec3 target = lanternSolvedDirection(lanternCoarseSun.zw);
        float exchange = max(0.0, dot(normal, target)) - max(0.0, target.y);
        if (lanternCoarseFade < 1.0) {
            vec3 old = lanternSolvedDirection(lanternCoarsePriorSun.zw);
            exchange = mix(max(0.0, dot(normal, old)) - max(0.0, old.y), exchange, lanternCoarseFade);
        }
#ifdef LANTERN_GI_TERRAIN
        if (found.a < 6.0) lanternCoarseDirect.x += exchange;
#endif
        found.rgb = max(vec3(0.0), found.rgb + giToLinear(albedo) * CoarsePrimary.w * CoarseBeam.rgb * exchange);
    }
#ifdef LANTERN_GI_TERRAIN
    // The live beam takes the place of the solved one around the camera, as in lanternDiffuse.
    vec2 weights = vec2(1.0 - lanternCoarseFade, lanternCoarseFade);
    float coverage = dot(weights, vec2(lanternCoarsePriorDirect.y, lanternCoarseDirect.y));
    if (mode == 0 && (lanternCoarseDirect.x > 0.0 || coverage > 0.0)) {
        vec3 lit = crossed ? vec3(lanternFaceNormal(side)) : normal;
        found.rgb = max(vec3(0.0), found.rgb + giToLinear(albedo) * lanternLiveBeam(normal, lit,
            lanternCoarseDirect.x, lanternCoarsePriorDirect.yzw, lanternCoarseDirect.yzw, weights,
            CoarsePrimary.w * CoarseBeam.rgb));
    }
#endif
    return found;
}

// Normal terrain and DH both sample the same world-space completed faces. Past
// the block-detail tiles, Distant Horizons' merged cells are found in the
// tiles of their level.
// Position is camera relative; integer eye coordinates are added after floor.
vec3 lanternCoarseValue(vec3 albedo, vec3 normal, vec3 position, int mode, out LanternReceiver receiver) {
    vec3 local = position + CoarseFraction.xyz;
    vec3 axis = abs(normal);
    int face = axis.y > 0.99 ? int(normal.y > 0.0) : axis.z > 0.99 ? 2 + int(normal.z > 0.0)
        : axis.x > 0.99 ? 4 + int(normal.x > 0.0) : -1;
#ifdef LANTERN_GI_ENTITY
    bool fullFace = false, crossed = false;
#else
    bool fullFace = face >= 0 && dot(axis, abs(local - round(local))) <= 0.025;
    bool crossed = face < 0 && axis.y < 0.05;
#endif
    ivec3 cell = CoarseCamera.xyz + ivec3(floor(fullFace ? local - 0.025 * normal : local));
    // The same receivers, in the same order, as lanternDiffuse reads around the camera.
#ifdef LANTERN_GI_ENTITY
    bool insetTop = false;
#else
    bool insetTop = !fullFace && !crossed && normal.y >= 0.99;
#endif
    bool shaped = !fullFace && !crossed && !insetTop;
    if (shaped && face < 0) {
        face = axis.y >= max(axis.x, axis.z) ? int(normal.y > 0.0)
            : axis.z >= axis.x ? 2 + int(normal.z > 0.0) : 4 + int(normal.x > 0.0);
    }
    if (shaped) cell = CoarseCamera.xyz + ivec3(floor(local - 0.025 * normal));
    // The marker reaches just one cell below a ceiling. Keep its cheap
    // rejection for ordinary faces and seabeds without widening every tile.
    ivec2 supports = crossed ? lanternCrossedSupports() : ivec2(0);
    if (supports.y <= 1 && lanternCoarseEmpty(cell)) {
        receiver = lanternCoarseMiss(cell);
        return vec3(0.0);
    }
#if defined(LANTERN_GI_TERRAIN) && !defined(LANTERN_GI_ENTITY)
    // Crossed cards have no axial face. Use its word for three signed
    // candidate offsets (low nibbles) and the solid stop (high nibble).
    // Each offset is in [-4, 4]. Zero ends the search.
    if (crossed) {
        ivec2 extra = lanternCrossedExtra(supports);
        face = 15 | ((extra.x & 15) << 4) | (extra.y << 8) | (supports.x << 28);
    }
#endif
    // A same-face exchange has already blended its two tables. Only an
    // appearing face needs the second search. Bypass the current marker on
    // that pass because the previous table can contain a different face.
    // Keep the passes separate so the compiler can discard look-back state
    // from the common path and avoid carrying a whole lookup around a loop.
    lanternCoarseLookingBack = false;
    vec4 found = lanternCoarseLookup(cell, local, axis, face, fullFace, crossed, insetTop, albedo, normal, mode);
    if (found.a <= 0.0) {
        receiver = lanternCoarseMiss(cell);
        return vec3(0.0);
    }
    receiver = LanternReceiver(LANTERN_SOLVED, lanternCoarseAppearance);
    vec3 value = found.rgb;
    if (receiver.shown >= 1.0) return value;
    lanternCoarseLookingBack = true;
    lanternCoarseCutoff = lanternCoarseArrival;
    vec4 before = lanternCoarseLookup(cell, local, axis, face, fullFace, crossed, insetTop, albedo, normal, mode);
    if (before.a > 0.0) {
        // Only the part neither solved endpoint covers belongs to the mesh.
        float old = (1.0 - receiver.shown) * lanternCoarseAppearance;
        float covered = receiver.shown + old;
        if (covered > 0.0) value = mix(before.rgb, value, receiver.shown / covered);
        receiver.shown = covered;
    }
    return value;
}

// DH alone fades out over the last blocks of reach. This does not
// change availability or the appearance of the table we actually sampled.
float lanternCoarseShown(LanternReceiver receiver, vec3 position) {
    float shown = receiver.shown;
    if (CoarseMesh.y > 0.0) {
        float away = max(abs(position.x), abs(position.z));
        shown *= 1.0 - smoothstep(CoarseMesh.y - CoarseMesh.z, CoarseMesh.y, away);
    }
    return shown;
}

vec3 lanternCoarseInspect(vec3 albedo, vec3 normal, vec3 position, int mode) {
    LanternReceiver receiver;
    vec3 value = lanternCoarseValue(albedo, normal, position, mode, receiver);
    return mode >= 1 && mode <= 4 ? giToDisplay(value) : value;
}
#endif
