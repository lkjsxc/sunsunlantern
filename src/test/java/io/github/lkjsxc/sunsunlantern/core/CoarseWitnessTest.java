package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.*;
import static io.github.lkjsxc.sunsunlantern.core.VoxelTransport.*;
import io.github.lkjsxc.sunsunlantern.core.CoarseWitness.Light;
import io.github.lkjsxc.sunsunlantern.core.CoarseWitness.Point;
import io.github.lkjsxc.sunsunlantern.core.CoarseWitness.State;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.*;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CoarseWitnessTest {
    private static final Point FLOOR = new Point(0, 0, 0, 1);
    private static final CoarseField.Bounds BOUNDS = new CoarseField.Bounds(-2, 0, -2, 4, 3, 4);
    private static final Scene FLOOR_SCENE = new Scene() {
        @Override public int cell(int x, int y, int z) { return y == 0 ? DIFFUSE | 0xffffff : AIR; }
        @Override public boolean openSky(int x, int y, int z) { return y > 0; }
        @Override public List<Emitter> emitters(int x, int y, int z) { return List.of(); }
    };

    private static CoarseField.Snapshot solve(Scene scene, Sun sun) {
        var field = new CoarseField(scene, BOUNDS, sun, DiffuseField.Quality.FAST);
        while (!field.complete()) field.advance(Long.MAX_VALUE);
        return field.snapshot();
    }

    private static float[] rgb(Spectrum v) { return new float[]{v.r(), v.g(), v.b()}; }
    private static CoarseAtlas atlas(CoarseField.Snapshot snapshot) {
        var faces = new ArrayList<CoarseAtlas.Face>();
        for (var group : snapshot.samples()) for (var member : group.members()) {
            faces.add(new CoarseAtlas.Face(member.x(), member.y(), member.z(), member.normal(),
                rgb(member.primary()), rgb(group.firstBounce()), rgb(group.higherBounce()),
                group.skyClass(), member.sunlit(), member.emission(), false));
        }
        return new CoarseAtlas(faces);
    }

    private static Light floor(CoarseField.Snapshot snapshot) {
        return new CoarseWitness.Selection(List.of(FLOOR)).capture(snapshot, atlas(snapshot)).getFirst();
    }

    @Test void separatesExactRetainedSunSkyAndPointSourceBeforeHalfFloatEncoding() {
        var scene = new Scene() {
            @Override public int cell(int x, int y, int z) { return FLOOR_SCENE.cell(x, y, z); }
            @Override public boolean openSky(int x, int y, int z) { return FLOOR_SCENE.openSky(x, y, z); }
            @Override public List<Emitter> emitters(int x, int y, int z) {
                return List.of(new Emitter(1.5, 2.5, .5, .9f, .1f, .05f));
            }
        };
        var sun = new Sun(0, 1, 0, .7f, 1, .8f, .3f, .2f, .5f, .7f, 1);
        var snapshot = solve(scene, sun);
        var sample = floor(snapshot);
        assertNotNull(sample);
        assertEquals(.7f, sample.sun().r());
        assertEquals(.7f * .8f, sample.sun().g());
        assertEquals(.2f * .5f, sample.sky().r());
        assertEquals(1, sample.skyVisibility());
        assertTrue(sample.emitter().r() > 0);
        assertEquals(9, sample.emitter().r() / sample.emitter().g(), 1e-4);
        var expected = new float[3];
        VoxelTransport.direct(scene, sun, new Ray(), .5, 1.0001, .5, 1, 1, expected, 0);
        assertEquals(expected[0], sample.sun().r() + sample.sky().r() + sample.emitter().r(), 1e-15);
        assertEquals(expected[1], sample.sun().g() + sample.sky().g() + sample.emitter().g(), 1e-15);
        assertEquals(Float.float16ToFloat(Float.floatToFloat16((float) sample.incident().r())), sample.gpuIncident().r());
        assertNotEquals(sample.incident().r(), sample.gpuIncident().r());
    }

    @Test void solvedBlackWinsOverAnOldLitEndpointAndNeverBecomesMissing() {
        var black = floor(solve(FLOOR_SCENE, new Sun(0, 1, 0, 0)));
        var lit = floor(solve(FLOOR_SCENE, new Sun(0, 1, 0, 1)));
        assertNotNull(black);
        assertFalse(black.positive());
        var value = CoarseWitness.displayed(black, lit, true, 1);
        assertEquals(State.SOLVED, value.state());
        assertSame(black, value.light());
        assertEquals(0, value.light().gpuIncident().r());
        assertEquals(State.RETAINED, CoarseWitness.displayed(null, black, false, .5f).state());
        assertSame(black, CoarseWitness.displayed(null, black, false, .5f).light());
    }

    @Test void unknownFallbackAndKnownPendingKeepTheirComponentCellsUnavailable() {
        var unknown = CoarseWitness.displayed(null, null, false, 1);
        var pending = CoarseWitness.displayed(null, null, true, 1);
        assertEquals(State.UNKNOWN, unknown.state());
        assertEquals(State.PENDING, pending.state());
        assertNull(unknown.light());
        assertNull(pending.light());
        assertThrows(IllegalArgumentException.class, () -> CoarseWitness.displayed(null, null, false, Float.NaN));
    }

    @Test void aTransitionBlendsEachEndpointsOwnSourceDecomposition() {
        var old = floor(solve(FLOOR_SCENE, new Sun(0, 1, 0, 0, 0, 0, 0, .25f, 0, 0, 1)));
        var current = floor(solve(FLOOR_SCENE, new Sun(0, 1, 0, 1, 1, 0, 0, 0, 0, 0, 0)));
        var value = CoarseWitness.displayed(current, old, true, .25f);
        assertEquals(State.BLENDING, value.state());
        assertEquals(.25, value.light().sun().r());
        assertEquals(.1875, value.light().sky().b());
        assertEquals(0, value.light().sun().b());
        assertEquals(0, value.light().sky().r());
        assertEquals(.25, value.light().gpuIncident().r());
        assertEquals(.1875, value.light().gpuIncident().b());
        assertEquals(.25, old.sky().b(), "selection is independent of a subsequent endpoint");
    }

    @Test void sparseSelectionSeparatesNormalsNegativeCellsAndMissingFaces() {
        var point = new Point(-1, 0, -1, 1);
        var snapshot = solve(FLOOR_SCENE, new Sun(0, 1, 0, 1));
        var selected = new CoarseWitness.Selection(List.of(point, new Point(-1, 0, -1, 0),
            new Point(-1, 0, -1, 4), new Point(20, 0, 20, 1)));
        var values = selected.capture(snapshot, atlas(snapshot));
        assertTrue(values.get(0).sun().r() > 0);
        assertEquals(0, values.get(1).sun().r());
        assertNull(values.get(2), "an interior west face is not exposed");
        assertNull(values.get(3), "out-of-publication is unavailable");
        assertThrows(UnsupportedOperationException.class, () -> values.set(0, null));
        assertEquals(.5, point.distance(-.5, 1.5, -.5));
        assertThrows(IllegalArgumentException.class, () -> new Point(0, 0, 0, 6));
    }
}
