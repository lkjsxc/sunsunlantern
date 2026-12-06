package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.VoxelTransportPacing.SUN;
import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.PublicationPasses;
import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Quality;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import org.junit.jupiter.api.Test;

final class EditOutputTest {
    // A non-aligned origin distinguishes scan, domain-local and wrapped order.
    private static final Domain DOMAIN = new Domain(-2, 1, 1, 32);
    private static final int WORDS = 6 * DiffuseField.LAYERS * 4;

    private static int cell(int x, int y, int z) { return DOMAIN.face(x, y, z, 0) / 6; }

    /** Apply only the worker's requested cells on top of the preceding image. */
    private static BitSet replay(DiffuseField field, Quality quality, short[] image) {
        int size = DOMAIN.size();
        var submitted = new BitSet();
        while (!field.complete()) {
            for (var band : field.advanceSparse(quality.sliceNs, PublicationPasses.WARM)) {
                assertEquals(quality.finalSweep(), band.sweep());
                int start = (band.y() * size + band.z()) * size;
                for (int x = 0; x < size; x++) {
                    if (band.requiresUpload(x)) {
                        submitted.set(start + x);
                        System.arraycopy(band.texels(), x * WORDS, image, (start + x) * WORDS, WORDS);
                    }
                }
            }
        }
        return submitted;
    }

    private static short[] image() {
        int size = DOMAIN.size();
        return new short[size * size * size * WORDS];
    }

    @Test void sparsePlaceAndBreakMatchFreshFiveLayerImageAndLeaveLitRoomAlone() {
        var dirty = new DirtyRegions().block(8, 4, 7);
        for (var quality : Quality.values()) {
            var rooms = new VoxelTransportPacing.Rooms();
            rooms.lights(List.of(new Emitter(25.5, 5.5, 23.5, 1.4f, 0.7f, 0.25f)));
            var field = new DiffuseField(rooms, DOMAIN, SUN, quality);
            var actual = image();
            replay(field, quality, actual);
            var original = actual.clone();
            var prior = original;
            int far = cell(25, 3, 23);
            assertTrue(Float.float16ToFloat(actual[far * WORDS + DiffuseField.LAYERS * 4]) > 0);
            for (int material : new int[] {VoxelTransport.INSET_TOP, VoxelTransport.AIR}) {
                rooms.set(8, 4, 7, material);
                field.restart(rooms, SUN, dirty);
                field.restrictEditOutput(new BitSet());
                var written = replay(field, quality, actual);
                assertTrue(written.get(cell(8, 4, 7)), "placed or retired receiver must be submitted");
                // The inset's fifth layer carries a nonzero material tag. Breaking clears it together with the face.
                int insetAlpha = cell(8, 4, 7) * WORDS + DiffuseField.LAYERS * 4 + 19;
                assertEquals(material == VoxelTransport.INSET_TOP ? 1.0f : 0.0f, Float.float16ToFloat(actual[insetAlpha]));
                for (int x = 23; x <= 28; x++) for (int z = 21; z <= 26; z++) {
                    assertFalse(written.get(cell(x, 3, z)), "independent lit room floor " + x + "," + z);
                }
                var expected = image();
                replay(new DiffuseField(rooms, DOMAIN, SUN, quality), quality, expected);
                assertArrayEquals(expected, actual, "full six-face, five-layer image " + material + " " + quality);
                // This fixture's retraced section contains many byte-identical faces.
                // Every requested cell here has an observable packed channel change.
                for (int i = written.nextSetBit(0); i >= 0; i = written.nextSetBit(i + 1)) {
                    int from = i * WORDS, to = from + WORDS;
                    assertFalse(Arrays.equals(prior, from, to, expected, from, to), "unchanged edit receiver " + i);
                }
                prior = expected;
            }
            assertArrayEquals(original, actual);
            field.restart(rooms, SUN, DirtyRegions.empty());
            field.restrictEditOutput(new BitSet());
            assertTrue(replay(field, quality, actual).isEmpty(), "identical restart should transfer zero cells");

            // A caller can request retransmission of a previously revoked stable cell.
            var refresh = new BitSet();
            refresh.set(far);
            field.restart(rooms, SUN, DirtyRegions.empty());
            field.restrictEditOutput(refresh);
            assertEquals(refresh, replay(field, quality, actual));
            assertArrayEquals(original, actual);
        }
    }

    @Test void skyVisibilityChangesArePublishedEvenWhenBothSolutionsHaveZeroRadiance() {
        var night = new VoxelTransport.Sun(0, 1, 0, 0);
        for (var quality : Quality.values()) {
            var rooms = new VoxelTransportPacing.Rooms();
            var field = new DiffuseField(rooms, DOMAIN, night, quality);
            var actual = image();
            replay(field, quality, actual);
            var before = actual.clone();
            rooms.shutter(true);
            field.restart(rooms, night, new DirtyRegions().blockColumn(7, 7));
            field.restrictEditOutput(new BitSet());
            var written = replay(field, quality, actual);
            var expected = image();
            replay(new DiffuseField(rooms, DOMAIN, night, quality), quality, expected);
            assertArrayEquals(expected, actual);
            int skyChanges = 0;
            for (int i = 0; i < actual.length; i += DiffuseField.LAYERS * 4) {
                if (before[i + 3] == 0 || expected[i + 3] == 0 || before[i + 3] == expected[i + 3]) continue;
                assertTrue(written.get(i / WORDS));
                assertEquals(0, before[i] | before[i + 1] | before[i + 2] | expected[i] | expected[i + 1] | expected[i + 2]);
                skyChanges++;
            }
            assertTrue(skyChanges > 0);
        }
    }

    @Test void reopeningPublishesEarlyLightOnlyToSelectedReceiversAndConvergesExactly() {
        for (var quality : Quality.values()) {
            assertEquals(quality.sliceNs, PublicationPasses.REOPEN.sliceBudgetNs(quality));
            for (boolean interrupted : new boolean[] {false, true}) {
                var rooms = new VoxelTransportPacing.Rooms();
                rooms.shutter(true);
                rooms.lights(List.of(new Emitter(25.5, 5.5, 23.5, 1.4f, 0.7f, 0.25f)));
                var field = new DiffuseField(rooms, DOMAIN, SUN, quality);
                var image = image();
                replay(field, quality, image);
                int witness = cell(7, 3, 7);
                assertEquals(0, image[witness * WORDS + DiffuseField.LAYERS * 4]);
                if (interrupted) {
                    // Some cells of a previous ticket already show primary. Other cells
                    // retain their old final value; the next final must restore both.
                    rooms.set(8, 4, 7, VoxelTransportPacing.WALL);
                    field.restart(rooms, SUN, new DirtyRegions().block(8, 4, 7));
                    List<DiffuseField.Band> partial;
                    do {
                        partial = field.advanceSparse(quality.sliceNs, PublicationPasses.COLD);
                    } while (partial.isEmpty() && !field.complete());
                    assertFalse(partial.isEmpty());
                    assertFalse(field.complete());
                    for (var band : partial) {
                        int start = (band.y() * DOMAIN.size() + band.z()) * DOMAIN.size();
                        System.arraycopy(band.texels(), 0, image, start * WORDS, DOMAIN.size() * WORDS);
                    }
                    rooms.set(8, 4, 7, VoxelTransport.AIR);
                }
                if (interrupted) {
                    rooms.lights(List.of(new Emitter(7.5, 5.5, 7.5, 1.4f, 0.7f, 0.25f),
                        new Emitter(25.5, 5.5, 23.5, 1.4f, 0.7f, 0.25f)));
                } else rooms.shutter(false);
                field.restart(rooms, SUN, new DirtyRegions().blockColumn(7, 7).block(8, 4, 7));
                var early = new BitSet();
                early.set(witness);
                int indirectWitness = cell(8, 3, 8);
                early.set(indirectWitness);
                var farEvidence = new BitSet();
                farEvidence.set(cell(25, 3, 23) / DOMAIN.size());
                if (!interrupted) field.restrictEditOutput(new BitSet(), farEvidence);
                field.enableReopening(early);

                var earlySweeps = new BitSet();
                boolean positiveBeforeFinal = false;
                int firstIndirectWrite = -1;
                while (!field.complete()) {
                    var bands = field.advanceSparse(quality.sliceNs, PublicationPasses.REOPEN);
                    assertTrue(bands.size() <= GiSparseTransfers.MAX_WRITES);
                    for (var band : bands) {
                        int start = (band.y() * DOMAIN.size() + band.z()) * DOMAIN.size();
                        boolean intermediate = band.sweep() < quality.finalSweep();
                        if (intermediate) {
                            assertEquals(early.get(start, start + DOMAIN.size()), band.changedCells());
                            assertFalse(band.changedCells().isEmpty());
                            earlySweeps.set(band.sweep());
                        } else if (!interrupted) {
                            assertNotNull(band.changedCells(), "keep certified hints on final output");
                        } else assertNull(band.changedCells(), "interrupted predecessor needs complete final rows");
                        for (int x = 0; x < DOMAIN.size(); x++) {
                            if (band.requiresUpload(x)) {
                                System.arraycopy(band.texels(), x * WORDS, image, (start + x) * WORDS, WORDS);
                                positiveBeforeFinal |= intermediate && start + x == witness && band.lit(x);
                                if (start + x == indirectWitness && firstIndirectWrite < 0 && band.lit(x)) {
                                    firstIndirectWrite = band.sweep();
                                }
                            } else if (intermediate) assertFalse(band.present(x));
                        }
                    }
                }
                assertTrue(positiveBeforeFinal);
                assertTrue(earlySweeps.get(0));
                if (interrupted) {
                    // The restored lamp lights both intervening donors. The narrow
                    // sun aperture can give these same cells a zero first bounce.
                    assertTrue(earlySweeps.get(1));
                } else if (quality == Quality.FULL) {
                    assertEquals(2, firstIndirectWrite, "aperture receiver first lit by the second bounce");
                }
                assertTrue(earlySweeps.nextSetBit(3) < 0);
                var expected = image();
                replay(new DiffuseField(rooms, DOMAIN, SUN, quality), quality, expected);
                assertArrayEquals(expected, image, "reopen " + quality + " interrupted=" + interrupted);
            }
        }
    }
}
