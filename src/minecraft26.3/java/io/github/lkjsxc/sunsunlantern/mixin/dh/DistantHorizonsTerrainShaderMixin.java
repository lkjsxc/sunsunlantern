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
            if (!vertex) {
                String tiled = "fragColor.rgb = mix(fragColor.rgb, clampedColor, tile.a);";
                String noise = "if (uNoiseEnabled";
                if (!source.contains(tiled) || !source.contains(noise)
                    || !source.contains("fragColor = vertexColor;")) return;
                callback.setReturnValue(source.replace("void main()", """
                    layout(location = 7) in vec3 lanternCoarseAlbedo;
                    layout(location = 8) in vec2 lanternCoarseBlockSky;
                    layout(location = 9) in vec3 lanternCoarsePosition;
                    #include <sunsunlantern:far_shadow.glsl>
                    #include <sunsunlantern:dh_normal.glsl>
                    void main()""")
                    // Sampling a large LOD quad at its vertices can interpolate light
                    // through a roof. Resolve the same world-space field per fragment.
                    .replace("fragColor = vertexColor;", """
                        fragColor = vertexColor;
                        bool lanternUseMesh = false;
                        vec3 lanternSolved = CoarseGrid.w == 6 ? vec3(0.0) : lanternCoarseValue(
                            lanternCoarseAlbedo, dhNormal(vNormalIndex),
                            lanternCoarsePosition, CoarseGrid.w, lanternUseMesh);
                        // fragColor carries Distant Horizons' own light through its texturing below, and
                        // lanternSolved the tiles'. A tile fades in over the first and out at the end of its reach.
                        float lanternShown = lanternUseMesh ? 0.0 : CoarseGrid.w != 0 ? 1.0
                            : lanternCoarseShown(dhNormal(vNormalIndex), lanternCoarsePosition);
                        if (!any(greaterThan(lanternCoarseBlockSky, vec2(0.0)))) fragColor.rgb = vec3(0.0);
                        float lanternNightWeight = lanternShown < 1.0 ? lanternMeshFarWeight(lanternCoarseBlockSky) : 0.0;
                        vec3 lanternNightMesh = vec3(0.0);
                        if (lanternNightWeight > 0.0) {
                            lanternNightMesh = lanternMeshFarShadowed(lanternCoarseAlbedo, dhNormal(vNormalIndex),
                                lanternCoarseBlockSky.y, lanternCoarsePosition + CoarseFraction.xyz);
                        }""")
                    .replace("if (vTextureTileId != 0u)", "if (CoarseGrid.w <= 1 && vTextureTileId != 0u)")
                    .replace(tiled, tiled + """

                                lanternNightMesh *= mix(vec3(1.0), tile.rgb * 2.0, tile.a);
                                lanternSolved *= mix(vec3(1.0), tile.rgb * 2.0, tile.a);""")
                    .replace(noise, """
                        if (CoarseGrid.w != 0) {
                            fragColor.rgb = CoarseGrid.w <= 4 ? giToDisplay(lanternSolved) : lanternSolved;
                        } else {
                            if (lanternNightWeight > 0.0) {
                                fragColor.rgb = mix(fragColor.rgb, lanternDisplay(lanternNightMesh, CoarseBeam.w), lanternNightWeight);
                            }
                            if (lanternShown > 0.0) {
                                fragColor.rgb = mix(fragColor.rgb, lanternDisplay(lanternSolved, CoarseBeam.w), lanternShown);
                            }
                        }
                        if (CoarseGrid.w == 0 && uNoiseEnabled"""));
            } else if (source.contains("vertexColor *= vColor;") && source.contains("uint lights = meta & 0xFFu;")) {
                // LodQuadBuilder.putVertex packs sky | (block << 4). The two names
                // in the Blaze3D vertex shader describe lightmap axes in reverse.
                // DH bakes a provider-owned per-normal scalar into vColor. Restore
                // its material magnitude before the shared transport, retaining the
                // provider's existing 8-bit color quantization.
                callback.setReturnValue(source.replace("void main()", """
                    layout(location = 7) out vec3 lanternCoarseAlbedo;
                    layout(location = 8) out vec2 lanternCoarseBlockSky;
                    layout(location = 9) out vec3 lanternCoarsePosition;
                    #include <sunsunlantern:coarse_diffuse.glsl>
                    layout(std140) uniform LanternDistantMaterial {
                        vec4 DistantShade0;
                        vec4 DistantShade1;
                        ivec4 FarShadowWindow0;
                        ivec4 FarShadowWindow1;
                        vec4 FarShadowState;
                    };
                    void main()""").replace("uint lights = meta & 0xFFu;", """
                        uint lights = meta & 0xFFu;
                        // DH's displayed position uses absolute floats and optional earth curvature.
                        // Address the undeformed voxel surface before either can move its receiver key.
                        lanternCoarsePosition = vec3(ivec3(uModelOffset) - CoarseCamera.xyz + ivec3(vPosition))
                            - CoarseFraction.xyz;
                        float materialShade = irisNormal < 4u ? DistantShade0[int(irisNormal)]
                            : DistantShade1[int(irisNormal - 4u)];
                        lanternCoarseAlbedo = uIsWhiteWorld ? vec3(1.0) : clamp(vColor.rgb / materialShade, 0.0, 1.0);
                        lanternCoarseBlockSky = vec2(float(lights >> 4u), float(lights & 15u)) / 15.0;"""));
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
