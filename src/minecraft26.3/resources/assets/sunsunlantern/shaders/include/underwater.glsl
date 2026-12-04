const float WATER_TO_AIR = 1.333;
const float WINDOW_EDGE = 0.6612;
const vec3 WATER_LUMA = vec3(0.2126, 0.7152, 0.0722);

#ifdef LANTERN_UNDERWATER_FULL
float lanternWaterFocusing(vec2 point, float phase) {
    float a = sin(dot(point, vec2(2.14, 1.37)) - phase * 43.0);
    float b = sin(dot(point, vec2(-1.62, 2.54)) + phase * 31.0);
    float c = sin(dot(point, vec2(0.72, -3.09)) + phase * 23.0);
    vec3 lines = 1.0 - smoothstep(vec3(0.025), vec3(0.42),
        abs(vec3(a + b * 0.53, b + c * 0.47, c + a * 0.48)));
    return max(lines.x, max(lines.y, lines.z));
}

void lanternCaustics(vec3 fromCamera, vec3 normal, vec3 start, float footprint, inout vec3 color) {
    float depth = WaterSurface.y - fromCamera.y;
    float sunlight = WaterSun.z * WaterSun.w * (1.0 - smoothstep(5.0, 8.0, depth))
        * (1.0 - smoothstep(0.15, 0.65, footprint));
    if (depth <= 0.0 || sunlight <= 0.0 || WaterSun.y <= 0.0) {
        return;
    }
    ivec3 outside = ivec3(floor(start));
    if (!inVolume(outside)) {
        return;
    }
    sunlight *= smoothstep(3.0, 11.0, float(blockSkylight(voxel(outside))));
    vec3 light = -refract(-vec3(WaterSun.xy, 0.0), vec3(0.0, 1.0, 0.0), 1.0 / WATER_TO_AIR);
    sunlight *= max(dot(normal, light), 0.0);
    if (sunlight <= 0.0) {
        return;
    }
    vec2 occlusion = trace(start, light);
    vec2 surface = fromCamera.xz + WaterSurface.xz + light.xz * (depth / light.y);
    float focus = lanternWaterFocusing(surface, WaterSurface.w);
    float focusing = 0.28 * sunlight * focus * max(0.0, 1.0 - occlusion.x - 0.78 * occlusion.y);
    color += min(1.0 - color, color * lanternSunLight(WaterSun.y) * focusing);
}

vec3 lanternWaterWindow(vec3 scene, vec3 ray, vec2 surface, bool background,
    vec3 shallow, vec3 scatter, float greenWater) {
    float phase = WaterSurface.w;
    vec2 ripple = vec2(sin(dot(surface, vec2(1.9, 0.7)) - phase * 47.0),
        sin(dot(surface, vec2(0.8, -2.0)) + phase * 33.0)) * 0.008;
    vec3 up = normalize(vec3(ripple.x, 1.0, ripple.y));
    float facing = dot(ray, up);
    float window = smoothstep(WINDOW_EDGE - 0.056, WINDOW_EDGE + 0.062, facing);
    vec3 airRay = refract(ray, -up, WATER_TO_AIR);
    float day = WaterSun.w;
    vec3 sky = mix(vec3(0.53, 0.77, 0.97), vec3(0.23, 0.51, 0.90),
        smoothstep(0.0, 0.7, airRay.y));
    sky = mix(sky, vec3(0.60, 0.64, 0.68), WaterFogRange.w);
    float sunAngle = max(0.0, dot(airRay, vec3(WaterSun.xy, 0.0)));
    float solarDisc = smoothstep(0.99915, 0.99988, sunAngle);
    sky += (1.0 - sky) * lanternSunLight(WaterSun.y)
        * (pow(sunAngle, 46.0) * 0.15 + solarDisc * 0.75) * (1.0 - WaterFogRange.w);
    sky *= mix(vec3(0.74, 0.82, 0.86), vec3(0.81, 0.99, 1.0),
        clamp(shallow * 2.6, vec3(0.0), vec3(1.0)));
    sky = mix(vec3(0.022, 0.038, 0.086), sky, day);
    vec3 reflectedRay = reflect(ray, up);
    float rippleLight = clamp(0.64 - reflectedRay.y * 0.22 + 9.0 * (ripple.x - ripple.y), 0.38, 0.92);
    float crest = sin(dot(surface, vec2(0.92, 1.41)) + phase * 37.0);
    vec3 reflected = mix(vec3(0.019, 0.032, 0.072),
        mix(scatter * 0.86, shallow, rippleLight) * (0.96 + 0.12 * crest), day);
    float rimBand = smoothstep(WINDOW_EDGE - 0.18, WINDOW_EDGE + 0.03, facing) * (1.0 - greenWater);
    reflected = mix(reflected, mix(shallow, sky * 0.62, 0.42), 0.45 * rimBand * day);
    vec3 transmitted = background ? sky : mix(sky, scene * vec3(0.78, 0.95, 1.0), 0.82);
    vec3 murkySky = mix(vec3(dot(sky, WATER_LUMA)), sky, 0.35) * vec3(0.75, 0.78, 0.58);
    vec3 murkyScene = scene * vec3(0.77, 0.80, 0.59);
    transmitted = mix(transmitted, background ? murkySky : mix(murkySky, murkyScene, 0.84), greenWater * day);
    float murkyThrough = greenWater * day * (1.0 - smoothstep(2.5, 8.0, WaterSurface.y));
    float surfaceWindow = mix(window, 0.46 + 0.54 * window, murkyThrough);
    return mix(reflected, transmitted, surfaceWindow);
}
#endif

vec3 lanternSubmerged(vec3 scene, vec3 ray, float range, bool background) {
    float depth = WaterSurface.y;
    float day = WaterSun.z * WaterSun.w;
    float toSurface = depth / max(ray.y, 0.0001);
    float throughSurface = float(ray.y > 0.0) * WaterSun.z
        * (background ? 1.0 : smoothstep(-0.14, 0.34, range - toSurface));
    float path = mix(range, min(range, toSurface), throughSurface);
    vec3 biome = mix(WaterBiomeTint.rgb, WaterFogTint.rgb, 0.16);
    float clearWater = smoothstep(0.54, 0.78, WaterBiomeTint.g);
    vec3 shallow = vec3(0.025, 0.075, 0.079) + biome * vec3(0.18, 0.49, 0.36)
        + clearWater * vec3(0.004, 0.045, 0.09);
    vec3 deep = vec3(0.025, 0.087, 0.16) + biome * vec3(0.085, 0.16, 0.28);
    float greenWater = smoothstep(-0.04, 0.075, WaterBiomeTint.g - WaterBiomeTint.b);
    shallow = mix(shallow, biome * vec3(0.39, 0.41, 0.27), greenWater);
    deep = mix(deep, biome * vec3(0.25, 0.27, 0.18), greenWater);
    vec3 scatter = mix(shallow, deep, smoothstep(5.0, 38.0, path + 0.65 * depth));
    scatter = mix(vec3(0.020, 0.034, 0.070) + biome * vec3(0.015, 0.021, 0.036), scatter,
        day * exp2(-0.023 * depth));
    float rawVisibility = max(1.0, WaterFogTint.w);
    float fogCap = clamp((path - WaterFogRange.x) / max(1.0, rawVisibility - WaterFogRange.x), 0.0, 1.0);
    // Per-channel Beer–Lambert absorption, bounded by the game's water visibility.
    vec3 extinction = vec3(3.0, 1.58, 0.80) / (max(24.0, rawVisibility) * 0.72);
    extinction *= mix(1.0, 0.66, clearWater);
    vec3 absorption = min(vec3(fogCap), 1.0 - exp2(-extinction * path));
    vec3 lit = scene;
    vec3 shafts = vec3(0.0);
#ifndef LANTERN_UNDERWATER_FULL
    float waterFace = float(ray.y > 0.0) * WaterSun.z
        * (1.0 - smoothstep(0.12, 0.75, abs(range - toSurface)));
    // Preserve the game's see-through underside in shallow daylight. Deeper water
    // and the night surface can still take on the colour of the water column.
    float shallowSurface = day * (1.0 - smoothstep(2.0, 5.0, depth)) * mix(0.55, 1.0, greenWater);
    float surfaceWeight = max(waterFace, background ? throughSurface : 0.0) * (1.0 - shallowSurface);
    if (surfaceWeight > 0.0) {
        float detail = 0.84 + 0.24 * max(scene.r, max(scene.g, scene.b));
        vec3 surfaceColor = scatter * detail * mix(0.78, 1.24, day);
        lit = mix(scene, surfaceColor, surfaceWeight);
    }
#endif
    // At the interface retain the air horizon above water and the clear-water tint below it.
    vec3 entry = scene;
    if (WaterBiomeTint.w < 1.0 && WaterSun.z > 0.0) {
        float above = smoothstep(-0.022, 0.024, ray.y);
        vec3 air = mix(vec3(0.66, 0.81, 0.94), vec3(0.42, 0.60, 0.85), smoothstep(0.0, 0.7, ray.y));
        air = mix(air, vec3(0.60, 0.64, 0.68), WaterFogRange.w);
        air = mix(vec3(0.025, 0.041, 0.081), air, WaterSun.w);
        vec3 nearWater = shallow * vec3(0.46, 0.44, 0.67) + vec3(0.01, 0.04, 0.085);
        vec3 surfaceWater = mix(scatter * 0.57, nearWater, WaterSun.w);
        float far = background ? 1.0 : smoothstep(10.0, 50.0, range);
        entry = mix(scene, mix(surfaceWater, air, above), WaterSun.z * max(throughSurface, far));
#ifndef LANTERN_UNDERWATER_FULL
        // Fast keeps the unrefracted surface view while the camera is crossing.
        lit = mix(lit, entry, throughSurface * (1.0 - WaterBiomeTint.w));
#endif
    }
#ifdef LANTERN_UNDERWATER_FULL
    if (throughSurface > 0.0) {
        vec2 surface = WaterSurface.xz + ray.xz * toSurface;
        lit = mix(lit, lanternWaterWindow(scene, ray, surface, background, shallow, scatter, greenWater), throughSurface);
    }
    float shaft = WaterOriginalFog.w * day * (1.0 - smoothstep(3.0, 16.0, depth))
        * smoothstep(0.18, 0.8, ray.y) * (1.0 - exp2(-0.15 * path));
    if (shaft > 0.0) {
        vec3 waterSun = -refract(-vec3(WaterSun.xy, 0.0), vec3(0.0, 1.0, 0.0), 1.0 / WATER_TO_AIR);
        vec3 sampleOffset = ray * min(path * 0.6, 16.0);
        vec3 samplePosition = CameraInVolume.xyz + sampleOffset;
        ivec3 cell = ivec3(floor(samplePosition));
        float sky = inVolume(cell) ? float(blockSkylight(voxel(cell))) : 0.0;
        float visible = smoothstep(4.0, 12.0, sky);
        if (visible > 0.0) {
            vec2 blockers = trace(samplePosition, waterSun);
            visible *= max(0.0, 1.0 - blockers.x - 0.78 * blockers.y);
        }
        vec2 corridor = WaterSurface.xz + sampleOffset.xz + waterSun.xz * depth;
        float band = 0.5 + 0.5 * sin(dot(corridor, vec2(0.53, 0.72)) + WaterSurface.w * 19.0);
        float detail = 0.5 + 0.5 * sin(dot(corridor, vec2(-0.37, 1.16)) - WaterSurface.w * 13.0);
        float alignment = max(0.0, dot(ray, waterSun));
        shafts = vec3(0.025, 0.067, 0.078) * shaft * band * detail * alignment * alignment * visible;
    }
#endif
    float horizontal = max(length(ray.xz), abs(ray.y)) * range;
    float edge = background ? 1.0 : clamp((horizontal - WaterFogRange.y)
        / max(1.0, WaterFogRange.z - WaterFogRange.y), 0.0, 1.0);
    absorption = max(absorption, vec3(edge * (1.0 - throughSurface)));
    if (!background && day > 0.0 && throughSurface < 1.0) {
        // Filter direct daylight over the submerged path while fog controls
        // visibility separately and the remaining light retains surface detail.
        float daylightPath = min(path, 24.0) * day * (1.0 - throughSurface) * mix(1.0, 0.50, clearWater);
        vec3 daylightExtinction = mix(vec3(0.115, 0.033, 0.008), vec3(0.068, 0.034, 0.082), greenWater);
        vec3 filtered = lit * exp2(-daylightPath * daylightExtinction);
        lit = min(vec3(1.0), filtered * (dot(lit, WATER_LUMA) / max(dot(filtered, WATER_LUMA), 0.0001)));
    }
    vec3 submerged = mix(lit, scatter, absorption);
    float farWater = background ? 1.0
        : smoothstep(mix(8.0, 19.0, clearWater), mix(25.0, 48.0, clearWater), path);
    float daylightFloor = smoothstep(0.05, 0.36, day) * max(farWater, 0.64 * throughSurface);
    // Use the distance brightness reference in the water body. A green biome's
    // reflective surround is lit by the water itself and can remain murky.
    daylightFloor *= 1.0 - 0.86 * greenWater * throughSurface;
    float luma = dot(submerged, WATER_LUMA);
    float fogLuma = max(0.19, dot(WaterOriginalFog.rgb, WATER_LUMA));
    vec3 hazeTint = mix(vec3(0.31, 0.70, 1.0), vec3(0.19, 0.85, 0.96), clearWater);
    hazeTint = mix(hazeTint, vec3(0.62, 0.70, 0.53), greenWater);
    vec3 fill = (1.0 - submerged) * hazeTint;
    submerged += fill * min(1.0, daylightFloor * max(fogLuma - luma, 0.0)
        / max(dot(fill, WATER_LUMA), 0.0001));
    return mix(entry, submerged + shafts * (1.0 - submerged), WaterBiomeTint.w);
}
