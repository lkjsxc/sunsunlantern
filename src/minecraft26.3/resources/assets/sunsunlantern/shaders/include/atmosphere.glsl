#include <sunsunlantern:sun_light.glsl>

layout(std140) uniform LanternAtmosphere {
    mat4 AtmosphereClipToWorld;
    vec4 AtmosphereSun;
    vec4 AtmosphereWeather;
};

float lanternDusk() {
    return 1.0 - smoothstep(0.12, 0.62, AtmosphereSun.y);
}

vec3 lanternSunTint() {
    vec3 sun = lanternSunLight(AtmosphereSun.y);
    return sun / sun.r;
}

float lanternOvercast() {
    // Rain fills the first three quarters of the weather range. The remainder is thunder.
    return smoothstep(0.0, 0.75, AtmosphereWeather.y);
}

mat3 lanternSkyPalette() {
    float dusk = lanternDusk();
    float overcast = lanternOvercast();
    vec3 clear = vec3(0.66, 0.81, 0.94);
    vec3 rain = vec3(0.59, 0.61, 0.64);
    vec3 warmSunset = mix(vec3(1.0, 0.72, 0.64), lanternSunTint(), 0.36);
    vec3 opposite = mix(mix(clear, vec3(0.55, 0.57, 0.80), dusk), rain, overcast);
    vec3 sunward = mix(mix(clear, warmSunset, dusk), rain, overcast);
    vec3 high = mix(vec3(0.42, 0.60, 0.85), vec3(0.32, 0.38, 0.68), dusk);
    high = mix(high, vec3(0.57, 0.59, 0.62), overcast);
    return mat3(opposite, sunward, high);
}

vec3 lanternHorizon(float rayX, float horizontalLength, mat3 palette) {
    float towardSun = 0.5 + 0.5 * rayX * sign(AtmosphereSun.x) / horizontalLength;
    return mix(palette[0], palette[1], towardSun * towardSun);
}

vec3 lanternSky(float rayY, vec3 horizon, mat3 palette) {
    float rise = smoothstep(0.0, 0.7, max(rayY, 0.0));
    return mix(horizon, palette[2], rise);
}

float lanternHaze(vec3 fromCamera, float rayLength) {
    // Sample both ends and the middle of the ray through an altitude-dependent density profile.
    float low = AtmosphereWeather.x;
    float high = low + fromCamera.y;
    vec3 heights = vec3(low, (low + high) * 0.5, high);
    vec3 density = exp2(-max(heights - 64.0, vec3(0.0)) / 92.0);
    float meanDensity = dot(density, vec3(1.0, 4.0, 1.0)) / 6.0;
    float distanceInHaze = max(0.0, rayLength - 24.0);
    float onset = smoothstep(24.0, 48.0, rayLength);
    float extinction = mix(0.0085, 0.028, AtmosphereWeather.y);
    return AtmosphereSun.w * onset * (1.0 - exp2(-extinction * distanceInHaze * meanDensity));
}

vec4 lanternHazeOverlay(vec3 fromCamera, float rayLength, mat3 palette) {
    float horizontalLength = length(fromCamera.xz);
    float haze = lanternHaze(fromCamera, rayLength);
    vec3 color = lanternHorizon(fromCamera.x, max(horizontalLength, rayLength * 0.001), palette);
    float fogDistance = max(horizontalLength, abs(fromCamera.y));
    if (fogDistance > AtmosphereWeather.z) {
        // When vanilla fades out its outer chunks, use this sky behind them instead of vanilla blue.
        float fogEnd = max(AtmosphereWeather.z + 0.01, AtmosphereWeather.w);
        float edge = AtmosphereSun.w * smoothstep(AtmosphereWeather.z, fogEnd, fogDistance);
        float opacity = edge + haze * (1.0 - edge);
        color = mix(color, lanternSky(fromCamera.y / rayLength, color, palette), edge / max(opacity, 0.000001));
        haze = opacity;
    }
    return vec4(color, haze);
}
