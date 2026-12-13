package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.FarShadowField;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;

/**
 * Optional world data for the existing capture. Separate from the provider's render passes.
 * Each scene owns one reader at its detail. The height reader is independent of both archives.
 */
interface TerrainProvider {
    boolean enabled();
    /** May far geometry receive light in the outer resident ring that otherwise serves only rays? */
    default boolean residentReceivers() { return false; }
    /** A missing archive disables that detail without disabling far shadows. */
    Blocks blocks();
    Level cells(int level);
    /** A fresh handle for this world session, or null until it opens. Identity fences late reads. */
    Heights heights(ClientLevel client);

    record Window(CoarseScene.Bounds bounds) {
        // The server sends a disc. Include the corners of the resident square as well as the outer ring.
        boolean coversColumn(int x, int z) { return bounds.receiverColumn(x, z); }
    }

    /** A first attempt can unblock neighbouring tiles without certifying even one cell of air. */
    enum Availability {
        PENDING, ACKNOWLEDGED, WITHDRAWN, CAPTURED;

        static Availability of(Chunk read) {
            if (read == null) return PENDING;
            if (read.firstSection == read.lastSection) return ACKNOWLEDGED;
            return read.sections.isEmpty() ? WITHDRAWN : CAPTURED;
        }
    }

    /**
     * A completed read in 16-cell section coordinates. The reader drops tickets from prior worlds.
     * A zero-length range acknowledges a first attempt without replacing terrain. An empty list over
     * a nonempty range withdraws archive coverage. Known air always has an image with sky evidence.
     * An edit time is the observation in nanoTime units, or zero for an ordinary read. Transfer each
     * image at publication. No producer may mutate its 4096 cells (or packed equivalent), 256
     * column tops or shared arrays afterwards. Only sections inside the resident interval apply.
     */
    record Chunk(long ticket, int x, int z, int firstSection, int lastSection, long editTime,
                 List<CoarseScene.Image> sections) {
        public Chunk {
            sections = List.copyOf(sections);
            long length = (long) lastSection - firstSection;
            if (length < 0 || !sections.isEmpty() && sections.size() != length)
                throw new IllegalArgumentException("incomplete section range");
        }
        int firstIn(CoarseScene.Bounds bounds) { return Math.max(firstSection, bounds.y()); }
        int endIn(CoarseScene.Bounds bounds) { return (int) Math.min(lastSection, (long) bounds.y() + bounds.height()); }
    }

    interface Archive {
        /** Null while pending or refused. Readers retry refused requests on their own schedule. */
        Chunk poll();
    }

    interface Blocks extends Archive {
        int rings(int renderDistance);
        /** Returns whether the window changed. */
        boolean request(ClientLevel client, CoarseScene.Bounds bounds);
        Window window();
        boolean clear();
        String counts();
    }

    interface Level extends Archive {
        /** Outer and inner distances in blocks. A reach of zero disables this level. */
        int reach();
        int nearest();
        void request(ClientLevel client, CoarseScene.Bounds bounds);
        void clear();
    }

    interface Heights {
        int floor();
        int radiusBlocks();
        /**
         * Called on the height worker. A tile is 64 by 64 cells of 2^shift blocks. Return null on
         * refusal to preserve prior data and retry. An answered tile can have no standing surfaces.
         */
        HeightTile read(int shift, int tileX, int tileZ) throws Exception;
    }

    /** Immutable tops above the world's floor, x + 64*z, or {@link FarShadowField#NONE}. */
    final class HeightTile {
        private final float[] cells;

        /** Transfers ownership of the completed tile from the decoder. */
        HeightTile(float[] cells, int worldHeight) {
            // The two-byte GPU texture stores unsigned sixteenths of a block above the floor.
            if (cells.length != 64 * 64 || worldHeight <= 0 || worldHeight > 65535 / 16)
                throw new IllegalArgumentException("height tile dimensions");
            for (float top : cells)
                if (top != FarShadowField.NONE && !(top > 0 && top <= worldHeight))
                    throw new IllegalArgumentException("invalid standing top");
            this.cells = cells;
        }
        float top(int index) { return cells[index]; }
    }
}
