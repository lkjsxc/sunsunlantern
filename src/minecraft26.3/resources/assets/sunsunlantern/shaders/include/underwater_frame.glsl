layout(std140) uniform LanternUnderwater {
    mat4 UnderwaterClipToWorld;
    vec4 WaterBiomeTint;
    vec4 WaterFogTint;
    vec4 WaterSurface;
    vec4 WaterSun;
    vec4 WaterFogRange;
    vec4 WaterOriginalFog;
};
