# Capture array replay

From the repository root, use JDK 25 and Gradle 9.6.0 with the 26.3 dependencies cached.

```sh
gradle --no-daemon --offline -I tools/coarse/capture/init.gradle captureReplay
```

The init script adds a source set only for this invocation. The replay initializes the block
registry, supplies predecoded synthetic materials and calls the private `CoarseScene.Capture`
constructor, `advance` and `finish` by reflection. It runs without a game client or world.
A startup agent supplies `Instrumentation.getObjectSize` and installs no transformers.

The window spans six sections in a row. Two force the 257-material unpacked fallback, two
share one uniform array, one packs a floor with a torch and one uses the air shortcut.
The replay recaptures that window, abandons a pending capture on movement and releases a
saved snapshot and a one-column witness separately. It then slides 96 times by two columns,
moves to a disjoint empty window and clears the scene. The shape mix stresses ownership.
It provides no estimate of frequencies in a game.

Rows beginning with `capture` report new and cumulative allocations plus ownership at
each boundary. Only `Capture.cells` arrays count. Bytes are the VM's estimated shallow
sizes including headers. Each array also has 4,096 integers of payload. Height maps, packed
indices and palettes, the static air array and other allocations are outside this measure.
The meter identifies allocations with weak keys and counts distinct arrays reachable from
the active capture, uniform cache, scene columns, current and saved snapshots, and witness.
An array leaving these roots may remain on the heap until collected.

The replay checks counts at each boundary, identity on unchanged recapture and the saved
snapshot's contents after movement. Counting off and on must produce the same SHA-256 over
all 99 populated windows including cell materials, open sky, emissions and receiver flags.
