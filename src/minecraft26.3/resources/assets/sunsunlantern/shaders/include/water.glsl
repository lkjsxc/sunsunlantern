#include <sunsunlantern:atmosphere.glsl>

layout(location = 5) in vec3 lanternSurface;
layout(std140) uniform LanternWater {
    mat4 WaterWorldToClip;
    vec4 WaterStillRect;
    vec4 WaterFlowRect;
    vec4 WaterOverlayRect;
    vec4 WaterPhase;
    vec4 WaterView;
    vec4 WaterRainOrigin;
};
uniform sampler2D LanternOpaqueDepth;
uniform sampler2D LanternRainCover;
#ifndef OIT_ALPHA_ONLY
uniform sampler2D LanternOpaqueColor;
#endif

bool lanternWaterSprite(vec2 uv, vec4 rect) {
    return all(greaterThan(uv, rect.xy)) && all(lessThan(uv, rect.zw));
}

float lanternWaterClipDepth(float depth) {
#ifdef RENDERPEARL_DEPTH_IS_ZERO_TO_ONE
    return depth;
#else
    return depth * 2.0 - 1.0;
#endif
}

vec3 lanternWaterPosition(vec2 clipXY, float depth) {
    vec4 relative = AtmosphereClipToWorld * vec4(clipXY, lanternWaterClipDepth(depth), 1.0);
    return relative.xyz / relative.w;
}

vec3 lanternWaterRipple(vec2 uv, bool flowing, vec3 dx, vec3 dy) {
    vec3 wavePos = (lanternSurface + WaterPhase.xyz) / 256.0;
    if (flowing) {
        vec2 ux = dFdx(uv);
        vec2 uy = dFdy(uv);
        vec3 flow = dy * ux.x - dx * uy.x;
        float determinant = ux.x * uy.y - ux.y * uy.x;
        wavePos -= flow * (sign(determinant) * WaterPhase.w * 2.0 / max(length(flow), 1e-15));
    }
    const float TAU = 6.2831853;
    float footprint = max(length(dx), length(dy));
    float wave = sin(TAU * (dot(wavePos, vec3(25.0, 0.0, 14.0)) - WaterPhase.w * 96.0));
    float detail = sin(TAU * (dot(wavePos, vec3(-58.0, 0.0, 74.0)) + WaterPhase.w * 61.0));
    wave *= 1.0 - smoothstep(0.45, 2.7, footprint);
    detail *= 1.0 - smoothstep(0.15, 0.85, footprint);
    return wave * vec3(0.048, 0.0, 0.027) + detail * vec3(-0.020, 0.0, 0.026);
}

bool lanternRainExposed(vec2 column, float blockY) {
    ivec2 pixel = ivec2(mod(floor(column), vec2(textureSize(LanternRainCover, 0))));
    return blockY >= texelFetch(LanternRainCover, pixel, 0).r;
}

vec3 lanternRainHash(vec3 key) {
    vec3 hash = fract(key * vec3(0.1031, 0.1030, 0.0973));
    hash += dot(hash, hash.yxz + 33.33);
    return fract((hash.xxy + hash.yzz) * hash.zyx);
}

// Return the horizontal normal perturbation and the crest envelope.
vec3 lanternRainRing(vec2 column, float blockY, float footprint) {
    const float CELLS = 512.0;
    const float CYCLES = 160.0;
    const float SCALE = CELLS / 256.0;
    vec2 grid = (lanternSurface.xz + WaterPhase.xz) * SCALE;
    vec2 cell = mod(floor(grid), CELLS);
    float phase = WaterPhase.w * CYCLES + lanternRainHash(vec3(cell, 0.0)).z;
    vec3 seed = lanternRainHash(vec3(cell, mod(floor(phase), CYCLES)));
    float density = mix(0.58, 1.0, WaterView.w);
    float age = fract(phase);
    if (age >= 0.68 || seed.z >= density) {
        return vec3(0.0);
    }
    vec2 delta = fract(grid) - mix(vec2(0.37), vec2(0.63), seed.xy);
    float radius = length(delta);
    float front = mix(0.035, 0.302, age / 0.68);
    float width = 0.026 + 0.4 * footprint * SCALE;
    float offset = (radius - front) / width;
    // The ring dies inside its cell, and a drop under a roof cannot send a ring out from under it.
    float crest = (1.0 - smoothstep(0.15, 1.0, abs(offset)))
        * smoothstep(0.0, 0.055, age) * (1.0 - smoothstep(0.34, 0.68, age))
        * (1.0 - smoothstep(0.31, 0.365, radius));
    if (crest <= 0.0 || !lanternRainExposed(column - delta / SCALE, blockY)) {
        return vec3(0.0);
    }
    return vec3(delta / max(radius, 0.001) * (crest * offset * 0.32), crest);
}

#ifndef OIT_ALPHA_ONLY
vec4 lanternWaterReflection(vec3 direction) {
    float elevation = smoothstep(0.018, 0.12, direction.y);
    if (elevation <= 0.0) {
        return vec4(0.0);
    }
    float previousDistance = 0.1;
    for (int stepIndex = 0; stepIndex < 18; ++stepIndex) {
        float step = float(stepIndex);
        float distance = 0.36 + step * (0.35 + 0.13 * step);
        vec4 clip = WaterWorldToClip * vec4(lanternSurface + direction * distance, 1.0);
        if (clip.w <= 0.0) {
            break;
        }
        vec3 ndc = clip.xyz / clip.w;
        vec2 uv = ndc.xy * 0.5 + 0.5;
        vec2 border = min(uv, 1.0 - uv);
        if (min(border.x, border.y) < 0.012) {
            break;
        }
        float depth = texture(LanternOpaqueDepth, uv).r;
        if (depth > 0.0 && lanternWaterClipDepth(depth) > ndc.z) {
            float low = previousDistance;
            float high = distance;
            for (int i = 0; i < 4; ++i) {
                float mid = (low + high) * 0.5;
                vec4 test = WaterWorldToClip * vec4(lanternSurface + direction * mid, 1.0);
                ndc = test.xyz / test.w;
                uv = ndc.xy * 0.5 + 0.5;
                depth = texture(LanternOpaqueDepth, uv).r;
                if (depth > 0.0 && lanternWaterClipDepth(depth) > ndc.z) {
                    high = mid;
                } else {
                    low = mid;
                }
            }
            if (depth <= 0.0 || lanternWaterClipDepth(depth) <= ndc.z) {
                vec4 hit = WaterWorldToClip * vec4(lanternSurface + direction * high, 1.0);
                ndc = hit.xyz / hit.w;
                uv = ndc.xy * 0.5 + 0.5;
                depth = texture(LanternOpaqueDepth, uv).r;
            }
            if (depth <= 0.0 || lanternWaterClipDepth(depth) <= ndc.z) {
                return vec4(0.0);
            }
            vec3 hitPosition = lanternWaterPosition(ndc.xy, depth);
            float thickness = length(hitPosition - (lanternSurface + direction * high));
            float tolerance = 0.55 + 0.012 * high;
            float alignment = 1.0 - smoothstep(0.10, tolerance, thickness);
            border = min(uv, 1.0 - uv);
            float edge = smoothstep(0.025, 0.15, min(border.x, border.y));
            float range = 1.0 - smoothstep(13.0, 39.0, high);
            float confidence = elevation * edge * range * alignment;
            if (confidence <= 0.0) {
                return vec4(0.0);
            }
            // Feather depth discontinuities so a hit slipping off a silhouette eases back to the sky.
            vec2 texel = 1.0 / vec2(textureSize(LanternOpaqueDepth, 0));
            float support = 0.0;
            for (int i = 0; i < 4; i++) {
                vec2 offset = i < 2 ? vec2(i == 0 ? -1.0 : 1.0, 0.0) : vec2(0.0, i == 2 ? -1.0 : 1.0);
                vec2 neighbor = uv + offset * texel * 2.0;
                float nearbyDepth = texture(LanternOpaqueDepth, neighbor).r;
                if (nearbyDepth > 0.0) {
                    vec3 nearby = lanternWaterPosition(neighbor * 2.0 - 1.0, nearbyDepth);
                    support += 1.0 - smoothstep(tolerance, tolerance * 3.0, length(nearby - hitPosition));
                }
            }
            return vec4(texture(LanternOpaqueColor, uv).rgb, confidence * smoothstep(0.0, 4.0, support));
        }
        previousDistance = distance;
    }
    return vec4(0.0);
}
#endif

vec4 lanternWater(vec4 vanilla, vec2 uv) {
    bool flowing = lanternWaterSprite(uv, WaterFlowRect);
    if (!flowing && !lanternWaterSprite(uv, WaterStillRect) && !lanternWaterSprite(uv, WaterOverlayRect)) {
        return vanilla;
    }
    vec3 eyeRay = normalize(lanternSurface);
    vec3 dx = dFdx(lanternSurface);
    vec3 dy = dFdy(lanternSurface);
    vec3 surfaceNormal = normalize(cross(dx, dy));
    surfaceNormal *= dot(surfaceNormal, eyeRay) > 0.0 ? -1.0 : 1.0;
    vec3 ripple = lanternWaterRipple(uv, flowing, dx, dy);
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float sceneDepth = texelFetch(LanternOpaqueDepth, pixel, 0).r;
    float path = 32.0;
    float depth = 32.0;
    if (sceneDepth > 0.0) {
        vec4 clip = WaterWorldToClip * vec4(lanternSurface, 1.0);
        vec3 bed = lanternWaterPosition(clip.xy / clip.w, sceneDepth);
        vec3 toBed = bed - lanternSurface;
        path = max(0.0, dot(toBed, eyeRay));
        depth = max(0.0, -dot(toBed, surfaceNormal));
    }
    // Use thickness perpendicular to the surface so grazing views do not turn a thin shelf into deep water.
    float surface = smoothstep(0.05, 0.35, depth);
    float shallow = 1.0 - smoothstep(0.65, 1.65, depth);
    float wet = 0.0;
    vec3 rainRing = vec3(0.0);
    if (WaterView.z > 0.0 && surfaceNormal.y > 0.65) {
        // Keep the fragment and its drop center inside the resident precipitation columns.
        float radius = float(textureSize(LanternRainCover, 0).x / 2 - 17);
        float distanceFade = 1.0 - smoothstep(radius * 0.71, radius, length(lanternSurface.xz));
        vec2 column = lanternSurface.xz + WaterRainOrigin.xy;
        float blockY = floor(lanternSurface.y + WaterView.y + 0.01);
        if (distanceFade > 0.0 && lanternRainExposed(column, blockY)) {
            wet = WaterView.z * distanceFade;
            float footprint = max(length(dx), length(dy));
            float detail = 1.0 - smoothstep(0.065, 0.28, footprint);
            if (detail > 0.0) {
                rainRing = lanternRainRing(column, blockY, footprint) * (wet * detail);
            }
        }
    }
    vec3 normal = normalize(surfaceNormal + ripple * surface + vec3(rainRing.x, 0.0, rainRing.y));
    float facing = clamp(-dot(eyeRay, normal), 0.0, 1.0);
    float grazing = pow(1.0 - facing, mix(4.3, 8.0, shallow));
    float reflectance = mix(0.060, 0.020, shallow);
    float fresnel = mix(0.015, reflectance + (1.0 - reflectance) * grazing, surface);
    // Red light is absorbed quickest, followed by green and blue.
    vec3 extinction = mix(vec3(0.46, 0.21, 0.098), vec3(0.26, 0.115, 0.069), shallow);
    vec3 transmission = exp2(-extinction * path);
    float alpha = 1.0 - (1.0 - fresnel) * transmission.r;
#ifdef OIT_ALPHA_ONLY
    return vec4(vanilla.rgb, alpha);
#else
    vec3 reflectionRay = reflect(eyeRay, normal);
    mat3 palette = lanternSkyPalette();
    float day = AtmosphereSun.w;
    vec3 horizon = lanternHorizon(reflectionRay.x, max(length(reflectionRay.xz), 0.001), palette);
    vec3 sky = lanternSky(reflectionRay.y, horizon, palette);
    // Increased roughness broadens the reflected band of sky around the grazing ray.
    sky = mix(sky, lanternSky(reflectionRay.y + 0.24, horizon, palette), wet * 0.42);
    vec3 reflected = mix(vec3(0.12, 0.18, 0.25), sky, day);
    float terrain = smoothstep(0.036, 0.15, grazing * surface);
    if (WaterView.x > 0.5 && terrain > 0.0) {
        // Fine waves scatter the sky lighting. Trace against a calmer normal to keep terrain silhouettes coherent.
        vec3 traceNormal = normalize(surfaceNormal + ripple * (0.43 * surface));
        vec4 hit = lanternWaterReflection(reflect(eyeRay, traceNormal));
        reflected = mix(reflected, hit.rgb, hit.a * terrain * (0.92 - 0.30 * wet));
    }
    vec3 sunDirection = vec3(AtmosphereSun.xy, 0.0);
    float lightAngle = max(0.0, dot(reflectionRay, sunDirection));
    float sheen = pow(lightAngle, mix(22.0, 28.0, shallow));
    float glint = (0.13 * sheen + 0.82 * pow(lightAngle, 430.0))
        * surface * day * (1.0 - lanternOvercast()) * (1.0 - 0.74 * shallow);
    vec3 scatter = mix(vec3(0.066, 0.202, 0.302), vec3(0.042, 0.19, 0.22), shallow);
    vec3 volume = scatter * (1.0 - transmission) * mix(0.63, 1.0, day);
    if (sceneDepth > 0.0) {
        // The blend already transmits the red fraction of the destination in every channel.
        // Supply the remaining green and blue from the opaque bed before transparency.
        volume += texelFetch(LanternOpaqueColor, pixel, 0).rgb * (transmission - transmission.r);
    }
    float distanceToCamera = length(lanternSurface);
    float haze = lanternHaze(lanternSurface, distanceToCamera);
    vec3 body = mix(volume * (1.0 - fresnel), horizon * (alpha - fresnel), haze);
    vec3 color = (reflected * fresnel + body) / alpha;
    color += lanternSunTint() * glint * (1.0 - color) / alpha;
    // Rain crests catch the bright overcast sky even where the water's Fresnel contribution is small.
    color += vec3(0.13, 0.17, 0.19) * rainRing.z * mix(0.2, 1.0, day) * (1.0 - color) / alpha;
    return vec4(color, alpha);
#endif
}
