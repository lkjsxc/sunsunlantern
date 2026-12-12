package io.github.lkjsxc.sunsunlantern.mixin;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import io.github.lkjsxc.sunsunlantern.water.WaterPipelines;
import io.github.lkjsxc.sunsunlantern.shadow.EntityShaderSource;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "net.minecraft.client.renderer.ShaderManager$Configs")
abstract class WaterShaderSourceMixin {
    @Shadow public abstract String getShader(Identifier id, ShaderType type);

    @Inject(method = "getShader", at = @At("HEAD"), cancellable = true)
    private void lantern$waterSource(Identifier id, ShaderType type, CallbackInfoReturnable<String> callback) {
        if (id.equals(GiTerrain.ENTITY)) {
            String entity = getShader(GiTerrain.ENTITY_SOURCE, type);
            String patched = entity == null ? null : EntityShaderSource.patch(entity, type == ShaderType.VERTEX);
            // Unpatched, the stages would not match the pipeline's layout: leave it unbuilt.
            if (patched != null) callback.setReturnValue(patched);
            return;
        }
        boolean compactTint = id.equals(GiTerrain.SODIUM_TINT);
        boolean diffuse = id.equals(GiTerrain.STOCK) || id.equals(GiTerrain.SODIUM) || compactTint;
        boolean sodium = id.equals(WaterPipelines.SODIUM) || id.equals(GiTerrain.SODIUM) || compactTint;
        if (!diffuse && !sodium && !id.equals(WaterPipelines.STOCK)) {
            return;
        }
        String source = getShader(sodium ? WaterPipelines.SODIUM_SOURCE : WaterPipelines.STOCK_SOURCE, type);
        if (source == null) {
            return;
        }
        if (diffuse) {
            // The optional GI pipeline can only bind when both stages match the shader hooks.
            if (!source.contains("void main() {")) return;
            String position = sodium ? "vec3 position = _vert_position + translation;"
                : "vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;";
            if (type == ShaderType.VERTEX && source.contains(position)) {
                String magnitude = compactTint ? """
                    uint authoredPeak = ((a_Position.x >> 30u) & 1u) | ((a_Position.y >> 30u) << 1u)
                        | (a_LightAndData.z & 248u);
                    lanternAuthoredPeak = (a_Position.x >> 31u) != 0u ? float(authoredPeak) / 255.0 : 1.0;
                    """ : "lanternAuthoredPeak = 1.0;";
                callback.setReturnValue(source.replace("void main() {", "layout(location = 5) out vec3 lanternGiPosition;\nlayout(location = 6) out vec2 lanternBlockSky;\nlayout(location = 7) out vec3 lanternMaterialTint;\nlayout(location = 8) out float lanternAuthoredPeak;\nvoid main() {")
                    .replace(position, position + "\n    lanternGiPosition = " + (sodium
                        ? "position;\n    lanternBlockSky = clamp((_vert_tex_light_coord * 16.0 - 0.5) / 15.0, 0.0, 1.0);\n    lanternMaterialTint = _vert_color.rgb;"
                        : "pos;\n    lanternBlockSky = clamp(vec2(UV2) / 240.0, 0.0, 1.0);\n    lanternMaterialTint = Color.rgb;") + "\n    " + magnitude));
            } else if (type == ShaderType.FRAGMENT) {
                String shaded = sodium ? "color *= v_Color; // Apply per-vertex color modulator" : " * vertexColor;";
                String finalColor = "fragColor = calculateFinalColor(color);";
                if (!source.contains(shaded) || !source.contains(finalColor)) return;
                String replace = sodium ? "vec4 lanternAlbedo = color;\n    color *= v_Color;"
                    : ";\n    vec4 lanternAlbedo = color;\n    color *= vertexColor;";
                callback.setReturnValue(source.replace(shaded, replace)
                    .replace("void main() {", "#include <sunsunlantern:gi_terrain.glsl>\n#include <sunsunlantern:far_shadow.glsl>\n\nvoid main() {")
                    .replace(finalColor, """
                        float coverage;
                        vec3 normal;
                        // Preserve the mesh orientation: lanternDiffuse returns the
                        // ground normal for a crossed plant after finding its support.
                        vec3 coarseNormal = normalize(cross(dFdx(lanternGiPosition), dFdy(lanternGiPosition)));
                        if (dot(coarseNormal, lanternGiPosition) > 0.0) coarseNormal = -coarseNormal;
                        // Mesh RGB includes baked AO/directional shade (Sodium packs
                        // tint * AO). The local field already integrates visibility.
                        // Restore the independent pre-AO peak when the mesh supplies it.
                        // Both transport resolutions use this same authored material.
                        float tintPeak = max(lanternMaterialTint.r, max(lanternMaterialTint.g, lanternMaterialTint.b));
                        vec3 localTint = tintPeak > 0.0 ? (lanternMaterialTint / tintPeak) * lanternAuthoredPeak : vec3(0.0);
                        // A face inside its cell keeps the occlusion its own model bakes.
                        localTint *= lanternMeshShade(coarseNormal);
                        vec3 gi = lanternDiffuse(lanternAlbedo.rgb * localTint, coverage, normal);
                        if (GiOptions.y == 0) {
                            vec3 radiance = gi;
                            bool useMesh = false;
                            if (coverage < 1.0) {
                                vec3 coarse = lanternCoarseValue(lanternAlbedo.rgb * localTint,
                                    coarseNormal, lanternGiPosition, 0, useMesh);
                                if (!useMesh) radiance = mix(coarse, gi, coverage);
                            }
                            vec3 displayed = lanternDisplay(radiance, GiBeam.w);
                            if (useMesh) {
                                bool meshLit = any(greaterThan(lanternBlockSky, vec2(0.0)));
                                vec3 mesh = meshLit ? color.rgb : vec3(0.0);
                                // Until its tile has a table, a face the Sun does not reach takes the light
                                // Distant Horizons terrain has without one: the open sky. The Sun is cut by
                                // the face's own direction and by the far terrain's heights. Where the Sun
                                // reaches by day the mesh keeps the light it brought.
                                float nightWeight = lanternMeshFarWeight(lanternBlockSky);
                                if (nightWeight > 0.0) {
                                    vec3 local = lanternGiPosition + CoarseFraction.xyz;
                                    vec3 night = lanternMeshFarShadowed(lanternAlbedo.rgb * localTint,
                                        coarseNormal, lanternBlockSky.y, local);
                                    float sunlit = CoarseMesh.w * lanternMeshFarSunShare(coarseNormal, lanternBlockSky.y, local);
                                    mesh = mix(mesh, mix(lanternDisplay(night, GiBeam.w), mesh, sunlit), nightWeight);
                                }
                                displayed = mix(mesh, displayed, coverage);
                            }
                            vec4 mapped = vec4(displayed, color.a);
                            // A completely unlit surface in a sky-occluded room must not
                            // acquire native fog radiance at the near/coarse transition.
                            bool nativeFog = GiOptions.w != 0 || any(greaterThan(displayed, vec3(0.0)));
                            fragColor = coverage < 1.0 && nativeFog
                                ? mix(calculateFinalColor(mapped), mapped, coverage) : mapped;
                        } else if (GiOptions.y == 6) {
                            fragColor = calculateFinalColor(vec4(0, 0, 0, color.a));
                        } else {
                            vec3 distanceToEye = abs(lanternGiPosition);
                            vec3 inDomain = GiCameraInDomain.xyz + lanternGiPosition;
                            bool coarseInspection = max(distanceToEye.x, max(distanceToEye.y, distanceToEye.z))
                                > float(GiOptions.x) * LANTERN_FULL_RADIUS
                                || any(lessThan(inDomain, vec3(0.0)))
                                || any(greaterThanEqual(inDomain, vec3(float(GiOptions.x))));
                            vec3 inspected = coarseInspection ? lanternCoarseInspect(
                                lanternAlbedo.rgb * localTint, coarseNormal, lanternGiPosition, GiOptions.y) : gi;
                            fragColor = vec4(inspected, color.a);
                        }"""));
            }
            return;
        }
        if (type == ShaderType.VERTEX) {
            String position = sodium
                ? "vec3 position = _vert_position + translation;"
                : "vec3 pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset;";
            if (source.contains(position)) {
                callback.setReturnValue(source
                    .replace("void main() {", "layout(location = 5) out vec3 lanternSurface;\n\nvoid main() {")
                    .replace(position, position + "\n    lanternSurface = " + (sodium ? "position;" : "pos;")));
            }
        } else {
            String sample = sodium ? "color *= v_Color;" : "* vertexColor;";
            if (source.contains(sample)) {
                callback.setReturnValue(source
                    .replace("void main() {", "#include <sunsunlantern:water.glsl>\n\nvoid main() {")
                    .replace(sample, sample + "\n    color = lanternWater(color, "
                        + (sodium ? "v_TexCoord" : "texCoord0") + ");"));
            }
        }
    }
}
