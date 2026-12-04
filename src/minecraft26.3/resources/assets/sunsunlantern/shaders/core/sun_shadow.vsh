#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:projection.glsl>
#include <sunsunlantern:shadow_frame.glsl>
#ifdef LANTERN_UNDERWATER
#include <sunsunlantern:underwater_frame.glsl>
#endif
#if defined(LANTERN_HAZE) || defined(LANTERN_WET)
#include <sunsunlantern:atmosphere.glsl>
#endif

layout(location = 0) out vec2 clipXY;
layout(location = 1) flat out mat4 clipToWorld;
#if defined(LANTERN_HAZE) || defined(LANTERN_WET)
layout(location = 5) flat out mat3 skyPalette;
#endif
#ifdef LANTERN_PUDDLE_REFLECTIONS
layout(location = 8) flat out mat4 worldToClip;
#endif

void main() {
    vec2 uv = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    clipXY = uv * 2.0 - 1.0;
#ifdef LANTERN_UNDERWATER
    clipToWorld = UnderwaterClipToWorld;
#else
    mat4 projection = ProjMat * WorldToView;
    clipToWorld = inverse(projection);
#endif
#ifdef LANTERN_PUDDLE_REFLECTIONS
    worldToClip = projection;
#endif
    gl_Position = vec4(clipXY, 0.0, 1.0);
#if defined(LANTERN_HAZE) || defined(LANTERN_WET)
    skyPalette = lanternSkyPalette();
#endif
}
