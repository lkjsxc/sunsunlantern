package io.github.lkjsxc.sunsunlantern.far;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import io.github.lkjsxc.sunsunlantern.core.FarOptics.Alpha;
import io.github.lkjsxc.sunsunlantern.core.CelestialState;
import io.github.lkjsxc.sunsunlantern.core.FarOptics.DepthRange;
import org.joml.Matrix4f;

/** Borrowed until the hook returns. RGB is display-space UNORM, alpha is coverage.
 * Coordinates are camera-relative. The viewport covers the attachment from (0,0).
 * A haze pass reads depth and blends RGB in place, leaving coverage and depth intact. */
public final class FarFrameView {
    public final Matrix4f worldToClip = new Matrix4f(), clipToWorld = new Matrix4f();
    public int caps, width, height;
    public GpuTextureView color, depth;
    public Alpha alpha = Alpha.UNKNOWN;
    public DepthRange range;
    public float clearDepth;
    /** Borrowed frame sample; null means the legacy/unbridged view. */
    public CelestialState celestial;
    public float exposureGain = 1;
    public boolean providerOwnsFade, alreadyFogged;

    public void clear() {
        caps = width = height = 0;
        color = depth = null;
        range = null;
        celestial = null;
        exposureGain = 1;
        alpha = Alpha.UNKNOWN;
        providerOwnsFade = alreadyFogged = false;
    }
}
