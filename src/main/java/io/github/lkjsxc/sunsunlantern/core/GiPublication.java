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

    public record Ticket(Domain domain, long visibility, long source, boolean selective) {}

    private static final long SOURCE_RETENTION_NS = 20_000_000_000L;
    private final int size;
    private final Source[] cells;
    private final BitSet revoked = new BitSet(), dark = new BitSet(), absent = new BitSet();
    private final BitSet localRevocations = new BitSet();
    private final BitSet withheld = new BitSet();
    private boolean selectivePending;
    private Domain domain;
    private long visibility;
    private Source latest = new Source(0, false);
    private Source solving;
    private final ArrayDeque<Source> retiring = new ArrayDeque<>();
    private Ticket ticket, reopening;
    private int reopeningFinal;
    private final BitSet earlySlots = new BitSet(), earlyWritten = new BitSet();
    private boolean capturePending, arrivalPending;
    private boolean maskDirty;
    private int coverage;

    static final class Source {
        final long revision;
        final boolean addedEmitter;
        final Lifetime lifetime;

        Source(long revision, boolean addedEmitter) {
            this(revision, addedEmitter, new Lifetime());
        }

        Source(long revision, boolean addedEmitter, Lifetime lifetime) {
            this.revision = revision;
            this.lifetime = lifetime;
            this.addedEmitter = addedEmitter;
        }

        boolean expired(long now) {
            return lifetime.superseded && now - lifetime.supersededAt >= SOURCE_RETENTION_NS;
        }
    }

    private static final class Lifetime {
        long supersededAt;
        boolean superseded;
    }

    public GiPublication(int size) {
        this.size = size;
        cells = new Source[size * size * size];
    }

    /** Revoke the atlas before any draw after a world, quality or visibility change. */
    public void invalidate(boolean geometry) {
        visibility++;
        selectivePending = false;
        localRevocations.clear();
        Arrays.fill(cells, null);
        dark.clear();
        absent.clear();
        revoked.set(0, cells.length, geometry);
        coverage = 0;
        maskDirty = true;
    }

    /** Reject prior geometry results, including their unsubmitted suffixes, and mask only the
     * specified cells before the next draw. Indices are relative to bounds in y,z,x order. */
    public void geometryEdited(Domain bounds, BitSet localCells) {
        if (!bounds.equals(domain) || localCells.length() > cells.length) {
            throw new IllegalArgumentException("edit mask does not match the publication domain");
        }
        visibility++;
        selectivePending = true;
        for (int cell = localCells.nextSetBit(0); cell >= 0; cell = localCells.nextSetBit(cell + 1)) {
            int slot = worldSlot(bounds, cell);
            remove(slot);
            revoked.set(slot);
            localRevocations.set(slot);
            maskDirty = true;
        }
    }

    /** Primary scanned every receiver in this snapshot. Warm edits have no primary upload;
     * their restricted revocations must survive until a current face or final scan confirms them. */
    public void finishPrimary(Ticket result, long now) {
        if (fresh(result, now) && !revoked.isEmpty()) {
            if (!revoked.equals(localRevocations)) {
                revoked.and(localRevocations);
                maskDirty = true;
            }
        }
    }

    public void finishFinal(Ticket result, long now) {
        if (fresh(result, now) && !localRevocations.isEmpty()) {
            revoked.andNot(localRevocations);
            localRevocations.clear();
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
                                localRevocations.clear(slot);
                                maskDirty = true;
                            }
                        }
                    }
                }
            }
        }
        domain = next;
    }

    public void captureChanged() { captureChanged(false); }

    /** @param arrived sections the capture was waiting for have come */
    public void captureChanged(boolean arrived) {
        capturePending = true;
        arrivalPending |= arrived;
    }

    /** A source-only successor must follow exactly one issued source revision without a
     * pending capture, invalidation, move or edit since the predecessor was issued. */
    public boolean soleSourceChange(Ticket predecessor) {
        return predecessor != null && accepts(predecessor) && !capturePending && latest == solving;
    }

    public void sourceChanged(long now) {
        sourceChanged(now, false);
    }

    private void sourceChanged(long now, boolean addedEmitter) {
        latest.lifetime.supersededAt = now;
        latest.lifetime.superseded = true;
        retiring.addLast(latest);
        latest = new Source(latest.revision + 1, addedEmitter);
    }

    /** A new emitter can light dark cells with primary estimates while bounce catches up. */
    public void sourceAdded(long now) {
        sourceChanged(now, true);
        selectivePending = false;
        ticket = null;
    }

    /** Published bounces include the removed source. Revoke those mixed estimates on the next draw. */
    public void sourceRemoved(long now) {
        sourceChanged(now);
        invalidate(true);
    }

    /** Outside the removed emitter's influence the previous source is still valid. Its expiry
     * follows the next incompatible source change, even while the restricted solve is pending. */
    public void sourceRemoved(long now, Domain bounds, BitSet localCells) {
        geometryEdited(bounds, localCells);
        compatibleSourceChanged();
    }

    /**
     * The old samples can still be displayed under the new source. Issue a new revision
     * without starting a retirement clock. The next incompatible change still retires
     * the entire family together, including any contribution in an unfinished fade.
     */
    public void compatibleSourceChanged() {
        latest = new Source(latest.revision + 1, false, latest.lifetime);
    }

    /** A compatible source update waits for the current solve to finish. So does a capture
     * update, unless this solve withholds cells for sections that have now come and shows
     * nothing yet: then nothing is lost by starting again on the fuller capture. */
    public Ticket solve(boolean complete) {
        if (ticket == null || ticket.visibility != visibility || !ticket.domain.equals(domain)
            || complete && (solving != latest || capturePending)
            || arrivalPending && !withheld.isEmpty() && coverage == absent.cardinality()) {
            capturePending = arrivalPending = false;
            reopening = null;
            withheld.clear();
            solving = latest;
            ticket = new Ticket(domain, visibility, latest.revision, selectivePending);
            selectivePending = false;
        }
        return ticket;
    }

    /** The solve of this ticket read a capture with sections still to come, and a Sun ray that
     * stops in one reads as shade. Nothing it finds for these cells is shown: each keeps what it
     * shows now, or the far table, until a ticket issued on a fuller capture. Indices are
     * relative to the ticket's domain in y,z,x order. */
    public void withhold(Ticket issued, BitSet localCells) {
        if (issued != ticket || localCells.length() > cells.length) {
            throw new IllegalArgumentException("withheld cells do not match the issued ticket");
        }
        withheld.clear();
        for (int cell = localCells.nextSetBit(0); cell >= 0; cell = localCells.nextSetBit(cell + 1)) {
            withheld.set(worldSlot(issued.domain(), cell));
        }
    }

    /** Select only receivers that actually drew black before a passage reopened. A cell owns
     * all six faces; even one lit exterior face excludes that whole cell from intermediate writes.
     * A fading endpoint may still display an older source or mesh light. Return domain-local cells
     * so the worker can restrict its intermediate rows and include these receivers in its final. */
    public BitSet beginReopening(Ticket result, BitSet localRegion, int finalSweep, GiDisplayHistory history) {
        if (result == null || !accepts(result) || finalSweep <= 0 || localRegion.length() > cells.length) {
            throw new IllegalArgumentException("invalid reopening ticket, sweep or region");
        }
        if (reopening == result) throw new IllegalStateException("reopening already selected for this ticket");
        var selected = new BitSet();
        earlySlots.clear();
        earlyWritten.clear();
        for (int cell = localRegion.nextSetBit(0); cell >= 0; cell = localRegion.nextSetBit(cell + 1)) {
            int slot = worldSlot(result.domain(), cell);
            if (revoked.get(slot) || cells[slot] != null && dark.get(slot) && !absent.get(slot) && !history.mayShowLight(slot)) {
                earlySlots.set(slot);
                selected.set(cell);
            }
        }
        reopeningFinal = finalSweep;
        reopening = selected.isEmpty() ? null : result;
        return selected;
    }

    boolean reopeningPass(int sweep) { return reopening != null && sweep < reopeningFinal; }

    boolean hasEarlyLight(int slot) { return reopening != null && earlyWritten.get(slot); }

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
            if (!acceptsCell(slot, sweep) || reopeningPass(sweep) && !lit.test(offset)) {
                offset++;
                continue;
            }
            int limit = Math.min(size - offset, size - atlasX);
            int width = 1;
            while (width < limit && acceptsCell(slot + width, sweep)
                && (!reopeningPass(sweep) || lit.test(offset + width))) width++;
            upload.write(offset, atlasX, atlasY, width);
            for (int i = slot; i < slot + width; i++) {
                admit(i, lit.test(offset + i - slot), sweep);
            }
            uploaded += width;
            offset += width;
        }
        return uploaded;
    }

    boolean acceptsCell(int slot, int sweep) {
        if (withheld.get(slot)) return false;
        if (reopeningPass(sweep)) return earlySlots.get(slot) && !earlyWritten.get(slot)
            && (revoked.get(slot) || cells[slot] != null && dark.get(slot) && !absent.get(slot));
        return sweep > 0 || acceptsPrimary(slot);
    }

    void admit(int slot, boolean lit, int sweep) {
        if (reopeningPass(sweep)) earlyWritten.set(slot);
        admit(slot, lit);
    }

    void admit(int slot, boolean lit) { record(slot, lit, false); }

    // Retain the acceptance/source proof for primary scheduling. Until a real face upload, the
    // shader must treat this slot as unavailable even if it contains a stale physical texel.
    void absent(int slot) { record(slot, false, true); }

    private void record(int slot, boolean lit, boolean noFaces) {
        if (noFaces && localRevocations.get(slot)) return;
        boolean wasVisible = cells[slot] != null && !absent.get(slot);
        boolean visible = !noFaces;
        if (wasVisible != visible || revoked.get(slot)) maskDirty = true;
        if (cells[slot] == null) coverage++;
        cells[slot] = solving;
        dark.set(slot, !lit);
        absent.set(slot, noFaces);
        revoked.clear(slot);
        localRevocations.clear(slot);
    }

    private boolean acceptsPrimary(int slot) {
        return cells[slot] == null || solving.addedEmitter && dark.get(slot);
    }

    public boolean needsEarlyLight() {
        // Accepted empty slots retain a source stamp, but have no drawable face to preserve.
        return coverage == absent.cardinality() || solving.addedEmitter && !ticket.selective();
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

    private int worldSlot(Domain bounds, int cell) {
        return index(bounds.x() + cell % size, bounds.y() + cell / (size * size),
            bounds.z() + cell / size % size);
    }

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
