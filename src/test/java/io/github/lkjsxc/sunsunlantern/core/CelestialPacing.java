package io.github.lkjsxc.sunsunlantern.core;

import java.lang.management.ManagementFactory;
import java.util.Locale;

/** Descriptive standalone hot-path benchmark; no timing assertions in CI. */
public final class CelestialPacing {
    private static volatile double sink;
    private static final int N = 2_000_000;

    private static void measure(CelestialState s, boolean print) {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().threadId();
        long bytes = bean.getThreadAllocatedBytes(thread);
        long start = System.nanoTime();
        double sum = 0;
        for (int i = 0; i < N; i++) {
            CelestialModel.evaluate(1_000_000_000L + i, 0.25, (i & 63)/63.0f, (i & 31)/31.0f, s);
            sum += s.sunX() + s.moonY() + s.skyPower() + s.crescentZ();
        }
        long elapsed = System.nanoTime() - start;
        long allocated = bean.getThreadAllocatedBytes(thread) - bytes;
        sink = sum;
        if (print) System.out.printf(Locale.ROOT, "evaluate %.3f ns/op %.6f bytes/op checksum %.9f%n",
            elapsed/(double)N, allocated/(double)N, sink);
    }

    public static void main(String[] args) {
        var s = new CelestialState();
        for (int i = 0; i < 3; i++) measure(s, false);
        for (int i = 0; i < 5; i++) measure(s, true);
    }
}
