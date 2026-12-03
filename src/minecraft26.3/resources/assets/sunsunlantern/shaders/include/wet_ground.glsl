#include <sunsunlantern:rain_cover.glsl>

float lanternGroundAbsorption(int material, bool blockFace) {
    if (!blockFace) {
        return material == POROUS_PARTIAL || material == POROUS ? 0.42 : 0.0;
    }
    if (material == POROUS || material == POROUS_PARTIAL) {
        return 0.42;
    }
    if (material == OPAQUE) {
        return 0.20;
    }
    return material == LOW_ABSORPTION || material == LEAVES ? 0.055 : 0.0;
}

vec3 lanternWetGround(vec3 terrain, vec3 viewRay, vec3 normal, float absorption, float wet, mat3 palette) {
    vec3 ground = terrain * (1.0 - absorption * wet);
    if (normal.y < 0.5) {
        return ground;
    }
    vec3 ray = reflect(viewRay, normal);
    float roughness = mix(0.18, 0.44, smoothstep(0.055, 0.42, absorption));
    float cosine = clamp(ray.y, 0.0, 1.0);
    float grazing = 1.0 - cosine;
    float fresnel = mix(0.012, mix(0.17, 0.07, roughness * 2.0), grazing * grazing * grazing);
    vec3 horizon = lanternHorizon(ray.x, max(length(ray.xz), 0.001), palette);
    vec3 sky = lanternSky(mix(cosine, 0.35, roughness), horizon, palette);
    return mix(ground, sky, wet * fresnel * AtmosphereSun.w);
}
