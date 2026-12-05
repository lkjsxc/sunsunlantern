package io.github.lkjsxc.sunsunlantern.far;

/** Render-thread only. beginFrame advertises potential capabilities, acquire validates
 * the current stage and never transfers ownership of any GPU resource. */
public interface FarTerrainProvider extends AutoCloseable {
    int beginFrame();
    boolean acquire(FarStage stage, FarFrameView out);
    void endFrame();
    @Override void close();
}
