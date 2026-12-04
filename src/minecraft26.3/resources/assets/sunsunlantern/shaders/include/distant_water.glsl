#include <sunsunlantern:atmosphere.glsl>
#include <sunsunlantern:water_optics.glsl>
#include <sunsunlantern:scene_depth.glsl>

layout(std140) uniform LanternDistantWater {
    mat4 DistantWaterWorldToClip;
    mat4 DistantWaterClipToWorld;
    vec4 DistantWaterPhase;
};
uniform sampler2D LanternDistantDepth;
uniform sampler2D LanternDistantColor;

vec4 lanternDistantWater(vec3 position, vec3 dx, vec3 dy, uint normalIndex) {
    // DH supplies a flat face normal and water material explicitly. No tint or transparency heuristic.
    vec3 normal = normalIndex == 0u ? vec3(0,-1,0) : normalIndex == 1u ? vec3(0,1,0)
        : normalIndex == 2u ? vec3(0,0,-1) : normalIndex == 3u ? vec3(0,0,1)
        : normalIndex == 4u ? vec3(-1,0,0) : vec3(1,0,0);
    vec3 eyeRay = normalize(position);
    normal *= dot(normal, eyeRay) > 0.0 ? -1.0 : 1.0;
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float sceneDepth = texelFetch(LanternDistantDepth, pixel, 0).r;
    float path = 32.0;
    float depth = 32.0;
    if (sceneDepth > 0.0) {
        vec4 clip = DistantWaterWorldToClip * vec4(position, 1.0);
        vec3 bed = lanternScenePosition(DistantWaterClipToWorld, clip.xy / clip.w, sceneDepth);
        vec3 toBed = bed - position;
        path = max(0.0, dot(toBed, eyeRay));
        depth = max(0.0, -dot(toBed, normal));
    }
    float surface = smoothstep(0.05, 0.35, depth);
    float shallow = 1.0 - smoothstep(0.65, 1.65, depth);
    vec3 ripple = lanternWaterSpectrum(position, (position + DistantWaterPhase.xyz) / 256.0,
        DistantWaterPhase.w, dx, dy);
    normal = normalize(normal + ripple * surface);
    float facing = clamp(-dot(eyeRay, normal), 0.0, 1.0);
    float fresnel = lanternWaterFresnel(lanternWaterGrazing(facing, shallow), shallow, surface);
    vec3 transmission = lanternWaterTransmission(path, shallow);
    float alpha = 1.0 - (1.0 - fresnel) * transmission.r;
    vec3 reflectionRay = reflect(eyeRay, normal);
    vec3 horizon;
    vec3 reflected = lanternWaterSkyReflection(reflectionRay, 0.0, horizon);
    vec3 volume = lanternWaterVolume(transmission, shallow);
    if (sceneDepth > 0.0) {
        volume += texelFetch(LanternDistantColor, pixel, 0).rgb * (transmission - transmission.r);
    }
    // The DH composite applies Lantern aerial perspective after this pass.
    // Do not haze the LOD water a second time here.
    vec3 color = (reflected * fresnel + volume * (1.0 - fresnel)) / alpha;
    color += lanternSunTint() * lanternWaterGlint(reflectionRay, shallow, surface) * (1.0 - color) / alpha;
    return vec4(color, alpha);
}
