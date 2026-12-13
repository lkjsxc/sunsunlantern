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
    // Near-field waves cross in six directions. Two plane waves alone read as long parallel
    // bands across open water (about nine blocks apart), so their slope is shared among three
    // long and three short waves of similar total energy. Frequencies stay whole cycles per
    // 256 blocks so the wrapped origin does not move them.
    float distant = smoothstep(14.0, 36.0, distanceToCamera);
    float longFade = 1.0 - smoothstep(0.45, 2.7, footprint);
    float shortFade = 1.0 - smoothstep(0.15, 0.85, footprint);
    vec3 original = longFade * (
          lanternWaterWave(wavePos.xz, vec2(25.0, 14.0), -phase * 96.0, dx.xz, dy.xz) * vec3(0.026, 0.0, 0.015)
        + lanternWaterWave(wavePos.xz, vec2(-13.0, 27.0), phase * 90.0 + 0.41, dx.xz, dy.xz) * vec3(-0.011, 0.0, 0.023)
        + lanternWaterWave(wavePos.xz, vec2(31.0, -19.0), -phase * 104.0 + 0.83, dx.xz, dy.xz) * vec3(0.019, 0.0, -0.012))
        + shortFade * (
          lanternWaterWave(wavePos.xz, vec2(-58.0, 74.0), phase * 61.0, dx.xz, dy.xz) * vec3(-0.020, 0.0, 0.026)
        + lanternWaterWave(wavePos.xz, vec2(71.0, 40.0), -phase * 131.0 + 0.27, dx.xz, dy.xz) * vec3(0.017, 0.0, 0.010)
        + lanternWaterWave(wavePos.xz, vec2(9.0, -47.0), phase * 117.0 + 0.66, dx.xz, dy.xz) * vec3(0.003, 0.0, -0.018));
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
    // Four directions and wavelengths (11-21 blocks); two alone read as bands out to the horizon.
    vec3 longSlope =
          lanternWaterWave(wavePos.xz, vec2(9.0, 17.0), phase * 37.0 + 0.31, dx.xz, dy.xz) * vec3(0.0028, 0.0, 0.0053)
        + lanternWaterWave(wavePos.xz, vec2(-19.0, 7.0), -phase * 43.0 + 0.57, dx.xz, dy.xz) * vec3(-0.0052, 0.0, 0.0019)
        + lanternWaterWave(wavePos.xz, vec2(5.0, -22.0), phase * 41.0 + 0.12, dx.xz, dy.xz) * vec3(0.0011, 0.0, -0.0049)
        + lanternWaterWave(wavePos.xz, vec2(-11.0, -6.0), -phase * 29.0 + 0.88, dx.xz, dy.xz) * vec3(-0.0040, 0.0, -0.0022);
    return mix(original, spectrum * resolve + longSlope * broad, distant);
}

// Fraction of the ripple slope a viewer sees. At grazing views a coherent slope swings the Fresnel term and
// the reflected sky across the steep horizon gradient, and perspective squeezes every crest into a
// horizontal band. Real waves hide their far faces there (masking), so the visible slope shrinks.
float lanternWaterSlopeMasking(float flatFacing) {
    return mix(0.2, 1.0, smoothstep(0.04, 0.5, flatFacing));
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
