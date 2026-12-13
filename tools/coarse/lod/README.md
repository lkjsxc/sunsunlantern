# Terrain acquisition replay for Minecraft 26.3

The client records only when launched with `-Dsunsunlantern.terrainTrace=/new/local/file.gz`.
Use an existing parent directory and quit normally. A trace includes world geometry and
positions. Keep it private. The recorder writes synchronously and distorts client timings.
With the property unset the static final guard skips clocks, allocations, copying, locking
and file operations on the capture path. The reducer and replay harness are outside the mod.

Run the following with JDK 25 on a fixed Linux CPU set. The output directory must be new.

```sh
gradle --no-daemon -I tools/coarse/lod/init.gradle -DlodReplay=/new/results lodReplay
```

Add `-DlodLive=/local/file.gz -DlodOnlyLive=true` to audit a trusted local recording
with block sections and answered far heights. Omit the second option to also run the
scripted comparison. Import requires an end record and a valid gzip trailer. The
offline verifier keeps the entire input so choose short recordings.

## Comparison

* The capture boundary is the image accepted by CoarseScene. Both arms keep that immutable
  capture for the existing GI solver. The candidate additionally derives vertical runs,
  exact two-block parents and standing tops. It has no world reader. No upstream DH work,
  solver time, GPU time or storage savings are credited to either arm.
* Signed coordinates on image events are section units at the recorded detail level.
  FRAME records camera blocks. HEIGHT records 64 × 64 tile coordinates, floor and shift.
  Time, deadline and edit values are monotonic nanoseconds, with zero for absent metadata.
  Revision orders transitions. Image and geometry IDs track distinct immutable objects.
  Gather identity survives source changes. The trace preserves numerical transport values,
  including shape IDs, motion blocking and water amount at acquisition. It cannot recover
  changes discarded before acceptance or recreate a runtime shape registry.
* The deterministic strip has three chunks across, 384 blocks vertically, and a separate
  24 and 64 chunk radius along travel. Each moves 144 chunks out and back. Each must admit
  432 previously unseen horizontal chunk columns beyond its original window.
* A TSV row follows each event after checking its result against dense inputs. Area counts
  block squares with a complete known vertical interval separately by detail level.
  firstNs measures acquisition since window entry or revocation, with −1 for other rows.
  Receiver cells are material candidates inside receiver bounds and outside published
  holes. A separate sealed-room solve checks black, lit and absent atlas samples.
  Independent far tiles retain fractional tops even where block coverage is incomplete.
* Per-event correctness runs drain immediately. Timed trials run one replay thread and one
  worker with one outstanding batch, a fixed 1536 MiB Serial GC heap, one warm pair and
  five alternating pairs. Import and initial fill precede incremental travel. Timings use
  thread CPU and allocation counters. The missed count models serial batch service with
  recorded acquisition times and deadlines. It does not measure in-game presentation.
  Retained sizes sample the reachable scene and reducer graphs, deduplicated by identity.
  The input tape, audit structures, global constants and VM overhead are outside those roots.

## Stop conditions

The single owner admits up to 256 pending section updates or 16 MiB before draining.
Removals, source changes, edits and world or publication boundaries fence coalescing.
A vertical stack holds up to 32 sections. The resident charge is capped at 192 MiB
and 65,536 pages. A move can evict at most that many pages. A worker update or move
exceeding 25 ms of thread CPU fails at the end of the operation. This is an abort
check without preemption. All limits print before the trials.

A mismatch, stale result, missing height input or exceeded limit invalidates the run.
A median paired ratio of incremental worker plus replay CPU above 1.10 prints ABORT.
A completed negative experiment still exits successfully. Check both gate lines before
drawing conclusions. Lower allocation alone cannot offset a CPU regression.
