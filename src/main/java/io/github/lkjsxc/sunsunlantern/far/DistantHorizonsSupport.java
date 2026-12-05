package io.github.lkjsxc.sunsunlantern.far;

import net.fabricmc.loader.api.FabricLoader;

/** The adapter targets the pinned Blaze3D classes and shader layout. */
public final class DistantHorizonsSupport {
    public static boolean available() {
        return FabricLoader.getInstance().getModContainer("distanthorizons")
            .map(mod -> mod.getMetadata().getVersion().getFriendlyString().equals("3.3.4"))
            .orElse(false);
    }
    private DistantHorizonsSupport() {}
}
