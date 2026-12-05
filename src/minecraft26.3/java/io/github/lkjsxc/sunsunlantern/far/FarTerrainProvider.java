package io.github.lkjsxc.sunsunlantern.far;

import io.github.lkjsxc.sunsunlantern.core.CelestialState;

/** Render-thread only. beginFrame advertises potential capabilities, acquire validates
 * the current stage and never transfers ownership of any GPU resource. */
public interface FarTerrainProvider extends AutoCloseable {
    default boolean supportsRetainedDiffuse() { return false; }
    int beginFrame(CelestialState celestial, float exposureGain);
    boolean acquire(FarStage stage, FarFrameView out);
    void endFrame();
    @Override void close();
}
