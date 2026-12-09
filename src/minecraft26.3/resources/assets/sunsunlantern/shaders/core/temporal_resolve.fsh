#version 330
#extension GL_ARB_separate_shader_objects : require

#include <sunsunlantern:scene_depth.glsl>

layout(std140) uniform TemporalFrame {
    // This frame's clip space to the previous frame's.
    mat4 TemporalReproject;
    // Texel size; whether there is a previous image.
    vec4 TemporalView;
};

uniform sampler2D FrameColor;
uniform sampler2D FrameDepth;
uniform sampler2D History;

layout(location = 0) out vec4 fragColor;

// A sharp reading of the image kept so far. Reading it between its texels every frame it moves would
// soften it a little each time; a Catmull-Rom curve over 4x4 texels, taken as five readings, keeps it.
vec3 lanternKept(vec2 uv) {
    vec2 size = vec2(textureSize(History, 0)), at = uv * size;
    vec2 corner = floor(at - 0.5) + 0.5, f = at - corner;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    vec2 t0 = (corner - 1.0) / size, t3 = (corner + 2.0) / size, t12 = (corner + w2 / w12) / size;
    vec4 sum = vec4(texture(History, vec2(t12.x, t0.y)).rgb, 1.0) * (w12.x * w0.y)
        + vec4(texture(History, vec2(t0.x, t12.y)).rgb, 1.0) * (w0.x * w12.y)
        + vec4(texture(History, t12).rgb, 1.0) * (w12.x * w12.y)
        + vec4(texture(History, vec2(t3.x, t12.y)).rgb, 1.0) * (w3.x * w12.y)
        + vec4(texture(History, vec2(t12.x, t3.y)).rgb, 1.0) * (w12.x * w3.y);
    return max(sum.rgb / sum.a, 0.0);
}

// Brightness and two colour differences. Neighbours of one material differ in brightness far more than in
// colour, so bounds taken here hold a kept colour of another hue out where bounds in red, green and blue
// let it through as a tint.
vec3 lanternApart(vec3 c) {
    return vec3(dot(c, vec3(0.25, 0.5, 0.25)), 0.5 * (c.r - c.b), dot(c, vec3(-0.25, 0.5, -0.25)));
}
vec3 lanternJoined(vec3 c) {
    return vec3(c.x + c.y - c.z, c.x + c.z, c.x - c.y - c.z);
}

void main() {
    ivec2 texel = ivec2(gl_FragCoord.xy);
    vec4 now = texelFetch(FrameColor, texel, 0);
    fragColor = now;
    if (TemporalView.z == 0.0) return;

    // What the neighbours show bounds what this pixel may have kept; the nearest of them says how it moved,
    // so an edge carries its own outline with it.
    vec3 here = lanternApart(now.rgb);
    vec3 low = here, high = here, sum = here, squares = here * here;
    float depth = texelFetch(FrameDepth, texel, 0).r;
    ivec2 limit = textureSize(FrameColor, 0) - 1;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            if (x == 0 && y == 0) continue;
            ivec2 at = clamp(texel + ivec2(x, y), ivec2(0), limit);
            vec3 near = lanternApart(texelFetch(FrameColor, at, 0).rgb);
            low = min(low, near);
            high = max(high, near);
            sum += near;
            squares += near * near;
            // Depth grows toward the camera.
            depth = max(depth, texelFetch(FrameDepth, at, 0).r);
        }
    }
    vec2 uv = gl_FragCoord.xy * TemporalView.xy;
    vec4 before = TemporalReproject * vec4(uv * 2.0 - 1.0, lanternClipDepth(depth), 1.0);
    vec2 beforeUV = before.xy / before.w * 0.5 + 0.5;
    if (before.w <= 0.0 || any(lessThan(beforeUV, vec2(0.0))) || any(greaterThan(beforeUV, vec2(1.0)))) return;

    // The tighter of the neighbours' range and their spread.
    vec3 mean = sum / 9.0, spread = sqrt(max(squares / 9.0 - mean * mean, 0.0));
    low = max(low, mean - 1.25 * spread);
    high = min(high, mean + 1.25 * spread);
    vec3 was = lanternApart(lanternKept(beforeUV)), kept = clamp(was, low, high);
    // Nothing says how an animal, a door or a falling block moved. What was kept of it lies far outside what
    // the neighbours now show; brought inside it would still tint the ground behind it for many frames, so
    // the further outside it was, the more of this frame is taken instead.
    vec3 outside = abs(was - kept) / max(high - low, vec3(1.0 / 64.0));
    float fresh = mix(0.1, 0.85, smoothstep(0.25, 1.25, max(outside.x, max(outside.y, outside.z))));
    fragColor = vec4(max(lanternJoined(mix(kept, here, fresh)), 0.0), now.a);
}
