package io.github.lkjsxc.sunsunlantern.shadow;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import static io.github.lkjsxc.sunsunlantern.shadow.LodInput.Pos;

/** Feed the Python parser a paired inventory through Minecraft's stdout wrapper. */
final class EligibilityLogTest {
    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        SharedConstants.tryDetectVersion();
        var stdout = System.out;
        Bootstrap.bootStrap();
        if (stdout == System.out) throw new AssertionError("Bootstrap did not redirect stdout");
        Replay.headers(false);

        // Both receivers are known to each arm. Only the first has complete children.
        var receivers = List.of(new Pos(0, 0), new Pos(1, 0));
        var keys = Set.copyOf(receivers);
        var eligibility = new Eligibility<>(keys, keys, Set.of(receivers.getFirst()));
        var arm = List.of(Eligibility.observe(receivers, receivers, keys, keys, keys, keys));
        var step = new Flight.Step(0, 3, 2, null, null, receivers, receivers);
        for (int radius : new int[]{24, 64}) {
            for (String name : new String[]{"dh", "own"}) {
                System.out.printf("step,%d,%s,0,3,2,2,2,2%n", radius, name);
                for (int pair : new int[]{0, -1}) {
                    int known = pair == 0 ? 2 : 1;
                    System.out.printf("trial,%d,%s,%d,1,2,%d,%d,0,0,0,0,0,0,%d,6,%d,4,1%n",
                        radius, name, pair, known, known, 3 * known, 2 * known);
                }
            }
            Replay.joined(new Flight(radius, List.of(step), 1), eligibility, arm, arm);
        }
    }
}
