package io.github.lkjsxc.sunsunlantern.shadow;

import io.github.lkjsxc.sunsunlantern.core.FarShadowField;
import java.util.Arrays;
import java.util.BitSet;

/** Worker scratch for raw floor-relative spans in any order. Air must be explicit too. */
final class ArchiveColumn {
    private final int height;
    private final BitSet covered;
    private int[] solid = new int[32];
    private int count, total;
    private boolean invalid;

    ArchiveColumn(int height) {
        if (height <= 0 || height > 65535 / 16) throw new IllegalArgumentException("world height");
        this.height = height;
        covered = new BitSet(height);
    }

    void reset() {
        covered.clear();
        count = total = 0;
        invalid = false;
    }

    /** A missing mapping invalidates the column even if other spans alone would form a hill. */
    boolean add(int bottom, int length, boolean mapped, boolean opaque) {
        if (invalid || !mapped || bottom < 0 || length <= 0 || bottom > height - length) {
            invalid = true;
            return false;
        }
        int top = bottom + length;
        int next = covered.nextSetBit(bottom);
        if (next >= 0 && next < top) {
            invalid = true;
            return false;
        }
        covered.set(bottom, top);
        total += length;
        if (opaque) {
            if (2 * count == solid.length) solid = Arrays.copyOf(solid, solid.length * 2);
            solid[2 * count] = bottom;
            solid[2 * count++ + 1] = top;
        }
        return true;
    }

    boolean complete() { return !invalid && total == height; }

    /** Missing evidence cannot cast a shadow. This says nothing about sky or receiver availability. */
    float standingTop() {
        return complete() && count > 0 ? FarShadowField.standingTop(solid, count) : FarShadowField.NONE;
    }
}
