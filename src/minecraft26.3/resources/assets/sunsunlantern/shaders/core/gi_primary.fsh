#version 330
#extension GL_ARB_separate_shader_objects : require
#include <sunsunlantern:gi_eval.glsl>

uniform sampler2D GiFrozenPrimary;

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    uint flags = header(uint(p.y) * GiShape.x + uint(p.x)).w;
    vec4 inputP = texelFetch(GiFrozenPrimary, p, 0);
    fragColor = usable(flags)
        ? vec4(inputP.rgb * GiControls.x, (flags & PRIMARY) != 0u ? inputP.a : 0.0)
        : vec4(0.0);
}
