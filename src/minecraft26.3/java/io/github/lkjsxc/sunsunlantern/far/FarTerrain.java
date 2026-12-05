package io.github.lkjsxc.sunsunlantern.far;

import io.github.lkjsxc.sunsunlantern.far.dh.DistantHorizonsFarTerrainProvider;
import io.github.lkjsxc.sunsunlantern.atmosphere.ViewCelestial;
import net.fabricmc.loader.api.FabricLoader;

public final class FarTerrain {
    private static FarTerrainProvider provider;
    private static boolean unadapted;
    private static int potential;

    public static void initialize() {
        var loader = FabricLoader.getInstance();
        if (DistantHorizonsSupport.available()) {
            provider = DistantHorizonsFarTerrainProvider.INSTANCE;
        }
        // Neither installed LOD path guarantees final depth before vanilla fog is bound.
        unadapted = (provider == null && loader.isModLoaded("distanthorizons")) || loader.isModLoaded("voxy");
    }

    public static boolean supportsUnderwater() { return !unadapted && potential == 0; }
    public static void beginFrame() { potential = provider == null ? 0 : provider.beginFrame(ViewCelestial.bridged() ? ViewCelestial.state() : null, ViewCelestial.gain()); }
    public static void endFrame() {
        potential = 0;
        if (provider != null) provider.endFrame();
    }
    public static void close() { if (provider != null) provider.close(); }
    private FarTerrain() {}
}
