# Receiver and shadow probes

Run these optional numerical checks from the repository root. They need Python 3, a C compiler named `cc`, EGL and OpenGL development headers, and Mesa with surfaceless EGL and OpenGL 4.5. Run Python with assertions enabled. Each script builds the small compute runner in a temporary directory.

```sh
python3 -B tools/coarse/receiver/probe.py
python3 -B tools/coarse/receiver/routes.py
python3 -B tools/coarse/receiver/crossed.py
python3 -B tools/coarse/receiver/residency.py
```

- `probe.py` exercises the shader's table exchange with synthetic lamp values. A receiver carrying solved black must stay black even if its predecessor came from a different cell or level. A genuine mesh fallback fades as the solved receiver arrives.
- `routes.py` returns a unique value for each successful lookup after a specified number of misses. It checks the search order for walls, crossed quads, inset tops and shaped faces, including emitters and the top-face check before ground borrowing.
- `crossed.py` runs the near and coarse searches in both history and settled variants. It checks four-high cane, rising and hanging pointed dripstone, solid controls, section and tile boundaries, stale faces behind solids, pending and revoked cells, and exchanges with a black predecessor. It covers a ceiling above the lowest cell and compares emitter and ground fallback on flush and shaped walls. The result encodes receiver state, display coverage, the support normal passed to the live beam and lamp light. A negative result reports an unexpected number of occupancy or material reads.
- `residency.py` substitutes a cleared section in a captured volume. It tests the shader's decision to lift solved shade when the old blocker's section, the receiver section or an intervening section is still missing. It also puts a cleared section on each offset ray in turn while the solved centre stays captured. Check conditional smoothing across a section seam with two endpoint reaches. Restore air and a blocker separately beyond the retained distance. Captured air should allow the local shadow to move.

These checks use synthetic inputs in compute shaders. Verify the terrain and Distant Horizons variants in Minecraft as well. Include the first frames of a camera move that clears sections, a moving Sun, and settled views. Keep the camera and exposure fixed when comparing materials across runs.
