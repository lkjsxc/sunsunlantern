package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ByteBuffer;

/** Shared std140 layout: three vec4s for primary and diffuse sky inputs. */
public final class CelestialUniforms {
    public static final int PRIMARY_BYTES = 48;
    public static final int ATMOSPHERE_BYTES = PRIMARY_BYTES + 6 * 16;
    private CelestialUniforms() {}

    public static void primary(ByteBuffer out, CelestialState frame, float gain) {
        out.putFloat((float) frame.primaryX()).putFloat((float) frame.primaryY())
            .putFloat((float) frame.primaryZ()).putFloat(frame.primaryPower());
        out.putFloat(frame.primaryRed()).putFloat(frame.primaryGreen()).putFloat(frame.primaryBlue()).putFloat(gain);
        out.putFloat(frame.skyRed()).putFloat(frame.skyGreen()).putFloat(frame.skyBlue()).putFloat(frame.skyPower());
    }

    /** The same immutable, quantized source used by both transport resolutions. */
    public static void primary(ByteBuffer out, VoxelTransport.Sun sun, float gain) {
        out.putFloat((float) sun.x()).putFloat((float) sun.y()).putFloat((float) sun.z()).putFloat(sun.power());
        out.putFloat(sun.red()).putFloat(sun.green()).putFloat(sun.blue()).putFloat(gain);
        out.putFloat(sun.skyRed()).putFloat(sun.skyGreen()).putFloat(sun.skyBlue()).putFloat(sun.skyPower());
    }

    /**
     * The solved Sun's direction with the strength and colour its beam and the sky have this frame. The
     * solved light is kept for sources of strength one, so the frame's strength is the one shown.
     */
    public static void primary(ByteBuffer out, VoxelTransport.Sun solved, VoxelTransport.Sun now, float gain) {
        out.putFloat((float) solved.x()).putFloat((float) solved.y()).putFloat((float) solved.z()).putFloat(now.power());
        out.putFloat(now.red()).putFloat(now.green()).putFloat(now.blue()).putFloat(gain);
        out.putFloat(now.skyRed()).putFloat(now.skyGreen()).putFloat(now.skyBlue()).putFloat(now.skyPower());
    }

    /** A Sun's beam strength (colour times power) as one std140 vec4, or zero for none. */
    public static void beamStrength(ByteBuffer out, VoxelTransport.Sun sun) {
        if (sun == null) { for (int i = 0; i < 4; i++) out.putFloat(0); return; }
        out.putFloat(sun.power() * sun.red()).putFloat(sun.power() * sun.green()).putFloat(sun.power() * sun.blue()).putFloat(0);
    }

    /** A Sun's sky strength (colour times power) as one std140 vec4, or zero for none. */
    public static void skyStrength(ByteBuffer out, VoxelTransport.Sun sun) {
        if (sun == null) { for (int i = 0; i < 4; i++) out.putFloat(0); return; }
        out.putFloat(sun.skyPower() * sun.skyRed()).putFloat(sun.skyPower() * sun.skyGreen())
            .putFloat(sun.skyPower() * sun.skyBlue()).putFloat(0);
    }

    /** Three std140 vec4s retain the transport Sun and its ticket's world-locked detail cube. */
    public static void detailSun(ByteBuffer out, VoxelTransport.Sun sun, SunDetail.Region region, VoxelTransport.Domain domain) {
        detailSun(out, sun, sun, region, domain);
    }

    /** @param now the Sun of this frame, whose beam strength the retained direction is shown with */
    public static void detailSun(ByteBuffer out, VoxelTransport.Sun sun, VoxelTransport.Sun now, SunDetail.Region region,
                                 VoxelTransport.Domain domain) {
        if (sun == null) { for (int i = 0; i < 12; i++) out.putFloat(0); return; }
        out.putFloat((float) sun.x()).putFloat((float) sun.y()).putFloat((float) sun.z()).putFloat(now.power());
        out.putFloat(now.red()).putFloat(now.green()).putFloat(now.blue()).putFloat(0);
        if (region == null) { for (int i = 0; i < 4; i++) out.putFloat(0); return; }
        out.putFloat(region.x() - domain.x() + .5f).putFloat(region.y() - domain.y() + .5f)
            .putFloat(region.z() - domain.z() + .5f).putFloat(region.radius() + .5f);
    }

    public static void atmosphere(ByteBuffer out, CelestialState frame, float gain, float openAir) {
        primary(out, frame, gain);
        out.putFloat((float) frame.sunX()).putFloat((float) frame.sunY()).putFloat((float) frame.sunZ()).putFloat(frame.sunPower());
        out.putFloat((float) frame.moonX()).putFloat((float) frame.moonY()).putFloat((float) frame.moonZ()).putFloat(frame.moonPower());
        out.putFloat(frame.horizonRed()).putFloat(frame.horizonGreen()).putFloat(frame.horizonBlue()).putFloat(1);
        out.putFloat(frame.zenithRed()).putFloat(frame.zenithGreen()).putFloat(frame.zenithBlue()).putFloat(openAir);
        out.putFloat((float) frame.crescentX()).putFloat((float) frame.crescentY()).putFloat((float) frame.crescentZ())
            .putFloat((float) frame.illuminatedFraction());
        out.putFloat(frame.sunRed()).putFloat(frame.sunGreen()).putFloat(frame.sunBlue()).putFloat(frame.phaseIndex());
    }
}
