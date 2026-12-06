# Measuring block-edit retention

`edit-metrics.mjs` reads the capture harness's `fixtures.json`, completed `atlas.csv` and `windows.tsv` directly. The manifest specifies the world-space grid, the edits in order and the inclusive X/Z rectangles for the registered witnesses. The reducer and its tests run on Node 24.

```bash
node --test tools/wave-metrics.test.mjs tools/waves/edit-metrics.test.mjs
node tools/waves/edit-metrics.mjs "$harness/fixtures.json" close "$capture" "$new_output"
```

Prepare each save once, match tier, camera, exposure, host and backend, and reuse it for the baseline and candidate. The four fixtures cover the open and roofed meadow; edits beside and inside the aperture-lit and separately lamp-lit rooms; straight and bent closures with an outside strip; and removal of a torch while the adjacent room keeps its own torch. The manifest registers the second room and meadow in the same capture grid. The integration harness uses 24 × 18 floor cells to include these witnesses. Its `measure-plan.py` records command and client-confirmed markers, a no-edit interval, and timestamped render-tail captures. Keep images private.

| Output | Reading |
| --- | --- |
| `cells.tsv` | Pre-edit and final upward-face mean luminance, membership of registered regions, continuity, maximum departure, transition metrics and exact-black results for each cell and event. Per-frame center RGB and mean Y remain in the source atlas CSV. |
| `events.tsv` | Counts and worst responses over the whole grid and each role. The denominator for positive-to-black events is the number of initially lit, continuously measured unaffected receivers. |
| `cost.tsv` | Frame p50/p95/p99, worker slice p95 and sum, transfer byte/write totals, per-frame maxima and cap violations. `event_full` includes the complete edit window. `event_matched` and `no_edit_matched` have equal wall durations within the same launch. |

For each event, start from the last frame before its command and stop at the next edit's pre-edit marker or the end of the run. The pre-edit and final values must each stay constant for at least half a second. A missing or unbound sample prevents certifying the full trajectory. A directly observed blackout or first change before the gap remains measurable. A subsequent continuously observed tail can bound settlement. Counts of unavailable, unsettled and fully observed shape measurements remain visible. A newly placed opaque block can cover a previously observed floor receiver. Confirm a continuously observed, initially lit population in each required outside and second-room control.

A cell is unaffected when its absolute endpoint change is under 1% of its pre-edit Y. An initially zero cell must converge to zero to enter that group. Relative excursion divides by pre-edit Y for positive receivers. The affected-cell table records first change and sustained entry within 2% of final Y from both command and confirmation. An edit can first appear between the command and its confirmation marker, yielding a negative confirmation-relative latency. A zero endpoint requires exact zero. Peak step, largest reversal and overshoot divide by the absolute net change. One reversal episode spans consecutive moves in the wrong direction. Compare paired endpoints before comparing populations across revisions.

For a closure or source removal, `closed_first_black` checks every registered closed receiver on the first confirmed atlas sample. The stable-black delay also checks all subsequent atlas frames for renewed light. Use the integration harness's `verify-capture.py CAPTURE FIXTURE VIEW` alongside this reducer. Its `registered-rgb.tsv` gives plant/floor pixel counts and per-channel maxima before, at the first completed render and later. Its `first-render-atlas.tsv` pairs that render with exactly one atlas sample after confirmation. Check that the registered primary pixels started lit and then reached exact RGB 0/0/0, while the controls retained light. A missing atlas value cannot certify a dark rendered pixel.

Keep counters from the packed texture writer paired by event, host and tier. Worker time counts received slices once. The integration no-edit window records idle rendering. The edit window includes proof screenshots, so software frame comparisons share that observation overhead only across the matched edit replays. The Phase 1 changes touch offline tools only. For recorder-off identity, compare decoded pixels of registered, settled open, closed and sealed captures of the original and candidate jars with the same camera and exposure.
