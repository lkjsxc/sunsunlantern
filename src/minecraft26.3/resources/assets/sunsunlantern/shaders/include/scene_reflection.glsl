vec4 lanternSceneReflection(vec3 surface, vec3 direction, mat4 worldToClip, mat4 clipToWorld,
                            sampler2D sceneDepth, sampler2D sceneColor) {
#ifdef LANTERN_PUDDLE_REFLECTIONS
    // A still mirror needs closer sampling and silhouette support for thin posts and frames.
    const int steps = 26;
    const vec3 spacing = vec3(0.18, 0.20, 0.060);
    const vec2 elevationFade = vec2(0.005, 0.06);
    const vec2 borderFade = vec2(0.012, 0.065);
    const float supportOffset = 1.0;
    const vec2 supportFade = vec2(0.3, 2.8);
    const bool searchPastMiss = true;
#else
    const int steps = 18;
    const vec3 spacing = vec3(0.36, 0.35, 0.13);
    const vec2 elevationFade = vec2(0.018, 0.12);
    const vec2 borderFade = vec2(0.025, 0.15);
    const float supportOffset = 2.0;
    const vec2 supportFade = vec2(0.0, 4.0);
    const bool searchPastMiss = false;
#endif
    float elevation = smoothstep(elevationFade.x, elevationFade.y, direction.y);
    if (elevation <= 0.0) {
        return vec4(0.0);
    }
    float previousDistance = 0.1;
    for (int stepIndex = 0; stepIndex < steps; ++stepIndex) {
        float step = float(stepIndex);
        float distance = spacing.x + step * (spacing.y + spacing.z * step);
        vec4 clip = worldToClip * vec4(surface + direction * distance, 1.0);
        if (clip.w <= 0.0) {
            break;
        }
        vec3 ndc = clip.xyz / clip.w;
        vec2 uv = ndc.xy * 0.5 + 0.5;
        vec2 border = min(uv, 1.0 - uv);
        if (min(border.x, border.y) < 0.012) {
            break;
        }
        float depth = texture(sceneDepth, uv).r;
        if (depth > 0.0 && lanternClipDepth(depth) > ndc.z) {
            float low = previousDistance;
            float high = distance;
            for (int i = 0; i < 4; ++i) {
                float mid = (low + high) * 0.5;
                vec4 test = worldToClip * vec4(surface + direction * mid, 1.0);
                ndc = test.xyz / test.w;
                uv = ndc.xy * 0.5 + 0.5;
                depth = texture(sceneDepth, uv).r;
                if (depth > 0.0 && lanternClipDepth(depth) > ndc.z) {
                    high = mid;
                } else {
                    low = mid;
                }
            }
            if (depth <= 0.0 || lanternClipDepth(depth) <= ndc.z) {
                vec4 hit = worldToClip * vec4(surface + direction * high, 1.0);
                ndc = hit.xyz / hit.w;
                uv = ndc.xy * 0.5 + 0.5;
                depth = texture(sceneDepth, uv).r;
            }
            if (depth <= 0.0 || lanternClipDepth(depth) <= ndc.z) {
                if (searchPastMiss) {
                    previousDistance = distance;
                    continue;
                }
                return vec4(0.0);
            }
            vec3 hitPosition = lanternScenePosition(clipToWorld, ndc.xy, depth);
            float thickness = length(hitPosition - (surface + direction * high));
            float tolerance = 0.55 + 0.012 * high;
            float alignment = 1.0 - smoothstep(0.10, tolerance, thickness);
            border = min(uv, 1.0 - uv);
            float edge = smoothstep(borderFade.x, borderFade.y, min(border.x, border.y));
            float range = 1.0 - smoothstep(13.0, 39.0, high);
            float confidence = elevation * edge * range * alignment;
            if (confidence <= 0.0) {
                // The first depth crossing can be a foreground silhouette the ray passes behind.
                if (searchPastMiss) {
                    previousDistance = distance;
                    continue;
                }
                return vec4(0.0);
            }
            // Feather depth discontinuities so a hit slipping off a silhouette eases back to the sky.
            vec2 texel = 1.0 / vec2(textureSize(sceneDepth, 0));
            float support = 0.0;
            for (int i = 0; i < 4; i++) {
                vec2 offset = i < 2 ? vec2(i == 0 ? -1.0 : 1.0, 0.0) : vec2(0.0, i == 2 ? -1.0 : 1.0);
                vec2 neighbor = uv + offset * texel * supportOffset;
                float nearbyDepth = texture(sceneDepth, neighbor).r;
                if (nearbyDepth > 0.0) {
                    vec3 nearby = lanternScenePosition(clipToWorld, neighbor * 2.0 - 1.0, nearbyDepth);
                    support += 1.0 - smoothstep(tolerance, tolerance * 3.0, length(nearby - hitPosition));
                }
            }
            float weight = confidence * smoothstep(supportFade.x, supportFade.y, support);
            if (!searchPastMiss || weight > 0.0) {
                return vec4(texture(sceneColor, uv).rgb, weight);
            }
        }
        previousDistance = distance;
    }
    return vec4(0.0);
}
