vec3 giToLinear(vec3 s) {
    return mix(s / 12.92, pow((s + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), s));
}

vec3 giToDisplay(vec3 linear) {
    return mix(12.92 * linear, 1.055 * pow(linear, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), linear));
}

// Same primary irradiance as VoxelTransport.direct. The coarse mesh supplies sky
// and block light. No visibility query is available outside the local capture.
vec3 lanternCoarseDiffuse(vec3 albedo, vec3 litColor, vec3 normal, vec2 blockSky, vec3 sun) {
    float sky = clamp(blockSky.y, 0.0, 1.0);
    float solar = max(dot(normal.xy, sun.xy), 0.0) * sun.z * sky;
    vec3 irradiance = vec3(1.0, 0.96, 0.87) * solar
        + vec3(0.65, 0.81, 1.0) * (0.11 * sun.z * sky);
    // At night the native lightmap also carries moonlight. Preserve native
    // emitter light in proportion to the measured block-light channel.
    float nativeWeight = max(1.0 - sun.z, blockSky.x);
    return mix(giToDisplay(giToLinear(albedo) * irradiance), litColor, nativeWeight);
}
