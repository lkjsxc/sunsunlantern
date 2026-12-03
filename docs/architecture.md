# Rendering architecture

## Target and boundary

Start with the Minecraft Java 26.3 client, Java 25, Fabric Loader 0.20.1 and Fabric API
0.168.0+26.3. Deliver one client jar and keep the transport calculation independent of the game
and loader. NeoForge, other Minecraft releases, dedicated servers and non-Linux clients are
outside the first verification matrix.
[Fabric 26.3 development notes](https://fabricmc.net/2026/09/15/263.html).

Use the game's existing terrain meshes and material passes on OpenGL and native Vulkan.
In the 26.3 client, RenderPearl's `GpuDevice` abstracts resource creation and render-pipeline
compilation across `GlDevice` and `VulkanDevice`. Its public device interface exposes render
pipelines, with no public compute-pipeline creation in the 26.3 interface. A GPU voxelizer would require additional
backend work. This slice computes bounded, camera-local one-bounce lighting from client block data
and writes it into existing terrain vertex lighting. Fresh cavern launches reproduced the effect
with both backends and both near-terrain renderers. It needs no custom GPU resource or raw GL.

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

## Prototype

Snapshot local client occupancy on the client thread, then calculate a compact immutable
irradiance field off-thread. Find exposed opaque faces, trace donor-to-sun and donor-to-receiver
visibility through loaded voxels, and transfer diffuse energy once. Missing space is treated
conservatively. Use deterministic samples tied to world cells so a stationary scene has no
frame-to-frame sampling noise. Use a bounded local field and discard stale results on world
changes. The client samples six rows per tick across a 48³ volume. Nearby block edits,
chunk arrivals or unloads, snapped camera movement and daylight changes invalidate the snapshot.
Only changed face-light sections are scheduled for new meshes. Add a local config toggle and an in-game
key for paired captures. Limit this slice to full-block receivers and neutral bounce carried by
the terrain lightmap. Texture albedo, color bleeding, translucent transport and far-field
lighting need their own representation and tests.

Verify the recreated cavern and outdoor control in the copied software harness. Software
launches establish function and visual evidence. Timing claims require matched off/on runs on
the leased Radeon 780M.
