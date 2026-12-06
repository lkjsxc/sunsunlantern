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
