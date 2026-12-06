package io.github.lkjsxc.sunsunlantern;

import net.fabricmc.loader.api.FabricLoader;

/** The payload occupies unused bits in this one renderer ABI. */
public final class SodiumCompactTint {
    public static final boolean SUPPORTED = FabricLoader.getInstance().getModContainer("sodium")
        .map(mod -> "0.9.2+mc26.3".equals(mod.getMetadata().getVersion().getFriendlyString()))
        .orElse(false);

    private SodiumCompactTint() {}
}
