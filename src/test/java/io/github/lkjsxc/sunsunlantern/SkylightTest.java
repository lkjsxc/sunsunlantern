package io.github.lkjsxc.sunsunlantern;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.minecraft.util.LightCoordsUtil;
import org.junit.jupiter.api.Test;

class SkylightTest {
    @Test
    void fractionalSkyLiftPreservesBlockLight() {
        int uv = LightCoordsUtil.smoothPack(31, 80);
        int lit = LanternClient.applyLight(uv, 11);
        assertEquals(31, LightCoordsUtil.smoothBlock(lit));
        assertEquals(87, LightCoordsUtil.smoothSky(lit));
    }

    @Test
    void fullSkylightIsPreserved() {
        int uv = LightCoordsUtil.smoothPack(160, 240);
        assertEquals(uv, LanternClient.applyLight(uv, 187));
    }
}
