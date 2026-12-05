#version 330
#extension GL_ARB_separate_shader_objects : require

#include <sunsunlantern:atmosphere.glsl>

#ifndef LANTERN_SKY
#include <sunsunlantern:world_blocks.glsl>
#include <sunsunlantern:aerial_perspective.glsl>

uniform sampler2D AtmosphereDepth;
#endif

layout(location = 0) in vec3 worldAtZeroDepth;
layout(location = 1) in float worldWAtZeroDepth;
layout(location = 2) flat in mat3 skyPalette;
layout(location = 0) out vec4 fragColor;

void main() {
#ifdef LANTERN_SKY
    float depth = 0.5;
#else
    float depth = texelFetch(AtmosphereDepth, ivec2(gl_FragCoord.xy), 0).r;
    if (depth == AtmosphereDepthMapping.z) {
        discard;
    }
#endif
    if (AtmosphereDepthMapping.x != 0.0) {
        depth = depth * AtmosphereDepthMapping.x + AtmosphereDepthMapping.y;
    }
#ifndef RENDERPEARL_DEPTH_IS_ZERO_TO_ONE
    else
    depth = depth * 2.0 - 1.0;
#endif
    vec4 relative = vec4(worldAtZeroDepth, worldWAtZeroDepth) + AtmosphereClipToWorld[2] * depth;
#ifdef LANTERN_SKY
    vec3 ray = normalize(relative.xyz);
    vec3 horizon = lanternHorizon(ray.xz, max(length(ray.xz), 0.001), skyPalette);
    fragColor = vec4(lanternSky(ray.y, horizon, skyPalette), lanternSharedCelestial() ? AtmosphereZenith.w : AtmosphereSun.w);
#else
    vec3 fromCamera = relative.xyz / relative.w;
    float rayLengthSquared = dot(fromCamera, fromCamera);
    if (rayLengthSquared <= 24.0 * 24.0) {
#ifdef LANTERN_FOG_INSPECTION
        fragColor = vec4(0.0);
        return;
#else
        discard;
#endif
    }
    vec4 haze = lanternHazeOverlay(fromCamera, sqrt(rayLengthSquared), skyPalette);
#ifdef LANTERN_FOG_INSPECTION
    // Isolate scattered radiance over a black surface.
    fragColor = vec4(haze.rgb * haze.a, 0.0);
#else
#ifdef LANTERN_PREMULTIPLIED
    fragColor = vec4(haze.rgb * haze.a, haze.a);
#else
    fragColor = haze;
#endif
#endif
#endif
}
