#include <sunsunlantern:sun_light.glsl>
#include <sunsunlantern:display_mapping.glsl>

layout(std140) uniform LanternAtmosphere {
    mat4 AtmosphereClipToWorld;
    vec4 AtmosphereSun;
    vec4 AtmosphereWeather;
    vec4 AtmosphereCameraInVolume;
    ivec4 AtmosphereAtlasOffset;
    vec4 AtmosphereDepthMapping;
    vec4 AtmospherePrimary;
    vec4 AtmosphereBeam;
    vec4 AtmosphereSkyLight;
    vec4 AtmosphereSolar;
    vec4 AtmosphereLunar;
    vec4 AtmosphereHorizon;
    vec4 AtmosphereZenith;
    vec4 AtmosphereCrescent;
    vec4 AtmosphereSolarTint;
};

bool lanternSharedCelestial() { return AtmosphereHorizon.w > 0.0; }
vec3 lanternPrimaryDirection() {
    return lanternSharedCelestial() ? AtmospherePrimary.xyz : vec3(AtmosphereSun.xy, 0.0);
}
float lanternPrimaryPower() {
    return lanternSharedCelestial() ? AtmospherePrimary.w * AtmosphereZenith.w : AtmosphereSun.w;
}
vec3 lanternPrimaryTint() {
    return lanternSharedCelestial() ? AtmosphereBeam.rgb : lanternSunLight(AtmosphereSun.y) / lanternSunLight(AtmosphereSun.y).r;
}
vec3 lanternSkyDisplay(vec3 linear) {
    return lanternLinearToSRGB(linear);
}

float lanternDusk() {
    return 1.0 - smoothstep(0.12, 0.62, AtmosphereSun.y);
}

vec3 lanternSunTint() {
    vec3 sun = lanternSharedCelestial() ? AtmosphereSolarTint.rgb : lanternSunLight(AtmosphereSun.y);
    return sun / sun.r;
}

float lanternOvercast() {
    // Rain fills the first three quarters of the weather range. The remainder is thunder.
    return smoothstep(0.0, 0.75, AtmosphereWeather.y);
}

mat3 lanternSkyPalette() {
    if (lanternSharedCelestial()) {
        vec3 horizon = lanternSkyDisplay(AtmosphereHorizon.rgb);
        return mat3(horizon, horizon, lanternSkyDisplay(AtmosphereZenith.rgb));
    }
    float dusk = lanternDusk();
    float overcast = lanternOvercast();
    vec3 clear = vec3(0.66, 0.81, 0.94);
    vec3 rain = vec3(0.61, 0.62, 0.63);
    vec3 warmSunset = mix(vec3(1.0, 0.72, 0.64), lanternSunTint(), 0.36);
    vec3 opposite = mix(mix(clear, vec3(0.55, 0.57, 0.80), dusk), rain, overcast);
    vec3 sunward = mix(mix(clear, warmSunset, dusk), rain, overcast);
    vec3 high = mix(vec3(0.42, 0.60, 0.85), vec3(0.32, 0.38, 0.68), dusk);
    high = mix(high, vec3(0.59, 0.60, 0.61), overcast);
    return mat3(opposite, sunward, high);
}

vec3 lanternHorizon(vec2 rayXZ, float horizontalLength, mat3 palette) {
    vec2 sunXZ = AtmosphereSolar.xz;
    float towardSun = 0.5 + 0.5 * (lanternSharedCelestial()
        ? dot(rayXZ, sunXZ) / (horizontalLength * max(length(sunXZ), 0.001))
        : rayXZ.x * sign(AtmosphereSun.x) / horizontalLength);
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
