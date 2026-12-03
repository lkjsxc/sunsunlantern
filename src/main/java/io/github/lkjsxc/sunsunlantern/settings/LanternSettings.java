package io.github.lkjsxc.sunsunlantern.settings;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

record LanternSettings(boolean bouncedSunlight, boolean sunShadows, boolean skyAndHaze, WaterMode water) {
    static final LanternSettings DEFAULTS = new LanternSettings(true, true, true, WaterMode.FULL);

    private static final String FILE = "sunsunlantern.properties";
    private static final String LEGACY_FILE = "sunsunlantern-shadows.properties";
    private static final String BOUNCE = "bouncedSunlight";
    private static final String SHADOWS = "sunShadows";
    private static final String SKY = "skyAndHaze";
    private static final String WATER = "water";

    static LanternSettings load(Path directory) {
        Path file = directory.resolve(FILE);
        try {
            var properties = read(file);
            boolean needsSave = !properties.containsKey(BOUNCE) || !properties.containsKey(SHADOWS)
                || !properties.containsKey(SKY) || !properties.containsKey(WATER);
            boolean migrate = !properties.containsKey(SHADOWS) && Files.exists(directory.resolve(LEGACY_FILE));
            if (migrate) {
                var legacy = read(directory.resolve(LEGACY_FILE));
                properties.setProperty(SHADOWS, legacy.getProperty(SHADOWS, "true"));
            }
            boolean bounce = Boolean.parseBoolean(properties.getProperty(BOUNCE, "true"));
            boolean shadows = Boolean.parseBoolean(properties.getProperty(SHADOWS, "true"));
            boolean sky = Boolean.parseBoolean(properties.getProperty(SKY, "true"));
            WaterMode fallback = bounce && sky ? (shadows ? WaterMode.FULL : WaterMode.FAST) : WaterMode.OFF;
            var settings = new LanternSettings(bounce, shadows, sky,
                WaterMode.parse(properties.getProperty(WATER), fallback));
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
                    + "\n" + SKY + "=" + skyAndHaze + "\n" + WATER + "=" + water.key() + "\n");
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
