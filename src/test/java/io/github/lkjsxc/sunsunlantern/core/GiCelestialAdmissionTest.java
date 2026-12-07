package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class GiCelestialAdmissionTest {
    private static final Sun A = new Sun(0, 1, 0, 1);
    private static final Sun B = new Sun(0.6, 0.8, 0, 1);
    private static final Sun C = new Sun(0.8, 0.6, 0, .75f);
    private static final Sun D = new Sun(1, 0, 0, 0);

    @Test void firstColdSourceDoesNotWaitForCoarseReadinessOrARelease() {
        var admission = new GiCelestialAdmission();
        var initial = admission.request(A, false);
        assertNotNull(initial);
        assertSame(initial, admission.admitted());
        assertEquals(A, initial.sun());
        assertNull(admission.proposal());
        assertFalse(admission.admitReady(initial.generation()), "cold admission is not pending readiness");
    }

    @Test void warmProposalCannotChangeNearInputsUntilItsExactReadinessArrives() {
        var admission = new GiCelestialAdmission();
        var initial = admission.request(A, true);
        admission.request(B, true);
        var proposal = admission.proposal();
        assertEquals(B, proposal.sun());
        assertSame(initial, admission.admitted());
        assertFalse(admission.admitReady(proposal.generation() + 1));
        assertSame(initial, admission.admitted());
        assertSame(proposal, admission.proposal());
        assertTrue(admission.admitReady(proposal.generation()));
        assertSame(proposal, admission.admitted());
        assertNull(admission.proposal());
    }

    @Test void sameSunHeldLightGeometryAndRecenterRequestsKeepOneGeneration() {
        var admission = new GiCelestialAdmission();
        var initial = admission.request(A, false);
        for (int frame = 0; frame < 80; frame++) {
            // Value identity matters: each event may carry a fresh immutable key.
            var sameSun = new Sun(0, 1, 0, 1);
            assertSame(initial, admission.request(sameSun, (frame & 1) == 0));
            assertSame(initial, admission.admitted());
            assertNull(admission.proposal());
        }
    }

    @Test void aReturnToAnEarlierSunHasANewGenerationAndNoOldAcceptance() {
        var admission = new GiCelestialAdmission();
        var firstA = admission.request(A, true);
        admission.request(B, true);
        var b = admission.proposal();
        assertTrue(admission.admitReady(b.generation()));
        admission.request(A, true);
        var secondA = admission.proposal();
        assertEquals(firstA.sun(), secondA.sun());
        assertNotEquals(firstA.generation(), secondA.generation());
        assertFalse(admission.admitReady(firstA.generation()));
        assertSame(b, admission.admitted());
        assertTrue(admission.admitReady(secondA.generation()));
        assertSame(secondA, admission.admitted());
    }

    @Test void changingDesiredKeysCannotStarveAPinnedCoarsePreparation() {
        var admission = new GiCelestialAdmission();
        var initial = admission.request(A, true);
        admission.request(B, true);
        var pinned = admission.proposal();
        for (int frame = 0; frame < 60; frame++) {
            admission.request(frame % 3 == 0 ? C : frame % 3 == 1 ? D : A, true);
            assertSame(pinned, admission.proposal());
            assertSame(initial, admission.admitted());
        }
        assertTrue(admission.admitReady(pinned.generation()));
        assertSame(pinned, admission.admitted());
        // The live desired key is observed again after this completed admission.
        admission.request(D, false);
        assertNull(admission.proposal(), "catch-up retains the admitted generation until its release settles");
        admission.request(D, true);
        var following = admission.proposal();
        assertEquals(D, following.sun());
        assertTrue(following.generation() > pinned.generation());
        assertTrue(admission.admitReady(following.generation()));
        assertSame(following, admission.admitted());
    }

    @Test void firstCoarseCatchUpFinishesBeforeAProposalCanReplaceItsSource() {
        var admission = new GiCelestialAdmission();
        var initial = admission.request(A, false);
        for (int frame = 0; frame < 30; frame++) {
            admission.request(frame % 2 == 0 ? B : C, false);
            assertNull(admission.proposal(), "initial coarse work must keep the admitted cold source");
            assertSame(initial, admission.admitted());
        }
        admission.request(B, true);
        var prepared = admission.proposal();
        assertNotNull(prepared);
        admission.request(C, false);
        assertSame(prepared, admission.proposal(), "an intervening fade cannot restart finite coarse work");
        assertFalse(admission.admitReady(prepared.generation()));
        admission.request(C, true);
        assertSame(prepared, admission.proposal(), "a newer desired key cannot replace completed work");
        assertTrue(admission.admitReady(prepared.generation()));
    }

    @Test void readinessRechecksTheCurrentReleaseGateAfterAnInterveningNearEdit() {
        var admission = new GiCelestialAdmission();
        var initial = admission.request(A, true);
        admission.request(B, true);
        var prepared = admission.proposal();
        admission.request(B, false);
        assertFalse(admission.admitReady(prepared.generation()));
        assertSame(initial, admission.admitted());
        assertSame(prepared, admission.proposal());
        admission.request(B, true);
        assertTrue(admission.admitReady(prepared.generation()));
    }

    @Test void repeatedReadinessCannotReopenAnAlreadyConsumedAdmission() {
        var admission = new GiCelestialAdmission();
        admission.request(A, true);
        admission.request(B, true);
        var b = admission.proposal();
        assertTrue(admission.admitReady(b.generation()));
        admission.request(C, true);
        var c = admission.proposal();
        assertFalse(admission.admitReady(b.generation()));
        assertSame(b, admission.admitted());
        assertSame(c, admission.proposal());
        assertTrue(admission.admitReady(c.generation()));
        assertFalse(admission.admitReady(c.generation()));
        assertSame(c, admission.admitted());
    }

    @Test void resetRejectsOldReadinessEvenWhenTheSameSunIsProposedAgain() {
        var admission = new GiCelestialAdmission();
        var first = admission.request(A, true);
        admission.request(B, true);
        var obsolete = admission.proposal();
        admission.clear();
        assertNull(admission.admitted());
        assertNull(admission.proposal());
        assertFalse(admission.admitReady(obsolete.generation()));
        var newCold = admission.request(A, false);
        assertTrue(newCold.generation() > obsolete.generation());
        assertNotEquals(first.generation(), newCold.generation());
        admission.request(B, true);
        var fresh = admission.proposal();
        assertEquals(obsolete.sun(), fresh.sun());
        assertNotEquals(obsolete.generation(), fresh.generation());
        assertFalse(admission.admitReady(obsolete.generation()));
        assertSame(newCold, admission.admitted());
        assertTrue(admission.admitReady(fresh.generation()));
    }

    @Test void aDiffuseSkyChangeIsACelestialChangeEvenWithTheSameBeam() {
        var admission = new GiCelestialAdmission();
        var initial = admission.request(A, true);
        var skyChange = new Sun(A.x(), A.y(), A.z(), A.power(), A.red(), A.green(), A.blue(),
            A.skyPower() * .5f, A.skyRed(), A.skyGreen(), A.skyBlue());
        admission.request(skyChange, true);
        var proposal = admission.proposal();
        assertNotNull(proposal);
        assertEquals(skyChange, proposal.sun());
        assertSame(initial, admission.admitted());
        assertTrue(admission.admitReady(proposal.generation()));
    }
}
