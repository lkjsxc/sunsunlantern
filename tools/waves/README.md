# Measuring progressive diffuse updates

Use the progressive 26.3 harness with the capture mod that understands `await-gi`, `await-block`, `mark` and `shot`. The harness copies the provided saves directory on every launch. Run under the same software-renderer guard, render distance, launch arguments and mod set for each comparison. The capture wrapper keeps other graphics settings at Full while selecting Fast or Full GI.

```bash
# Point HARNESS at the directory containing run.sh and SEED_SAVES at the original
# seeded saves directory. Report output is private, outside the repository.
run() { bash tools/waves/capture.sh "$HARNESS" "$JAR" "$@"; }
runtime="$(dirname "$HARNESS")/runtime/26.3"
run seed-field-p1 seed-field full "$SEED_SAVES"
run seed-room-p1 seed-room full "$SEED_SAVES"
for tier in fast full; do
    run "field-p1-$tier" field "$tier" "$runtime/seed-field-p1/saves"
    run "room-p1-$tier" room "$tier" "$runtime/seed-room-p1/saves"
    run "daylight-p1-$tier" daylight "$tier" "$runtime/seed-field-p1/saves"
done
```

The sampled floor is the 16 × 16 world grid from (0,160,0) through (15,160,15). Grass occupies z=0–7 and white concrete occupies z=8–15. Cold join uses the first render in an already prepared save. The field arm advances time from 4800 to 4920 with daylight frozen (one natural GI bin), then crosses the domain boundary at x=22.5. The independent daylight run starts at the original camera and unfreezes the clock for at least 60 seconds under ordinary 20 TPS. Use its first 60 seconds of monotonic frame timestamps. Shade and sun cohorts apply to the field arm only. The sealed arm places and removes the sole torch, then opens and closes a 3 × 3 roof aperture. Commands and client-observed block confirmations have separate markers. For immediate closure use the confirmed client transition. Slicing by command measures end-to-end response including server delivery.

The first and last changes can occur in the same row or frame. Treat tied ranks together, and report Y correlation as undefined for this constant-height grid. Report out-of-domain, unseen and coarse-fallback cells separately. Their atlas values cannot establish the brightness of the rendered pixel. A mask-confirmed revoked cell has an actual black local result. A stable exact-zero claim for a room concerns all three channels, not an average rounded for display.

`PublicationProbe.java` optionally isolates worker publication in a loader-independent, two-material half-roof scene. Compile it on JDK 25 with the production core package. It records half-float top-face center luminance at accepted upload spans on cold join and a single source bin change. One unit in its CSV is a deterministic bounded worker advance. The Fast and Full clocks count 2,000 and 4,000 units of work respectively per advance; the production eight-band cap still applies. This test has no renderer, real-time frame clock, coarse lighting, texture albedo, or exposure. Use the Minecraft runs above for frame budgets, movement and visual conclusions.

The sealed room also contains short grass at (6,161,6), one block away from a bare grass witness. The unchanged camera sees both. The early and settled screenshots after lamp removal and closure support independent pixel checks on plants and floor; atlas zeros alone only certify the transferred light. Use a matching registered material mask if reporting a plant-only crop.

## Directional subcell worker control

Compile `SunDetailProbe.java` with the loader-independent core from each revision
on JDK 25. Run the unchanged baseline with argument `center` and the candidate
with `detail`. It uses the same half-roof geometry as `PublicationProbe`, fixes
the detail camera at (8,164,8), and advances 36 source bins from tick 4800 through
9120. It runs two warmups and two measured takes in each tier. The baseline does
not need to implement the new detail API.

Compare `transport_sha256` by tier, take and key. It covers the entire final
five-layer endpoint, replacing only the new +11 alpha with zero; all other bytes
must agree. `encoded_bytes` counts worker bands, not renderer uploads. The
worker timing excludes digesting and cache-memory accounting. Edge columns count
lit subcells at (6,160,7) and (12,160,7), so they distinguish thirds from the old
whole-face step without claiming a rendered appearance. Run the registered game
plans for displayed transitions, actual upload writes, frame times and seams.

## Directional boundary taper and trace

Each displayed endpoint retains the camera block and radius of its own ticket.
The bounded subcell correction fades to the original whole-face value over the
last two blocks of the cube, using the same rule in Fast and Full. The inner
region remains binary at rest; the outer band intentionally contains intermediate
values. For camera block Z=14 and Fast radius 8, a Z-limited upward face has point
weights 0 at Z=6, 0.5 at Z=7 and 1 at Z=8. Its z=6 and z=7 rows have face means
0.25 and 0.75. Moving the live camera does not move either retained endpoint.

| Trace fields | Meaning |
| --- | --- |
| `detail_word`, `previous_detail_word` | Actual packed upward-face words; low nine bits are the mask, next two bits select the retained Sun and Region. Zero means no detail. |
| `detail_fade`, `previous_detail_fade` | Exact full-face average of that endpoint's spatial taper; zero when its word is zero. |
| `detail_mean_difference`, `previous_detail_mean_difference` | Exact face-area integral of (bit minus center bit) times the spatial taper, before beam RGB and temporal weights. |

The signed area term weights each subcell separately. It generally differs from
mask-mean-difference times face-mean-fade. For a lit-center word, cap each beam
channel by its stored endpoint RGB before multiplying this term, matching the
shader's endpoint floor before tapering. Current and previous endpoints use their
own retained Sun and Region, then the existing release weights and normalization.
Center and bounce columns keep their original meanings.
