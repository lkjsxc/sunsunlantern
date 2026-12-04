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

// The phase is periodic over 256 world blocks so the camera-relative origin can wrap.
// Filter each spectral component independently using its projected cycles per pixel.
float lanternWaterWave(vec2 position, vec2 frequency, float phase,
                       vec2 dx, vec2 dy) {
    float cycles = max(abs(dot(dx, frequency)), abs(dot(dy, frequency))) / 256.0;
    float visibility = 1.0 - smoothstep(0.20, 0.50, cycles);
    return sin(6.2831853 * (dot(position, frequency) + phase)) * visibility;
}

vec3 lanternWaterRipple(bool flowing, vec3 dx, vec3 dy, vec2 ux, vec2 uy) {
    vec3 wavePos = (lanternSurface + WaterPhase.xyz) / 256.0;
    if (flowing) {
        vec3 flow = dy * ux.x - dx * uy.x;
        float determinant = ux.x * uy.y - ux.y * uy.x;
        wavePos -= flow * (sign(determinant) * WaterPhase.w * 2.0 / max(length(flow), 1e-15));
    }
    float footprint = max(length(dx), length(dy));
    float distanceToCamera = length(lanternSurface);
    // Preserve the original two near-field waves. At distance, distribute their
    // energy among different directions and wavelengths instead of coherent stripes.
    float distant = smoothstep(14.0, 36.0, distanceToCamera);
    float wave = lanternWaterWave(wavePos.xz, vec2(25.0, 14.0), -WaterPhase.w * 96.0, dx.xz, dy.xz);
    float detail = lanternWaterWave(wavePos.xz, vec2(-58.0, 74.0), WaterPhase.w * 61.0, dx.xz, dy.xz);
    wave *= 1.0 - smoothstep(0.45, 2.7, footprint);
    detail *= 1.0 - smoothstep(0.15, 0.85, footprint);
    vec3 original = wave * vec3(0.048, 0.0, 0.027) + detail * vec3(-0.020, 0.0, 0.026);
    if (distant == 0.0) return original;
    float rotated = lanternWaterWave(wavePos.xz, vec2(-23.0, 37.0), WaterPhase.w * 79.0 + 0.37, dx.xz, dy.xz);
    float crossing = lanternWaterWave(wavePos.xz, vec2(43.0, -11.0), -WaterPhase.w * 113.0 + 0.19, dx.xz, dy.xz);
    float fine = lanternWaterWave(wavePos.xz, vec2(91.0, -35.0), WaterPhase.w * 137.0 + 0.73, dx.xz, dy.xz);
    vec3 spectrum = original * 0.40
        + rotated * vec3(-0.014, 0.0, 0.023)
        + crossing * vec3(0.018, 0.0, -0.005)
        + fine * vec3(0.010, 0.0, -0.004);
    // The unresolved waves contribute roughness rather than a coherent per-pixel slope.
    // Keep the horizon stable even at an exceptionally high render resolution.
    float resolve = (1.0 - smoothstep(0.12, 0.65, footprint))
        * (1.0 - smoothstep(30.0, 100.0, distanceToCamera));
    return mix(original, spectrum * resolve, distant);
}

vec4 lanternWater(vec4 vanilla, vec2 uv) {
    // Derivatives require uniform quad control flow. Compute them before the
    // per-fragment atlas test (and before the flowing/still branch). Helper
    // lanes outside a water face must still participate; otherwise Metal can
    // reconstruct invalid normals on the edges of distant block triangles.
    vec3 dx = dFdx(lanternSurface);
    vec3 dy = dFdy(lanternSurface);
    vec2 ux = dFdx(uv);
    vec2 uy = dFdy(uv);
    bool flowing = lanternWaterSprite(uv, WaterFlowRect);
    if (!flowing && !lanternWaterSprite(uv, WaterStillRect) && !lanternWaterSprite(uv, WaterOverlayRect)) {
        return vanilla;
    }
    vec3 eyeRay = normalize(lanternSurface);
    vec3 surfaceNormal = normalize(cross(dx, dy));
    surfaceNormal *= dot(surfaceNormal, eyeRay) > 0.0 ? -1.0 : 1.0;
    if (WaterView.x < 0.0) {
        // The underwater composite resolves the underside from the camera's water column.
        if (surfaceNormal.y < -0.65 && lanternSurface.y > 0.0) {
            if (WaterRainOrigin.z == 0.0) {
                discard;
            }
            vanilla.a *= WaterRainOrigin.z;
        }
        return vanilla;
    }
    vec3 ripple = lanternWaterRipple(flowing, dx, dy, ux, uy);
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
