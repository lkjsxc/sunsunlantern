# Offline L1 capture replay

This experiment takes saved block columns to the existing `CoarseScene` and
`CoarseField` solver. Everything under this directory runs outside the mod
source sets. It does no rendering, generation, network reads or world writes.

## Reproduce

Use JDK 25, the project's Gradle distribution, Python 3.10+ and Bash. From the
checkout root run the following with a closed, checkpointed copy of the 26.3
Demo_World Overworld and the integration benchmark's matching `fly.tsv`.

```sh
tools/lod/run.sh /path/to/dimensions/minecraft/overworld /path/to/fly.tsv /tmp/lod-results 12
```

Gradle resolves the normal 26.3 classpath offline. Populate the project
dependency cache with a normal 26.3 build first. The script writes its extracted fixture to
`build/lod`, and logs and a summary under the third argument. Keep the world,
archive and generated files private. The reader targets the project pin of
Distant Horizons 3.3.4, its V2 format and compression mode 4. It calls the
jar's five-part decoder reflectively. Review that call before changing pins.
The vanilla reader accepts full Overworld chunks with internal zlib storage
and the 26.3 palette format. Malformed records fail the run.

## What the three JVMs measure

* `paired.log` reads the same frozen archive once. DH uses the stored L1
  spans via native state wrappers and the shipping `DhCoarseArchive.decode`.
  The candidate uses only L0 runs tagged LIGHT. It rejects missing columns,
  gaps and overlaps over the full height of all 1,024 children before reducing
  a footprint. A sweep votes across each 2×2 group at each run boundary,
  breaking ties in x then z order. It retains vertical gaps under overhangs.
  Both arms use the same block-light extraction, retaining subcell positions.
  DH's stored L0 can already be lossy. The vote can differ from stored L1.
* `direct.log` pairs the same DH input against candidate runs read from the
  vanilla save. It times shared coordinates with a decoded L1 parent, complete
  archived L0 support for lights and four saved full chunks. Their compression
  and capture history can differ. Check the top heights and source differences
  before interpreting the timing.
* `vanilla.log` starts a fresh JVM with the DH jar removed. It reads the same
  save's region files, builds runs from the palettes and uses only the
  candidate. The set of saved chunks can differ from the DH inventory.
  Compare arms within a paired JVM for matched performance results.
* All load vanilla block tags for motion-blocking heightmaps. Bridge, torch,
  negative-coordinate, certified-air and invalid-column checks precede timing.
  Each paired run compares all overlapping packed sections and light lists.
  It solves sampled full-height receiver columns from the first wide window
  with the real FULL solver, then matches faces by cell and normal. The nine
  incident components per shared face cover primary, first and later orders.
  Solver checks are outside capture timing.

## Reading the numbers

The supplied flight uses RD32 and fixed height 165. The replay derives the
L1 window and finer-level hole at each teleport for MEDIUM and DH radii 24
and 64. It retains the overlap on moves. One footprint is 32×32 blocks,
or 16×16 L1 columns. `step` rows contain radius, arm, tick, duration,
moving ticks, newly entered footprints, known receiver footprints and
requested receiver footprints. The denominator excludes the finer hole and
uses the same tiled bounds for both arms. A published snapshot must agree
with the captured set at the top of each footprint. An absent footprint
must return UNKNOWN and deny open sky.

Trial 0 audits each input's inventory. Trial -1 audits their intersection.
Positive trials time that intersection after three untimed warmups, alternating
order within each pair. The standalone JVM uses its own complete inventory.
The summary reports medians and the distribution of paired ratios. Coverage
weights known footprint counts by the duration of each step in plan ticks.
This is availability after synchronous capture. It does not measure solve
latency, visible pixels or the number of lit receivers.

Capture measures lookup, validation, conversion, block sources and packing
on a single thread. It includes creation of DH API spans from resident native
runs. `laterMs` sums capture after initial fill, including misses.
`installMs` separately covers scene movement, section installation and
publication. Allocation is current-thread allocated bytes. Peak payload
counts distinct resident packed cell, palette, index and height arrays once.
It excludes headers, lights, shared registries, input runs and scene metadata.
The separate import row includes reading and building the input tables in the
JVM for the first input argument. The SQLite export happens earlier.
Neither import models a live client.

The replay reads entering footprints once. It omits DH worker scheduling,
repeated section reads, world-open refusals, background generation, cache
eviction, edits, atlas work and frame pacing. Use a matched leased host and
real client scene for any claim about frame time.

**Project lesson, 2026-12-12, owner sun-lod-astra-1212.** Count complete
block-detail children alongside decoded L1 parents. A valid stored parent
can outlive its children or reflect a partial input. Audit that availability
gap before using a matched subset for timing. A rejected footprint contributes
zero coverage and supplies no sky or invented air.

### Joined eligibility (untimed)

Paired JVMs now emit an `eligibility` CSV row for every trial-0 step, using
exactly the receiver mask from `step`. The six disjoint counts are both with
complete DH children, both without complete DH children, DH-only with complete
children, DH-only without complete children, own-only, and neither. DH admission
uses the successful decoded parent in `Checks.run`; own admission uses the same
complete-run predicate as candidate capture, even for keys absent from DH.
`bothComplete` is the strict timed intersection; `bothIncomplete` resolves the
formerly unobserved overlap. Keys, coordinates, and terrain states are not
included in these rows.

Each arm records eligible entering receivers, attempted capture (input patch
present), non-null captures, entering known, eligible retained receivers,
retained known, and unexpected known outside the eligible set. Entering refers
to the replay window, not entry into the finer-hole-excluded receiver mask.
Known counts use the resident set only after the existing snapshot invariant
has checked every receiver. A publication mismatch aborts rather than producing
a misleading loss count. All accounting is outside capture/install timing;
matched and positive trials do not collect rows.

`summarize.py` checks each joined partition against the existing step rows,
weights by both full ticks and moving ticks, and checks the trial totals and
strict matched intersection. The signed known coverage gap is exclusive DH
eligibility minus exclusive own eligibility plus the difference in per-arm
known-minus-eligible residuals. Historical logs lack this join and cannot
identify the incomplete-child overlap. The join does not distinguish absent
raw chunks from rejected or incomplete raw chunks, nor represent live budgets.

The dependency-free synthetic check can run without a world or game classes:
`javac -d /tmp/lod-eligibility tools/lod/Eligibility{,Test}.java` then
`java -cp /tmp/lod-eligibility io.github.lkjsxc.sunsunlantern.shadow.EligibilityTest`.

**Project lesson, 2026-12-13, owner sun-header-astra-1213.** Minecraft 26.3
bootstrap redirects stdout and prefixes `println` with a log record. Emit CSV
headers and rows with `printf` so each starts in column one. The joined parser
requires the complete ordered header in paired and direct logs. It rejects a
missing, prefixed or malformed header before interpreting numeric rows.

To check the logger and parser together without a world, run these commands
from the checkout root on JDK 25 with the cached 26.3 dependencies.

```sh
gradle --offline --no-daemon -I tools/lod/classpath.gradle lodClasspath
python3 tools/lod/test_eligibility.py -v
```

The Python suite compiles the harness in a temporary directory, runs Minecraft
bootstrap and parses raw stdout from two synthetic receiver inventories.
Without `build/lod/classpath` it skips only this integration check.
