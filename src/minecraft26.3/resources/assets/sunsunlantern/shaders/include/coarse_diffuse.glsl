vec3 giToLinear(vec3 s) {
    return mix(s / 12.92, pow((s + 0.055) / 1.055, vec3(2.4)), step(vec3(0.04045), s));
}

vec3 giToDisplay(vec3 linear) {
    return mix(12.92 * linear, 1.055 * pow(linear, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), linear));
}

// Same primary irradiance as VoxelTransport.direct. The coarse mesh supplies sky
// and block light. No visibility query is available outside the local capture.
vec3 lanternCoarseDiffuse(vec3 albedo, vec3 litColor, vec3 normal, vec2 blockSky,
                         vec4 primary, vec3 beam, vec4 skyLight) {
    float sky = clamp(blockSky.y, 0.0, 1.0);
    float solar = max(dot(normal, primary.xyz), 0.0) * primary.w * sky;
    vec3 irradiance = beam * solar + skyLight.rgb * (skyLight.w * sky);
    // Coarse geometry cannot certify an emitter's occlusion or material.
    // Retain native emitter lighting using the measured block-light channel.
    return mix(giToDisplay(giToLinear(albedo) * irradiance), litColor, clamp(blockSky.x, 0.0, 1.0));
}
