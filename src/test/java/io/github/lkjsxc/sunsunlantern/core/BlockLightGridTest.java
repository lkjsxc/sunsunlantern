package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Spill;
import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Support;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

final class BlockLightGridTest {
    @Test
    void packsFractionalWorldAnchorsOnBothSidesOfACellBoundary() {
        var bytes = ByteBuffer.allocate(3 * 8 * 8).order(ByteOrder.nativeOrder());
        var lantern = new Source(-17, 3, -4, 240, 128, 64, 7, 1, true, Support.UP, false, Spill.VERTICAL);

        BlockLightGrid.pack(List.of(lantern), -24, 0, -8, 3, 1, 1, bytes);

        for (int first : new int[]{0, 64}) {
            assertEquals(7 * 256 + 240, bytes.getShort(first));
            assertEquals(3 * 256 + 128, bytes.getShort(first + 2));
            assertEquals(4 * 256 + 64, bytes.getShort(first + 4));
            assertEquals(7 | 16 | 128 | (2 << 8) | 4096 | 8192, bytes.getShort(first + 6));
            assertEquals(0, bytes.getShort(first + 14));
        }
        assertEquals(0, bytes.getShort(128 + 6));
    }

    @Test
    void keepsTheNearestSourcesWhenACellIsFull() {
        var bytes = ByteBuffer.allocate(3 * 8 * 8).order(ByteOrder.nativeOrder());
        var sources = java.util.stream.IntStream.range(0, 12)
            .mapToObj(x -> new Source(x, 4, 4, 0, 0, 0, 15, 0, false, Support.NONE, true, Spill.NONE))
            .toList();

        BlockLightGrid.pack(sources, 0, 0, 0, 3, 1, 1, bytes);

        assertEquals(4 * 256, bytes.getShort(0));
        assertEquals(3 * 256, bytes.getShort(8));
        assertEquals(5 * 256, bytes.getShort(16));
        assertEquals(0, bytes.getShort(56));
        assertEquals(15 | 2048, bytes.getShort(62));
    }
}
