package io.github.lkjsxc.sunsunlantern.settings;

import io.github.lkjsxc.sunsunlantern.LanternClient;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

record LanternSettings(boolean bouncedSunlight, boolean sunShadows, boolean skyAndHaze) {
    static final LanternSettings DEFAULTS = new LanternSettings(true, true, true);

    private static final String FILE = "sunsunlantern.properties";
    private static final String LEGACY_FILE = "sunsunlantern-shadows.properties";
    private static final String BOUNCE = "bouncedSunlight";
    private static final String SHADOWS = "sunShadows";
    private static final String SKY = "skyAndHaze";

    static LanternSettings load(Path directory) {
        Path file = directory.resolve(FILE);
        try {
            var properties = read(file);
            boolean needsSave = !properties.containsKey(BOUNCE) || !properties.containsKey(SHADOWS)
                || !properties.containsKey(SKY);
            boolean migrate = !properties.containsKey(SHADOWS) && Files.exists(directory.resolve(LEGACY_FILE));
            if (migrate) {
                var legacy = read(directory.resolve(LEGACY_FILE));
                properties.setProperty(SHADOWS, legacy.getProperty(SHADOWS, "true"));
            }
            var settings = new LanternSettings(
                Boolean.parseBoolean(properties.getProperty(BOUNCE, "true")),
                Boolean.parseBoolean(properties.getProperty(SHADOWS, "true")),
                Boolean.parseBoolean(properties.getProperty(SKY, "true")));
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
                    + "\n" + SKY + "=" + skyAndHaze + "\n");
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
