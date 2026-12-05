package io.github.lkjsxc.sunsunlantern.settings;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;

public final class LanternOptions {
    private static Path directory;
    private static LanternSettings settings = LanternSettings.DEFAULTS;
    private static String shaderRenderer;
    private static boolean advancedLighting;

    private LanternOptions() {}

    public static void initialize() {
        var loader = FabricLoader.getInstance();
        directory = loader.getConfigDir();
        settings = LanternSettings.load(directory);
        if (loader.isModLoaded("iris")) {
            shaderRenderer = "Iris";
        } else if (loader.isModLoaded("vitrail")) {
            shaderRenderer = "Vitrail";
        }

        if (!loader.isModLoaded("sodium")) {
            ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
                if (screen instanceof VideoSettingsScreen video) {
                    Component label = Component.translatable("sunsunlantern.settings.open");
                    var button = Button.builder(label, ignored -> open(video))
                        .width(client.font.width(label) + 12).build();
                    video.layout.addToHeader(button,
                        position -> position.alignHorizontallyRight().alignVerticallyTop().paddingTop(6).paddingRight(8));
                    video.layout.arrangeElements();
                    Screens.getWidgets(video).add(button);
                }
            });
        }
    }

    public static void enableAdvancedLighting() {
        advancedLighting = true;
    }

    static void open(Screen parent) {
        Minecraft.getInstance().gui.setScreen(new LanternSettingsScreen(parent));
    }

    public static boolean shadersInstalled() {
        return shaderRenderer != null;
    }

    static String shaderRenderer() {
        return shaderRenderer;
    }

    static boolean advancedLightingSupported() {
        return advancedLighting;
    }

    public static boolean bounceEnabled() {
        return !shadersInstalled() && settings.bouncedSunlight()
            && !(advancedLighting && Boolean.getBoolean("sunsunlantern.gi"));
    }

    /** The experimental transport replaces legacy bounce only when the user requests it. */
    public static boolean diffuseRequested() {
        return !shadersInstalled() && advancedLighting && settings.bouncedSunlight();
    }

    public static boolean fullDiffuseQuality() {
        return settings.sunShadows();
    }

    public static boolean coloredBounceEnabled() {
        return advancedLightingSupported() && bounceEnabled();
    }

    public static boolean directEnabled() {
        return !shadersInstalled() && advancedLightingSupported() && settings.sunShadows();
    }

    public static boolean skyEnabled() {
        return !shadersInstalled() && advancedLightingSupported() && settings.skyAndHaze();
    }

    public static WaterMode water() {
        return shadersInstalled() || !advancedLightingSupported() ? WaterMode.OFF : settings.water();
    }

    public static boolean wetGroundEnabled() {
        return !shadersInstalled() && advancedLightingSupported() && settings.wetGround();
    }

    static void setBounce(boolean enabled) {
        update(new LanternSettings(enabled, settings.sunShadows(), settings.skyAndHaze(), settings.water(),
            settings.wetGround(), settings.torchLight()));
    }

    static void setDirect(boolean enabled) {
        update(new LanternSettings(settings.bouncedSunlight(), enabled, settings.skyAndHaze(), settings.water(),
            settings.wetGround(), settings.torchLight()));
    }

    static void setSky(boolean enabled) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), enabled, settings.water(),
            settings.wetGround(), settings.torchLight()));
    }

    static void setWater(WaterMode water) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), settings.skyAndHaze(), water,
            settings.wetGround(), settings.torchLight()));
    }

    static void setWetGround(boolean enabled) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), settings.skyAndHaze(),
            settings.water(), enabled, settings.torchLight()));
    }

    public static TorchLightMode torchLight() {
        return shadersInstalled() || !advancedLightingSupported() ? TorchLightMode.OFF : settings.torchLight();
    }

    static void setTorchLight(TorchLightMode mode) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), settings.skyAndHaze(),
            settings.water(), settings.wetGround(), mode));
    }

    static Preset preset() {
        if (!bounceEnabled() && !directEnabled() && !skyEnabled() && water() == WaterMode.OFF && !wetGroundEnabled()
            && torchLight() == TorchLightMode.OFF) {
            return Preset.OFF;
        }
        if (bounceEnabled() && !advancedLightingSupported()) {
            return Preset.FAST;
        }
        if (bounceEnabled() && skyEnabled() && wetGroundEnabled()) {
            if (directEnabled() && water() == WaterMode.FULL && torchLight() == TorchLightMode.FULL) {
                return Preset.FULL;
            }
            if (!directEnabled() && water() == WaterMode.FAST && torchLight() == TorchLightMode.FAST) {
                return Preset.FAST;
            }
        }
        return Preset.CUSTOM;
    }

    static List<Preset> availablePresets() {
        return advancedLightingSupported()
            ? List.of(Preset.FULL, Preset.FAST, Preset.OFF) : List.of(Preset.FAST, Preset.OFF);
    }

    static void setPreset(Preset preset) {
        update(new LanternSettings(preset != Preset.OFF,
            advancedLightingSupported() ? preset == Preset.FULL : settings.sunShadows(),
            advancedLightingSupported() ? preset != Preset.OFF : settings.skyAndHaze(),
            advancedLightingSupported() ? WaterMode.valueOf(preset.name()) : settings.water(),
            advancedLightingSupported() ? preset != Preset.OFF : settings.wetGround(),
            advancedLightingSupported() ? TorchLightMode.valueOf(preset.name()) : settings.torchLight()));
    }

    static void reset() {
        update(LanternSettings.DEFAULTS);
    }

    private static void update(LanternSettings next) {
        if (settings.equals(next)) {
            return;
        }
        boolean bounceChanged = settings.bouncedSunlight() != next.bouncedSunlight();
        settings = next;
        if (bounceChanged && !shadersInstalled()) {
            LanternClient.bouncedSunlightChanged(Minecraft.getInstance());
        }
        next.save(directory);
    }

    enum Preset {
        FULL, FAST, OFF, CUSTOM;

        Component label() {
            return Component.translatable("sunsunlantern.settings.preset." + name().toLowerCase(Locale.ROOT));
        }

        Component description() {
            if (this == FAST && !advancedLightingSupported()) {
                return Component.translatable("sunsunlantern.settings.description.fast_26_2");
            }
            return Component.translatable("sunsunlantern.settings.description." + name().toLowerCase(Locale.ROOT));
        }
    }
}
