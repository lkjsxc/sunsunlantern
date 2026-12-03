package io.github.lkjsxc.sunsunlantern.settings;

import com.mojang.blaze3d.platform.InputConstants;
import io.github.lkjsxc.sunsunlantern.LanternClient;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

public final class LanternOptions {
    private static Path directory;
    private static LanternSettings settings = LanternSettings.DEFAULTS;
    private static String shaderRenderer;
    private static KeyMapping.Category category;
    private static KeyMapping open;
    private static KeyMapping bounce;
    private static KeyMapping direct;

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

        category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("sunsunlantern", "settings"));
        // The old name can retain a saved B binding, so use a new name for the unbound shortcut.
        bounce = registerKey("key.sunsunlantern.bounce_toggle", InputConstants.UNKNOWN.getValue());
        open = registerKey("key.sunsunlantern.settings", InputConstants.UNKNOWN.getValue());
        ClientTickEvents.END_CLIENT_TICK.register(LanternOptions::tick);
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
        direct = registerKey("key.sunsunlantern.shadow_toggle", InputConstants.KEY_J);
    }

    private static KeyMapping registerKey(String name, int key) {
        return KeyMappingHelper.registerKeyMapping(new KeyMapping(name, key, category));
    }

    static void open(Screen parent) {
        Minecraft.getInstance().gui.setScreen(new LanternSettingsScreen(parent));
    }

    private static void tick(Minecraft client) {
        while (bounce.consumeClick()) {
            toggleBounce(client);
        }
        if (direct != null) {
            while (direct.consumeClick()) {
                toggleDirect(client);
            }
        }
        if (open.consumeClick()) {
            while (open.consumeClick()) {
                // One screen is enough for all pending presses.
            }
            open(client.gui.screen());
        }
    }

    static boolean handleKey(Minecraft client, KeyEvent event) {
        if (bounce.matches(event)) {
            toggleBounce(client);
            return true;
        }
        if (direct != null && direct.matches(event)) {
            toggleDirect(client);
            return true;
        }
        return false;
    }

    private static void toggleBounce(Minecraft client) {
        if (shaderRenderer == null) {
            setBounce(!bounceEnabled());
            showToggle(client, "message.sunsunlantern.", bounceEnabled());
            LanternClient.LOGGER.info("Bounced sunlight toggled {}", bounceEnabled() ? "on" : "off");
        }
    }

    private static void toggleDirect(Minecraft client) {
        if (shaderRenderer == null) {
            setDirect(!directEnabled());
            showToggle(client, "message.sunsunlantern.shadows_", directEnabled());
            LanternClient.LOGGER.info("Sun shadows toggled {}", directEnabled() ? "on" : "off");
        }
    }

    private static void showToggle(Minecraft client, String messagePrefix, boolean enabled) {
        if (client.player != null) {
            client.player.sendOverlayMessage(Component.translatable(messagePrefix + (enabled ? "on" : "off")));
        }
    }

    public static boolean shadersInstalled() {
        return shaderRenderer != null;
    }

    static String shaderRenderer() {
        return shaderRenderer;
    }

    static boolean advancedLightingSupported() {
        return direct != null;
    }

    public static boolean bounceEnabled() {
        return !shadersInstalled() && settings.bouncedSunlight();
    }

    public static boolean directEnabled() {
        return !shadersInstalled() && advancedLightingSupported() && settings.sunShadows();
    }

    public static boolean skyEnabled() {
        return !shadersInstalled() && advancedLightingSupported() && settings.skyAndHaze();
    }

    static void setBounce(boolean enabled) {
        update(new LanternSettings(enabled, settings.sunShadows(), settings.skyAndHaze()));
    }

    static void setDirect(boolean enabled) {
        update(new LanternSettings(settings.bouncedSunlight(), enabled, settings.skyAndHaze()));
    }

    static void setSky(boolean enabled) {
        update(new LanternSettings(settings.bouncedSunlight(), settings.sunShadows(), enabled));
    }

    static Preset preset() {
        if (!bounceEnabled() && !directEnabled() && !skyEnabled()) {
            return Preset.OFF;
        }
        if (bounceEnabled() && (skyEnabled() || !advancedLightingSupported())) {
            return directEnabled() ? Preset.FULL : Preset.FAST;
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
            advancedLightingSupported() ? preset != Preset.OFF : settings.skyAndHaze()));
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
