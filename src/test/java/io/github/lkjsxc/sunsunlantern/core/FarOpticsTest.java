package io.github.lkjsxc.sunsunlantern.core;

import static io.github.lkjsxc.sunsunlantern.core.FarOptics.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class FarOpticsTest {
    @Test void nativeFogRemainsUntilEveryInputIsAvailable() {
        assertFalse(canHaze(HAZE, null, true));
        for (var alpha : Alpha.values()) {
            assertEquals(alpha != Alpha.UNKNOWN, canHaze(HAZE, alpha, true));
            assertFalse(canHaze(HAZE, alpha, false));
            for (int bit : new int[]{FAR_COLOR, FAR_DEPTH, FOG_REPLACEMENT, COMPOSITE_ORDER}) {
                assertFalse(canHaze(HAZE & ~bit, alpha, true));
            }
        }
        for (int bit : new int[]{FAR_WATER_MASK, FAR_WATER_SURFACE, OPAQUE_SNAPSHOT, COMPOSITE_ORDER}) {
            assertFalse(has(WATER & ~bit, WATER));
        }
        assertFalse(has(WATER | HAZE, FINAL_DEPTH));
    }

    @Test void capturedClipRangeIsIndependentOfTheDepthDirection() {
        for (var range : DepthRange.values()) {
            float nearClip = range == DepthRange.ZERO_TO_ONE ? 0 : -1;
            assertEquals(nearClip, range.bias);
            assertEquals(1, range.scale + range.bias);
            assertEquals((1 + nearClip) / 2, 0.5f * range.scale + range.bias);
        }
    }

    // Check the actual display shader/blend factors along with the numeric oracle.
    private static String source(String path) throws Exception {
        return Files.readString(Path.of("../../src/minecraft26.3").resolve(path));
    }

    private static String shader(String path) throws Exception {
        return source("resources/assets/sunsunlantern/shaders/" + path);
    }

    @Test void overlayPreservesCoverageForStraightAndPremultipliedColor() throws Exception {
        String pipeline = source("java/io/github/lkjsxc/sunsunlantern/atmosphere/AtmosphereRenderer.java");
        assertTrue(pipeline.contains("premultiplied ? BlendFactor.DST_ALPHA : BlendFactor.SRC_ALPHA"));
        assertTrue(pipeline.contains("BlendFactor.ONE_MINUS_SRC_ALPHA"));
        assertTrue(pipeline.contains("ColorTargetState.WRITE_COLOR"));
        assertTrue(shader("core/atmosphere.fsh").contains("vec4(haze.rgb * haze.a, haze.a)"));
        for (double alpha : new double[]{0, 0.125, 0.7, 1}) {
            for (double trans : new double[]{0, 0.25, 0.9, 1}) {
                double src = 0.31, air = 0.78, opacity = 1 - trans;
                double straight = opacity * air + trans * src;
                double premultiplied = alpha * (opacity * air) + trans * (alpha * src);
                assertEquals(alpha * straight, premultiplied, 1e-12);
            }
        }
    }

    @Test void cacheEdgeConvergesToSharedTransportRadiance() throws Exception {
        String diffuse = shader("include/gi_terrain.glsl");
        assertTrue(diffuse.contains("LanternReceiver(LANTERN_SOLVED, lanternDomainCollar(world, size))"));
        assertTrue(diffuse.contains("world - GiCollarBefore.xyz"));
        assertTrue(diffuse.contains("world - GiCollarAfter.xyz"));
        assertTrue(diffuse.contains("smoothstep(0.0, LANTERN_EDGE_BLOCKS, min(edge.x, min(edge.y, edge.z)))"));
        String terrain = source("java/io/github/lkjsxc/sunsunlantern/mixin/WaterShaderSourceMixin.java");
        assertTrue(terrain.contains("lanternDiffuse(albedo, nearField)"));
        assertTrue(terrain.contains("lanternReceiverDisplay(albedo, coarseNormal, color.rgb, gi, nearField)"));
        assertTrue(diffuse.contains("smoothstep(float(size) * LANTERN_FULL_RADIUS, float(size) * LANTERN_FAR_RADIUS, radius)"));
        double last = 0.25;
        for (int i = -64; i <= 256; i++) {
            double edge = i / 64.0;
            double t = Math.clamp(edge / 3, 0, 1);
            double w = t * t * (3 - 2 * t);
            double value = (1 - w) * 0.25 + w * 0.90;
            assertTrue(value >= last - 1e-12 && value - last < 0.006);
            if (edge <= 0) assertEquals(0.25, value);
            if (edge >= 3) assertEquals(0.90, value);
            last = value;
        }
    }

    @Test void enabledTiersUseIdenticalOpticalBoundaryAndOffIsBypass() throws Exception {
        assertEquals(DiffuseTier.OFF, tier(false, true));
        assertEquals(DiffuseTier.FAST, tier(true, false));
        assertEquals(DiffuseTier.FULL, tier(true, true));
        String near = source("java/io/github/lkjsxc/sunsunlantern/mixin/WaterShaderSourceMixin.java");
        String far = source("java/io/github/lkjsxc/sunsunlantern/mixin/dh/DistantHorizonsTerrainShaderMixin.java");
        String entity = source("java/io/github/lkjsxc/sunsunlantern/shadow/EntityShaderSource.java");
        String mesh = shader("include/mesh_light.glsl");
        for (String adapter : new String[]{near, entity, far}) {
            assertTrue(adapter.contains("#include <sunsunlantern:mesh_light.glsl>"));
        }
        assertTrue(entity.contains("lanternReceiverDisplay(lanternBase, lanternFacing,"));
        assertTrue(mesh.contains("radiance = mix(coarse, gi, nearField.shown)"));
        assertTrue(mesh.contains("lanternDisplay(radiance, GiBeam.w)"));
        assertTrue(mesh.contains("if (nearField.state == LANTERN_REVOKED) return vec3(0.0);"));
        assertTrue(mesh.contains("if (tile.state != LANTERN_SOLVED) return before;"));
        assertTrue(far.contains("lanternCoarsePosition, CoarseGrid.w, lanternTile)"));
        assertTrue(far.contains("lanternMesh = lanternMeshLight("));
        assertTrue(far.contains("lanternMesh.radiance *= mix("));
        assertTrue(far.contains("mix(fragColor.rgb, lanternDisplay(lanternSolved, CoarseBeam.w), lanternShown)"));
        String defines = source("java/io/github/lkjsxc/sunsunlantern/shadow/DiffuseShaderDefines.java");
        assertTrue(defines.contains("FarOptics.EDGE_BLOCKS"));
        assertTrue(defines.contains("FarOptics.FULL_RADIUS"));
        assertTrue(defines.contains("FarOptics.FAR_RADIUS"));
        var coarse = new float[3];
        var blended = new float[3];
        for (var profile : new DiffuseTier[]{DiffuseTier.FAST, DiffuseTier.FULL}) {
            for (float gain : new float[]{0.0625f, 1, 16}) {
                assertNotEquals(DiffuseTier.OFF, profile);
                for (int radius = 0; radius <= 32; radius++) {
                    double w = coverage(32, 6, radius);
                    if (radius <= 8) assertEquals(1, w);
                    if (radius >= 16) assertEquals(0, w);
                    if (radius > 0) assertTrue(w <= coverage(32, 6, radius-1));
                    assertEquals(0, coverage(32, 0, radius));
                    ToneMapping.toDisplay(0.25f, 0.5f, 0.125f, gain, coarse, 0);
                    ToneMapping.toDisplay((float)(0.25+0.75*w), (float)(0.5+0.5*w),
                        (float)(0.125+0.875*w), gain, blended, 0);
                    if (radius >= 16) assertArrayEquals(coarse, blended);
                }
            }
        }
    }

    @Test void aNewReceiverReplacesOnlyTheUncoveredMeshAndCanSettleAtBlack() throws Exception {
        String coarse = shader("include/coarse_diffuse.glsl");
        String nearShader = shader("include/gi_terrain.glsl");
        assertTrue(nearShader.contains("receiver = LanternReceiver(LANTERN_PENDING, 0.0);"));
        assertTrue(coarse.contains("pending ? LANTERN_PENDING : LANTERN_MISSING"));
        assertTrue(coarse.contains("LanternReceiver(LANTERN_SOLVED, lanternCoarseAppearance)"));
        assertTrue(coarse.contains("lanternCoarseAppearance = appearance;"));
        assertTrue(coarse.contains("if ((flags & 128) != 0) return (flags & 15) != 0;"));
        String mesh = shader("include/mesh_light.glsl");
        assertTrue(mesh.contains("mix(before, lanternDisplay(radiance, GiBeam.w), tile.shown)"));
        // Both ends include the same near contribution. A zero-valued
        // completed table must still displace the mesh at full appearance.
        float[] rgb = new float[3];
        float nativeColor = 0.85f;
        for (float near : new float[]{0, 0.25f, 1}) {
            ToneMapping.toDisplay(0.36f, 0.36f, 0.36f, 1, rgb, 0);
            float before = nativeColor * (1 - near) + near * rgb[0];
            ToneMapping.toDisplay(near * 0.36f, near * 0.36f, near * 0.36f, 1, rgb, 0);
            float after = rgb[0];
            float last = before;
            for (int i = 0; i <= 100; i++) {
                float w = i / 100f;
                float value = before * (1 - w) + after * w;
                assertTrue(Math.abs(value - last) <= 0.010001);
                if (i == 0 || near == 1) assertEquals(before, value, 1e-6);
                last = value;
            }
            if (near == 0) assertEquals(0, last);
        }
    }
}
