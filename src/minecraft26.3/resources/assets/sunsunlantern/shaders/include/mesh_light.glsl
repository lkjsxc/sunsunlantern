#ifndef LANTERN_MESH_LIGHT
#define LANTERN_MESH_LIGHT
#include <sunsunlantern:coarse_diffuse.glsl>
#ifndef LANTERN_GI_ENTITY
#include <sunsunlantern:far_shadow.glsl>
#endif

// A mesh supplies native display colour (including its block light) and a sky
// coordinate. Only the latter estimates incident light. Keep the estimate linear
// until the provider has applied any texture, then replace part of native RGB.
struct LanternMeshLight {
    vec3 radiance;
    float weight;
};

LanternMeshLight lanternMeshLight(vec3 albedo, vec3 normal, vec2 blockSky, vec3 position) {
    // Entities bind no height field and keep stock daytime lighting and overlays.
#ifdef LANTERN_GI_ENTITY
    float day = 0.0;
#else
    float day = CoarseMesh.w;
#endif
    float weight = max(CoarseMesh.x, day) * (1.0 - smoothstep(0.0, 4.0 / 15.0, blockSky.x));
    if (weight <= 0.0) return LanternMeshLight(vec3(0.0), 0.0);

    float sky = clamp(blockSky.y, 0.0, 1.0);
    float openSky = smoothstep(13.0 / 15.0, 1.0, sky);
    float moon = max(0.0, CoarsePrimary.y) * smoothstep(0.5, 0.8, CoarsePrimary.y) * max(0.0, normal.y);
    float sun = max(0.0, dot(normal, CoarsePrimary.xyz));
    float beam = CoarsePrimary.w * mix(moon, sun, day) * openSky;
#ifndef LANTERN_GI_ENTITY
    if (beam > 0.0) {
        float visibility = lanternFarSunlit(position + CoarseFraction.xyz, normal);
        beam *= visibility;
#ifdef LANTERN_GI_TERRAIN
        // A missing receiver has no solved blocker. Exchange the height estimate for the
        // same current-disc trace as a solved face, with the same atlas and distance fade.
        if (day > 0.0) {
            beam += lanternLiveBeam(normal, normal, sun * visibility, vec3(0.0), vec3(1.0, 1.0, 0.0),
                vec2(0.0, 1.0), vec3(CoarsePrimary.w * day * openSky)).x;
        }
#endif
    }
#endif
    vec3 reflectance = giToLinear(albedo);
    float facing = 0.625 + 0.375 * normal.y;
    vec3 ambient = reflectance * CoarseSkyLight.rgb * (CoarseSkyLight.w * sky * sky * facing);
    return LanternMeshLight(ambient + reflectance * CoarseBeam.rgb * beam, weight);
}

vec3 lanternMeshDisplay(vec3 nativeColor, LanternMeshLight light, float gain) {
    if (light.weight <= 0.0) return nativeColor;
    return mix(nativeColor, lanternDisplay(light.radiance, gain), light.weight);
}

#ifdef LANTERN_GI_TERRAIN
// The near field has its own coverage (collar, camera and history). A new
// tile replaces only the missing part, preserving the near endpoint at both
// ends. Once present, mix the two solved radiances before mapping as usual.
vec3 lanternReceiverDisplay(vec3 albedo, vec3 normal, vec3 nativeColor, vec3 gi, LanternReceiver nearField) {
    if (nearField.state == LANTERN_REVOKED) return vec3(0.0);
    if (nearField.shown >= 1.0) return lanternDisplay(gi, GiBeam.w);
    LanternReceiver tile;
    vec3 coarse = lanternCoarseValue(albedo, normal, lanternGiPosition, 0, tile);
    vec3 radiance = mix(coarse, gi, nearField.shown);
    if (tile.shown >= 1.0) return lanternDisplay(radiance, GiBeam.w);
#ifndef LANTERN_GI_ENTITY
    if (!any(greaterThan(lanternBlockSky, vec2(0.0)))) nativeColor = vec3(0.0);
#endif
    LanternMeshLight light = lanternMeshLight(albedo, normal, lanternBlockSky, lanternGiPosition);
    vec3 mesh = lanternMeshDisplay(nativeColor, light, GiBeam.w);
    vec3 before = mix(mesh, lanternDisplay(gi, GiBeam.w), nearField.shown);
    if (tile.state != LANTERN_SOLVED) return before;
    return mix(before, lanternDisplay(radiance, GiBeam.w), tile.shown);
}
#endif
#endif
