package io.github.lkjsxc.sunsunlantern.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class FarShadowFieldTest {
    private static final int SIZE = 64;

    private static float[] plain(float height) {
        float[] tops = new float[SIZE * SIZE];
        Arrays.fill(tops, height);
        return tops;
    }

    @Test
    void aWallShadesTheGroundAwayFromTheSunAsFarAsItsHeightReaches() {
        float[] tops = plain(64);
        for (int z = 0; z < SIZE; z++) tops[40 + SIZE * z] = 96;
        float[] shadow = new float[tops.length];
        // The Sun in the east, 45 degrees up: a 32-block wall of 4-block cells shades 8 cells west of it.
        FarShadowField.shadow(tops, SIZE, 4, 1, 1, 0, shadow);
        assertFalse(FarShadowField.lit(shadow, SIZE, 39, 20, 64));
        assertFalse(FarShadowField.lit(shadow, SIZE, 33, 20, 64));
        assertTrue(FarShadowField.lit(shadow, SIZE, 31, 20, 64));
        assertTrue(FarShadowField.lit(shadow, SIZE, 45, 20, 64));
        // The wall's own top and the air above the shadow are lit.
        assertTrue(FarShadowField.lit(shadow, SIZE, 40, 20, 96));
        assertEquals(96 - 4, shadow[39 + SIZE * 20], 1.0e-3);
        assertTrue(FarShadowField.lit(shadow, SIZE, 39, 20, 93));
    }

    @Test
    void theShadowFollowsADiagonalSun() {
        float[] tops = plain(0);
        tops[32 + SIZE * 32] = 40;
        float[] shadow = new float[tops.length];
        // South-east of the pillar is toward the Sun; its shadow runs north-west.
        FarShadowField.shadow(tops, SIZE, 1, 1, 0.5, 1, shadow);
        assertFalse(FarShadowField.lit(shadow, SIZE, 22, 22, 0));
        assertTrue(FarShadowField.lit(shadow, SIZE, 42, 42, 0));
        assertTrue(FarShadowField.lit(shadow, SIZE, 22, 42, 0));
        // Along z too, with the Sun north.
        FarShadowField.shadow(tops, SIZE, 1, 0.2, 1, -1, shadow);
        assertFalse(FarShadowField.lit(shadow, SIZE, 31, 37, 0));
        assertTrue(FarShadowField.lit(shadow, SIZE, 32, 27, 0));
    }

    @Test
    void unknownCellsAndALowOrOverheadSunCastNothing() {
        float[] tops = plain(FarShadowField.NONE);
        for (int z = 0; z < SIZE; z++) tops[10 + SIZE * z] = 64;
        float[] shadow = new float[tops.length];
        FarShadowField.shadow(tops, SIZE, 4, -1, 0.3, 0.2, shadow);
        // Toward the Sun of the known strip nothing is known: the strip is lit.
        for (int z = 0; z < SIZE; z++) assertTrue(FarShadowField.lit(shadow, SIZE, 10, z, 64));
        tops = plain(64);
        tops[5 + SIZE * 5] = 200;
        FarShadowField.shadow(tops, SIZE, 4, 0, 1, 0, shadow);
        for (float value : shadow) assertEquals(FarShadowField.NONE, value);
        FarShadowField.shadow(tops, SIZE, 4, 1, 0, 0, shadow);
        for (float value : shadow) assertEquals(FarShadowField.NONE, value);
    }

    @Test
    void whatFloatsIsLeftOutOfAColumnAndWhatStandsIsKept() {
        // Ground to 62, a platform with a house on it from 148 to 160.
        assertEquals(62, FarShadowField.standingTop(new int[] {148, 160, -64, 62}, 2));
        assertEquals(62, FarShadowField.standingTop(new int[] {-64, 62, 148, 152, 152, 160}, 3));
        // Leaves four blocks over the ground, and a canopy ten blocks over it.
        assertEquals(72, FarShadowField.standingTop(new int[] {-64, 64, 68, 72}, 2));
        assertEquals(80, FarShadowField.standingTop(new int[] {-64, 64, 74, 80}, 2));
        // A hill over a cave eight blocks high, and over a hall thirty high under a roof of twenty.
        assertEquals(90, FarShadowField.standingTop(new int[] {-64, 20, 28, 90}, 2));
        assertEquals(90, FarShadowField.standingTop(new int[] {-64, 40, 70, 90}, 2));
        // A platform over a hill over a cave.
        assertEquals(90, FarShadowField.standingTop(new int[] {28, 90, 200, 204, -64, 20}, 3));
        // A hollow house on a platform in the air: roof, room, floor, and the sea far below.
        assertEquals(63, FarShadowField.standingTop(new int[] {174, 175, 158, 160, -64, 63}, 3));
        // The same house on the ground stands, and so does a thin roof on a house 16 high.
        assertEquals(175, FarShadowField.standingTop(new int[] {174, 175, -64, 160}, 2));
        assertEquals(81, FarShadowField.standingTop(new int[] {80, 81, -64, 64}, 2));
        // A thin roof over a deep hall is taken for a floating thing.
        assertEquals(40, FarShadowField.standingTop(new int[] {-64, 40, 70, 75}, 2));
        assertEquals(70, FarShadowField.standingTop(new int[] {-64, 70}, 1));
        assertEquals(Integer.MIN_VALUE, FarShadowField.standingTop(new int[0], 0));
    }
}
