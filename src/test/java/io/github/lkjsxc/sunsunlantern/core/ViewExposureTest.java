package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

final class ViewExposureTest {
    @Test void daylightPreservesBrighterAdaptedTerrainAndHoldsWithoutPublishedSamples() {
        Object world = new Object();
        var view = new ViewExposure();
        view.begin(world, true, 1, 0, 0, 0, 1);
        view.freeze(true);
        view.begin(world, true, 60_000_000_001L, 0, 0, 0, 1);
        view.meter().addSample(0.4f, 0.4f, 0.4f, true);
        assertEquals(1, view.freeze(true), 1e-6);
        view.begin(world, true, 120_000_000_001L, 0, 0, 0, 0);
        assertEquals(1, view.freeze(true), 1e-6);
        view.begin(world, true, 180_000_000_001L, 0, 0, 0, 0);
        view.meter().addSample(0.4f, 0.4f, 0.4f, true);
        assertEquals(0.45, view.freeze(true), 1e-6);
    }

    @Test void monotonicViewGainFreezesOnceAndResetsOnlyAtDiscontinuities() {
        Object world = new Object();
        ViewExposure view = new ViewExposure();
        view.begin(world, true, 100, 0, 0, 0);
        view.meter().addSample(0, 0, 0, true);
        assertEquals(1, view.freeze(true));
        view.begin(world, true, 1_000_000_100L, 8, 0, 0);
        view.meter().addSample(0, 0, 0, true);
        float dark = view.freeze(true);
        assertTrue(dark > 1);
        assertEquals(dark, view.freeze(true));
        view.begin(world, true, 2_000_000_100L, 16, 0, 0);
        assertEquals(dark, view.freeze(true)); // untrusted/invalidated publication
        view.begin(world, false, 3_000_000_100L, 16, 0, 0);
        assertEquals(1, view.freeze(true)); // disabled / underwater
        view.begin(world, true, 4_000_000_100L, 16, 0, 0);
        assertEquals(dark, view.freeze(false)); // inspection holds EV
        view.begin(world, true, 5_000_000_100L, 49, 0, 0);
        assertEquals(1, view.freeze(true));
        view.begin(new Object(), true, 6_000_000_100L, 49, 0, 0);
        assertEquals(1, view.freeze(true));
        view.reset();
        assertEquals(1, view.gain());
    }

    private static final VoxelTransport.Domain DOMAIN = new VoxelTransport.Domain(0, 0, 0, 32);
    private static final class Wall implements VoxelTransport.Scene {
        boolean blocker, unknown;
        public int cell(int x, int y, int z) {
            if (x == 10 && blocker) return VoxelTransport.BLOCKER;
            if (x == 10 && unknown) return VoxelTransport.UNKNOWN;
            return x == 12 || x == 14 ? VoxelTransport.DIFFUSE | 0xffffff : VoxelTransport.AIR;
        }
        public boolean openSky(int x, int y, int z) { return false; }
        public List<VoxelTransport.Emitter> emitters(int x, int y, int z) { return List.of(); }
    }
    private static DiffuseField.Band row(int sweep, boolean coverage, float light) {
        short[] data = new short[32 * 6 * DiffuseField.LAYERS * 4];
        int offset = (12*6+4) * DiffuseField.LAYERS * 4;
        data[offset+7] = Float.floatToFloat16(coverage ? 1 : 0);
        for (int i = 0; i <= 2; i++) data[offset+i] = Float.floatToFloat16(light);
        // The hidden rear wall has high radiance. It must never be selected.
        int rear = (14*6+4) * DiffuseField.LAYERS * 4;
        data[rear+7] = Float.floatToFloat16(1);
        for (int i = 0; i <= 2; i++) data[rear+i] = Float.floatToFloat16(10);
        return new DiffuseField.Band(8, 8, sweep, data);
    }
    private static void select(VisibleFaceMeter meter, Wall wall) {
        meter.beginSelection();
        for (int i=0; i<32; i++) meter.select(wall, DOMAIN, 8.5, 8.5, 8.5, 1, 0, 0);
        meter.endSelection();
    }
    @Test void meterRequiresCurrentAcceptedFinalVisibleFaceAndDeduplicates() {
        var meter = new VisibleFaceMeter();
        var exposure = new CameraExposure();
        var wall = new Wall();
        meter.revoke(7);
        select(meter, wall);
        meter.accept(6, row(4, true, 1), 32, 4);
        meter.accept(7, row(3, true, 1), 32, 4);
        meter.complete(7);
        meter.meter(7, exposure);
        assertEquals(0, exposure.acceptedSamples());
        meter.revoke(8);
        select(meter, wall);
        meter.accept(8, row(4, true, 0), 32, 4);
        meter.meter(8, exposure);
        assertEquals(0, exposure.acceptedSamples());
        meter.complete(8);
        select(meter, wall);
        meter.meter(8, exposure);
        assertEquals(1, exposure.acceptedSamples());
        assertEquals(0, exposure.meanLuminance());
        exposure.beginMetering();
        wall.blocker = true;
        select(meter, wall);
        meter.meter(8, exposure);
        assertEquals(0, exposure.acceptedSamples());
        wall.blocker = false;
        wall.unknown = true;
        select(meter, wall);
        meter.meter(8, exposure);
        assertEquals(0, exposure.acceptedSamples());
        meter.revoke(9);
        wall.unknown = false;
        select(meter, wall);
        meter.accept(9, row(4, false, 1), 32, 4);
        meter.complete(9);
        meter.meter(9, exposure);
        assertEquals(0, exposure.acceptedSamples());
        meter.revoke(10);
        meter.meter(9, exposure);
        assertEquals(0, exposure.acceptedSamples());
    }

    @Test void meterUsesSurfaceColorForTheSelectedTransportFace() {
        var meter = new VisibleFaceMeter((x, y, z, material) -> {
            assertEquals(12, x);
            assertEquals(8, y);
            assertEquals(8, z);
            assertEquals(VoxelTransport.DIFFUSE | 0xffffff, material);
            return 0x808080;
        });
        var exposure = new CameraExposure();
        meter.revoke(1);
        select(meter, new Wall());
        meter.accept(1, row(4, true, 1), 32, 4);
        meter.complete(1);
        meter.meter(1, exposure);
        assertEquals(1, exposure.acceptedSamples());
        assertEquals(ToneMapping.srgbToLinear(128 / 255f), exposure.meanLuminance(), 1e-8);
    }

    @Test void frozenGainUsesSameStd140SlotForNearAndFar() {
        var state = new CelestialState();
        CelestialModel.evaluate(6000, 0, 0, 0, state);
        var near = ByteBuffer.allocate(80).order(ByteOrder.nativeOrder());
        var far = ByteBuffer.allocate(288).order(ByteOrder.nativeOrder());
        for (float gain : new float[]{0.0625f, 1, 16}) {
            near.position(32);
            far.position(144);
            CelestialUniforms.primary(near, state, gain);
            CelestialUniforms.atmosphere(far, state, gain, 1);
            assertEquals(80, near.position());
            assertEquals(288, far.position());
            assertEquals(gain, near.getFloat(60));
            assertEquals(gain, far.getFloat(172));
            for (int i=0; i<48; i++) assertEquals(near.get(32+i), far.get(144+i));
        }
    }
}
