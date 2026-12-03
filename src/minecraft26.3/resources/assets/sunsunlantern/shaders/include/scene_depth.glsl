float lanternClipDepth(float depth) {
#ifdef RENDERPEARL_DEPTH_IS_ZERO_TO_ONE
    return depth;
#else
    return depth * 2.0 - 1.0;
#endif
}

vec3 lanternScenePosition(mat4 clipToWorld, vec2 clipXY, float depth) {
    vec4 relative = clipToWorld * vec4(clipXY, lanternClipDepth(depth), 1.0);
    return relative.xyz / relative.w;
}
