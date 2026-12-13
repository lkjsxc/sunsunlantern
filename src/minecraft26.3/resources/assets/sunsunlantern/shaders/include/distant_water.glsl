#include <sunsunlantern:atmosphere.glsl>
#include <sunsunlantern:water_optics.glsl>


layout(std140) uniform LanternDistantWater {
    mat4 DistantWaterWorldToClip;
    mat4 DistantWaterClipToWorld;
    vec4 DistantWaterPhase;
    vec4 DistantDepthMapping;
};
uniform sampler2D LanternDistantDepth;
uniform sampler2D LanternDistantColor;

vec4 lanternDistantWater(vec3 position, vec3 dx, vec3 dy, vec3 normal, float sceneDepth) {
    vec3 eyeRay = normalize(position);
    normal *= dot(normal, eyeRay) > 0.0 ? -1.0 : 1.0;
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    vec4 clip = DistantWaterWorldToClip * vec4(position, 1.0);
    vec4 bed = DistantWaterClipToWorld * vec4(clip.xy / clip.w,
        sceneDepth * DistantDepthMapping.x + DistantDepthMapping.y, 1.0);
    vec3 toBed = bed.xyz / bed.w - position;
    float path = max(0.0, dot(toBed, eyeRay));
    float depth = max(0.0, -dot(toBed, normal));
    // Nothing was drawn behind this water: the lowest detail keeps no bed under it. It is deep water, not
    // the provider's own colour, which keeps the day's blue through dusk and the night.
    if (sceneDepth == DistantDepthMapping.z) path = depth = 256.0;
    float surface = smoothstep(0.05, 0.35, depth);
    float shallow = 1.0 - smoothstep(0.65, 1.65, depth);
    vec3 ripple = lanternWaterSpectrum(position, (position + DistantWaterPhase.xyz) / 256.0,
        DistantWaterPhase.w, dx, dy);
    normal = normalize(normal + ripple * (surface * lanternWaterSlopeMasking(clamp(-dot(eyeRay, normal), 0.0, 1.0))));
    float facing = clamp(-dot(eyeRay, normal), 0.0, 1.0);
    float fresnel = lanternWaterFresnel(lanternWaterGrazing(facing, shallow), shallow, surface);
    vec3 transmission = lanternWaterTransmission(path, shallow);
    float alpha = 1.0 - (1.0 - fresnel) * transmission.r;
    vec3 reflectionRay = reflect(eyeRay, normal);
    vec3 horizon;
    vec3 reflected = lanternWaterSkyReflection(reflectionRay, 0.0, horizon);
    vec3 volume = lanternWaterVolume(transmission, shallow);
    volume += texelFetch(LanternDistantColor, pixel, 0).rgb * (transmission - transmission.r);
    // The far composite applies Lantern aerial perspective after this pass.
    // Do not haze the LOD water a second time here.
    vec3 color = (reflected * fresnel + volume * (1.0 - fresnel)) / alpha;
    color += lanternPrimaryTint() * lanternWaterGlint(reflectionRay, shallow, surface) * (1.0 - color) / alpha;
    return vec4(color, alpha);
}
