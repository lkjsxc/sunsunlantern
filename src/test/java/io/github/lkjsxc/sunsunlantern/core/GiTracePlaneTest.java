package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import io.github.lkjsxc.sunsunlantern.core.GiTracePlane.State;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import org.junit.jupiter.api.Test;

final class GiTracePlaneTest {
    // These scripts step time for an ordinary fade of 1/0.54 s; the released fade is shorter.
    private static final double SCRIPT_FADE = 1 / .54;
    private static final int SIZE = 4, WORDS = (DiffuseField.LAYERS + 1) * 4;
    private static final float PHASE = 0.375f;
    private final GiTracePlane plane = new GiTracePlane(SIZE, -1);
    private final byte[] mask = new byte[SIZE * SIZE];
    private Domain domain = new Domain(-2, -2, -2, SIZE);

    private void upload(int x, int z, float visibility, float target, float previous, float oldCoverage) {
        upload(x, z, visibility, target, previous, oldCoverage, visibility);
    }

    private void upload(int x, int z, float visibility, float target, float previous, float oldCoverage,
                        float oldVisibility) {
        var staging = ShortBuffer.allocate(7 + 6 * WORDS);
        staging.position(7);
        int face = staging.position() + WORDS;
        for (int c = 0; c < 3; c++) {
            staging.put(face + c, Float.floatToFloat16(target));
            staging.put(face + 8 + c, Float.floatToFloat16(0.25f * target));
            staging.put(face + 12 + c, Float.floatToFloat16(0.125f * target));
            staging.put(face + 20 + c, Float.floatToFloat16(previous));
        }
        staging.put(face + 3, Float.floatToFloat16(visibility));
        staging.put(face + 7, Float.floatToFloat16(oldVisibility));
        staging.put(face + 23, Float.floatToFloat16(oldCoverage));
        int row = (SIZE - 1) * SIZE + Math.floorMod(z, SIZE);
        var saved = plane.capture(staging, row, 1);
        assertEquals(7, staging.position());
        assertNull(plane.capture(staging, 0, 1));
        staging.put(face, (short)0); // render thread has already reused the upload buffer
        plane.radiance(saved, Math.floorMod(x, SIZE), row);
    }

    private void valid(int x, int z, int value) {
        mask[Math.floorMod(z, SIZE) * SIZE + Math.floorMod(x, SIZE)] = (byte)value;
        plane.maskSlice(mask);
    }

    private GiTracePlane.Sample at(int x, int z) {
        return plane.sample(domain, x, z, -0.5, 0, -0.5, PHASE);
    }

    @Test void onlySubmittedRowsAndValidityAreVisibleAcrossWrappedWorldSlots() {
        assertEquals(State.pending, at(-2, -1).state());
        assertTrue(Float.isNaN(at(-2, -1).centerY()));
        upload(-1, -1, 3, 2, 0, 0);
        var full = ByteBuffer.allocate(SIZE * SIZE * SIZE);
        int slot = (SIZE - 1) * SIZE * SIZE + (SIZE - 1) * SIZE + SIZE - 1;
        full.put(slot, (byte)255);
        plane.mask(full);
        assertEquals(0, full.position());
        assertEquals(2, at(-1, -1).centerY());
        assertEquals(0.5f, at(-1, -1).bounce1Y());
        domain = new Domain(-1, -2, -2, SIZE);
        assertEquals(State.outside, at(-2, -1).state());
        assertEquals(2, at(-1, -1).red());
        assertEquals(State.pending, at(2, -1).state());
        valid(-1, -1, 1);
        assertEquals(State.revoked, at(-1, -1).state());
        assertEquals(0, at(-1, -1).centerY());
        assertEquals(1, at(-1, -1).coverage());
    }

    @Test void distinguishesStagedTargetFromDisplayedLightThroughSubmittedMaskChanges() {
        upload(-1, -1, 3, 4, 2, 0.5f);
        valid(-1, -1, 128);
        float w = (125 + PHASE) / 252f;
        float coverage = (1 - w) * 0.5f + w;
        float displayed = (1 - w) + 4 * w;
        var midpoint = at(-1, -1);
        assertEquals(w, midpoint.transitionWeight());
        var nextPhase = plane.sample(domain, -1, -1, -0.5, 0, -0.5, PHASE + 0.25f);
        assertEquals(0.25f / 252, nextPhase.transitionWeight() - w, 1e-7);
        assertEquals(coverage, midpoint.transitionCoverage());
        assertEquals(4, midpoint.targetCenterY());
        assertEquals(displayed, midpoint.centerY(), 1e-6);
        assertEquals(displayed, midpoint.meanY(), 1e-6);
        assertEquals(displayed / coverage, midpoint.localCenterY(), 1e-5);
        assertEquals(1.5 * w * FarOptics.coverage(SIZE, 1.5, 0), midpoint.displayedTargetIndirectY(), 1e-6);
        assertEquals(0, plane.sample(domain, -1, -1, 100, 0, -0.5, PHASE).displayedTargetIndirectY());

        upload(-1, -1, 3, 4, 0, 0);
        valid(-1, -1, 2);
        var first = at(-1, -1);
        assertEquals(0, first.centerY());
        assertEquals(0, first.localCenterY());
        assertEquals(0, first.coverage());
        assertEquals(0, first.displayedTargetIndirectY());
        assertEquals(1.5, first.bounce1Y() + first.bounce2Y());
        valid(-1, -1, 3);
        assertTrue(at(-1, -1).displayedTargetIndirectY() > 0);
        valid(-1, -1, 1);
        assertEquals(0, at(-1, -1).meanY());
    }

    @Test void aReopeningBeamNeverBorrowsTheFormerRoomsVisibilityWhileItsEndpointFades() {
        for (boolean emitter : new boolean[]{false, true}) {
            for (boolean revoked : new boolean[]{false, true}) {
                for (boolean interrupt : new boolean[]{false, true}) {
                    checkRelightPromotion(emitter, revoked, interrupt);
                }
            }
        }
    }

    private static void checkRelightPromotion(boolean emitter, boolean revoked, boolean interrupt) {
        var bounds = new Domain(0, 0, 0, SIZE);
        var publication = new GiPublication(SIZE);
        var history = new GiDisplayHistory(SIZE, SCRIPT_FADE);
        var trace = new GiTracePlane(SIZE, 0);
        var region = new java.util.BitSet();
        region.set(SIZE + 1);
        region.set(2 * SIZE + 1);
        publication.domain(bounds);
        class Replay {
            long now;
            void frame() {
                now += 160_000_000L;
                history.frame(now);
                var mask = ByteBuffer.allocate(SIZE * SIZE * SIZE);
                if (publication.writeMask(mask, history)) trace.mask(mask);
            }
            void submit(GiPublication.Ticket ticket, int z, int sweep, float visibility, float radiance) {
                int faceWords = 4 * DiffuseField.LAYERS;
                var words = new short[SIZE * 6 * faceWords];
                int index = (6 + 1) * faceWords; // x=1, upward face
                for (int rgb = 0; rgb < 3; rgb++) words[index + rgb] = Float.floatToFloat16(radiance);
                words[index + 3] = Float.floatToFloat16(visibility);
                var band = new DiffuseField.Band(0, z, sweep, words);
                var tx = new GiSparseTransfers(ticket, java.util.List.of(band));
                assertEquals(1, tx.drain(publication, now, history, (b, offset, x, y, width) -> {
                    var staging = ShortBuffer.allocate(width * 6 * WORDS);
                    history.pack(b, offset, y * SIZE + x, width, publication, staging);
                    staging.flip();
                    trace.radiance(trace.capture(staging, y, width), x, y);
                }, b -> {}).cells());
                var mask = ByteBuffer.allocate(SIZE * SIZE * SIZE);
                if (publication.writeMask(mask, history)) trace.mask(mask);
            }
            GiTracePlane.Sample sample(int z) {
                return trace.sample(bounds, 1, z, 1, 1, 1, history.shaderPhase());
            }
            void checkShade() {
                var shaded = sample(1);
                assertEquals(shaded.centerY(), shaded.meanY(), 0.000002,
                    "the adjacent beam has a different visibility class in the reopened room");
                assertTrue(shaded.meanY() <= 0.004401);
            }
        }
        var replay = new Replay();
        history.frame(0);
        var old = publication.solve(false);
        replay.submit(old, 1, 6, 1, revoked ? 0.5f : 0);
        replay.submit(old, 2, 6, 1, revoked ? 0.5f : 0);
        for (int i = 0; i < 14; i++) replay.frame();
        if (emitter) publication.sourceAdded(replay.now);
        publication.geometryEdited(bounds, revoked ? region : new java.util.BitSet());
        var opening = publication.solve(false);
        assertEquals(region, publication.beginReopening(opening, region, 6, history));
        history.begin(opening, true);
        replay.submit(opening, 1, 0, 1.125f, 0.0036f);
        replay.submit(opening, 2, 0, 3.25f, 0.83f);
        for (int i = 0; i < 4; i++) replay.frame();
        assertTrue(replay.sample(1).transitionWeight() > 0.3 && replay.sample(1).transitionWeight() < 0.5);
        replay.checkShade();

        var finalTicket = opening;
        if (interrupt) {
            publication.geometryEdited(bounds, new java.util.BitSet());
            finalTicket = publication.solve(false);
            history.begin(finalTicket, true);
        }
        // The two world rows can reach the GPU in separate draws. Repacking a
        // partial beam blend must not present that light under the old closed-room key.
        replay.submit(finalTicket, 2, 6, 3.25f, 0.84f);
        replay.checkShade();
        replay.submit(finalTicket, 1, 6, 1.125f, 0.0044f);
        replay.checkShade();
        history.finish(finalTicket);
        for (int i = 0; i < 14; i++) {
            replay.frame();
            replay.checkShade();
        }
        assertEquals(0.0044f, replay.sample(1).meanY(), 0.000002);
    }

    @Test void oldAndNewVisibilityClassifyTheSameFadingNeighborIndependently() {
        upload(-1, -1, 1.5f, 1, 0, 0);
        valid(-1, -1, 255);
        upload(0, -1, 2, 5, 3, 1, 1.5f);
        float w = (125 + PHASE) / 252f;
        valid(0, -1, 2);
        assertEquals(1.25, at(-1, -1).meanY(), 1e-6);
        valid(0, -1, 128);
        float oldMean = 1 + 0.25f * (1 - w);
        assertEquals(oldMean, at(-1, -1).meanY(), 1e-6);
        valid(0, -1, 255);
        assertEquals(1, at(-1, -1).meanY(), 1e-6);
        assertEquals(1, at(-1, -1).targetMeanY());

        upload(-1, -1, 2, 2, 1, 1, 1.5f);
        valid(0, -1, 2);
        valid(-1, -1, 2);
        assertEquals(1.25, at(-1, -1).meanY(), 1e-6);
        valid(0, -1, 128);
        valid(-1, -1, 128);
        float newMean = 2 + 0.375f * w;
        assertEquals((1 - w) * oldMean + w * newMean, at(-1, -1).meanY(), 1e-6);
        valid(0, -1, 255);
        valid(-1, -1, 255);
        assertEquals(2.375, at(-1, -1).meanY(), 1e-6);
    }

    @Test void fractionalNeighborsWeightBothBilinearAxesAndTheDiagonal() {
        upload(-1, -1, 1.5f, 1, 0, 0);
        valid(-1, -1, 255);
        upload(0, -1, 1.5f, 3, 0, 0);
        upload(-1, 0, 1.5f, 5, 0, 0);
        upload(0, 0, 1.5f, 9, 0, 0);
        valid(0, -1, 128);
        valid(-1, 0, 128);
        valid(0, 0, 128);
        float w = (125 + PHASE) / 252f;
        float left = 1 + w;
        float right = 3 + 1.5f * w * w;
        float quadrant = left + 0.25f * w * (right - left);
        assertEquals((quadrant + (1 + 0.5f * w) + left + 1) / 4f, at(-1, -1).meanY(), 1e-6);
    }

    @Test void neighborEntersFractionallyAndBeamAndVisibilityRemainIndependent() {
        upload(-1, -1, 1.5f, 1, 0, 0);
        upload(0, -1, 1.5f, 3, 0, 0);
        valid(-1, -1, 255);
        valid(0, -1, 2);
        assertEquals(1, at(-1, -1).meanY());
        valid(0, -1, 128);
        float expected = 1 + 0.25f * (125 + PHASE) / 252f;
        assertEquals(expected, at(-1, -1).meanY(), 1e-6);
        assertEquals(1.25, at(-1, -1).targetMeanY(), 1e-6);
        upload(-1, 0, 2, 8, 0, 0);
        valid(-1, 0, 255);
        assertEquals(expected, at(-1, -1).meanY(), 1e-6);
        upload(-1, -1, 3, 1, 0, 0);
        assertEquals(1, at(-1, -1).meanY());
        upload(-1, -1, 1.5f, 0, 0, 0);
        assertEquals(0.375f * (125 + PHASE) / 252f, at(-1, -1).meanY(), 1e-6);
        upload(-1, -1, 0, 0, 0, 0);
        assertEquals(State.absent, at(-1, -1).state());
    }

    @Test void facesInTheBeamBorrowFromEachOtherAcrossSkyClassesAndNeverAcrossTheShadowEdge() {
        upload(-1, -1, 3.5f, 4, 0, 0);
        valid(-1, -1, 255);
        upload(0, -1, 4, 0, 0, 0);
        valid(0, -1, 255);
        assertEquals(3.5, at(-1, -1).meanY());
        assertEquals(0.5, at(0, -1).meanY());
        upload(0, -1, 2, 0, 0, 0);
        assertEquals(4, at(-1, -1).meanY());
        assertEquals(0, at(0, -1).meanY());
    }

    @Test void knownZeroIsARealNeighborAndRevokedOrDisconnectedFacesStayBlack() {
        upload(-1, -1, 1, 4, 0, 0);
        valid(-1, -1, 255);
        upload(0, -1, 1, 0, 0, 0);
        valid(0, -1, 255);
        assertEquals(3.5, at(-1, -1).meanY());
        assertEquals(0.5, at(0, -1).meanY());
        valid(0, -1, 1);
        assertEquals(0, at(0, -1).meanY());
        assertEquals(4, at(-1, -1).meanY());
        upload(-1, -1, 1, 0, 0, 0);
        upload(0, 0, 1, 9, 0, 0);
        valid(0, 0, 255);
        // The intervening cardinal faces are revoked or unknown.
        assertEquals(0, at(-1, -1).meanY());
    }

    private void setDetail(int x, int z, int targetWord, int oldWord, float center) {
        short[] layers = new short[8];
        for (int c = 0; c < 3; c++) {
            layers[c] = Float.floatToFloat16(.25f * center);
            layers[4 + c] = Float.floatToFloat16(.125f * center);
        }
        layers[3] = Float.floatToFloat16(targetWord);
        layers[7] = Float.floatToFloat16(oldWord);
        int cell = ((SIZE - 1) * SIZE + Math.floorMod(z, SIZE)) * SIZE + Math.floorMod(x, SIZE);
        plane.detailPatch(cell * 6 + 1, layers);
    }

    @Test void nearestSubcellAreaMeanUsesEachRetainedSunAndNeverChangesCenterOrBounce() {
        var suns = new VoxelTransport.Sun[SunDetail.KEYS];
        suns[0] = new VoxelTransport.Sun(0, 1, 0, 1, 1, 1, 1);
        suns[1] = new VoxelTransport.Sun(0, 1, 0, 1, 2, 2, 2);
        plane.detailSuns(suns);
        suns[0] = new VoxelTransport.Sun(0, 1, 0, 1, 100, 100, 100);
        upload(-1, -1, 3, 3, 3, 1, 1);
        valid(-1, -1, 255);
        var baseline = at(-1, -1);
        setDetail(-1, -1, SunDetail.word(438, 0), SunDetail.word(292, 1), 3);
        var settled = at(-1, -1);
        assertEquals(3 - 1f / 3, settled.targetMeanY(), 1e-6);
        assertEquals(settled.targetMeanY(), settled.localMeanY(), 1e-6);
        assertEquals(baseline.centerY(), settled.centerY());
        assertEquals(baseline.red(), settled.red());
        assertEquals(baseline.bounce1Y(), settled.bounce1Y());
        assertEquals(baseline.bounce2Y(), settled.bounce2Y());
        valid(-1, -1, 129);
        var blended = at(-1, -1);
        float w = blended.transitionWeight();
        assertEquals(3 + (1 - w) * 2f / 3 - w / 3, blended.localMeanY(), 1e-6);
        assertEquals(3f, blended.localCenterY());
        valid(-1, -1, 1);
        assertEquals(State.revoked, at(-1, -1).state());
        assertEquals(0, at(-1, -1).meanY());
        valid(-1, -1, 0);
        assertEquals(State.pending, at(-1, -1).state());
        assertTrue(Float.isNaN(at(-1, -1).meanY()));
        upload(-1, -1, 0, 3, 3, 1);
        setDetail(-1, -1, SunDetail.word(438, 0), SunDetail.word(292, 1), 3);
        valid(-1, -1, 255);
        assertEquals(State.absent, at(-1, -1).state());
    }

    @Test void physicalMaskRetirementPatchesPreserveTraceBounceAndDropOnlyTheCorrection() {
        var suns = new VoxelTransport.Sun[SunDetail.KEYS];
        suns[0] = new VoxelTransport.Sun(0, 1, 0, 1, 1, 1, 1);
        plane.detailSuns(suns);
        upload(-1, -1, 1, 2, 2, 1);
        valid(-1, -1, 255);
        setDetail(-1, -1, SunDetail.word(292, 0), 0, 2);
        var before = at(-1, -1);
        assertEquals(2 + 1f / 3, before.meanY(), 1e-6);
        setDetail(-1, -1, 0, 0, 2);
        var after = at(-1, -1);
        assertEquals(2f, after.meanY());
        assertEquals(before.centerY(), after.centerY());
        assertEquals(before.bounce1Y(), after.bounce1Y());
        assertEquals(before.bounce2Y(), after.bounce2Y());
        assertEquals(0, plane.detailWord(-1, -1, false));
    }


    @Test void subtractiveDetailFloorsRgbPerEndpointBeforeAveragingOrBlending() {
        for (boolean colored : new boolean[]{false, true}) {
            var suns = new VoxelTransport.Sun[SunDetail.KEYS];
            suns[0] = new VoxelTransport.Sun(0, 1, 0, 1, 1, colored ? .5f : 1, colored ? .25f : 1);
            suns[1] = new VoxelTransport.Sun(0, 1, 0, 1, colored ? .25f : 1, 1, colored ? .5f : 1);
            plane.detailSuns(suns);
            upload(-1, -1, 3, .5f, .5f, 1);
            valid(-1, -1, 255);
            var baseline = at(-1, -1);
            setDetail(-1, -1, SunDetail.word(16, 0), SunDetail.word(16, 1), .5f);
            // Only the center is lit. In the colored case the eight dark cells retain
            // blue from the target and red from the previous endpoint after RGB flooring.
            float targetMean = (.5f + 8 * (colored ? .25f * .0722f : 0)) / 9;
            float priorMean = (.5f + 8 * (colored ? .25f * .2126f : 0)) / 9;
            for (int code : new int[]{2, 129, 255}) {
                valid(-1, -1, code);
                var shown = at(-1, -1);
                float w = shown.transitionWeight();
                assertEquals(targetMean, shown.targetMeanY(), 1e-6);
                assertEquals((1 - w) * priorMean + w * targetMean, shown.localMeanY(), 1e-6);
                assertEquals(baseline.centerY(), shown.centerY());
                assertEquals(baseline.red(), shown.red());
                assertEquals(baseline.bounce1Y(), shown.bounce1Y());
                assertEquals(baseline.bounce2Y(), shown.bounce2Y());
            }
        }
    }

    @Test void interruptedHistoryKeepsNearerMaskWithoutSubtractingMoreThanItsBlendedCenter() {
        for (boolean initiallyLit : new boolean[]{false, true}) {
            var bounds = new Domain(0, 0, 0, SIZE);
            var publication = new GiPublication(SIZE);
            var history = new GiDisplayHistory(SIZE, SCRIPT_FADE);
            var trace = new GiTracePlane(SIZE, 0);
            publication.domain(bounds);
            history.frame(0);
            var sun = new VoxelTransport.Sun(0, 1, 0, 1, 1, 1, 1);
            int key = history.sunKey(sun, publication, (face, layers) -> fail("unexpected retirement"));
            int word = SunDetail.word(16, key);
            var suns = new VoxelTransport.Sun[SunDetail.KEYS];
            suns[key] = sun;
            trace.detailSuns(suns);
            class Replay {
                long now;
                void mask() {
                    var submitted = ByteBuffer.allocate(SIZE * SIZE * SIZE);
                    if (publication.writeMask(submitted, history)) trace.mask(submitted);
                }
                void advance(int frames) {
                    for (int i = 0; i < frames; i++) {
                        now += 100_000_000L;
                        history.frame(now);
                        mask();
                    }
                }
                void submit(float center, boolean lit) {
                    int faceWords = 4 * DiffuseField.LAYERS;
                    var values = new short[SIZE * 6 * faceWords];
                    int face = 7 * faceWords; // x=1, upward face
                    for (int c = 0; c < 3; c++) values[face + c] = Float.floatToFloat16(center);
                    values[face + 3] = Float.floatToFloat16(lit ? 3 : 1);
                    values[face + 11] = Float.floatToFloat16(lit ? word : 0);
                    var band = new DiffuseField.Band(0, 1, 6, values);
                    publication.publish(publication.solve(true), 0, 1, 6, now, band::lit,
                        (offset, x, row, width) -> {
                            var staging = ShortBuffer.allocate(width * 6 * WORDS);
                            history.pack(band, offset, row * SIZE + x, width, publication, staging);
                            staging.flip();
                            trace.radiance(trace.capture(staging, row, width), x, row);
                        });
                    mask();
                }
                GiTracePlane.Sample sample() {
                    return trace.sample(bounds, 1, 1, 1, 1, 1, history.shaderPhase());
                }
            }
            var replay = new Replay();
            replay.submit(initiallyLit ? 1 : 0, initiallyLit);
            replay.advance(20);
            replay.submit(initiallyLit ? 0 : 1, !initiallyLit);
            replay.advance(initiallyLit ? 8 : 12); // retain the lit mask on either side of halfway
            float before = replay.sample().localCenterY();
            assertTrue(before > .5f && before < 1);
            replay.submit(1.25f, true);
            var interrupted = replay.sample();
            assertEquals(word, trace.detailWord(1, 1, true), "the nearer binary endpoint is unchanged");
            assertEquals(0, interrupted.transitionWeight());
            assertEquals(before, interrupted.localCenterY(), .001f, "baseline center history is unchanged");
            assertEquals(interrupted.localCenterY() / 9, interrupted.localMeanY(), 1e-6,
                "eight dark subcells are black, while the reconstructed center stays lit");
            assertEquals(.25f + 1f / 9, interrupted.targetMeanY(), 1e-6);
        }
    }


    @Test void currentAndPreviousLookupsUseCapturedRegionsAcrossLiveCameraAndDomainMovement() {
        var suns = new VoxelTransport.Sun[SunDetail.KEYS];
        suns[0] = new VoxelTransport.Sun(0, 1, 0, 1, 1, 1, 1);
        suns[1] = new VoxelTransport.Sun(0, 1, 0, 1, 2, 2, 2);
        var regions = new SunDetail.Region[SunDetail.KEYS];
        regions[0] = new SunDetail.Region(-1, -1, 7, 8);
        regions[1] = new SunDetail.Region(-1, -1, 5, 8);
        plane.detailSuns(suns);
        plane.detailRegions(regions);
        regions[0] = null; // queued trace snapshots own the array
        upload(-1, -1, 1, 2, 2, 1);
        setDetail(-1, -1, SunDetail.word(292, 0), SunDetail.word(292, 1), 2);
        assertEquals(.25f, plane.detailFade(-1, -1, false), 1e-6);
        assertEquals(1, plane.detailFade(-1, -1, true), 1e-6);
        double targetArea = (1 - Math.log(2)) / 2;
        assertEquals(targetArea, plane.detailMeanDifference(-1, -1, false), .0015);
        assertEquals(1f / 3, plane.detailMeanDifference(-1, -1, true), 1e-6);
        for (int code : new int[]{2, 129, 255}) {
            valid(-1, -1, code);
            var shown = at(-1, -1);
            float w = shown.transitionWeight();
            assertEquals(2 + targetArea, shown.targetMeanY(), .0015);
            assertEquals(2 + (1 - w) * 2f / 3 + w * targetArea, shown.localMeanY(), .0015);
            assertEquals(2, shown.localCenterY());
            var moved = plane.sample(domain, -1, -1, -.5, 0, 1.5, PHASE);
            assertEquals(shown.localMeanY(), moved.localMeanY(), "a live camera move cannot move old detail");
            var recentered = plane.sample(new Domain(-1, -2, -1, SIZE), -1, -1, -.5, 0, 1.5, PHASE);
            assertEquals(shown.localMeanY(), recentered.localMeanY(), "domain coordinates do not define the Region");
        }
    }

    @Test void boundaryMeanIntegratesMovedBinaryEdgesRatherThanScalingAnOldMask() {
        var suns = new VoxelTransport.Sun[SunDetail.KEYS];
        suns[0] = new VoxelTransport.Sun(0, 1, 0, 1, 1, 1, 1);
        var regions = new SunDetail.Region[SunDetail.KEYS];
        regions[0] = new SunDetail.Region(7, -1, -1, 8);
        plane.detailSuns(suns);
        plane.detailRegions(regions);
        upload(-1, -1, 1, 2, 2, 1);
        valid(-1, -1, 255);
        for (int bits : new int[]{73, 292}) {
            setDetail(-1, -1, SunDetail.word(bits, 0), 0, 2);
            double expected = bits == 73 ? 0 : (5 - Math.sqrt(17)) / 4;
            assertEquals(.25f, plane.detailFade(-1, -1, false), 1e-6);
            assertEquals(expected, plane.detailMeanDifference(-1, -1, false), .0015);
            assertEquals(2 + expected, at(-1, -1).meanY(), .0015);
        }
    }

    @Test void boundaryLookupCapsEachEndpointBeforeTemporalBlend() {
        for (boolean colored : new boolean[]{false, true}) {
            var suns = new VoxelTransport.Sun[SunDetail.KEYS];
            suns[0] = new VoxelTransport.Sun(0, 1, 0, 1, 1, colored ? .5f : 1, colored ? .25f : 1);
            suns[1] = new VoxelTransport.Sun(0, 1, 0, 1, colored ? .125f : 1, 1, colored ? .5f : 1);
            var regions = new SunDetail.Region[SunDetail.KEYS];
            regions[0] = new SunDetail.Region(-1, 7, -1, 8);
            regions[1] = new SunDetail.Region(-1, 5, -1, 8);
            plane.detailSuns(suns);
            plane.detailRegions(regions);
            upload(-1, -1, 3, .5f, .25f, 1);
            setDetail(-1, -1, SunDetail.word(16, 0), SunDetail.word(16, 1), .5f);
            assertEquals(.5f, plane.detailFade(-1, -1, false), 1e-6);
            assertEquals(1, plane.detailFade(-1, -1, true));
            // The target's center footprint expands to one quarter of the face.
            // Outside it the full beam is subtracted, capped separately in RGB.
            float after = .125f + (colored ? .75f * .25f * .0722f : 0);
            float before = (.25f + (colored ? 8 * .125f * .2126f : 0)) / 9;
            for (int code : new int[]{2, 129, 255}) {
                valid(-1, -1, code);
                var shown = at(-1, -1);
                float weight = shown.transitionWeight();
                assertEquals(after, shown.targetMeanY(), 1e-6);
                assertEquals((1 - weight) * before + weight * after, shown.localMeanY(), 1e-6);
                assertEquals((1 - weight) * .25f + weight * .5f, shown.localCenterY(), 1e-6);
            }
        }
    }

    @Test void cachedLookupAreasFollowRegionReplacementAndWorldCoordinateAliases() {
        var regions = new SunDetail.Region[SunDetail.KEYS];
        regions[0] = new SunDetail.Region(7, -1, -1, 8);
        plane.detailRegions(regions);
        upload(-1, -1, 1, 2, 2, 1);
        setDetail(-1, -1, SunDetail.word(292, 0), 0, 2);
        double strip = (5 - Math.sqrt(17)) / 4;
        assertEquals(strip, plane.detailMeanDifference(-1, -1, false), .0015);
        assertEquals(1f / 3, plane.detailMeanDifference(-1 + SIZE, -1, false));
        assertEquals(strip, plane.detailMeanDifference(-1, -1, false), .0015);
        // A mask changes under the same Region without changing its lookup areas.
        setDetail(-1, -1, SunDetail.word(73, 0), 0, 2);
        assertEquals(0, plane.detailMeanDifference(-1, -1, false));
        regions[0] = new SunDetail.Region(5, -1, -1, 8);
        plane.detailRegions(regions);
        assertEquals(1f / 3, plane.detailMeanDifference(-1, -1, false));
        regions[0] = new SunDetail.Region(20, -1, -1, 8);
        plane.detailRegions(regions);
        assertEquals(0, plane.detailMeanDifference(-1, -1, false));
        regions[0] = null;
        plane.detailRegions(regions);
        assertEquals(1f / 3, plane.detailMeanDifference(-1, -1, false));
    }

}
