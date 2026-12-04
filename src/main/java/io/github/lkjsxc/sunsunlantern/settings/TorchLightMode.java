package io.github.lkjsxc.sunsunlantern.settings;

import java.util.Locale;
import net.minecraft.network.chat.Component;

public enum TorchLightMode {
    OFF, FAST, FULL;

    public String key() {
        return name().toLowerCase(Locale.ROOT);
    }

    Component label() {
        return Component.translatable("sunsunlantern.settings.preset." + key());
    }

    static TorchLightMode parse(String value, TorchLightMode fallback) {
        for (var mode : values()) {
            if (mode.key().equalsIgnoreCase(value)) {
                return mode;
            }
        }
        return fallback;
    }
}
