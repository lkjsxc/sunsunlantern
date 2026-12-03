package io.github.lkjsxc.sunsunlantern.mixin;

import com.mojang.renderpearl.api.pipeline.ShaderType;
import io.github.lkjsxc.sunsunlantern.water.WaterPipelines;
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
        boolean sodium = id.equals(WaterPipelines.SODIUM);
        if (!sodium && !id.equals(WaterPipelines.STOCK)) {
            return;
        }
        String source = getShader(sodium ? WaterPipelines.SODIUM_SOURCE : WaterPipelines.STOCK_SOURCE, type);
        if (source == null) {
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
