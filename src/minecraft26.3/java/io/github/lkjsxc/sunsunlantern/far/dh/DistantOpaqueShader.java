package io.github.lkjsxc.sunsunlantern.far.dh;

/** Inject per-fragment lighting into the Blaze3D opaque terrain shader. */
public final class DistantOpaqueShader {
    private DistantOpaqueShader() {}

    public static String apply(String source) {
        String tiled = "fragColor.rgb = mix(fragColor.rgb, clampedColor, tile.a);";
        String noise = "if (uNoiseEnabled";
        if (!source.contains(tiled) || !source.contains(noise)
            || !source.contains("fragColor = vertexColor;")) return null;
        return source.replace("void main()", """
            layout(location = 7) in vec3 lanternCoarseAlbedo;
            layout(location = 8) in vec2 lanternCoarseBlockSky;
            layout(location = 9) in vec3 lanternCoarsePosition;
            #include <sunsunlantern:mesh_light.glsl>
            #include <sunsunlantern:dh_normal.glsl>
            void main()""")
            // Keep the atlas sample before DH's distance and dither discards. Its mip
            // selection needs implicit derivatives. Carry the linear tint across the clip.
            .replace("fragColor = vertexColor;", """
                fragColor = vertexColor;
                if (!any(greaterThan(lanternCoarseBlockSky, vec2(0.0)))) fragColor.rgb = vec3(0.0);
                vec3 lanternTint = vec3(1.0);""")
            .replace("if (vTextureTileId != 0u)", "if (CoarseGrid.w <= 1 && vTextureTileId != 0u)")
            .replace(tiled, tiled + """

                        lanternTint = mix(vec3(1.0), tile.rgb * 2.0, tile.a);""")
            // Only surviving fragments need a receiver. Sampling at LOD vertices
            // instead would interpolate light through roofs on large quads.
            .replace(noise, """
                LanternReceiver lanternTile = LanternReceiver(LANTERN_MISSING, 0.0);
                vec3 lanternSolved = CoarseGrid.w == 6 ? vec3(0.0) : lanternCoarseValue(
                    lanternCoarseAlbedo, dhNormal(vNormalIndex),
                    lanternCoarsePosition, CoarseGrid.w, lanternTile);
                lanternSolved *= lanternTint;
                if (CoarseGrid.w != 0) {
                    fragColor.rgb = CoarseGrid.w <= 4 ? giToDisplay(lanternSolved) : lanternSolved;
                } else {
                    float lanternShown = lanternCoarseShown(lanternTile, lanternCoarsePosition);
                    if (lanternShown < 1.0) {
                        LanternMeshLight lanternMesh = lanternMeshLight(lanternCoarseAlbedo, dhNormal(vNormalIndex),
                            lanternCoarseBlockSky, lanternCoarsePosition);
                        lanternMesh.radiance *= lanternTint;
                        fragColor.rgb = lanternMeshDisplay(fragColor.rgb, lanternMesh, CoarseBeam.w);
                    }
                    if (lanternShown > 0.0) {
                        fragColor.rgb = mix(fragColor.rgb, lanternDisplay(lanternSolved, CoarseBeam.w), lanternShown);
                    }
                }
                if (CoarseGrid.w == 0 && uNoiseEnabled""");
    }
}
