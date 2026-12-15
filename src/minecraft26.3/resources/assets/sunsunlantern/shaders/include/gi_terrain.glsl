// An entity's own shader already uses locations up to seven.
#ifdef LANTERN_GI_ENTITY
layout(location = 8) in vec3 lanternGiPosition;
layout(location = 9) in vec2 lanternBlockSky;
layout(location = 10) in vec3 lanternMaterialTint;
#else
layout(location = 5) in vec3 lanternGiPosition;
layout(location = 6) in vec2 lanternBlockSky;
layout(location = 7) in vec3 lanternMaterialTint;
layout(location = 8) in float lanternAuthoredPeak;
#endif

const int LANTERN_FACE_LAYERS = 7; // GiDisplayHistory.LAYERS
struct LanternDetailSun { vec4 direction; vec4 beam; vec4 region; };

layout(std140) uniform LanternGi {
    vec4 GiCameraInDomain;
    ivec4 GiOptions; // domain size, inspection layer, atlas origin, camera skylight flag
    vec4 GiPrimary; // the solved Sun's direction; the beam's power this frame
    vec4 GiBeam; // the beam's colour this frame; exposure gain
    vec4 GiSkyLight; // the sky's colour and power this frame
    vec4 GiSunTags;
    vec4 GiSunWeights;
    // Beam and sky strength (colour times power) of the Sun shown before each release's Sun; the fifth is
    // the one before a Sun that is solved and not yet released.
    vec4 GiPriorBeam[5];
    vec4 GiPriorSky[5];
    LanternDetailSun GiDetailSun[4];
    vec4 GiCollarBefore; // previous world-domain origin, rebased to the addressed domain
    vec4 GiCollarAfter; // completed target origin, and shared draw-clock progress
    vec4 GiLiveCamera; // the camera in the block volume the live beam is traced through; the live beam's share
    ivec4 GiLiveAtlas; // that volume's offset in its atlas
    ivec4 GiLiveOrigin; // its origin in the world
    vec4 GiLiveSun; // this frame's Sun direction, and whether a new solved Sun is still staging
};
uniform sampler2D LanternRadiance;
uniform sampler2D LanternRadianceValid;

#define LANTERN_GI_TERRAIN
#include <sunsunlantern:live_beam.glsl>
#include <sunsunlantern:coarse_diffuse.glsl>

ivec3 lanternGiSlot(ivec3 cell, int size) {
    ivec3 origin = ivec3(GiOptions.z, GiOptions.z >> 5, GiOptions.z >> 10);
    return (origin + cell) & (size - 1);
}

bool lanternGiContains(ivec3 cell, int size) {
    return all(greaterThanEqual(cell, ivec3(0))) && all(lessThan(cell, ivec3(size)));
}

// A face's light is solved for a Sun a few seconds old, and kept by its source: what the beam gave, what
// the sky gave, both for a source of strength one, and what lamps gave. The light it has now is those
// with the strength the beam and the sky have this frame, so dusk, dawn and weather change every face
// in every frame and a newly solved Sun moves only shadows.
vec3 lanternSourced(ivec2 texel, vec3 beam, vec3 sky) {
    return beam * texelFetch(LanternRadiance, texel + ivec2(1, 0), 0).rgb
        + sky * texelFetch(LanternRadiance, texel + ivec2(2, 0), 0).rgb
        + texelFetch(LanternRadiance, texel + ivec2(3, 0), 0).rgb;
}

// When a dark target has no measurable source proportions it cannot rescale
// the prior endpoint. Keep its light until the release actually fades it.
vec3 lanternStrengthRatio(vec3 now, vec3 stored) {
    vec3 ratio = clamp(now / max(stored, vec3(0.00000005)), vec3(0.0), vec3(64.0));
    return mix(ratio, vec3(1.0), equal(stored, vec3(0.0)));
}

// What multiplies a face's stored light to give its light under the given strengths.
vec3 lanternSourceRatio(ivec2 texel, vec3 stored, vec3 beam, vec3 sky) {
    vec3 now = lanternSourced(texel, beam, sky);
    return lanternStrengthRatio(now, stored);
}

// The release a face fading between two Suns belongs to; four for one solved and not yet released; or -1.
// A face on the ordinary fade has its old light at the new strength already (GiDisplayHistory.retarget).
int lanternSunGroup(float validity, float tag) {
    if (round(validity * 255.0) != 2.0) return -1;
    if (tag >= 0.0 && tag <= 1.0) return -1;
    for (int g = 0; g < 4; g++) if (GiSunTags[g] == tag) return g;
    return 4;
}

// The light a face showed for the Sun before was stored at that Sun's strength. This takes it to the
// strength its new light is stored at, so one ratio serves both ends of the fade. Set for a fragment
// before its neighbours are read.
vec3 lanternPriorScale = vec3(1.0);

// A source/visibility ticket has already admitted the target. The sixth texel
// carries the previous local contribution. A missing receiver used coarse light,
// while a revoked receiver was black before any replacement could be drawn.
#ifndef LANTERN_GI_SETTLED
float lanternProgress(float validity, inout float priorCoverage) {
    float code = round(validity * 255.0);
    float tag = priorCoverage;
    bool fullSunFace = tag < 0.0 || tag > 1.0;
    if (fullSunFace) priorCoverage = 1.0;
    if (code == 2.0) return fullSunFace ? dot(vec4(equal(GiSunTags, vec4(tag))), GiSunWeights) : 0.0;
    return (code - 3.0 + GiCameraInDomain.w) / 252.0;
}
#endif

// During a Sun change the live trace must explain the shadow held on screen. Code 2 freezes
// an uploaded row on its prior endpoint until the shared release switches the solved direction.
bool lanternHeldBeam(float validity) {
    return GiLiveSun.w > 0.0 && round(validity * 255.0) == 2.0;
}

// The thirds of a face of the near field that the Sun reaches, for the endpoint asked for; or -1 where the
// cell holds no such face. A face without a word is lit whole or not at all, by its place in the beam.
int lanternGiMask(ivec3 cell, int face, int size, bool old) {
    if (!lanternGiContains(cell, size)) return -1;
    ivec3 slot = lanternGiSlot(cell, size);
    int row = slot.y * size + slot.z;
    float validity = texelFetch(LanternRadianceValid, ivec2(slot.x, row), 0).r;
    if (validity < 1.5 / 255.0) return -1;
    ivec2 texel = ivec2(LANTERN_FACE_LAYERS * (6 * slot.x + face), row);
    // A face that is not fading holds one Sun, which is both endpoints.
    bool before = (old && validity != 1.0) || lanternHeldBeam(validity);
    float visibility = texelFetch(LanternRadiance, texel + ivec2(before ? 1 : 0, 0), 0).a;
    if (visibility < 1.0) return -1;
    int word = abs(int(round(texelFetch(LanternRadiance, texel + ivec2(before ? 3 : 2, 0), 0).a)));
    return word != 0 ? word & 511 : visibility >= 3.0 ? 511 : 0;
}

// Local nearest detail. A zero word reaches no retained Sun/Region lookup. cell is the face's own; old asks
// for the faces beside it as they were under the Sun before.
float lanternSunDifference(float encoded, vec3 world, int face, ivec3 cell, int size, bool old) {
    int word = int(round(encoded));
    if (word == 0) return 0.0;
    // A negative word was traced out of the Region (a shadow through leaves) and keeps its mask everywhere.
    bool unbounded = word < 0;
    word = abs(word);
    LanternDetailSun source = GiDetailSun[word >> 9];
    // The Region belongs to this endpoint's ticket, not the live view.
    vec3 delta = abs(world - source.region.xyz);
    float distance = max(delta.x, max(delta.y, delta.z));
    float weight = unbounded || source.region.w == 0.0 ? 1.0 : clamp((source.region.w - distance) * 0.5, 0.0, 1.0);
    if (weight == 0.0) return 0.0;
    vec2 plane = face >= 4 ? world.yz : face >= 2 ? world.xy : world.xz;
    // Expand the center subcell toward the face edges instead of crossfading
    // two shadow positions. Each endpoint keeps a full-contrast mask (lanternMaskCover).
    vec2 q = fract(plane);
    if (weight < 1.0) q = 0.5 + (q - 0.5) * (1.0 + 2.0 * weight) / 3.0;
    // Near a border of the face the shadow's edge goes on into the face beside it.
    ivec3 beside = ivec3(-1);
    ivec2 sides = lanternMaskSides(q);
    if (sides != ivec2(0)) {
        ivec3 u = sides.x * (face >= 4 ? ivec3(0, 1, 0) : ivec3(1, 0, 0));
        ivec3 v = sides.y * (face >= 2 && face < 4 ? ivec3(0, 1, 0) : ivec3(0, 0, 1));
        if (sides.x != 0) beside.x = lanternGiMask(cell + u, face, size, old);
        if (sides.y != 0) beside.y = lanternGiMask(cell + v, face, size, old);
        if (sides.x != 0 && sides.y != 0) beside.z = lanternGiMask(cell + u + v, face, size, old);
    }
    return lanternMaskCover(word & 511, q, beside) - float((word >> 4) & 1);
}

// The share of the beam a face's thirds add to its centre's, or take from it, at a place on it.
float lanternDetailShare = 0.0;

vec3 lanternSunDetail(float encoded, vec3 world, int face, ivec3 cell, int size, bool old) {
    float difference = lanternSunDifference(encoded, world, face, cell, size, old);
    lanternDetailShare = difference;
    if (difference == 0.0) return vec3(0.0);
    LanternDetailSun source = GiDetailSun[abs(int(round(encoded))) >> 9];
    float cosine = face < 2 ? source.direction.y : face < 4 ? source.direction.z : source.direction.x;
    cosine *= (face & 1) == 0 ? -1.0 : 1.0;
    return difference * max(0.0, cosine) * source.direction.w * source.beam.rgb;
}

// How far a face of the same direction shares its light with this one. Faces in the beam share fully.
// In shade a face's class is the share of its rays that reach the sky, counted over 24 rays on an open
// wall and over 60 beside a corner, so one wall reports 12/24 next to 31/60: asking for equal classes
// left those rows as separate squares. Shaded faces share fully up to two rays in 24 apart and not at
// all from a quarter of the sky, where a roof edge really begins, as the far tiles do. A face in the
// beam and a face in shade never share: the shadow edge stays sharp. A face the beam reached through
// coloured glass (5 and up) holds a beam of its own colour and shares with none.
float lanternGiMatches(float candidate, float owner, bool matchBeamOnly) {
    if (candidate < 1.0 || (candidate >= 3.0) != (owner >= 3.0)) return 0.0;
    if (candidate >= 5.0 || owner >= 5.0) return 0.0;
    return matchBeamOnly ? 1.0 : 1.0 - smoothstep(1.0 / 12.0, 0.25, abs(candidate - owner));
}

vec4 lanternGiNeighbor(ivec3 cell, int face, int size, float visibility, bool matchBeamOnly, int layer) {
    if (!lanternGiContains(cell, size)) return vec4(0.0);
    ivec3 slot = lanternGiSlot(cell, size);
    int row = slot.y * size + slot.z;
    float validity = texelFetch(LanternRadianceValid, ivec2(slot.x, row), 0).r;
    if (validity < 1.5 / 255.0) return vec4(0.0);
    ivec2 texel = ivec2(LANTERN_FACE_LAYERS * (6 * slot.x + face), row);
    vec4 target = texelFetch(LanternRadiance, texel, 0);
    float eligible = lanternGiMatches(target.a, visibility, matchBeamOnly);
    // Inspection layers describe the accepted target's component decomposition.
    if (layer != 0) {
        return eligible > 0.0 ? vec4(texelFetch(LanternRadiance, texel + ivec2(layer, 0), 0).rgb, 1.0) : vec4(0.0);
    }
#ifdef LANTERN_GI_SETTLED
    return vec4(target.rgb, eligible);
#else
    if (validity == 1.0) return vec4(target.rgb, eligible);
    vec4 prior = texelFetch(LanternRadiance, texel + ivec2(5, 0), 0);
    if (round(validity * 255.0) == 2.0) prior.rgb *= lanternPriorScale;
    float t = lanternProgress(validity, prior.a);
    float oldVisibility = texelFetch(LanternRadiance, texel + ivec2(1, 0), 0).a;
    float a = lanternGiMatches(oldVisibility, visibility, matchBeamOnly) * (1.0 - t) * prior.a;
    float b = t * eligible;
    return a + b > 0.0 ? vec4((a * prior.rgb + b * target.rgb) / (a + b), a + b) : vec4(0.0);
#endif
}

// What lamps gave a face beside this one, and how far the two share their other light; -1 without such a face.
vec4 lanternLampNeighbor(ivec3 cell, int face, int size, float visibility, bool matchBeamOnly) {
    if (!lanternGiContains(cell, size)) return vec4(0.0, 0.0, 0.0, -1.0);
    ivec3 slot = lanternGiSlot(cell, size);
    int row = slot.y * size + slot.z;
    if (texelFetch(LanternRadianceValid, ivec2(slot.x, row), 0).r < 1.5 / 255.0) return vec4(0.0, 0.0, 0.0, -1.0);
    ivec2 texel = ivec2(LANTERN_FACE_LAYERS * (6 * slot.x + face), row);
    float target = texelFetch(LanternRadiance, texel, 0).a;
    if (target < 1.0) return vec4(0.0, 0.0, 0.0, -1.0);
    return vec4(texelFetch(LanternRadiance, texel + ivec2(3, 0), 0).rgb, lanternGiMatches(target, visibility, matchBeamOnly));
}

// Faces share their light by how alike their view of the sky is, which keeps a roof's edge and a shadow's.
// A lamp's light has no such edge: it falls off evenly over a floor whatever sky each square sees, and
// where two squares did not share, the floor before a lit doorway was drawn in squares, each of one
// brightness. This is what the lamps' part gains when every face of the direction shares it.
vec3 lanternLampShare(float visibility, bool beam, vec2 w, ivec3 u, ivec3 v, ivec3 cell, int face, int size) {
    ivec3 slot = lanternGiSlot(cell, size);
    vec3 own = texelFetch(LanternRadiance, ivec2(LANTERN_FACE_LAYERS * (6 * slot.x + face) + 3, slot.y * size + slot.z), 0).rgb;
    vec4 sideU = lanternLampNeighbor(cell + u, face, size, visibility, beam);
    vec4 sideV = lanternLampNeighbor(cell + v, face, size, visibility, beam);
    vec2 held = vec2(max(sideU.a, 0.0), max(sideV.a, 0.0));
    vec2 open = vec2(float(sideU.a >= 0.0), float(sideV.a >= 0.0));
    vec3 leftHeld = mix(own, sideV.rgb, w.y * held.y), leftOpen = mix(own, sideV.rgb, w.y * open.y);
    vec3 rightHeld = sideU.rgb, rightOpen = sideU.rgb;
    if (open.x * open.y > 0.0) {
        vec4 diagonal = lanternLampNeighbor(cell + u + v, face, size, visibility, beam);
        if (diagonal.a >= 0.0) {
            if (held.x * held.y > 0.0) rightHeld = mix(rightHeld, diagonal.rgb, w.y * held.y * diagonal.a);
            rightOpen = mix(rightOpen, diagonal.rgb, w.y);
        }
    }
    return mix(leftOpen, rightOpen, w.x * open.x) - mix(leftHeld, rightHeld, w.x * held.x);
}

vec3 lanternGiInterpolate(vec4 incident, vec3 world, vec3 axis, ivec3 cell, int face, int size) {
    // Shaded faces borrow from published faces of the same orientation in proportion to how alike
    // their sky visibility is.
    // Faces in the beam borrow from every face of their orientation in the beam: the beam is one
    // value on all of them, so it stays exact and its shadow edge stays sharp, while torch, sky
    // and bounced light vary smoothly across the floor.
    bool beam = incident.a >= 3.0;
    ivec3 u = axis.x > 0.5 ? ivec3(0, 1, 0) : ivec3(1, 0, 0);
    ivec3 v = axis.z > 0.5 ? ivec3(0, 1, 0) : ivec3(0, 0, 1);
    vec3 center = world - vec3(cell) - 0.5;
    vec2 delta = vec2(dot(center, vec3(u)), dot(center, vec3(v)));
    u *= delta.x < 0.0 ? -1 : 1;
    v *= delta.y < 0.0 ? -1 : 1;
    vec2 w = abs(delta);
    vec4 sideU = lanternGiNeighbor(cell + u, face, size, incident.a, beam, 0);
    vec4 sideV = lanternGiNeighbor(cell + v, face, size, incident.a, beam, 0);
    vec3 left = mix(incident.rgb, sideV.rgb, w.y * sideV.a);
    vec3 right = sideU.rgb;
    float full = min(sideU.a, sideV.a);
    if (sideU.a * sideV.a > 0.0) {
        vec4 diagonal = lanternGiNeighbor(cell + u + v, face, size, incident.a, beam, 0);
        right = mix(right, diagonal.rgb, w.y * sideV.a * diagonal.a);
        full = min(full, diagonal.a);
    }
    vec3 light = mix(left, right, w.x * sideU.a);
    // Where every neighbour shares fully the lamps' part is shared already.
    if (full < 0.999) light += lanternLampShare(incident.a, beam, w, u, v, cell, face, size);
    return light;
}

// A lower up-face in a cardinal neighbor certifies that the voxel above it is air.
vec3 lanternInsetHeight(vec3 own, float visibility, ivec3 cell, int size, float lowerWeight, int layer) {
    const ivec3 lower[4] = ivec3[4](ivec3(-1, -1, 0), ivec3(1, -1, 0), ivec3(0, -1, -1), ivec3(0, -1, 1));
    vec3 sum = vec3(0.0);
    float total = 0.0;
    float strongest = 0.0;
    for (int i = 0; i < 4; ++i) {
        vec4 sampleValue = lanternGiNeighbor(cell + lower[i], 1, size, visibility, true, layer);
        sum += sampleValue.rgb * sampleValue.a;
        total += sampleValue.a;
        strongest = max(strongest, sampleValue.a);
    }
    // A reference that is still entering publication cannot pull the whole surface to its target.
    return total > 0.0 ? mix(own, sum / total, lowerWeight * strongest) : own;
}

vec3 lanternGiSurface(vec4 incident, vec3 world, vec3 axis, ivec3 cell, int face, int size, float lowerWeight) {
    vec3 own = lanternGiInterpolate(incident, world, axis, cell, face, size);
    return lowerWeight > 0.0 ? lanternInsetHeight(own, incident.a, cell, size, lowerWeight, 0) : own;
}


// Domain relocation changes addressing immediately, but its displayed collar
// waits for a completed ticket. Queued moves never restart a partly shown blend.
float lanternDomainCollar(vec3 world, int size) {
    vec3 before = world - GiCollarBefore.xyz;
    vec3 edge = min(before, float(size) - before);
    float a = smoothstep(0.0, LANTERN_EDGE_BLOCKS, min(edge.x, min(edge.y, edge.z)));
    if (GiCollarAfter.w <= 0.0) return a;
    vec3 after = world - GiCollarAfter.xyz;
    edge = min(after, float(size) - after);
    float b = smoothstep(0.0, LANTERN_EDGE_BLOCKS, min(edge.x, min(edge.y, edge.z)));
    // Preserve exactly covered interiors and the old scalar arithmetic.
    return a == b || GiCollarAfter.w >= 1.0 ? b : mix(a, b, GiCollarAfter.w);
}

// The solver sees whole cells. What a model shades inside its own cell (the corner where a tread meets
// a riser, the foot of a wall post) is known to the mesh alone, as the ambient occlusion baked into its
// colour. A face inside a cell keeps that factor on its solved light. The mesh's fixed shade for each
// direction is kept at half strength: the solved light already depends on the direction, but with the
// Sun behind the viewer and a pale floor it is nearly the same on a tread and a riser, and the steps
// of a staircase ran together.
#ifndef LANTERN_GI_ENTITY
float lanternMeshShade(vec3 normal) {
    vec3 world = GiCameraInDomain.xyz + lanternGiPosition;
    vec3 axis = abs(normal);
    bool aligned = max(axis.x, max(axis.y, axis.z)) > 0.99;
    if (aligned && dot(axis, abs(world - round(world))) <= 0.025) return 1.0;
    if (!aligned && axis.y < 0.05) return 1.0;
    float peak = max(lanternMaterialTint.r, max(lanternMaterialTint.g, lanternMaterialTint.b));
    float least = min(lanternMaterialTint.r, min(lanternMaterialTint.g, lanternMaterialTint.b));
    // Without the authored peak a tinted mesh (a vine) cannot tell its tint from its shade.
    if (lanternAuthoredPeak >= 1.0 && peak - least > 0.02 * peak) return 1.0;
    float directional = axis.y >= max(axis.x, axis.z) ? (normal.y > 0.0 ? 1.0 : 0.5) : axis.z >= axis.x ? 0.8 : 0.6;
    float occlusion = clamp(peak / max(lanternAuthoredPeak * directional, 0.001), 0.0, 1.0);
    return occlusion * mix(1.0, directional, 0.5);
}
#endif

// The white beam is absent from near RGB. A face lit through coloured
// glass keeps its solved beam. Revocation contributes no live light.
vec3 lanternNearCoverage(float visibility, float difference, int reach, vec3 solved) {
    float share = clamp(float(visibility >= 3.0) + difference, 0.0, 1.0);
    return lanternLiveCoverage(visibility, share, reach, solved);
}

struct LanternGiHit {
    ivec3 cell;
    int face;
    bool borrowed;
    float validity;
    ivec2 texel;
    vec4 incident;
};

// A pending request can still borrow a face. A revoked request stays black.
// Ordinary fallbacks leave the requested cell's state intact. Each potential
// support of a crossed quad is itself a requested cell.
bool lanternGiCell(ivec3 cell, bool requested, inout LanternReceiver receiver,
                   out ivec2 address, out float validity) {
    int size = GiOptions.x;
    ivec3 slot = lanternGiSlot(cell, size);
    address = ivec2(slot.x, slot.y * size + slot.z);
    validity = texelFetch(LanternRadianceValid, address, 0).r;
    if (validity == 0.0) {
        if (requested) receiver = LanternReceiver(LANTERN_PENDING, 0.0);
        return false;
    }
    if (validity < 1.5 / 255.0) {
        if (requested) receiver = LanternReceiver(LANTERN_REVOKED, 1.0);
        return false;
    }
    return true;
}

vec4 lanternGiIncident(ivec2 address, int face, out ivec2 texel) {
    texel = ivec2(LANTERN_FACE_LAYERS * (6 * address.x + face), address.y);
    return texelFetch(LanternRadiance, texel, 0);
}

// Only a crossed miss on the first floor needs the captured column. Keep
// the remaining offsets out of the fixed candidate list in lanternGiLookup.
bool lanternCrossedTail(ivec3 cell, int size, inout LanternReceiver receiver, out LanternGiHit hit) {
    ivec2 supports = lanternCrossedSupports();
    ivec2 extra = lanternCrossedExtra(supports);
    // Try the second floor even if partial, unless the first solid hides it.
    // Extra offsets are packed floor first, then ceiling, with zero for absent.
    for (int i = supports.x == -1 ? 1 : 0; i < 3; i++) {
        int dy = i == 0 ? -2 : i == 1 ? extra.x : extra.y;
        if (dy == 0) break;
        ivec3 at = cell + ivec3(0, dy, 0);
        if (!lanternGiContains(at, size)) {
            if (!lanternGiContains(cell, size)) break;
            continue;
        }
        ivec2 address;
        if (!lanternGiCell(at, true, receiver, address, hit.validity)) {
            if (receiver.state == LANTERN_REVOKED) return false;
            continue;
        }
        int side = int(dy < 0);
        hit.incident = lanternGiIncident(address, side, hit.texel);
        if (hit.incident.a >= 1.0) {
            hit.face = side;
            hit.cell = at;
            hit.borrowed = true;
            return true;
        }
    }
    return false;
}

bool lanternGiLookup(ivec3 cell, int face, vec3 normal, bool fullFace, bool crossed, bool insetTop,
                     inout LanternReceiver receiver, out LanternGiHit hit) {
    // The receivers a fragment may read, nearest in meaning first. Every one is a solved cube face.
    // - A crossed quad uses the floor or a ceiling in its column, as in lanternCoarseLookup.
    // - A cube face covered by a block that is not a cube (the floor under a fence, the wall behind
    //   stairs) uses that block's face of the same direction. A face on the cell's side that belongs
    //   to no solved cube (a door, a trapdoor, a cauldron) uses the ground below. A cube with a solved
    //   top keeps its mesh light on a covered side: under water its top's light would be too much.
    // - An inset top uses its own upward receiver, or the ground it lies on.
    // - A face inside a cell uses the cell's face of its own direction, then the cell's top, then
    //   the block it is fixed to, then the ground below.
    ivec3 outward = lanternFaceNormal(face < 0 ? 1 : face);
    const ivec3 down = ivec3(0, -1, 0);
    ivec3 cells[6];
    int faces[6];
    int count;
    int checkEmitterAt = -1;
    if (crossed) {
        cells[0] = cell + down; faces[0] = 1; count = 1;
    } else if (fullFace) {
        cells[0] = cell; cells[1] = cell + outward; faces[0] = faces[1] = face;
        cells[2] = cell; cells[3] = cell + down; cells[4] = cell + 2 * down;
        faces[2] = faces[3] = faces[4] = 1;
        count = 5;
        checkEmitterAt = 2;
    } else if (insetTop) {
        cells[0] = cell; cells[1] = cell + down; faces[0] = faces[1] = 1; count = 2;
    } else {
        cells[0] = cell; faces[0] = face;
        cells[1] = cell; faces[1] = 1;
        cells[2] = cell - outward; faces[2] = face;
        cells[3] = cell + down; faces[3] = 1;
        cells[4] = cell + 2 * down; faces[4] = 1;
        cells[5] = cell + 3 * down; faces[5] = 1;
        count = 6;
        checkEmitterAt = 1;
    }
    int size = GiOptions.x;
    for (int i = 0; i < count; i++) {
        // Only a miss that would borrow another receiver needs the material lookup.
        if (i == checkEmitterAt && lanternMeshEmitter(normal)) break;
        ivec3 at = cells[i];
        if (!lanternGiContains(at, size)) {
            // A crossed quad at the bottom of the field can still see its ceiling.
            if (i == 0 && (!crossed || !lanternGiContains(cell, size))) return false;
            continue;
        }
        ivec2 address;
        if (!lanternGiCell(at, i == 0, receiver, address, hit.validity)) {
            if (receiver.state == LANTERN_REVOKED) return false;
            continue;
        }
        int side = faces[i];
        hit.incident = lanternGiIncident(address, side, hit.texel);
        if (hit.incident.a >= 1.0) {
            if (fullFace && i == 2) return false;
            hit.face = side;
            hit.cell = at;
            hit.borrowed = crossed || i > 0;
            return true;
        }
    }
    return crossed && lanternCrossedTail(cell, size, receiver, hit);
}

vec3 lanternDiffuse(vec3 albedo, out LanternReceiver receiver) {
    receiver = LanternReceiver(LANTERN_MISSING, 0.0);
    vec3 world = GiCameraInDomain.xyz + lanternGiPosition;
    vec3 normal = normalize(cross(dFdx(lanternGiPosition), dFdy(lanternGiPosition)));
    if (dot(normal, lanternGiPosition) > 0.0) normal = -normal;
    vec3 axis = abs(normal);
    int face = axis.y > 0.99 ? int(normal.y > 0.0) : axis.z > 0.99 ? 2 + int(normal.z > 0.0)
        : axis.x > 0.99 ? 4 + int(normal.x > 0.0) : -1;
#ifdef LANTERN_GI_ENTITY
    // An entity is no part of the solved scene: each of its faces reads as a face inside a cell does.
    bool fullFace = false, crossed = false, insetTop = false;
#else
    bool fullFace = face >= 0 && dot(axis, abs(world - round(world))) <= 0.025;
    bool crossed = face < 0 && axis.y < 0.05;
    bool insetTop = !fullFace && !crossed && normal.y >= 0.99;
#endif
    // A face inside its cell: the riser of a stair, the side of a slab, a fence, a pane, a ladder.
    bool shaped = !fullFace && !crossed && !insetTop;
    if (shaped && face < 0) {
        face = axis.y >= max(axis.x, axis.z) ? int(normal.y > 0.0)
            : axis.z >= axis.x ? 2 + int(normal.z > 0.0) : 4 + int(normal.x > 0.0);
    }

    // The beam a receiver of another direction holds is exchanged for the beam on this face.
    float ownCosine = max(0.0, dot(normal, GiPrimary.xyz));
    int ownFace = face;

    int size = GiOptions.x;
    ivec3 cell = crossed || insetTop ? ivec3(floor(world)) : ivec3(floor(world - 0.025 * normal));
    LanternGiHit hit;
    if (!lanternGiLookup(cell, face, normal, fullFace, crossed, insetTop, receiver, hit)) return vec3(0.0);
    cell = hit.cell;
    face = hit.face;
    float validity = hit.validity;
    ivec2 texel = hit.texel;
    vec4 incident = hit.incident;

    vec3 facing = normal;
    normal = vec3(lanternFaceNormal(face));
    // A crossed quad takes the live beam in the direction of the supporting face.
    vec3 liveLit = crossed ? normal : facing;
    bool live = GiLiveCamera.w > 0.0;
    axis = abs(normal);
    // Bars, a pane or a door read the ground they stand on. In its beam they take the Sun at their own
    // angle, and none on a face turned away from it.
    vec3 turned = !crossed && face != ownFace
        ? GiPrimary.w * GiBeam.rgb * (ownCosine - max(0.0, dot(normal, GiPrimary.xyz))) : vec3(0.0);
    // With the live beam the solved light holds no white beam to exchange or to put by thirds: only a beam
    // that glass coloured is still in it.
    float solvedBeam = live ? 5.0 : 3.0;
    // A borrowed receiver has no neighbours along this fragment.
    if (hit.borrowed && !crossed) world = vec3(cell) + 0.5;
    if (GiOptions.y == 7) {
        // Keep mask air black, and use orientation and distance to expose overlapping blockers.
        vec3 facing = 0.35 + 0.35 * axis + 0.10 * normal;
        return float(incident.a >= 1.0) * facing * (1.0 - smoothstep(0.0, float(size), length(lanternGiPosition)));
    }
    float lowerWeight = 0.0;
    vec4 glow = texelFetch(LanternRadiance, texel + ivec2(4, 0), 0);
    int flags = int(glow.a);
    if (insetTop && !hit.borrowed && (flags & 1) != 0) {
        lowerWeight = 1.0 - fract(world.y);
    }
    if (GiOptions.y >= 1 && GiOptions.y <= 4) {
        // The light by its source at this frame's strength: the beam, the sky, lamps.
        int layer = max(1, GiOptions.y - 1);
        vec3 component = texelFetch(LanternRadiance, texel + ivec2(layer, 0), 0).rgb;
        if (lowerWeight > 0.0) component = lanternInsetHeight(component, incident.a, cell, size, lowerWeight, layer);
        component *= layer == 1 ? GiPrimary.w * GiBeam.rgb : layer == 2 ? GiSkyLight.w * GiSkyLight.rgb : vec3(1.0);
        if (layer == 1) {
            float word = texelFetch(LanternRadiance, texel + ivec2(2, 0), 0).a;
            vec3 detail = lanternSunDetail(word, world, face, cell, size, false);
            component = max(vec3(0.0), component + max(detail, -component));
        }
        if (GiOptions.y == 1) component = giToLinear(albedo) * component
            + lanternGlow(texelFetch(LanternRadiance, texel + ivec2(4, 0), 0).rgb, giToLinear(albedo));
        return giToDisplay(component);
    }
    if (GiOptions.y == 5) return vec3(incident.a - (incident.a >= 5.0 ? 5.0 : incident.a >= 3.0 ? 3.0 : 1.0));

    receiver = LanternReceiver(LANTERN_SOLVED, lanternDomainCollar(world, size));
    // The existing camera taper is unchanged. Ordinary snapped movement retires
    // departed cells only beyond its support; overlap retains its solved light.
    vec3 distanceToEye = abs(lanternGiPosition);
    float radius = max(distanceToEye.x, max(distanceToEye.y, distanceToEye.z));
    receiver.shown *= 1.0 - smoothstep(float(size) * LANTERN_FULL_RADIUS, float(size) * LANTERN_FAR_RADIUS, radius);
    // The revocation check above still owns newly closed geometry, even outside the handoff radius.
    if (receiver.shown == 0.0) return vec3(0.0);
#ifdef LANTERN_GI_ENTITY
    // The receiver's own glow belongs to its block, not to what stands on it.
    vec3 emitted = vec3(0.0);
#else
    vec3 emitted = glow.rgb;
#endif
    vec3 reflectance = giToLinear(albedo);
    emitted = lanternGlow(emitted, reflectance);
    float detailWord = texelFetch(LanternRadiance, texel + ivec2(2, 0), 0).a;
    vec3 detail = lanternSunDetail(detailWord, world, face, cell, size, false);
    // A zero detail word still has a source. Ticket issue, release, and adjacent
    // slots can all be ahead of this receiver, even on the settled route.
    vec4 directions = live ? texelFetch(LanternRadiance, texel + ivec2(6, 0), 0) : vec4(0.0);
    vec3 targetLive = live ? lanternNearCoverage(incident.a, lanternDetailShare, (flags >> 1) & 31,
        lanternSolvedDirection(directions.xy)) : vec3(0.0);
    if (live) detail = vec3(0.0);
    vec3 beamNow = GiPrimary.w * GiBeam.rgb, skyNow = GiSkyLight.w * GiSkyLight.rgb;
    vec3 ratio = lanternSourceRatio(texel, incident.rgb, beamNow, skyNow);
#ifndef LANTERN_GI_SETTLED
    if (validity == 1.0) {
#endif
        vec3 surface = ratio * lanternGiSurface(incident, world, axis, cell, face, size, lowerWeight);
        surface = max(vec3(0.0), surface + max(detail, -surface));
        vec3 beamLive = targetLive.x > 0.0
            ? lanternLiveBeam(facing, liveLit, 0.0, vec3(0.0), targetLive, vec2(0, 1), beamNow) : vec3(0.0);
        return reflectance * max(vec3(0.0), surface + float(incident.a >= solvedBeam) * turned + beamLive) + emitted;
#ifndef LANTERN_GI_SETTLED
    }
    vec4 prior = texelFetch(LanternRadiance, texel + ivec2(5, 0), 0);
    int sunGroup = lanternSunGroup(validity, prior.a);
    if (sunGroup >= 0) {
        // One over the ratio that takes the new light to the Sun before.
        vec3 before = lanternSourced(texel, GiPriorBeam[sunGroup].rgb, GiPriorSky[sunGroup].rgb);
        lanternPriorScale = lanternStrengthRatio(incident.rgb, before);
        prior.rgb *= lanternPriorScale;
    }
    float t = lanternProgress(validity, prior.a);
    float a = (1.0 - t) * prior.a;
    float k = a + t;
    receiver.shown *= k;
    float oldVisibility = texelFetch(LanternRadiance, texel + ivec2(1, 0), 0).a;
    float oldDetailWord = a > 0.0 && oldVisibility > 0.0
        ? texelFetch(LanternRadiance, texel + ivec2(3, 0), 0).a : 0.0;
    vec3 oldDetail = lanternSunDetail(oldDetailWord, world, face, cell, size, true);
    vec3 priorLive = live ? lanternNearCoverage(oldVisibility, lanternDetailShare, flags >> 6,
        lanternSolvedDirection(directions.zw)) : vec3(0.0);
    if (live) oldDetail = vec3(0.0);
    vec3 result;
    if (oldVisibility == incident.a) {
        // Retargeting reconstructs RGB but retains a binary mask. Bound each
        // subtraction before blending so it cannot cancel the other endpoint's light.
        vec3 targetBase = incident.rgb, previousBase = prior.rgb;
        if (lowerWeight > 0.0) {
            if (any(lessThan(detail, vec3(0.0)))) {
                targetBase = lanternGiSurface(incident, world, axis, cell, face, size, lowerWeight);
            }
            if (any(lessThan(oldDetail, vec3(0.0)))) {
                previousBase = lanternGiSurface(vec4(prior.rgb, oldVisibility), world, axis, cell, face, size, lowerWeight);
            }
        }
        detail = max(detail, -ratio * targetBase);
        oldDetail = max(oldDetail, -ratio * previousBase);
        incident.rgb = (a * prior.rgb + t * incident.rgb) / max(k, 0.000001);
        result = lanternGiSurface(incident, world, axis, cell, face, size, lowerWeight);
    } else {
        vec3 before = a > 0.0 && oldVisibility > 0.0
            ? lanternGiSurface(vec4(prior.rgb, oldVisibility), world, axis, cell, face, size, lowerWeight) : vec3(0.0);
        vec3 after = lanternGiSurface(incident, world, axis, cell, face, size, lowerWeight);
        detail = max(detail, -ratio * after);
        oldDetail = max(oldDetail, -ratio * before);
        result = (a * before + t * after) / max(k, 0.000001);
    }
    result = ratio * result + (a * oldDetail + t * detail) / max(k, 0.000001);
    result = max(vec3(0.0), result);
    // Each endpoint of the blend carries the exchange only while its own receiver is in the beam.
    result += turned * (a * float(oldVisibility >= solvedBeam) + t * float(incident.a >= solvedBeam)) / max(k, 0.000001);
    // A release changes the right to replace shade, never the direction traced.
    if (a * priorLive.x + t * targetLive.x > 0.0) {
        result += lanternLiveBeam(facing, liveLit, 0.0, priorLive, targetLive, vec2(a, t) / max(k, 0.000001), beamNow);
    }
    return reflectance * max(vec3(0.0), result) + emitted;
#endif
}
