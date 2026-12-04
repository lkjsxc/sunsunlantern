#version 330
#extension GL_ARB_separate_shader_objects : require

#include <sunsunlantern:shadow_frame.glsl>
#ifdef LANTERN_UNDERWATER
#include <sunsunlantern:underwater_frame.glsl>
#endif
#if defined(LANTERN_HAZE) || defined(LANTERN_WET)
#include <sunsunlantern:atmosphere.glsl>
#else
#include <sunsunlantern:sun_light.glsl>
#endif

uniform sampler2D SceneColor;
uniform sampler2D SceneDepth;
uniform sampler2D WorldBlocks;
#ifndef LANTERN_UNDERWATER
uniform sampler2D BounceColorField;
#endif

layout(location = 0) in vec2 clipXY;
layout(location = 1) flat in mat4 clipToWorld;
#if defined(LANTERN_HAZE) || defined(LANTERN_WET)
layout(location = 5) flat in mat3 skyPalette;
#endif
#ifdef LANTERN_PUDDLE_REFLECTIONS
layout(location = 8) flat in mat4 worldToClip;
#endif
layout(location = 0) out vec4 fragColor;

const ivec3 SECTION_COUNTS = ivec3(8, 6, 8);
const int HAS_CASTERS = 128;
const int PLANT = 1;
const int LEAVES = 2;
const int POROUS_PARTIAL = 3;
const int OPAQUE = 64;
const int VEGETATED_SOLID = 65;
const int POROUS = 66;
const int LOW_ABSORPTION = 67;
const int PUDDLE_STONE = 68;
const int PUDDLE_BRICK = 69;
const int PUDDLE_EARTH = 70;
const float TRACE_RANGE = 52.0;

bool inVolume(ivec3 cell) {
    return all(greaterThanEqual(cell, ivec3(0))) && all(lessThan(cell, 16 * SECTION_COUNTS));
}

int sectionSlot(ivec3 cell) {
    ivec3 section = ((cell >> 4) + AtlasOffset.xyz) % SECTION_COUNTS;
    return section.x + SECTION_COUNTS.x * (section.z + SECTION_COUNTS.z * section.y);
}

ivec2 voxelData(ivec3 cell) {
    ivec3 local = cell & 15;
    int slot = sectionSlot(cell);
    ivec2 tile = ivec2(slot & 15, slot >> 4) << 6;
    ivec2 texel = tile + ivec2(local.x + ((local.y & 3) << 4), local.z + ((local.y >> 2) << 4));
    return ivec2(texelFetch(WorldBlocks, texel, 0).rg * 255.0 + 0.5);
}

#if defined(LANTERN_TORCH) && !defined(LANTERN_UNDERWATER)
uint solidColumn(ivec3 cell) {
    if (!inVolume(cell)) return 65535u;
    int slot = sectionSlot(cell);
    ivec2 tile = (ivec2(slot & 63, slot >> 6) << 4) + ivec2(0, 1536);
    uvec2 bytes = uvec2(texelFetch(WorldBlocks, tile + (cell.xz & 15), 0).rg * 255.0 + 0.5);
    return bytes.x | (bytes.y << 8);
}
#endif

int voxel(ivec3 cell) {
    return voxelData(cell).r;
}

int blockMaterial(int packed) {
    int data = packed & 127;
    return data < OPAQUE ? data & 3 : data;
}

int blockSkylight(int packed) {
    int data = packed & 127;
    return data < OPAQUE ? data >> 2 : 0;
}

int shadowMaterial(int packed) {
    return (packed & OPAQUE) != 0 ? OPAQUE : packed & 3;
}

// A toroidal void-and-cluster rank tile indexes fixed samples on each block face.
const int BLUE_NOISE[64] = int[64](
     7, 43,  5, 34, 13, 47,  3, 55,
    29, 49, 19, 62, 27, 51, 21, 36,
    15, 37, 10, 44,  2, 32, 11, 60,
     1, 56, 24, 54, 16, 57, 39, 46,
    20, 31, 41,  6, 35, 22,  4, 28,
     8, 48, 61, 17, 50, 45, 63, 52,
    38, 12, 26,  0, 30,  9, 14, 33,
    59, 23, 53, 40, 58, 25, 42, 18
);

uint hashWorld(ivec3 position) {
    uvec3 cell = uvec3(position);
    uint hash = (cell.x * 0x8da6b343u) ^ (cell.y * 0xd8163841u) ^ (cell.z * 0xcb1ab31fu);
    hash ^= hash >> 16;
    hash *= 0x7feb352du;
    hash ^= hash >> 15;
    return hash;
}

float unitHash(ivec3 position) {
    return float(hashWorld(position) & 65535u) / 65535.0;
}

float canopyNoise(ivec2 projectedBlock, vec2 subBlock, int frequency) {
    vec2 scaled = subBlock * float(frequency);
    ivec2 base = projectedBlock * frequency + ivec2(floor(scaled));
    vec2 blend = smoothstep(vec2(0), vec2(1), fract(scaled));
    float lower = mix(unitHash(ivec3(base, frequency)),
        unitHash(ivec3(base + ivec2(1, 0), frequency)), blend.x);
    float higher = mix(unitHash(ivec3(base + ivec2(0, 1), frequency)),
        unitHash(ivec3(base + ivec2(1, 1), frequency)), blend.x);
    return mix(lower, higher, blend.y);
}

float canopyTransmission(vec3 start, vec3 sun) {
    // Project along the sun so openings stay correlated between successive leaf cells.
    float worldHeight = start.y + float(VolumeOrigin.y);
    vec2 projection = start.xz - sun.xz * (worldHeight / max(sun.y, 0.14));
    ivec2 projectedBlock = VolumeOrigin.xz + ivec2(floor(projection));
    vec2 subBlock = fract(projection);
    float porosity = canopyNoise(projectedBlock, subBlock, 3);
    // Dense leaf paths retain diffuse transmission, with brighter flecks at aligned gaps.
    return mix(0.16, 0.46, smoothstep(0.60, 0.80, porosity));
}

float rayPhase(vec3 surface, vec3 axis) {
    ivec3 cell = ivec3(floor(fract(surface) * 8.0));
    ivec2 face = axis.x > 0.0 ? cell.zy : axis.y > 0.0 ? cell.xz : cell.xy;
    return (float(BLUE_NOISE[face.x + 8 * face.y]) / 63.0 - 0.5) * 0.65;
}

// A ray represents part of the sun disc. Smooth grazing hits across the exposed
// faces of a voxel, but keep shared faces of the same material fully connected.
float coverage(ivec3 cell, int block, vec3 enter, vec3 exit, float radius) {
    vec3 low = max(enter, exit);
    vec3 high = 1.0 - min(enter, exit);
    float result = 1.0;
    for (int axis = 0; axis < 3; ++axis) {
        ivec3 neighbor = ivec3(0);
        neighbor[axis] = 1;
        if (low[axis] < radius) {
            ivec3 side = cell - neighbor;
            if (!inVolume(side) || shadowMaterial(voxel(side)) != block) {
                result *= smoothstep(0.0, radius, low[axis]);
            }
        }
        if (high[axis] < radius) {
            ivec3 side = cell + neighbor;
            if (!inVolume(side) || shadowMaterial(voxel(side)) != block) {
                result *= smoothstep(0.0, radius, high[axis]);
            }
        }
    }
    return result;
}

vec2 trace(vec3 start, vec3 direction) {
    ivec3 cell = ivec3(floor(start));
    bvec3 positive = greaterThan(direction, vec3(0));
    ivec3 stride = ivec3(mix(vec3(-1), vec3(1), positive));
    vec3 delta = 1.0 / max(abs(direction), vec3(0.00001));
    vec3 next = mix(fract(start), 1.0 - fract(start), positive) * delta;
    ivec3 lastSection = ivec3(-1);
    float distance = 0.0;
    float solid = 0.0;
    float leafPath = 0.0;
    for (int i = 0; i < 96 && distance < TRACE_RANGE && inVolume(cell); ++i) {
        ivec3 section = cell & ~15;
        if (any(notEqual(section, lastSection))) {
            lastSection = section;
            if ((voxel(section) & HAS_CASTERS) == 0) {
                ivec3 edge = section + ivec3(mix(vec3(0), vec3(15), positive));
                vec3 boundary = next + vec3(abs(edge - cell)) * delta;
                distance = min(boundary.x, min(boundary.y, boundary.z));
                if (distance >= TRACE_RANGE) {
                    break;
                }
                bvec3 crossed = lessThanEqual(boundary, vec3(distance));
                ivec3 atBoundary = ivec3(floor(start + direction * distance));
                cell = ivec3(mix(vec3(atBoundary), vec3(edge + stride), crossed));
                next = (vec3(cell) + vec3(positive) - start) * vec3(stride) * delta;
                continue;
            }
        }
        int block = shadowMaterial(voxel(cell));
        float exitDistance = min(next.x, min(next.y, next.z));
        if (block == OPAQUE || block == LEAVES) {
            float radius = clamp(distance * 0.022, 0.005, 0.45);
            vec3 enter = start + direction * distance - vec3(cell);
            vec3 exit = start + direction * exitDistance - vec3(cell);
            float weight = 1.0 - smoothstep(35.0, TRACE_RANGE, distance);
            float hit = weight * coverage(cell, block, enter, exit, radius);
            if (block == OPAQUE) {
                solid += (1.0 - solid) * hit;
                if (solid > 0.97) {
                    break;
                }
            } else {
                leafPath += hit * (exitDistance - distance);
            }
        }
        distance = exitDistance;
        bvec3 crossed = lessThanEqual(next, vec3(distance));
        cell += stride * ivec3(crossed);
        next += mix(vec3(0), delta, crossed);
    }
    float canopy = smoothstep(0.03, 1.45, leafPath);
    return vec2(solid, (1.0 - solid) * canopy);
}

vec3 shadeSun(vec3 terrain, vec3 surface, vec3 normal, vec3 axis, vec3 start, float amount) {
    vec3 sun = SunDirectionStrength.xyz;
    float incidence = max(dot(normal, sun), 0.0);
    float sunFacing = smoothstep(0.0, 0.10, incidence);
    vec2 occlusion = vec2(0);
    if (sunFacing > 0.0) {
        vec3 across = vec3(0, 0, 1);
        vec3 up = cross(across, sun);
        float phase = rayPhase(surface, axis);
        vec3 rimX = cos(phase) * across + sin(phase) * up;
        vec3 rimY = cross(rimX, sun);
        occlusion = trace(start, normalize(sun + 0.025 * rimX));
        occlusion += trace(start, normalize(sun + 0.025 * (-0.5 * rimX + 0.866 * rimY)));
        occlusion += trace(start, normalize(sun + 0.025 * (-0.5 * rimX - 0.866 * rimY)));
        occlusion /= 3.0;
    }

    float faceShade = mix(1.0, occlusion.x, sunFacing);
    float leafShade = sunFacing * occlusion.y;
    float transmission = 0.0;
    if (leafShade > 0.0) {
        transmission = canopyTransmission(start, sun);
    }
    float visibility = max(0.0, 1.0 - occlusion.x - occlusion.y * (1.0 - transmission));
    // Retain the game's textured sky and block-light result under the sun term.
    vec3 shadeTint = vec3(1.08, 0.91, 0.64);
    vec3 leafTint = mix(vec3(0.64, 0.59, 0.51), vec3(1.08, 0.96, 0.73), axis.y);
    vec3 skyFill = terrain * (1.0 - 0.42 * amount * (faceShade * shadeTint + leafShade * leafTint));

    vec3 gain = 2.05 * incidence * lanternSunLight(sun.y);

    // A quadratic shoulder keeps the slope at white, preserving bright texture levels.
    vec3 headroom = 1.0 - terrain;
    vec3 direct = terrain * headroom * headroom * gain;
    return skyFill + direct * amount * visibility;
}

#ifndef LANTERN_UNDERWATER
const int BOUNCE_SIZE = 48;

vec2 bounceSample(ivec3 local, int face) {
    ivec2 texel = ivec2(6 * (local.x + BOUNCE_SIZE * (local.z & 1)) + face,
        (local.y * BOUNCE_SIZE + local.z) / 2);
    vec2 encoded = texelFetch(BounceColorField, texel, 0).rg * 255.0;
    return (encoded - step(vec2(127.5), encoded) * 256.0) / 127.0;
}

bool bounceConnected(ivec3 cell) {
    return inVolume(cell) && shadowMaterial(voxel(cell)) != OPAQUE;
}

vec3 diffuseBounceColor(vec3 color, vec3 surface, ivec3 receiver, vec3 normal, float amount) {
    ivec3 offset = VolumeOrigin.xyz - BounceOrigin.xyz;
    vec3 within = surface + vec3(offset);
    vec3 edges = min(within, float(BOUNCE_SIZE) - within);
    float edge = min(edges.x, min(edges.y, edges.z));
    if (edge <= 2.0) {
        return color;
    }
    amount *= smoothstep(2.0, 8.0, edge);
    int face = normal.y != 0.0 ? int(normal.y > 0.0)
        : normal.z != 0.0 ? 2 + int(normal.z > 0.0) : 4 + int(normal.x > 0.0);
    ivec3 local = receiver + offset;
    ivec3 right = normal.x != 0.0 ? ivec3(0, 0, 1) : ivec3(1, 0, 0);
    ivec3 up = normal.y != 0.0 ? ivec3(0, 0, 1) : ivec3(0, 1, 0);
    vec3 displacement = surface - (vec3(receiver) + 0.5);
    vec2 uv = vec2(dot(displacement, vec3(right)), dot(displacement, vec3(up)));
    right *= uv.x < 0.0 ? -1 : 1;
    up *= uv.y < 0.0 ? -1 : 1;
    vec2 weight = smoothstep(vec2(0.0), vec2(1.0), abs(uv));
    ivec3 outside = receiver + ivec3(normal);
    // Blend across exposed, coplanar faces. A partition in front of the wall
    // separates samples, including the diagonal across a voxel corner.
    bool sampleRight = bounceConnected(outside + right);
    bool sampleUp = bounceConnected(outside + up);
    vec2 here = bounceSample(local, face);
    vec2 across = sampleRight ? bounceSample(local + right, face) : here;
    vec2 above = sampleUp ? bounceSample(local + up, face) : here;
    vec2 corner = sampleRight && sampleUp && bounceConnected(outside + right + up)
        ? bounceSample(local + right + up, face) : (sampleRight ? across : above);
    vec2 chroma = mix(mix(here, across, weight.x), mix(above, corner, weight.x), weight.y);
    vec3 tint = vec3(chroma.x, 0.0, chroma.y);
    // The mesh already carries the diffuse luminance. Only correct its chroma in the scene color.
    tint -= dot(tint, vec3(0.2126, 0.7152, 0.0722));
    return color * sqrt(max(vec3(0.25), 1.0 + amount * 3.4 * tint));
}
#endif

#ifdef LANTERN_TORCH
#include <sunsunlantern:torch_light.glsl>
#endif
#ifdef LANTERN_WET
#include <sunsunlantern:wet_ground.glsl>
#endif

#ifdef LANTERN_UNDERWATER
#include <sunsunlantern:underwater.glsl>
#endif

bool shadeSurface(vec3 fromCamera, float range, float footprint, float heightStep, inout vec3 color) {
    vec3 surface = CameraInVolume.xyz + fromCamera;
    vec3 fromBoundary = abs(surface - round(surface));
    vec3 axis = vec3(0, 0, 1);
    if (fromBoundary.x <= min(fromBoundary.y, fromBoundary.z)) {
        axis = vec3(1, 0, 0);
    } else if (fromBoundary.y <= fromBoundary.z) {
        axis = vec3(0, 1, 0);
    }
    vec3 normal = axis * sign(dot(axis, -fromCamera));
    bool blockFace = dot(axis, fromBoundary) <= 0.018;
    ivec3 receiver = ivec3(floor(surface - normal * 0.025));
#ifdef LANTERN_WET
    // A flat inset face can cross a block edge. Check its height before treating the edge as a side.
    float height = fract(surface.y);
    bool insetTop = false;
    if (fromCamera.y < 0.0 && heightStep < 0.003 + 0.035 * footprint
        && min(abs(height - 0.9375), abs(height - 0.875)) <= 0.012) {
        ivec3 insetReceiver = ivec3(floor(surface));
        if (inVolume(insetReceiver)) {
            int insetMaterial = blockMaterial(voxel(insetReceiver));
            insetTop = insetMaterial == POROUS_PARTIAL || insetMaterial == PUDDLE_EARTH;
            if (insetTop) {
                blockFace = false;
                normal = vec3(0, 1, 0);
                receiver = insetReceiver;
            }
        }
    }
    if (!blockFace && !insetTop) {
        // Crossed plant cards have no axis-aligned block face.
        receiver = ivec3(floor(surface));
        normal = vec3(0);
    }
#else
    if (!blockFace) {
        return false;
    }
#endif
    vec3 start = surface + normal * 0.025;
    if (!inVolume(receiver)) {
        return false;
    }
    ivec2 receiverData = voxelData(receiver);
    int packed = receiverData.r;
    float fade = 1.0 - smoothstep(38.0, TRACE_RANGE, range);
    float sun = 0.0;
    float bounce = 0.0;
    if (blockFace && shadowMaterial(packed) == OPAQUE) {
        if (SunDirectionStrength.w > 0.0) {
            ivec3 outside = ivec3(floor(start));
            if (inVolume(outside)) {
                float sky = float(blockSkylight(voxel(outside)));
                sun = SunDirectionStrength.w * smoothstep(8.0, 14.0, sky) * fade;
            }
        }
#ifndef LANTERN_UNDERWATER
        bounce = CameraInVolume.w * (1.0 - smoothstep(14.0, 23.0, range));
#endif
    }
#ifdef LANTERN_WET
    float wet = 0.0;
    vec2 exposure = vec2(0.0);
    int material = blockMaterial(packed);
    float absorption = lanternGroundAbsorption(material, blockFace, insetTop);
    vec2 column = fromCamera.xz - normal.xz * 0.025 + WetGround.xy;
    float blockY = float(receiver.y + VolumeOrigin.y);
    if (absorption > 0.0 && normal.y >= 0.0) {
        exposure = lanternGroundExposure(column, blockY);
        wet = WetGround.z * fade * exposure.x;
    }
#endif
#ifdef LANTERN_UNDERWATER_FULL
    if (blockFace && shadowMaterial(packed) == OPAQUE) {
        lanternCaustics(fromCamera, normal, start, footprint, color);
    }
#endif
    bool torch = false;
#ifdef LANTERN_TORCH
    torch = (blockFace || normal.y > 0.5) && receiverData.g == 0;
#endif
#ifdef LANTERN_WET
    if (!torch && wet == 0.0 && sun == 0.0 && bounce == 0.0) {
        return false;
    }
#else
    if (!torch && sun == 0.0 && bounce == 0.0) {
        return false;
    }
#endif
    vec3 localLight = vec3(0.0);
#ifndef LANTERN_UNDERWATER
    if (bounce > 0.0) {
        color = diffuseBounceColor(color, surface, receiver, normal, bounce);
    }
#endif
#ifdef LANTERN_TORCH
    if (torch) {
        vec3 torchNormal = normal;
        vec3 torchStart = start;
        // Depth reconstruction can choose a side normal on the seams of a level floor.
        // Keep the spill occlusion test active on skylit ground across those seams.
        if (normal.y == 0.0 && fromCamera.y < 0.0 && fromBoundary.y < 0.003
            && heightStep < 0.003 + 0.035 * footprint) {
            vec3 up = vec3(0, 1, 0);
            ivec3 below = ivec3(floor(surface - up * 0.025));
            vec3 above = surface + up * 0.025;
            if (inVolume(below) && shadowMaterial(voxel(below)) == OPAQUE && torchSkyLevel(above) >= 12) {
                torchNormal = up;
                torchStart = above;
            }
        }
        // At a block seam, use an exposed face if the nearest plane points into
        // the wall. Its outward sample must be skylit and its inward sample solid.
        ivec3 nearFace = ivec3(lessThanEqual(fromBoundary, vec3(0.018)));
        if (nearFace.x + nearFace.y + nearFace.z > 1 && torchSkyLevel(torchStart) < 12) {
            for (int dimension = 0; dimension < 3; ++dimension) {
                if (nearFace[dimension] == 0) continue;
                vec3 candidate = vec3(0);
                candidate[dimension] = sign(-fromCamera[dimension]);
                vec3 outside = surface + candidate * 0.025;
                ivec3 inside = ivec3(floor(surface - candidate * 0.025));
                if (torchSkyLevel(outside) >= 12 && inVolume(inside)
                    && shadowMaterial(voxel(inside)) == OPAQUE) {
                    torchNormal = candidate;
                    torchStart = outside;
                    break;
                }
            }
        }
        color = lanternTorchDiffuse(color, surface, torchStart, torchNormal, fade, localLight);
    }
#endif
    if (sun > 0.0) {
        color = shadeSun(color, surface, normal, axis, start, sun);
    }
#ifdef LANTERN_WET
    if (wet > 0.0) {
        color = lanternWetGround(color, fromCamera, normal, material, absorption, wet,
            surface, column, blockY, exposure, fade, footprint, localLight);
    }
#endif
    return true;
}

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float depth = texelFetch(SceneDepth, pixel, 0).r;
    bool sky = depth == 0.0;
#ifndef RENDERPEARL_DEPTH_IS_ZERO_TO_ONE
    depth = depth * 2.0 - 1.0;
#endif
    vec4 relative = clipToWorld * vec4(clipXY, depth, 1.0);
    vec3 fromCamera = relative.xyz / relative.w;
    float footprint = 0.0;
    float heightStep = 0.0;
#if defined(LANTERN_WET) || defined(LANTERN_UNDERWATER_FULL)
    // Take derivatives before branching by depth or receiver material.
    vec3 dx = dFdx(fromCamera);
    vec3 dy = dFdy(fromCamera);
    footprint = max(length(dx), length(dy));
    heightStep = max(abs(dx.y), abs(dy.y));
#endif
#ifdef LANTERN_UNDERWATER
    vec3 color = texelFetch(SceneColor, pixel, 0).rgb;
    vec3 ray = normalize(relative.xyz);
    float range = sky ? max(WaterFogTint.w, 160.0) : length(fromCamera);
    if (!sky && range <= TRACE_RANGE) {
        shadeSurface(fromCamera, range, footprint, heightStep, color);
    }
    fragColor = vec4(lanternSubmerged(color, ray, range, sky), 0.0);
#else
    if (sky) {
        discard;
    }
    float range = length(fromCamera);
#ifndef LANTERN_HAZE
    if (range > TRACE_RANGE) {
        discard;
    }
#endif
    // Haze also covers pixels that fail the receiver test. Keep their original RGB
    // live across that branch to avoid corrupt cutout edges on MoltenVK.
    vec3 color = texelFetch(SceneColor, pixel, 0).rgb;
    bool shaded = range <= TRACE_RANGE && shadeSurface(fromCamera, range, footprint, heightStep, color);
#ifdef LANTERN_HAZE
    if (range > 24.0) {
        vec4 haze = lanternHazeOverlay(fromCamera, range, skyPalette);
        fragColor = vec4(mix(color, haze.rgb, haze.a), 0.0);
        return;
    }
#endif
    if (!shaded) {
        discard;
    }
    fragColor = vec4(color, 0.0);
#endif
}
