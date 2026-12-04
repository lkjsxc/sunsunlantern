package io.github.lkjsxc.sunsunlantern.mixin;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import io.github.lkjsxc.sunsunlantern.water.DistantWaterRenderer;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "net.minecraft.client.renderer.ShaderManager$Configs")
abstract class DistantHorizonsWaterShaderMixin {
    @Shadow public abstract String getShader(Identifier id, ShaderType type);

    @Inject(method = "getShader", at = @At("HEAD"), cancellable = true)
    private void lantern$distantWaterSource(Identifier id, ShaderType type, CallbackInfoReturnable<String> callback) {
        if (!id.equals(DistantWaterRenderer.SHADER)) return;
        boolean vertex = type == ShaderType.VERTEX;
        String source = getShader(Identifier.fromNamespaceAndPath("distanthorizons",
            vertex ? "terrain/blaze/vert" : "terrain/blaze/frag"), type);
        if (source == null) return;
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
                    + "#include <sunsunlantern:distant_water.glsl>\n\nvoid main()")
                .replace("fragColor = vertexColor;", "vec3 lanternDx = dFdx(vertexWorldPos);\n"
                    + "    vec3 lanternDy = dFdy(vertexWorldPos);\n    fragColor = vertexColor;")
                .replace("if (uNoiseEnabled", "if (lanternMaterial == 12u) {\n"
                    + "        fragColor = lanternDistantWater(vertexWorldPos, lanternDx, lanternDy, vNormalIndex);\n"
                    + "        return;\n    }\n    if (uNoiseEnabled"));
        }
    }
}
