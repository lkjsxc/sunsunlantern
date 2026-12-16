package io.github.lkjsxc.sunsunlantern.far.dh;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class DistantOpaqueShaderTest {
    private static final String FRAGMENT = """
        void main() {
            fragColor = vertexColor;
            if (vTextureTileId != 0u) {
                vec4 tile = texture(uBlockAtlas, uv);
                vec3 clampedColor = clamp(fragColor.rgb * (tile.rgb * 2.0), 0.0, 1.0);
                fragColor.rgb = mix(fragColor.rgb, clampedColor, tile.a);
            }
            if (uDitherDhRendering) {
                if (fadeStep <= worldNoise) discard;
            } else if (viewDist < uClipDistance) discard;
            if (uNoiseEnabled && vTextureTileId == 0u) applyNoise(fragColor, viewDist);
        }
        """;

    @Test void sampleAtlasBeforeClippingAndLightOnlySurvivorsBeforeNoise() {
        String shader = DistantOpaqueShader.apply(FRAGMENT);
        assertNotNull(shader);
        int offset = 0;
        for (String step : new String[]{
            "fragColor.rgb = vec3(0.0)", "vec3 lanternTint = vec3(1.0)",
            "CoarseGrid.w <= 1 && vTextureTileId != 0u", "texture(uBlockAtlas, uv)",
            "mix(fragColor.rgb, clampedColor, tile.a)", "lanternTint = mix(vec3(1.0), tile.rgb * 2.0, tile.a)",
            "discard;", "discard;", "lanternCoarseValue(", "lanternSolved *= lanternTint",
            "giToDisplay(lanternSolved)", "lanternCoarseShown(", "lanternMeshLight(",
            "lanternMesh.radiance *= lanternTint", "lanternMeshDisplay(", "lanternDisplay(lanternSolved",
            "CoarseGrid.w == 0 && uNoiseEnabled", "applyNoise("
        }) {
            int index = shader.indexOf(step, offset);
            assertTrue(index >= offset, step);
            offset = index + step.length();
        }
        assertEquals(shader.indexOf("lanternCoarseValue("), shader.lastIndexOf("lanternCoarseValue("));
    }
}
