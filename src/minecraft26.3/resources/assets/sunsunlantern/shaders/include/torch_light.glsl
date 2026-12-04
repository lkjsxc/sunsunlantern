#include <sunsunlantern:torch_emitters.glsl>

uniform sampler2D LanternTorchGrid;
uniform sampler2D LanternLightmap;

const int TORCHES_PER_CELL = 8;

ivec2 torchCell(vec3 surface) {
    ivec3 bin = clamp(ivec3(floor(surface / 8.0)), ivec3(0), 2 * SECTION_COUNTS - 1);
    return ivec2(bin.x * TORCHES_PER_CELL, bin.y * (2 * SECTION_COUNTS.z) + bin.z);
}

vec4 torchSource(ivec2 bin, int index) {
    vec4 packed = texelFetch(LanternTorchGrid, bin + ivec2(index, 0), 0);
    return packed * vec4(vec3(65535.0 / 256.0), 65535.0);
}

float torchLightmapLevel(ivec3 cell) {
    return inVolume(cell) ? float(voxelData(cell).g & 15) : 0.0;
}

float torchVanillaLevel(vec3 start, vec3 normal) {
    // Interpolate on the face's exterior plane to estimate the mesh lightmap's local block light.
    vec3 base = start - vec3(0.5) + abs(normal) * 0.5;
    ivec3 low = ivec3(floor(base));
    vec3 blend = fract(base) * (1.0 - abs(normal));
    ivec3 stepU = normal.x != 0.0 ? ivec3(0, 1, 0) : ivec3(1, 0, 0);
    ivec3 stepV = normal.z != 0.0 ? ivec3(0, 1, 0) : ivec3(0, 0, 1);
    return mix(mix(torchLightmapLevel(low), torchLightmapLevel(low + stepU), dot(blend, vec3(stepU))),
        mix(torchLightmapLevel(low + stepV), torchLightmapLevel(low + stepU + stepV), dot(blend, vec3(stepU))),
        dot(blend, vec3(stepV)));
}

float torchVisibility(vec3 start, vec3 direction, float reach) {
    ivec3 cell = ivec3(floor(start));
    ivec3 endCell = ivec3(floor(start + direction * reach));
    bvec3 positive = greaterThan(direction, vec3(0));
    ivec3 stride = ivec3(mix(vec3(-1), vec3(1), positive));
    vec3 delta = 1.0 / max(abs(direction), vec3(0.00001));
    vec3 next = mix(fract(start), 1.0 - fract(start), positive) * delta;
    float distance = 0.0;
    float transmission = 1.0;
    for (int i = 0; i < 29 && distance < reach && inVolume(cell) && any(notEqual(cell, endCell)); ++i) {
        float exitDistance = min(next.x, min(next.y, next.z));
        int block = shadowMaterial(voxel(cell));
        if (block == OPAQUE) {
            // A finite source projects wider penumbrae as the receiver moves away from the blocker.
            float radius = clamp(0.10 * distance / max(reach - distance, 0.45), 0.02, 0.35);
            vec3 enter = start + direction * distance - vec3(cell);
            vec3 exit = start + direction * min(exitDistance, reach) - vec3(cell);
            transmission *= 1.0 - coverage(cell, block, enter, exit, radius);
            if (transmission < 0.02) return 0.0;
        } else if (block == LEAVES) {
            transmission *= 1.0 - 0.26 * clamp(exitDistance - distance, 0.0, 1.0);
        }
        distance = exitDistance;
        bvec3 crossed = lessThanEqual(next, vec3(distance));
        cell += stride * ivec3(crossed);
        next += mix(vec3(0), delta, crossed);
    }
    return transmission;
}

vec3 lanternTorchDiffuse(vec3 terrain, vec3 surface, vec3 start, vec3 normal, float fade, out vec3 localLight) {
    localLight = vec3(0.0);
    ivec2 bin = torchCell(surface);
    vec4 source = torchSource(bin, 0);
    if (source.w < 0.5) return terrain;

    vec3 diffuse = vec3(0.0);
    float influence = 0.0;
    int traced = 0;
    for (int i = 0; i < TORCHES_PER_CELL; ++i) {
        if (i > 0) source = torchSource(bin, i);
        int flags = int(source.w + 0.5);
        if (flags == 0) break;
        float reach = float(flags & 15);
        vec3 offset = source.xyz - start;
        float distance = length(offset);
        float falloff = max(0.0, 1.0 - distance / reach);
        if (falloff <= 0.0) continue;
        vec3 direction = offset / max(distance, 0.001);
        float facing = 0.12 + 0.88 * smoothstep(-0.06, 0.75, dot(normal, direction));
        float visibility = 1.0;
        if (TorchFrame.y > 0.5 && traced < 3 && falloff > 0.04) {
            visibility = torchVisibility(start, direction, distance);
            traced++;
        }
        float power = reach / 15.0;
        float radiance = (falloff * falloff) / (1.0 + 0.018 * distance * distance);
        if (TorchFrame.y > 0.5) radiance *= lanternTorchFlicker(flags, ivec3(floor(source.xyz)));
        diffuse += lanternTorchColor(flags) * (power * radiance * facing * visibility * 1.18);
        influence = max(influence, smoothstep(0.0, 0.21, falloff));
    }
    if (influence <= 0.0) return terrain;

    ivec3 outside = ivec3(floor(start));
    int skyLevel = inVolume(outside) ? blockSkylight(voxel(outside)) : 0;
    float daylight = TorchFrame.z * smoothstep(5.0, 15.0, float(skyLevel));
    float block = torchVanillaLevel(start, normal);
    vec3 sky = texelFetch(LanternLightmap, ivec2(0, skyLevel), 0).rgb;
    vec2 uv = (vec2(block, skyLevel) + 0.5) / 16.0;
    vec3 vanilla = texture(LanternLightmap, uv).rgb;
    // Recover the local material modulation from the existing lightmap and retain the sky baseline.
    vec3 albedo = min(terrain / max(vanilla, vec3(0.07)), vec3(1.0));
    vec3 gain = diffuse / (1.0 + diffuse);
    localLight = gain * mix(1.0, 0.22, daylight);
    vec3 replacement = terrain - albedo * max(vanilla - sky, vec3(0.0));
    return mix(terrain, replacement, influence * fade) + albedo * localLight * fade;
}

#ifdef LANTERN_WET
vec3 lanternTorchPuddle(vec3 surface, vec3 reflectedRay, vec3 localLight) {
    // Broad colored fill remains in Fast even when the point light's image is off-screen.
    vec3 reflection = localLight * 0.65;
#ifdef LANTERN_PUDDLE_REFLECTIONS
    if (TorchFrame.y > 0.5) {
        ivec2 bin = torchCell(surface);
        for (int i = 0; i < TORCHES_PER_CELL; ++i) {
            vec4 source = torchSource(bin, i);
            int flags = int(source.w + 0.5);
            if (flags == 0) break;
            if ((flags & 128) == 0) continue;
            vec3 offset = source.xyz - surface;
            float t = dot(offset, reflectedRay);
            if (t <= 0.0 || t > 14.0) continue;
            vec3 miss = offset - t * reflectedRay;
            float spot = 1.0 - smoothstep(0.018, 0.24, dot(miss, miss));
            if (spot > 0.0) {
                float distance = length(offset);
                float seen = torchVisibility(surface, offset / distance, distance);
                reflection += lanternTorchColor(flags) * spot * seen * 0.52
                    * lanternTorchFlicker(flags, ivec3(floor(source.xyz)));
            }
        }
    }
#endif
    return reflection;
}
#endif
