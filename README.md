# Sunsun Lantern

Warm sunlight, soft bounced light and leaf-dappled shadows for Minecraft, built into the renderer. Works with Sodium and Distant Horizons.

Bounced sunlight reaches caves and interiors. Lantern reads nearby loaded blocks, traces which opaque surfaces
receive sun, then estimates how much of that light reaches shaded faces. A wall can block either
path, and a sunlit surface can contribute even when it is outside the view.

## Install and try it

For a ready-to-import Minecraft Java 26.3 instance with Sodium and Distant Horizons, see
the [Sunsun Lantern Pack](pack/README.md).

Use Java 25 and choose the jar for your Minecraft version.

| Minecraft Java | Fabric Loader | Fabric API |
| --- | --- | --- |
| 26.3 | 0.20.1 | 0.168.0+26.3 |
| 26.2 | 0.19.5 | 0.161.0+26.2 |

Put the mod jar in the instance's `mods` directory. Open **Sunsun Lantern** from Video Settings,
the Sunsun Lantern page in Sodium, or **Configure** in Mod Menu. Settings apply live and save in
`config/sunsunlantern.properties`. On Minecraft 26.3, **Full** enables all six settings,
including torch shadows and terrain reflections on water. **Fast** enables **Bounced sunlight**,
**Sky and haze**, **Wet ground** and **Torch light**, with sky reflections on water. **Off** uses vanilla lighting and water.

Try bounced sunlight on a shaded rock face near a sunlit opening and allow a moment for
terrain meshes to rebuild when toggling it. On 26.3, use **Direct sunlight and shadows**
to compare lighting near a tree or building.

Minecraft 26.3 also has a daytime atmosphere with a blue zenith, a directional sunset,
height-dependent distance haze and tinted block clouds. Distant Horizons 3.3.4 shares
the haze when its Blaze3D rendering engine is selected. The pack selects this engine
and uses the game's clouds.

Overworld water reflects the same atmosphere with ripples, sun glint and clearer
shallows. Full water adds reflections from visible terrain. The Water setting allows
either tier to be selected independently of the lighting preset.

Underwater, the Water setting controls how the biome's water colour and distance affect
visibility. Fast attenuates red light first and carries local torch and lantern colours
through the water. Water Breathing, Respiration and Conduit Power extend visibility.
Full also refracts the sky through Snell's window and adds shallow sun shafts and moving
caustics in sunlight. Off uses the game's underwater rendering.

**Wet ground** darkens exposed terrain in rain, gives stone a soft sheen, and leaves puddles
on flat stone, wood, and dirt. Puddles reflect the sky in Fast and can reflect visible terrain
in Full. Solid roofs keep puddles out, and leaves let some rain through. Puddles recede as the
ground dries over about a minute.

**Smooth edges** is the mod's anti-aliasing, on by default on 26.3 and outside the presets. It
gathers many frames into one image, so the edges of blocks and of distant land are smooth and
fine detail does not shimmer as you move. The hand and the interface are left as they are.

**Torch light** gives nearby opaque terrain smooth, directional light in each source's colour.
Both tiers let placed torches and lanterns cast light onto outdoor ground through doorways and
windows, with solid walls blocking the spill. Lantern light softens where it passes a sill or jamb,
and torch-lit ground adds a faint glow to the lower wall around an opening. Full also casts soft
shadows and adds a faint, gently flickering glow around flames and lanterns. Wet surfaces pick up the light, and Full water can show the
reflected glow in puddles. Off uses vanilla block light. Minecraft 26.2 keeps vanilla block light
in both available presets.

On Minecraft 26.3, hold a torch, lantern, soul torch or glowstone in either hand to light
nearby terrain in Fast or Full. The light follows your character and uses the same colour as the placed block.

Sodium is optional. An installation of Iris or Vitrail gives the shader-pack renderer
control of lighting, atmosphere, water and wet ground. The 26.2 jar provides bounced sunlight.

The effect covers nearby opaque Overworld terrain. Bounce extends farther across shaded cave mouths
and fades into dark recesses. The mod bakes
daylight-averaged bounce visibility into smooth skylight coordinates. Minecraft's lightmap supplies
day, night and weather without a terrain rebuild when the sun moves. On 26.3, sunlit donors also
carry a tint from their block map colour into nearby shaded surfaces. The 26.2 path uses neutral
reflectance. Both paths cover diffuse bounce within loaded chunks.

## Tested compatibility

The table records 26.3 in-world software launches on Linux. Driver and companion-mod versions
are part of each result.

| Mods alongside Lantern | Backend | Loads | Renders | Bounced sunlight | Route notes |
| --- | --- | --- | --- | --- | --- |
| Fabric API only | OpenGL 4.5, llvmpipe | Yes | Yes | Visible in the cavern | |
| Fabric API only | Native Vulkan, lavapipe | Yes | Yes | Visible in the cavern | |
| Sodium 0.9.2 | OpenGL 4.5, llvmpipe | Yes | Yes | Visible in the cavern | |
| Sodium 0.9.2 | Native Vulkan, lavapipe | Yes | Yes | Visible in the cavern | |
| Sodium 0.9.2 + Iris 1.11.7 | OpenGL 4.5, llvmpipe | Yes | Yes | Declined | Diagnostic shader pack loaded |
| Distant Horizons 3.3.4 | OpenGL 4.5, llvmpipe | Yes | Yes | No visible change at the outdoor control pose | |
| Sodium 0.9.2 + Distant Horizons 3.3.4 | Native Vulkan, lavapipe | Yes | Yes | Visible in the cavern | |
| Sodium 0.9.2 + Distant Horizons 3.3.4 + Iris 1.11.7 | OpenGL 4.5, llvmpipe | Yes | Near world rendered | Declined | DH/Iris GL render-pass errors reproduced without Lantern |
| Sodium 0.9.2 + Vitrail 0.13.0-beta | Native Vulkan, lavapipe | Yes | Yes | Declined | Diagnostic shader pack drew terrain |
| Sodium 0.9.2 + Distant Horizons 3.3.4 + Vitrail 0.13.0-beta | Native Vulkan, lavapipe | Yes | Yes | Declined | Diagnostic shader pack drew near and far terrain |
| Sodium 0.9.2 + Voxy 0.2.20-beta | OpenGL 4.6, Mesa Zink | Yes on reruns | Yes | Visible in the cavern | First launch had a native Mesa crash before world join |
| Sodium 0.9.2 + Voxy 0.2.20-beta | Native Vulkan requested | GL fallback | Yes on GL | Unresolved at the outdoor pose | Voxy explicitly rejected native Vulkan |
| Sodium 0.9.2 + Voxy 0.2.20-beta + Iris 1.11.7 | OpenGL 4.6, Mesa Zink | Yes | Yes | Declined | Voxy selected its Iris pipeline |

Minecraft 26.2 also rendered the cavern effect on Linux with the stock renderer on Mesa
OpenGL 4.1 and Sodium 0.9.2 on Mesa OpenGL 4.5. Native Vulkan and the optional shader and LOD
combinations on 26.2 remain untested.

The offline harness logged Realms authentication and sound-device errors. Successful rows
reached the integrated world and drew terrain.

The fixed cavern comparison uses seed `170000159059739488`, position
`-781.687 42.20451 -440.415`, yaw `-47.0°`, pitch `9.7°`, clear weather and day time
`4000`. The effect switched off and back on in the same world session.

The software launches verify rendering and the toggle. Hardware frame times remain unmeasured.
macOS, other operating systems, NeoForge and simultaneous DH and Voxy remain untested.

## Build

With JDK 25 and Gradle 9.6.0, run `gradle --no-daemon build` for 26.3 or
`gradle --no-daemon build -PminecraftVersion=26.2` for 26.2. The tests cover deterministic
transport, occlusion on both paths, missing voxels and fractional skylight. Each jar is written
to `build/<minecraft-version>/libs/` and uploaded by the hosted build.
[Check workflow](https://github.com/lkjsxc/sunsunlantern/actions/workflows/check.yml).

Read the design and renderer boundaries in [docs/architecture.md](docs/architecture.md).

Copyright 2026 lkjsxc. [Apache License 2.0](LICENSE) · [NOTICE](NOTICE).
