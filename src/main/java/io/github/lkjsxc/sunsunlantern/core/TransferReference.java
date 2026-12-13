package io.github.lkjsxc.sunsunlantern.core;

import java.nio.IntBuffer;

/** Addresses one row in one immutable graph root. Generation is an unsigned word.
 * Retire the entire root before wrap, including any readers still in flight. */
public record TransferReference(int slot, int generation) {
    public TransferReference {
        if (slot < 0) throw new IllegalArgumentException("negative pool slot");
    }

    public TransferReference reuse() {
        if (generation == -1) throw new IllegalStateException("retire generation space");
        return new TransferReference(slot, generation + 1);
    }

    public void write(IntBuffer words) { words.put(slot).put(generation); }

    public static TransferReference read(IntBuffer words) {
        return new TransferReference(words.get(), words.get());
    }
}
