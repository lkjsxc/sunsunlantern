// The camera's own open-air reading stands in for air nobody has captured yet: chunks still loading around a
// fast traveller, or a volume the eye has left. Captured air replaces it without a step outdoors, and a cave
// camera keeps its dark haze.
float lanternUncapturedAir() {
    return lanternSharedCelestial() ? AtmosphereZenith.w : float(AtmosphereSun.w > 0.0);
}

float lanternAirLight(vec3 position, float previous) {
    if (position.y >= AtmosphereCameraInVolume.w) {
        return 1.0;
    }
    ivec2 block = worldVoxel(ivec3(floor(position)), AtmosphereAtlasOffset.xyz);
    // Beyond loaded chunks, continue from the last sampled air light along the same ray.
    return (block.g & 128) == 0 ? previous : smoothstep(0.0, 12.0, float(blockSkylight(block.r)));
}

float lanternHazeLight(vec3 fromCamera, float rayLength) {
    vec3 eye = AtmosphereCameraInVolume.xyz;
    if (!inVolume(ivec3(floor(eye)))) {
        return lanternUncapturedAir();
    }
    vec3 ray = fromCamera / rayLength;
    vec3 boundary = mix(vec3(0.0), vec3(16 * SECTION_COUNTS), greaterThan(ray, vec3(0.0)));
    vec3 exitDistance = abs(boundary - eye) / max(abs(ray), vec3(0.00001));
    float limit = min(rayLength - 0.125, min(exitDistance.x, min(exitDistance.y, exitDistance.z)) - 0.125);
    if (limit <= 0.0) {
        return 0.0;
    }
    // Integrate daylight over the part of the ray that contributes haze. Keep the
    // far probe in the air before the depth hit and within the captured volume.
    float start = lanternAirLight(eye + ray * min(24.0, limit), lanternUncapturedAir());
    float middle = lanternAirLight(eye + ray * min((24.0 + rayLength) * 0.5, limit), start);
    float end = lanternAirLight(eye + ray * limit, middle);
    return (start + 4.0 * middle + end) / 6.0;
}

vec4 lanternHazeOverlay(vec3 fromCamera, float rayLength, mat3 palette) {
    float light = lanternHazeLight(fromCamera, rayLength);
    if (light == 0.0) {
        return vec4(0.0);
    }
    float horizontalLength = length(fromCamera.xz);
    float haze = light * lanternHaze(fromCamera, rayLength);
    vec3 color = lanternHorizon(fromCamera.xz, max(horizontalLength, rayLength * 0.001), palette);
    float fogDistance = max(horizontalLength, abs(fromCamera.y));
    if (AtmosphereDepthMapping.w == 0.0 && fogDistance > AtmosphereWeather.z) {
        // Match the sky behind vanilla's distant chunk fade where the ray crosses lit air.
        float fogEnd = max(AtmosphereWeather.z + 0.01, AtmosphereWeather.w);
        float edge = light * AtmosphereSun.w * smoothstep(AtmosphereWeather.z, fogEnd, fogDistance);
        float opacity = edge + haze * (1.0 - edge);
        color = mix(color, lanternSky(fromCamera.y / rayLength, color, palette), edge / max(opacity, 0.000001));
        haze = opacity;
    }
    return vec4(color, haze);
}
