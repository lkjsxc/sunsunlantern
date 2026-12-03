#include <sunsunlantern:atmosphere.glsl>

layout(location = 5) in vec3 lanternSurface;
layout(std140) uniform LanternWater {
    mat4 WaterWorldToClip;
    vec4 WaterStillRect;
    vec4 WaterFlowRect;
    vec4 WaterOverlayRect;
    vec4 WaterPhase;
    vec4 WaterScreen;
};
uniform sampler2D LanternOpaqueDepth;
#ifndef OIT_ALPHA_ONLY
uniform sampler2D LanternReflectionColor;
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

vec3 lanternWaterNormal(vec2 uv, bool flowing, vec3 eyeRay) {
    vec3 dx = dFdx(lanternSurface);
    vec3 dy = dFdy(lanternSurface);
    vec3 normal = normalize(cross(dx, dy));
    normal *= dot(normal, eyeRay) > 0.0 ? -1.0 : 1.0;
    vec3 wavePos = (lanternSurface + WaterPhase.xyz) / 256.0;
    if (flowing) {
        vec2 ux = dFdx(uv);
        vec2 uy = dFdy(uv);
        vec3 flow = dy * ux.x - dx * uy.x;
        float determinant = ux.x * uy.y - ux.y * uy.x;
        wavePos -= flow * (sign(determinant) * WaterPhase.w * 2.0 / max(length(flow), 1e-15));
    }
    const float TAU = 6.2831853;
    float wave = sin(TAU * (dot(wavePos, vec3(47.0, 19.0, 23.0)) - WaterPhase.w * 19.0));
    float detail = sin(TAU * (dot(wavePos, vec3(-72.0, 27.0, 93.0)) + WaterPhase.w * 13.0));
    vec3 ripple = vec3(0.031 * wave + 0.009 * detail, 0.012 * detail, 0.019 * wave - 0.019 * detail);
    float footprint = max(length(dx), length(dy));
    return normalize(normal + ripple * (1.0 - smoothstep(0.18, 1.2, footprint)));
}

#ifndef OIT_ALPHA_ONLY
vec4 lanternWaterReflection(vec3 direction) {
    if (direction.y < 0.015) {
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
            if (depth <= 0.0) {
                return vec4(0.0);
            }
            vec3 hitPosition = lanternWaterPosition(ndc.xy, depth);
            float thickness = length(hitPosition - (lanternSurface + direction * high));
            float alignment = 1.0 - smoothstep(0.15, 1.0 + 0.018 * high, thickness);
            border = min(uv, 1.0 - uv);
            float edge = smoothstep(0.018, 0.09, min(border.x, border.y));
            float range = 1.0 - smoothstep(17.0, 40.0, high);
            return vec4(texture(LanternReflectionColor, uv).rgb, edge * range * alignment);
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
    vec3 normal = lanternWaterNormal(uv, flowing, eyeRay);
    float facing = clamp(-dot(eyeRay, normal), 0.0, 1.0);
    float fresnel = 0.025 + 0.975 * pow(1.0 - facing, 4.3);
    float sceneDepth = texelFetch(LanternOpaqueDepth, ivec2(gl_FragCoord.xy), 0).r;
    float path = 20.0;
    if (sceneDepth > 0.0) {
        vec4 clip = WaterWorldToClip * vec4(lanternSurface, 1.0);
        vec3 bed = lanternWaterPosition(clip.xy / clip.w, sceneDepth);
        path = max(0.0, dot(bed - lanternSurface, eyeRay));
    }
    float absorption = 1.0 - exp2(-0.23 * path);
    float scatter = 0.09 + 0.80 * absorption;
    float alpha = fresnel + (1.0 - fresnel) * scatter;
#ifdef OIT_ALPHA_ONLY
    return vec4(vanilla.rgb, alpha);
#else
    vec3 reflectionRay = reflect(eyeRay, normal);
    mat3 palette = lanternSkyPalette();
    float day = AtmosphereSun.w;
    vec3 horizon = lanternHorizon(reflectionRay.x, max(length(reflectionRay.xz), 0.001), palette);
    vec3 sky = lanternSky(reflectionRay.y, horizon, palette);
    vec3 reflected = mix(vec3(0.12, 0.18, 0.25), sky, day);
    if (WaterScreen.z > 0.5 && fresnel > 0.06) {
        vec4 hit = lanternWaterReflection(reflectionRay);
        reflected = mix(reflected, hit.rgb, hit.a * 0.92);
    }
    vec3 sunDirection = vec3(AtmosphereSun.xy, 0.0);
    float lightAngle = max(0.0, dot(reflectionRay, sunDirection));
    float glint = (0.13 * pow(lightAngle, 22.0) + 0.82 * pow(lightAngle, 430.0))
        * day * (1.0 - lanternOvercast());
    vec3 shallow = vec3(0.25, 0.57, 0.57);
    vec3 deep = vec3(0.074, 0.29, 0.34);
    vec3 volume = mix(shallow, deep, absorption) * mix(0.63, 1.0, day);
    vec3 color = (reflected * fresnel + volume * scatter * (1.0 - fresnel)) / alpha;
    color += lanternSunTint() * glint * (1.0 - color) / alpha;
    float distanceToCamera = length(lanternSurface);
    vec4 haze = lanternHazeOverlay(lanternSurface, max(distanceToCamera, 0.01), palette);
    return vec4(mix(color, haze.rgb, haze.a), alpha);
#endif
}
