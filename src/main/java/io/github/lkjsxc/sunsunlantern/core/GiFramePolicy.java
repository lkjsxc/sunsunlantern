package io.github.lkjsxc.sunsunlantern.core;

/** Admission policy for a progressive field: geometry/world/quality changes
 * and source removal are urgent; moving/time-dependent sources coalesce until
 * the current generation completes. No stale worker publication is admissible. */
public final class GiFramePolicy {
    private GiFramePolicy() {}

    public static boolean invalidate(boolean captureChanged, boolean removedSource,
                                     boolean complete, boolean sourcesChanged) {
        return captureChanged || removedSource || complete && sourcesChanged;
    }

    public static boolean accepts(Object currentWorld, long currentGeneration,
                                  Object updateWorld, long updateGeneration) {
        return currentWorld != null && currentWorld == updateWorld && currentGeneration == updateGeneration;
    }
}
