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

        assertEquals(new LanternSettings(false, false, true, WaterMode.OFF, true, TorchLightMode.FAST), LanternSettings.load(directory));
        assertEquals("bouncedSunlight=false\nsunShadows=false\nskyAndHaze=true\nwater=off\nwetGround=true\ntorchLight=fast\n",
            Files.readString(current));

        LanternSettings.DEFAULTS.save(directory);
        assertEquals(LanternSettings.DEFAULTS, LanternSettings.load(directory));
        assertEquals("sunShadows=false\n", Files.readString(legacy));
    }

    @Test
    void savesFreshDefaultsAndPersistsSubsequentChanges() throws Exception {
        Path current = directory.resolve("sunsunlantern.properties");

        assertEquals(LanternSettings.DEFAULTS, LanternSettings.load(directory));
        assertEquals("bouncedSunlight=true\nsunShadows=true\nskyAndHaze=true\nwater=full\nwetGround=true\ntorchLight=full\n",
            Files.readString(current));

        var light = new LanternSettings(true, false, false, WaterMode.FAST, false, TorchLightMode.OFF);
        light.save(directory);
        assertEquals(light, LanternSettings.load(directory));
    }

    @Test
    void leavesPreviouslyOffPresetOff() throws Exception {
        Path current = directory.resolve("sunsunlantern.properties");
        Files.writeString(current, "bouncedSunlight=false\nsunShadows=false\nskyAndHaze=false\nwater=off\n");

        assertEquals(new LanternSettings(false, false, false, WaterMode.OFF, false, TorchLightMode.OFF), LanternSettings.load(directory));
    }
}
