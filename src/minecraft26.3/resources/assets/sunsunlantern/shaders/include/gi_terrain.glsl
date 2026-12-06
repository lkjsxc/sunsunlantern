layout(location = 5) in vec3 lanternGiPosition;
layout(location = 6) in vec2 lanternBlockSky;
layout(location = 7) in vec3 lanternMaterialTint;

layout(std140) uniform LanternGi {
    vec4 GiCameraInDomain;
    ivec4 GiOptions; // domain size, inspection layer, atlas origin, camera skylight flag
    vec4 GiPrimary;
    vec4 GiBeam;
    vec4 GiSkyLight;
};
uniform sampler2D LanternRadiance;
uniform sampler2D LanternRadianceValid;

#include <sunsunlantern:coarse_diffuse.glsl>

ivec3 lanternGiSlot(ivec3 cell, int size) {
    ivec3 origin = ivec3(GiOptions.z, GiOptions.z >> 5, GiOptions.z >> 10);
    return (origin + cell) & (size - 1);
}

bool lanternGiContains(ivec3 cell, int size) {
    return all(greaterThanEqual(cell, ivec3(0))) && all(lessThan(cell, ivec3(size)));
}

vec4 lanternGiNeighbor(ivec3 cell, int face, int size, float visibility) {
    if (!lanternGiContains(cell, size)) return vec4(0.0);
    ivec3 slot = lanternGiSlot(cell, size);
    int row = slot.y * size + slot.z;
    if (texelFetch(LanternRadianceValid, ivec2(slot.x, row), 0).r != 1.0) return vec4(0.0);
    vec4 incident = texelFetch(LanternRadiance, ivec2(5 * (6 * slot.x + face), row), 0);
    if (incident.a != visibility || all(equal(incident.rgb, vec3(0.0)))) return vec4(0.0);
    return vec4(incident.rgb, 1.0);
}

vec3 lanternGiInterpolate(vec4 incident, vec3 world, vec3 axis, ivec3 cell, int face, int size) {
    // Keep the directional beam unfiltered. Shaded faces can borrow only from
    // published faces with the same orientation and sky visibility.
    if (incident.a >= 3.0 || all(equal(incident.rgb, vec3(0.0)))) return incident.rgb;
    ivec3 u = axis.x > 0.5 ? ivec3(0, 1, 0) : ivec3(1, 0, 0);
    ivec3 v = axis.z > 0.5 ? ivec3(0, 1, 0) : ivec3(0, 0, 1);
    vec3 center = world - vec3(cell) - 0.5;
    vec2 delta = vec2(dot(center, vec3(u)), dot(center, vec3(v)));
    u *= delta.x < 0.0 ? -1 : 1;
    v *= delta.y < 0.0 ? -1 : 1;
    vec2 w = abs(delta);
    vec4 sideU = lanternGiNeighbor(cell + u, face, size, incident.a);
    vec4 sideV = lanternGiNeighbor(cell + v, face, size, incident.a);
    vec3 left = mix(incident.rgb, sideV.rgb, w.y * sideV.a);
    vec3 right = mix(incident.rgb, sideU.rgb, sideU.a);
    if (sideU.a * sideV.a > 0.0) {
        vec4 diagonal = lanternGiNeighbor(cell + u + v, face, size, incident.a);
        right = mix(right, diagonal.rgb, w.y * diagonal.a);
    } else if (sideU.a == 0.0) {
        right = left;
    }
    return mix(left, right, w.x);
}

vec3 lanternDiffuse(vec3 albedo, out float coverage, out vec3 normal) {
    coverage = 0.0;
    vec3 world = GiCameraInDomain.xyz + lanternGiPosition;
    normal = normalize(cross(dFdx(lanternGiPosition), dFdy(lanternGiPosition)));
    if (dot(normal, lanternGiPosition) > 0.0) normal = -normal;
    vec3 axis = abs(normal);
    int face = axis.y > 0.99 ? int(normal.y > 0.0) : axis.z > 0.99 ? 2 + int(normal.z > 0.0)
        : axis.x > 0.99 ? 4 + int(normal.x > 0.0) : -1;
    bool fullFace = face >= 0 && dot(axis, abs(world - round(world))) <= 0.025;
    bool crossed = face < 0 && axis.y < 0.05;
    if (!fullFace && !crossed && normal.y < 0.99) return vec3(0.0);

    int size = GiOptions.x;
    ivec3 cell = fullFace ? ivec3(floor(world - 0.025 * normal)) : ivec3(floor(world));
    if (!fullFace) {
        // Inset tops use their own upward receiver. A crossed quad uses the
        // ground it stands on, including the upper half of a two-block model.
        face = 1;
        if (crossed) cell.y--;
    }
    ivec2 texel;
    vec4 incident;
    for (int depth = 0; depth < 2; depth++) {
        if (!lanternGiContains(cell, size)) return vec3(0.0);
        ivec3 slot = lanternGiSlot(cell, size);
        int row = slot.y * size + slot.z;
        float validity = texelFetch(LanternRadianceValid, ivec2(slot.x, row), 0).r;
        if (validity > 0.0 && validity < 1.0) {
            // An edit can leave a brightly lit mesh until its light update arrives.
            coverage = 1.0;
            return vec3(0.0);
        }
        texel = ivec2(5 * (6 * slot.x + face), row);
        incident = validity == 1.0 ? texelFetch(LanternRadiance, texel, 0) : vec4(0.0);
        if (incident.a >= 1.0) break;
        if (!crossed || depth == 1) return vec3(0.0);
        cell.y--;
    }
    if (!fullFace) {
        normal = vec3(0.0, 1.0, 0.0);
        axis = normal;
    }
    if (GiOptions.y == 7) {
        // Keep mask air black, and use orientation and distance to expose overlapping blockers.
        vec3 facing = 0.35 + 0.35 * axis + 0.10 * normal;
        return float(incident.a >= 1.0) * facing * (1.0 - smoothstep(0.0, float(size), length(lanternGiPosition)));
    }
    vec3 emitted = texelFetch(LanternRadiance, texel + ivec2(4, 0), 0).rgb;
    vec3 reflectance = giToLinear(albedo);
    if (GiOptions.y == 1) return giToDisplay(reflectance * texelFetch(LanternRadiance, texel + ivec2(1, 0), 0).rgb + emitted);
    if (GiOptions.y == 2) return giToDisplay(texelFetch(LanternRadiance, texel + ivec2(1, 0), 0).rgb);
    if (GiOptions.y == 3) return giToDisplay(texelFetch(LanternRadiance, texel + ivec2(2, 0), 0).rgb);
    if (GiOptions.y == 4) return giToDisplay(texelFetch(LanternRadiance, texel + ivec2(3, 0), 0).rgb);
    if (GiOptions.y == 5) return vec3(incident.a - (incident.a >= 3.0 ? 3.0 : 1.0));

    vec3 edge = min(world, float(size) - world);
    coverage = smoothstep(0.0, LANTERN_EDGE_BLOCKS, min(edge.x, min(edge.y, edge.z)));
    // A snapped cache can move even when the receiver remains on the same face.
    // Taper in camera space as well, so losing the far side of a tile during
    // traversal does not switch a fully weighted receiver straight to mesh light.
    vec3 distanceToEye = abs(lanternGiPosition);
    float radius = max(distanceToEye.x, max(distanceToEye.y, distanceToEye.z));
    coverage *= 1.0 - smoothstep(float(size) * LANTERN_FULL_RADIUS, float(size) * LANTERN_FAR_RADIUS, radius);
    return reflectance * lanternGiInterpolate(incident, world, axis, cell, face, size) + emitted;
}
