package io.github.lkjsxc.sunsunlantern.shadow;

import static io.github.lkjsxc.sunsunlantern.shadow.ContinuousGiCodec.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.LightingEvidence;
import io.github.lkjsxc.sunsunlantern.core.SurfaceGraph;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import io.github.lkjsxc.sunsunlantern.core.TransferReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

final class ContinuousGiCodecTest {
    private static final SurfaceGraph.FrameId ID = new SurfaceGraph.FrameId(
        new SurfaceGraph.Root(new LightingEvidence.Snapshot(0xabcdef0123456789L, 2, 3), 4), 5, 6);
    private static final TransferReference A = new TransferReference(1, Integer.MIN_VALUE);
    private static final SurfacePatch PATCH = new SurfacePatch(A, -1000, 211, -75, 5, 3, 256, 17,
        -1, 3, 2, SurfacePatch.State.SOLVED);
    private static final SurfaceGraph.Primary INPUT = new SurfaceGraph.Primary(new Rgb(0.1, 0, 1), true);

    @Test void reorderedPatchAndUnroundedEvidence() {
        var codec = new ContinuousGiCodec(new Layout(2, 1, 1), true);
        codec.row(PATCH, 91, 1, INPUT, true);
        var original = new Rgb(0.89999, 0x1p-30, 0);
        codec.edge(A, original);
        var data = codec.finish(ID);
        assertEquals(1, data.active());
        assertTrue(data.patches().isReadOnly());
        var words = data.patches().asIntBuffer();
        for (int i = 0; i < 16; i++) assertEquals(0, words.get());
        assertArrayEquals(new int[]{Integer.MIN_VALUE, 0, 1, 15 | 3 << 8 | 5 << 11,
            -1000, 211, -75, 0x10ff, -1, 3, 2, 91, 1, 1, -1, Float.floatToIntBits(17)},
            read(words));
        var edge = SurfaceTransfer.read(data.edges().asIntBuffer());
        assertEquals(A, edge.donor());
        assertEquals(3, edge.flags());
        assertEquals(0, edge.coefficient().g());
        assertEquals(0x1p-30, data.physical()[1]);
        assertEquals(0.1, data.sources()[3]);
        assertNotEquals(0.1, (double) data.primary().getFloat(16));
        assertTrue(data.packedQ() < data.q());
        assertThrows(IllegalArgumentException.class, () -> codec.row(PATCH, 1, 0, INPUT, true));
    }

    private static int[] read(java.nio.IntBuffer words) {
        int[] values = new int[16];
        words.get(values);
        return values;
    }

    @Test void rejectUnresolvedDuplicateOverweightAndUnfinishedRows() {
        var codec = new ContinuousGiCodec(new Layout(2, 1, 2), true);
        codec.row(PATCH, 1, 2, INPUT, true);
        codec.edge(A, new Rgb(0.5, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> codec.finish(ID));
        assertThrows(IllegalArgumentException.class, () -> codec.edge(A, new Rgb(0.1, 0, 0)));
        assertThrows(IllegalArgumentException.class, () -> codec.edge(new TransferReference(0, 2), Rgb.BLACK));
        assertThrows(IllegalArgumentException.class, () -> codec.edge(new TransferReference(0, 2), new Rgb(0.41, 0, 0)));
        var stale = new ContinuousGiCodec(new Layout(2, 1, 1), true);
        stale.row(PATCH, 1, 1, INPUT, true);
        stale.edge(A.reuse(), new Rgb(0, 0.5, 0));
        assertThrows(IllegalArgumentException.class, () -> stale.finish(ID));
    }

    @Test void allocationAndHeadroomAreCheckedBeforeUpload() {
        assertThrows(IllegalArgumentException.class, () -> new Layout(1024, 257, 0));
        assertThrows(IllegalArgumentException.class, () -> new Layout(1, 1, 25));
        var full = new Layout(1024, 256, 6291456);
        assertEquals(3072, full.edgeHeight());
        assertEquals(122L << 20, full.residentBytes(true));
        assertEquals(128L << 20, full.residentBytes(false));
        var codec = new ContinuousGiCodec(new Layout(2, 1, 0), true);
        codec.row(PATCH, 0, 0, new SurfaceGraph.Primary(new Rgb(1e5, 0, 0), true), true);
        var data = codec.finish(ID);
        assertThrows(IllegalArgumentException.class, () -> data.validateRange(true));
        data.validateRange(false);
    }

    @Test void identityIncludesFarRevisionAndSourceDirection() {
        var codec = new ContinuousGiCodec(new Layout(2, 1, 0), true);
        codec.row(PATCH, 0, 0, INPUT, true);
        var data = codec.finish(ID);
        var bytes = ByteBuffer.allocate(FRAME_BYTES).order(ByteOrder.nativeOrder());
        data.uniform(bytes, ID, 3, 1);
        assertEquals(96, bytes.remaining());
        assertEquals(0x23456789, bytes.getInt(0));
        assertEquals(0xabcdef01, bytes.getInt(4));
        assertEquals(3, bytes.getInt(12));
        assertEquals(3, bytes.getInt(40));
        assertEquals(1, bytes.getFloat(80));
        assertThrows(IllegalArgumentException.class, () -> data.uniform(bytes, ID, 3, 0));
        var other = new SurfaceGraph.Root(new LightingEvidence.Snapshot(ID.root().terrain().world(), 2, 4), 4);
        assertThrows(IllegalArgumentException.class,
            () -> data.uniform(bytes, new SurfaceGraph.FrameId(other, 5, 6), 3, 1));
    }
}
