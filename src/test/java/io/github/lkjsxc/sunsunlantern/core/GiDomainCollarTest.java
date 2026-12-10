package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class GiDomainCollarTest {
    // These scripts step time for an ordinary fade of 1/0.54 s; the released fade is shorter.
    private static final double SCRIPT_FADE = 1 / .54;
    private static final Domain A = new Domain(0, 0, 0, 32);
    private static final Domain B = new Domain(-8, 0, 0, 32);
    private static final Domain C = new Domain(-16, 0, 0, 32);
    private static final Domain D = new Domain(-24, 0, 0, 32);

    private static double[] samples(FarOptics.CollarFrame frame) {
        double[] result = new double[121];
        for (int i = 0; i < result.length; i++) result[i] = frame.coverage(-12 + i * .5, 16, 16);
        return result;
    }

    @Test void movementRetainsTheOldWorldCollarUntilExactCompletion() {
        var collar = new FarOptics.Collar();
        collar.domain(A, true, 0);
        var before = samples(collar.snapshot());
        collar.domain(B, false, 0);
        assertArrayEquals(before, samples(collar.snapshot()));
        collar.frame(20);
        assertArrayEquals(before, samples(collar.snapshot()), "unfinished rows cannot expose a new coverage edge");
        collar.complete(A, 20);
        assertArrayEquals(before, samples(collar.snapshot()), "obsolete completion is not the requested domain");
        collar.complete(B, 20);
        assertEquals(0, collar.snapshot().progress());
        assertArrayEquals(before, samples(collar.snapshot()));
        collar.frame(20.25);
        var frame = collar.snapshot();
        assertEquals(.25f, frame.progress());
        for (double x = -8; x < 32; x += .5) {
            double a = FarOptics.collar(A, x, 16, 16), b = FarOptics.collar(B, x, 16, 16);
            assertEquals(a + (b - a) * .25, frame.coverage(x, 16, 16));
        }
        collar.frame(21);
        assertEquals(B, collar.snapshot().before());
        assertEquals(B, collar.snapshot().after());
    }

    @Test void interruptedRecentersFinishTheirBlendAndQueueTheLatestCompletedDomain() {
        var collar = new FarOptics.Collar();
        collar.domain(A, true, 0);
        collar.domain(B, false, 0);
        collar.complete(B, 0);
        collar.frame(.4);
        var before = samples(collar.snapshot());
        collar.domain(C, false, .4);
        collar.complete(C, .4);
        assertArrayEquals(before, samples(collar.snapshot()), "a third domain cannot snap an interrupted mixture");
        assertEquals(B, collar.snapshot().after());
        collar.frame(.75);
        assertEquals(.75f, collar.snapshot().progress());
        collar.frame(1);
        assertEquals(B, collar.snapshot().before());
        assertEquals(C, collar.snapshot().after());
        assertEquals(0, collar.snapshot().progress());
        for (double x = -8; x < 24; x += .5) {
            assertEquals(FarOptics.collar(B, x, 16, 16), collar.snapshot().coverage(x, 16, 16));
        }
        collar.frame(1.5);
        assertEquals(.5f, collar.snapshot().progress());
        collar.frame(2);
        assertEquals(C, collar.snapshot().before());
    }

    @Test void anUnfinishedNewestMoveDoesNotReleaseAnObsoleteQueuedCollar() {
        var collar = new FarOptics.Collar();
        collar.domain(A, true, 0);
        collar.domain(B, false, 0);
        collar.complete(B, 0);
        collar.domain(C, false, .2);
        collar.complete(C, .2);
        collar.domain(D, false, .4);
        collar.frame(1);
        assertEquals(B, collar.snapshot().before());
        assertEquals(B, collar.snapshot().after());
        collar.complete(C, 1.2);
        collar.frame(3);
        assertEquals(B, collar.snapshot().after());
        collar.complete(D, 3);
        assertEquals(D, collar.snapshot().after());
        assertEquals(0, collar.snapshot().progress());
    }


    @Test void aNewTicketSupersedesOnlyQueuedCompletionNotTheAlreadyReleasedBlend() {
        var collar = new FarOptics.Collar();
        collar.domain(A, true, 0);
        collar.domain(B, false, 0);
        collar.complete(B, 0);
        collar.domain(C, false, .25);
        collar.complete(C, .25);
        var before = samples(collar.snapshot());
        collar.pending(C);
        assertArrayEquals(before, samples(collar.snapshot()));
        collar.frame(1);
        assertEquals(B, collar.snapshot().before());
        assertEquals(B, collar.snapshot().after());
        collar.complete(C, 1.25);
        assertEquals(C, collar.snapshot().after());
        assertEquals(0, collar.snapshot().progress());
    }

    @Test void returningToTheOldDomainDoesNotResetAnActiveMixture() {
        var collar = new FarOptics.Collar();
        collar.domain(A, true, 0);
        collar.domain(B, false, 0);
        collar.complete(B, 0);
        collar.frame(.3);
        double[] displayed = samples(collar.snapshot());
        collar.domain(A, false, .3);
        collar.complete(A, .3);
        assertArrayEquals(displayed, samples(collar.snapshot()));
        collar.frame(1);
        assertEquals(B, collar.snapshot().before());
        assertEquals(A, collar.snapshot().after());
        collar.frame(2);
        assertEquals(A, collar.snapshot().before());
    }

    @Test void coveredInteriorsAndTheCameraTaperKeepTheirExactValues() {
        for (float progress : new float[]{0, .13f, .5f, .91f, 1}) {
            var frame = new FarOptics.CollarFrame(A, B, progress);
            for (double x = 3; x <= 21; x += .25) {
                assertEquals(Double.doubleToLongBits(1), Double.doubleToLongBits(frame.coverage(x, 16, 16)));
                for (double radius = 0; radius <= 8; radius += .5) {
                    assertEquals(Double.doubleToLongBits(1),
                        Double.doubleToLongBits(frame.coverage(x, 16, 16) * FarOptics.cameraCoverage(32, radius)));
                }
            }
        }
        for (double edge = -4; edge <= 20; edge += .125) for (double radius = 0; radius <= 24; radius += .25) {
            var settled = new FarOptics.CollarFrame(A, A, 0);
            double old = FarOptics.coverage(32, Math.min(edge, 32 - edge), radius);
            assertEquals(old, settled.coverage(edge, 16, 16) * FarOptics.cameraCoverage(32, radius));
        }
    }

    @Test void historyUsesTheAcceptedTicketAndItsStallLimitedDrawClock() {
        var history = new GiDisplayHistory(32, SCRIPT_FADE);
        history.frame(0);
        history.domain(A, true);
        var cold = new GiPublication.Ticket(A, 1, 0, false);
        history.begin(cold, false);
        history.finish(cold);
        assertEquals(0, history.release().duration());
        assertEquals(1, history.release().weight(history.displayClock()));
        history.domain(B, false);
        var superseded = new GiPublication.Ticket(B, 1, 0, false);
        history.begin(superseded, true);
        var accepted = new GiPublication.Ticket(B, 1, 1, false);
        history.begin(accepted, true);
        history.finish(superseded);
        assertEquals(A, history.collarFrame().after());
        history.finish(accepted);
        assertSame(accepted, history.release().ticket());
        assertEquals(B, history.collarFrame().after());
        history.frame(20_000_000_000L);
        assertEquals(.09f, history.collarFrame().progress(), .000001);
        assertEquals(.09f, history.release().weight(history.displayClock()), .000001);
        history.domain(C, true);
        assertEquals(C, history.collarFrame().before());
        assertNull(history.release());
    }

    @Test void aSettledBlackReceiverRetainsCoverageThroughoutRelocationStaging() {
        int size = 32, y = 16, z = 16, x = 16;
        var history = new GiDisplayHistory(size, SCRIPT_FADE);
        var publication = new GiPublication(size);
        var plane = new GiTracePlane(size, y);
        history.frame(0);
        history.domain(A, true);
        publication.domain(A);
        var ticket = publication.solve(false);
        history.begin(ticket, false);
        short[] words = new short[size * 6 * DiffuseField.LAYERS * 4];
        for (int i = 0; i < size; i++) {
            words[(6 * i + 1) * DiffuseField.LAYERS * 4 + 3] = Float.floatToFloat16(1);
        }
        var band = new DiffuseField.Band(y, z, 4, words);
        publication.publish(ticket, y, z, 4, 0, band::lit, (offset, ax, row, width) -> {
            var packed = ShortBuffer.allocate(width * 6 * GiDisplayHistory.LAYERS * 4);
            history.pack(band, offset, row * size + ax, width, publication, packed);
            packed.flip();
            plane.radiance(plane.capture(packed, row, width), ax, row);
        });
        history.finish(ticket);
        for (int i = 1; i <= 14; i++) history.frame(i * 200_000_000L);
        int slot = (y * size + z) * size + x;
        assertEquals(255, history.progressCode(slot));
        assertEquals(255, publication.validity(slot));
        history.domain(B, false);
        publication.domain(B);
        history.begin(publication.solve(false), true);
        var mask = ByteBuffer.allocate(size * size * size);
        assertTrue(publication.writeMask(mask, history));
        plane.mask(mask);
        plane.collar(history.collarFrame());
        var sample = plane.sample(B, x, z, x + .5, y + 1, z + .5, history.shaderPhase());
        assertEquals(GiTracePlane.State.valid, sample.state());
        assertEquals(0, sample.red());
        assertEquals(0, sample.green());
        assertEquals(0, sample.blue());
        assertEquals(1, sample.coverage(), "black is solved geometry, not missing coverage");
    }

    @Test void traceUsesTheUploadedWorldCollarRatherThanTheCurrentAddressDomain() {
        int size = 32, y = 16, z = 16, x = 1;
        var plane = new GiTracePlane(size, y);
        int faceWords = GiDisplayHistory.LAYERS * 4;
        var packed = ShortBuffer.allocate(6 * faceWords);
        for (int c = 0; c < 3; c++) packed.put(faceWords + c, Float.floatToFloat16(1));
        packed.put(faceWords + 3, Float.floatToFloat16(1));
        plane.radiance(plane.capture(packed, y * size + z, 1), x, y * size + z);
        byte[] mask = new byte[size * size];
        mask[z * size + x] = (byte) 255;
        plane.maskSlice(mask);
        for (float progress : new float[]{0, .25f, .75f, 1}) {
            var frame = new FarOptics.CollarFrame(A, B, progress);
            plane.collar(frame);
            var sample = plane.sample(B, x, z, x + .5, y + 1, z + .5, 0);
            assertEquals(frame.coverage(x + .5, y + 1, z + .5), sample.coverage());
        }
    }
}
