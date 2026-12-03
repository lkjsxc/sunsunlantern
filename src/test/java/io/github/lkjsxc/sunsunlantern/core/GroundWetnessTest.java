package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class GroundWetnessTest {
    @Test
    void risesOverTwentySecondsAndDriesOverSixty() {
        var wetness = new GroundWetness();
        for (int tick = 0; tick < 400; tick++) {
            wetness.tick(1.0f);
        }
        assertEquals(0.99875f, wetness.sample(0.5f), 0.00001f);
        assertEquals(1.0f, wetness.sample(1.0f));

        for (int tick = 0; tick < 600; tick++) {
            wetness.tick(0.0f);
        }
        assertEquals(0.5f, wetness.sample(1.0f), 0.00001f);
        for (int tick = 0; tick < 600; tick++) {
            wetness.tick(0.0f);
        }
        assertEquals(0.0f, wetness.sample(1.0f), 0.00001f);
    }

    @Test
    void followsTheRainGradientAndResetsBetweenWorlds() {
        var wetness = new GroundWetness();
        wetness.tick(0.5f);
        assertTrue(wetness.sample(1.0f) > 0.0f);
        assertTrue(wetness.sample(1.0f) < 0.0025f);
        wetness.reset();
        assertEquals(0.0f, wetness.sample(0.0f));
        assertEquals(0.0f, wetness.sample(1.0f));
    }
}
