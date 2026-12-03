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
            return vec4(texture(LanternOpaqueColor, uv).rgb, edge * range * alignment);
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
    float shallow = 1.0 - smoothstep(0.6, 1.7, depth);
    vec3 normal = normalize(surfaceNormal + ripple * (surface * (1.0 + 0.45 * shallow)));
    float facing = clamp(-dot(eyeRay, normal), 0.0, 1.0);
    float grazing = pow(1.0 - facing, 4.3);
    float fresnel = mix(0.015, 0.060 + 0.940 * grazing, surface);
    // Red light is absorbed quickest, followed by green and blue.
    vec3 transmission = exp2(-vec3(0.46, 0.21, 0.098) * path);
    float alpha = 1.0 - (1.0 - fresnel) * transmission.r;
#ifdef OIT_ALPHA_ONLY
    return vec4(vanilla.rgb, alpha);
#else
    vec3 reflectionRay = reflect(eyeRay, normal);
    mat3 palette = lanternSkyPalette();
    float day = AtmosphereSun.w;
    vec3 horizon = lanternHorizon(reflectionRay.x, max(length(reflectionRay.xz), 0.001), palette);
    vec3 sky = lanternSky(reflectionRay.y, horizon, palette);
    vec3 reflected = mix(vec3(0.12, 0.18, 0.25), sky, day);
    // The stronger sky reflection extends to steep views. Terrain tracing still targets grazing rays.
    if (WaterScreen.z > 0.5 && grazing * surface > 0.036) {
        vec4 hit = lanternWaterReflection(reflectionRay);
        reflected = mix(reflected, hit.rgb, hit.a * 0.92);
    }
    vec3 sunDirection = vec3(AtmosphereSun.xy, 0.0);
    float lightAngle = max(0.0, dot(reflectionRay, sunDirection));
    float sheen = pow(lightAngle, mix(22.0, 14.0, shallow));
    float glint = (0.13 * sheen + 0.82 * pow(lightAngle, 430.0))
        * surface * day * (1.0 - lanternOvercast());
    vec3 volume = vec3(0.066, 0.202, 0.302) * (1.0 - transmission) * mix(0.63, 1.0, day);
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
    return vec4(color, alpha);
#endif
}
