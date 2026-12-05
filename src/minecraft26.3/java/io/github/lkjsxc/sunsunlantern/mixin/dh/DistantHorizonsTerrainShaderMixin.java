package io.github.lkjsxc.sunsunlantern.mixin.dh;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import io.github.lkjsxc.sunsunlantern.far.dh.DistantTerrainPipelines;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "net.minecraft.client.renderer.ShaderManager$Configs")
abstract class DistantHorizonsTerrainShaderMixin {
    @Shadow public abstract String getShader(Identifier id, ShaderType type);

    @Inject(method = "getShader", at = @At("HEAD"), cancellable = true)
    private void lantern$distantWaterSource(Identifier id, ShaderType type, CallbackInfoReturnable<String> callback) {
        boolean opaque = id.equals(DistantTerrainPipelines.OPAQUE);
        if (!opaque && !id.equals(DistantTerrainPipelines.SHADER)) return;
        boolean vertex = type == ShaderType.VERTEX;
        String source = getShader(Identifier.fromNamespaceAndPath("distanthorizons",
            vertex ? "terrain/blaze/vert" : "terrain/blaze/frag"), type);
        if (source == null) return;
        if (opaque) {
            String position = "vertexWorldPos = vPosition.xyz + (uModelOffset - uCameraPos);";
            if (!vertex) {
                String tile = "clamp(fragColor.rgb * (tile.rgb * 2.0), 0.0, 1.0)";
                String tinted = "fragColor.rgb = mix(fragColor.rgb, clampedColor, tile.a);";
                String noise = "if (uNoiseEnabled";
                if (!source.contains(tile) || !source.contains(tinted) || !source.contains(noise)) return;
                callback.setReturnValue(source.replace("void main()", """
                    #include <sunsunlantern:atmosphere.glsl>
                    #include <sunsunlantern:dh_normal.glsl>
                    #include <sunsunlantern:retained_diffuse.glsl>
                    layout(location = 7) in vec3 lanternRetainedPosition;
                    layout(location = 8) in vec3 lanternRetainedAlbedo;
                    void main()""")
                    .replace("fragColor = vertexColor;", "vec3 material = lanternRetainedAlbedo;\n    fragColor = vertexColor;")
                    .replace(tile, "fragColor.rgb * (tile.rgb * 2.0)")
                    .replace(tinted, tinted + "\n        material *= mix(vec3(1.0), tile.rgb * 2.0, tile.a);")
                    .replace(noise, """
                        fragColor.rgb = lanternRetainedDiffuse(fragColor.rgb, clamp(material, 0.0, 1.0),
                            lanternRetainedPosition, dhNormal(vNormalIndex));
                        fragColor.rgb = lanternDisplay(fragColor.rgb, AtmosphereBeam.w);
                        """ + noise));
            } else if (source.contains("vertexColor *= vColor;") && source.contains(position)) {
                // LodQuadBuilder.putVertex packs sky | (block << 4). The two names
                // in the Blaze3D vertex shader describe lightmap axes in reverse.
                callback.setReturnValue(source.replace("void main()", """
                    #include <sunsunlantern:atmosphere.glsl>
                    #include <sunsunlantern:coarse_diffuse.glsl>
                    #include <sunsunlantern:dh_normal.glsl>
                    layout(location = 7) out vec3 lanternRetainedPosition;
                    layout(location = 8) out vec3 lanternRetainedAlbedo;
                    void main()""")
                    .replace(position, position + "\n    lanternRetainedPosition = vertexWorldPos;\n    lanternRetainedAlbedo = vColor.rgb;")
                    .replace("vertexColor *= vColor;", """
                        vertexColor *= vColor;
                        vertexColor.rgb = lanternCoarseLinear(vColor.rgb, vertexColor.rgb, dhNormal(irisNormal),
                            vec2(float(lights >> 4u), float(lights & 15u)) / 15.0, AtmospherePrimary, AtmosphereBeam.rgb, AtmosphereSkyLight);"""));
            }
            return;
        }
        if (vertex) {
            if (!source.contains("vTextureTileId = textureTile;")) return;
            callback.setReturnValue(source
                .replace("void main()", "layout(location = 7) flat out uint lanternMaterial;\n\nvoid main()")
                .replace("vTextureTileId = textureTile;", "vTextureTileId = textureTile;\n    lanternMaterial = irisMaterial;"));
        } else {
            if (!source.contains("fragColor = vertexColor;") || !source.contains("if (uNoiseEnabled")) return;
            // DH 3.3.4 EDhApiBlockMaterial.WATER = 12. Keep its existing clip/dither
            // and only replace that material, after computing derivatives in uniform flow.
            callback.setReturnValue(source
                .replace("void main()", "layout(location = 7) flat in uint lanternMaterial;\n"
                    + "#include <sunsunlantern:dh_normal.glsl>\n#include <sunsunlantern:distant_water.glsl>\n\nvoid main()")
                .replace("fragColor = vertexColor;", "vec3 lanternDx = dFdx(vertexWorldPos);\n"
                    + "    vec3 lanternDy = dFdy(vertexWorldPos);\n    fragColor = vertexColor;")
                .replace("if (uNoiseEnabled", "if (lanternMaterial == 12u) {\n        float depth = texelFetch(LanternDistantDepth, ivec2(gl_FragCoord.xy), 0).r;\n        if (depth != DistantDepthMapping.z) {\n"
                    + "        fragColor = lanternDistantWater(vertexWorldPos, lanternDx, lanternDy, dhNormal(vNormalIndex), depth);\n"
                    + "        return;\n        }\n    }\n    if (uNoiseEnabled"));
        }
    }
}
