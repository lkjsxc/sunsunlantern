package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.ContinuousGiFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.LightingEvidence.Visibility;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch.Layout;
import io.github.lkjsxc.sunsunlantern.core.SurfacePatch.State;
import io.github.lkjsxc.sunsunlantern.core.SurfaceTransfer.Rgb;
import java.nio.IntBuffer;
import org.junit.jupiter.api.Test;

final class SurfaceCodecTest {
    @Test void patchWordOffsetsAndAllStatesSurviveAllLevelsAndSides() {
        for (int level = 0; level < 4; level++) for (int normal = 0; normal < 6; normal++) {
            for (State state : State.values()) {
                int width = 32 << level;
                var id = new TransferReference(1999, 0xabcdef01);
                var patch = new SurfacePatch(id, -480000000, -1024, 479999999, normal, level, width, 7,
                    WHITE, 818, 979, state);
                var layout = new Layout(patch, 1212, 62, 35, 47, -1, 553);
                IntBuffer words = IntBuffer.allocate(16);
                layout.write(words);
                assertEquals(Layout.BYTES, words.position() * 4);
                assertArrayEquals(new int[] {-480000000, -1024, 479999999,
                    state.ordinal() | level << 3 | normal << 5 | (width - 1) << 8 | 6 << 16,
                    WHITE, 818, 979, id.generation(), 1212, 62, 35, 47, -1, 553,
                    new int[] {0xff00, 0x100, 0xff0000, 0x10000, 0xff, 1}[normal],
                    Float.floatToIntBits(width * 7 / 256f)}, words.array());
                assertEquals(layout, Layout.read(id.slot(), words.flip()));
                words.put(15, 0);
                assertThrows(IllegalArgumentException.class, () -> Layout.read(id.slot(), words.rewind()));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> face(A, 0, 0, 0, 0, 4));
        assertThrows(ArithmeticException.class, () -> new SurfacePatch(A, Integer.MAX_VALUE, 0, 0,
            1, 0, 1, 1, WHITE, 1, 1, State.SOLVED));
    }

    @Test void coefficientsRoundDownAtEveryHalfBoundaryAndKeepGenerationAndFlags() {
        var id = new TransferReference(29, Integer.MIN_VALUE);
        var words = IntBuffer.allocate(4);
        var edge = new SurfaceTransfer(id, new Rgb(0.5, 0.25, 0.9), 0xcafe);
        edge.write(words);
        assertEquals(SurfaceTransfer.BYTES, words.position() * 4);
        assertArrayEquals(new int[] {29, Integer.MIN_VALUE, 0x34003800, 0xcafe3b33}, words.array());
        assertEquals(edge, SurfaceTransfer.read(words.flip()));
        for (short bits = 1; bits <= 0x3b33; bits++) {
            double value = Float.float16ToFloat(bits);
            var test = new SurfaceTransfer(A, new Rgb(Math.nextDown(value), value, Math.nextUp(value)), 0);
            assertEquals(Float.float16ToFloat((short) (bits - 1)), test.coefficient().r());
            assertEquals(value, test.coefficient().g());
            assertEquals(value, test.coefficient().b());
        }
        for (var invalid : new double[] {-0.1, Double.NaN, Double.POSITIVE_INFINITY, 0.90001})
            assertThrows(IllegalArgumentException.class, () -> new SurfaceTransfer(A, new Rgb(invalid, 0, 0), 0));
        for (int corrupt : new int[] {0x8001, 0x7c00, 0x7fff, 0x3c00}) {
            words.put(2, corrupt);
            assertThrows(IllegalArgumentException.class, () -> SurfaceTransfer.read(words.rewind()));
        }
    }

    @Test void proofIncludesSignedPhysicalBoundsAndUnavailableClassification() {
        for (Visibility status : Visibility.values()) {
            var proof = new LightingEvidence(10, -1, -17, -32, 3, 1, 24, 7, true, true, status, 131070);
            var words = IntBuffer.allocate(8);
            proof.write(words);
            assertEquals(LightingEvidence.BYTES, words.position() * 4);
            assertArrayEquals(new int[] {10, -1, -17, -32, 3, 0x03043812, status.ordinal(), 131070}, words.array());
            assertEquals(proof, LightingEvidence.read(words.flip()));
            assertTrue(proof.touches(DirtyRegions.empty().voxel(-17, 300, 3)));
            assertFalse(proof.touches(DirtyRegions.empty().block(-33, 300, 3)));
        }
        assertThrows(IllegalArgumentException.class, () -> new LightingEvidence(1, 1, 0, 0, 0,
            256, 0, 0, true, false, Visibility.CLEAR, 1));
    }
}
