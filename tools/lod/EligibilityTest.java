package io.github.lkjsxc.sunsunlantern.shadow;

import java.util.List;
import java.util.Set;

/** Synthetic identifiers only; no game dependencies or fixture input. */
final class EligibilityTest {
    private static void equal(Object got, Object expected) {
        if (!got.equals(expected)) throw new AssertionError(got + " != " + expected);
    }

    public static void main(String[] args) {
        var e = new Eligibility<>(Set.of("a", "b", "c", "d"), Set.of("a", "b", "e"), Set.of("a", "c"));
        var receivers = List.of("a", "b", "c", "d", "e", "f");
        equal(e.join(receivers), new Eligibility.Join(1, 1, 1, 1, 1, 1));
        var first = e.join(List.of("a", "b", "f"));
        var next = e.join(List.of("b", "c", "d", "e", "f"));
        equal(first, new Eligibility.Join(1, 1, 0, 0, 0, 1));
        equal(next, new Eligibility.Join(0, 1, 1, 1, 1, 1));
        // Moving weights of 2 and 7, rather than equal samples.
        equal(2 * first.dh() + 7 * next.dh(), 25);
        equal(2 * first.own() + 7 * next.own(), 18);
        equal(2 * first.bothIncomplete() + 7 * next.bothIncomplete(), 9);
        equal(2 * first.requested() + 7 * next.requested(), 41);
        var arm = Eligibility.observe(receivers, List.of("a", "c", "e"), e.dh(),
            Set.of("a", "c", "e"), Set.of("a"), Set.of("a", "b", "e"));
        equal(arm, new Eligibility.Arm(2, 2, 1, 1, 2, 1, 1));
        equal(arm.eligible(), 4);
        equal(arm.known(), 3);
        equal(Eligibility.observe(receivers, List.of(), e.dh(), e.dh(), Set.of(), e.dh()),
            new Eligibility.Arm(0, 0, 0, 0, 4, 4, 0));
        System.out.println("synthetic eligibility PASS");
    }
}
