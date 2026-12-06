package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions;
import io.github.lkjsxc.sunsunlantern.core.GiCaptureDelta;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** Immutable references to staged client captures. The worker never reads Minecraft state. */
final class GiScene implements VoxelTransport.Scene {
    private static final int WIDTH = 6, HEIGHT = 6;
    private static final List<List<Emitter>> EMPTY_NEARBY = Collections.nCopies(WIDTH * WIDTH * HEIGHT, List.of());
    private final int x, y, z;
    private final ShadowVolume.TransportSection[] sections;
    // Only the render thread writes this scratch capture; published scenes own
    // immutable arrays. An unchanged capture needs no new scene or array.
    private static final ShadowVolume.TransportSection[] STAGING = new ShadowVolume.TransportSection[WIDTH * WIDTH * HEIGHT];
    private final List<List<Emitter>> nearby;
    private final List<HeldLight> held;

    private GiScene(int x, int y, int z, ShadowVolume.TransportSection[] sections,
                    List<HeldLight> held, List<List<Emitter>> nearby) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.sections = sections;
        this.held = held;
        this.nearby = nearby;
    }

    static GiScene capture(ShadowVolume volume, int x, int y, int z, GiScene prior, List<HeldLight> held) {
        for (int dz = 0; dz < WIDTH; dz++) {
            for (int dx = 0; dx < WIDTH; dx++) {
                volume.copyTransportColumn(x + dx, y, z + dz, HEIGHT, STAGING, dx + WIDTH * dz, WIDTH * WIDTH);
            }
        }
        GiScene capture = prior != null && x == prior.x && y == prior.y && z == prior.z
            && Arrays.equals(STAGING, prior.sections) ? prior : new GiScene(x, y, z, STAGING.clone(), List.of(), null);
        if (!held.isEmpty()) {
            HeldLight first = validHeld(capture, held.getFirst()) ? held.getFirst() : null;
            HeldLight second = held.size() == 2 && validHeld(capture, held.get(1)) ? held.get(1) : null;
            if (first == null) held = second == null ? List.of() : List.of(second);
            else if (held.size() == 2 && second == null) held = List.of(first);
        }
        return capture.held.equals(held) ? capture
            : new GiScene(x, y, z, capture.sections, held, capture.nearby);
    }

    static void clearCapture() { Arrays.fill(STAGING, null); }

    private static boolean validHeld(GiScene scene, HeldLight light) {
        return scene.cell((int) Math.floor(light.x()), (int) Math.floor(light.y()), (int) Math.floor(light.z())) == VoxelTransport.AIR;
    }

    private boolean hasPlacedEmitters() {
        for (var section : sections) {
            if (section != null && !section.sources().isEmpty()) return true;
        }
        return false;
    }

    private List<List<Emitter>> buildNearby() {
        if (!hasPlacedEmitters()) return EMPTY_NEARBY;
        var lists = new ArrayList<List<Emitter>>(sections.length);
        for (int i = 0; i < sections.length; i++) {
            int sx = x + i % WIDTH, sy = y + i / (WIDTH * WIDTH), sz = z + i / WIDTH % WIDTH;
            var emitters = new ArrayList<Emitter>();
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        var section = section(sx + dx, sy + dy, sz + dz);
                        if (section != null) {
                            for (var source : section.sources()) add(emitters, source);
                        }
                    }
                }
            }
            lists.add(List.copyOf(emitters));
        }
        return List.copyOf(lists);
    }

    GiScene prepare(GiScene prior) {
        if (nearby != null) return this;
        return new GiScene(x, y, z, sections, held,
            sameCapture(prior) && prior.nearby != null ? prior.nearby : buildNearby());
    }

    boolean sameCapture(GiScene other) {
        return other != null && x == other.x && y == other.y && z == other.z
            && Arrays.equals(sections, other.sections);
    }

    boolean changedKnownGeometry(GiScene other) {
        if (other == null) return false;
        for (int i = 0; i < sections.length; i++) {
            var a = sections[i];
            if (a == null) continue;
            int sy = y + i / (WIDTH * WIDTH);
            var b = other.section(x + i % WIDTH, sy, z + i / WIDTH % WIDTH);
            if (b != null && (a.cells() != b.cells() && !Arrays.equals(a.cells(), b.cells())
                || skyVisibilityChanged(a.tops(), b.tops(), sy))) return true;
        }
        return false;
    }

    private static boolean skyVisibilityChanged(int[] a, int[] b, int sectionY) {
        if (a == b) return false;
        int floor = (sectionY << 4) - 1;
        int ceiling = floor + 16;
        for (int i = 0; i < a.length; i++) {
            if (Math.clamp(a[i], floor, ceiling) != Math.clamp(b[i], floor, ceiling)) return true;
        }
        return false;
    }

    enum SourceChange { NONE, UPDATED, ADDED, REMOVED }

    SourceChange sourceChangeSince(GiScene prior) {
        if (prior == null) return SourceChange.NONE;
        if (held.size() < prior.held.size() || hasPlacedSourceAbsentFrom(prior, this)) return SourceChange.REMOVED;
        if (held.size() > prior.held.size() || hasPlacedSourceAbsentFrom(this, prior)) return SourceChange.ADDED;
        return !held.equals(prior.held) || hasChangedSourcesIn(prior) || prior.hasChangedSourcesIn(this)
            ? SourceChange.UPDATED : SourceChange.NONE;
    }

    private static boolean hasPlacedSourceAbsentFrom(GiScene first, GiScene second) {
        for (int i = 0; i < first.sections.length; i++) {
            var known = first.sections[i];
            if (known == null || known.sources().isEmpty()) continue;
            var other = second.section(first.x + i % WIDTH, first.y + i / (WIDTH * WIDTH), first.z + i / WIDTH % WIDTH);
            // A capture boundary can hide a source without a block-level edit.
            if (other != null && other != known && !other.sources().containsAll(known.sources())) return true;
        }
        return false;
    }

    private boolean hasChangedSourcesIn(GiScene other) {
        for (int i = 0; i < sections.length; i++) {
            var a = sections[i];
            if (a == null || a.sources().isEmpty()) continue;
            var b = other.section(x + i % WIDTH, y + i / (WIDTH * WIDTH), z + i / WIDTH % WIDTH);
            if (b == null || !a.sources().equals(b.sources())) return true;
        }
        return false;
    }

    private void add(List<Emitter> lights, Source s) {
        double px = s.x() + s.offsetX() / 256.0;
        double py = s.y() + s.offsetY() / 256.0;
        double pz = s.z() + s.offsetZ() / 256.0;
        float power = 2.2f * s.emission() / 15.0f;
        float red = power * VoxelTransport.emitterTint(s.palette(), 0);
        float green = power * VoxelTransport.emitterTint(s.palette(), 1);
        float blue = power * VoxelTransport.emitterTint(s.palette(), 2);
        if (!s.solid()) {
            lights.add(new Emitter(px, py, pz, red, green, blue));
            return;
        }
        for (int face = 0; face < 6; face++) {
            int dx = VoxelTransport.DX[face], dy = VoxelTransport.DY[face], dz = VoxelTransport.DZ[face];
            if (cell(s.x() + dx, s.y() + dy, s.z() + dz) == VoxelTransport.AIR) {
                lights.add(new Emitter(px + dx * 0.51, py + dy * 0.51, pz + dz * 0.51, red / 6, green / 6, blue / 6));
            }
        }
    }

    /** Compare the union of capture coordinates, not relative array indices. */
    DirtyRegions dirtySince(GiScene prior) {
        if (prior == null) return DirtyRegions.all();
        var dirty = DirtyRegions.empty();
        compareCapture(prior, dirty);
        if (x != prior.x || y != prior.y || z != prior.z) {
            prior.compareCapture(this, dirty);
        }
        return dirty;
    }

    private void compareCapture(GiScene other, DirtyRegions dirty) {
        for (int i = 0; i < sections.length; i++) {
            int sx = x + i % WIDTH, sy = y + i / (WIDTH * WIDTH), sz = z + i / WIDTH % WIDTH;
            var a = sections[i];
            var b = other.section(sx, sy, sz);
            if (a == b) continue;
            GiCaptureDelta.add(dirty, sx, sy, sz, b == null ? null : b.cells(), b == null ? null : b.tops(),
                a == null ? null : a.cells(), a == null ? null : a.tops());
        }
    }

    record CapturedHeight(int min, int max) {
        CapturedHeight union(CapturedHeight other) {
            return new CapturedHeight(Math.min(min, other.min), Math.max(max, other.max));
        }
    }

    void rememberColumns(Map<Long, CapturedHeight> columns) {
        for (int i = 0; i < sections.length; i++) {
            if (sections[i] == null) continue;
            int sy = y + i / (WIDTH * WIDTH);
            columns.merge(columnKey(x + i % WIDTH, z + i / WIDTH % WIDTH), new CapturedHeight(sy, sy),
                CapturedHeight::union);
        }
    }

    static long columnKey(int x, int z) {
        return (long) x << 32 | Integer.toUnsignedLong(z);
    }

    @Override
    public List<HeldLight> heldLights() { return held; }

    private int index(int sx, int sy, int sz) {
        int dx = sx - x, dy = sy - y, dz = sz - z;
        return dx < 0 || dy < 0 || dz < 0 || dx >= WIDTH || dy >= HEIGHT || dz >= WIDTH
            ? -1 : dx + WIDTH * (dz + WIDTH * dy);
    }

    private ShadowVolume.TransportSection section(int x, int y, int z) {
        int i = index(x, y, z);
        return i < 0 ? null : sections[i];
    }

    @Override
    public int cell(int x, int y, int z) {
        var section = section(x >> 4, y >> 4, z >> 4);
        return section == null ? VoxelTransport.UNKNOWN : section.cells()[(x & 15) + 16 * ((z & 15) + 16 * (y & 15))];
    }

    @Override
    public boolean openSky(int x, int y, int z) {
        var section = section(x >> 4, y >> 4, z >> 4);
        return section != null && y > section.tops()[(x & 15) + 16 * (z & 15)];
    }

    @Override
    public int emission(int x, int y, int z) {
        var section = section(x >> 4, y >> 4, z >> 4);
        if (section != null) {
            for (var source : section.sources()) {
                if (source.x() == x && source.y() == y && source.z() == z) {
                    return source.emission() | (source.palette() << 4);
                }
            }
        }
        return 0;
    }

    @Override
    public List<Emitter> emitters(int x, int y, int z) {
        int i = index(x >> 4, y >> 4, z >> 4);
        return i < 0 ? List.of() : nearby.get(i);
    }
}
