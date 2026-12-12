package io.github.lkjsxc.sunsunlantern.shadow;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/** Untimed receiver-mask accounting. Keys never leave the JVM. */
record Eligibility<P>(Set<P> dh, Set<P> own, Set<P> completeDh) {
    Eligibility {
        dh = Set.copyOf(dh);
        own = Set.copyOf(own);
        completeDh = Set.copyOf(completeDh);
        if (!dh.containsAll(completeDh)) throw new IllegalArgumentException("complete DH without accepted parent");
    }

    record Join(int bothComplete, int bothIncomplete, int dhOnlyComplete, int dhOnlyIncomplete,
                int ownOnly, int neither) {
        int dh() { return bothComplete + bothIncomplete + dhOnlyComplete + dhOnlyIncomplete; }
        int own() { return bothComplete + bothIncomplete + ownOnly; }
        int requested() { return dh() + ownOnly + neither; }
        String csv() { return bothComplete + "," + bothIncomplete + "," + dhOnlyComplete + ","
            + dhOnlyIncomplete + "," + ownOnly + "," + neither; }
    }

    Join join(Collection<P> receivers) {
        int bc = 0, bi = 0, dc = 0, di = 0, o = 0, n = 0;
        for (P key : receivers) {
            if (dh.contains(key)) {
                if (own.contains(key)) {
                    if (completeDh.contains(key)) bc++; else bi++;
                } else {
                    if (completeDh.contains(key)) dc++; else di++;
                }
            } else if (own.contains(key)) o++;
            else n++;
        }
        return new Join(bc, bi, dc, di, o, n);
    }

    record Arm(int enteredEligible, int enteredAttempted, int enteredCaptured, int enteredKnown,
               int retainedEligible, int retainedKnown, int unexpectedKnown) {
        int eligible() { return enteredEligible + retainedEligible; }
        int known() { return enteredKnown + retainedKnown + unexpectedKnown; }
        String csv() { return enteredEligible + "," + enteredAttempted + "," + enteredCaptured + ","
            + enteredKnown + "," + retainedEligible + "," + retainedKnown + "," + unexpectedKnown; }
    }

    // The replay's capture loop attempts each entering key with an input patch.
    // Captured is the set of non-null results of that loop; known is the resident
    // set after Flight.known has checked every receiver against the snapshot.
    static <P> Arm observe(Collection<P> receivers, Collection<P> entering, Set<P> eligible,
                           Set<P> inputs, Set<P> captured, Set<P> known) {
        Set<P> entered = new HashSet<>(entering);
        int ee = 0, ea = 0, ec = 0, ek = 0, re = 0, rk = 0, uk = 0;
        for (P key : receivers) {
            if (!eligible.contains(key)) {
                if (known.contains(key)) uk++;
            } else if (entered.contains(key)) {
                ee++;
                if (inputs.contains(key)) ea++;
                if (captured.contains(key)) ec++;
                if (known.contains(key)) ek++;
            } else {
                re++;
                if (known.contains(key)) rk++;
            }
        }
        if (ec > ea || ea > ee || ek > ee || rk > re) throw new AssertionError("invalid capture accounting");
        return new Arm(ee, ea, ec, ek, re, rk, uk);
    }

    static String header() {
        String result = "eligibility,distance,tick,ticks,flying,requested,bothComplete,bothIncomplete,dhOnlyComplete,dhOnlyIncomplete,ownOnly,neither";
        for (String arm : new String[]{"dh", "own"}) for (String field : new String[]{"EnteredEligible", "EnteredAttempted",
            "EnteredCaptured", "EnteredKnown", "RetainedEligible", "RetainedKnown", "UnexpectedKnown"}) result += "," + arm + field;
        return result;
    }
}
