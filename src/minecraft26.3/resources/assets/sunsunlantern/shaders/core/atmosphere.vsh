#version 330
#extension GL_ARB_separate_shader_objects : require

#include <sunsunlantern:atmosphere.glsl>

layout(location = 0) out vec3 worldAtZeroDepth;
layout(location = 1) out float worldWAtZeroDepth;
layout(location = 2) flat out mat3 skyPalette;

void main() {
    vec2 corner = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    vec2 clipXY = corner * 2.0 - 1.0;
    gl_Position = vec4(clipXY, 0.0, 1.0);
    vec4 relative = AtmosphereClipToWorld * gl_Position;
    worldAtZeroDepth = relative.xyz;
    worldWAtZeroDepth = relative.w;
    skyPalette = lanternSkyPalette();
}
