#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:oit.glsl>
#include <sunsunlantern:atmosphere.glsl>

layout(std140) uniform CloudInfo {
    vec4 CloudColor;
    vec3 CloudOffset;
    vec3 CellSize;
};

layout(location = 0) in float vertexDistance;
layout(location = 1) in vec4 vertexColor;
layout(location = 0) out vec4 fragColor;

void main() {
    // Vanilla's vertex color encodes the face's relative brightness, keeping the original mesh and alpha.
    float base = max(CloudColor.r, max(CloudColor.g, CloudColor.b));
    float faceShade = max(vertexColor.r, max(vertexColor.g, vertexColor.b)) / max(base, 0.001);
    float top = step(0.95, faceShade);
    float underside = 1.0 - step(0.75, faceShade);
    float dusk = lanternDusk();
    vec3 gold = mix(vec3(1.0, 0.71, 0.68), lanternSunTint(), 0.28);
    vec3 topTint = mix(vec3(0.99, 0.97, 0.92), vec3(1.0, 0.90, 0.81), dusk);
    vec3 bottomTint = mix(vec3(0.74, 0.80, 0.87), gold, dusk);
    vec3 sideTint = mix(vec3(0.80, 0.85, 0.92), vec3(0.77, 0.73, 0.87), dusk);
    vec3 tint = mix(mix(sideTint, bottomTint, underside), topTint, top);
    tint = mix(tint, vec3(0.53, 0.56, 0.60) * (0.6 + 0.4 * faceShade), AtmosphereWeather.y);
    vec4 color = vec4(mix(vertexColor.rgb, tint, AtmosphereSun.w),
        vertexColor.a * (1.0 - linear_fog_value(vertexDistance, 0.0, FogCloudsEnd)));
#ifdef OIT_ACCUMULATE
    color = sampleColorForAccumulation(color);
#endif
    fragColor = color;
}
