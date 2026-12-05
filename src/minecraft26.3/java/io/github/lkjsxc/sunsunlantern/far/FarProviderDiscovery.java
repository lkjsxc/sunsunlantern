package io.github.lkjsxc.sunsunlantern.far;

import io.github.lkjsxc.sunsunlantern.far.dh.DistantHorizonsFarTerrainProvider;
import net.fabricmc.loader.api.FabricLoader;

/** Only adapter discovery knows mod IDs or version-specific implementations.
 * An unadapted installed provider cannot certify final depth for underwater optics. */
final class FarProviderDiscovery {
    record Result(FarTerrainProvider provider, boolean unadapted) {}

    static Result discover() {
        var loader = FabricLoader.getInstance();
        FarTerrainProvider provider = DistantHorizonsSupport.available()
            ? DistantHorizonsFarTerrainProvider.INSTANCE : null;
        return new Result(provider, (provider == null && loader.isModLoaded("distanthorizons"))
            || loader.isModLoaded("voxy"));
    }

    private FarProviderDiscovery() {}
}
