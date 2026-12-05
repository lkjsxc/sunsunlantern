package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Spectrum;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import net.minecraft.client.renderer.ShaderDefines;

/** Meshes and the local transport solver use the same primary radiance coefficients. */
public final class DiffuseShaderDefines {
    public static final ShaderDefines LIGHT = ShaderDefines.builder()
        .define("LANTERN_BEAM", vector(Sun.BEAM))
        .define("LANTERN_SKY_LIGHT", vector(Sun.SKY))
        .define("LANTERN_SKY_FILL", Sun.SKY_FILL)
        .build();

    private static String vector(Spectrum s) {
        return "vec3(" + s.r() + "," + s.g() + "," + s.b() + ")";
    }
    private DiffuseShaderDefines() {}
}
