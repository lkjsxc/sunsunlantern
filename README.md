# Sunsun Lanthanum

Sunsun Lanthanum is an experimental Minecraft Java client mod. Its first effect brings bounced
sunlight into caves and interiors. It reads nearby loaded blocks, traces which opaque surfaces
receive sun, then estimates how much of that light reaches shaded faces. A wall can block either
path, and a sunlit surface can contribute even when it is outside the view.

## Install and try it

Use Minecraft Java 26.3, Java 25, Fabric Loader 0.20.1 and Fabric API 0.168.0+26.3. Put the mod
jar in the instance's `mods` directory. **B** toggles bounced sunlight and saves the setting
in `config/sunsunlanthanum.properties` as `bouncedSunlight=true` or
`bouncedSunlight=false`. The binding is configurable in Minecraft's Controls menu. Try it on
a shaded rock face near a sunlit opening and allow a moment for terrain meshes to rebuild.

Sodium is optional. The effect is disabled when Iris or Vitrail is installed, including when
its shader pack is off. Distant terrain keeps its own lighting. The effect currently covers
nearby opaque Overworld terrain, with a short bounce distance and a neutral material model.
The transport field is world-space, and the result uses the stock terrain lightmap. Colored
bounce, translucent surfaces and lighting beyond loaded chunks are outside this prototype.

## Tested compatibility

All runs use Minecraft 26.3, Fabric Loader 0.20.1 and Fabric API 0.168.0+26.3. The table records
in-world software launches on Linux. Driver and companion-mod versions are part of each result.

| Mods alongside Lanthanum | Backend | Loads | Renders | Bounced sunlight | Route notes |
| --- | --- | --- | --- | --- | --- |
| Fabric API only | OpenGL 4.5, llvmpipe | Yes | Yes | Visible in the cavern | |
| Fabric API only | Native Vulkan, lavapipe | Yes | Yes | Visible in the cavern | |
| Sodium 0.9.2 | OpenGL 4.5, llvmpipe | Yes | Yes | Visible in the cavern | |
| Sodium 0.9.2 | Native Vulkan, lavapipe | Yes | Yes | Visible in the cavern | |
| Sodium 0.9.2 + Iris 1.11.7 | OpenGL 4.5, llvmpipe | Yes | Yes | Declined | Diagnostic shader pack loaded |
| Distant Horizons 3.3.4 | OpenGL 4.5, llvmpipe | Yes | Yes | No visible change at the outdoor control pose | |
| Sodium 0.9.2 + Distant Horizons 3.3.4 | Native Vulkan, lavapipe | Yes | Yes | Visible in the cavern | |
| Sodium 0.9.2 + Distant Horizons 3.3.4 + Iris 1.11.7 | OpenGL 4.5, llvmpipe | Yes | Near world rendered | Declined | DH/Iris GL render-pass errors reproduced without Lanthanum |
| Sodium 0.9.2 + Vitrail 0.13.0-beta | Native Vulkan, lavapipe | Yes | Yes | Declined | Diagnostic shader pack drew terrain |
| Sodium 0.9.2 + Distant Horizons 3.3.4 + Vitrail 0.13.0-beta | Native Vulkan, lavapipe | Yes | Yes | Declined | Diagnostic shader pack drew near and far terrain |
| Sodium 0.9.2 + Voxy 0.2.20-beta | OpenGL 4.6, Mesa Zink | Yes on reruns | Yes | Visible in the cavern | First launch had a native Mesa crash before world join |
| Sodium 0.9.2 + Voxy 0.2.20-beta | Native Vulkan requested | GL fallback | Yes on GL | Unresolved at the outdoor pose | Voxy explicitly rejected native Vulkan |
| Sodium 0.9.2 + Voxy 0.2.20-beta + Iris 1.11.7 | OpenGL 4.6, Mesa Zink | Yes | Yes | Declined | Voxy selected its Iris pipeline |

The offline harness logged Realms authentication and sound-device errors. Successful rows
reached the integrated world and drew terrain.

The fixed cavern comparison uses seed `170000159059739488`, position
`-781.687 42.20451 -440.415`, yaw `-47.0°`, pitch `9.7°`, clear weather and day time
`4000`. The effect switched off and back on in the same world session.

The software launches verify rendering and the toggle. Hardware frame times remain unmeasured.
Other Minecraft releases, NeoForge, other operating systems, and simultaneous DH and Voxy
remain untested.

## Build

With JDK 25 and Gradle 9.6.0, run `gradle --no-daemon build`. The unit tests cover deterministic
transport, night, a shutter over the donor, a partition between donor and receiver, and a missing
voxel. The jar is written to `build/libs/`. The hosted build also uploads it as a workflow artifact.
[Check workflow](https://github.com/lkjsxc/sunsunlanthanum/actions/workflows/check.yml).

Read the design and renderer boundaries in [docs/architecture.md](docs/architecture.md).

Copyright 2026 lkjsxc. [Apache License 2.0](LICENSE) · [NOTICE](NOTICE).
