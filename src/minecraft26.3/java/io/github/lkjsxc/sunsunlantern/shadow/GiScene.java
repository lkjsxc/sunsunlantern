package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.BlockLightGrid.Source;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport;
import io.github.lkjsxc.sunsunlantern.core.DirtyRegions;
import io.github.lkjsxc.sunsunlantern.core.GiCaptureDelta;
import io.github.lkjsxc.sunsunlantern.core.UnreadSun;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Sun;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.HeldLight;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Emitter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;

/** Immutable references to staged client captures. The worker never reads Minecraft state. */
final class GiScene implements VoxelTransport.Scene {
    private static final int WIDTH = 6, HEIGHT = 6;
    private static final List<List<Emitter>> EMPTY_NEARBY = Collections.nCopies(WIDTH * WIDTH * HEIGHT, List.of());
    private final int x, y, z;
    private final ShadowVolume.TransportSection[] sections;
    // Only the render thread writes this scratch capture; published scenes own
    // immutable arrays. An unchanged capture needs no new scene or array.
    private static final ShadowVolume.TransportSection[] STAGING = new ShadowVolume.TransportSection[WIDTH * WIDTH * HEIGHT];
    private static final BitSet UNREAD = new BitSet(), NONE = new BitSet();
    private final List<List<Emitter>> nearby;
    private final List<HeldLight> held;
    // Missing sections the volume will still read. The others lie outside it or the world.
    private final BitSet unread;

    private GiScene(int x, int y, int z, ShadowVolume.TransportSection[] sections, BitSet unread,
                    List<HeldLight> held, List<List<Emitter>> nearby) {
        this.x = x;
        this.y = y;
        this.z = z;
        this.sections = sections;
        this.unread = unread;
        this.held = held;
        this.nearby = nearby;
    }

    static GiScene capture(ShadowVolume volume, ClientLevel level, BlockPos camera, int x, int y, int z, GiScene prior,
                           List<HeldLight> held) {
        volume.sealTransportEdits();
        for (int dz = 0; dz < WIDTH; dz++) {
            for (int dx = 0; dx < WIDTH; dx++) {
                volume.copyTransportColumn(x + dx, y, z + dz, HEIGHT, STAGING, dx + WIDTH * dz, WIDTH * WIDTH);
            }
        }
        UNREAD.clear();
        for (int i = 0; i < STAGING.length; i++) {
            if (STAGING[i] == null && ShadowVolume.followsTransport(level, camera,
                x + i % WIDTH, y + i / (WIDTH * WIDTH), z + i / WIDTH % WIDTH)) {
                UNREAD.set(i);
            }
        }
        GiScene capture = prior != null && x == prior.x && y == prior.y && z == prior.z
            && Arrays.equals(STAGING, prior.sections) && UNREAD.equals(prior.unread) ? prior
            : new GiScene(x, y, z, STAGING.clone(), (BitSet) UNREAD.clone(), List.of(), null);
        if (!held.isEmpty()) {
            HeldLight first = validHeld(capture, held.getFirst()) ? held.getFirst() : null;
            HeldLight second = held.size() == 2 && validHeld(capture, held.get(1)) ? held.get(1) : null;
            if (first == null) held = second == null ? List.of() : List.of(second);
            else if (held.size() == 2 && second == null) held = List.of(first);
        }
        return capture.held.equals(held) ? capture
            : new GiScene(x, y, z, capture.sections, capture.unread, held, capture.nearby);
    }

    /** The domain's cells, in y,z,x order, whose Sun ray may enter a section still to be read. */
    BitSet unreadSun(Domain domain, Sun sun) {
        if (unread.isEmpty() || !(sun.power() > 0)) return NONE;
        return UnreadSun.cells(domain, sun.x(), sun.y(), sun.z(), (sx, sy, sz) -> {
            int i = index(sx, sy, sz);
            return i >= 0 && unread.get(i);
        });
    }

    /** Sections still to be read. */
    int unread() { return unread.cardinality(); }

    /** For the timing log: what differs from the capture before. */
    String describeChange(GiScene prior) {
        int nulls = 0, arrived = 0, arrivedUnheld = 0, lost = 0, cellsDiffer = 0, topsDiffer = 0, sameContent = 0;
        for (int i = 0; i < sections.length; i++) {
            var a = sections[i];
            if (a == null) nulls++;
            if (prior == null) continue;
            var b = prior.section(x + i % WIDTH, y + i / (WIDTH * WIDTH), z + i / WIDTH % WIDTH);
            if (a == b) continue;
            if (b == null) {
                int pi = prior.index(x + i % WIDTH, y + i / (WIDTH * WIDTH), z + i / WIDTH % WIDTH);
                if (pi >= 0 && prior.unread.get(pi)) arrived++; else arrivedUnheld++;
            } else if (a == null) lost++;
            else if (!Arrays.equals(a.cells(), b.cells())) cellsDiffer++;
            else if (!Arrays.equals(a.tops(), b.tops())) topsDiffer++;
            else sameContent++;
        }
        return "origin=" + x + "," + y + "," + z + " nulls=" + nulls + " unread=" + unread.cardinality() + " arrived=" + arrived
            + " arrivedUnheld=" + arrivedUnheld + " lost=" + lost + " cells=" + cellsDiffer + " tops=" + topsDiffer + " same=" + sameContent;
    }

    static void clearCapture() { Arrays.fill(STAGING, null); }

    private static boolean validHeld(GiScene scene, HeldLight light) {
        return VoxelTransport.open(scene.cell((int) Math.floor(light.x()), (int) Math.floor(light.y()), (int) Math.floor(light.z())));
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
        return new GiScene(x, y, z, sections, unread, held,
            sameCapture(prior) && prior.nearby != null ? prior.nearby : buildNearby());
    }

    boolean sameCapture(GiScene other) {
        return other != null && x == other.x && y == other.y && z == other.z
            && Arrays.equals(sections, other.sections) && unread.equals(other.unread);
    }

    record Edit(int before, int after, boolean oldHorizon, boolean raised, Source oldSource, Source source) {
        Edit then(Edit next) { return new Edit(before, next.after, oldHorizon, next.raised, oldSource, next.source); }
        boolean height() { return oldHorizon != raised; }
        boolean removedSource() { return oldSource != null && !oldSource.equals(source); }
        boolean geometry() { return before != after || height(); }
    }

    /** Treat streamed or independently changed geometry conservatively. A reported block
     * edit explains only its exact new voxel and its own heightmap column. */
    boolean unexplainedGeometry(GiScene other, Map<BlockPos, Edit> edits, Set<Long> heights) {
        if (other == null) return false;
        for (int i = 0; i < sections.length; i++) {
            var a = sections[i];
            if (a == null) continue;
            int sy = y + i / (WIDTH * WIDTH);
            int sx = x + i % WIDTH, sz = z + i / WIDTH % WIDTH;
            var b = other.section(sx, sy, sz);
            if (b == null || a == b) continue;
            if (a.cells() != b.cells() && !Arrays.equals(a.cells(), b.cells())) {
                if (edits.isEmpty()) return true;
                for (int at = 0; at < a.cells().length; at++) {
                    if (a.cells()[at] == b.cells()[at]) continue;
                    var edit = edits.get(new BlockPos((sx << 4) + (at & 15), (sy << 4) + (at >> 8),
                        (sz << 4) + ((at >> 4) & 15)));
                    if (edit == null || edit.after() != a.cells()[at] || edit.before() != b.cells()[at]) return true;
                }
            }
            if (a.tops() != b.tops()) {
                int floor = (sy << 4) - 1, ceiling = floor + 16;
                for (int at = 0; at < a.tops().length; at++) {
                    if (Math.clamp(a.tops()[at], floor, ceiling) != Math.clamp(b.tops()[at], floor, ceiling)
                        && !heights.contains(columnKey((sx << 4) + (at & 15), (sz << 4) + (at >> 4)))) return true;
                }
            }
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

    /** Source origins use the same identity comparison as sourceChangeSince; held lights
     * that move without disappearing continue on the compatible warm-source path. */
    void removedSourceOrigins(GiScene prior, Set<BlockPos> removed) {
        for (int i = 0; i < prior.sections.length; i++) {
            var before = prior.sections[i];
            if (before == null || before.sources().isEmpty()) continue;
            var after = section(prior.x + i % WIDTH, prior.y + i / (WIDTH * WIDTH), prior.z + i / WIDTH % WIDTH);
            if (after == null || after == before) continue;
            for (var source : before.sources()) {
                if (!after.sources().contains(source)) removed.add(new BlockPos(source.x(), source.y(), source.z()));
            }
        }
        if (held.size() < prior.held.size()) {
            // If the surviving hand also moved this frame, either old origin can matter.
            for (var old : prior.held) {
                if (!held.contains(old)) removed.add(BlockPos.containing(old.x(), old.y(), old.z()));
            }
        }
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
        float power = VoxelTransport.LAMP_POWER * s.emission() / 15.0f;
        float red = power * VoxelTransport.emitterTint(s.palette(), 0);
        float green = power * VoxelTransport.emitterTint(s.palette(), 1);
        float blue = power * VoxelTransport.emitterTint(s.palette(), 2);
        if (!s.surface()) {
            lights.add(new Emitter(px, py, pz, red, green, blue));
            return;
        }
        // A glowing block gives the light of a torch of its strength, shared by its open faces.
        int open = 0;
        for (int face = 0; face < 6; face++) {
            if (VoxelTransport.open(cell(s.x() + VoxelTransport.DX[face], s.y() + VoxelTransport.DY[face],
                s.z() + VoxelTransport.DZ[face]))) open++;
        }
        for (int face = 0; face < 6; face++) {
            int dx = VoxelTransport.DX[face], dy = VoxelTransport.DY[face], dz = VoxelTransport.DZ[face];
            if (VoxelTransport.open(cell(s.x() + dx, s.y() + dy, s.z() + dz))) {
                lights.add(new Emitter(px + dx * 0.51, py + dy * 0.51, pz + dz * 0.51, red / open, green / open, blue / open));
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

    /**
     * A ray that leaves the captured columns sideways from a cell open to the sky
     * has reached the sky, as a ray that ends inside the capture in such a cell
     * has. Otherwise a low Sun lights only the receivers whose 56-block ray
     * happens to end inside these 96 blocks, and the rest of the near field
     * loses its beam along a straight line. A section missing inside the
     * capture still blocks.
     */
    @Override
    public boolean openSkyEdge(int x, int y, int z, int nextX, int nextZ) {
        int dx = (nextX >> 4) - this.x, dz = (nextZ >> 4) - this.z;
        return (dx < 0 || dz < 0 || dx >= WIDTH || dz >= WIDTH) && openSky(x, y, z);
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
