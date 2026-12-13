#version 330
#extension GL_ARB_separate_shader_objects : require
#include <sunsunlantern:gi_eval.glsl>

uniform isampler2D GiEdges;
uniform sampler2D GiPrimary;
uniform sampler2D GiPrevious;

// Only finite, nonnegative binary16 values are admitted. No GLSL 4.20 packing extension.
float coefficient(uint h) {
    uint exponent = (h >> 10u) & 31u;
    uint mantissa = h & 1023u;
    return exponent == 0u ? float(mantissa) * (1.0 / 16777216.0)
        : uintBitsToFloat(((exponent + 112u) << 23u) | (mantissa << 13u));
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    uvec4 row = header(uint(p.y) * GiShape.x + uint(p.x));
    if (!usable(row.w)) {
        fragColor = vec4(0.0);
        return;
    }
    vec4 value = texelFetch(GiPrimary, p, 0);
    if ((row.w & (LINKS | INCOMPLETE)) != LINKS) value.a = 0.0;
    for (uint j = 0u; j < row.z; ++j) {
        uvec4 edge = uvec4(texelFetch(GiEdges, addressOf(row.y + j, GiPackedShape.y), 0));
        if (edge.x >= GiStep.w) {
            value.a = 0.0;
            continue;
        }
        uvec4 donor = header(edge.x);
        if (donor.x != edge.y || !usable(donor.w)) {
            value.a = 0.0;
            continue;
        }
        vec4 previous = texelFetch(GiPrevious, addressOf(edge.x, GiShape.x), 0);
        value.rgb += vec3(coefficient(edge.z), coefficient(edge.z >> 16u), coefficient(edge.w)) * previous.rgb;
        // Every admitted edge carries a structural dependency, even if all half lanes underflow.
        value.a = min(value.a, previous.a);
    }
    fragColor = value;
}
