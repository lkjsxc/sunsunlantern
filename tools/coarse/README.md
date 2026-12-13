# Coarse transport worker probe

This is synthetic, loader-independent CPU evidence. It does not launch Minecraft,
sample a terrain mesh, render a frame, or establish GPU cost, displayed first light,
settle time, material tint restoration, field-relocation appearance, or a visual pass.
Integration owns those measurements.

## Run

Use JDK 25.0.5 and run from the assigned checkout:

```sh
bash tools/coarse/run-probe.sh /absolute/private/output/worker
node tools/coarse/compare.mjs /absolute/private/output/worker
```

For a detached crew run, wrap the first command with `crew job run` and collect its
recorded exit with `crew job wait`. The script archives f6e58ab and e11d51c under
`build/coarse-baseline` and `build/coarse-e11d51c`, and freezes the current core
sources under `build/coarse-candidate`. It does not create or modify another worktree.
All three arms compile the same probe source separately against their own production
classes. The candidate's frozen source hashes identify dirty-core measurements until
the parent records the final candidate commit.

The JDK defaults to the existing private toolchain. Set `COARSE_PROBE_JDK` to use
another matching JDK. Every arm uses the same `-Xms512m -Xmx1g -XX:+UseSerialGC`
settings. Runs are serial. Each tier/scenario has one unrecorded cold solve and warm
restart, followed by two measured takes. Each take has cold key 0 and four warm keys.
Day keys begin at time 4000; night keys begin at 18000; subsequent keys advance 120
ticks. Every solve uses `CelestialGiKey`. At night the directional component can be
moonlight, so its CSV name is `directional`, not `sun`.

## Synthetic geometry

Known ray data is exactly x/z [-64,64), y [128,208). Outside is UNKNOWN and has no
sky-height evidence. The coarse receiver bounds are x/z [-48,48), y [144,176).
Original block voxels and exact DDA remain the ray inputs.

The repeated floor occupies inclusive x [-32,34], y 160, z [-18,34], using the
explicit synthetic sRGB reflectance swatch 0x999999. The canopy occupies inclusive
x [-25,24], y [167,168], z [-9,23], with swatch 0x4c4c4c. These named concrete swatches
are declared offline material inputs; they are not measured game texture or mesh RGB.

A partition at x=18, y=161..165, z=-16..-10 blocks a point emitter at
(20.5,162.6,-12.5). A closed side room spans x=28..34, z=-5..5 and has ceiling y=166.
Its only entrance is x=28, z=0, y=161..163. A point emitter at (26.5,162.5,0.5)
lights its doorway. Both sources use linear RGB (2.2,1.166,0.44), matching the existing
warm emitter palette times the declared power.

| Receiver | Upward face cell | Purpose |
| --- | --- | --- |
| sky | (30,160,10) | Exposed floor beyond the canopy |
| roof | (-5,160,6) | Floor under the canopy |
| torch_blocked | (16,160,-13) | Source behind the partition |
| torch_lit | (22,160,-13) | Unoccluded source control |
| doorway_bounce | (31,160,3) | Room floor screened from the doorway source |

The camera moves along X and keeps the receiver's Z. Its block Y is 163. Each
receiver is queried at Chebyshev distances 6, 10, 16 and 24; the normal 32-block near
domain uses the production snap formula. A near query outside its domain is marked
`present=false`; its zero values are not an assertion that the world surface is dark.
The coarse bounds and patch anchors stay fixed for these queries. Their equality
across distances establishes the offline query's camera independence only; it does
not test capture relocation or GPU publication.

## Output

- `near.csv`: every near solve, source components, CPU work, ray counts, accounted
  core bytes and canonical final-band hashes.
- `coarse.csv`: one coarse solve per tier/scenario/key/take, with the same five
  receivers at four camera distances. Work and memory columns repeat across those
  query rows; deduplicate them before aggregating.
- `controls.csv`: an emitter-only solve with the door open and shut. A blocked
  emitter stays absent, its unblocked control stays positive, the open doorway has
  computed bounce, and the fully closed room is black.
- `near-parity.json`: exact e11d51c/candidate full-byte comparisons and all-arm
  transport comparisons. The latter clears only first-bounce alpha at face offset
  +11, where e11d51c adds the existing sub-block mask absent from f6e58ab. No RGB,
  coverage, inspection, emission, or other channel is normalized.
- `receiver-errors.csv`: candidate coarse component errors against each receiver's
  e11d51c near result at six blocks, with matching tier, source key and take.
- `worker-summary.csv`: cold and warm CPU work for the fixed roof receiver's
  six-block near domain, plus the separately added coarse solve. The four warm
  samples per take do not support a frame-time percentile claim.
- `summary.json`: machine-readable parity, controls and summaries.

Solar/moon and sky components use the retained source and the solver's actual
sunlit flag and traced sky fraction. The emitter component is the primary RGB
minus those two terms; floating-point residuals near zero can be a few ulps.
First and higher bounce are the solver's own component values. `sum` is incident
RGB. `surface` multiplies incident RGB by the declared voxel albedo, with the
existing 0.9 absorption law; it is not a textured or exposed framebuffer color.

Worker milliseconds sum only intervals around `advance`, excluding hashing,
snapshot construction, CSV output and memory accounting. The reflective coarse
call overhead is included. Near `first_band_work_ms` is accumulated CPU work to
the first returned band, not first visible light. Coarse publishes only a complete
snapshot, so no displayed first-light or settle time is inferred. Coarse
`solver_bytes` precedes immutable snapshot construction; `snapshot_bytes` reports
the separately accounted retained snapshot increment.

The same host may be running other jobs. Timing is descriptive; deterministic
ray counts, component checks and byte hashes provide the stronger controls.

## Candidate refresh and one bounded alternative

The probe accepts an optional fourth argument, `--coarse-only`. It refreshes
`coarse.csv` and `controls.csv` while preserving an existing `near.csv`; this is useful
after changes confined to snapshot packing or when comparing an isolated coarse
representation. Compile `CoarseField.java` explicitly: reflective discovery alone
does not cause javac to emit it.

`compare-alternative.mjs OUTPUT` compares `OUTPUT/occupancy/coarse.csv` against the
current candidate and the retained e11d51c close target. The bounded experiment
splits connected patches when a 36-bit occupancy signature differs: 18 original
voxel classifications at tangent offsets -1,0,1 and outward normal offsets 0,1,
centered on each face's adjacent AIR voxel. Supporting cells behind the face are
excluded. Its source is an isolated copy, not a production change. The comparison
reports actual receiver errors, group/face counts, accounted memory and cold/warm
CPU work; it does not turn relative error on a nearly black receiver into a visual
acceptance criterion.

## Receiver handoff probe

Run `python3 -B tools/coarse/receiver/probe.py` from the checkout with a C
compiler, EGL and OpenGL development headers and headless Mesa supporting
OpenGL 4.5. The optional probe compiles the shader lookup and display code
against synthetic direct, merged and borrowed faces. It substitutes table
storage, markers and live rays to isolate handoff arithmetic. It checks
black exchanges, genuine mesh fades and near receiver guards. A Minecraft
run is still needed for uploads, timing and appearance.
