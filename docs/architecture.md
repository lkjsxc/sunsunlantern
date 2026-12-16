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
| Distant Horizons 3.3.4 | On 26.3, share atmospheric haze and GI receivers with its Blaze3D renderer. Read archived blocks, merged cells and far heights through the terrain provider. | The pinned DH jar supplies LOD geometry and the stored terrain for these reads. |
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
changes. The client samples up to six rows' worth of columns per tick across a 48³ volume.
Block edits and chunk arrivals or unloads refresh the affected columns, including the wider
east-west sun horizon. Snapped camera movement starts a fresh snapshot. Only changed
face-light sections are scheduled for new meshes. The local config and the B key provide
paired captures. The lightmap carries the scalar lift for full-block receivers. On 26.3, the same
visibility and transfer weights accumulate the material's linear red-minus-green and
blue-minus-green from block map colours. The material colour is an approximation of texture
reflectance. The worker publishes two signed bytes per face with the scalar field. It weights each
face using the receiver's own sun visibility and limits saturation from vegetation and earth colors.
Transport fades out at 10 blocks in the open. Sheltered faces can also receive a weaker contribution
out to 15 blocks, weighted by their shade. Both distances require an uninterrupted path to a sunlit donor.
The opaque pass blends samples between exposed coplanar faces and stops the blend at a solid
partition. Daylight chroma fades with camera distance and toward the edges of each world-space
snapshot. The texture updates only when the worker publishes a new field.

Verify the recreated cavern and outdoor control in the copied software harness. Software
launches establish function and visual evidence. Timing claims require matched off/on runs on
the leased Radeon 780M.

## Sun shadows

The 26.3 client stores a 128 × 96 × 128 block window in an RG8 atlas. The voxel tiles occupy 3 MiB.
Seven bits of the red channel encode
either an opaque material or a non-solid material with four bits of sky light. The high bit
of the first texel marks sections containing occluders, so rays can skip empty sections.
Each 16³ section owns a fixed 64 × 64 tile, wrapped
by world section coordinates. Moving the window preserves overlapping tiles. Chunk arrivals,
unloads, block edits and sky-light changes invalidate sections. The client reads dirty tiles
over several ticks and uploads tiles whose bytes changed. Full opaque blocks stop sunlight.
Leaf blocks attenuate it, and missing tiles contribute no occlusion.

After the main opaque pass, copy the opaque color and reconstruct camera-relative positions
from depth and the live projection and view matrices. The shader identifies full-block faces
and traces three rays toward the same sun direction the Overworld sky renderer uses.
World-aligned blue noise phases the samples, and their growing footprint smooths grazing
hits while keeping contacts sharp. The length of each path through leaves controls its
transmission. Dense paths transmit around one fifth of the direct light, with occasional
brighter flecks aligned along the sun direction.

Keep a cool sky fill in shade and scale direct sunlight by the terrain color, face incidence and
transmission. A lower gain near zenith keeps sunlit terrain from washing out. The sun stays
neutral-warm overhead and turns gold-orange at low elevation. A quadratic shoulder fits the
direct term into the remaining color headroom to retain bright texture detail. This
pass composites from the already lit opaque render target. Its receiver and exposure tests
limit work to nearby terrain with skylight, and the pass switches off at night. Sun elevation,
rain, thunder and receiver range fade the effect. Transparent terrain and features draw
afterward. Partial receivers and the far terrain require their own material data.

The **Direct sunlight and shadows** setting on 26.3 persists as `sunShadows` in
`config/sunsunlantern.properties`.
Iris and Vitrail own the terrain pass when installed.

Optional JDK Flight Recorder event `sunsunlantern.TerrainWork` measures a snapshot tick,
a worker solve, client remesh scheduling and a stock or Sodium mesh job. On 26.3 it also
records world render starts and durations. The event is disabled by default. The `sections`
field counts dirty requests for remesh events. The mesh events measure complete jobs, including
vanilla or Sodium work that would run with bounce disabled.

## Daytime atmosphere

The 26.3 sky pass draws the atmosphere behind the sun, moon and stars, using the world
projection including camera bob. Its daylight direction and colour curve come from
the existing direct-light shader. Rain and thunder desaturate the sky and increase
extinction. Tint applies to the game's cloud faces after they are shaded by face and
uses their existing mesh, opacity and transparency passes.
The Sky and haze setting enables this pass and persists as `skyAndHaze` in
`config/sunsunlantern.properties`.

The same haze calculation uses camera-relative positions from near opaque depth and
from the Distant Horizons 3.3.4 Blaze3D depth before its colour composite. Near
terrain shares its opaque pass with direct light when both effects are active. Haze
starts at 24 blocks and weights density by altitude along the ray. It samples
skylight in the air along that part of the ray using the same loaded-block atlas
as the terrain lighting pass. This keeps deep cave walls dark when the camera is
outside. Beyond the sampled area, haze continues from the last available air light.
It preserves target alpha so the LOD fade can blend the two renderers as usual.
The Distant Horizons adapter replaces its fog during Lantern daylight frames.
The pack retains vanilla clouds and selects the Blaze3D LOD engine.
Skylight at the camera also fades the atmosphere under cover. Night and non-Overworld
dimensions use the game's atmosphere. Near translucent materials draw after the near haze.

## Water

The 26.3 Overworld water pass uses the existing stock and Sodium translucent
terrain geometry. It recognizes still, flowing and overlay water sprites by their
stitched atlas bounds. The same material shader runs in both terrain renderers.
It reads opaque depth captured before transparency to estimate the path to the
bed and attenuates the copied bed color by wavelength. A Fresnel term and two
animated normal waves shape the sun glint and reflections of the shared sky along
the reflected ray. Perpendicular depth reduces extinction and moves the strongest
shallow-water reflection toward grazing angles. During rain, a local texture of
the client's precipitation heights gates procedural rings and softens reflections
on exposed water. Thunder raises the impact density. The game handles visibility,
sorting and transparent blending, including its optional order-independent
transparency path.

Full water also traces against the scene depth for nearby terrain reflections.
It samples the same lit color copy and fades back to the sky as the ray nears
screen edges, loses depth support at silhouettes or exceeds its range. The Fast
tier uses the sky for all reflections. The `water` setting is applied each frame.
Distant Horizons continues to render its own far water.

When the Overworld camera is underwater, a composite after world transparency applies
environmental and render-distance fog together. It uses the camera's biome water tint,
distance reconstructed from scene depth, and the game's current water fog ranges.
A per-channel Beer–Lambert curve attenuates red first and limits extinction to the
environmental visibility budget. Respiration, Water Breathing and Conduit Power extend
the range. The composite reuses the terrain block-light grid and applies absorption after
diffuse coloured block light. A daylight filter reduces red in surface colours with
the submerged path length while retaining luminance. The scattering colour follows the
biome, and the original water fog supplies the daytime distance brightness. Fast
retains the game's translucent underside in shallow water. Away from daylight the
scattering colour settles into navy.

Full projects through the surface height of the camera's water column, while
preserving submerged water faces below that surface height against glass and
underwater pockets. The air-to-water refractive ratio sets Snell's window and
the direction of sunlight in the water, with a softened rim transition and
semi-transparent murky tint in shallow green biomes. A shallow
shaft term fades by 16 blocks. Caustics and shafts use the terrain occupancy trace and
skylight. Caustics fade by eight blocks, and shafts also require sky access above the
camera's water column. The local column supplies the surface height. The composite samples
the world's final depth so translucent faces can retain their positions in front of the surface.
Blindness, Darkness and other camera media keep normal fog.

## Wet ground

The 26.3 opaque terrain pass shades wet surfaces before aerial perspective and
transparency. Wet terrain and water share the rain rings'
precipitation height atlas and biome check. The atlas also stores precipitation heights
with leaves excluded. Ground receives full rain above both heights and half rain below
leaves but above solid cover. The shader blends exposure between adjacent column centers
to soften roof and canopy boundaries. The wetness follows the world's interpolated
rain level, building over about 20 seconds and drying over about 60 seconds at normal
tick rate. It resets on world changes. The atlas stays active during drying.

The terrain volume uses vanilla block tags and a small material table to group wet
surfaces. Porous materials darken most. Grass blocks, moss and plants darken moderately.
Stone and planks pick up a stronger rough sky sheen at grazing angles. Leaves and ice
absorb little. The solid classes cast the same direct-sun shadows. Wet shading also
covers the inset tops of paths and mud and crossed plant geometry.

World-space depressions form from two bands of noise on eligible upward faces. The
same rain exposure and accumulated wetness raise or lower the water line within each
depression. The local column also gates standing water at solid roofs. Separate
thresholds govern dirt and gravel, stone and planks, and brick. A soaked band
follows the water line. The flat water film softens the underlying texture and
carries a brown sediment tint on dirt, paths and gravel. The alpha.9 ring function
supplies rain crests on the film. Fast reflects the shared sky and sun with
Fresnel reflectance. Clear skies brighten the film at grazing angles and sharpen
the sun glint. The color of the bed and sediment affects transmitted light
through the film. Full also uses the water depth trace against the original opaque
scene color, with tighter sampling for posts and other narrow features. The trace
tapers back to the sky where it loses depth support.
The `wetGround` option applies live, and the Water tier selects the reflection method
when Wet ground is on.

## Torch light

Minecraft 26.3 gathers loaded block-state emitters during the same incremental section
capture. The green channel of the occupancy atlas holds local emission so the pass can
leave emissive block faces intact. The source grid bins emitters into eight-block cells and retains the
eight nearest to each cell centre whose radius can reach the cell. Section changes
update the grid, including emissive state changes and chunk unloads. The vertex mesh
and the game's light propagation stay in place.

The opaque pass rebalances the existing light's colour and adds smooth, directional
falloff. It preserves the base texture and brightness in the centre of each pool and
damps the effect on sun-exposed faces. In both tiers, upwards-facing outdoor ground
receives extra spill from up to three placed torches or lanterns. A direct ray to the
flame must clear opaque blocks, including the source's attachment. For lanterns, three
vertical strips sample visibility across the emitter, so a sill or jamb can block part
of the light. The three strips read packed 16-block solidity masks from the atlas.
Each strip uses its own intersection distances to clip against the same occupancy data.
The source grid skips exterior lantern traces when the section snapshot shows no
connected skylit voxel in reach. The search includes diagonal neighbors and keeps
tracing when it reaches unloaded data or its search limit. Changes in nearby
sections refresh the result. An exposed lower wall can receive light from one nearby ground sample
per torch, with a clear path required on both sides of the bounce. For other receivers,
Fast evaluates colour and falloff without shadows. Full traces up to three nearby lights
with penumbrae that widen away from the occluder. Those traces exclude the attachment and
retain a 44% diffuse share at full occlusion. Solid emitter traces end at the emitting face.

Flame and lantern brightness varies smoothly by world position and time. Small
depth-tested quads add a halo at the flame. Wet surfaces take on local colour, and
Full adds a narrow reflected streak with a fading tail alongside the scene trace. The existing
rain-ring normals bend and break up the lantern reflection.

The Torch light setting uses `torchLight=off|fast|full`. It applies live, is bypassed with
Iris or Vitrail installed, and is absent on 26.2. The occupancy window and per-cell list
bound the reach of placed emitters.

A torch, lantern, soul torch or glowstone in either of the local player's hands adds a
point source near that hand. The client samples both items on its tick and positions
the sources from the interpolated player pose each frame. Held emitters reuse the
placed palette and falloff. They add light to the scene through the live lightmap's
ambient baseline, since the terrain mesh contains no light from the held item.
Full traces visibility through the block atlas, which has no entity casters. The
held pipeline binds its own two-source uniform only while a supported item is held.

## Smooth edges

Anti-aliasing on 26.3 is temporal and covers the whole level view: vanilla or
Sodium terrain, entities, the sky, the mod's own passes and Distant Horizons
terrain. `ViewJitterMixin` moves the frame's projection by a part of a pixel,
one of eight Halton offsets, just before `GameRenderer.renderLevel` hands it
to the projection buffer. Every pass reads the projection after that point,
so all of them move together; a fixed shift of 64 by 36 pixels
(`-Dsunsunlantern.viewShiftProbe=64,36`) moves a whole captured frame as one
image. Culling uses a separate matrix and is not moved.

After the level is drawn and before the hand, `TemporalResolve` gathers the
frame into a kept image and shows the kept image:

- Each pixel finds where it was in the previous frame from the depth nearest
  the camera among its 3x3 neighbours, the previous view-projection and the
  camera's move. Taking the nearest depth lets an edge carry its outline.
  Distant Horizons terrain is not in this depth and is taken as far away.
- The kept image is read there with a Catmull-Rom curve in five readings, so
  it does not soften a little more with every frame of motion.
- What was kept is held to the range and spread of the 3x3 neighbours in the
  new frame, taken as brightness and two colour differences. Neighbours of one
  material differ in brightness far more than in colour, so a kept colour of
  another hue is held out; bounds in red, green and blue let a pig through as
  a pink tint on the stone behind it.
- The result is one part new frame to nine parts kept where the kept colour
  lay inside those bounds, rising to 85 parts in a hundred of the new frame
  where it lay more than about one width of the bounds outside. Nothing
  describes how an entity, a particle, rain, a cloud or water moved, and such
  a pixel would otherwise show the bound's edge for many frames: a moving
  animal was soft and left a trail, and rain was thinned. It is stored in
  16-bit float so that the slow mix does not stall on 8-bit steps.
- The kept image is written to the main colour through a light sharpening
  held to the four neighbours. The stored image is not sharpened.

The kept image starts again after a change of window size, half a second
without a frame, or a camera jump of more than 32 blocks. The cost is two
full-screen passes and two colour images of the window's size. The setting is
**Smooth edges**, on by default, outside the presets, and off with a shader
pack; `-Dsunsunlantern.antiAliasing=false` forces it off.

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

## Diffuse transport on 26.3

Full and Fast use multi-bounce lighting on 26.3 stock and Sodium opaque terrain.
Both use the existing `bouncedSunlight` setting, which defaults to `true`.
The Off preset sets it to `false`, and an explicit `false` in an existing
configuration carries forward. `-Dsunsunlantern.gi=false` selects the legacy
skylight path when bounce is enabled, as does the 26.2 build. A JVM option
cannot enable bounce against the saved setting. With Iris or Vitrail installed,
Lantern leaves the terrain to the shader-pack renderer.

A client capture adds map-color reflectance and placed light sources to the
staged shadow sections. Captures with no placed emitters share an empty
neighborhood table and retain their independently sampled held lights. For unresolved sections inside the capture volume and
world height, the client checks each needed loaded column once per snapshot.
Sections above both the highest non-air section and all motion-blocking heights
contain only air, have no emitters and have open sky throughout. They share an
immutable reference with equivalent fully captured sections. An unloaded column
stays unknown. These metadata checks do not copy voxels or submit shadow tiles.
The lighting worker takes immutable section references and advances a 32³
world-space, six-face cache. Directional daylight, diffuse sky
and placed lights inject primary illumination into the same linear RGB field
and share material, visibility and indirect transport. One bounded worker
slice can run per render frame. Rays use conservative voxel visibility and
stop at unknown geometry. Full gathers 24 ordinary donor directions up to 18 blocks and advances six
indirect sweeps with a 1.5 ms slice. Fast gathers 12 ordinary directions up to 12
blocks and advances four sweeps with a 0.75 ms slice. Nearby geometry has its own
donor budgets, including 24 directions for a planar upward Fast face under cover.
The donor gather also supplies the coarse sky fraction used for exact shade and
transition matches. When the gather sees both sky and occlusion, Direct uses a
separate cosine-weighted disk with 96 directions in Fast and 128 in Full. Each
equal-area annulus samples four quarter turns. Only rising rays can reach sky.
These rays use the same reach, endpoint sky test, edit dependencies and one-ray
worker steps as the donor gather. Every
sweep reads the preceding sweep's radiance and skips rows without receivers.
A primary scan that finds no receivers finishes after any retained rows have been cleared.
Use `-Dsunsunlantern.giQuality=fast` or `full` to measure the GI tiers with
other settings held fixed.

A world or quality change starts with an empty publication. A confirmed block edit
patches the captured voxel, source list and the edited heightmap column before the
next draw. Changed sections are immutable once the render thread hands them to the
worker. Independently replaced geometry and chunk loss discard uncertified light.
A break or a placement whose neighboring air components each reach sky or a source
keeps the last accepted radiance. A placement checks each neighboring 26-connected air component against the final
geometry for that draw. A component with no sky-open cell or emitter loses its
air and the solid cells on its six face boundaries immediately. A one-block shared
wall has a single validity byte for both sides. The flood uses world coordinates
and may leave the display domain. It intersects the result with the new domain
before converting to atlas slots. Placement checks share their proofs across the draw,
using bitsets inside the domain and exact world coordinates outside it. A diagonal
air connection counts as open.
For a removed source, every direct ray and every donor-to-receiver ray stays in
the air component of an emitting outlet. The flood from the old air position or the
exposed cardinal sides of a solid source therefore covers all its bounce orders.
When a break opens a previously source-less component, settled dark receivers in that
component can show their first positive estimate from primary light or either of the first two
indirect orders in both tiers. The worker
visits those rows first, reads the same complete preceding bounce order, and confirms
each early recipient with the final result. Its outgoing black endpoint retains coverage
with no visibility class. The first positive contribution keeps the class of the face
that received it, including when another edit interrupts the fade. Previously lit and mixed-face receivers keep
their warm batch. Adding an emitter at a confirmed block position uses the same
early admission in its connected component. In an unbounded component, eligibility
can include the whole domain, and only its certified dark receivers can publish an
early positive estimate. An unproved former closure selects the ordinary final update. A settled,
fully submitted source snapshot is required for the source-removal proof. An ordinary blend or
unfinished predecessor may still carry light from an older opening. A blend confined to
consecutive sun keys retains the same geometry and emitters. A later non-solar ticket
drops that proof for any surviving blend. A dark sun target qualifies for reopening
only when every earlier receiver face also has full coverage and zero radiance. In that case,
or when a search reaches unknown terrain or its budget, the renderer drops the
whole near publication without masking it: every receiver takes the far table,
which holds the same light more coarsely, until the near field has solved
again. Masking them black instead blanked the ground around the camera for
seconds when a lamp 40 blocks away went out. The optional GI timing log records
the reason and the number of cells. Every geometry revision rejects older results and unfinished uploads.
The worker uses section changes to rebuild affected links. A camera recenter keeps the overlapping world cells in a wrapped texture and
invalidates new cells through a separate validity texture. It needs no radiance
copy. After a completed solve, a shift along X clears the departing spans in
previously encoded rows, while an interrupted scan still checks every row.
Camera rotation needs no transport work.

Sun and rain updates coalesce while a compatible solve completes. A newly
added emitter or a publication with no certified receiver can show primary and
early indirect results. This includes a recenter whose overlap contains only
empty cells. A recenter that retains even one certified face, including an
exactly black face, stages final rows while the old light remains visible.
After a fully submitted solve, a same-domain geometry edit encodes final rows only
where a face, direct term, first bounce, final bounce or inspection channel may have
changed. Re-tracing an affected donor link requires a gather; the row needs a
radiance write only when the resulting receiver data may have changed. The render thread includes selected exposure samples and certifies unchanged cells
against their accepted predecessor. An interrupted transfer uses complete final rows
to re-establish staged cells. Both paths use the ordinary per-draw transfer budget.
Warm source updates use the same final-row staging. After the last accepted upload for that solve, all changed
cells begin their transition together. A superseded batch stays at its old
appearance until a current result confirms or replaces it. The worker computes
the nonempty Jacobi orders and skips encoding intermediate warm targets. A warm
worker slice uses a 0.5 ms cooperative deadline. If an unpublished order
finishes early, the worker starts the next order during the remaining budget.
Cold solves retain the quality preset's original deadlines and early publication barriers.
Bit-reversed traversal distributes early cold updates across the domain. After a
wholly new row publishes primary, an intermediate bounce with identical encoded
content can skip the upload. Retained rows, first primary and every final row keep
their ordinary publication and stale-clear checks.

A sixth RGBA16F texel per face stores the previous displayed incident color and
its local coverage. When a target changes during a transition, the render thread
takes the current blended color and coverage as the new starting point. The
render clock advances at 0.54 of the transition per second with a 0.09 per-frame
limit after a stall. Each transition starts on the next of 252 clock ticks per unit of progress,
with a start delay below 7.4 ms at the ordinary rate. Between integer R8 codes, a fractional
tick in the camera uniform keeps the blend continuous even on high-refresh displays. The old and new sky visibility
determine which neighbor contributions can cross a face edge as the change
progresses.

On a fully submitted warm predecessor, a single forward time-bin step with unchanged
weather, geometry, domain, quality and emitters uses a shared linear sunlight weight.
Only settled or already sun-blending receivers participate. A newly staged target
freezes the currently displayed light. At release, the preceding release interval on
the stall-limited draw clock (initially six seconds) supplies the duration budget.
The current solve/staging lead and one bounded draw are reserved for the next
staged row. Durations at or below the ordinary fade use the ordinary clock. The
weight keeps advancing after daylight stops. An unexpected early reversal starts
from the displayed endpoint at transfer.

A participating full-coverage face stores its release tag in the history coverage
word, outside the normal zero-to-one range. While its R8 code is 2, its tagged
uniform weight is zero until release. The renderer and CPU trace decode each
neighbor independently. Four tag/weight pairs (32 bytes in the existing per-draw
uniform) cover overlapping releases. No texture update is needed between their
first and last draws. At completion the validity mask returns to 255. A published matching face contributes its measured radiance even when
that value is exactly zero. An individual sample becoming lit therefore cannot
change the filter's geometric weights. An absent face cannot contribute, a
revoked receiver returns black before filtering, and the diagonal requires both
intervening faces. Direct-beam faces keep their unfiltered local value. An unseen receiver can fade from coarse lighting. A revoked receiver
starts from confirmed black. Closing off a source-less room or removing an emitter
immediately masks both endpoints of its affected receivers. A displayed blend retains the original supersession
time of its oldest incompatible source. At 20 seconds a released replacement takes
over immediately, while a still-staged receiver returns to pending until refreshed.
With a live block atlas, a Sun-only change in an unchanged scene, domain and weather
issues a revision on the same lifetime. The direct trace and sky and bounce strengths
follow the current frame. This prevents valid faces timing out into coarse rectangles
on slow solves. A subsequent incompatible change retires that whole family together.
The render thread scans the atlas for expired sources only when a supersession reaches its deadline.

The toroidal atlas takes 10.5 MiB. Each displayed cell takes 336 bytes.
A draw can submit 182 radiance cells (61,152 bytes) in at most 16 texture writes
plus one 32 KiB validity mask. The renderer trims empty row ends and skips the
largest interior gap of at least four cells. Toroidal wrap and primary admission
can split those spans further. A partial row resumes on a later draw only while
its ticket remains fresh. An accepted cell with no receiver is masked until a
subsequent radiance write establishes new geometry. Recenter retains overlapping
world slots without a radiance texture copy.
The render thread retains two four-component half-float endpoints, previous
visibility and a transition clock for each active slot. The R8 mask holds pending
(0), revoked (1), held or waiting for its start tick (2), active (3–254) or settled (255) state. Progress, staging,
completion and revocation share one mask upload per frame. A settled pipeline
omits the history texture reads from both the receiver and its neighbors.
Frame intervals, first visible indirect, completion of worker sweeps, and the
time at which a displayed transition settles are separate measurements.

Each exposed face stores primary, first-bounce and higher-order incident
linear RGB, sampled sky visibility and self-emission. The terrain shader
samples the texture before the game's lightmap multiply so lighting can affect
the actual block texture. The solver's albedo for a donor uses its block map
color. Water retains its existing underwater path. Full-block face normals
are implicit in the atlas addressing and can be used with the outgoing
diffuse field by a future reflection pass.

Across a surface the shader blends a face's light with the faces of the same
direction beside it. Light from the Sun and the sky is shared by how alike the
faces' sky visibility is, so the edge of a roof's shade and of a shadow stays
where it is. What lamps gave is shared by every such face whatever sky it
sees: a lamp's light has no edge there, and the floor before a lit doorway,
where each square sees a different share of the sky, was otherwise drawn in
squares of one brightness each.

The bounce does not stop at the last sweep. Fast makes four sweeps and Full
six, each from the whole sweep before, and the first of them stay as they are:
the first bounce and the early pictures of a cold solve are theirs. Before the
rows of the last sweep are sent, every face that sweep still moved by a 256th
of its light, measured against the sweep before, goes round again with the
faces that see it, each pass from the whole pass before, until no face moves
by such a step or 48 passes are made. What is shown as the higher orders is
that settled light. Dark stone ends at once; a room of pale blocks, which gives
back most of what falls on it, goes on for ten passes or more and ends with
half as much light again in its depth. The near solver keeps the settled light
beside the last sweep and makes it again from that sweep whenever a solve has
gathered anything, so a field holds the same light by whatever edits and moves
it came to a world, and a solve that gathers nothing keeps it. The far solver
makes its passes in place over all groups, and its last sweep says whether any
is wanted. The step that ends a pass is taken against each solve's own light,
so two sources solved together can differ from their sum by that step in the
higher orders. `-Dsunsunlantern.fixedBounces=true` ends on the last sweep as
before, for comparison.

Use `/lanterntransport color` for ordinary shading. The other choices are
`source`, `direct`, `bounce1`, `bounce2`, `sky_visibility`, `fog` and
`blockers`. The bounce choices show incident light before application of the
receiver's texture, and blockers shows the resolved opaque face coverage.
The fog layer shows vanilla fog and Lantern haze when eligible, including the
shared haze applied to Distant Horizons' Blaze3D terrain. Shader-pack renderers decline the prototype, as with the other
Lantern terrain effects.

`VoxelTransportTest` includes the model room, a closed shutter and a sealed
witness. Its offline reference uses the same voxel geometry and light
parameters and independently samples whole diffuse paths. Its command-line
entry point emits component RGB, convergence and the alpha.24 skylight and
chroma encodings for the fixture.

### Near-field directional visibility detail

The transport center remains one sample per face. Full diffuse receivers facing the
primary beam also carry a shading-only 3 × 3 binary visibility mask within a
Chebyshev cube around the camera block captured at ticket issue: radius 8 in Fast,
12 in Full, clipped to the domain. Each additional lane starts at a subcell center
(one third of a block from the center along either tangent), uses the same
56-block conservative ray, and yields before another ray. The old center ray is
bit 4. A cached footprint certificate skips the other eight rays when translating
the center cannot change visibility. Geometry changes invalidate that certificate;
a range-limit tie on the normal slab cannot use it. A terminal unknown cell keeps
the certificate only when all eight in-plane neighbors are also unknown. Each lane
then either reaches sky or copies the lit center bit without hitting a full cube.
Mixed known/unknown footprints still trace their lanes. Partial, inset, medium and
uncertified unknown blockers copy the center result. An unsupported blocked center
has no detail. Certified exits to open sky retain the existing ray's sky result.

These directional rays retrace on every ticket, like the original primary ray.
They do not attach the shorter 12/18-block donor dependency recorder. Neither
mask bits nor their Sun index affect primary RGB, visibility class, donor links,
first bounce, or higher bounce. The first-bounce texel's unused alpha holds nine
bits and a two-bit Sun index; only mixed masks are stored, and zero means no detail.
All mask words are integers below 2048, exactly representable in RGBA16F.

### Live direct visibility

With a live volume, the 26.3 renderer fills depth for opaque and cutout
terrain together before shading it. The first draw uses the original terrain
shaders and masks colour writes. During pipeline compilation the original
draw can write colour too. Both stock and Sodium use reversed depth with
equality allowed. Replaying their prepared meshes in the same render pass
lets the depth test reject hidden fragments before the expensive trace.
Ties can still shade more than once. All material inputs and the two rays
come from the current frame. Wireframe, entities and translucency bypass
the extra draw.

The live beam uses two opposite samples of the current disc per lit fragment.
One result serves near and coarse coverage and both display endpoints. Face-local
blue noise rotates the diameter in a basis continuous across zenith. The existing
block atlas supplies cubes, shape boxes, section skips and leaf paths. The trace
fades over the last 17 of its 52 blocks. Receiver distance and atlas edges also
limit its contribution.

The primary and thirds rays already tested the solved direction. Save the
farthest local obstruction among the shaded samples in two-block units, rounded
up to 17 (34 blocks). Zero indicates no obstruction. Code 31 preserves shade
from unknown exits, longer rays, coloured media, far heights or cells without
block detail. A far lane protects a mixed face conservatively. A local obstruction
can be replaced where the atlas reaches it. When the solved and live directions
diverge substantially, the old shade loses authority. No fragment retraces a
solved direction to find the old caster.

The centre still needs capture through the retained blocker. Each live disc
ray checks the green capture bit at every section header it visits, including
a section skipped because its red byte has no casters. A conditional smoothing
read can cross a section boundary too. Count that dependency on entry to the
voxel being smoothed. Keep the smallest missing distance on either ray or the
distance at which a ray leaves the atlas. For a missing entry at or before
the endpoint's retained blocker, keep its solved shade subject to the usual
lit share and direction agreement. A missing entry farther away leaves the
live estimate in place. This may miss a hidden caster beyond the sampled
reach. Apply each endpoint's test before mixing and reuse the live result
for both the near field and coarse tables.

For the near field, bits 1–5 and 6–10 of the emitted-light alpha hold target
and previous reach, respectively. Bit 0 keeps its inset meaning. A retarget
retains the mask, class, reach and direction of the same endpoint. A seventh
RGBA16F texel per face holds both directions, two stereographic coordinates
each. These survive issue without publication, a zero mask, mask key reuse
and an interrupted release. The CPU retains one packed direction per target
slot and one per previous face. Coarse faces use bits 15–19 of their key
flags and keep each table's direction in the beam and sky alpha channels.
Compute the held beam and replacement coverage for each source before mixing.
Only the white beam is omitted from live near RGB.
The coarse route subtracts the white share it actually holds. Both blend the
right to replace shade between display endpoints, leaving glass transmission
with its original solve and masking revoked light. A zero source denominator
has no strength ratio to apply to the prior endpoint and leaves it unchanged.

### Retained Sun detail

The renderer retains four immutable transport Suns and their ticket camera/radius
Regions in 192 uniform bytes, separate from the four release-clock groups. Each
48-byte std140 entry contains direction/power, beam RGB, and a camera-block-center
anchor plus the outer cutoff. World anchors are rebased against the current domain
only for upload. A fragment selects its nearest subcell using
world Y/Z for X faces, X/Z for Y faces, and X/Y for Z faces, with the lookup pulled
toward the center in the outer band as below. After baseline spatial filtering it
adds (selected bit minus center bit) times that retained Sun's unshadowed face beam.
A zero word returns before reading any retained Sun, and each endpoint loads its
Sun/Region once. Bounce and sky inspections and zero-coverage color fragments skip
detail evaluation. Crossed plants use the supporting upward face and world X/Z;
inset tops use the same indexing, with no detail word on an inset-only receiver.
Direct and source inspections include this correction; bounce inspections do not.
Pending, absent, revoked, coarse and far-LOD routes keep their existing early exits.

The previous mask occupies the higher-bounce texel's spare alpha in the packed
display history. Mask-only changes join the existing staging/release clock. Each
endpoint receives its own correction before temporal blending. An interrupted
transition retains the nearer endpoint's binary word while the center RGB follows
the existing displayed-light reconstruction. That reconstruction can contain less
light than the retained beam. Subtractive detail is capped per RGB channel by the
endpoint's available surface light before blending, so a negative old endpoint
cannot cancel a positive new one. Lit-center full faces are unfiltered; any inset
height adjustment is applied before the cap.

The last two blocks of each cube pull the lookup toward the face center. The
weight remains clamp((radius + 0.5 - distance) / 2, 0, 1), where distance is the
fragment's Chebyshev distance from the ticket camera block center. For each tangent,
q = 0.5 + (fract(plane) - 0.5) * (1 + 2w) / 3 selects the nearest subcell. At w=1
this is the original 3 × 3 mask. At w=0 every fragment uses the center bit and has
zero correction. Between them the center subcell's boundary moves from 1/6 to
1/2 block from the face center. The correction keeps full contrast; it does not
crossfade the whole-face and subcell edges. Fast and Full use the same rule.
Each endpoint retains its own Region; live camera movement cannot move an
unreleased endpoint's boundary. Cube movement joins the ticket's existing release.
Apply the per-channel subtraction cap and then temporally blend the two endpoints.

A key identifies both Sun and Region, including camera moves under an unchanged
Sun. It stays reserved while either drawable endpoint references it, even when
that endpoint's current taper is zero. If all
four indices are occupied, the renderer clears the retiring words with two-texel
patches before replacing the uniform, preserving both bounce RGB texels. Only
mixed faces retain these small CPU patch copies. Reuses and cleared faces/words
are counted. Expiring a previous source preserves a released current target's Sun
reference; discarding the receiver releases both. A mixed face with a black center
still counts as potentially lit for reopening admission.

`GiTracePlane` measures the same binary lookup with fixed 96 × 96 midpoint
quadrature on band faces. Interior and outside faces use exact mask or center
areas. The nine-bin lookup histogram depends only on the retained Region and
world face, so the trace reuses it across frames and Sun/mask changes. Region
replacement and world-coordinate changes invalidate that entry. The trace applies
the per-channel subtraction cap before the signed area term; center and bounce
samples remain unchanged. Band means are numerical estimates, not exact area
integrals. Trace frames snapshot Regions alongside Suns, and expose both the exact
face-average lookup weight (a diagnostic, never an amplitude multiplier) and the
signed binary area correction for each endpoint. The trace captures each draw's
four Suns and retirement patches, and records current/previous words, extra ray
counts, core/history storage, and key-retirement counts. Final cache-memory
accounting has its own duration column and is excluded from worker solve time.

Cost probes must model the section overlap of GiScene and ShadowVolume. For the
registered standalone domain (-4,150,-4) and camera (8,164,8), loaded data spans
x/z [-48,48) and y [128,208); all other cells are unknown and have no heightmap.
An infinite-air scene misses the top-exit certification cost. The matched game
replay, registered stills and mid-motion frames decide appearance and release cost;
loader-independent tests alone do not establish those outcomes.

### Far terrain stages and diffuse detail

With experimental transport enabled, stock, Sodium and DH 3.3.4 obtain their
far opaque lighting from the same voxel transport as the near field. CoarseField
keeps original material voxels and conservative rays. It groups edge-connected,
coplanar faces in world-aligned 2 by 2 patches, separated by normal and the
adjacent-air sky class. Every original member keeps its exact traced sun and
occluded point-source primary. Angular sky transfer and Jacobi bounce are shared
at the patch representative. Donor links retain the actual hit face's primary
and voxel albedo. The far shader blends a shaded face with its coplanar
neighbours in proportion to how alike their sky classes are: fully up to a
twelfth apart, not at all from a quarter. Neighbouring patches count sky hits
over ray sets of different sizes (31 of 60 beside 12 of 24 on one open wall),
and an exact comparison left a hard edge between their rows. What lamps gave is
shared by every solved face of the direction, as around the camera: seen from 16 blocks
and more, the floor before a lava-lit room otherwise kept a bright row at the sill and a
step to the square beyond it. Fast and Full use the near solver's directions, reach and
sweep counts; no sub-block sun mask is computed for the coarse route.

CoarseScene places receivers over normal render distance and the full world
height. It shares immutable ShadowVolume sections for matching world coordinates
and incrementally copies the rest, prioritizing sections around eye altitude.
One additional ring of already resident chunks supplies voxel ray contacts.
At the outer edge of this ring, a fully captured air section above its heightmap
lets a rising ray exit into the sky. Empty sections carry roof-height evidence.
The near solver uses its own capture and worker. Snapshot freezing and GPU hash encoding also
yield between patches, rows or faces. Initial source-index construction and
individual work units can exceed a slice target; traces report observed maximum
slice time, rather than treating that target as a hard deadline.

CoarseAtlas stores exact world-face keys and five half-float layers in a sparse
integer hash table. Full voxel positions and normals prevent coarse cells from
joining opposite sides of thin walls or roofs. Texture allocation checks use
each format's declared device limits. A failed tile texture is reported and
selects native renderer routing until the world or quality state is reset;
failed resources are not retried every frame.

Terrain, entities and Distant Horizons use the same receiver contract. A
missing face can be outside capture or absent from a completed table. An
in-bounds tile without a published table is pending. Either can use mesh
light. A revoked near cell holds black until replacement. Solved light has
an independent display fraction, even at zero radiance. A new face repeats
the receiver search over the retained directory rows. If a merged or
borrowed face supplied the pixel, its radiance fades into the new one in
linear light. Only uncovered shares fade from the mesh. The directory
retains one previous row per tile, so an interrupted exchange can start
at the last target. DH applies its reach fade separately. A fully displayed
black face stays black.

`mesh_light.glsl` evaluates sky and primary light from the mesh while
preserving native block light. Terrain and DH share one height query per
estimate. During the day stock and Sodium terrain use the same sky and
beam colours while awaiting a table. The live trace replaces the height
estimate inside its usual distance and atlas fades. The inspection command
`/lanterntransport fallback` marks the uncovered terrain share in magenta.
Entities bind no
heights and use only the night estimate. DH applies its tile texture to
linear radiance before display. Terrain checks captured emission in the
live block atlas before borrowing a receiver and uses high baked block
light as a proxy only where that evidence is unavailable.

Column load/unload events
change residency, not captured geometry. Immutable section images survive
within the capture overlap; a reload or recapture with the same voxels, heights
and sources keeps the old image, and tiles compare sections by that identity.

The 32³ near field blends across its three-block domain collar and the existing
camera taper from 8 to 16 blocks. Relocation retains the displayed collar until
the exact new-domain ticket completes. An interrupted collar blend finishes
continuously before the latest completed domain begins its blend. This protects
overlapping, still-addressable receivers; departed near-atlas cells and large
or vertical jumps still require a coarse handoff. The near solver's completed
radiance bytes and fully covered pixels are unchanged. Pixels already partly
using the former coarse estimate intentionally inherit the new transport.

CoarseTiles solves the far field in world-anchored tiles of four by four chunks
and four sections of height on its own low-priority workers: a quarter of the
processors, four at most (`-Dsunsunlantern.tileWorkers`). A tile's solve reads
only the capture it was given and publishes its own core, so several run at
once. Tables are still uploaded one at a time. Only one worker at a time
rebuilds distant shown tables for ordinary edits, so flowing water or lava
in a cave leaves other workers free for tiles that show nothing yet.
An edited tile also waits until the blocks its rays read have been still for five
seconds, or have gone on changing for twenty
(`-Dsunsunlantern.tileStillMs`, zero for no wait): water and lava finding
their level in newly made caves change a section every second or two, and a
change far from the camera shows that much later. In two flights each way at
a render distance of 32 chunks on the Radeon host, the whole solves of shown
block tiles went from 101 and 134 to 46 and 71, and their worker time from 48
and 88 s to 15 and 32 s of some 310 to 380 s; those of the two-block tiles
from 169 and 178 to 105 and 124. The land in view was not whole sooner: the
four runs differ as much among themselves as the two ways do. The
tiles of Distant Horizons' two-block cells are a second set with one solve at
a time on the same workers. Its first tables precede first tables
at block detail. Waiting
instead until the block tiles were idle, as it first did, left the two-block
tiles behind the one worker that solves again: on the Radeon host they were
whole 24 s after a teleport, 12 s after the block tiles. A
single solve over render distance 8 has about 230,000 faces, needs about 20 s
and would start again whenever its bounds moved, a section was captured or a
block changed, so a walking player left it behind; it was removed for that
reason. One CoarseField covers a tile and a collar of one section, with the
same captured voxels, rays, reach, materials and sweep counts as any other
solve. The collar's faces give the tile its bounce across the border and are
left to the tiles that own them.

CoarseGather records the voxel walk of each face-centred gather direction
through air once per normal and reach. It reuses the offsets only where
rounding the world coordinate leaves the walk unchanged. Edge contacts,
shapes, partial blocks and unknown exits use the full walk. A worker marks
cells it finds empty during this solve in a byte array of up to 2.3 MiB.
It clears the marks before another field uses the array, so a closed opening
blocks the next solve even when it runs on the same worker.

In the 26.3 client, CoarseLinkCache shares gather results across whole 16³
receiver sections. Both detail levels share a cache for the world. Each
snapshot keeps its own reference so a worker finishing after a world change
can publish only to the old cache. A fresh gather needs evidence for every
section in reach, even where a tile already on screen can ignore a section
that left the capture. The margin at block detail is one section for Fast
and two for Full. An absent section, an unknown voxel or a missing height
anywhere in that volume forces fresh rays.

Each immutable section has a small identity that certifies its materials and
sky heights without holding the terrain in the cache. A source change alone
preserves it. Only certified open air can let a ray leave through a sky edge.
Its identity encodes the nine answers for the current column and its eight
neighbours. Moving the bounds or reading another height of a neighbouring
archive column can change those answers while every local voxel stays still.

The cache stores each member's sky values and every diffuse hit in ray
order, including hits outside the first field. An adjacent solve can admit
those donors or lose others. It finds the hit faces in its own index, then
computes primary light and all bounce orders afresh. The cache keeps
quality and cell size separate and skips sections that exceed 65,536 words.
Each worker scans successive halos into one array per solve. Only a complete
miss that fits the budget publishes a private copy of the identities and stream.
It evicts the least recently used sections to keep estimated entry storage
within 8 MiB. Worker scratch space, live readers of evicted entries and the
field buffer pool are separate.

Every tile keeps its own small hash table in consecutive rows of one shared
pair of textures (CoarseTileDirectory). The first 64 rows of the key texture are
a directory in two blocks with one texel per tile each: the tile's first row and
hash mask, then the table it is fading in from with the fade's start and length.
A finished tile is uploaded into free rows and the directory moves to them only
when the last row is written, so replacing a tile touches no other tile and a
draw never reads a half-written table. The shader finds a face through its
tile's directory entry, inside the captured sections, and applies the coplanar
filter; both sides of a tile border are entries of one table.

Within a table, the faces of one direction that lie side by side in their plane
share a block of sixteen entries, four by four as they lie (CoarseAtlas.place),
so neighbouring fragments read neighbouring texels. A table also says where it
holds nothing: for each cube of eight cells with a cell in reach of one of its
faces (a cell to each side, one below the face and five above it) it keeps a
marker entry with one bit for each layer of the cube that holds such a cell. A
fragment whose cell has no marker bit in its own tile, nor at a border in the
tile beside it, finds no face and takes its mesh light after one look
(lanternCoarseNone). Faces under water are never solved, so before the markers
every seabed pixel asked for ten faces in turn and found none: on a Radeon 780M
at render distance 32 over an ocean a frame took 13.7 ms, and takes 9.7 ms with
the markers and the blocks, with the same picture.

A tile is solved once every resident section its rays can read has been
captured. A chunk that has yet to arrive can still stop a ray or leave faces
out of the table. A block-detail solve records which columns in Sun-ray reach
lacked client sections, including ones with only Distant Horizons images.
Retained client images count across unloads. Only columns in Minecraft's
current view distance count against completeness. The outer archive ring,
corners beyond the game's chunk disc and merged levels rely on the archive.
An old table also becomes provisional when the receiver domain grows over
previously clipped sections inside that disc. The disc can move while the
tile-aligned receiver bounds stay put. When it does, the scheduler rechecks
tiles that lacked client columns or had clipped receivers, even if no block
or Sun has changed. Once all those client inputs are captured, any worker
can rebuild the tile on the same pass as an unseen tile, without the edit
wait. The old table stays up until the usual handoff.

An 18-block gather ray reads two sections past the solve. The 56-block Sun
ray reads four sideways and up. A change within gather reach, a domain
that has grown over more of the tile or the completion of a provisional
capture needs new ray links. An ordinary change only the Sun ray can read,
or a new Sun, re-lights the tile with its links kept, at
about a twentieth of the cost; links are kept within a memory budget, nearest
tiles first. Crossing a chunk border therefore disturbs only tiles near the
edge of the captured domain, and a domain that has moved away leaves a tile as
it was. When the table is full, nearer tiles take the rows of the farthest.

After an edit within a tile's reach the tile shows its last table until a solve
of the changed capture is whole on the GPU, then fades to it over half a second.
Nothing is drawn black or handed to mesh light while it waits, so far light
follows an edit late, by the length of one tile solve, and never flashes. A
face that did not exist before the edit takes mesh light until then. A tile's
own solve is never stopped for a later edit: lava or water creeping through a
cave changes a section every second or two, and a solve stopped on each step
would never end. A block edited around the camera does stop the solve of
another tile, unless that tile is around the camera too and its solve is for
an edit or for a coming Sun, and for two seconds finished tables are uploaded whole in a frame instead of eight rows a
frame: a lamp taken away should not go on lighting its floor while a cave is
solved. The stopped time counts against the lead below. Changes
outside the reach, such as that cave far below the surface, do not disturb a
tile. Tiles carry no held light, whose reach ends inside the near field's
taper. Light bounced more than once from beyond the collar is slightly low at
a tile's edge.

### Terrain and height inputs (26.3)

`TerrainProvider` supplies block and merged-cell readers to the existing
`CoarseScene` capture. `TerrainProviders` selects the pinned Distant Horizons
3.3.4 adapter independently of the render passes in `FarProviderDiscovery`.
Without it the capture still reads the client's own sections. Each reader
can be offered independently. The outer resident ring normally serves rays
only. DH also requests receivers there, even with both archives disabled.
A pending read leaves the column alone. A completed first attempt allows
surrounding tiles to proceed even if the column remains unknown. Withdrawing
an archive range removes only its images inside the current vertical window.
Captured air carries its own sky evidence.
Once the client captures a section, the archive can replace it only with
terrain from an edit observed after client unload.

`Snapshot.terrain` exposes a read-only `TerrainSection` over the same image,
including material, column tops, archive provenance, receiver candidates and
the physical sources. A light can survive a merge even when its material is in
the minority. Only a successful receiver lookup proves that a face has been
solved, and a result of zero is valid.

The provider opens a separate height reader per world. Its identity keeps
late work from another world out of both the solver and the GPU textures.
Disabling the DH archive leaves the height reader available. A refused height
read is retried and keeps any prior data. A completed tile can have no tops.
Each DH column must have mapped, nonoverlapping spans covering the world
height, including explicit air, before it can provide a standing height or
minority lights. The DH adapter clips its two saved ceiling-air encodings
at the world ceiling. A refused block-detail child defers its whole merged
section. Unknown heights cast nothing and confer no sky evidence.
Readers advance past a failed section and retry it on a later pass.
Run `gradle --no-daemon -I tools/coarse/dh/init.gradle archiveChecks` on
26.3 to exercise concurrent DH decoding and the shared uniform section cache.

Distant Horizons terrain that shows no tile, past the tiles' reach or before a
tile is solved, takes the open-sky model: sky light by the mesh's own sky value
and the Sun's cosine on faces open to the sky. FarShadows cuts that beam where
other terrain stands in it. It reads the tops of Distant Horizons' merged cells
over the whole of its render distance into a square of 512 cells that follows
the camera in steps of a stored section; a cell is two blocks at 24 chunks and
sixteen at 256. One pass over the square for each Sun (FarShadowField) gives the
height under which a cell is shaded, a fragment compares its own height with
it, and a change is written whole to a second texture and faded to.
`-Dsunsunlantern.farShadows=false` turns it off. One height stands for a whole
column, as if the column were solid under it, so the height taken is the top
of what stands on the ground: a platform in the air would otherwise shade all
the ground between itself and its real shadow. What floats over a gap of more
than 16 blocks and more than twice the height of all that lies over the gap is
left out and casts no far shadow; leaves over the ground, a house with its
rooms and a hill over a cave are kept.

The solver reads the same heights. Its Sun ray is followed through captured
blocks for 56 blocks; where it ends, or leaves the capture into open sky, the
far terrain decides (FarSun, Ray.castSun): the point is lit when it stands
above the shade height there. The near field, the tiles and the terrain that
shows no tile therefore agree about a shadow longer than the ray, which
without this ended 56 blocks from the hill that cast it and returned past the
tiles. A face the edge of such a shadow crosses takes it in thirds, as any
shadow's edge. The heights are part of the Sun a solve is made for. Heights
made for a new direction, or heights that shade otherwise within the tiles'
reach, are admitted as a new Sun is: the tiles re-light with their links kept
and the near field fades to its next publication. A square that only moved,
terrain read beyond reach, and shade that stays under the top of the cell it
lies over make no new Sun; where nothing is shaded the Sun has no far terrain
at all. Until the heights for a new direction are made, at most two seconds,
the Sun before it stays. The shade is made on a thread of its own, since a
read can wait seconds on Distant Horizons. Heights are coarse: a cell's top is
the highest of its blocks, a point is lifted by three quarters of a cell
before it is compared, and no shade is invented under that.

Every read of Distant Horizons' stored terrain, for the ring of chunks past the
render distance, for the merged cells and for these heights, is made on the
mod's own threads of the lowest priority (DhCoarseArchive.stored). Distant
Horizons' asynchronous read, which its public terrain calls wait on as well, is
queued behind the loading of the terrain it draws, and of its thread allowance
that loading takes every thread that comes free while any is queued. After a
teleport, with a software renderer and an allowance of two threads, every read
waited for more than three minutes and no tile around the new place was solved.

That reader takes the columns of the ring that have had no read before the
columns Distant Horizons reports as modified, and reads several of the latter
in a step. A tile waits for every column its rays can reach, and none waits for
an edit. Distant Horizons reports each chunk the client loads as modified. With
the edits first, one in a 40 ms step, a flight at a render distance of 32 chunks
ended with 2,607 columns of the ring unread behind 4,018 edits, and 25 s later
155 tiles that see the sky still showed no table.

The client's own sections are read on the render thread for at most 1.5 ms of a
frame, and only while some wait. At 0.5 ms the read fell 5,000 to 18,000
sections behind the chunks arriving in that flight and reached its deadline in
every frame, while the tiles around those sections waited and the workers stood
idle. Over the 150 s, tiles that see the sky showed no table for 17,000
tile-seconds at 0.5 ms, 9,800 at 1 ms, and 7,400 and 8,100 at 1.5 ms, where the
read uses 0.9 ms of a frame on average. The median frame of the flight went from
9.9 and 10.3 ms to 10.7 and 10.9 ms on a Radeon 780M, the reading and the
solves and uploads that follow it; nothing is read, and nothing is added to a
frame, once the camera rests.

The worker takes tiles in this order. First the tiles within one tile of the
camera that do not yet hold a proposed Sun. Then a tile that holds a block
edit, the oldest edit first and those around the camera before the rest, so the
edit is seen where it was made before the tiles its light merely reaches. Such
tiles lead the others by at most two seconds of worker time, six around the
camera, and what the others then solve is paid back first: fluids settling in
new chunks edit a dozen deep tiles every second or two, and without the bound
they held up a Sun change for 42 s. Last a walk outward from the camera, which
goes on from the tile it started and returns to the camera at its end, so a
tile that keeps changing has one turn a lap and the farthest tile has its own.
The walk starts over when the shown Sun changes, the camera crosses a section
or a block beside the camera is edited, and goes back to a tile that was
waiting for its capture once that is read. After Sun transitions and edits,
first tables go to merged detail, then block detail. The last passes refresh shown tiles. With
`-Dsunsunlantern.giTiming=true`, each coverage line lists the tile coordinates,
new or repair status, nearest-first rank and current wait reason for incomplete
sky tiles overlapping the client disc. The link cache cap evicts reusable links
and does not block a first solve.
A tile away from the camera with no cell under the open sky
has the second time out too while the camera is under the sky itself
(`-Dsunsunlantern.tileSurfaceFirst=false` puts it back in the first): flying at
a render distance of 32 chunks, the tiles under the sky that showed nothing were
135 of 372 on average over the flight instead of 163 of 366, and none of 411
instead of 90 once the capture had caught up; the solves, half a second of a worker each, and
the capture still bound the rest. The next solve runs while a finished table is
uploaded.

A change costs its neighbourhood, not the domain. CoarseScene hands over the
sections whose content changed with the snapshot that holds them, and only the
tiles whose rays can read one are compared against their solve again; past 64
sections in a frame, or when the domain moves, every tile is. Capture reads a
block state's transport material once for the world, as the archive already
reads it without a position, which brought the capture of render distance 8
from over 150 s to between 14 and 52 s in the software runs.

DH uses the shared fragment helper with its own material color and face
orientation. Its geometry can remain coarser than the voxel receiver positions;
this bridge does not manufacture missing faces or infer sub-voxel occlusion.

Both the standalone and combined opaque passes integrate aerial perspective
from the 24-block onset through skylight in the loaded voxel atlas. The far
pass runs the same optical integral over depth in the provider's projection.
The adapter declares coverage encoding, depth clip range and clear value.
A clear depth sample leaves the provider's pixel alone. The last observed air
light can extend beyond the loaded window along a ray with a known receiver.

On the render thread, a provider advertises provisional capabilities at frame
start and validates borrowed attachments at the specific terrain hook. The
supported stages are before far transparency, before composite and after
composite. The DH adapter owns shader translation, material IDs, per-pipeline
variants and opaque water copies. It exposes RGBA8 straight coverage and
zero-to-one reverse depth on the pinned Blaze3D route. It owns its seam fade.
The haze pass writes RGB only. For transmittance T, scattering L and coverage A,
straight color becomes T*C + (1-T)*L. Premultiplied color becomes
T*Cp + A*(1-T)*L.

Lantern cancels native DH fog only after its replacement draw succeeds at the
fog hook. Both a native draw and a replacement draw consume fog ownership for
that composite. When DH skips the fog hook, Lantern may draw once immediately
before composite. Unknown alpha, unavailable depth, unusable projection or
missing skylight volume leaves native fog in control. Far water with nothing
drawn behind it, as at the lowest detail's outer edge, is shaded as deep water:
left to the provider it kept the day's blue through dusk, a band along the
horizon of (32, 50, 115) on the display against (16, 34, 43) before it. The deferred-transparency route retains
provider fog and water. DH and Voxy supply no validated final depth for the
underwater post-process, so the game retains underwater fog on those routes.
Voxy has no Lantern far attachment adapter.

The fog diagnostic is available independently of GI through
`/lanterntransport fog`. Without GI it isolates Lantern's atmospheric scatter
on daytime terrain. With GI the near mesh can also display its native fog.

### Shared per-view lighting and provider contract (26.3 GI bridge)

The experimental diffuse route is admitted only when the JVM GI flag and the
user's bounce setting are both enabled on the supported renderer. Off retains
native/legacy routing; Fast and Full select solver quality, not a different
coarse optical model. The frame owner freezes one celestial sample and one
camera exposure gain before submitting the near/far frame. The asynchronous
transport uses the hysteresis-quantized celestial key, not a second time model.
The first key is admitted immediately for progressive cold near light. A later
celestial proposal is pinned while the tiles within one tile of the camera
solve for it and upload their tables beside the ones shown; ordinary near
geometry and source edits continue with the admitted Sun. Only a proposal those
tiles hold whole on the GPU is admitted to near publication, after the prior
celestial release has settled. During staging, each face keeps the source
direction of each displayed endpoint for checking whether a nearby caster
explains its shadow. A staged near row reads its previous visibility class,
direction, reach and 3 × 3 mask for that check. Adjacent rows select their own endpoints independently. The live rays,
beam strength and sky colour still follow the current frame. The accepted
near ticket releases the new direction, near field and those tiles from the
same clock and phase zero. During that fade the near shader tests the
shadow with each solved direction and its matching face data. It blends
the results with the release weight and reuses the current frame's live
visibility for both. Farther tiles follow nearest first, each with its own
half-second fade. Each admitted celestial generation is distinct,
including an A-to-B-to-A reversal; geometry and held-light updates do not invent
a new celestial generation. Desired keys can coalesce while the pinned proposal
finishes. This preserves completed near values, but can delay warm celestial
admission relative to the former near-only scheduler. Timing logs include the
proposal, admission and shared release events. Cold interruptions still publish
near bands progressively. Tiles that show an older Sun begin a fresh fade on
the same history clock at the first accepted cold band; a later zero-duration cold finish cannot snap that fade to its end.
Cold per-row publication and overlapping noncelestial edits have no single
identical global near/coarse phase. The strict shared-release contract applies
to the coordinated warm celestial transition.
The SDR display boundary preserves exposed linear RGB up to a peak of 0.8 and
uses a continuous, unit-slope highlight shoulder above it; one scale per RGB
triplet preserves chromaticity. At the near/coarse transition an exactly unlit
surface in a sky-occluded view does not receive additive native fog.
The local solved field uses sampled albedo and the chromaticity of the baked mesh colour.
On Minecraft 26.3 with Sodium 0.9.2's compact terrain encoder, the mesh also carries
the maximum channel of its authored vertex RGB, captured before Sodium multiplies it by
scalar baked AO and directional shade. The shader interpolates that 8-bit magnitude and
restores it to the shared local and coarse receiver tint. This preserves biome magnitude on uniform tints.
Baked RGB quantization still limits hue at very deep AO. A completely black baked colour
contains no recoverable hue. Both solved routes use this same pre-AO tint.
The mesh fallback consumes the original baked light. DH
removes its provider-authored directional shade using the same pinned provider
values before applying the shared receiver material rule.

The native 20-byte stride and attribute locations stay intact. The payload uses bits 30–31
of both compressed position words and bits 3–7 of the material byte. The pinned native
shader masks those bits out. A marker in the first word identifies encoded vertices.
Materials already using upper flags, other encoders, other Sodium versions and stock
terrain retain the previous normalized tint. Iris and Vitrail own their renderer and
skip the hooks. This extension adds no GPU allocation, upload or texture lookup.
Source changes restart primary radiance without discarding certified links;
capture/domain/quality/world changes invalidate the atlas generation.

A LOD adapter implements `FarTerrainProvider` and returns only stage-certified
capabilities. Provider discovery is isolated in `FarProviderDiscovery`. An
adapter (including a future Voxy adapter) must:

- Borrow the exact `CelestialState` and exposure gain in `beginFrame`; copy the
  identity and scalar into its `FarFrameView` on acquisition. Do not retain a
  borrowed frame or GPU view after the hook, or evaluate time independently.
- Report color/depth only when valid, single-layer, matching size/viewport,
  with declared clip-depth range, clear depth, inverse projection and straight
  or premultiplied alpha. Certify composition order, fog ownership and fade
  separately. Decline replacement if the stage cannot guarantee these.
- Feed the material tint, stable world-face location and normal to
  `lanternCoarseValue`, binding the shared coarse key and radiance tables.
  Borrow the displayed quantized Sun and the frozen per-view exposure. Use
  `LanternReceiver` to select and fade out mesh light as faces appear.
  `DiffuseShaderDefines` retains the near edge taper and 8-to-16-block camera
  taper. Native LOD geometry, material detail and seam fade remain provider-owned.
- Expose only the supported manual-display SDR path (RGBA8_UNORM, one color
  target). Map once after linear diffuse composition, not on each light or
  reflected pixel. Near terrain blends local and coarse radiance before the
  operator; DH passes coarse linear radiance through its existing tile-ratio
  modulation before the fragment mapping and native display-space noise.
- Offer an opaque snapshot and trustworthy water surface/mask only when
  available before transparency. Use the same atmosphere/water optical
  helpers; don't re-expose copied SDR colors. Preserve coverage/depth and
  native fog if acquisition fails. Do not advertise final-depth/underwater
  support without an explicit compatible path.

The current main and DH color targets are display-code UNORM. The exposure
bridge maps the diffuse routes only. Sky, cloud, wet-ground, haze, native
entities, water and transparency are still composed in the existing SDR
pipeline. A scene-linear world target and final display resolve before HUD
would be required for full exposure parity. The provider contract is not a
claim that a second LOD adapter or this HDR migration has been implemented.

### Recording the published diffuse field

On 26.3, `-Dsunsunlantern.giTrace=/path/to/atlas.csv` with
`-Dsunsunlantern.giTraceGrid=x,y,z` records a fixed 16 × 16 horizontal grid of
upward faces. Append `,width,depth` to select a different grid. A writer
mirrors accepted radiance upload spans and the submitted validity plane on
the CPU. Frames use the render thread's monotonic clock. Each sample records
its publication state, center RGB, and the area mean of the shader's incident
luminance interpolant. The local coverage weight is evaluated at the center.
Receiver albedo, final material tint, exposure and fog are measured separately
in registered images. A confirmed revocation gives zero. Missing or out-of-domain
receivers carry a state and an empty radiance value. The trace is finalized
on normal client shutdown; an interrupted or overrun recording retains the
`.partial` suffix. The recorder allocates no GPU resource. The measurement
fixtures and frame marker conventions are in `tools/waves`.

`-Dsunsunlantern.giTiming=true` logs each tile solve, publication and display
change with its worker time, face count and rows in use, and each celestial
proposal, admission and shared release. In `GI tile publish`, `absent`
counts columns missing client capture in view, `archived` counts archive
images in the in-view core and `clipped` counts core sections cut off
horizontally by the receiver domain at solve time. In `GI tile coverage`,
`shown` includes `provisional` tables. `provisionalSky` counts those under
open sky and `skyShown` counts only complete sky tables. A staged replacement
changes these counts when it becomes visible.

Crossed vertical terrain quads first try the upward face below their column
and the next cell down. The block-detail search keeps these two candidates.
The coarse terrain search also reads the captured solid column. At each
detail level it stops at the cell containing the first solid, even when
that solid has no solved face. If both initial reads miss, it can try a
floor three or four blocks below, then the first ceiling up to four blocks
above. A solved black face wins like any other hit. Both sides of the quad
use the supporting face's lighting direction.

The coarse presence marker extends only one cell below a face. A known
ceiling two to four blocks above can therefore bypass a negative marker.
Crossed cards have no axial face, so their face word carries the signed
offsets and solid stop through both directory searches. This keeps the
column values out of the inner loop. Only terrain with a block atlas
compiles this encoding. Distant Horizons provides axial normals.

An inset horizontal top uses the upward receiver in its own voxel. A dry,
already-occluding shape consisting of one full-footprint cuboid from the base
to a fractional height can receive light on that top. It continues to absorb
incoming rays and contributes no new donor light. The emitted-light texel's spare alpha
certifies this footprint. For a horizontal top at fractional height h, the shader gives
up to 1 − h of the incident light to the average of connected cardinal up-facing
receivers one voxel lower, matching the directional-beam class. If none are available
the top uses its own field. In displayed colour, retained and incoming references use
their admitted phase weights. The source/direct/bounce inspection layers apply the same
spatial rule to their target components. The transport field still has one center sample per exposed face; the near-field sun mask refines only directional visibility. The texture, tint, distance taper, interpolation,
inspection layers and immediate revocation use the existing near-terrain path.
