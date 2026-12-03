#include <sunsunlantern:rain_cover.glsl>

float lanternColumnExposure(vec2 column, float blockY) {
    vec2 heights = lanternCoverHeights(column);
    return 0.5 * (step(heights.r, blockY) + step(heights.g, blockY));
}

float lanternGroundExposure(vec2 column, float blockY) {
    // Filter the exposure after comparing heights, so a high roof has the same edge width as a low one.
    vec2 center = column - 0.5;
    vec2 base = floor(center);
    vec2 blend = smoothstep(vec2(0), vec2(1), fract(center));
    float low = mix(lanternColumnExposure(base, blockY),
                    lanternColumnExposure(base + vec2(1, 0), blockY), blend.x);
    float high = mix(lanternColumnExposure(base + vec2(0, 1), blockY),
                     lanternColumnExposure(base + vec2(1, 1), blockY), blend.x);
    return mix(low, high, blend.y);
}

float lanternGroundAbsorption(int material, bool blockFace, bool insetTop) {
    if (material == PLANT) {
        return 0.18;
    }
    if (insetTop && (material == POROUS_PARTIAL || material == POROUS)) {
        return 0.42;
    }
    if (!blockFace) {
        return 0.0;
    }
    if (material == POROUS || material == POROUS_PARTIAL) {
        return 0.42;
    }
    if (material == OPAQUE) {
        return 0.20;
    }
    if (material == VEGETATED_SOLID) {
        return 0.18;
    }
    return material == LOW_ABSORPTION || material == LEAVES ? 0.055 : 0.0;
}

vec3 lanternWetGround(vec3 terrain, vec3 viewRay, vec3 normal, int material, float absorption, float wet, mat3 palette) {
    vec3 ground = terrain * (1.0 - absorption * wet);
    if (normal.y < 0.5) {
        return ground;
    }
    vec3 ray = reflect(viewRay, normal);
    bool glossy = material == OPAQUE || material == LOW_ABSORPTION;
    float roughness = glossy ? 0.28 : 0.48;
    float cosine = clamp(ray.y, 0.0, 1.0);
    float grazing = 1.0 - cosine;
    float fresnel = mix(0.012, glossy ? 0.53 : 0.085, grazing * grazing * grazing);
    vec3 horizon = lanternHorizon(ray.x, max(length(ray.xz), 0.001), palette);
    vec3 sky = lanternSky(mix(cosine, 0.35, roughness), horizon, palette);
    return mix(ground, sky, wet * fresnel * AtmosphereSun.w);
}
