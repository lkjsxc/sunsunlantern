package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.far.DistantHorizonsSupport;

/** Discover world data separately from the colour and depth hooks. Only the selected adapter may load. */
final class TerrainProviders {
    static final TerrainProvider ACTIVE = DistantHorizonsSupport.available() ? new DhTerrainProvider() : null;
    private TerrainProviders() {}
}
