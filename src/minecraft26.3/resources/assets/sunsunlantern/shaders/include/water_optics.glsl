// The phase is periodic over 256 world blocks so the camera-relative origin can wrap.
// Filter each spectral component independently using its projected cycles per pixel.
float lanternWaterWave(vec2 position, vec2 frequency, float phase,
                       vec2 dx, vec2 dy) {
    float cycles = max(abs(dot(dx, frequency)), abs(dot(dy, frequency))) / 256.0;
    float visibility = 1.0 - smoothstep(0.20, 0.50, cycles);
    return sin(6.2831853 * (dot(position, frequency) + phase)) * visibility;
}

vec3 lanternWaterSpectrum(vec3 position, vec3 wavePos, float phase, vec3 dx, vec3 dy) {
    float footprint = max(length(dx), length(dy));
    float distanceToCamera = length(position);
    // Preserve the original two near-field waves. At distance, distribute their
    // energy among different directions and wavelengths instead of coherent stripes.
    float distant = smoothstep(14.0, 36.0, distanceToCamera);
    float wave = lanternWaterWave(wavePos.xz, vec2(25.0, 14.0), -phase * 96.0, dx.xz, dy.xz);
    float detail = lanternWaterWave(wavePos.xz, vec2(-58.0, 74.0), phase * 61.0, dx.xz, dy.xz);
    wave *= 1.0 - smoothstep(0.45, 2.7, footprint);
    detail *= 1.0 - smoothstep(0.15, 0.85, footprint);
    vec3 original = wave * vec3(0.048, 0.0, 0.027) + detail * vec3(-0.020, 0.0, 0.026);
    if (distant == 0.0) return original;
    float rotated = lanternWaterWave(wavePos.xz, vec2(-23.0, 37.0), phase * 79.0 + 0.37, dx.xz, dy.xz);
    float crossing = lanternWaterWave(wavePos.xz, vec2(43.0, -11.0), -phase * 113.0 + 0.19, dx.xz, dy.xz);
    float fine = lanternWaterWave(wavePos.xz, vec2(91.0, -35.0), phase * 137.0 + 0.73, dx.xz, dy.xz);
    vec3 spectrum = original * 0.40
        + rotated * vec3(-0.014, 0.0, 0.023)
        + crossing * vec3(0.018, 0.0, -0.005)
        + fine * vec3(0.010, 0.0, -0.004);
    // The unresolved waves contribute roughness rather than a coherent per-pixel slope.
    // Keep the horizon stable even at an exceptionally high render resolution.
    float resolve = (1.0 - smoothstep(0.12, 0.65, footprint))
        * (1.0 - smoothstep(30.0, 100.0, distanceToCamera));
    float broad = (1.0 - smoothstep(65.0, 180.0, distanceToCamera));
    float longA = lanternWaterWave(wavePos.xz, vec2(9.0, 17.0), phase * 37.0 + 0.31, dx.xz, dy.xz);
    float longB = lanternWaterWave(wavePos.xz, vec2(-19.0, 7.0), -phase * 43.0 + 0.57, dx.xz, dy.xz);
    vec3 longSlope = longA * vec3(0.004, 0.0, 0.008) + longB * vec3(-0.007, 0.0, 0.003);
    return mix(original, spectrum * resolve + longSlope * broad, distant);
}

float lanternWaterGrazing(float facing, float shallow) {
    return pow(1.0 - facing, mix(4.3, 8.0, shallow));
}

float lanternWaterFresnel(float grazing, float shallow, float surface) {
    float reflectance = mix(0.060, 0.020, shallow);
    return mix(0.015, reflectance + (1.0 - reflectance) * grazing, surface);
}

vec3 lanternWaterTransmission(float path, float shallow) {
    vec3 extinction = mix(vec3(0.46, 0.21, 0.098), vec3(0.26, 0.115, 0.069), shallow);
    return exp2(-extinction * path);
}

vec3 lanternWaterSkyReflection(vec3 reflectionRay, float wet, out vec3 horizon) {
    mat3 palette = lanternSkyPalette();
    horizon = lanternHorizon(reflectionRay.xz, max(length(reflectionRay.xz), 0.001), palette);
    vec3 sky = lanternSky(reflectionRay.y, horizon, palette);
    sky = mix(sky, lanternSky(reflectionRay.y + 0.24, horizon, palette), wet * 0.42);
    return lanternSharedCelestial() ? sky : mix(vec3(0.12, 0.18, 0.25), sky, AtmosphereSun.w);
}

float lanternWaterGlint(vec3 reflectionRay, float shallow, float surface) {
    float lightAngle = max(0.0, dot(reflectionRay, lanternPrimaryDirection()));
    float sheen = pow(lightAngle, mix(22.0, 28.0, shallow));
    return (0.13 * sheen + 0.82 * pow(lightAngle, 430.0))
        * surface * lanternPrimaryPower() * (lanternSharedCelestial() ? 1.0 : 1.0 - lanternOvercast()) * (1.0 - 0.74 * shallow);
}

vec3 lanternWaterVolume(vec3 transmission, float shallow) {
    vec3 scatter = mix(vec3(0.066, 0.202, 0.302), vec3(0.042, 0.19, 0.22), shallow);
    return scatter * (1.0 - transmission) * mix(0.63, 1.0, AtmosphereSun.w);
}
