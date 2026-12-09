package io.github.lkjsxc.sunsunlantern.settings;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.settings.LanternSettings.BouncePath;
import java.nio.file.Path;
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
    private static final boolean GI_FORCED_OFF = "false".equalsIgnoreCase(System.getProperty("sunsunlantern.gi"));
    private static Path directory;
    private static volatile LanternSettings settings = LanternSettings.DEFAULTS;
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

    /** Whether the saved bounce choice is on and the renderer permits either lighting path. */
    public static boolean bounceEnabled() {
        return bouncePath(settings) != BouncePath.OFF;
    }

    /** Whether the installed renderer and current settings allow multi-bounce terrain lighting. */
    public static boolean giEnabled() {
        return bouncePath(settings) == BouncePath.MULTI_BOUNCE;
    }

    /** Whether terrain meshes should use the skylight lift and the legacy bounce calculation. */
    public static boolean legacyBounceEnabled() {
        return bouncePath(settings) == BouncePath.LEGACY;
    }

    /** Whether this renderer runs multi-bounce lighting once the bounce setting is on. */
    static boolean multiBounceSupported() {
        return bouncePath(LanternSettings.DEFAULTS) == BouncePath.MULTI_BOUNCE;
    }

    private static BouncePath bouncePath(LanternSettings candidate) {
        return candidate.bouncePath(advancedLightingSupported(), shadersInstalled(), GI_FORCED_OFF);
    }

    /** Full and Fast select the corresponding quality of the same diffuse solver. */
    public static boolean fullDiffuseQuality() {
        return settings.sunShadows();
    }

    public static boolean coloredBounceEnabled() {
        return advancedLightingSupported() && legacyBounceEnabled();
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

    /** Changes the persisted bounce choice and refreshes legacy meshes when that path changes. */
    static void setBounce(boolean enabled) {
        update(new LanternSettings(enabled, settings.sunShadows(), settings.skyAndHaze(), settings.water(),
            settings.wetGround(), settings.torchLight(), settings.antiAliasing()));
    }

    static void setDirect(boolean enabled) {
        update(new LanternSettings(settings.bouncedSunlight(), enabled, settings.skyAndHaze(), settings.water(),
            settings.wetGround(), settings.torchLight(), settings.antiAliasing()));
    }

    static void setSky(boolean enabled) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), enabled, settings.water(),
            settings.wetGround(), settings.torchLight(), settings.antiAliasing()));
    }

    static void setWater(WaterMode water) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), settings.skyAndHaze(), water,
            settings.wetGround(), settings.torchLight(), settings.antiAliasing()));
    }

    static void setWetGround(boolean enabled) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), settings.skyAndHaze(),
            settings.water(), enabled, settings.torchLight(), settings.antiAliasing()));
    }

    public static TorchLightMode torchLight() {
        return shadersInstalled() || !advancedLightingSupported() ? TorchLightMode.OFF : settings.torchLight();
    }

    static void setTorchLight(TorchLightMode mode) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), settings.skyAndHaze(),
            settings.water(), settings.wetGround(), mode, settings.antiAliasing()));
    }

    /** Smooth edges gathered over frames; its own choice, outside the presets. */
    public static boolean antiAliasingEnabled() {
        return !shadersInstalled() && advancedLightingSupported() && settings.antiAliasing();
    }

    static void setAntiAliasing(boolean enabled) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), settings.skyAndHaze(),
            settings.water(), settings.wetGround(), settings.torchLight(), enabled));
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

    static void setPreset(Preset preset) {
        update(settings.withPreset(preset, advancedLightingSupported()));
    }

    static void reset() {
        update(LanternSettings.DEFAULTS);
    }

    private static void update(LanternSettings next) {
        if (settings.equals(next)) {
            return;
        }
        boolean hadLegacyBounce = legacyBounceEnabled();
        settings = next;
        if (hadLegacyBounce != legacyBounceEnabled()) {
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
