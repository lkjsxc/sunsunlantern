layout(location = 5) in vec3 lanternGiPosition;
layout(location = 6) in vec2 lanternBlockSky;
layout(location = 7) in vec3 lanternMaterialTint;

layout(std140) uniform LanternGi {
    vec4 GiCameraInDomain;
    ivec4 GiOptions;
    vec4 GiPrimary;
    vec4 GiBeam;
    vec4 GiSkyLight;
};
uniform sampler2D LanternRadiance;
uniform sampler2D LanternRadianceValid;

#include <sunsunlantern:coarse_diffuse.glsl>

vec3 lanternDiffuse(vec3 albedo, out float coverage, out vec3 normal) {
    coverage = 0.0;
    vec3 world = GiCameraInDomain.xyz + lanternGiPosition;
    normal = normalize(cross(dFdx(lanternGiPosition), dFdy(lanternGiPosition)));
    if (dot(normal, lanternGiPosition) > 0.0) normal = -normal;
    vec3 axis = abs(normal);
    int face = axis.y > 0.99 ? int(normal.y > 0.0) : axis.z > 0.99 ? 2 + int(normal.z > 0.0)
        : axis.x > 0.99 ? 4 + int(normal.x > 0.0) : -1;
    if (face < 0 || dot(axis, abs(world - round(world))) > 0.025) return vec3(0.0);

    int size = GiOptions.x;
    ivec3 cell = ivec3(floor(world - 0.025 * normal));
    if (any(lessThan(cell, ivec3(0))) || any(greaterThanEqual(cell, ivec3(size)))) return vec3(0.0);
    ivec3 origin = ivec3(GiOptions.z, GiOptions.z >> 5, GiOptions.z >> 10);
    ivec3 slot = (origin + cell) & (size - 1);
    int row = slot.y * size + slot.z;
    float validity = texelFetch(LanternRadianceValid, ivec2(slot.x, row), 0).r;
    if (validity < 1.0) {
        // A recent edit can leave a brightly lit mesh until its light update arrives.
        coverage = validity > 0.0 ? 1.0 : 0.0;
        return vec3(0.0);
    }
    ivec2 texel = ivec2(5 * (6 * slot.x + face), row);
    vec4 direct = texelFetch(LanternRadiance, texel + ivec2(1, 0), 0);
    if (GiOptions.y == 7) {
        // Keep mask air black, and use orientation and distance to expose overlapping blockers.
        vec3 facing = 0.35 + 0.35 * axis + 0.10 * normal;
        return direct.a * facing * (1.0 - smoothstep(0.0, float(size), length(lanternGiPosition)));
    }
    if (direct.a == 0.0) return vec3(0.0);

    vec3 first = texelFetch(LanternRadiance, texel + ivec2(2, 0), 0).rgb;
    vec3 higher = texelFetch(LanternRadiance, texel + ivec2(3, 0), 0).rgb;
    vec3 emitted = texelFetch(LanternRadiance, texel + ivec2(4, 0), 0).rgb;
    if (GiOptions.y == 1) return giToDisplay(texelFetch(LanternRadiance, texel, 0).rgb + emitted);
    if (GiOptions.y == 2) return giToDisplay(direct.rgb);
    if (GiOptions.y == 3) return giToDisplay(first);
    if (GiOptions.y == 4) return giToDisplay(higher);
    if (GiOptions.y == 5) return vec3(texelFetch(LanternRadiance, texel, 0).a);

    vec3 edge = min(world, float(size) - world);
    coverage = smoothstep(0.0, LANTERN_EDGE_BLOCKS, min(edge.x, min(edge.y, edge.z)));
    // A snapped cache can move even when the receiver remains on the same face.
    // Taper in camera space as well, so losing the far side of a tile during
    // traversal does not switch a fully weighted receiver straight to mesh light.
    vec3 distanceToEye = abs(lanternGiPosition);
    float radius = max(distanceToEye.x, max(distanceToEye.y, distanceToEye.z));
    coverage *= 1.0 - smoothstep(float(size) * LANTERN_FULL_RADIUS, float(size) * LANTERN_FAR_RADIUS, radius);
    return giToLinear(albedo) * (direct.rgb + first + higher) + emitted;
}
