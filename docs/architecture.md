# Rendering architecture

## Target and boundary

Build separate Fabric jars for Minecraft Java 26.3 and 26.2 with Java 25. Pin Fabric Loader
0.20.1 and Fabric API 0.168.0+26.3 for 26.3. Pin Loader 0.19.5 and Fabric API 0.161.0+26.2
for 26.2. Both clients expose the terrain hook signatures used by the mod. NeoForge, other
Minecraft releases, dedicated servers and macOS remain outside the first verification matrix.
[Fabric 26.3 development notes](https://fabricmc.net/2026/09/15/263.html) ·
[Fabric 26.2 development notes](https://fabricmc.net/2026/06/15/262.html).

Use the game's existing terrain meshes and material passes on OpenGL and native Vulkan.
In the 26.3 client, RenderPearl's `GpuDevice` abstracts resource creation and render-pipeline
compilation across `GlDevice` and `VulkanDevice`. The public 26.3 device interface exposes
render-pipeline creation. Compute-pipeline creation would require additional backend work.
The bounce effect computes bounded, camera-local lighting from client block data and writes
it into existing terrain vertex lighting. On 26.3, a separate RenderPearl pass samples the
same world through a GPU occupancy atlas. Minecraft 26.2 uses the older Blaze3D API and builds
the bounce effect.

| Route | First-slice boundary | Evidence used for the decision |
| --- | --- | --- |
| Fabric with the stock renderer | Apply to near opaque terrain when section meshes are built. | The 26.3 client builds that terrain through `SectionCompiler` and `ModelBlockRenderer`. |
| Fabric with Sodium 0.9.2 | Apply the same field in Sodium's near-terrain mesher. Load its hook only when Sodium is installed. | The pinned jar uses its own `ChunkBuilderMeshingTask` and `BlockRenderer`, bypassing the stock terrain mesher. |
| Sodium + Iris 1.11.7 | Detect the installation, log the decision once and leave the effect off. | Iris's jar patches Sodium's block renderer, chunk vertex format and chunk shader path. Its pinned OpenGL route has loaded in the earlier software harness. |
| Distant Horizons 3.3.4 | Allow its own rendering. Sample only loaded, full-resolution chunks. | The pinned DH jar has its own LOD rendering path and light-texture hooks. Prior launches displayed far terrain on GL and Vulkan. |
| Voxy 0.2.20-beta | Allow supported GL routes. Sample only loaded, full-resolution chunks. | Voxy has its own LOD mesh pipeline and shader interface. Prior runs passed on GL 4.6 via Mesa Zink. That jar rejects native Vulkan and failed on llvmpipe GL 4.5. |
| Vitrail 0.13.0-beta | Detect the installation, log the decision once and leave the effect off. | Its jar patches Sodium's block renderer, chunk format and renderer initialization. The pinned Vulkan path has loaded with DH in the earlier harness. |

The prior launches establish the upstream routes. The README records fresh launches with this
mod. Keep simultaneous LOD mods, shader-pack rendering with the effect active, and any new
versions unqualified until tested. [Sodium release](https://modrinth.com/mod/sodium/version/mc26.3-0.9.2-fabric) ·
[Iris release](https://modrinth.com/mod/iris/version/vTN4NRGW) ·
[Voxy release](https://modrinth.com/mod/voxy/version/iIrM8ZKQ) ·
[Vitrail release](https://modrinth.com/mod/vitrail-shaders/version/Q3nKuPKJ).

## Bounced sunlight

Snapshot local client occupancy on the client thread, then calculate a compact immutable
irradiance field off-thread. Find exposed opaque faces, trace donor-to-sun and donor-to-receiver
visibility through loaded voxels, and transfer diffuse energy once. Five fixed daylight directions
approximate the average visibility of each donor. Write the result to the sky-light coordinate,
retaining its four fractional bits. Minecraft's lightmap responds to daylight and weather
without a terrain rebuild when they change. Missing space occludes the ray. Deterministic world samples
avoid frame-to-frame sampling noise. Use a bounded local field and discard stale results on world
changes. The client samples six rows per tick across a 48³ volume. Nearby block edits,
chunk arrivals or unloads and snapped camera movement invalidate the snapshot. Only changed
face-light sections are scheduled for new meshes. The local config and the B key provide
paired captures. Limit this slice to full-block receivers and neutral bounce carried by
the terrain lightmap. Texture albedo, color bleeding, translucent transport and far-field
lighting need their own representation and tests.

Verify the recreated cavern and outdoor control in the copied software harness. Software
launches establish function and visual evidence. Timing claims require matched off/on runs on
the leased Radeon 780M.

## Sun shadows

The 26.3 client stores a 128 × 96 × 128 block window in a 1.5 MiB R8 atlas. Each texel
packs material occupancy and sky light. The first texel also marks sections containing
occluders, so rays can skip empty sections. Each 16³ section owns a fixed 64 × 64 tile, wrapped
by world section coordinates. Moving the window preserves overlapping tiles. Chunk arrivals,
unloads, block edits and sky-light changes invalidate sections. The client reads dirty tiles
over several ticks and uploads tiles whose bytes changed. Full opaque blocks stop sunlight.
Leaf blocks attenuate it, and missing tiles contribute no occlusion.

After the main opaque pass, the shadow shader reconstructs camera-relative position from depth
and the live projection and view matrices. It identifies full-block faces and traces toward the
Overworld sun. World-aligned blue-noise phases the ray offsets, and a growing footprint
smooths grazing contact with exposed voxel edges. Leaf density varies by block, with a
world-aligned porosity pattern along the sun direction. Faces turned away from the sun retain
sky fill with full direct-sun loss, and grazing faces transition over the first few degrees.
The pass multiplies the existing terrain color by the retained light. Leaf shadows apply
subtler tint and lower contrast on vertical faces. The pass runs before translucent terrain
and features. Sky light limits the effect in interiors,
and low sun, rain and receiver range fade its strength. The receiver approximation covers
full-block faces. Partial blocks, thin cutouts and far terrain need explicit material data for
accurate coverage.

Use **J** to toggle sun shadows on 26.3. The binding is configurable in Controls and persists in
`config/sunsunlantern-shadows.properties` as `sunShadows=true` or `sunShadows=false`.
Iris and Vitrail own the terrain pass when installed.

Optional JDK Flight Recorder event `sunsunlantern.TerrainWork` measures a snapshot tick,
a worker solve, client remesh scheduling and a stock or Sodium mesh job. On 26.3 it also
records world render starts and durations. The event is disabled by default. The `sections`
field counts dirty requests for remesh events. The mesh events measure complete jobs, including
vanilla or Sodium work that would run with bounce disabled.

## Direction

Extend the incremental GPU representation with face materials and versioned dirty regions. Use one shared world-space radiance cache or a
probe grid for near-terrain indirect diffuse light. Keep donor visibility independent of
camera submissions. Update only affected cache regions, and feed the same material contract
to the terrain and later to dedicated adapters for distant terrain.

Compare the RenderPearl raster pass against a small backend extension that exposes the same compute contract through
`GlDevice` and `VulkanDevice` where available. Keep capability checks, storage-image formats
and synchronization in those adapters, and qualify both engines against the reference.
Keep the render-pass implementation for devices without the required compute support,
including an OpenGL 4.1 path if it meets the visual and frame budget.

Add physical terrain materials and renderer-owned sky, clouds and water after establishing
linear light and fog contracts. Use shared aerial perspective across near terrain, distant
terrain and water. Introduce temporal upscaling after feeding world, camera and material motion
into disocclusion and reactive masks. Compare quality and total cost against the same scene at
native resolution on each backend.
