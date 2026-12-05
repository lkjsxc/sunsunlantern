package io.github.lkjsxc.sunsunlantern.atmosphere;

import io.github.lkjsxc.sunsunlantern.core.CelestialModel;
import io.github.lkjsxc.sunsunlantern.core.CelestialState;
import io.github.lkjsxc.sunsunlantern.shadow.GiTerrain;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.level.Level;

/** Render-thread-only world-time sample, evaluated once at the view boundary. */
public final class ViewCelestial {
    private static final CelestialState FRAME = new CelestialState();
    private static boolean active;

    public static void begin(LevelRenderState state) {
        var level = Minecraft.getInstance().level;
        active = GiTerrain.ENABLED && level != null && level.dimension() == Level.OVERWORLD;
        if (active) {
            float partial = level.tickRateManager().runsNormally() ? state.worldPartialTicks : 0;
            CelestialModel.evaluate(level.getOverworldClockTime(), partial,
                level.getRainLevel(partial), level.getThunderLevel(partial), FRAME);
        }
    }

    public static boolean active() { return active; }
    public static boolean bridged() { return active && GiTerrain.ENABLED; }
    public static CelestialState state() {
        if (!active) throw new IllegalStateException("No Overworld view");
        return FRAME;
    }
    public static void end() { active = false; }
    private ViewCelestial() {}
}
