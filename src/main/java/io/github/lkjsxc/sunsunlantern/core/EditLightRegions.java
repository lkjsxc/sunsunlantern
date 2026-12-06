package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Scene;
import java.util.BitSet;

/** Maps a world edit to the receiver cells that must go dark before the next draw. */
public final class EditLightRegions {
    public enum Fallback { NONE, UNKNOWN, LIMIT }

    /** Cells are indexed in domain-local (y,z,x) order, independently of atlas wrapping. */
    public record Result(BitSet cells, Fallback fallback) {}

    // A search may leave the display domain to follow real passages. A cut search
    // cannot certify a room; a visit or distance limit therefore revokes conservatively.
    private static final int RADIUS = 32;
    private static final int WIDTH = 2 * RADIUS + 1;
    private static final int PLANE = WIDTH * WIDTH;
    private static final int VISIT_LIMIT = 4096;

    private EditLightRegions() {}

    public static Result afterPlacement(Scene after, Domain domain, int x, int y, int z) {
        var search = new Search(after, domain, x, y, z, true);
        int material = after.cell(x, y, z);
        if (material == VoxelTransport.UNKNOWN || material == VoxelTransport.AIR) {
            // The edit has not arrived in this capture.
            return search.fallback(Fallback.UNKNOWN);
        }
        for (int dz = -1; dz <= 1; dz++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    Fallback reason = search.component(x + dx, y + dy, z + dz);
                    if (reason != Fallback.NONE) return search.fallback(reason);
                }
            }
        }
        return new Result(search.receivers, Fallback.NONE);
    }

    /** Use the capture from which the departing emitter could have lit the displayed faces. */
    public static Result sourceRemoved(Scene before, Domain domain, int x, int y, int z) {
        var search = new Search(before, domain, x, y, z, false);
        search.receiver(x, y, z);
        int material = before.cell(x, y, z);
        if (material == VoxelTransport.UNKNOWN) return search.fallback(Fallback.UNKNOWN);
        if (material == VoxelTransport.AIR) {
            Fallback reason = search.component(x, y, z);
            if (reason != Fallback.NONE) return search.fallback(reason);
        } else {
            // The solver injects a solid emitter from each exposed cardinal face.
            for (int face = 0; face < 6; face++) {
                Fallback reason = search.component(x + VoxelTransport.DX[face], y + VoxelTransport.DY[face],
                    z + VoxelTransport.DZ[face]);
                if (reason != Fallback.NONE) return search.fallback(reason);
            }
        }
        return new Result(search.receivers, Fallback.NONE);
    }

    private static final class Search {
        final Scene scene;
        final Domain domain;
        final int minX, minY, minZ;
        final boolean stopAtLight;
        final BitSet visited = new BitSet();
        final BitSet lit = new BitSet();
        final BitSet receivers = new BitSet();
        final int[] queue = new int[VISIT_LIMIT];
        int visits;

        Search(Scene scene, Domain domain, int x, int y, int z, boolean stopAtLight) {
            this.scene = scene;
            this.domain = domain;
            minX = x - RADIUS;
            minY = y - RADIUS;
            minZ = z - RADIUS;
            this.stopAtLight = stopAtLight;
        }

        Result fallback(Fallback reason) {
            receivers.set(0, domain.size() * domain.size() * domain.size());
            return new Result(receivers, reason);
        }

        void receiver(int x, int y, int z) {
            int face = domain.face(x, y, z, 0);
            if (face >= 0) receivers.set(face / 6);
        }

        int index(int x, int y, int z) {
            return x - minX + WIDTH * (z - minZ) + PLANE * (y - minY);
        }

        boolean light(int x, int y, int z) {
            if (scene.openSky(x, y, z) || scene.emission(x, y, z) != 0) return true;
            for (var held : scene.heldLights()) {
                if (Math.floor(held.x()) == x && Math.floor(held.y()) == y && Math.floor(held.z()) == z) return true;
            }
            for (int face = 0; face < 6; face++) {
                int nx = x + VoxelTransport.DX[face], ny = y + VoxelTransport.DY[face], nz = z + VoxelTransport.DZ[face];
                if (scene.emission(nx, ny, nz) != 0) return true;
            }
            return false;
        }

        Fallback component(int x, int y, int z) {
            int material = scene.cell(x, y, z);
            if (material == VoxelTransport.UNKNOWN) return Fallback.UNKNOWN;
            if (material != VoxelTransport.AIR) return Fallback.NONE;
            int start = index(x, y, z);
            if (visited.get(start)) return Fallback.NONE;
            if (visits == VISIT_LIMIT) return Fallback.LIMIT;
            visited.set(start);
            visits++;
            queue[0] = start;
            int tail = 1;
            Fallback incomplete = Fallback.NONE;
            for (int head = 0; head < tail; head++) {
                int cell = queue[head];
                int cx = minX + cell % WIDTH, cy = minY + cell / PLANE, cz = minZ + cell / WIDTH % WIDTH;
                if (stopAtLight && light(cx, cy, cz)) return markLit(tail);
                // An edge- or corner-only gap is open for this conservative test.
                for (int nz = cz - 1; nz <= cz + 1; nz++) {
                    for (int ny = cy - 1; ny <= cy + 1; ny++) {
                        for (int nx = cx - 1; nx <= cx + 1; nx++) {
                            int neighbor = index(nx, ny, nz);
                            boolean inside = nx >= minX && nx < minX + WIDTH && ny >= minY && ny < minY + WIDTH
                                && nz >= minZ && nz < minZ + WIDTH;
                            if (inside && visited.get(neighbor)) {
                                if (lit.get(neighbor)) return markLit(tail);
                                continue;
                            }
                            int neighborMaterial = scene.cell(nx, ny, nz);
                            if (neighborMaterial == VoxelTransport.UNKNOWN) {
                                if (!stopAtLight) return Fallback.UNKNOWN;
                                incomplete = Fallback.UNKNOWN;
                            } else if (neighborMaterial == VoxelTransport.AIR) {
                                if (!inside || visits == VISIT_LIMIT) {
                                    if (!stopAtLight) return Fallback.LIMIT;
                                    if (incomplete == Fallback.NONE) incomplete = Fallback.LIMIT;
                                } else {
                                    visited.set(neighbor);
                                    visits++;
                                    queue[tail++] = neighbor;
                                }
                            }
                        }
                    }
                }
            }
            if (incomplete != Fallback.NONE) return incomplete;
            // Each donor and receiver samples the AIR on its face. Every bounce
            // stays in this component. Its cardinal boundary includes inset tops
            // and the support block used by crossed plants. Shared walls have a
            // single validity byte and therefore lose both sides together.
            for (int i = 0; i < tail; i++) {
                int cell = queue[i];
                int cx = minX + cell % WIDTH, cy = minY + cell / PLANE, cz = minZ + cell / WIDTH % WIDTH;
                receiver(cx, cy, cz);
                for (int face = 0; face < 6; face++) {
                    receiver(cx + VoxelTransport.DX[face], cy + VoxelTransport.DY[face], cz + VoxelTransport.DZ[face]);
                }
            }
            return Fallback.NONE;
        }

        Fallback markLit(int tail) {
            for (int i = 0; i < tail; i++) lit.set(queue[i]);
            return Fallback.NONE;
        }
    }
}
