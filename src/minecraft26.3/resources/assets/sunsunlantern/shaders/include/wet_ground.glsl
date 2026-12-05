#include <sunsunlantern:rain_cover.glsl>
#include <sunsunlantern:rain_rings.glsl>
#ifdef LANTERN_PUDDLE_REFLECTIONS
#include <sunsunlantern:scene_depth.glsl>
#include <sunsunlantern:scene_reflection.glsl>
#endif

float lanternColumnExposure(vec2 column, float blockY) {
    vec2 heights = lanternCoverHeights(column);
    return 0.5 * (step(heights.r, blockY) + step(heights.g, blockY));
}

vec2 lanternGroundExposure(vec2 column, float blockY) {
    // Return the filtered value for wet soil and the exact column value for standing water.
    vec2 center = column - 0.5;
    vec2 base = floor(center);
    vec2 fraction = fract(center);
    vec2 blend = smoothstep(vec2(0), vec2(1), fraction);
    vec2 corner = step(vec2(0.5), fraction);
    vec2 low = vec2(lanternColumnExposure(base, blockY),
        lanternColumnExposure(base + vec2(1, 0), blockY));
    vec2 high = vec2(lanternColumnExposure(base + vec2(0, 1), blockY),
        lanternColumnExposure(base + vec2(1, 1), blockY));
    vec2 weight = vec2(blend.x, corner.x);
    return mix(mix(low.xx, low.yy, weight), mix(high.xx, high.yy, weight), vec2(blend.y, corner.y));
}

float lanternGroundAbsorption(int material, bool blockFace, bool insetTop) {
    if (material == PLANT) {
        return 0.18;
    }
    if (insetTop && (material == POROUS_PARTIAL || material == PUDDLE_EARTH)) {
        return 0.42;
    }
    if (!blockFace) {
        return 0.0;
    }
    if (material == POROUS || material == POROUS_PARTIAL || material == PUDDLE_EARTH) {
        return 0.42;
    }
    if (material == OPAQUE || material == PUDDLE_STONE || material == PUDDLE_BRICK) {
        return 0.20;
    }
    if (material == VEGETATED_SOLID) {
        return 0.18;
    }
    return material == LOW_ABSORPTION || material == LEAVES ? 0.055 : 0.0;
}

float lanternPuddleNoise(vec2 surface, int blockY, int cellSize) {
    // Add only the origin's remainder in float so far-away faces keep sub-block precision.
    ivec2 originCell = VolumeOrigin.xz / cellSize;
    vec2 lattice = (surface + vec2(VolumeOrigin.xz - originCell * cellSize)) / float(cellSize);
    ivec2 base = originCell + ivec2(floor(lattice));
    vec2 weight = smoothstep(vec2(0), vec2(1), fract(lattice));
    int seed = blockY * 11 + cellSize;
    float low = mix(unitHash(ivec3(base, seed)), unitHash(ivec3(base + ivec2(1, 0), seed)), weight.x);
    float high = mix(unitHash(ivec3(base + ivec2(0, 1), seed)),
        unitHash(ivec3(base + ivec2(1, 1), seed)), weight.x);
    return mix(low, high, weight.y);
}

float lanternPuddleThreshold(int material) {
    if (material == PUDDLE_EARTH || material == POROUS_PARTIAL) {
        return 0.62;
    }
    if (material == PUDDLE_STONE) {
        return 0.66;
    }
    return material == PUDDLE_BRICK ? 0.70 : 1.0;
}

vec3 lanternPuddle(vec3 wetGround, vec3 ground, vec3 fromCamera, vec3 viewRay, vec3 surface,
                   vec2 column, float blockY, float cover, float fade, float footprint, float threshold, bool muddy, vec3 localLight) {
    float film = fade * smoothstep(0.0, 0.19, WetGround.z);
    // Wetness raises the water line from the deepest parts of the depressions.
    float waterline = threshold + 0.34 * (1.0 - cover) + 0.22 * (1.0 - sqrt(WetGround.z));
    float coarse = lanternPuddleNoise(surface.xz, int(blockY), 3);
    // The fine octave cannot bring a point this far below the water line into the wet rim.
    if (coarse * 0.77 + 0.23 <= waterline - 0.055) {
        return wetGround;
    }
    float detail = lanternPuddleNoise(surface.xz + vec2(0.73, 0.38), int(blockY), 2);
    float basin = mix(coarse, detail, 0.23) - waterline;
    float edge = 0.035 + 0.08 * min(footprint, 0.6);
    float soak = film * smoothstep(-0.055, 0.015, basin);
    vec3 bed = wetGround * (1.0 - 0.045 * soak);
    float water = film * smoothstep(-0.012, edge, basin);
    if (water <= 0.0) {
        return bed;
    }

    vec3 reflectedRay = vec3(viewRay.x, -viewRay.y, viewRay.z);
    float crest = 0.0;
#if defined(LANTERN_TORCH_FULL) && defined(LANTERN_PUDDLE_REFLECTIONS)
    vec2 streakRipple = vec2(0.0);
#endif
    float ringDetail = 1.0 - smoothstep(0.065, 0.28, footprint);
    if (WetGround.w > 0.0 && ringDetail > 0.0) {
        vec2 dropOffset;
        vec3 drop = lanternRainRing(surface.xz + PuddleRain.xy, PuddleRain.z, PuddleRain.w, footprint, dropOffset);
        if (drop.z > 0.0) {
            float exposed = lanternColumnExposure(floor(column - dropOffset), blockY);
            crest = drop.z * exposed * WetGround.w * ringDetail;
#if defined(LANTERN_TORCH_FULL) && defined(LANTERN_PUDDLE_REFLECTIONS)
            streakRipple = drop.xy * (0.38 * exposed * WetGround.w * ringDetail);
#endif
        }
    }

    vec3 horizon = lanternHorizon(reflectedRay.xz, max(length(reflectedRay.xz), 0.001), skyPalette);
    vec3 sky = lanternSky(reflectedRay.y, horizon, skyPalette);
    float day = AtmosphereSun.w;
    float overcast = lanternOvercast();
    float clear = day * (1.0 - overcast);
    vec3 reflected = lanternSharedCelestial() ? sky : mix(vec3(0.12, 0.18, 0.25), sky, day);
    float grazing = 1.0 - clamp(reflectedRay.y, 0.0, 1.0);
    // Retain water's normal-incidence reflectance while making the clear sky legible at walking angles.
    float clearGrazing = grazing * grazing * (0.65 + 0.35 * grazing);
    float fresnel = 0.02 + 0.98 * mix(pow(grazing, 5.0), clearGrazing, clear);
#ifdef LANTERN_PUDDLE_REFLECTIONS
    float traceWeight = smoothstep(0.015, 0.04, water * fresnel);
    if (traceWeight > 0.0) {
        vec4 hit = lanternSceneReflection(fromCamera + vec3(0.0, 0.025, 0.0), reflectedRay,
            worldToClip, clipToWorld, SceneDepth, SceneColor);
        reflected = mix(reflected, hit.rgb, hit.a * traceWeight);
    }
#endif
#ifdef LANTERN_TORCH
    reflected += localLight * 0.34;
#endif
    float lightAngle = max(dot(reflectedRay, lanternPrimaryDirection()), 0.0);
    float sunCore = mix(0.70, 0.90, clear) * pow(lightAngle, mix(230.0, 400.0, clear));
    float glint = (0.16 * pow(lightAngle, 28.0) + sunCore) * lanternPrimaryPower() * (lanternSharedCelestial() ? 1.0 : mix(1.0, 0.22, overcast));
    // Suspended sediment and the water film preserve broad color while suppressing bed texture.
    float luma = dot(ground, vec3(0.2126, 0.7152, 0.0722));
    vec3 body = muddy
        ? (0.048 + 0.24 * luma) * vec3(1.16, 0.80, 0.56)
        : vec3(0.16 + 0.34 * luma) + (ground - luma) * 0.40;
    body = max(body, vec3(0.0)) * smoothstep(0.0, 0.23, luma);
    if (!muddy) {
        vec3 clearBody = vec3(0.21 + 0.50 * luma) + (ground - luma) * 0.36;
        clearBody = max(clearBody, vec3(0.0)) * smoothstep(0.0, 0.40, luma);
        body = mix(body, clearBody, clear);
    }
    // Approximate linear light for the Fresnel blend on the game's normalized color target.
    vec3 puddle = sqrt(mix(body * body, reflected * reflected, fresnel));
    puddle += (lanternPrimaryTint() * glint + vec3(0.13, 0.17, 0.19) * crest * mix(0.2, 1.0, day))
        * (1.0 - puddle);
#if defined(LANTERN_TORCH_FULL) && defined(LANTERN_PUDDLE_REFLECTIONS)
    vec3 streakRay = reflectedRay;
    if (crest > 0.0) {
        streakRay = reflect(viewRay, normalize(vec3(streakRipple.x, 1.0, streakRipple.y)));
    }
    // Only the lantern streak uses the rain-tilted reflection; retain the puddle's flat sky mirror.
    vec3 glow = lanternTorchPuddle(surface + vec3(0.0, 0.03, 0.0), streakRay);
    puddle += glow * (0.28 + 0.09 * grazing) * (1.0 - 0.85 * day)
        * (1.0 - 0.32 * crest) * (1.0 - 0.55 * puddle);
#endif
    return mix(bed, puddle, water);
}

vec3 lanternWetGround(vec3 terrain, vec3 fromCamera, vec3 normal, int material, float absorption, float wet,
                      vec3 surface, vec2 column, float blockY, vec2 exposure, float fade, float footprint, vec3 localLight) {
    vec3 ground = terrain * (1.0 - absorption * wet);
    if (normal.y < 0.5) {
        return ground;
    }
    vec3 viewRay = normalize(fromCamera);
    vec3 ray = reflect(viewRay, normal);
    bool glossy = material == OPAQUE || material == LOW_ABSORPTION
        || material == PUDDLE_STONE || material == PUDDLE_BRICK;
    float roughness = glossy ? 0.28 : 0.48;
    float cosine = clamp(ray.y, 0.0, 1.0);
    float grazing = 1.0 - cosine;
    float fresnel = mix(0.012, glossy ? 0.53 : 0.085, grazing * grazing * grazing);
    vec3 horizon = lanternHorizon(ray.xz, max(length(ray.xz), 0.001), skyPalette);
    vec3 sky = lanternSky(mix(cosine, 0.35, roughness), horizon, skyPalette);
    vec3 wetGround = mix(ground, sky, wet * fresnel * AtmosphereSun.w);
    float threshold = lanternPuddleThreshold(material);
    float cover = min(exposure.x, exposure.y);
    if (threshold >= 1.0 || cover <= 0.0) {
        return wetGround;
    }
    bool muddy = material == PUDDLE_EARTH || material == POROUS_PARTIAL;
    return lanternPuddle(wetGround, ground, fromCamera, viewRay, surface, column, blockY, cover, fade, footprint, threshold, muddy, localLight);
}
