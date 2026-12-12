#ifndef LANTERN_FAR_SHADOW
#define LANTERN_FAR_SHADOW
#include <sunsunlantern:coarse_diffuse.glsl>

// Sun shadows for Distant Horizons terrain that shows no tile. Each texture holds, over a square of
// merged cells around the camera, the height under which a cell is shaded by other terrain, in
// sixteenths of a block above the world's floor (zero: nothing shades it). The second is the square
// shown before, while the first fades in.
layout(std140) uniform LanternDistantMaterial {
    vec4 DistantShade0;
    vec4 DistantShade1;
    ivec4 FarShadowWindow0; // corner cell x and z, a cell's side as a power of two, cells a side or zero
    ivec4 FarShadowWindow1;
    vec4 FarShadowState; // share of the first square shown; edge widths of both in blocks; the world's floor
};
uniform sampler2D LanternFarShadow0;
uniform sampler2D LanternFarShadow1;

float lanternFarShadowHeight(sampler2D field, ivec2 at) {
    vec2 packed = texelFetch(field, at, 0).rg * 255.0;
    return (packed.r * 256.0 + packed.g) / 16.0;
}

// The share of the beam that reaches a point; local is camera relative in blocks.
float lanternFarSunlitIn(sampler2D field, ivec4 window, float band, vec3 local, vec3 normal) {
    if (window.w == 0) return 1.0;
    float cell = float(1 << window.z);
    // Cell centres hold the heights. A side face is asked for the cell it looks out over.
    vec2 at = (vec2(CoarseCamera.xz - (window.xy << window.z)) + local.xz + 0.5 * cell * normal.xz) / cell - 0.5;
    ivec2 base = ivec2(floor(at));
    if (any(lessThan(base, ivec2(0))) || any(greaterThanEqual(base, ivec2(window.w - 1)))) return 1.0;
    vec2 f = at - vec2(base);
    float height = mix(
        mix(lanternFarShadowHeight(field, base), lanternFarShadowHeight(field, base + ivec2(1, 0)), f.x),
        mix(lanternFarShadowHeight(field, base + ivec2(0, 1)), lanternFarShadowHeight(field, base + ivec2(1, 1)), f.x), f.y);
    // A cell's top is the highest of its blocks: lower ground inside a cell is not in its neighbour's shade
    // for that alone, so the point is lifted by most of a cell.
    float y = float(CoarseCamera.y) + local.y - FarShadowState.w + 0.75 * cell;
    return clamp((y - height) / band + 0.5, 0.0, 1.0);
}

float lanternFarSunlit(vec3 local, vec3 normal) {
    float now = lanternFarSunlitIn(LanternFarShadow0, FarShadowWindow0, FarShadowState.y, local, normal);
    if (FarShadowState.x >= 1.0) return now;
    return mix(lanternFarSunlitIn(LanternFarShadow1, FarShadowWindow1, FarShadowState.z, local, normal), now, FarShadowState.x);
}

// The share of the day's beam that reaches a mesh face: none on a face turned from the Sun or closed to the sky.
float lanternMeshFarSunShare(vec3 normal, float meshSky, vec3 local) {
    if (dot(normal, CoarsePrimary.xyz) <= 0.0) return 0.0;
    return smoothstep(13.0 / 15.0, 1.0, clamp(meshSky, 0.0, 1.0)) * lanternFarSunlit(local, normal);
}

// lanternMeshFar with the beam only where the Sun reaches.
vec3 lanternMeshFarShadowed(vec3 albedo, vec3 normal, float meshSky, vec3 local) {
    float sky = clamp(meshSky, 0.0, 1.0);
    float moon = max(0.0, CoarsePrimary.y) * smoothstep(0.5, 0.8, CoarsePrimary.y) * max(0.0, normal.y);
    float sun = max(0.0, dot(normal, CoarsePrimary.xyz));
    float beam = CoarsePrimary.w * mix(moon, sun, CoarseMesh.w) * smoothstep(13.0 / 15.0, 1.0, sky);
    if (beam > 0.0) beam *= lanternFarSunlit(local, normal);
    vec3 reflectance = giToLinear(albedo);
    return lanternMeshSky(reflectance, normal, sky) + reflectance * CoarseBeam.rgb * beam;
}
#endif
