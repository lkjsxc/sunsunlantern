vec3 lanternRainHash(vec3 key) {
    vec3 hash = fract(key * vec3(0.1031, 0.1030, 0.0973));
    hash += dot(hash, hash.yxz + 33.33);
    return fract((hash.xxy + hash.yzz) * hash.zyx);
}

// Return the horizontal normal perturbation and the crest envelope.
vec3 lanternRainRing(vec2 position, float phaseTime, float thunder, float footprint, out vec2 dropOffset) {
    const float CELLS = 512.0;
    const float CYCLES = 160.0;
    const float SCALE = CELLS / 256.0;
    vec2 grid = position * SCALE;
    vec2 cell = mod(floor(grid), CELLS);
    float phase = phaseTime * CYCLES + lanternRainHash(vec3(cell, 0.0)).z;
    vec3 seed = lanternRainHash(vec3(cell, mod(floor(phase), CYCLES)));
    float density = mix(0.58, 1.0, thunder);
    float age = fract(phase);
    dropOffset = vec2(0.0);
    if (age >= 0.68 || seed.z >= density) {
        return vec3(0.0);
    }
    vec2 delta = fract(grid) - mix(vec2(0.37), vec2(0.63), seed.xy);
    float radius = length(delta);
    float front = mix(0.035, 0.302, age / 0.68);
    float width = 0.026 + 0.4 * footprint * SCALE;
    float offset = (radius - front) / width;
    // The ring dies inside its cell. Callers check cover at the drop center.
    float crest = (1.0 - smoothstep(0.15, 1.0, abs(offset)))
        * smoothstep(0.0, 0.055, age) * (1.0 - smoothstep(0.34, 0.68, age))
        * (1.0 - smoothstep(0.31, 0.365, radius));
    dropOffset = delta / SCALE;
    return vec3(delta / max(radius, 0.001) * (crest * offset * 0.32), crest);
}
