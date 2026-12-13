package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;

/** Two half floats for a solved unit direction, independent of mask keys and release groups. */
final class GiSunDirection {
    private GiSunDirection() {}

    // Stereographic coordinates on the upper hemisphere. Move the reflected lower
    // hemisphere to a separate disk. See lanternSolvedDirection in coarse_diffuse.glsl.
    static int encode(Sun sun) {
        if (sun == null) return 0;
        double scale = 1 / (1 + Math.abs(sun.y()));
        short u = Float.floatToFloat16((float) (sun.x() * scale + (sun.y() < 0 ? 4 : 0)));
        short v = Float.floatToFloat16((float) (sun.z() * scale));
        return (u & 0xffff) | v << 16;
    }
}
