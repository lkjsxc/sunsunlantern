vec3 lanternTorchColor(int flags) {
    int palette = (flags >> 4) & 7;
    if (palette == 1) return vec3(0.16, 0.85, 1.0);
    if (palette == 2) return vec3(1.0, 0.22, 0.075);
    if (palette == 3) return vec3(1.0, 0.78, 0.33);
    if (palette == 4) return vec3(0.81, 0.94, 1.0);
    if (palette == 5) return vec3(1.0, 0.36, 0.085);
    if (palette == 6) return vec3(1.0, 0.74, 0.43);
    return vec3(1.0, 0.62, 0.31);
}

float lanternTorchFlicker(int flags, ivec3 cell) {
    if ((flags & 128) == 0) return 1.0;
    uvec3 world = uvec3(cell + VolumeOrigin.xyz);
    uint hash = (world.x * 0x8da6b343u) ^ (world.y * 0xd8163841u) ^ (world.z * 0xcb1ab31fu);
    hash ^= hash >> 16;
    float phase = float(hash & 65535u) * (6.2831853 / 65535.0);
    // Both periods divide the clock wrap. Only integer world position sets the phase.
    return 1.0 + 0.034 * sin(TorchFrame.x * 32.0 + phase)
        + 0.015 * sin(TorchFrame.x * 61.0 - phase * 2.0);
}
