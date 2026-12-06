# Meadow capture on Minecraft 26.3

Use the progressive software harness with its copied seeded world, 960 × 540 Vulkan lavapipe, Sodium and DH. The plan builds the same 32 × 32 platform at Y=160 in each biome arm. Plains, swamp and badlands have separate X offsets (0, 64 and 128). The roof covers local X=0–15 six blocks above the grass surface. Time is frozen at 6000, weather is clear and random ticks are disabled for farmland, snow and grass. Crossed plants sit on alternating meadow cells. A trench exposes grass sides. The rows across the shade line include dirt path, moist farmland, one snow layer, full controls, stone and white concrete.

Run from the repository root. `HARNESS` is the integration seat’s existing progressive `harness` directory containing `run.sh` and `capture.jar`. `PRIVATE` is a private directory for new measurement artifacts. Each run name must be new. If an older harness classpath points to a relocated library tree, supply `--libraries` with its matching 26.3 libraries when making the test JAR.

```sh
source "$HARNESS/toolchain.sh"
python3 tools/grass/mask_jar.py --runtime "$HARNESS/../runtime/26.3" "$JAR_26_3" "$PRIVATE/meadow-test.jar"
for biome in plains swamp badlands; do
    for arm in full fast off; do
        bash tools/grass/capture.sh "$HARNESS" "$PRIVATE/meadow-test.jar" "baseline-$biome-$arm" "$biome" "$arm"
    done
done
python3 tools/grass/measure.py --complete --out "$PRIVATE/baseline" "$HARNESS"/../captures/baseline-{plains,swamp,badlands}-{full,fast,off}
```

An abbreviated smoke run uses `GRASS_POSES=oblique-meadow`. `GRASS_POSES='oblique eye down'` selects the three main pose families. Each family has a fixed meadow and strip view so nearby subjects fit in the window of fully weighted GI. Separate plane poses observe one isolated blade plane on each side of the shade line. The optional fourth biome, `snowy_plains`, repeats the same fixture at X=192. It is outside the required three-biome matrix. A harness timeout can be handled by running disjoint pose selections in individually named game directories and passing those directories together. The optional `SUNSUN_FIXED_EXPOSURE=1` harness probe holds exposure constant for a second diagnostic. Record whether it was used and keep it consistent across arms.

The test JAR contains the normal production terrain lighting. Its blockers inspection output is replaced only for this fixture. The mask classifies live fragments by world position and face geometry after the native alpha discard, before GI tests the receiver. A black short-grass pixel in the direct layer therefore has a measurable ID. Other layers keep the production shader calculation. Two unused full cubes have the exact vanilla top sprite of dirt path or moist farmland applied through test-only block model resources. At the first in-world client tick the capture-only verifier records the upward quad’s actual baked sprite and height for the inset and full block. Only a matching runtime receipt enables its full-control measurements; templates made without `--runtime` leave those contrasts NA. Their solver donor materials remain terracotta. Snow uses an ordinary snow block control. Keep the generated test JAR private and use the unmodified JAR for performance or recorder-off equivalence.

Full and Fast runs use the same Full settings for direct sunlight and other effects and independently select solver quality. The Off arm changes the saved bounce setting to false in the copied world. The optional JVM legacy path would exercise a different configuration. The generator can also emit its TSV without starting Minecraft.

```sh
GRASS_BIOME=plains GRASS_ARM=full python3 tools/grass/plan.py > meadow-proof.tsv
```

The reducer checks the screenshot's recorded camera position, biome, teleport pose, bounce setting, convergence and tier. New captures disable chat in the copied client options. On the original 960 × 540 visible-chat smoke, the calibrated exclusion also removes x<700 and y≥300 where command feedback fades. Two masks surround the layer sequence. Changes to their geometry reject the capture. For GI Off it uses the aligned Full mask. It counts exact interior ID pixels, strips the crosshair and HUD margins, excludes unmapped background and removes the roof edge and the camera-distance/cache-border blend. A roofed sample means the west half at fixed noon; the outer three columns toward the tilted beam's exit are excluded. The open and roofed crop selections are geometric, allowing their observed direct lighting to be checked independently.

`grass-means.tsv` records visible pixel count, mean linear display RGB, luminance and CIE xy per view, biome, arm, layer, light and subject. Individual views with no visible subject produce count zero and NA. The aggregate oblique, eye and down rows pool their two registered views, weighted by pixel count. These are means over visible pixels after sRGB decoding, including normal texture variation and any active tone mapping. Source/direct/bounce1 come from their own inspection transfers; none of these captures reconstructs pre-display HDR once a channel clips. The fern and flower cohorts stay separate from the short-grass hue test. The grass-side upper band isolates the top fifth of the visible vertical face without claiming every texel there belongs to the biome overlay.

`grass-ratios.tsv` includes plant/bare, bare/white, bare/stone and geometry/control ratios plus chromaticity distances. `grass-contrasts.tsv` compares plant/bare across sun and shade, Full/Fast to Off, and the same isolated plane from two viewpoints using absolute difference over the two-view mean. Supply `--baseline BASELINE/grass-means.tsv` for changes in bare grass, stone and white concrete. NA represents missing pixels, zero denominator or undefined black chromaticity. No hypothesis passes on an NA. Ordinary pixel count is not a count of independent world samples. This fixture makes no timing or sealed-room claim.

Focused checks use `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tools/grass`. The scripts require Python 3.11+, NumPy and Pillow, as provided by the software harness.

## Registered blade and exchanged strip positions

The full-silhouette front/back metric includes every tagged screen pixel on the chosen physical blade. Run the following supplemental comparison to resample corresponding pieces of that blade. Make a new test JAR from the current fixture tools and the runtime JAR being measured as above.

```sh
GRASS_QUAD_UV=1 GRASS_POSES='plane-sun plane-shade' bash tools/grass/capture.sh "$HARNESS" "$PRIVATE/meadow-test.jar" plane-pair plains full
python3 tools/grass/diagnostics.py pair --out "$PRIVATE/plane-pairs.tsv" "$HARNESS/../captures/plane-pair"
```

The added diagnostic PNG encodes horizontal tangent and vertical height on the same physical plane in bins of 1/48 block. Both views use fixed world axes and the tagged plane normal even when the viewer crosses the plane. The reducer requires the two ordinary geometry masks to match at each pose. It intersects the bins visible in both views, averages the visible linear luminance inside each bin separately for each view, then gives each corresponding physical bin equal weight. Results include shared and view-only counts, retained pixel counts, absolute difference between the two means and mean absolute within-bin difference. The target minimum is four pixels per view. One and eight also appear so edge sensitivity is visible. The test JAR also exposes the actual tinted albedo sampled by the shader through its spare BOUNCE2 inspection output. The pair table includes ALBEDO and per-channel SOURCE/ALBEDO and COLOR/ALBEDO before luminance reduction. Zero albedo channels are excluded for those divisions. SOURCE/ALBEDO isolates the primary estimate up to 8-bit quantization; COLOR/ALBEDO also includes bounce and active tone mapping. The same physical bin can sample a different texel on the reverse side of the native crossed model. Keep raw COLOR and DIRECT alongside the normalized diagnostics. Pixel filtering, sub-bin coverage and genuinely occluded texels can still differ. Report these results alongside the existing unregistered whole-silhouette difference.

The strip exchange puts dirt path, farmland and layered snow in their former full control positions, and vice versa, using the same biome, time, camera, top sprites and surrounding geometry. It retains the unchanged stone, concrete and grass witnesses. A quick paired replay uses the two down poses. The Off captures give the identical comparison with the saved bounce setting disabled.

```sh
for arm in full off; do
    GRASS_POSES=down bash tools/grass/capture.sh "$HARNESS" "$PRIVATE/meadow-test.jar" "normal-$arm" plains "$arm"
    GRASS_POSES=down GRASS_SWAP=1 bash tools/grass/capture.sh "$HARNESS" "$PRIVATE/meadow-test.jar" "exchanged-$arm" plains "$arm"
done
python3 tools/grass/measure.py --out "$PRIVATE/strip-metrics" "$HARNESS"/../captures/{normal,exchanged}-{full,off}
python3 tools/grass/diagnostics.py swap "$PRIVATE/strip-metrics/grass-means.tsv" --out "$PRIVATE/strips.tsv"
```

The two same-row ratios compare each material to its full reference at the same X/Z band in opposite runs. Their geometric mean balances the original and exchanged band positions. The table retains both uncorrected cross-row ratios, pixel counts, mean luminances and the unchanged-control ratio. Surface Y, adjacent geometry, AO, local indirect transport, sampled texels and exposure can still change between arrangements. Check the direct inspection layer and unchanged witnesses before attributing any difference to the partial receiver. With zero denominator the ratio is NA.

For a secondary material control, set `GRASS_SOIL_CONTROLS=1` on both the ordinary and position-swapped runs. The test JAR then uses full rooted dirt for path and full coarse dirt for farmland, with the same top sprites. The in-world verifier checks the inset and full blocks' map colors as well as their top quads. In vanilla 26.3 both pairs have donor map color #976d4d. The original two terracotta blocks have #4c3223 and #876b62. Keep the two soil runs in a separate reduction directory to preserve the original matrix and its lighting.

`DonorProbe.java` isolates spill from a single-material floor onto a neutral downward-facing witness. The argument is donor sRGB, before the production solver's albedo decoding and 0.9 diffuse factor. A native grass-block donor uses the same map color in each biome. To compare pigments, pass another representative RGB while keeping the scene fixed.

```sh
mkdir -p build/grass-donor
javac --release 25 -cp build/26.3/classes/java/main -d build/grass-donor tools/grass/DonorProbe.java
java -cp build/grass-donor:build/26.3/classes/java/main io.github.lkjsxc.sunsunlantern.core.DonorProbe 7fb238
```
