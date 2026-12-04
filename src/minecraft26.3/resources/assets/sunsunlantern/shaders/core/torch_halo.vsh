#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:projection.glsl>
#include <sunsunlantern:shadow_frame.glsl>
#include <sunsunlantern:torch_emitters.glsl>

layout(std140) uniform TorchHalos {
    vec4 flames[64];
};

layout(location = 0) out vec2 haloUV;
layout(location = 1) flat out vec3 radiance;

void main() {
    const vec2 corners[6] = vec2[6](vec2(-1, -1), vec2(1, -1), vec2(1, 1),
        vec2(-1, -1), vec2(1, 1), vec2(-1, 1));
    vec4 source = flames[gl_InstanceIndex];
    int flags = int(source.w);
    vec4 center = WorldToView * vec4(source.xyz - CameraInVolume.xyz, 1.0);
    float distance = length(center.xyz);
    haloUV = corners[gl_VertexIndex];
    // A small depth bias keeps the glow in front of the lantern's own model.
    center.z += 0.16;
    center.xy += 0.44 * haloUV;
    gl_Position = ProjMat * center;
    radiance = lanternTorchColor(flags) * lanternTorchFlicker(flags, ivec3(floor(source.xyz)))
        * (0.15 + 0.15 * (1.0 - TorchFrame.z))
        * smoothstep(0.25, 0.55, distance) * (1.0 - smoothstep(23.0, 32.0, distance));
}
