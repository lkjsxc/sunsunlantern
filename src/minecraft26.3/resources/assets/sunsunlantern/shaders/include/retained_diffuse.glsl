layout(std140) uniform LanternRetained {
    ivec4 RetainedCamera; // world block and visibility generation, zero when unsupported
    vec4 RetainedCameraFraction;
    ivec4 RetainedSource;
};
uniform isampler2D LanternRetainedTags;
uniform sampler2D LanternRetainedLight;

float lanternRetainedFace(ivec3 world, int face, out ivec2 texel, out vec3 radiance) {
    ivec3 slot = world & ivec3(63, 31, 63);
    int row = slot.y * 64 + slot.z;
    ivec4 tag = texelFetch(LanternRetainedTags, ivec2(slot.x >> 3, row), 0);
    texel = ivec2(2 * (6 * slot.x + face), row);
    radiance = vec3(0.0);
    if ((tag.x >> 8) != (world.x >> 3) || tag.y != ((world.y & 65535) | (RetainedCamera.w << 16))
        || tag.z != world.z || (tag.x & (1 << (slot.x & 7))) == 0) return 0.0;
    uint age = uint(RetainedSource.x) - uint(tag.w);
    if (age >= 8u) return 0.0;
    vec4 incident = texelFetch(LanternRetainedLight, texel, 0);
    if (incident.a < 1.0) return 0.0;
    radiance = incident.rgb;
    return 1.0 - smoothstep(1.0, 8.0, float(age));
}

float lanternRetainedConfidence(ivec3 world, int face) {
    ivec2 texel;
    vec3 radiance;
    return lanternRetainedFace(world, face, texel, radiance);
}

float lanternRetainedCoverage(ivec3 world, vec3 grid, vec3 axis, int face, float current) {
    ivec3 u = axis.x > 0.5 ? ivec3(0, 1, 0) : ivec3(1, 0, 0);
    ivec3 v = axis.z > 0.5 ? ivec3(0, 1, 0) : ivec3(0, 0, 1);
    vec3 sub = fract(grid);
    vec2 offset = vec2(dot(sub, vec3(u)), dot(sub, vec3(v)));
    // A wider fixed world grid feathers the approach to gaps. Its samples affect
    // only the blend weight. Each face still uses its own certified radiance.
    vec3 wrapped = vec3((world - 4) & 7);
    int column = int(dot(wrapped, vec3(u)));
    int row = int(dot(wrapped, vec3(v)));
    ivec3 start = world - column * u - row * v;
    vec2 broad = smoothstep(vec2(0.0), vec2(1.0), (vec2(column, row) + offset) / 8.0);
    float first = mix(lanternRetainedConfidence(start, face), lanternRetainedConfidence(start + 8 * u, face), broad.x);
    float next = mix(lanternRetainedConfidence(start + 8 * v, face), lanternRetainedConfidence(start + 8 * (u + v), face), broad.x);
    float neighborhood = mix(first, next, broad.y);
    if (neighborhood == 0.0) return 0.0;

    // In each quadrant use the center, the two shared edge midpoints and the
    // shared corner. A missing face makes its edges meet mesh lighting. Both
    // sides of a covered edge read the same midpoint and corner support.
    ivec3 sideU = offset.x < 0.5 ? -u : u;
    ivec3 sideV = offset.y < 0.5 ? -v : v;
    float edgeU = min(current, lanternRetainedConfidence(world + sideU, face));
    float edgeV = min(current, lanternRetainedConfidence(world + sideV, face));
    float corner = min(edgeU, edgeV);
    if (corner > 0.0) corner = min(corner, lanternRetainedConfidence(world + sideU + sideV, face));
    vec2 fine = smoothstep(vec2(0.0), vec2(1.0), abs(2.0 * offset - 1.0));
    float boundary = mix(mix(current, edgeU, fine.x), mix(edgeV, corner, fine.x), fine.y);
    return boundary * neighborhood;
}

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
    ivec2 texel;
    vec3 incident;
    float confidence = lanternRetainedFace(world, face, texel, incident);
    if (confidence == 0.0) return coarse;
    float coverage = lanternRetainedCoverage(world, grid, axis, face, confidence);
    if (coverage == 0.0) return coarse;
    vec3 emitted = texelFetch(LanternRetainedLight, texel + ivec2(1, 0), 0).rgb;
    float weight = coverage * (1.0 - smoothstep(64.0, 96.0, radius));
    return mix(coarse, lanternSRGBToLinear(albedo) * incident + emitted, weight);
}
