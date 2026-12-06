package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Band;
import io.github.lkjsxc.sunsunlantern.core.GiPublication.Ticket;
import java.util.BitSet;
import java.util.List;
import java.util.function.Consumer;

/** Render-thread submission cursor for one immutable worker result. All offsets refer to its ticket's domain. */
public final class GiSparseTransfers {
    public static final int BYTES_PER_CELL = 6 * GiDisplayHistory.LAYERS * 8;
    public static final int MAX_CELLS = (60 * 1024) / BYTES_PER_CELL;
    public static final int MAX_WRITES = 16;
    private static final int MIN_GAP = 4;

    @FunctionalInterface
    public interface Upload {
        void write(Band band, int offset, int atlasX, int atlasY, int width);
    }

    public record Submission(int rows, int cells, int writes, int indirectRows, int lastSweep) {}

    private final Ticket ticket;
    private final List<Band> bands;
    private final int size, firstX;
    private final BitSet present = new BitSet(), allowed = new BitSet(), spans = new BitSet();
    private int row, offset, atlasY;

    public GiSparseTransfers(Ticket ticket, List<Band> bands) {
        this.ticket = ticket;
        this.bands = bands;
        size = ticket.domain().size();
        firstX = Math.floorMod(ticket.domain().x(), size);
    }

    public boolean complete() { return row >= bands.size(); }

    public Submission drain(GiPublication publication, long now, Upload upload, Consumer<Band> finished) {
        return drain(publication, now, MAX_CELLS, MAX_WRITES, upload, finished);
    }

    public Submission drain(GiPublication publication, long now, GiDisplayHistory history, Upload upload,
                            Consumer<Band> finished) {
        return drain(publication, now, history, MAX_CELLS, MAX_WRITES, upload, finished);
    }

    Submission drain(GiPublication publication, long now, int maxCells, int maxWrites, Upload upload,
                     Consumer<Band> finished) {
        return drain(publication, now, null, maxCells, maxWrites, upload, finished);
    }

    Submission drain(GiPublication publication, long now, GiDisplayHistory history, int maxCells, int maxWrites,
                     Upload upload, Consumer<Band> finished) {
        if (maxCells <= 0 || maxWrites <= 0) throw new IllegalArgumentException("Empty transfer budget");
        if (!publication.fresh(ticket, now)) row = bands.size();
        int rows = 0, cells = 0, writes = 0, indirectRows = 0, lastSweep = -1;
        while (!complete()) {
            Band band = bands.get(row);
            prepare(publication, history, band);
            int start = spans.nextSetBit(offset);
            boolean contributed = false;
            while (start >= 0 && cells < maxCells && writes < maxWrites) {
                int atlasX = (firstX + start) % size;
                int width = Math.min(spans.nextClearBit(start) - start, size - atlasX);
                width = Math.min(width, maxCells - cells);
                upload.write(band, start, atlasX, atlasY, width);
                for (int i = 0; i < width; i++) {
                    if (present.get(start + i)) publication.admit(atlasY * size + atlasX + i, band.lit(start + i), band.sweep());
                }
                offset = start + width;
                start = spans.nextSetBit(offset);
                cells += width;
                writes++;
                contributed = true;
            }
            if (contributed) {
                rows++;
                lastSweep = band.sweep();
                if (lastSweep > 0) indirectRows++;
            }
            if (start >= 0) break;
            // Every accepting face of a final row is now in the texture. A canceled suffix never reaches the meter.
            finished.accept(band);
            row++;
            offset = 0;
        }
        return new Submission(rows, cells, writes, indirectRows, lastSweep);
    }

    private void prepare(GiPublication publication, GiDisplayHistory history, Band band) {
        var domain = ticket.domain();
        atlasY = Math.floorMod(domain.y() + band.y(), size) * size + Math.floorMod(domain.z() + band.z(), size);
        present.clear();
        allowed.clear();
        spans.clear();
        boolean early = publication.reopeningPass(band.sweep());
        for (int x = offset; x < size; x++) {
            int slot = atlasY * size + (firstX + x) % size;
            if (!publication.acceptsCell(slot, band.sweep())) continue;
            // Unselected words in a reopening band may be all-zero placeholders. They cannot
            // clear validity, enter coalesced spans, or replace a retained surface during primary.
            if (early && (!band.requiresUpload(x) || !band.lit(x))) continue;
            if (band.present(x)) {
                if (ticket.selective() && !band.requiresUpload(x) && publication.validity(slot) == 255
                    && !publication.hasEarlyLight(slot)) {
                    if (history != null) history.confirm(slot);
                    publication.admit(slot, band.lit(x));
                    continue;
                }
                present.set(x);
            } else {
                if (early) continue;
                publication.absent(slot);
            }
            allowed.set(x);
        }
        int first = present.nextSetBit(offset);
        if (first < 0) return;
        int end = present.length();
        spans.set(first, end);
        // Keep at most two geometric spans. An ineligible lit primary cell can still split either span.
        int gapStart = -1, gapWidth = MIN_GAP - 1;
        for (int hole = present.nextClearBit(first); hole < end;) {
            int next = present.nextSetBit(hole);
            if (next - hole > gapWidth) {
                gapStart = hole;
                gapWidth = next - hole;
            }
            hole = present.nextClearBit(next);
        }
        if (gapStart >= 0) spans.clear(gapStart, gapStart + gapWidth);
        spans.and(allowed);
    }
}
