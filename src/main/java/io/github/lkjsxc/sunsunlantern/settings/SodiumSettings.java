package io.github.lkjsxc.sunsunlantern.settings;

import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.minecraft.resources.Identifier;

public final class SodiumSettings implements ConfigEntryPoint {
    @Override
    public void registerConfigLate(ConfigBuilder builder) {
        builder.registerOwnModOptions()
            .setNonTintedIcon(Identifier.fromNamespaceAndPath("sunsunlantern", "icon.png"))
            .addPage(builder.createExternalPage()
                .setName(LanternSettingsScreen.TITLE)
                .setScreenConsumer(LanternOptions::open));
    }
}
