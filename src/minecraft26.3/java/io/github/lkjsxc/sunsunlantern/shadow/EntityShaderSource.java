package io.github.lkjsxc.sunsunlantern.shadow;

/** Rewrites the stock entity shader so that an entity or a block entity shows the light of the
 * receivers around it: the texture, the tint and the hurt overlay stay, the lightmap and the two
 * fixed lights are replaced. Returns null when the stock source no longer has the lines edited. */
public final class EntityShaderSource {
    private static final String MAIN = "void main() {";
    private static final String COORDINATE = "    texCoord0 = UV0;";
    private static final String SHADED = "    color *= faceVertexColor * ColorModulator;";
    private static final String FINAL = "    fragColor = calculateFinalColor(color);";

    public static String patch(String source, boolean vertex) {
        if (!source.contains(MAIN)) return null;
        if (vertex) {
            if (!source.contains(COORDINATE)) return null;
            return source.replace(MAIN, """
                layout(location = 8) out vec3 lanternGiPosition;
                layout(location = 9) out vec2 lanternBlockSky;
                layout(location = 10) out vec3 lanternMaterialTint;
                """ + MAIN).replace(COORDINATE, COORDINATE + """

                    // Entity vertices arrive relative to the camera in world axes.
                    lanternGiPosition = Position;
                    lanternBlockSky = clamp(vec2(UV2) / 240.0, 0.0, 1.0);
                    lanternMaterialTint = Color.rgb;
                """);
        }
        if (!source.contains(SHADED) || !source.contains(FINAL)) return null;
        return source.replace(MAIN, """
            #include <sunsunlantern:gi_terrain.glsl>

            // The stock glint and fog, without the lightmap.
            vec4 lanternEntityFinal(vec4 color, bool fog) {
                #ifdef GLINT
                vec4 glintColor = GlintAlpha * texture(GlintSampler, texCoordGlint);
                color.rgb += glintColor.rgb * glintColor.rgb;
                #endif
                return fog ? apply_fog(color, sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart,
                    FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor) : color;
            }

            """ + MAIN)
            .replace(SHADED, "    vec4 lanternAlbedo = color * vec4(lanternMaterialTint, faceVertexColor.a) * ColorModulator;\n"
                + SHADED)
            .replace(FINAL, """
                    if (GiOptions.y != 0) {
                        fragColor = calculateFinalColor(color);
                        return;
                    }
                    #ifdef GLINT
                    lanternAlbedo.a = max(lanternAlbedo.a, GlintAlpha);
                    #endif
                    vec3 lanternBase = lanternAlbedo.rgb;
                    #ifndef NO_OVERLAY
                    lanternBase = mix(overlayColor.rgb, lanternBase, overlayColor.a);
                    #endif
                    vec3 lanternFacing = normalize(cross(dFdx(lanternGiPosition), dFdy(lanternGiPosition)));
                    if (dot(lanternFacing, lanternGiPosition) > 0.0) lanternFacing = -lanternFacing;
                    float coverage;
                    vec3 normal;
                    vec3 gi = lanternDiffuse(lanternBase, coverage, normal);
                    vec3 radiance = gi;
                    bool useMesh = false;
                    if (coverage < 1.0) {
                        vec3 coarse = lanternCoarseValue(lanternBase, lanternFacing, lanternGiPosition, 0, useMesh);
                        if (!useMesh) radiance = mix(coarse, gi, coverage);
                    }
                    vec3 displayed = lanternDisplay(radiance, GiBeam.w);
                    if (useMesh) {
                        // No receiver near: the stock light stays, as on terrain the mesh's own does.
                        vec3 stock = color.rgb;
                        #ifndef NO_OVERLAY
                        stock = mix(overlayColor.rgb, stock, overlayColor.a);
                        #endif
                        stock *= lightMapColor.rgb;
                        float nightWeight = lanternMeshNightWeight(lanternBlockSky);
                        if (nightWeight > 0.0) {
                            vec3 night = lanternMeshNight(lanternBase, lanternFacing, lanternBlockSky.y);
                            stock = mix(stock, lanternDisplay(night, GiBeam.w), nightWeight);
                        }
                        displayed = mix(stock, displayed, coverage);
                    }
                    vec4 mapped = vec4(displayed, color.a);
                    bool nativeFog = GiOptions.w != 0 || any(greaterThan(displayed, vec3(0.0)));
                    fragColor = coverage < 1.0 && nativeFog
                        ? mix(lanternEntityFinal(mapped, true), lanternEntityFinal(mapped, false), coverage)
                        : lanternEntityFinal(mapped, false);
                """);
    }

    private EntityShaderSource() {}
}
