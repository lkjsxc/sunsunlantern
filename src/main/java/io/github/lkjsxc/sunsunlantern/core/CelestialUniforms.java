package io.github.lkjsxc.sunsunlantern.core;

import java.nio.ByteBuffer;

/** Shared std140 layout: three vec4s for the exact frame's primary and diffuse sky. */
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

    /** Two std140 vec4s for a retained transport Sun, with no live-frame resampling. */
    public static void detailSun(ByteBuffer out, VoxelTransport.Sun sun) {
        if (sun == null) { for (int i = 0; i < 8; i++) out.putFloat(0); return; }
        out.putFloat((float) sun.x()).putFloat((float) sun.y()).putFloat((float) sun.z()).putFloat(sun.power());
        out.putFloat(sun.red()).putFloat(sun.green()).putFloat(sun.blue()).putFloat(0);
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
