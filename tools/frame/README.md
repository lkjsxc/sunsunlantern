# Shadow draw timing

Run this offline check on one Minecraft 26.3 split probe launch at a time. It uses
Python 3.10 or newer and the standard library. The probe supplies `status.txt`,
`labels.tsv` and `gpu.bin`. Its reducer supplies `frames.tsv` with the frame IDs,
phase boundaries, sampling decisions and host timers. Keep each launch and build
in its own input and output directories because frame IDs restart. Check the
launch manifest and file digests when available. Matching IDs and issue stamps
alone cannot establish that all four inputs came from the same launch.

```sh
python3 -B tools/frame/shadow_draw.py "$CAPTURE/split" build/frame/launch-1
python3 -B -m unittest discover -s tools/frame
```

`shadow-frames.tsv` keeps every host frame. The split recorder writes each group of
GPU markers when its query becomes available. The group carries the frame ID and
host stamps from issue time. The check joins by that ID and verifies that the
stamps fall within the host frame. It reads raw markers because the standard
`gpu.tsv` omits frames outside the marked windows and loses scope nesting.

* The split probe has elapsed time only. A positive host `shadowDraw` timer
  indicates activity. Treat an inferred `inactive` row as uncertain until the
  number of positive frames over the whole launch matches the `shadowDraw`
  hook hits in `inventory.tsv`. A GPU scope on an inactive host yields `conflict`.
* Fixtures can supply `shadowDrawCalls` in `frames.tsv` to identify an active
  host call that measured zero. The output records this count in `hostCalls`
  and the number of completed GPU draw scopes in `calls`. Unobserved counts
  are `NA`. An active host with no stamped draw on a complete detailed or
  close frame yields `missingScope`. Unequal positive counts yield
  `countMismatch`. Both cases count as unavailable for paired statistics.
* `queryState` records availability independently of activity. Only detailed
  and close modes stamp individual draws. The probe saves complete batches
  with their origin IDs. It exposes a pending tail but no slot generations,
  poll history or clock epochs. A missing batch alone cannot establish whether
  the recorder ever issued it. The reader rejects decreasing or out-of-range
  ticks and cannot detect an unreported clock discontinuity.
* `ready` requires a chosen, unflagged frame and complete, ordered, nested GPU
  timestamps. The host and GPU columns give inclusive milliseconds summed over
  invocations of `ShadowRenderer.draw` within that frame. A draw with equal
  timestamp endpoints can measure zero ticks. Missing observations are `NA`.
* `gpuShare` divides draw ticks by the narrowest positive interval enclosing
  every draw. Try `level`, then `game`, then `frameToBlit` from the first
  timestamp through the final blit. A zero-length level or game interval also
  triggers this fallback. Compare shares with the same `envelope` label.
  Both blit endpoints are required and can have equal ticks. If the entire
  frame measures zero ticks, the draw remains timed at zero and its share is
  `NA`. Neither clock measures display latency. Nested work such as atlas
  preparation already contributes to the inclusive time. Use the frame ID to
  look up wall and submission times in `frames.tsv`.
* `nearBind` counts successful `GiTerrain.bind` calls through blit, including on
  sampled frames without a shadow draw. With GI bound, dry terrain can receive
  sunlight directly in its terrain shader. This diagnostic measures the separate
  opaque lighting composite, including setup, copies and any wet or underwater
  work it performs. It cannot isolate total shadow computation.

`shadow-summary.tsv` groups frames by phase and mode. `unavailable` counts active
frames without a usable pair, including unsampled frames. Read the per-frame
status for the reason. The host and GPU p50, p95 and p99 use exactly the same
ready frames. Without a pair they remain `NA`. The `outside` phase records
coverage only because it mixes startup and scene transitions. Before comparing
builds, verify active pairs in the same marked scene and mode. The probe's
capture checks and independent pacing runs still apply.
