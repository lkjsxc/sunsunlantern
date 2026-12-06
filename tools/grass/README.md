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
