package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

final class GiFrameBridgeTest {
    @Test void commonPrimaryPackingIsExactForNearAndFarAtEveryPhase() {
        var state = new CelestialState();
        var near = ByteBuffer.allocate(CelestialUniforms.PRIMARY_BYTES).order(ByteOrder.nativeOrder());
        var far = ByteBuffer.allocate(CelestialUniforms.ATMOSPHERE_BYTES).order(ByteOrder.nativeOrder());
        for (int day = 0; day < 8; day++) {
            for (int time : new int[]{0, 6000, 11160, 12000, 18000, 23999}) {
                for (float weather : new float[]{0, 0.5f, 1}) {
                    CelestialModel.evaluate(day * 24000L + time, 0.75, weather, weather, state);
                    near.clear();
                    far.clear();
                    CelestialUniforms.primary(near, state, 1);
                    CelestialUniforms.atmosphere(far, state, 1, 0.75f);
                    assertEquals(CelestialUniforms.PRIMARY_BYTES, near.position());
                    assertEquals(CelestialUniforms.ATMOSPHERE_BYTES, far.position());
                    for (int i = 0; i < near.capacity(); i++) assertEquals(near.get(i), far.get(i));
                    assertEquals((float) state.primaryX(), near.getFloat(0));
                    assertEquals((float) state.primaryY(), near.getFloat(4));
                    assertEquals((float) state.primaryZ(), near.getFloat(8));
                    assertEquals(state.primaryPower(), near.getFloat(12));
                    assertEquals(state.primaryRed(), near.getFloat(16));
                    assertEquals(state.skyPower(), near.getFloat(44));
                    assertEquals((float) state.sunZ(), far.getFloat(56));
                    assertEquals((float) state.moonZ(), far.getFloat(72));
                    assertEquals(1, far.getFloat(92));
                    assertEquals(0.75f, far.getFloat(108));
                    assertEquals((float) state.illuminatedFraction(), far.getFloat(124));
                    assertEquals(state.phaseIndex(), far.getFloat(140));
                }
            }
        }
    }

    @Test void capturedSourceOnlyDeltaDoesNotInvalidateHemisphereLinks() {
        var priorCells = new int[]{1, 2, 3};
        var priorTops = new int[]{4, 5};
        var dirty = DirtyRegions.empty();
        GiCaptureDelta.add(dirty, 2, -1, 3, priorCells, priorTops, priorCells.clone(), priorTops.clone());
        assertTrue(dirty.isEmpty());
        for (var quality : DiffuseField.Quality.values()) {
            var scene = new VoxelTransportPacing.Rooms();
            var key = new CelestialGiKey();
            key.update(CelestialModel.evaluate(6000, 0, 0, 0));
            var field = new DiffuseField(scene, VoxelTransportPacing.START, key.transport(), quality);
            while (!field.complete()) field.advance(Long.MAX_VALUE);
            long links = field.visibilityRebuilds(), rays = field.visibilityRays();
            key.update(CelestialModel.evaluate(18000, 0, 0.5f, 0.2f));
            field.recenter(scene, VoxelTransportPacing.START, key.transport(), dirty);
            while (!field.complete()) field.advance(Long.MAX_VALUE);
            assertEquals(links, field.visibilityRebuilds());
            assertEquals(rays, field.visibilityRays());
        }
        GiCaptureDelta.add(dirty, 2, -1, 3, priorCells, priorTops, new int[]{1, 0, 3}, priorTops);
        assertTrue(dirty.sections().contains(new DirtyRegions.Section(2, -1, 3)));
        GiCaptureDelta.add(dirty, 2, -1, 3, priorCells, priorTops, priorCells, new int[]{5, 6});
        assertTrue(dirty.columns().contains(new DirtyRegions.Column(2, 3)));
        assertTrue(dirty.sections().isEmpty());
        GiCaptureDelta.add(dirty, 0, 1, 2, priorCells, priorTops, null, null);
        assertTrue(dirty.columns().contains(new DirtyRegions.Column(0, 2)));
    }

    @Test void currentGenerationAndWorldIdentityFenceAllPublications() {
        Object a = new Object(), b = new Object();
        assertTrue(GiFramePolicy.accepts(a, 7, a, 7));
        assertFalse(GiFramePolicy.accepts(a, 8, a, 7));
        assertFalse(GiFramePolicy.accepts(b, 7, a, 7));
        assertFalse(GiFramePolicy.accepts(null, 7, null, 7));
        assertTrue(GiFramePolicy.invalidate(true, false, false, false));
        assertTrue(GiFramePolicy.invalidate(false, true, false, true));
        assertFalse(GiFramePolicy.invalidate(false, false, false, true));
        assertTrue(GiFramePolicy.invalidate(false, false, true, true));
        assertFalse(GiFramePolicy.invalidate(false, false, true, false));
    }
}
