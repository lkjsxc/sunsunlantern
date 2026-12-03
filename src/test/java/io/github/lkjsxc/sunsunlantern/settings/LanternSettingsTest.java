package io.github.lkjsxc.sunsunlantern.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LanternSettingsTest {
    @TempDir Path directory;

    @Test
    void migratesLegacyShadowsAlongsideExistingBounceAndIgnoresLegacyAfterSaving() throws Exception {
        Path current = directory.resolve("sunsunlantern.properties");
        Path legacy = directory.resolve("sunsunlantern-shadows.properties");
        Files.writeString(current, "bouncedSunlight=false\n");
        Files.writeString(legacy, "sunShadows=false\n");

        assertEquals(new LanternSettings(false, false, true, WaterMode.OFF), LanternSettings.load(directory));
        assertEquals("bouncedSunlight=false\nsunShadows=false\nskyAndHaze=true\nwater=off\n", Files.readString(current));

        LanternSettings.DEFAULTS.save(directory);
        assertEquals(LanternSettings.DEFAULTS, LanternSettings.load(directory));
        assertEquals("sunShadows=false\n", Files.readString(legacy));
    }

    @Test
    void savesFreshDefaultsAndPersistsSubsequentChanges() throws Exception {
        Path current = directory.resolve("sunsunlantern.properties");

        assertEquals(LanternSettings.DEFAULTS, LanternSettings.load(directory));
        assertEquals("bouncedSunlight=true\nsunShadows=true\nskyAndHaze=true\nwater=full\n", Files.readString(current));

        var light = new LanternSettings(true, false, false, WaterMode.FAST);
        light.save(directory);
        assertEquals(light, LanternSettings.load(directory));
    }
}
