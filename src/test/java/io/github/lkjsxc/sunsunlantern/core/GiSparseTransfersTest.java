package io.github.lkjsxc.sunsunlantern.core;

import io.github.lkjsxc.sunsunlantern.core.DiffuseField.Band;
import io.github.lkjsxc.sunsunlantern.core.VoxelTransport.Domain;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.BitSet;
import java.util.List;
import java.util.Random;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class GiSparseTransfersTest {
    // These scripts step time for an ordinary fade of 1/0.54 s; the released fade is shorter.
    private static final double SCRIPT_FADE = 1 / .54;
    private static final int FACE = DiffuseField.LAYERS * 4, CELL = 6 * FACE;

    private static Band band(int size, int y, int z, int sweep, IntPredicate active, IntPredicate lit) {
        short[] data = new short[size * CELL];
        for (int x = 0; x < size; x++) {
            if (!active.test(x)) continue;
            int i = x * CELL + (x % 6) * FACE;
            data[i] = Float.floatToFloat16(lit.test(x) ? 1f + sweep / 4f : 0f);
            data[i + 3] = Float.floatToFloat16(1);
            data[i + 7] = Float.floatToFloat16(1);
            data[i + 19] = Float.floatToFloat16(1); // inset geometry metadata on a potentially black face
        }
        return new Band(y, z, sweep, data);
    }

    private static final class Atlas {
        final int size;
        final GiPublication pub;
        final short[] pixels;
        final byte[] visibleMask;
        final ArrayList<int[]> writes = new ArrayList<>();

        Atlas(Domain domain) {
            size = domain.size();
            pub = new GiPublication(size);
            pub.domain(domain);
            visibleMask = new byte[size * size * size];
            pixels = new short[size * size * size * CELL];
            Arrays.fill(pixels, (short) -1); // uninitialized GPU memory must never become sampleable
        }

        void upload(Band band, int offset, int x, int y, int width) {
            assertTrue(width > 0 && x >= 0 && x + width <= size && offset + width <= size);
            writes.add(new int[]{offset, x, y, width});
            System.arraycopy(band.texels(), offset * CELL, pixels, (y * size + x) * CELL, width * CELL);
        }

        void dense(GiPublication.Ticket t, List<Band> bands, long now) {
            for (Band b : bands) {
                pub.publish(t, b.y(), b.z(), b.sweep(), now, b::lit,
                    (off, x, y, width) -> upload(b, off, x, y, width));
            }
        }

        void uploadMask() {
            var image = ByteBuffer.allocate(visibleMask.length);
            if (pub.writeMask(image)) image.get(visibleMask);
        }

        int geometry(int slot, int face) {
            return switch (Byte.toUnsignedInt(visibleMask[slot])) {
                case 0 -> 0;
                case 1 -> -1;
                default -> pixels[slot * CELL + face * FACE + 3];
            };
        }
    }

    @Test void wrapsCapsAndResumesDenseRowsExactlyOnce() {
        var a = new Atlas(new Domain(-4, 0, 0, 32));
        var t = a.pub.solve(true);
        var rows = new ArrayList<Band>();
        for (int z = 0; z < 12; z++) rows.add(band(32, 0, z, 6, x -> true, x -> true));
        var tx = new GiSparseTransfers(t, rows);
        var completed = new ArrayList<Band>();
        int cells = 0, draws = 0;
        while (!tx.complete()) {
            a.writes.clear();
            var sent = tx.drain(a.pub, 0, a::upload, completed::add);
            if (draws++ == 0) assertEquals(GiSparseTransfers.MAX_CELLS, sent.cells());
            assertEquals(a.writes.size(), sent.writes());
            assertTrue(sent.cells() * GiSparseTransfers.BYTES_PER_CELL <= 60 * 1024);
            assertTrue(sent.writes() <= 16);
            cells += sent.cells();
        }
        assertEquals(384, cells);
        assertEquals(Math.ceilDiv(cells, GiSparseTransfers.MAX_CELLS), draws);
        assertEquals(rows, completed);
    }

    @Test void geometricBlackAndLargestHoleRemainIndependentOfPrimaryBrightness() {
        var a = new Atlas(new Domain(-4, 0, 0, 32));
        var t = a.pub.solve(true);
        var row = band(32, 0, 0, 1, x -> x == 0 || x == 3 || x == 21, x -> false);
        var tx = new GiSparseTransfers(t, List.of(row));
        var sent = tx.drain(a.pub, 0, a::upload, b -> {});
        assertEquals(5, sent.cells());
        assertEquals(2, sent.writes());
        assertArrayEquals(new int[]{0,28,0,4}, a.writes.get(0));
        assertArrayEquals(new int[]{21,17,0,1}, a.writes.get(1));
        assertEquals(255, a.pub.validity(28));
        assertEquals(0, a.pub.validity(29), "padding cannot expose an absent or stale face");
        assertEquals(Float.floatToFloat16(1), a.pixels[28 * CELL + 19]);
        assertEquals(0, a.pixels[28 * CELL]);
    }

    @Test void alternatingPrimaryAcceptanceIsBoundedByPhysicalWrites() {
        var a = new Atlas(new Domain(-4, 0, 0, 32));
        var original = a.pub.solve(true);
        var old = List.of(band(32,0,0,1,x -> true,x -> (x&1)==0), band(32,0,1,1,x -> true,x -> (x&1)==0));
        a.dense(original,old,0);
        a.pub.sourceAdded(1);
        var latest = a.pub.solve(true);
        var next = List.of(band(32,0,0,0,x -> true,x -> true),band(32,0,1,0,x -> true,x -> true));
        var tx = new GiSparseTransfers(latest,next);
        int draws = 0;
        while (!tx.complete()) {
            a.writes.clear();
            var sent = tx.drain(a.pub, 1, a::upload, b -> {});
            assertEquals(16,sent.writes());
            assertEquals(16,sent.cells());
            assertTrue(a.writes.stream().allMatch(v -> (v[0]&1)==1 && v[3]==1));
            draws++;
        }
        assertEquals(2,draws);
        for (int x=0;x<32;x++) {
            int slot=Math.floorMod(-4+x,32);
            assertEquals(Float.floatToFloat16((x&1)==0 ? 1.25f : 1f),a.pixels[slot*CELL+(x%6)*FACE]);
        }
    }

    @Test void canceledClearCannotRestoreSupersededOrToroidallyAliasedData() {
        var a = new Atlas(new Domain(0,0,0,8));
        var old=a.pub.solve(true);
        a.dense(old,List.of(band(8,0,0,1,x->true,x->true),band(8,0,1,1,x->true,x->true)),0);
        a.pub.invalidate(true);
        var first=a.pub.solve(true);
        var rows=List.of(band(8,0,0,1,x->x<4,x->false),band(8,0,1,1,x->false,x->false));
        var canceled=new GiSparseTransfers(first,rows);
        canceled.drain(a.pub,1,1,1,a::upload,b->fail());
        assertFalse(canceled.complete());
        assertEquals(0,a.pub.validity(7),"fresh absent suffix was masked before stale data could be sampled");
        a.pub.domain(new Domain(4,0,0,8)); // x=0..3 physical slots now belong to x=8..11
        var current=a.pub.solve(false);
        var dropped=canceled.drain(a.pub,2,a::upload,b->fail());
        assertTrue(canceled.complete());
        assertEquals(0,dropped.writes());
        assertEquals(0,a.pub.validity(0));
        var empty=new GiSparseTransfers(current,List.of(band(8,0,1,3,x->false,x->false)));
        assertEquals(0,empty.drain(a.pub,2,a::upload,b->{}).writes());
        for(int x=0;x<8;x++)assertEquals(0,a.pub.validity(8+x));
    }

    @Test void reopeningIntermediatesCanOnlyLightPreviouslyBlackCellsOnce() {
        var domain = new Domain(-2, 0, 0, 8);
        var a = new Atlas(domain);
        var history = new GiDisplayHistory(8, SCRIPT_FADE);
        var old = a.pub.solve(false);
        var prior = band(8, 0, 0, 6, x -> x != 3, x -> x == 1);
        prior.texels()[CELL + 3] = Float.floatToFloat16(1); // x=1 has a black face and a lit exterior face
        var init = new GiSparseTransfers(old, List.of(prior));
        init.drain(a.pub, 0, a::upload, b -> {});
        var cut = new BitSet();
        cut.set(4);
        a.pub.geometryEdited(domain, cut);
        var open = a.pub.solve(false);
        var region = new BitSet();
        for (int x : new int[]{0, 1, 3, 4, 5}) region.set(x);
        var expected = new BitSet();
        for (int x : new int[]{0, 4, 5}) expected.set(x);
        assertEquals(expected, a.pub.beginReopening(open, region, 6, history));

        var primary = band(8, 0, 0, 0, x -> x != 1, x -> x != 4);
        var hints = new BitSet();
        hints.set(0, 5); // x=5 is eligible, but the worker supplied no estimate
        var first = new GiSparseTransfers(open, List.of(new Band(0, 0, 0, primary.texels(), hints)));
        a.writes.clear();
        assertEquals(1, first.drain(a.pub, 0, a::upload, b -> {}).cells());
        assertArrayEquals(new int[]{0,6,0,1}, a.writes.getFirst());
        assertEquals(255, a.pub.validity(7), "the mixed cell's absent placeholder cannot clear its mask");
        assertEquals(127, a.pub.validity(2), "an all-black intermediate must leave the revoked endpoint alone");
        short[] firstCell = Arrays.copyOfRange(a.pixels, 6 * CELL, 7 * CELL);
        var bounce = band(8, 0, 0, 1, x -> true, x -> x == 4);
        bounce.texels()[0] = Float.floatToFloat16(0.1f); // a later provisional estimate is lower than primary
        var second = new GiSparseTransfers(open, List.of(new Band(0, 0, 1, bounce.texels(), hints)));
        a.writes.clear();
        assertEquals(1, second.drain(a.pub, 1, a::upload, b -> {}).cells());
        assertArrayEquals(new int[]{4,2,0,1}, a.writes.getFirst());
        assertArrayEquals(firstCell, Arrays.copyOfRange(a.pixels, 6 * CELL, 7 * CELL));

        // All three selected cells now have light, but only x=5 still needs a first write.
        var higher = band(8, 0, 0, 2, x -> true, x -> true);
        var third = new GiSparseTransfers(open, List.of(new Band(0, 0, 2, higher.texels(), expected)));
        a.writes.clear();
        assertEquals(1, third.drain(a.pub, 1, a::upload, b -> {}).cells());
        assertArrayEquals(new int[]{5,3,0,1}, a.writes.getFirst());

        // The final must replace a provisional endpoint even if the worker certifies
        // equality against the pre-edit endpoint for that cell.
        var finalBand = new Band(0, 0, 6, prior.texels(), new BitSet());
        var tx = new GiSparseTransfers(open, List.of(finalBand));
        assertEquals(4, tx.drain(a.pub, 1, a::upload, b -> {}).cells(), "three early cells and one empty padding cell");
        assertEquals(0, a.pixels[6 * CELL]);
        assertEquals(0, a.pixels[2 * CELL + 4 * FACE]);
        var stale = new GiSparseTransfers(open, List.of(primary));
        a.pub.geometryEdited(domain, new BitSet());
        assertEquals(0, stale.drain(a.pub, 2, a::upload, b -> fail()).writes());
        var moved = new Domain(-1, 0, 0, 8);
        a.pub.domain(moved);
        var next = a.pub.solve(false);
        assertFalse(a.pub.reopeningPass(0), "a new domain has no old opening grants");
        assertThrows(IllegalArgumentException.class, () -> a.pub.beginReopening(open, region, 6, history));
        assertTrue(a.pub.fresh(next, 2));
    }

    @Test void onlyChangedOrRevokedCellsInACertifiedFinalBandUseTheRadianceBudget() {
        var domain = new Domain(-2, 0, 0, 8);
        var a = new Atlas(domain);
        var old = a.pub.solve(false);
        var prior = band(8, 0, 0, 6, x -> true, x -> true);
        a.dense(old, List.of(prior), 0);
        var revoke = new BitSet();
        revoke.set(2);
        a.pub.geometryEdited(domain, revoke);
        var current = a.pub.solve(false);
        var changed = new BitSet();
        changed.set(5);
        var next = new Band(0, 0, 6, prior.texels().clone(), changed);
        next.texels()[5 * CELL + 5 * FACE + 16] = Float.floatToFloat16(0.5f); // emission-only change
        var tx = new GiSparseTransfers(current, List.of(next));
        a.writes.clear();
        var sent = tx.drain(a.pub, 2, a::upload, b -> {});
        assertEquals(2, sent.cells());
        assertEquals(2, sent.writes());
        assertArrayEquals(new int[]{2,0,0,1}, a.writes.get(0));
        assertArrayEquals(new int[]{5,3,0,1}, a.writes.get(1));
        assertEquals(8, a.pub.coverage());
        assertEquals(Float.floatToFloat16(0.5f), a.pixels[3 * CELL + 5 * FACE + 16]);
    }

    @Test void localEditInterruptsAPartialTransferWithoutChangingRetainedTexels() {
        var domain = new Domain(0, 0, 0, 8);
        var a = new Atlas(domain);
        var first = a.pub.solve(false);
        a.dense(first, List.of(band(8, 0, 0, 6, x -> true, x -> true)), 0);
        a.pub.captureChanged();
        var replacement = a.pub.solve(true);
        var partial = new GiSparseTransfers(replacement,
            List.of(band(8, 0, 0, 6, x -> true, x -> false)));
        assertEquals(2, partial.drain(a.pub, 1, 2, 1, a::upload, b -> fail()).cells());
        short[] before = a.pixels.clone();
        var revoke = new BitSet();
        revoke.set(0);
        revoke.set(4);
        a.pub.geometryEdited(domain, revoke);
        assertEquals(0, partial.drain(a.pub, 2, a::upload, b -> fail()).writes());
        assertTrue(partial.complete());
        assertArrayEquals(before, a.pixels);
        assertEquals(6, a.pub.coverage());
        for (int i = 0; i < 8; i++) assertEquals(revoke.get(i) ? 127 : 255, a.pub.validity(i));
    }

    @Test void queuedSuffixOfExpiredSourceCannotEscapeThroughAReleasedMask() {
        var a = new Atlas(new Domain(0, 0, 0, 8));
        var first = a.pub.solve(true);
        var row = band(8, 0, 0, 2, x -> true, x -> true);
        var tx = new GiSparseTransfers(first, List.of(row));
        tx.drain(a.pub, 0, 2, 1, a::upload, b -> fail());
        a.pub.sourceChanged(1);
        long expires = 20_000_000_001L;
        a.pub.expire(expires);
        assertEquals(0, tx.drain(a.pub, expires, a::upload, b -> fail()).writes());
        assertTrue(tx.complete());
        a.uploadMask();
        for (byte status : a.visibleMask) assertEquals(0, status);
    }

    @Test void randomSparsePublicationsMatchTheDenseAtlasForAllCertifiedFaces() {
        var rng=new Random(412568);
        int size=8;
        var dom=new Domain(-3,3,-2,size);
        var dense=new Atlas(dom);
        var sparse=new Atlas(dom);
        for(int cycle=0;cycle<28;cycle++){
            if(cycle%4==0) {
                dom=new Domain(dom.x()+rng.nextInt(-3,4),dom.y(),dom.z()+rng.nextInt(-2,3),size);
                dense.pub.domain(dom); sparse.pub.domain(dom);
            }
            if(cycle%3==0){dense.pub.invalidate(true);sparse.pub.invalidate(true);}
            else if(cycle%3==1){dense.pub.sourceAdded(cycle);sparse.pub.sourceAdded(cycle);}
            else{dense.pub.sourceChanged(cycle);sparse.pub.sourceChanged(cycle);}
            var dt=dense.pub.solve(true);var st=sparse.pub.solve(true);
            for(int sweep:new int[]{0,2}) {
                var bands=new ArrayList<Band>();
                for(int y=0;y<size;y++)for(int z=0;z<size;z++) {
                    short[] data=new short[size*CELL];
                    for(int x=0;x<size;x++) {
                        if(rng.nextDouble()<.55)continue;
                        int face=rng.nextInt(6),at=x*CELL+face*FACE;
                        for(int k=0;k<FACE;k++)data[at+k]=Float.floatToFloat16(rng.nextInt(5));
                        data[at+3]=Float.floatToFloat16(1+rng.nextInt(4));
                    }
                    bands.add(new Band(y,z,sweep,data));
                }
                Collections.shuffle(bands,rng);
                dense.dense(dt,bands,cycle);
                var tx=new GiSparseTransfers(st,bands);
                while(!tx.complete()){
                    int maxCells=rng.nextInt(1,18),maxWrites=rng.nextInt(1,7);
                    var sent=tx.drain(sparse.pub,cycle,maxCells,maxWrites,sparse::upload,b->{});
                    assertTrue(sent.cells()<=maxCells&&sent.writes()<=maxWrites);
                }
                dense.uploadMask();
                sparse.uploadMask();
                for(int s=0;s<size*size*size;s++)for(int face=0;face<6;face++){
                    int geometry=dense.geometry(s,face);
                    assertEquals(geometry,sparse.geometry(s,face));
                    if(geometry>0) {
                        int at=s*CELL+face*FACE;
                        assertEquals(-1,Arrays.mismatch(dense.pixels,at,at+FACE,sparse.pixels,at,at+FACE));
                    }
                }
            }
        }
    }
}
