package io.github.lkjsxc.sunsunlantern;

public enum InspectionLayer {
    COLOR, SOURCE, DIRECT, BOUNCE1, BOUNCE2, SKY_VISIBILITY, FOG, BLOCKERS;

    private static InspectionLayer current = COLOR;
    public static InspectionLayer current() { return current; }
    public void select() { current = this; }
}
