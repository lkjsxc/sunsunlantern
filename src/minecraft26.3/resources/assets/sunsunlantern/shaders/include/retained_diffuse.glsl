layout(std140) uniform LanternRetained {
    ivec4 RetainedCamera; // world block and visibility generation, zero when unsupported
    vec4 RetainedCameraFraction;
    ivec4 RetainedSource;
};
uniform isampler2D LanternRetainedTags;
uniform sampler2D LanternRetainedLight;

vec3 lanternRetainedDiffuse(vec3 coarse, vec3 albedo, vec3 relative, vec3 normal) {
    vec3 axis = abs(normal);
    int face = axis.y > 0.99 ? int(normal.y > 0.0) : axis.z > 0.99 ? 2 + int(normal.z > 0.0)
        : axis.x > 0.99 ? 4 + int(normal.x > 0.0) : -1;
    if (RetainedCamera.w == 0 || face < 0) return coarse;
    vec3 distance = abs(relative);
    float radius = max(distance.x, max(distance.y, distance.z));
    if (radius >= 96.0) return coarse;
    vec3 grid = RetainedCameraFraction.xyz + relative;
    if (dot(axis, abs(grid - round(grid))) > 0.025) return coarse;

    ivec3 world = RetainedCamera.xyz + ivec3(floor(grid - 0.025 * normal));
    ivec3 slot = world & ivec3(63, 31, 63);
    int row = slot.y * 64 + slot.z;
    ivec4 tag = texelFetch(LanternRetainedTags, ivec2(slot.x >> 3, row), 0);
    if ((tag.x >> 8) != (world.x >> 3) || tag.y != ((world.y & 65535) | (RetainedCamera.w << 16))
        || tag.z != world.z || (tag.x & (1 << (slot.x & 7))) == 0) return coarse;

    // Older source estimates taper out as the worker advances. Geometry edits
    // revoke the tags immediately. Distant receivers take one exact face sample.
    uint age = uint(RetainedSource.x) - uint(tag.w);
    if (age >= 8u) return coarse;
    ivec2 texel = ivec2(2 * (6 * slot.x + face), row);
    vec4 incident = texelFetch(LanternRetainedLight, texel, 0);
    if (incident.a < 1.0) return coarse;
    vec3 emitted = texelFetch(LanternRetainedLight, texel + ivec2(1, 0), 0).rgb;
    float weight = (1.0 - smoothstep(64.0, 96.0, radius)) * (1.0 - smoothstep(1.0, 8.0, float(age)));
    return mix(coarse, lanternSRGBToLinear(albedo) * incident.rgb + emitted, weight);
}
