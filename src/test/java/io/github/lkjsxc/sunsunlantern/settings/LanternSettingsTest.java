package io.github.lkjsxc.sunsunlantern.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.lkjsxc.sunsunlantern.settings.LanternOptions.Preset;
import io.github.lkjsxc.sunsunlantern.settings.LanternSettings.BouncePath;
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

        var migrated = LanternSettings.load(directory);
        assertEquals(new LanternSettings(false, false, true, WaterMode.OFF, true, TorchLightMode.FAST, true), migrated);
        assertEquals(BouncePath.OFF, migrated.bouncePath(true, false, false));
        assertEquals("bouncedSunlight=false\nsunShadows=false\nskyAndHaze=true\nwater=off\nwetGround=true\ntorchLight=fast\nantiAliasing=true\n",
            Files.readString(current));

        LanternSettings.DEFAULTS.save(directory);
        assertEquals(LanternSettings.DEFAULTS, LanternSettings.load(directory));
        assertEquals("sunShadows=false\n", Files.readString(legacy));
    }

    @Test
    void savesFreshDefaultsAndPersistsSubsequentChanges() throws Exception {
        Path current = directory.resolve("sunsunlantern.properties");

        var fresh = LanternSettings.load(directory);
        assertEquals(LanternSettings.DEFAULTS, fresh);
        assertEquals(BouncePath.MULTI_BOUNCE, fresh.bouncePath(true, false, false));
        assertEquals("bouncedSunlight=true\nsunShadows=true\nskyAndHaze=true\nwater=full\nwetGround=true\ntorchLight=full\nantiAliasing=true\n",
            Files.readString(current));

        var light = new LanternSettings(true, false, false, WaterMode.FAST, false, TorchLightMode.OFF, false);
        light.save(directory);
        assertEquals(light, LanternSettings.load(directory));
    }

    @Test
    void leavesPreviouslyOffPresetOff() throws Exception {
        Path current = directory.resolve("sunsunlantern.properties");
        Files.writeString(current, "bouncedSunlight=false\nsunShadows=false\nskyAndHaze=false\nwater=off\n");

        var off = LanternSettings.load(directory);
        assertEquals(new LanternSettings(false, false, false, WaterMode.OFF, false, TorchLightMode.OFF, true), off);
        assertEquals(BouncePath.OFF, off.bouncePath(true, false, false));
    }

    @Test
    void fastAndFullEnableTheSameBouncePathAndOffPersistsTheOptOut() {
        var off = LanternSettings.DEFAULTS.withPreset(Preset.OFF, true);
        off.save(directory);
        assertEquals(BouncePath.OFF, LanternSettings.load(directory).bouncePath(true, false, false));

        var fast = off.withPreset(Preset.FAST, true);
        var full = off.withPreset(Preset.FULL, true);
        assertEquals(BouncePath.MULTI_BOUNCE, fast.bouncePath(true, false, false));
        assertEquals(BouncePath.MULTI_BOUNCE, full.bouncePath(true, false, false));
        assertFalse(fast.sunShadows());
        assertTrue(full.sunShadows());
    }

    @Test
    void legacyPathServesOlderMinecraftAndJvmForceOff() {
        assertEquals(BouncePath.LEGACY, LanternSettings.DEFAULTS.bouncePath(false, false, false));
        assertEquals(BouncePath.LEGACY, LanternSettings.DEFAULTS.bouncePath(true, false, true));
        var off = LanternSettings.DEFAULTS.withPreset(Preset.OFF, true);
        assertEquals(BouncePath.OFF, off.bouncePath(true, false, true));
    }

    @Test
    void shaderPackRendererDeclinesBothBouncePaths() {
        assertEquals(BouncePath.OFF, LanternSettings.DEFAULTS.bouncePath(true, true, false));
        assertEquals(BouncePath.OFF, LanternSettings.DEFAULTS.bouncePath(true, true, true));
        assertEquals(BouncePath.OFF, LanternSettings.DEFAULTS.bouncePath(false, true, false));
    }
}
