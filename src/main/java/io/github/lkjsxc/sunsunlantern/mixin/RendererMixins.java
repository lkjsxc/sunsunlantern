package io.github.lkjsxc.sunsunlantern.mixin;

import io.github.lkjsxc.sunsunlantern.SodiumCompactTint;
import io.github.lkjsxc.sunsunlantern.far.DistantHorizonsSupport;
import java.util.List;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

public final class RendererMixins implements IMixinConfigPlugin {
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        var loader = FabricLoader.getInstance();
        if (loader.isModLoaded("iris") || loader.isModLoaded("vitrail")) {
            return false;
        }
        if (mixinClassName.contains(".mixin.dh.")) {
            return DistantHorizonsSupport.available();
        }
        if (mixinClassName.endsWith(".SodiumCompactTintMixin") || mixinClassName.endsWith(".SodiumPipelineCacheMixin")) {
            return SodiumCompactTint.SUPPORTED;
        }
        if (mixinClassName.endsWith(".SodiumTerrainMixin") || mixinClassName.endsWith(".SodiumMeshTimingMixin")
            || mixinClassName.endsWith(".WaterSodiumTerrainMixin")) {
            return loader.isModLoaded("sodium");
        }
        if (mixinClassName.endsWith(".IndigoTerrainMixin")) {
            return !loader.isModLoaded("sodium") && loader.isModLoaded("fabric-renderer-indigo");
        }
        if (mixinClassName.endsWith(".VanillaTerrainMixin") || mixinClassName.endsWith(".VanillaMeshTimingMixin")
            || mixinClassName.endsWith(".WaterStockTerrainMixin")) {
            return !loader.isModLoaded("sodium");
        }
        return true;
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
