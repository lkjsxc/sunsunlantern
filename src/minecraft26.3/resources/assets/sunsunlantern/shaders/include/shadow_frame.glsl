layout(std140) uniform ShadowFrame {
    mat4 WorldToView;
    vec4 CameraInVolume;
    ivec4 AtlasOffset;
    ivec4 VolumeOrigin;
    vec4 SunDirectionStrength;
    ivec4 BounceOrigin;
    vec4 ShadowBeam;
#ifdef LANTERN_TORCH
    vec4 TorchFrame;
#endif
#ifdef LANTERN_WET
    vec4 WetGround;
    vec4 PuddleRain;
#endif
};
