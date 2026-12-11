# Frame-pacing recordings

Keep heap histograms separate from frame-time measurements. A JFR recording with
`jdk.ObjectCount#enabled=true,jdk.ObjectCount#period=20s` periodically requests
`GC_HeapInspection` at a safepoint, from the `JFR Periodic Tasks` thread. With G1
this forces a full garbage collection even when the application would not have
requested one. At render distance 32, a sampled 398 ms frame contained a 373 ms
heap-inspection pause. The pauses recur at the inspection cadence, not at tile
publication cadence. Ordinary heap pressure, world-load work and shutdown GC
are separate causes and must still be reported.

The `profile` recording retains GC durations/causes and execution samples without
requiring a live-object histogram. Disable `jdk.ObjectCount` explicitly for any
frame-pacing arm. Collect live-object histograms in a separate, untimed arm with
the same heap, scene and workload. Do not remove naturally occurring GC pauses
from the frame distribution. Check the recording's JVM arguments and GC causes
before attributing a long frame to rendering work.
