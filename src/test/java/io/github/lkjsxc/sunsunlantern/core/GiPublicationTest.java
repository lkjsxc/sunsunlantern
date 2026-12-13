package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GiPublicationTest {
    private static final int SIZE = 8;
    private static final GiPublication.Upload NO_UPLOAD = (offset, x, y, width) -> {};

    @Test
    void liveSunKeepsDisplayedReceiversUntilTheNextIncompatibleSourceDeadline() {
        var publication = new GiPublication(SIZE);
        publication.domain(new Domain(0, 0, 0, SIZE));
        var initial = publication.solve(false);
        publication.publish(initial, 0, 0, 1, 1L, NO_UPLOAD);
        publication.compatibleSourceChanged();
        publication.expire(21_000_000_000L);
        assertEquals(SIZE, publication.coverage());
        assertTrue(publication.fresh(initial, 21_000_000_000L));
        var next = publication.solve(true);
        assertEquals(initial.source() + 1, next.source());
        publication.publish(next, 0, 1, 1, 22_000_000_000L, NO_UPLOAD);
        publication.sourceChanged(30_000_000_000L);
        publication.compatibleSourceChanged();
        publication.expire(49_999_999_999L);
        assertEquals(2 * SIZE, publication.coverage());
        publication.expire(50_000_000_000L);
        assertEquals(0, publication.coverage(), "a later Sun cannot renew incompatible light");
        assertFalse(publication.fresh(next, 50_000_000_000L));
    }

    @Test
    void coalescesSunAndEmitterRevisionsWithoutRestartingTheInFlightBounce() {
        var publication = new GiPublication(SIZE);
        publication.domain(new Domain(0, 0, 0, SIZE));
        var initial = publication.solve(false);
        assertEquals(SIZE, publication.publish(initial, 0, 0, 1, 1L, NO_UPLOAD));

        for (long now = 2; now < 100; now++) {
            publication.sourceChanged(now);
            assertSame(initial, publication.solve(false));
            assertTrue(publication.accepts(initial));
        }

        var next = publication.solve(true);
        assertEquals(98, next.source() - initial.source());
        assertEquals(initial.visibility(), next.visibility());
        assertEquals(SIZE, publication.coverage());
        assertEquals(0, publication.publish(initial, 0, 0, 1, 100L, NO_UPLOAD));
        assertEquals(0, publication.publish(next, 0, 0, 0, 100L, NO_UPLOAD));
        assertEquals(SIZE, publication.publish(next, 0, 0, 1, 101L, NO_UPLOAD));
        publication.expire(Long.MAX_VALUE / 2);
        assertEquals(SIZE, publication.coverage());
    }

    @Test
    void withheldCellsShowNothingFromTheirTicketAndAreFilledByTheNext() {
        var publication = new GiPublication(SIZE);
        var domain = new Domain(0, 0, 0, SIZE);
        publication.domain(domain);
        var first = publication.solve(false);
        var doubtful = new BitSet();
        doubtful.set(2, 5);
        publication.withhold(first, doubtful);

        var widths = new ArrayList<Integer>();
        assertEquals(SIZE - 3, publication.publish(first, 0, 0, 0, 1L, (offset, x, y, width) -> widths.add(width)));
        assertEquals(List.of(2, SIZE - 5), widths);
        assertEquals(SIZE - 3, publication.publish(first, 0, 0, 1, 2L, NO_UPLOAD));
        for (int x = 0; x < SIZE; x++) assertEquals(x >= 2 && x < 5 ? 0 : 255, publication.validity(x));
        assertEquals(SIZE - 3, publication.coverage());

        // The missing sections arrive: the next ticket owes nothing to the first one's mask.
        publication.captureChanged();
        assertSame(first, publication.solve(false));
        var second = publication.solve(true);
        assertNotSame(first, second);
        assertThrows(IllegalArgumentException.class, () -> publication.withhold(first, doubtful));
        assertEquals(SIZE, publication.publish(second, 0, 0, 1, 3L, NO_UPLOAD));
        assertEquals(SIZE, publication.coverage());
        assertEquals(255, publication.validity(3));
    }

    @Test
    void aSolveThatShowsNothingStartsAgainWhenItsMissingSectionsCome() {
        var publication = new GiPublication(SIZE);
        publication.domain(new Domain(0, 0, 0, SIZE));
        var first = publication.solve(false);
        var doubtful = new BitSet();
        doubtful.set(0, SIZE);
        publication.withhold(first, doubtful);
        assertEquals(0, publication.publish(first, 0, 0, 0, 1L, NO_UPLOAD));

        // A capture change that brings nothing the solve waits for does not restart it.
        publication.captureChanged(false);
        assertSame(first, publication.solve(false));
        publication.captureChanged(true);
        var second = publication.solve(false);
        assertNotSame(first, second);
        assertFalse(publication.accepts(first));
        assertEquals(SIZE, publication.publish(second, 0, 0, 0, 2L, NO_UPLOAD));

        // Once cells are shown, a later arrival waits for the solve to finish as before.
        publication.withhold(second, doubtful);
        publication.captureChanged(true);
        assertSame(second, publication.solve(false));
        assertNotSame(second, publication.solve(true));
    }

    @Test
    void coalescesCaptureRefreshesWithoutAgingUnchangedLightSources() {
        var publication = new GiPublication(SIZE);
        publication.domain(new Domain(0, 0, 0, SIZE));
        var first = publication.solve(false);
        publication.publish(first, 0, 0, 1, 0L, NO_UPLOAD);
        publication.captureChanged();
        publication.captureChanged();

        long later = 60_000_000_000L;
        publication.expire(later);
        assertSame(first, publication.solve(false));
        assertEquals(SIZE, publication.coverage());
        assertEquals(SIZE, publication.publish(first, 0, 0, 2, later, NO_UPLOAD));

        var next = publication.solve(true);
        assertNotSame(first, next);
        assertEquals(first, next);
        assertFalse(publication.accepts(first));
        assertSame(next, publication.solve(true));
        assertEquals(SIZE, publication.coverage());
    }

    @Test
    void addingAnEmitterAdmitsPrimaryLightWhereThePreviousResultWasDark() {
        var publication = new GiPublication(SIZE);
        publication.domain(new Domain(0, 0, 0, SIZE));
        var lit = publication.solve(false);
        int darkStart = SIZE / 2;
        publication.publish(lit, 0, 0, 1, 0, x -> x < darkStart, NO_UPLOAD);
        publication.sourceAdded(1);
        var after = publication.solve(false);
        assertFalse(publication.accepts(lit));
        assertEquals(SIZE, publication.coverage());

        assertEquals(SIZE - darkStart, publication.publish(after, 0, 0, 0, 2, (offset, x, y, width) -> {
            assertEquals(darkStart, offset);
            assertEquals(SIZE - darkStart, width);
        }));
        assertEquals(0, publication.publish(after, 0, 0, 0, 3, NO_UPLOAD));
        assertEquals(SIZE, publication.publish(after, 0, 0, 1, 4, NO_UPLOAD));
    }

    @Test
    void removingAnEmitterReplacesAnUnfinishedSourceImmediately() {
        var publication = new GiPublication(SIZE);
        publication.domain(new Domain(0, 0, 0, SIZE));
        var lit = publication.solve(false);
        publication.publish(lit, 0, 0, 1, 0, NO_UPLOAD);

        publication.sourceRemoved(1);
        var after = publication.solve(false);
        assertNotSame(lit, after);
        assertFalse(publication.accepts(lit));
        assertEquals(0, publication.coverage());
        assertEquals(1, bytes(publication).get(0));

        assertEquals(SIZE, publication.publish(after, 0, 0, 0, 2, NO_UPLOAD));
        assertEquals(255, Byte.toUnsignedInt(bytes(publication).get(0)));
    }

    @Test
    void expiringOldSourceClearsItsMaskAndRejectsLateRadiance() {
        var publication = new GiPublication(SIZE);
        publication.domain(new Domain(0, 0, 0, SIZE));
        var ticket = publication.solve(false);
        publication.publish(ticket, 0, 0, 1, 1L, NO_UPLOAD);
        publication.sourceChanged(2L);

        long later = 60_000_000_000L;
        publication.expire(later);
        assertEquals(0, publication.coverage());
        assertEquals(0, publication.publish(ticket, 0, 0, 1, later,
            (offset, x, y, width) -> fail("expired light reached the texture")));
        var mask = bytes(publication);
        while (mask.hasRemaining()) assertEquals(0, mask.get());
    }

    @Test
    void preservesTheExactWorldOverlapInBothDirectionsAndAlongADiagonal() {
        assertOverlap(new Domain(3, 1, 6, SIZE), new Domain(6, 1, 6, SIZE));
        assertOverlap(new Domain(-3, -1, -6, SIZE), new Domain(-6, -1, -6, SIZE));
        assertOverlap(new Domain(-6, 3, -2, SIZE), new Domain(-3, 1, -5, SIZE));
        assertOverlap(new Domain(-6, 3, -2, SIZE), new Domain(10, 1, -5, SIZE));
    }

    @Test
    void recenterPublishesEarlyOnlyAfterTheLastDrawableFaceLeaves() {
        var publication = new GiPublication(SIZE);
        publication.domain(new Domain(0, 0, 0, SIZE));
        var ticket = publication.solve(false);
        int cellWords = 6 * DiffuseField.LAYERS * 4;
        var words = new short[SIZE * cellWords];
        words[cellWords + 3] = Float.floatToFloat16(1); // x=1 has a certified, exactly black face
        var transfer = new GiSparseTransfers(ticket, List.of(new DiffuseField.Band(0, 0, 1, words)));
        transfer.drain(publication, 0, (band, offset, x, y, width) -> {}, band -> {});

        publication.domain(new Domain(1, 0, 0, SIZE));
        publication.solve(false);
        assertEquals(SIZE - 1, publication.coverage());
        assertEquals(255, publication.validity(1));
        assertFalse(publication.needsEarlyLight());

        publication.domain(new Domain(2, 0, 0, SIZE));
        publication.solve(false);
        assertEquals(SIZE - 2, publication.coverage());
        assertTrue(publication.needsEarlyLight());
    }

    @Test
    void recenterRejectsLateRowsEvenWhenTheCameraReturnsBeforeTheNextJob() {
        var publication = new GiPublication(SIZE);
        var start = new Domain(-4, 3, -2, SIZE);
        publication.domain(start);
        var old = publication.solve(false);
        publication.publish(old, 4, 4, 1, 1L, NO_UPLOAD);
        publication.domain(new Domain(0, 3, -2, SIZE));
        publication.domain(start);
        assertEquals(4, publication.coverage());
        assertEquals(0, publication.publish(old, 4, 4, 1, 2L,
            (offset, x, y, width) -> fail("old domain reached the texture")));
    }

    @Test
    void shutterRevokesLightBeforeAnyClosedGeometryCanPublish() {
        var publication = new GiPublication(SIZE);
        publication.domain(new Domain(5, -1, -3, SIZE));
        var open = publication.solve(false);
        List<List<Integer>> uploads = new ArrayList<>();
        publication.publish(open, 1, 2, 1, 1L, (offset, x, y, width) -> uploads.add(List.of(offset, x, y, width)));
        assertEquals(List.of(List.of(0, 5, 7, 3), List.of(3, 0, 7, 5)), uploads);
        assertEquals(SIZE, publication.coverage());
        publication.invalidate(true);
        assertEquals(0, publication.coverage());
        var mask = bytes(publication);
        while (mask.hasRemaining()) assertEquals(1, mask.get());

        var closed = publication.solve(false);
        assertTrue(closed.visibility() > open.visibility());
        assertEquals(open.source(), closed.source());
        assertEquals(0, publication.publish(open, 1, 2, 6, 2L,
            (offset, x, y, width) -> fail("stale shutter light reached the texture")));
        assertEquals(SIZE, publication.publish(closed, 1, 2, 0, 3L, NO_UPLOAD));
        int row = 7 * SIZE;
        assertEquals(255, Byte.toUnsignedInt(bytes(publication).get(row)));
        publication.finishPrimary(closed, 3L);
        assertEquals(0, bytes(publication).get(0));
    }

    @Test
    void editOnAWrappedDomainKeepsOtherCellsAndRejectsTheOldSolve() {
        Domain bounds = new Domain(-3, 3, -2, SIZE);
        var pub = new GiPublication(SIZE);
        pub.domain(bounds);
        var old = pub.solve(false);
        pub.publish(old, 0, 0, 1, 1, NO_UPLOAD);
        int first = (3 * SIZE + 6) * SIZE;
        var revoke = new BitSet();
        revoke.set(2); // world x=-1, wrapped x=7
        revoke.set(3); // world x= 0, wrapped x=0
        pub.geometryEdited(bounds, revoke);
        assertEquals(6, pub.coverage());
        assertFalse(pub.fresh(old, 1));
        var edited = pub.solve(false);
        assertTrue(edited.selective());
        assertFalse(pub.needsEarlyLight());
        assertEquals(127, pub.validity(first));
        assertEquals(127, pub.validity(first + 7));
        assertEquals(255, pub.validity(first + 5));
        pub.finishPrimary(edited, 2);
        // Warm primary has not sent any worker bands.
        assertEquals(127, pub.validity(first));
        pub.absent(first + 7);
        assertEquals(127, pub.validity(first + 7));
        pub.finishFinal(old, 2);
        assertEquals(127, pub.validity(first + 7));
        pub.admit(first, false);
        assertEquals(255, pub.validity(first));
        pub.finishFinal(edited, 3);
        assertEquals(0, pub.validity(first + 7));

        pub.geometryEdited(bounds, new BitSet());
        assertFalse(pub.accepts(edited));
        assertEquals(7, pub.coverage());
        assertThrows(IllegalArgumentException.class, () -> pub.geometryEdited(new Domain(0,0,0,SIZE), revoke));
    }

    @Test
    void movingImmediatelyAfterAnEditCannotDarkenAWrappedReplacement() {
        var from = new Domain(-1, -1, -1, SIZE);
        var pub = new GiPublication(SIZE);
        pub.domain(from);
        var initial = pub.solve(false);
        pub.publish(initial, 0, 0, 1, 0, NO_UPLOAD);
        var revoke = new BitSet();
        revoke.set(0, 2);
        pub.geometryEdited(from, revoke);
        var edited = pub.solve(false);
        pub.domain(new Domain(0, -1, -1, SIZE));
        int row = (7 * SIZE + 7) * SIZE;
        assertEquals(0, pub.validity(row + 7), "entering world x=7 must not inherit x=-1");
        assertEquals(127, pub.validity(row), "overlapping world x=0 stays revoked");
        assertEquals(255, pub.validity(row + 1));
        assertFalse(pub.fresh(edited, 0));
    }

    @Test
    void aLocalRemovalRetainsItsExteriorThroughTheSourceDeadlineAndALaterSunChangeExpiresIt() {
        var bounds = new Domain(0, 0, 0, SIZE);
        var pub = new GiPublication(SIZE);
        pub.domain(bounds);
        var old = pub.solve(false);
        pub.publish(old, 0, 0, 1, 0, NO_UPLOAD);
        var revoke = new BitSet();
        revoke.set(0, 2);
        pub.sourceRemoved(1L, bounds, revoke);
        var after = pub.solve(false);
        assertTrue(after.source() > old.source());
        assertFalse(pub.accepts(old));
        pub.expire(21_000_000_001L);
        assertEquals(127, pub.validity(0));
        assertEquals(255, pub.validity(2));
        pub.sourceChanged(22_000_000_000L);
        pub.expire(42_000_000_000L);
        assertEquals(0, pub.validity(2));
    }

    private static void assertOverlap(Domain from, Domain to) {
        var publication = new GiPublication(SIZE);
        publication.domain(from);
        var ticket = publication.solve(false);
        for (int y = 0; y < SIZE; y++) {
            for (int z = 0; z < SIZE; z++) publication.publish(ticket, y, z, 1, 0L, NO_UPLOAD);
        }
        publication.domain(to);
        var mask = bytes(publication);
        int expectedCoverage = 0;
        for (int y = to.y(); y < to.y() + SIZE; y++) {
            for (int z = to.z(); z < to.z() + SIZE; z++) {
                for (int x = to.x(); x < to.x() + SIZE; x++) {
                    boolean expected = from.face(x, y, z, 0) >= 0;
                    int pos = (Math.floorMod(y, SIZE) * SIZE + Math.floorMod(z, SIZE)) * SIZE + Math.floorMod(x, SIZE);
                    assertEquals(expected, mask.get(pos) != 0, "world cell " + x + "," + y + "," + z);
                    if (expected) expectedCoverage++;
                }
            }
        }
        assertEquals(expectedCoverage, publication.coverage());
    }

    private static ByteBuffer bytes(GiPublication publication) {
        var mask = ByteBuffer.allocate(SIZE * SIZE * SIZE);
        assertTrue(publication.writeMask(mask));
        return mask;
    }
}
