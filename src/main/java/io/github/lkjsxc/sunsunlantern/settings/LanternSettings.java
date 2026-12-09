package io.github.lkjsxc.sunsunlantern.settings;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions.Preset;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

record LanternSettings(boolean bouncedSunlight, boolean sunShadows, boolean skyAndHaze, WaterMode water,
                       boolean wetGround, TorchLightMode torchLight, boolean antiAliasing) {
    static final LanternSettings DEFAULTS = new LanternSettings(true, true, true, WaterMode.FULL, true, TorchLightMode.FULL, true);

    private static final String FILE = "sunsunlantern.properties";
    private static final String LEGACY_FILE = "sunsunlantern-shadows.properties";
    private static final String BOUNCE = "bouncedSunlight";
    private static final String SHADOWS = "sunShadows";
    private static final String SKY = "skyAndHaze";
    private static final String WATER = "water";
    private static final String WET_GROUND = "wetGround";

    private static final String TORCH_LIGHT = "torchLight";
    private static final String ANTI_ALIASING = "antiAliasing";

    enum BouncePath { OFF, LEGACY, MULTI_BOUNCE }

    BouncePath bouncePath(boolean advancedLighting, boolean shaderRenderer, boolean giForcedOff) {
        if (!bouncedSunlight || shaderRenderer) {
            return BouncePath.OFF;
        }
        return advancedLighting && !giForcedOff ? BouncePath.MULTI_BOUNCE : BouncePath.LEGACY;
    }

    LanternSettings withPreset(Preset preset, boolean advancedLighting) {
        return new LanternSettings(preset != Preset.OFF,
            advancedLighting ? preset == Preset.FULL : sunShadows,
            advancedLighting ? preset != Preset.OFF : skyAndHaze,
            advancedLighting ? WaterMode.valueOf(preset.name()) : water,
            advancedLighting ? preset != Preset.OFF : wetGround,
            advancedLighting ? TorchLightMode.valueOf(preset.name()) : torchLight, antiAliasing);
    }

    static LanternSettings load(Path directory) {
        Path file = directory.resolve(FILE);
        try {
            var properties = read(file);
            boolean needsSave = !properties.containsKey(BOUNCE) || !properties.containsKey(SHADOWS)
                || !properties.containsKey(SKY) || !properties.containsKey(WATER)
                || !properties.containsKey(WET_GROUND) || !properties.containsKey(TORCH_LIGHT)
                || !properties.containsKey(ANTI_ALIASING);
            boolean migrate = !properties.containsKey(SHADOWS) && Files.exists(directory.resolve(LEGACY_FILE));
            if (migrate) {
                var legacy = read(directory.resolve(LEGACY_FILE));
                properties.setProperty(SHADOWS, legacy.getProperty(SHADOWS, "true"));
            }
            boolean bounce = Boolean.parseBoolean(properties.getProperty(BOUNCE, "true"));
            boolean shadows = Boolean.parseBoolean(properties.getProperty(SHADOWS, "true"));
            boolean sky = Boolean.parseBoolean(properties.getProperty(SKY, "true"));
            WaterMode fallback = bounce && sky ? (shadows ? WaterMode.FULL : WaterMode.FAST) : WaterMode.OFF;
            var water = WaterMode.parse(properties.getProperty(WATER), fallback);
            boolean wetDefault = bounce || shadows || sky || water != WaterMode.OFF;
            boolean wet = Boolean.parseBoolean(properties.getProperty(WET_GROUND, Boolean.toString(wetDefault)));
            var torchDefault = shadows || water == WaterMode.FULL ? TorchLightMode.FULL
                : bounce || sky || wet || water != WaterMode.OFF ? TorchLightMode.FAST : TorchLightMode.OFF;
            var torch = TorchLightMode.parse(properties.getProperty(TORCH_LIGHT), torchDefault);
            boolean antiAliasing = Boolean.parseBoolean(properties.getProperty(ANTI_ALIASING, "true"));
            var settings = new LanternSettings(bounce, shadows, sky, water, wet, torch, antiAliasing);
            if (needsSave) {
                settings.save(directory);
            }
            return settings;
        } catch (IOException | IllegalArgumentException exception) {
            LanternClient.LOGGER.warn("Could not read Sunsun Lantern settings in {}", directory, exception);
            return DEFAULTS;
        }
    }

    private static Properties read(Path file) throws IOException {
        var properties = new Properties();
        if (Files.exists(file)) {
            try (var reader = Files.newBufferedReader(file)) {
                properties.load(reader);
            }
        }
        return properties;
    }

    void save(Path directory) {
        Path file = directory.resolve(FILE);
        try {
            Files.createDirectories(directory);
            Path temporary = Files.createTempFile(directory, FILE, ".tmp");
            try {
                Files.writeString(temporary, BOUNCE + "=" + bouncedSunlight + "\n" + SHADOWS + "=" + sunShadows
                    + "\n" + SKY + "=" + skyAndHaze + "\n" + WATER + "=" + water.key()
                    + "\n" + WET_GROUND + "=" + wetGround
                    + "\n" + TORCH_LIGHT + "=" + torchLight.key()
                    + "\n" + ANTI_ALIASING + "=" + antiAliasing + "\n");
                try {
                    Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException exception) {
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException exception) {
            LanternClient.LOGGER.warn("Could not save {}", file, exception);
        }
    }
}
