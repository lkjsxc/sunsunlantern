#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D SceneDepth;

layout(location = 0) in vec2 haloUV;
layout(location = 1) flat in vec3 radiance;
layout(location = 0) out vec4 fragColor;

void main() {
    float radius = dot(haloUV, haloUV);
    if (radius >= 1.0 || texelFetch(SceneDepth, ivec2(gl_FragCoord.xy), 0).r > gl_FragCoord.z) {
        discard;
    }
    float edge = 1.0 - radius;
    fragColor = vec4(radiance * edge * edge * edge, 0.0);
}
