#include <sunsunlantern:torch_emitters.glsl>

uniform sampler2D LanternTorchGrid;

const int TORCHES_PER_CELL = 8;
const vec3 TORCH_LUMA = vec3(0.2126, 0.7152, 0.0722);

ivec2 torchCell(vec3 surface) {
    ivec3 bin = clamp(ivec3(floor(surface / 8.0)), ivec3(0), 2 * SECTION_COUNTS - 1);
    return ivec2(bin.x * TORCHES_PER_CELL, bin.y * (2 * SECTION_COUNTS.z) + bin.z);
}

vec4 torchSource(ivec2 bin, int index) {
    vec4 packed = texelFetch(LanternTorchGrid, bin + ivec2(index, 0), 0);
    return packed * vec4(vec3(65535.0 / 256.0), 65535.0);
}

#ifdef LANTERN_TORCH_FULL
const ivec3 TORCH_SUPPORT[7] = ivec3[7](
    ivec3(0), ivec3(0, -1, 0), ivec3(0, 1, 0), ivec3(0, 0, -1),
    ivec3(0, 0, 1), ivec3(-1, 0, 0), ivec3(1, 0, 0)
);

float torchVisibility(vec3 start, vec3 source, vec3 direction, float reach, int flags) {
    ivec3 emitter = ivec3(floor(source));
    int attachment = (flags >> 8) & 7;
    ivec3 support = emitter + TORCH_SUPPORT[attachment];
    if ((flags & 2048) != 0) {
        // A full block emits at its surface towards the receiver. Exclude space inside the block.
        vec3 towardReceiver = -direction;
        vec3 face = mix(vec3(emitter), vec3(emitter + 1), greaterThan(towardReceiver, vec3(0)));
        vec3 distanceToFace = abs(face - source) / max(abs(towardReceiver), vec3(0.00001));
        reach -= min(distanceToFace.x, min(distanceToFace.y, distanceToFace.z)) + 0.015;
    }
    if (reach <= 0.025) return 1.0;

    ivec3 cell = ivec3(floor(start));
    bvec3 positive = greaterThan(direction, vec3(0));
    ivec3 stride = ivec3(mix(vec3(-1), vec3(1), positive));
    vec3 delta = 1.0 / max(abs(direction), vec3(0.00001));
    vec3 next = mix(fract(start), 1.0 - fract(start), positive) * delta;
    float distance = 0.0;
    float transmission = 1.0;
    for (int i = 0; i < 29 && distance < reach && inVolume(cell); ++i) {
        float exitDistance = min(next.x, min(next.y, next.z));
        if (any(notEqual(cell, emitter)) && any(notEqual(cell, support))) {
            int block = shadowMaterial(voxel(cell));
            if (block == OPAQUE) {
                // A finite source projects a wider penumbra farther from the occluder.
                float radius = clamp(0.12 * distance / max(reach - distance, 0.55), 0.032, 0.47);
                vec3 enter = start + direction * distance - vec3(cell);
                vec3 exit = start + direction * min(exitDistance, reach) - vec3(cell);
                transmission *= 1.0 - coverage(cell, block, enter, exit, radius);
                if (transmission < 0.02) return 0.0;
            } else if (block == LEAVES) {
                transmission *= 1.0 - 0.26 * clamp(exitDistance - distance, 0.0, 1.0);
            }
        }
        distance = exitDistance;
        bvec3 crossed = lessThanEqual(next, vec3(distance));
        cell += stride * ivec3(crossed);
        next += mix(vec3(0), delta, crossed);
    }
    return transmission;
}
#endif

vec3 lanternTorchDiffuse(vec3 terrain, vec3 surface, vec3 start, vec3 normal, float fade, out vec3 localLight) {
    localLight = vec3(0.0);
    ivec2 bin = torchCell(surface);
    vec3 tint = vec3(0.0);
    float total = 0.0;
#ifdef LANTERN_TORCH_FULL
    float filled = 0.0;
    float animated = 0.0;
    float nearest = 16.0;
    int traced = 0;
#endif
    for (int i = 0; i < TORCHES_PER_CELL; ++i) {
        vec4 source = torchSource(bin, i);
        int flags = int(source.w + 0.5);
        if (flags == 0) break;
        float reach = float(flags & 15);
        vec3 offset = source.xyz - start;
        float distanceSquared = dot(offset, offset);
        if (distanceSquared >= reach * reach) continue;
        float distance = sqrt(distanceSquared);
        vec3 direction = offset / max(distance, 0.001);
        float facing = 0.52 + 0.48 * smoothstep(-0.08, 0.85, dot(normal, direction));
        float falloff = 1.0 - distance / reach;
        float radiance = falloff * falloff * facing * (reach / 15.0);
        total += radiance;
#ifdef LANTERN_TORCH_FULL
        nearest = min(nearest, distance);
        if (traced < 3 && radiance > 0.022) {
            float visibility = torchVisibility(start, source.xyz, direction, distance, flags);
            radiance *= mix(0.44, 1.0, visibility);
            traced++;
        }
        filled += radiance;
        radiance *= lanternTorchFlicker(flags, ivec3(floor(source.xyz)));
        animated += radiance;
#endif
        int palette = (flags >> 4) & 7;
        float saturation = mix(0.34, 0.81, smoothstep(0.65, 5.5, distance));
        // A soul light keeps enough of its blue-green hue even at its core.
        if (palette == 1) saturation = max(saturation, 0.78);
        vec3 color = mix(vec3(1.0, 0.97, 0.91), lanternTorchColor(flags), saturation);
        // Broad brightness pools overlap while the nearest sources carry most of the hue.
        tint += color * (radiance / (0.65 + 0.18 * distanceSquared));
    }
    if (total <= 0.001) return terrain;

    float daylight = 0.0;
    if (TorchFrame.z > 0.0) {
        ivec3 outside = ivec3(floor(start));
        int skyLevel = inVolume(outside) ? blockSkylight(voxel(outside)) : 0;
        daylight = TorchFrame.z * smoothstep(5.0, 15.0, float(skyLevel));
    }
    float amount = fade * (1.0 - 0.88 * daylight) * smoothstep(0.001, 0.065, total);
    float energy = total;
    float shadow = 0.0;
#ifdef LANTERN_TORCH_FULL
    energy = filled;
    float lost = max(0.0, 1.0 - filled / total);
    // The brightest part of each pool retains the scene's baseline. Farther out, the
    // remaining ambient plus the bounced fraction keeps the far side of a shadow readable.
    shadow = 0.62 * lost * smoothstep(4.0, 6.0, nearest);
#endif
    float gain = energy / (0.29 + energy);
#ifdef LANTERN_TORCH_FULL
    gain *= animated / max(filled, 0.0001);
#endif
    vec3 hue = tint / max(dot(tint, TORCH_LUMA), 0.001);
    localLight = hue * (0.38 * gain * amount);

    float original = dot(terrain, TORCH_LUMA);
    // The input already contains vanilla block light. Rebalance its usual warm cast
    // while preserving the scene's brightness and the texture/AO that modulates it.
    vec3 recolored = terrain * mix(vec3(1), hue / vec3(1.0, 0.91, 0.77), amount * 0.77);
    float target = clamp(original + amount * (original * (0.50 * gain - shadow)
        + (1.0 - original) * 0.028 * gain), 0.0, 1.0);
    vec3 chroma = recolored * target / max(dot(recolored, TORCH_LUMA), 0.0001) - target;
    float headroom = (1.0 - target) / max(max(chroma.r, max(chroma.g, chroma.b)), 0.0001);
    return vec3(target) + chroma * min(1.0, headroom);
}

#if defined(LANTERN_WET) && defined(LANTERN_PUDDLE_REFLECTIONS) && defined(LANTERN_TORCH_FULL)
vec3 lanternTorchPuddle(vec3 surface, vec3 reflectedRay) {
    vec3 glow = vec3(0.0);
    vec3 sideways = normalize(vec3(reflectedRay.z, 0.0, -reflectedRay.x) + vec3(0.00001, 0.0, 0.0));
    vec3 upward = cross(reflectedRay, sideways);
    ivec2 bin = torchCell(surface);
    for (int i = 0; i < TORCHES_PER_CELL; ++i) {
        vec4 source = torchSource(bin, i);
        int flags = int(source.w + 0.5);
        if (flags == 0) break;
        if ((flags & 128) == 0) continue;
        vec3 offset = source.xyz - surface;
        float t = dot(offset, reflectedRay);
        if (t <= 0.0 || t > 14.0) continue;
        float width = 0.20 + 0.016 * t;
        vec2 miss = vec2(dot(offset, sideways), dot(offset, upward)) / width;
        miss.x *= 1.05 + 0.42 * abs(sideways.z);
        // Negative vertical miss is the near side of the mirror point.
        float tail = 1.0 - smoothstep(0.25, 7.5, -miss.y);
        float head = 1.0 - smoothstep(0.05, 1.65, miss.y);
        float taper = mix(0.47, 1.0, tail);
        float across = abs(miss.x) / taper;
        float body = (1.0 - smoothstep(0.10, 1.0, across)) * head * tail;
        if (body > 0.0) {
            float core = (1.0 - smoothstep(0.0, 0.61, across))
                * (1.0 - smoothstep(0.05, 1.05, abs(miss.y)));
            float distance = length(offset);
            float seen = torchVisibility(surface, source.xyz, offset / distance, distance, flags);
            vec3 tint = lanternTorchColor(flags);
            vec3 coreTint = mix(tint, vec3(1.0, 0.90, 0.72), 0.28);
            glow += (tint * body * 0.58 + coreTint * core * 0.74)
                * seen * lanternTorchFlicker(flags, ivec3(floor(source.xyz)));
        }
    }
    return glow;
}
#endif
