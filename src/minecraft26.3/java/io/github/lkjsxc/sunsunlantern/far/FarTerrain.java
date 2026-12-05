package io.github.lkjsxc.sunsunlantern.far;

import io.github.lkjsxc.sunsunlantern.atmosphere.ViewCelestial;

public final class FarTerrain {
    private static FarTerrainProvider provider;
    private static boolean unadapted;
    private static int potential;

    public static void initialize() {
        var discovery = FarProviderDiscovery.discover();
        provider = discovery.provider();
        unadapted = discovery.unadapted();
    }

    public static boolean supportsUnderwater() { return !unadapted && potential == 0; }
    public static boolean supportsRetainedDiffuse() { return provider != null && provider.supportsRetainedDiffuse(); }
    public static void beginFrame() { potential = provider == null ? 0 : provider.beginFrame(ViewCelestial.bridged() ? ViewCelestial.state() : null, ViewCelestial.gain()); }
    public static void endFrame() {
        potential = 0;
        if (provider != null) provider.endFrame();
    }
    public static void close() { if (provider != null) provider.close(); }
    private FarTerrain() {}
}
