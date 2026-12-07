package io.github.lkjsxc.sunsunlantern.core;

/**
 * Reusable, client-thread-owned world-time sample. All directions point from the
 * observer toward a body in world coordinates (+X east, +Y up, +Z south).
 * RGB is linear, not display-encoded. Copy the immutable GI adapter before
 * submitting asynchronous work; do not share this mutable frame with workers.
 */
public final class CelestialState {
    public enum Body { SUN, MOON }

    double cycleTicks, sunX, sunY, sunZ, moonX, moonY, moonZ;
    double phaseAngle, illuminated, crescentX, crescentY, crescentZ;
    int phaseIndex;
    float rain, thunder, daylight, sunPower, sunRed, sunGreen, sunBlue, moonPower;
    float skyPower, skyRed, skyGreen, skyBlue;
    float terrainSunPower, terrainSkyPower, terrainNightWeight;
    float zenithRed, zenithGreen, zenithBlue, horizonRed, horizonGreen, horizonBlue;
    Body body = Body.SUN;

    public double cycleTicks() { return cycleTicks; }
    public double sunX() { return sunX; }
    public double sunY() { return sunY; }
    public double sunZ() { return sunZ; }
    public double moonX() { return moonX; }
    public double moonY() { return moonY; }
    public double moonZ() { return moonZ; }
    /** 0 at full, pi at new; increases through the waning half. */
    public double phaseAngle() { return phaseAngle; }
    public int phaseIndex() { return phaseIndex; }
    public double illuminatedFraction() { return illuminated; }
    /** Tangent to the apparent lunar disk, toward the sun; arbitrary at syzygy. */
    public double crescentX() { return crescentX; }
    public double crescentY() { return crescentY; }
    public double crescentZ() { return crescentZ; }
    public float rain() { return rain; }
    public float thunder() { return thunder; }
    public float daylight() { return daylight; }
    public float terrainNightWeight() { return terrainNightWeight; }
    public float sunPower() { return sunPower; }
    public float sunRed() { return sunRed; }
    public float sunGreen() { return sunGreen; }
    public float sunBlue() { return sunBlue; }
    public float moonPower() { return moonPower; }
    public float moonRed() { return 0.42f; }
    public float moonGreen() { return 0.65f; }
    public float moonBlue() { return 1.0f; }
    /** Independent diffuse irradiance, already weather attenuated. */
    public float skyPower() { return skyPower; }
    public float skyRed() { return skyRed; }
    public float skyGreen() { return skyGreen; }
    public float skyBlue() { return skyBlue; }
    public float zenithRed() { return zenithRed; }
    public float zenithGreen() { return zenithGreen; }
    public float zenithBlue() { return zenithBlue; }
    public float horizonRed() { return horizonRed; }
    public float horizonGreen() { return horizonGreen; }
    public float horizonBlue() { return horizonBlue; }

    /** The active caster changes only while both directional powers are zero. */
    public Body primaryBody() { return body; }
    public double primaryX() { return body == Body.SUN ? sunX : moonX; }
    public double primaryY() { return body == Body.SUN ? sunY : moonY; }
    public double primaryZ() { return body == Body.SUN ? sunZ : moonZ; }
    public float primaryPower() { return body == Body.SUN ? sunPower : moonPower; }
    public float primaryRed() { return body == Body.SUN ? sunRed : moonRed(); }
    public float primaryGreen() { return body == Body.SUN ? sunGreen : moonGreen(); }
    public float primaryBlue() { return body == Body.SUN ? sunBlue : moonBlue(); }

    /**
     * GI uses the same caster direction and tint as the atmosphere, with
     * scene-linear terrain irradiance. Allocate only for a GI submission.
     */
    public VoxelTransport.Sun transport() {
        float beam = body == Body.SUN ? terrainSunPower : moonPower;
        return new VoxelTransport.Sun(primaryX(), primaryY(), primaryZ(), beam,
            primaryRed(), primaryGreen(), primaryBlue(), terrainSkyPower, skyRed, skyGreen, skyBlue);
    }
}
