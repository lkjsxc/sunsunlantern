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
#include <sunsunlantern:rain_cover.glsl>
#include <sunsunlantern:rain_rings.glsl>
#include <sunsunlantern:scene_depth.glsl>
#ifndef OIT_ALPHA_ONLY
uniform sampler2D LanternOpaqueColor;
#include <sunsunlantern:scene_reflection.glsl>
#endif

bool lanternWaterSprite(vec2 uv, vec4 rect) {
    return all(greaterThan(uv, rect.xy)) && all(lessThan(uv, rect.zw));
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
        vec3 bed = lanternScenePosition(AtmosphereClipToWorld, clip.xy / clip.w, sceneDepth);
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
                vec2 dropOffset;
                vec3 ring = lanternRainRing(lanternSurface.xz + WaterPhase.xz, WaterPhase.w,
                    WaterView.w, footprint, dropOffset);
                if (ring.z > 0.0 && lanternRainExposed(column - dropOffset, blockY)) {
                    rainRing = ring * (wet * detail);
                }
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
        vec4 hit = lanternSceneReflection(lanternSurface, reflect(eyeRay, traceNormal),
            WaterWorldToClip, AtmosphereClipToWorld, LanternOpaqueDepth, LanternOpaqueColor);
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
