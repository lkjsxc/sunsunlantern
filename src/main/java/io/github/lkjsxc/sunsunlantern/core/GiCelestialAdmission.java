package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import java.util.Objects;

/**
 * Render-thread admission of shared celestial inputs.
 *
 * The first source is admitted immediately so cold near lighting stays progressive.
 * After the preceding shared release settles, later sources are proposed before
 * they may be issued to the near solver. A caller prepares the proposal's coarse
 * endpoint, then admits that exact generation. Desired changes never replace an
 * in-flight proposal, so a finite coarse preparation can make progress even when
 * the live quantized key changes faster than it completes.
 *
 * This owner does not gate noncelestial tickets or release radiance. The runtime
 * keeps using {@link #admitted()} for held lights, geometry edits and recenters,
 * and releases an admitted warm source from the accepted near history event.
 */
public final class GiCelestialAdmission {
    /** A proposal reserves its identity; the same immutable object becomes admitted. */
    public record Source(long generation, Sun sun) {
        public Source {
            if (generation <= 0) throw new IllegalArgumentException("nonpositive celestial generation");
            Objects.requireNonNull(sun, "sun");
        }
    }

    private long sequence;
    private Source admitted, proposal;
    private boolean priorReleaseSettled;

    public Source admitted() { return admitted; }
    public Source proposal() { return proposal; }

    /**
     * Observe the latest desired key and the current release gate each render update.
     * A new proposal requires {@code priorReleaseSettled}; this leaves the current
     * generation available for coarse catch-up until its first release completes.
     * An existing proposal survives an intervening fade, but readiness rechecks
     * the current gate. Repeated same-Sun edits and recenters retain the generation.
     *
     * Once a proposal exists it stays pinned, including if the desired key returns
     * to the admitted Sun. After admission, the next request observes the newest
     * desired key and may propose the next generation.
     *
     * @return the source currently permitted for new near tickets
     */
    public Source request(Sun desiredSun, boolean priorReleaseSettled) {
        Objects.requireNonNull(desiredSun, "desiredSun");
        this.priorReleaseSettled = priorReleaseSettled;
        if (admitted == null) admitted = next(desiredSun);
        else if (proposal == null && priorReleaseSettled && !desiredSun.equals(admitted.sun()))
            proposal = next(desiredSun);
        return admitted;
    }

    /**
     * Admit only the fully prepared exact proposal. Checking readiness must include
     * its current capture epoch and completed GPU upload; a matching Sun alone is
     * not readiness. This call consumes readiness, and duplicate/stale completions
     * have no effect.
     */
    public boolean admitReady(long generation) {
        if (proposal == null || proposal.generation() != generation || !priorReleaseSettled) return false;
        admitted = proposal;
        proposal = null;
        priorReleaseSettled = false;
        return true;
    }

    /**
     * Reset world/quality state without reusing generations. Keeping the sequence
     * prevents a completion from before reset authorizing a later equal-Sun proposal.
     */
    public void clear() {
        admitted = proposal = null;
        priorReleaseSettled = false;
    }

    private Source next(Sun sun) {
        sequence = Math.incrementExact(sequence);
        return new Source(sequence, sun);
    }
}
