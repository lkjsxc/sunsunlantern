package io.github.lkjsxc.sunsunlantern.far.dh;

/** Inject per-fragment lighting into the Blaze3D opaque terrain shader. */
public final class DistantOpaqueShader {
    private DistantOpaqueShader() {}

    public static String apply(String source, boolean vulkan) {
        String tiled = "fragColor.rgb = mix(fragColor.rgb, clampedColor, tile.a);";
        String noise = "if (uNoiseEnabled";
        int start = source.indexOf("float viewDist = length(vertexWorldPos);");
        int end = source.indexOf(noise, start);
        if (start < 0 || end < 0 || !source.contains(tiled)
            || !source.contains("fragColor = vertexColor;")) return null;

        // Helpers supply texture derivatives at triangle edges but never write a pixel.
        // Only Vulkan gets the GLSL 4.50 built-in. Keep DH's original OpenGL profile.
        boolean skipHelpers = vulkan && source.startsWith("#version 330");
        if (skipHelpers) source = "#version 450" + source.substring("#version 330".length());
        String initialClip = skipHelpers ? "gl_HelperInvocation" : "false";

        // Decide coverage with DH's own distance and dither tests before lighting.
        // Delay discard until the atlas has sampled with intact mip derivatives.
        // This also keeps the sampled tile out of the receiver search's live registers.
        String clip = source.substring(start, end).replace("discard;", "lanternClip = true;");
        source = source.substring(0, start) + "if (lanternClip) discard;\n" + source.substring(end);
        return source.replace("void main()", """
            layout(location = 7) in vec3 lanternCoarseAlbedo;
            layout(location = 8) in vec2 lanternCoarseBlockSky;
            layout(location = 9) in vec3 lanternCoarsePosition;
            #include <sunsunlantern:mesh_light.glsl>
            #include <sunsunlantern:dh_normal.glsl>
            void main()""")
            // Sampling a large LOD quad at its vertices can interpolate light
            // through a roof. Resolve the same world-space field per fragment.
            .replace("fragColor = vertexColor;", "bool lanternClip = " + initialClip + ";\n" + clip + """
                fragColor = vertexColor;
                LanternReceiver lanternTile = LanternReceiver(LANTERN_MISSING, 0.0);
                vec3 lanternSolved = lanternClip || CoarseGrid.w == 6 ? vec3(0.0) : lanternCoarseValue(
                    lanternCoarseAlbedo, dhNormal(vNormalIndex),
                    lanternCoarsePosition, CoarseGrid.w, lanternTile);
                float lanternShown = !lanternClip && CoarseGrid.w == 0
                    ? lanternCoarseShown(lanternTile, lanternCoarsePosition) : 1.0;
                if (!any(greaterThan(lanternCoarseBlockSky, vec2(0.0)))) fragColor.rgb = vec3(0.0);
                LanternMeshLight lanternMesh = LanternMeshLight(vec3(0.0), 0.0);
                if (lanternShown < 1.0) {
                    lanternMesh = lanternMeshLight(lanternCoarseAlbedo, dhNormal(vNormalIndex),
                        lanternCoarseBlockSky, lanternCoarsePosition);
                }""")
            .replace("if (vTextureTileId != 0u)", "if (CoarseGrid.w <= 1 && vTextureTileId != 0u)")
            .replace(tiled, tiled + """

                        lanternMesh.radiance *= mix(vec3(1.0), tile.rgb * 2.0, tile.a);
                        lanternSolved *= mix(vec3(1.0), tile.rgb * 2.0, tile.a);""")
            .replace(noise, """
                if (CoarseGrid.w != 0) {
                    fragColor.rgb = CoarseGrid.w <= 4 ? giToDisplay(lanternSolved) : lanternSolved;
                } else {
                    fragColor.rgb = lanternMeshDisplay(fragColor.rgb, lanternMesh, CoarseBeam.w);
                    if (lanternShown > 0.0) {
                        fragColor.rgb = mix(fragColor.rgb, lanternDisplay(lanternSolved, CoarseBeam.w), lanternShown);
                    }
                }
                if (CoarseGrid.w == 0 && uNoiseEnabled""");
    }
}
