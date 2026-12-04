#include <sunsunlantern:torch_emitters.glsl>

uniform sampler2D LanternTorchGrid;
#ifdef LANTERN_HELD_LIGHT
layout(std140) uniform LanternHeldTorches {
    vec4 HandSources[2];
};
uniform sampler2D LanternHeldLightmap;
#endif

const int TORCHES_PER_CELL = 8;
const int TORCH_SPILL = 4096;
const int TORCH_VERTICAL_EMITTER = 8192;
const int TORCH_ENCLOSED_EMITTER = 16384;
const vec3 TORCH_LUMA = vec3(0.2126, 0.7152, 0.0722);

ivec2 torchCell(vec3 surface) {
    ivec3 bin = clamp(ivec3(floor(surface / 8.0)), ivec3(0), 2 * SECTION_COUNTS - 1);
    return ivec2(bin.x * TORCHES_PER_CELL, bin.y * (2 * SECTION_COUNTS.z) + bin.z);
}

vec4 torchSource(ivec2 bin, int index) {
    vec4 packed = texelFetch(LanternTorchGrid, bin + ivec2(index, 0), 0);
    return packed * vec4(vec3(65535.0 / 256.0), 65535.0);
}

const ivec3 TORCH_SUPPORT[7] = ivec3[7](
    ivec3(0), ivec3(0, -1, 0), ivec3(0, 1, 0), ivec3(0, 0, -1),
    ivec3(0, 0, 1), ivec3(-1, 0, 0), ivec3(1, 0, 0)
);

bool torchOccluder(ivec3 cell) {
    return !inVolume(cell) || shadowMaterial(voxel(cell)) == OPAQUE;
}

float torchVisibility(vec3 start, vec3 source, vec3 direction, float reach, int flags, bool hardShadow) {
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
        if (any(notEqual(cell, emitter)) && (hardShadow || any(notEqual(cell, support)))) {
            int block = shadowMaterial(voxel(cell));
            if (block == OPAQUE) {
                if (hardShadow) return 0.0;
#ifdef LANTERN_TORCH_FULL
                // A finite source projects a wider penumbra farther from the occluder.
                float radius = clamp(0.12 * distance / max(reach - distance, 0.55), 0.032, 0.47);
                vec3 enter = start + direction * distance - vec3(cell);
                vec3 exit = start + direction * min(exitDistance, reach) - vec3(cell);
                transmission *= 1.0 - coverage(cell, block, enter, exit, radius);
                if (transmission < 0.02) return 0.0;
            } else if (block == LEAVES) {
                transmission *= 1.0 - 0.26 * clamp(exitDistance - distance, 0.0, 1.0);
#endif
            }
        }
        distance = exitDistance;
        bvec3 crossed = lessThanEqual(next, vec3(distance));
        // At a shared edge, a closed corner also blocks direct spill.
        if (hardShadow && distance < reach) {
            if ((crossed.x && (crossed.y || crossed.z) && torchOccluder(cell + ivec3(stride.x, 0, 0)))
                || (crossed.y && (crossed.x || crossed.z) && torchOccluder(cell + ivec3(0, stride.y, 0)))
                || (crossed.z && (crossed.x || crossed.y) && torchOccluder(cell + ivec3(0, 0, stride.z)))) {
                return 0.0;
            }
        }
        cell += stride * ivec3(crossed);
        next += mix(vec3(0), delta, crossed);
    }
    return hardShadow ? float(distance >= reach) : transmission;
}

vec2 trimLanternEmitter(float startY, float enter, float exit, int y, vec2 visible) {
    // Project the block's vertical span back to the emitter. Its shadow is at
    // least one block tall there, so it can only trim the ends of the emitter.
    vec2 height = vec2(y, y + 1) - startY;
    vec2 entry = height / max(enter, 0.00001);
    vec2 departure = height / max(exit, 0.00001);
    float low = min(entry.x, departure.x);
    float high = max(entry.y, departure.y);
    if (low <= visible.x) {
        visible.x = max(visible.x, high);
    } else {
        visible.y = min(visible.y, low);
    }
    return visible;
}

vec2 clipLanternEmitter(ivec2 column, float startY, float enter, float exit, vec2 visible) {
    int bottom = int(floor(startY + min(enter * visible.x, exit * visible.x)));
    int top = int(floor(startY + max(enter * visible.y, exit * visible.y)));
#ifdef LANTERN_UNDERWATER
    for (int y = bottom; y <= top; ++y) {
        if (!torchOccluder(ivec3(column.x, y, column.y))) continue;
        visible = trimLanternEmitter(startY, enter, exit, y, visible);
        if (visible.x >= visible.y) break;
    }
#else
    // All strips use the same packed opacity for a column. Trim in ascending
    // voxel order using each strip's own entry and exit distances.
    for (int first = bottom; first <= top; first = (first | 15) + 1) {
        int last = min(top, first | 15);
        uint solid = solidColumn(ivec3(column.x, first, column.y)) >> (first & 15);
        solid &= (1u << (last - first + 1)) - 1u;
        for (int y = first; solid != 0u; ++y, solid >>= 1) {
            if ((solid & 1u) == 0u) continue;
            visible = trimLanternEmitter(startY, enter, exit, y, visible);
            if (visible.x >= visible.y) return visible;
        }
    }
#endif
    return visible;
}

float lanternEmitterColumnVisibility(vec3 start, vec3 source) {
    vec3 offset = source - start;
#ifdef LANTERN_UNDERWATER
    const float height = 0.44;
    float center = offset.y;
#else
    // Widen the projected sill penumbra while keeping the emitter in its voxel.
    const float height = 0.88;
    float center = floor(source.y) + clamp(fract(source.y), 0.5 * height, 1.0 - 0.5 * height) - start.y;
#endif
    vec2 visible = center + vec2(-0.5, 0.5) * height;
    ivec2 column = ivec2(floor(start.xz));
    bvec2 positive = greaterThanEqual(offset.xz, vec2(0));
    ivec2 stride = ivec2(mix(vec2(-1), vec2(1), positive));
    vec2 delta = 1.0 / max(abs(offset.xz), vec2(0.00001));
    vec2 next = mix(fract(start.xz), 1.0 - fract(start.xz), positive) * delta;
    float enter = 0.0;
    // All rays to the vertical emitter traverse the same xz columns. Clip their
    // visible heights together so a sill gives a continuous penumbra with one walk.
    for (int i = 0; i < 24; ++i) {
        float exit = min(1.0, min(next.x, next.y));
        visible = clipLanternEmitter(column, start.y, enter, exit, visible);
        if (visible.x >= visible.y) return 0.0;
        if (exit == 1.0) return clamp((visible.y - visible.x) / height, 0.0, 1.0);
        bvec2 crossed = lessThanEqual(next, vec2(exit));
        if (all(crossed)) {
            visible = clipLanternEmitter(column + ivec2(stride.x, 0), start.y, exit, exit, visible);
            if (visible.x >= visible.y) return 0.0;
            visible = clipLanternEmitter(column + ivec2(0, stride.y), start.y, exit, exit, visible);
            if (visible.x >= visible.y) return 0.0;
        }
        enter = exit;
        column += stride * ivec2(crossed);
        next += mix(vec2(0), delta, crossed);
    }
    return 0.0;
}

float lanternSpillVisibility(vec3 start, vec3 source) {
#ifdef LANTERN_UNDERWATER
    return lanternEmitterColumnVisibility(start, source);
#else
    // Average three vertical strips across the flame's apparent width. Trace each
    // strip through the voxel grid so widening the penumbra respects solid walls.
    vec2 towardSource = source.xz - start.xz;
    vec2 sideways = vec2(-towardSource.y, towardSource.x) * (0.38 / max(length(towardSource), 0.001));
    vec3 spread = vec3(sideways.x, 0.0, sideways.y);
    float visible = 0.50 * lanternEmitterColumnVisibility(start, source)
        + 0.25 * lanternEmitterColumnVisibility(start, source - spread)
        + 0.25 * lanternEmitterColumnVisibility(start, source + spread);
    // The diffuse pass already eases in low-energy spill. Keep the fraction
    // of the emitter seen past a sill or jamb from falling off twice.
    return sqrt(visible);
#endif
}

int torchSkyLevel(vec3 start) {
    ivec3 outside = ivec3(floor(start));
    return inVolume(outside) ? blockSkylight(voxel(outside)) : 0;
}

#ifndef LANTERN_UNDERWATER
float torchGroundBounce(vec3 start, vec3 normal, vec3 source, int flags, float reach) {
    // Sample yard ground beyond the shadow just below a raised threshold.
    vec3 tangent = vec3(-normal.z, 0.0, normal.x);
    float sideways = clamp(dot(source - start, tangent), -1.1, 1.1);
    vec3 ground = start + normal * 1.9 + tangent * sideways;
    ivec3 cell = ivec3(floor(ground));
    for (int step = 0; step < 3; ++step, --cell.y) {
        if (!inVolume(cell)) return 0.0;
        if (shadowMaterial(voxel(cell)) != OPAQUE) continue;
        ground.y = float(cell.y) + 1.025;
        float height = start.y - ground.y;
        if (height <= 0.0 || height >= 2.0 || torchSkyLevel(ground) < 12) return 0.0;
        vec3 toSource = source - ground;
        if (toSource.y <= 0.0) return 0.0;
        float sourceDistance = length(toSource);
        float falloff = 1.0 - sourceDistance / reach;
        if (falloff <= 0.0) return 0.0;
        vec3 toGround = ground - start;
        float groundDistance = length(toGround);
        // Check both legs so the bounce cannot take a shortcut through the wall.
        if (torchVisibility(ground, source, toSource / sourceDistance, sourceDistance, flags, true) == 0.0
            || torchVisibility(start, ground, toGround / groundDistance, groundDistance, 0, true) == 0.0) {
            return 0.0;
        }
        float incidence = sqrt(toSource.y / sourceDistance) * dot(normal, toGround) / groundDistance;
        float heightFade = smoothstep(0.0, 0.55, height) * (1.0 - smoothstep(0.65, 2.0, height));
        return 0.18 * falloff * falloff * incidence * heightFade * (reach / 15.0);
    }
    return 0.0;
}
#endif

vec3 lanternTorchDiffuse(vec3 terrain, vec3 surface, vec3 start, vec3 normal, float fade, out vec3 localLight) {
    localLight = vec3(0.0);
    ivec2 bin = torchCell(surface);
    vec3 tint = vec3(0.0);
    float total = 0.0;
    float spillEnergy = 0.0;
    int spillTraces = 0;
    int skyLevel = -1;
#ifndef LANTERN_UNDERWATER
    vec3 groundBounce = vec3(0.0);
    int bounceTraces = 0;
#endif
#ifdef LANTERN_TORCH_FULL
    float filled = 0.0;
    float animated = 0.0;
    float nearest = 16.0;
    int traced = 0;
#endif
#ifdef LANTERN_HELD_LIGHT
    vec3 heldTint = vec3(0.0);
    for (int i = -2; i < TORCHES_PER_CELL; ++i) {
        bool held = i < 0;
        vec4 source = held ? HandSources[i + 2] : torchSource(bin, i);
        int flags = int(source.w + 0.5);
        if (held && flags == 0) continue;
#else
    for (int i = 0; i < TORCHES_PER_CELL; ++i) {
        vec4 source = torchSource(bin, i);
        int flags = int(source.w + 0.5);
#endif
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
        bool exterior = false;
        if ((flags & TORCH_SPILL) != 0) {
            float incidence = dot(normal, direction);
            if (skyLevel < 0) skyLevel = torchSkyLevel(start);
            exterior = skyLevel >= 12;
#ifndef LANTERN_UNDERWATER
            if (exterior && normal.y == 0.0 && (flags & TORCH_VERTICAL_EMITTER) == 0
                && distanceSquared < 64.0 && bounceTraces < 2) {
                float bounce = torchGroundBounce(start, normal, source.xyz, flags, reach);
                groundBounce += mix(vec3(1.0), lanternTorchColor(flags), 0.68) * bounce;
                bounceTraces++;
            }
#endif
            // Direct light can only hit the front of a wall face.
            if (normal.y == 0.0 && incidence <= 0.0) continue;
            if (exterior) {
                // A placed flame must be visible on the open side of an outdoor face.
                if (incidence <= 0.0 || spillTraces >= 3) continue;
                bool ground = normal.y > 0.5;
                bool verticalEmitter = ground && (flags & TORCH_VERTICAL_EMITTER) != 0;
                if (radiance < (verticalEmitter ? 0.008 : 0.012)) continue;
                spillTraces++;
#ifndef LANTERN_UNDERWATER
                // An opaque enclosure disconnects this source from skylit receivers.
                // Preserve its place in the spill budget for other sources.
                if ((flags & TORCH_ENCLOSED_EMITTER) != 0) continue;
#endif
                float visibility = verticalEmitter ? lanternSpillVisibility(start, source.xyz)
                    : torchVisibility(start, source.xyz, direction, distance, flags, true);
                if (visibility == 0.0) continue;
                radiance *= visibility * (verticalEmitter ? 1.40 : 1.0);
                if (ground) spillEnergy += radiance * sqrt(direction.y) * (verticalEmitter ? 1.18 : 1.0);
            }
        }
#ifdef LANTERN_HELD_LIGHT
        if (held) {
#ifdef LANTERN_TORCH_FULL
            if (radiance > 0.015) {
                // The world atlas contains blocks. A player model never occludes this trace.
                radiance *= mix(0.44, 1.0, torchVisibility(start, source.xyz, direction, distance, flags, false));
            }
#endif
        } else {
#endif
        total += radiance;
#ifdef LANTERN_TORCH_FULL
        nearest = min(nearest, distance);
        if (!exterior && traced < 3 && radiance > 0.022) {
            float visibility = torchVisibility(start, source.xyz, direction, distance, flags, false);
            radiance *= mix(0.44, 1.0, visibility);
            traced++;
        }
        filled += radiance;
        radiance *= lanternTorchFlicker(flags, ivec3(floor(source.xyz)));
        animated += radiance;
#endif
#ifdef LANTERN_HELD_LIGHT
        }
#endif
        int palette = (flags >> 4) & 7;
        float saturation = mix(0.34, 0.81, smoothstep(0.65, 5.5, distance));
        // A soul light keeps enough of its blue-green hue even at its core.
        if (palette == 1) saturation = max(saturation, 0.78);
#ifdef LANTERN_HELD_LIGHT
        if (held && palette == 0 && reach == 14.0) {
            // Restore the near-field light a placed torch gets from the vanilla lightmap.
            float core = 1.0 - smoothstep(4.0, 9.0, distance);
            saturation = mix(saturation, 0.90, core);
            radiance *= 1.0 + 1.88 * core;
        }
#endif
        vec3 color = mix(vec3(1.0, 0.97, 0.91), lanternTorchColor(flags), saturation);
#ifdef LANTERN_HELD_LIGHT
        if (held) {
            heldTint += color * radiance;
            continue;
        }
#endif
        // Broad brightness pools overlap while the nearest sources carry most of the hue.
        tint += color * (radiance / (0.65 + 0.18 * distanceSquared));
    }
#ifndef LANTERN_UNDERWATER
    if (any(greaterThan(groundBounce, vec3(0.0)))) {
        float daylight = TorchFrame.z * smoothstep(5.0, 15.0, float(skyLevel));
        terrain += (1.0 - terrain) * min(groundBounce, vec3(0.09)) * fade * (1.0 - 0.88 * daylight);
    }
#endif
#ifdef LANTERN_HELD_LIGHT
    float handEnergy = dot(heldTint, TORCH_LUMA);
    if (total <= 0.001 && handEnergy <= 0.0001) return terrain;

    if (skyLevel < 0) skyLevel = torchSkyLevel(start);
    float daylight = TorchFrame.z * smoothstep(5.0, 15.0, float(skyLevel));
#else
    if (total <= 0.001) return terrain;

    float daylight = 0.0;
    if (TorchFrame.z > 0.0) {
        if (skyLevel < 0) skyLevel = torchSkyLevel(start);
        daylight = TorchFrame.z * smoothstep(5.0, 15.0, float(skyLevel));
    }
#endif
    float amount = fade * (1.0 - 0.88 * daylight) * smoothstep(0.001, 0.065, total);
    float energy = total;
    float shadow = 0.0;
#ifdef LANTERN_TORCH_FULL
    energy = filled;
#ifdef LANTERN_HELD_LIGHT
    float lost = max(0.0, 1.0 - filled / max(total, 0.001));
#else
    float lost = max(0.0, 1.0 - filled / total);
#endif
    // The brightest part of each pool retains the scene's baseline. Farther out, the
    // remaining ambient plus the bounced fraction keeps the far side of a shadow readable.
    shadow = 0.62 * lost * smoothstep(4.0, 6.0, nearest);
#endif
    float gain = energy / (0.29 + energy);
    float spillGain = spillEnergy / (0.22 + spillEnergy);
#ifdef LANTERN_TORCH_FULL
    gain *= animated / max(filled, 0.0001);
#endif
    vec3 hue = tint / max(dot(tint, TORCH_LUMA), 0.001);
    localLight = hue * (amount * (0.38 * gain + 0.25 * spillGain));

    float original = dot(terrain, TORCH_LUMA);
    // The input already contains vanilla block light. Rebalance its usual warm cast
    // while preserving the scene's brightness and the texture/AO that modulates it.
    vec3 recolored = terrain * mix(vec3(1), hue / vec3(1.0, 0.91, 0.77), amount * 0.77);
    float target = clamp(original + amount * (original * (0.50 * gain + 0.68 * spillGain - shadow)
        + (1.0 - original) * (0.028 * gain + 0.10 * spillGain)), 0.0, 1.0);
    vec3 chroma = recolored * target / max(dot(recolored, TORCH_LUMA), 0.0001) - target;
    float headroom = (1.0 - target) / max(max(chroma.r, max(chroma.g, chroma.b)), 0.0001);
#ifdef LANTERN_HELD_LIGHT
    vec3 shaded = vec3(target) + chroma * min(1.0, headroom);
    if (handEnergy > 0.0001) {
        // Hands contribute no baked block light. Recover material detail from the sky lightmap
        // and add their irradiance through the remaining scene headroom.
        vec3 ambient = texelFetch(LanternHeldLightmap, ivec2(0, skyLevel), 0).rgb;
        float placed = 0.29 * total / (0.45 + total);
        vec3 material = min(terrain / max(ambient + placed, vec3(0.044)), vec3(1.0));
        vec3 incident = heldTint * (0.88 * fade * (1.0 - 0.92 * daylight));
        vec3 added = material * incident;
        shaded += (1.0 - shaded) * (added / (1.0 + 0.55 * added));
        localLight += incident * 0.34;
    }
    return shaded;
#else
    return vec3(target) + chroma * min(1.0, headroom);
#endif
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
            float seen = torchVisibility(surface, source.xyz, offset / distance, distance, flags, false);
            vec3 tint = lanternTorchColor(flags);
            vec3 coreTint = mix(tint, vec3(1.0, 0.90, 0.72), 0.28);
            glow += (tint * body * 0.58 + coreTint * core * 0.74)
                * seen * lanternTorchFlicker(flags, ivec3(floor(source.xyz)));
        }
    }
    return glow;
}
#endif
