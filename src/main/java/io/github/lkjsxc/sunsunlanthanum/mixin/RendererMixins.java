package io.github.lkjsxc.sunsunlanthanum.mixin;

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
        if (mixinClassName.endsWith(".SodiumTerrainMixin")) {
            return loader.isModLoaded("sodium");
        }
        if (mixinClassName.endsWith(".IndigoTerrainMixin")) {
            return !loader.isModLoaded("sodium") && loader.isModLoaded("fabric-renderer-indigo");
        }
        if (mixinClassName.endsWith(".VanillaTerrainMixin")) {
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
