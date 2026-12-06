package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.BitSet;
import java.util.function.IntPredicate;

/** Render-side validity and source scheduling for a world-coordinate toroidal radiance atlas. */
public final class GiPublication {
    @FunctionalInterface
    public interface Upload {
        void write(int rowOffset, int x, int y, int width);
    }

    public record Ticket(Domain domain, long visibility, long source) {}

    private static final long SOURCE_RETENTION_NS = 20_000_000_000L;
    private final int size;
    private final Source[] cells;
    private final BitSet revoked = new BitSet(), dark = new BitSet(), absent = new BitSet();
    private Domain domain;
    private long visibility;
    private Source latest = new Source(0, false);
    private Source solving;
    private final ArrayDeque<Source> retiring = new ArrayDeque<>();
    private Ticket ticket;
    private boolean capturePending;
    private boolean maskDirty;
    private int coverage;

    static final class Source {
        final long revision;
        final boolean addedEmitter;
        long supersededAt;
        boolean superseded;

        Source(long revision, boolean addedEmitter) {
            this.revision = revision;
            this.addedEmitter = addedEmitter;
        }

        boolean expired(long now) {
            return superseded && now - supersededAt >= SOURCE_RETENTION_NS;
        }
    }

    public GiPublication(int size) {
        this.size = size;
        cells = new Source[size * size * size];
    }

    /** Revoke the atlas before any draw after a world, quality or visibility change. */
    public void invalidate(boolean geometry) {
        visibility++;
        Arrays.fill(cells, null);
        dark.clear();
        absent.clear();
        revoked.set(0, cells.length, geometry);
        coverage = 0;
        maskDirty = true;
    }

    /** Primary scanned every receiver in this snapshot. Unrepresented faces may use mesh light. */
    public void finishPrimary(Ticket result, long now) {
        if (fresh(result, now) && !revoked.isEmpty()) {
            revoked.clear();
            maskDirty = true;
        }
    }

    public void domain(Domain next) {
        if (next.size() != size) throw new IllegalArgumentException("atlas size changed");
        if (domain != null && !domain.equals(next)) {
            ticket = null;
            for (int y = domain.y(); y < domain.y() + size; y++) {
                for (int z = domain.z(); z < domain.z() + size; z++) {
                    for (int x = domain.x(); x < domain.x() + size; x++) {
                        if (next.face(x, y, z, 0) < 0) {
                            int slot = index(x, y, z);
                            remove(slot);
                            if (revoked.get(slot)) {
                                revoked.clear(slot);
                                maskDirty = true;
                            }
                        }
                    }
                }
            }
        }
        domain = next;
    }

    public void captureChanged() {
        capturePending = true;
    }

    public void sourceChanged(long now) {
        sourceChanged(now, false);
    }

    private void sourceChanged(long now, boolean addedEmitter) {
        latest.supersededAt = now;
        latest.superseded = true;
        retiring.addLast(latest);
        latest = new Source(latest.revision + 1, addedEmitter);
    }

    /** A new emitter can light dark cells with primary estimates while bounce catches up. */
    public void sourceAdded(long now) {
        sourceChanged(now, true);
        ticket = null;
    }

    /** Published bounces include the removed source. Revoke those mixed estimates on the next draw. */
    public void sourceRemoved(long now) {
        sourceChanged(now);
        invalidate(true);
    }

    /** A compatible source update waits for the current solve to finish. */
    public Ticket solve(boolean complete) {
        if (ticket == null || ticket.visibility != visibility || !ticket.domain.equals(domain)
            || complete && (solving != latest || capturePending)) {
            capturePending = false;
            solving = latest;
            ticket = new Ticket(domain, visibility, latest.revision);
        }
        return ticket;
    }

    public boolean accepts(Ticket result) {
        return result == ticket && result.visibility == visibility && result.domain.equals(domain);
    }

    public boolean fresh(Ticket result, long now) {
        return result != null && accepts(result) && !solving.expired(now);
    }

    public void expire(long now) { expire(now, null); }

    public void expire(long now, GiDisplayHistory history) {
        // Supersession times are monotonic. Scan only on the first render at or after a deadline.
        if (retiring.isEmpty() || !retiring.getFirst().expired(now)) return;
        do {
            retiring.removeFirst();
        } while (!retiring.isEmpty() && retiring.getFirst().expired(now));
        boolean checkPrevious = history != null && history.transitioning();
        for (int i = 0; i < cells.length; i++) {
            if (cells[i] == null) continue;
            if (cells[i].expired(now)) remove(i);
            else if (checkPrevious && history.expirePrevious(i, now)) {
                // A staged ticket has no authority to display its new endpoint yet. Retire the
                // expired old contribution and revisit this slot even if its final row was already sent.
                remove(i);
                capturePending = true;
            }
        }
    }

    Source sourceAt(int slot) { return cells[slot]; }

    public int publish(Ticket result, int y, int z, int sweep, long now, Upload upload) {
        return publish(result, y, z, sweep, now, cell -> true, upload);
    }

    public int publish(Ticket result, int y, int z, int sweep, long now, IntPredicate lit, Upload upload) {
        if (!fresh(result, now)) return 0;
        int atlasY = Math.floorMod(domain.y() + y, size) * size + Math.floorMod(domain.z() + z, size);
        int firstX = Math.floorMod(domain.x(), size);
        int uploaded = 0;
        // Split at the texture edge. Primary bands also fill dark cells on emitter
        // addition. Previously lit cells keep their bounce until an indirect band.
        for (int offset = 0; offset < size;) {
            int atlasX = (firstX + offset) % size;
            int slot = atlasY * size + atlasX;
            if (sweep == 0 && !acceptsPrimary(slot)) {
                offset++;
                continue;
            }
            int limit = Math.min(size - offset, size - atlasX);
            int width = 1;
            while (width < limit && (sweep > 0 || acceptsPrimary(slot + width))) width++;
            upload.write(offset, atlasX, atlasY, width);
            for (int i = slot; i < slot + width; i++) {
                admit(i, lit.test(offset + i - slot));
            }
            uploaded += width;
            offset += width;
        }
        return uploaded;
    }

    boolean acceptsCell(int slot, int sweep) { return sweep > 0 || acceptsPrimary(slot); }

    void admit(int slot, boolean lit) { record(slot, lit, false); }

    // Retain the acceptance/source proof for primary scheduling. Until a real face upload, the
    // shader must treat this slot as unavailable even if it contains a stale physical texel.
    void absent(int slot) { record(slot, false, true); }

    private void record(int slot, boolean lit, boolean noFaces) {
        boolean wasVisible = cells[slot] != null && !absent.get(slot);
        boolean visible = !noFaces;
        if (wasVisible != visible || revoked.get(slot)) maskDirty = true;
        if (cells[slot] == null) coverage++;
        cells[slot] = solving;
        dark.set(slot, !lit);
        absent.set(slot, noFaces);
        revoked.clear(slot);
    }

    private boolean acceptsPrimary(int slot) {
        return cells[slot] == null || solving.addedEmitter && dark.get(slot);
    }

    public boolean needsEarlyLight() {
        // Accepted empty slots retain a source stamp, but have no drawable face to preserve.
        return coverage == absent.cardinality() || solving.addedEmitter;
    }

    public int validity(int slot) {
        return cells[slot] != null && !absent.get(slot) ? 255 : revoked.get(slot) ? 127 : 0;
    }

    public boolean writeMask(ByteBuffer pixels) { return writeMask(pixels, null); }

    public boolean writeMask(ByteBuffer pixels, GiDisplayHistory history) {
        boolean fadeChanged = history != null && history.takeMaskChange();
        if (!maskDirty && !fadeChanged) return false;
        for (int i = 0; i < cells.length; i++) {
            if (cells[i] != null && !absent.get(i)) pixels.put((byte) (history == null ? 255 : history.progressCode(i)));
            else {
                if (history != null) history.forget(i);
                pixels.put((byte) (revoked.get(i) ? 1 : 0));
            }
        }
        pixels.flip();
        maskDirty = false;
        return true;
    }

    public int coverage() { return coverage; }

    private int index(int x, int y, int z) {
        return (Math.floorMod(y, size) * size + Math.floorMod(z, size)) * size + Math.floorMod(x, size);
    }

    private void remove(int index) {
        if (cells[index] != null) {
            cells[index] = null;
            absent.clear(index);
            coverage--;
            maskDirty = true;
        }
    }
}
