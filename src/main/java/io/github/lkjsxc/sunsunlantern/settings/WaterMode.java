package io.github.lkjsxc.sunsunlantern.settings;

import java.util.Locale;
import net.minecraft.network.chat.Component;

public enum WaterMode {
    OFF, FAST, FULL;

    public String key() {
        return name().toLowerCase(Locale.ROOT);
    }

    Component label() {
        return Component.translatable("sunsunlantern.settings.preset." + key());
    }

    static WaterMode parse(String value, WaterMode fallback) {
        for (var mode : values()) {
            if (mode.key().equalsIgnoreCase(value)) {
                return mode;
            }
        }
        return fallback;
    }
}
