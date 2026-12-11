package io.github.lkjsxc.sunsunlantern.atmosphere;

import io.github.lkjsxc.sunsunlantern.core.CelestialModel;
import io.github.lkjsxc.sunsunlantern.core.CelestialState;
import io.github.lkjsxc.sunsunlantern.core.ViewExposure;
import io.github.lkjsxc.sunsunlantern.core.CameraExposure;
import net.minecraft.world.level.material.FogType;
import io.github.lkjsxc.sunsunlantern.settings.LanternOptions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.level.Level;

/** Render-thread-only world-time sample, evaluated once at the view boundary. */
public final class ViewCelestial {
    private static final CelestialState FRAME = new CelestialState();
    private static boolean active;
    private static ViewExposure exposure;

    public static void begin(LevelRenderState state, ViewExposure viewExposure) {
        var level = Minecraft.getInstance().level;
        active = LanternOptions.giEnabled() && level != null && level.dimension() == Level.OVERWORLD;
        exposure = viewExposure;
        var camera = state.cameraRenderState;
        if (active) {
            float partial = level.tickRateManager().runsNormally() ? state.worldPartialTicks : 0;
            CelestialModel.evaluate(level.getOverworldClockTime(), partial,
                level.getRainLevel(partial), level.getThunderLevel(partial), FRAME);
        }
        exposure.begin(level, active && camera.fogType == FogType.NONE && !state.renderWireframeTerrain,
            System.nanoTime(), camera.pos.x, camera.pos.y, camera.pos.z, active ? FRAME.daylight() : 0);
    }

    public static boolean active() { return active; }
    public static boolean bridged() { return active; }
    public static CelestialState state() {
        if (!active) throw new IllegalStateException("No Overworld view");
        return FRAME;
    }
    public static CameraExposure meter() { return exposure.meter(); }
    public static void freeze(boolean adapt) { exposure.freeze(adapt); }
    /** The metered gain lifted a night up to sixteen times after a look at dark ground, and held it: off unless asked for. */
    private static final boolean AUTO_EXPOSURE = Boolean.getBoolean("sunsunlantern.autoExposure");
    public static float gain() { return exposure == null || !AUTO_EXPOSURE ? 1 : exposure.gain(); }
    public static void end() { active = false; exposure = null; }
    private ViewCelestial() {}
}
