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

#include <sunsunlantern:water_optics.glsl>

vec3 lanternWaterRipple(bool flowing, vec3 dx, vec3 dy, vec2 ux, vec2 uy) {
    vec3 wavePos = (lanternSurface + WaterPhase.xyz) / 256.0;
    if (flowing) {
        vec3 flow = dy * ux.x - dx * uy.x;
        float determinant = ux.x * uy.y - ux.y * uy.x;
        wavePos -= flow * (sign(determinant) * WaterPhase.w * 2.0 / max(length(flow), 1e-15));
    }
    return lanternWaterSpectrum(lanternSurface, wavePos, WaterPhase.w, dx, dy);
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
        // The underwater composite resolves the water-to-air underside near the camera's
        // surface height; keep submerged water faces against glass and underwater pockets.
        if (surfaceNormal.y < -0.65 && lanternSurface.y > max(0.0, WaterRainOrigin.w - 0.55)) {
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
    float masking = lanternWaterSlopeMasking(clamp(-dot(eyeRay, surfaceNormal), 0.0, 1.0));
    vec3 normal = normalize(surfaceNormal + ripple * (surface * masking) + vec3(rainRing.x, 0.0, rainRing.y));
    float facing = clamp(-dot(eyeRay, normal), 0.0, 1.0);
    float grazing = lanternWaterGrazing(facing, shallow);
    float fresnel = lanternWaterFresnel(grazing, shallow, surface);
    vec3 transmission = lanternWaterTransmission(path, shallow);
    float alpha = 1.0 - (1.0 - fresnel) * transmission.r;
#ifdef OIT_ALPHA_ONLY
    return vec4(vanilla.rgb, alpha);
#else
    vec3 reflectionRay = reflect(eyeRay, normal);
    float day = AtmosphereSun.w;
    vec3 horizon;
    vec3 reflected = lanternWaterSkyReflection(reflectionRay, wet, horizon);
    float terrain = smoothstep(0.036, 0.15, grazing * surface);
    if (WaterView.x > 0.5 && terrain > 0.0) {
        // Fine waves scatter the sky lighting. Trace against a calmer normal to keep terrain silhouettes coherent.
        vec3 traceNormal = normalize(surfaceNormal + ripple * (0.43 * surface));
        vec4 hit = lanternSceneReflection(lanternSurface, reflect(eyeRay, traceNormal),
            WaterWorldToClip, AtmosphereClipToWorld, LanternOpaqueDepth, LanternOpaqueColor);
        reflected = mix(reflected, hit.rgb, hit.a * terrain * (0.92 - 0.30 * wet));
    }
    float glint = lanternWaterGlint(reflectionRay, shallow, surface);
    vec3 volume = lanternWaterVolume(transmission, shallow);
    if (sceneDepth > 0.0) {
        // The blend already transmits the red fraction of the destination in every channel.
        // Supply the remaining green and blue from the opaque bed before transparency.
        volume += texelFetch(LanternOpaqueColor, pixel, 0).rgb * (transmission - transmission.r);
    }
    float distanceToCamera = length(lanternSurface);
    float haze = lanternHaze(lanternSurface, distanceToCamera);
    vec3 body = mix(volume * (1.0 - fresnel), horizon * (alpha - fresnel), haze);
    vec3 color = (reflected * fresnel + body) / alpha;
    color += lanternPrimaryTint() * glint * (1.0 - color) / alpha;
    // Rain crests catch the bright overcast sky even where the water's Fresnel contribution is small.
    color += vec3(0.13, 0.17, 0.19) * rainRing.z * mix(0.2, 1.0, day) * (1.0 - color) / alpha;
    return vec4(color, alpha);
#endif
}
