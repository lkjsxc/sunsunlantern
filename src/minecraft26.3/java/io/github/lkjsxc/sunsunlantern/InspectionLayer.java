package io.github.lkjsxc.sunsunlantern;

public enum InspectionLayer {
    // BEAM, SKY and LAMPS show the solved light by its source: shader layers 1 to 3.
    COLOR, SOURCE, BEAM, SKY, LAMPS, SKY_VISIBILITY, FOG, BLOCKERS, FALLBACK;

    private static InspectionLayer current = COLOR;
    public static InspectionLayer current() { return current; }
    public void select() { current = this; }
}
