#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D Gathered;

layout(location = 0) out vec4 fragColor;

void main() {
    // Gathering many frames takes a little contrast from fine texture; a light sharpening, held to what
    // the four neighbours show so that no edge gains a halo, gives it back. The kept image stays as gathered.
    ivec2 texel = ivec2(gl_FragCoord.xy), limit = textureSize(Gathered, 0) - 1;
    vec3 here = texelFetch(Gathered, texel, 0).rgb;
    vec3 a = texelFetch(Gathered, clamp(texel + ivec2(0, -1), ivec2(0), limit), 0).rgb;
    vec3 b = texelFetch(Gathered, clamp(texel + ivec2(-1, 0), ivec2(0), limit), 0).rgb;
    vec3 c = texelFetch(Gathered, clamp(texel + ivec2(1, 0), ivec2(0), limit), 0).rgb;
    vec3 d = texelFetch(Gathered, clamp(texel + ivec2(0, 1), ivec2(0), limit), 0).rgb;
    vec3 low = min(here, min(min(a, b), min(c, d))), high = max(here, max(max(a, b), max(c, d)));
    vec3 sharp = here + 0.5 * (here - 0.25 * (a + b + c + d));
    fragColor = vec4(clamp(sharp, low, high), 1.0);
}
