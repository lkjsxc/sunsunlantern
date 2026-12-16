package io.github.lkjsxc.sunsunlantern.far.dh;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class DistantOpaqueShaderTest {
    private static final String FRAGMENT = """
        #version 330
        void main() {
            fragColor = vertexColor;
            if (vTextureTileId != 0u) {
                vec4 tile = texture(uBlockAtlas, uv);
                vec3 clampedColor = clamp(fragColor.rgb * (tile.rgb * 2.0), 0.0, 1.0);
                fragColor.rgb = mix(fragColor.rgb, clampedColor, tile.a);
            }
            float viewDist = length(vertexWorldPos);
            if (uDitherDhRendering) {
                if (fadeStep <= worldNoise) discard;
            } else if (viewDist < uClipDistance) discard;
            if (uNoiseEnabled && vTextureTileId == 0u) applyNoise(fragColor, viewDist);
        }
        """;

    @Test void skipLightingOnClippedFragmentsButPreserveAtlasDerivatives() {
        String shader = DistantOpaqueShader.apply(FRAGMENT, false);
        assertNotNull(shader);
        int offset = 0;
        for (String step : new String[]{
            "bool lanternClip = false;", "float viewDist = length(vertexWorldPos);",
            "if (fadeStep <= worldNoise) lanternClip = true;", "if (viewDist < uClipDistance) lanternClip = true;",
            "lanternClip || CoarseGrid.w == 6 ?", "lanternCoarseValue(",
            "!lanternClip && CoarseGrid.w == 0", "lanternCoarseShown(", ": 1.0;",
            "fragColor.rgb = vec3(0.0)", "if (lanternShown < 1.0)", "lanternMeshLight(",
            "CoarseGrid.w <= 1 && vTextureTileId != 0u", "texture(uBlockAtlas, uv)",
            "mix(fragColor.rgb, clampedColor, tile.a)", "lanternMesh.radiance *= mix(", "lanternSolved *= mix(",
            "if (lanternClip) discard;", "giToDisplay(lanternSolved)", "lanternMeshDisplay(",
            "lanternDisplay(lanternSolved", "CoarseGrid.w == 0 && uNoiseEnabled", "applyNoise("
        }) {
            int index = shader.indexOf(step, offset);
            assertTrue(index >= offset, step);
            offset = index + step.length();
        }
        assertEquals(shader.indexOf("discard;"), shader.lastIndexOf("discard;"));
    }

    @Test void vulkanHelpersStillSupplyTheSameAtlasDerivatives() {
        String original = DistantOpaqueShader.apply(FRAGMENT, false);
        String vulkan = DistantOpaqueShader.apply(FRAGMENT, true);
        assertTrue(original.startsWith("#version 330"));
        assertTrue(vulkan.startsWith("#version 450"));
        assertTrue(vulkan.contains("bool lanternClip = gl_HelperInvocation;"));
        assertEquals(original.replace("#version 330", "#version 450")
            .replace("bool lanternClip = false;", "bool lanternClip = gl_HelperInvocation;"), vulkan);
        String other = FRAGMENT.replace("#version 330", "#version 410");
        assertEquals(DistantOpaqueShader.apply(other, false), DistantOpaqueShader.apply(other, true));
    }

    @Test void leaveAnUnknownProviderLayoutAlone() {
        assertNull(DistantOpaqueShader.apply(FRAGMENT.replace("float viewDist", "float depth"), true));
        assertNull(DistantOpaqueShader.apply(FRAGMENT.replace("uNoiseEnabled", "noise"), true));
    }
}
