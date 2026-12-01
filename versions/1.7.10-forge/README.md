# Diorama for Minecraft 1.7.10 (Forge) — Preview

A client-side isometric minimap and fullscreen map. The GT New Horizons modpack itself is not required.

## Install

- **Minecraft:** 1.7.10 with Forge 10.13.4.1614.
- **Required mods:** GTNHLib 0.11.48 or later, UniMixins 0.3.1 or later, and the dependencies required by those versions.
- **Java:** Java 8 was smoke-tested. For Java 25, use a correctly configured lwjgl3ify setup (tested with lwjgl3ify 3.0.26).

Put the 1.7.10 Forge jar in the client's `mods` folder. The server does not need Diorama. These are tested setups, not a compatibility guarantee for every mod combination.

## What the preview supports

- CPU terrain baking, an isometric minimap and a fullscreen map with drag, scroll zoom and recentering.
- `M` opens the fullscreen map, `B` adds a waypoint and `U` lists waypoints. Rebind these under Minecraft's Controls; the minimap visibility key is unbound by default.
- Surface and cave views, with a cave slice that follows the player by default. In the fullscreen cave map, Shift+scroll adjusts the cut by four blocks; the Follow player height button restores automatic mode. Singleplayer surface tiles and waypoints are saved per dimension. Multiplayer surface tiles and waypoints can optionally persist with an explicit identity; cave tiles remain session-only.
- New terrain is progressively captured from received chunks within the configured render distance (up to 32 chunks). Nearby chunks and visible tiles take priority; background baking also fills the surrounding footprint. Panning never requests distant server chunks. Use `-Ddiorama.captureRadius=8` to override the capture radius if memory or tick cost is excessive. Live chunk capture stays on the client thread with a soft 3ms budget and at most eight attempts per tick; detached validation and raster baking run on a worker. Some block appearances are incomplete. The newer versions' HUD zoom, radar, drawing and GPU baking are not included.

## Modded dimensions and multiplayer persistence

All client dimensions with the audited 256-block storage height are accepted. Sky-visible dimensions
use the surface map, no-sky dimensions use cave mapping (the vanilla End retains surface mapping).
Modded dimension IDs have independent cache folders; other heights remain unsupported.

Multiplayer persistence is disabled by default. For a single, stable world on a server, add both JVM
arguments (replace the example values with the exact address in the Multiplayer menu and a unique
world label):

```text
-Ddiorama.remoteServer=example.org:25565
-Ddiorama.remoteWorld=main-world-2026
```

Only the exact configured endpoint can persist. The local namespace is a hash of endpoint and
world label; map tiles and waypoints are separated by dimension. Changing the label creates a new
namespace, so use a new label after a server reset or when changing sub-worlds. Do not enable
this on proxy networks that switch worlds under the same endpoint unless you can guarantee
that the label identifies the current world. The server provides no reliable sub-world ID.
Do not run two client instances against the same cache simultaneously. No server installation is
required. Cave tiles are still session-only.

## Experimental legacy geometry capture

The fallback appearance path uses atlas-frame colours, map colours and metadata-based slab/straight
stair outlines, thin panes, fences, walls, doors, ladders, rails, beds and other representative
legacy shapes. Connected shapes, tile entities and modded metadata conventions remain approximate. Unknown registry states remain unknown. The optional JVM flag
`-Ddiorama.experimentalGeometry=true` enables a passive RenderBlocks/Tessellator observer, sampling
custom render types and some connected vanilla blocks on the client appearance owner's thread. A second optional flag,
`-Ddiorama.experimentalGeometryWorkers=true`, permits detached samples from renderer workers only
when the source is the active WorldClient, a matching vanilla ChunkCache, or a recognized Angelica
WorldSlice. Unknown world-access wrappers are skipped. World/resource epochs fence publication.
With `-Ddiorama.terrainMetrics=true`, the log reports captured states and worker-captured states.
It does not invoke renderers, draw anything or modify vertex buffers. A bounded sample of up to
256 textured vertices per state is reduced to up to sixteen local cuboids or an enclosing box.
UV rectangles are resolved against the stitched atlas; available CPU frame data is sampled on a
bounded 8x8 grid, otherwise full-sprite colour is used. Projected quad areas weight top/side colour.
No GPU readback is performed; renderer vertex lighting/tints are not applied. Geometry is a
representative state approximation, not a per-position neighbour or tile-entity model. New observations request a coalesced recapture of nearby tiles at most once per second. Angelica versions or optimized renderer paths may bypass these hooks; no compatibility or visual quality
claim is made without client testing. The option defaults off.

## Known compatibility issue

Strict JVM downgrade probes report differences in nested record `toString()` and `List.of(null)` behavior. No in-game impact has been observed in the Java 8 smoke test. The strict checks remain enabled.

## Build and verify

Building requires JDK 25 even if you play on Java 8. From the repository root (use `gradlew.bat` on Windows):

```sh
./versions/1.7.10-forge/gradlew -p versions/1.7.10-forge assemble verifyBaseline
./versions/1.7.10-forge/gradlew -p versions/1.7.10-forge build --continue
```

The reobfuscated installable jar is in `versions/1.7.10-forge/build/libs/`; do not distribute the dev, probe, sources or pre-downgrade jars. `verifyBaseline` checks the artifact and offline baseline; the full build adds strict compatibility checks. Neither command launches Minecraft or replaces client acceptance testing.

Build inputs are pinned in the [build script](build.gradle.kts), [Gradle properties](gradle.properties) and [dependency file](dependencies.gradle). The [source policy](source-policy.json) selects canonical sources and platform adapters. The optional EndlessIDs adapter compiles against version 1.7.4 without bundling it. See the [port design](../docs/gtnh-port-design.md) for architecture and scope.

### Client diagnostics

`/dioramaterrain status` reports the current dimension, world and chunk provider classes,
appearance-table usage and observed geometry count. `/dioramaterrain missing` adds up to ten
unresolved block states ranked by failed preparation attempts (not cell counts). Tracking is
bounded to 512 distinct unresolved states per capture session. The appearance table now holds
32,768 entries rather than 4,096, reducing exhaustion in large modpacks.

### Client acceptance checklist

Use the same area and camera angle on the GTNH server before and after installing the build.
Test the default fallback first, then enable experimental geometry and finally worker capture.
Use F3+A to request chunk remeshing if the initial meshes predate the map session. With terrain
metrics enabled, compare unknown-look cells and observed-state counters, and check frame time,
resource reload, world switch and reconnect. This is not a substitute for testing actual modded
blocks and Angelica versions in game.

### Progressive render-distance baking

Completed tile bakes can be displayed provisionally when newer chunks arrive. Dirty tiles are
refined after first renders, and only stable frames are written to persistent storage. Detached
tile jobs run concurrently (default 1–3 workers depending on logical CPUs; cap 4). Set
`-Ddiorama.bakeWorkers=3` to override. Capture remains owner-thread-only; defaults to a soft
4 ms budget, up to 12 chunk attempts per tick. Optional `-Ddiorama.captureBudgetMs=6` and
`-Ddiorama.capturesPerTick=16` increase throughput at the cost of frame time.
`-Ddiorama.backgroundCapture=true` keeps capture enabled with the minimap disabled.

### Map throughput

The client now defaults to the canonical single-ray Fast quality mode (one camera sample per pixel
instead of four). Use `-Ddiorama.fastBake=false` to restore full antialiasing. The capture path caches
state-to-appearance lookups within each synchronous chunk capture, preserving snow context and epoch
checks; visible tiles receive the first available bake slot. This does not accelerate server chunk
transmission or guarantee a fourfold end-to-end speedup.

### Progressive map previews

Enabled by default: each new tile (and changed chunk coverage) first receives a coarse 128x128
single-ray preview expanded into its normal 512x512 raster. Previously refined pixels are retained.
Detached background workers then run a full-resolution, four-sample refinement with canonical
geometry and lighting. The coarse image is never written to the persistent detail cache or used
as confirmed history by the refinement. Set `-Ddiorama.progressiveBake=false` to restore the old
single-pass mode; `-Ddiorama.fastBake=true` controls that mode. `/dioramaterrain status` reports
coarse preview completions. The coarse pass has 16,384 primary rays versus 1,048,576 in the full
pass, but snapshot validation, shading and other costs mean this is not a measured speed ratio.

When multiple bake workers are available, one slot is reserved for coarse coverage so expensive
refinements cannot occupy every worker while exploring. Zoomed-out overviews discard evicted
provisional children rather than retaining them as confirmed history.

### Retained map tiles

Visible tile access, not scheduler lookups, controls eviction. Confirmed surface tiles are retained
in a secondary session cache even without multiplayer disk persistence. Set `-Ddiorama.residentTiles=192`,
`-Ddiorama.historyTiles=192` and `-Ddiorama.uploadsPerFrame=3` to tune the defaults. Each retained raster
uses approximately 1 MiB; resident texture and staging costs are additional. History clears on session
reset. Texture updates reuse existing allocations when possible and uploads have a soft 3ms frame budget.

### Waypoint navigation

Death waypoints use the local player's alive-to-dead observation and the existing waypoint book
and persistence rules. An optional post-health-packet hook also observes brief death transitions before the next tick. Servers that do not transmit a death health state may still bypass it. Death markers are red;
enabled waypoints have minimap edge arrows and in-world camera-facing distance labels.
Disable these features with `-Ddiorama.deathWaypoints=false` or `-Ddiorama.worldWaypoints=false`.

### Legacy fog and zoom filtering

Unknown areas use world-anchored procedural cloud colouring behind the transparent map raster.
This is not upstream's volumetric mask shader. Disable with `-Ddiorama.mapFog=false`.
At native resolution and above, magnification is nearest-neighbour to preserve crisp lines;
`-Ddiorama.smoothZoom=true` selects linear magnification instead. The canonical full tile remains
512x512 (four pixels per map unit), so filtering does not invent detail above the source resolution.

Snapshot selection now inverts the tile's projected lighting/ray bounds and visits only candidate
chunk slots, caching detached input arrays until a capture changes. Minimap off-screen bearings use
horizontal displacement rather than waypoint height, with a nearest-waypoint distance label.

Repeated chunk refreshes no longer request another coarse preview unless coverage is new, and
unrelated cave tiles no longer invalidate on every block edit. Texture subuploads reuse a fixed
native staging buffer. For a sharper initial preview, `-Ddiorama.coarseStride=2` traces a 256x256
preview (four times more primary rays than the default 128x128). `8` selects a 64x64 preview.

The progressive scheduler now permits coalesced coarse gap updates while a tile is still provisional,
with a 250 ms per-tile throttle and periodic refinement turns. A refinement invalidated by newly
arriving data retains displayed coarse coverage without writing provisional pixels to storage.

Map clouds, smooth zoom, world waypoints and death waypoints can be toggled from Minimap Settings.
JVM properties specify initial defaults before a saved preference exists.

### Navigation parity experiments

The fullscreen map can rotate in 90-degree screen-space steps without rebaking or changing disk keys;
this is not a new isometric camera facing. Enable local tracked-entity radar with `-Ddiorama.entityRadar=true`
(and player markers separately with `-Ddiorama.playerRadar=true`, where permitted by server rules).
Invisible entities and sneaking players are excluded. Waypoint icons can be chosen in the edit screen;
DWP1-compatible name prefixes store the selection. `-Ddiorama.waypointBeams=true` enables optional
nearby vertical beams. LOD1 overviews stream from disk on zoom-out and confirmed child writes also
queue a parent update, preserving previously known quadrants. These features require native client testing.

### Experimental GPU terrain preview

Enable `-Ddiorama.gpuBake=true` to use a GLSL heightfield raymarch on OpenGL 3.0-compatible
clients. It packs detached surface colour/height columns off-thread and submits at most one
pending render-tick job. GPU readback is synchronous and bounded to 128x128; errors or timeouts
fall back to CPU. The result is only a provisional surface preview, not the upstream full
geometry/lighting GPU backend. Caves and final four-sample refinements stay on CPU. Disabled by default.

### Dynamic close-zoom tiles

Above six GUI pixels per projected map unit, idle workers can produce a separate 1024x1024
single-sample canonical terrain raster for up to four visible tiles. It is not saved into the
512x512 cache. Stable base pixels stay visible until the optional higher-resolution tile arrives.
Disable with `-Ddiorama.highResolution=false`. It requires at least two available worker slots
and prioritizes the existing exploration pipeline. GPU previews do not substitute for this refinement.

### Experimental volumetric-style fog

`-Ddiorama.volumetricFog=true` selects a GLSL 1.20 eight-layer height-field cloud effect with
world-anchored animated noise and a per-tile alpha-mask edge pass. The shader is a legacy
approximation of upstream, not a byte-for-byte port of its global blurred coverage mask;
tile seams, blending and Angelica compatibility still need visual testing. Unsupported contexts
fall back to the procedural background. Disabled by default.

### Optional full-resolution GPU refinement

`-Ddiorama.gpuRefine=true` enables a separate 512x512 surface voxel raymarch, with optional
`-Ddiorama.gpuFourSamples=true`. This uploads 16-bit state ids, face colours, biome tints and
bounded box geometry to a GL 3.0 texture pipeline. The shader traverses voxels and intersects
shape boxes, with approximate directional shading and transparent material compositing. It does
not yet reproduce upstream's shadow, sky occlusion or water passes. GPU raster results are kept
separate from confirmed CPU history and never written to the authoritative map cache. Missing
coverage, unsupported contexts or failed GL work fall back to canonical CPU rendering. The
volume upload and synchronous readback can introduce frame-time spikes; benchmark before use.

Overview generation now happens on the disk worker after the confirmed child write, rather than
composing on the client tick and competing for a second queue slot. Added detached regression
coverage for GPU voxel/shape/tint packing and durable two-child overview updates.

Advanced minimap settings exposes radar, player radar, beams, volumetric-style fog and high-resolution
close zoom without restarting. The GPU terrain flags still require restart. Saved preferences override
JVM defaults. Radar is disabled by default; only use it where the server permits it.

The fork CI also runs the exact embedded GPU and fog shaders in a headless Mesa compatibility
context, checking shader compilation/linking, known and unknown terrain, four-sample voxel
coverage and the fully known fog mask. This is a shader-level test, not an Angelica runtime test.

On GL 3.2+, voxel refinement now queues a pixel-pack buffer and a GPU fence, polls without waiting
on later render ticks and copies only after completion. GL 3.0 uses synchronous readback. GPU
preview/refinement completions, fallbacks and disable status are reported by `/dioramaterrain status`.
The first large texture upload and driver execution are still on the render thread and need profiling.

The screen-space rotation control has been removed. Terrain texture sampling clamps to edge rather than wrapping to the opposite edge of a tile. Rendering settings are persisted and applied in-game; JVM flags seed defaults only. Existing confirmed terrain is retained when adjusting settings.

Fog now follows upstream's eight elevated layers, seeded tileable noise, shadow colours, and blurred known-share coverage. A single viewport-wide mask is composed from uploaded tiles (including HD), so banks can cross tile boundaries. The legacy implementation does not yet reproduce upstream's half-resolution compositing, remembered-map smoke or zoom-dependent mask hierarchy. GL fallback remains the simple cloud background.

### In-game render benchmark

Open Map > Minimap Settings > Advanced > Rendering / performance > Benchmark / Auto-config.
It pauses normal map scheduling, freezes up to four captured surface tile inputs, warms the renderer,
builds full-quality CPU references and tests CPU worker counts 1–4 with full quality and preview strides
2/4/8, then GPU preview and one/four-sample GPU refinement. Each candidate runs two passes; actual GPU
failure is rejected rather than timed as CPU fallback. Tile time, frame p95, coverage recall/precision and
RGB error are shown. The recommendation is quality-gated and frame-time penalized. Apply explicitly to
persist the suggested bake settings. Results never enter map storage. Capture budgets, radius and cache
sizes remain independently adjustable; this controlled benchmark does not measure server chunk delivery,
exploration capture throughput or every combined CPU/GPU scheduling profile. Escape cancels the test.

### Waypoint interoperability and navigation

Waypoint list supports name search, nearest/name/newest ordering (enabled first), and opening existing
points in the map or copying XYZ from their editor. `/dioramaterrain import-waypoints` creates/reads
`diorama-waypoint-import` inside the instance. Copy only the selected world's JourneyMap **5.x** JSON
or the selected world AND dimension's Xaero text file there, then run the command. JourneyMap numeric
dimensions are filtered; legacy Nether x/z are divided by eight to match JourneyMap 5's own display.
Xaero text has no dimension field, so selection of the correct dimension is the user's responsibility.
Source files remain unchanged; duplicate label/coordinate pairs are skipped and existing visibility is
preserved. Maximum 128 points per book remains. JourneyMap 6 NBT files are not yet supported.

### GTNH VisualProspecting overlay (optional)

When VisualProspecting is installed, the fullscreen map has an Ores: Off / Ores / Fluids / Deposits
button. It reads only the existing VisualProspecting **client** cache, filters to the active dimension,
and refreshes at most every two seconds while enabled. Gold indicates known ore veins, blue known
fluid areas, grey depleted/empty deposits. Shift+right-click a hovered marker to open the waypoint
editor. The marker uses reference Y=65 (as VisualProspecting's waypoint integration does), not a
measured deposit or terrain height. Fluid markers use the center of the prospected 8x8-chunk area.
The overlay is off when a new map screen opens, does not persist records or send prospecting packets,
and fails closed if the optional reflected API is incompatible. It limits each type to 8192 markers.
Verified against the VisualProspecting master API source; native GTNH testing remains required.

### PNG map export and restoration

Export PNG on the fullscreen map writes the current projected viewport from confirmed resident,
history and overview rasters to `screenshots/diorama-map-*.png`. Native pixel density is preserved
up to a 2048-pixel longest edge. Unavailable pixels remain transparent; no fog, UI or waypoint text
is baked into this first export implementation. Encoding is on a single background worker, with
no GL readback or new terrain loads. Cache restoration now retains provisional coverage while
merging confirmed disk pixels, and overview quadrants no longer hold evicted child pixel arrays.

### Multiplayer persistence without JVM editing

While connected to a remote server, `/dioramaterrain world-label <your-world-label>` saves an
explicit per-endpoint identity locally; reconnect to use it for terrain and waypoint storage.
`/dioramaterrain world-label` shows active/saved identities, and `... world-label off` disables
persistence on the next connection. Existing map data is not deleted. The selected profile is frozen
for the current network connection; each dimension keeps its separate storage suffix. Existing
`diorama.remoteServer`/`diorama.remoteWorld` JVM overrides retain precedence. Proxy/multiworld
servers still need distinct deliberate labels when entering a different world at the same address;
Diorama does not infer a world identifier or silently merge different worlds.

### GPU persistence and scheduler refinement

In persistent surface maps, a GPU voxel result is displayed immediately and then marked for a
canonical CPU background refinement, which alone may be written to disk. Already GPU-refined
persistent tiles bypass repeat GPU submissions during that pass. RAM-only sessions can retain
approximate GPU results without an extra CPU pass. `/dioramaterrain status` reports outstanding
GPU tiles awaiting canonical persistence. The scheduler only reserves a coverage worker when
capture/preview work is pending, and periodic refinement can serve background terrain as well.
VisualProspecting's filtered marker list is reused until viewport or source data changes.

VisualProspecting supports local name/material text search, active-only filtering, nearest matching deposit navigation, material composition, ore generation height ranges and fluid production ranges. Optional NEI mode uses VisualProspecting's search pattern and item filter against known ore types; fluid labels use the pattern only. Ore waypoints use the midpoint of the configured generation range, not measured vein height; markers remain on reference Y=65. All data stays client-side.

### Legacy server fair-play messages

Exact Xaero `fairxaero` and `nominimap` formatting-code messages tighten restrictions until disconnect. Because Forge 1.7.10's chat event has no reliable system/player origin, embedded chat is ignored and reset/nether exceptions cannot relax a restriction mid-session. Fair play disables radar, deposit overlay and unrestricted cave slices (including roofed dimensions); no-minimap blocks map/HUD/world markers. This is deliberately more restrictive than upstream's observed-cave fog-of-war and does not yet implement server-side Diorama lock packets. User display settings are not overwritten.

### GPU allocation and lighting refinement

The voxel renderer reuses five textures and a framebuffer, using subimage uploads and 32-block depth buckets instead of allocating and deleting every tile. Preview native staging buffers are reused; status reports voxel upload MiB and allocation count. The GL resources are bounded to one renderer set. Default GPU depth lighting uses bounded directional occluder samples (24 steps), overhead samples and warm/cool tint/height shading; `-Ddiorama.gpuDepthLighting=false` selects the previous cheaper shader. This is not canonical shadow, AO, water or sky-visibility parity; sampling can miss thin geometry and cross-tile occluders. CPU remains the persistence authority.

### Optional JourneyMap 6 compatibility through GTNH Navigator

`/dioramaterrain import-jm6` copies persistent waypoints from the active dimension through Navigator's public JourneyMap 6 API accessor, preserving coordinates and visibility. It does not edit the JourneyMap database or require access to server NBT. `/dioramaterrain world-label auto` enables opt-in world identity from JourneyMap 6's `getWorldId()` after reconnecting. An unavailable API or ID remains session-only; a changed ID invalidates the terrain/waypoint session and closes its map, rather than merging data. Explicit labels still work and this mode requires Navigator/JourneyMap 6 to be installed and initialized. API compatibility is based on Navigator master and JourneyMap API 1.7.10_2.0.0; direct offline NBT migration is not included. A server that does not supply distinct identities through JourneyMap may still require manual labels.

### Experimental cave fog-of-war

Enable `-Ddiorama.caveFogOfWar=true` before launch. Cave tiles pass a detached seen-voxel mask into the upstream canonical fog-of-war baker. Owner-thread sight uses bounded 12-block voxel rays, stops at the first non-air or unavailable cell, and never requests new chunks. It amortizes a 1024-ray sweep in at most 128 rays/soft 1ms per tick and retains up to 1024 chunk masks for the current session. Coarse gap previews are disabled for these slices to avoid revealing unsampled neighbouring pixels. This conservative first implementation does not persist seen masks, treat glass as transparent, or enforce upstream's seen-cave exception for server fair-play; the existing server restrictions remain stricter pending in-game verification.

### Expanded map export and Angelica safeguards

The Export PNG mode button selects a 2K/4K longest edge and either transparent terrain or opaque background with enabled waypoint labels. The worker additionally restores up to 128 visible saved surface tiles from the active map store (no new chunk loads); missing terrain remains transparent or the chosen background. The 4K mode is bounded to 4096x4096 and uses more heap. Angelica's optional ShaderPacks API is checked on the render thread; active shaderpacks, unknown API versions or core-only GL profiles use CPU terrain and simple fog instead of legacy immediate-mode custom shaders. `-Ddiorama.forceAngelicaGpu=true` bypasses only the Angelica API/active-pack gate, not the core-profile guard. GPU voxel submissions are paced after repeated >50ms frames outside benchmarks; outstanding readbacks still drain. These changes are defensive compatibility/latency improvements, not a measured Angelica speedup.

The cave visibility implementation uses the already audited upstream `TileBaker.bake(..., fogOfWar=true)` API rather than changing shared source. HD/coarse cave-fog modes are disabled; the normal global fast/full setting applies to cave visibility bakes.

### Wider viewport and first coverage

Fullscreen viewport requests now use the configured resident detail capacity minus eight spare slots and up to 128 overview tiles, rather than fixed 24/16 limits. At overview zoom, parent reads are submitted before child reads, offscreen queued reads are cancelled, and the independent read queue holds up to 24 requests. Disk-only children of a ready overview are not loaded unnecessarily. Existing overview pixels survive partial child updates. First chunk packets are eligible for immediate capture; missing visible tiles take priority over refinements and close-zoom jobs. An initial stride-8 CPU preview is used during a coverage backlog (disable via `-Ddiorama.fastFirstCoverage=false`); later refinement retains native detail. Fullscreen first uploads can burst within a soft 5ms budget. These changes do not request unexplored server chunks or remove the bounded cache limits.

### Live SVG path mode (fullscreen map)

Press V while the map is open (unless assigned to the map key), or select Map renderer: SVG paths in Advanced minimap settings. The preference persists. This renders filled, closed SVG-style M/H/V/H/Z paths directly as untextured geometry, using the existing detached tile raster as the source. Identical runs are merged vertically and horizontally; very complex tiles can reduce RGB to 5 or 4 bits/channel, without changing alpha. Vector work is off-thread with one worker/two queued jobs, bounded to 16,384 paths per tile and 32,768 paths per frame. Pending/complex tiles and anaglyph use the ordinary raster path; the HUD remains raster, and HD overlays are disabled in SVG mode. A counter shows vector tiles and raster fallbacks. This is not an SVG export or a browser renderer; original continuous block polygons and resolution-independent lighting are not recovered from raster inputs. The geometry remains sharp when zoomed but source pixel stair-steps can remain visible.

### Core-profile terrain GPU backend

Both terrain shaders now use GLSL 150 and a vertex-ID fullscreen triangle with a bound VAO (no fixed-function vertex attributes or VBO upload required). Explicit state snapshots replace legacy attribute stacks. Angelica 2.2.46 provides the optional foreign draw hooks used around GPU submissions; active shaderpacks remain gated by default. CI exercises the exact terrain shaders in both Mesa compatibility and core contexts. The legacy cloud effect remains compatibility-only. This is not yet native GTNH/Angelica runtime verification.

### Higher CPU concurrency

CPU bake limit is now 12 (UI choices 1/2/3/4/6/8/12). Default remains conservative. Benchmark freezes up to 12 representative tiles and skips candidates beyond the available workload/CPU count. A render-frame EMA reduces effective concurrency when frame times exceed the target and gradually restores it after recovery; `-Ddiorama.adaptiveWorkers=false` locks the chosen worker count. `-Ddiorama.targetFrameMs=20` controls the target. Benchmark candidates bypass the live cap. More workers increase heap and CPU contention; benchmark locally.

### Incremental capture and content-based dirty regions

Up to 128 recently captured chunks retain detached raw section arrays. If exact raw state content and the section above match, and the appearance publication generation is unchanged, resolved IDs can be reused. Unknown IDs are never reused. Lighting and tints are still sampled on every capture. Exact snapshot comparison suppresses unchanged tile invalidation and preserves snapshot identity; changed sections project into canonical dirty patches, with full invalidation on availability/tint changes. Initial packet arrivals are promoted ahead of repeated refreshes (seven out of eight selections when both are queued). No hash-only equality decisions are used.

### Adaptive stride and bounded patch refinements

The measured render-frame EMA selects stride 8 only for a first-coverage backlog with spare frame-time headroom, falls back to stride 4 under pressure, and otherwise respects the selected stride. `-Ddiorama.adaptiveStride=false` locks the selected stride; `-Ddiorama.adaptiveCapture=false` disables halving the capture time budget during slow frames. Known surface tile edits with unchanged projection height now refine at most 64 dirty patches per job instead of falling back to a full tile solely due to patch count. A stable job clears only its own mask; persistence waits until all dirty regions have been processed. New tiles, changed maximum height and cave slices still require full passes.

### GPU-resident first coverage

Newly uncovered surface tiles with no CPU history can display the 128px GPU preview texture directly, avoiding glReadPixels and a second texture upload. A render-thread-owned LRU holds up to 64 previews, fenced by monotonically assigned tickets and dropped on world reset/eviction. CPU or regular GPU refinement replaces the preview as soon as its raster is uploaded; saved maps still require canonical CPU results. The resident path is disabled for SVG, anaglyph, and existing history (which requires coverage merging), and can be turned off using `-Ddiorama.gpuResidentPreview=false`. The benchmark still reads pixels for coverage/colour comparisons. Unconsumed stale tickets are bounded by the LRU.

### GPU-resident vector paths

SVG-style closed rectangle paths are now cached in VAO/VBO geometry and rendered with a GLSL 150 colour shader. Panning/zooming changes only transform uniforms. The cache is bounded by 64 buffers and 1.5 million vertices, and at most one new buffer is uploaded per frame. Existing Tessellator paths/raster remain fallback; resources are invalidated with tile content and session changes. This is independent of the GPU terrain readback path.

### Experimental native vector faces

Advanced minimap renderer cycles Raster / SVG paths / Native faces. Native faces build projected top and exposed south-facing polygons from detached block states, shape-box unions and biome-tinted face colours, not from baked pixels. Geometry is produced on the bounded vector worker and sent to the same VBO cache. It requires a complete captured ray span, surface layer, close/detail zoom and bounded geometry; incomplete coverage, glass/plant materials, unsupported shapes and oversized meshes fall back to raster-derived paths. Water/lava use opaque approximate surface colours, and painter ordering is not a replacement for full geometry depth, transparent compositing, shadows or upstream lighting. This is a first native vector mode, not a full vector replacement for every block. The ordinary canonical terrain pipeline remains active for persistence and fallback.

Native CPU meshes are additionally bounded to 16 cached tiles and selected only at detail zoom of at least two pixels per world unit. GPU vector drawing has an independent 250,000-face per-frame budget; immediate-mode fallback retains the original stricter cap. The headless fixture checks native vector vertex attributes, RGBA rendering and clipping in both OpenGL profiles.

### Batched GPU submissions

Preview requests now have eight bounded preparation/readback slots and submit up to `-Ddiorama.gpuBatch=4` jobs per render tick (1–8). A persistent input texture, output texture and framebuffer eliminate per-tile allocations for nonresident previews. Pixel-pack buffers and nonblocking fences remove synchronous preview readback; resident previews still bypass it entirely. Voxel refinement independently queues up to `-Ddiorama.gpuVolumeSlots=3` requests (1–4) with persistent per-slot readback buffers, so a preview backlog cannot starve refinement. The existing voxel texture grows only as needed, and identical palette/shape data skips upload using exact equality. Commands are queued in one GL context; these are batched submissions, not a single fused compute dispatch, and drivers may serialize texture reuse. Benchmark now tests serial and concurrent GPU candidates. This does not yet implement shared world-chunk GPU residency or canonical GPU persistence.

### Shared world-chunk GPU residency

The voxel path uses an R16UI chunk-page atlas by default (`-Ddiorama.gpuChunkAtlas=false` restores the dense-volume path). Each immutable captured chunk occupies a 256x256 page, and layer zero holds a 9x26 indirection table. Adjacent tiles reuse unchanged chunks; updated snapshots receive new pages and LRU eviction excludes pages needed by the submitted tile. The default 512-layer allocation (~64 MiB VRAM) and bounded CPU packing cache avoid repeated dense tile-volume uploads. Per-tile tint and page-table transfers remain. Status reports page hits/uploads. Mesa fixtures compare dense and paged output. Runtime throughput remains unmeasured.

### Native vector is now the primary vector mode

V cycles Raster → Native vector → Raster-derived paths → Raster. Native vector uses continuous projected block polygons, not the 512px pixel grid; it now draws known portions of incomplete tiles over the normal raster, clipping faces at the projected start of missing nearer columns. Foliage, water and transparent materials use stylised opaque flat colours instead of causing an entire tile to fall back. Unsupported shape boxes use a cube approximation. Historical terrain without captured block geometry remains raster; optional HD fallback is available at close zoom. The status line identifies actual native and fallback tiles. This is resolution-independent filled geometry, not literal SVG XML, and its flat shading is deliberately different from canonical lighting.

Heightfield preview now starts rays at the actual captured maximum height and traverses column boundaries analytically, rather than scanning all 256 Y levels. This addresses false unknown coverage from missing columns above the terrain; the regression fixture deliberately leaves distant high-ray columns unknown. GPU status also reports CPU preparation and render-thread submission microseconds per job. Chunk page identities clear on map reset.

The atlas page table additionally carries a 16-bit non-air section mask per chunk. The voxel ray marcher can skip entire known-empty sections up to the next vertical section or horizontal chunk boundary instead of fetching every air voxel. Missing chunks and unresolved state IDs are never marked empty. The shader fixture covers a floor below empty sections and an adjacent unknown region.

### Stable vector updates

Native and raster-derived vector jobs retain the last successful geometry while replacements are built, with a 500ms minimum refresh interval. The nearest 32 visible detail tiles are eligible for native meshes; visible entries are not evicted to satisfy another visible request. VBO cache eviction protects geometry drawn in the current and preceding frame, and allows up to 96 buffers / 6.5 million vertices (approximately 149 MiB of packed vertex data at the limit). This addresses identified mesh churn; client testing is still required.

### GPU compatibility diagnostics

GPU submissions now temporarily unbind and restore external pack/unpack buffers instead of refusing any nonzero binding. Preview and voxel readback faults switch to a synchronous compatibility path rather than permanently disabling the entire renderer; `-Ddiorama.gpuAsyncReadback=false` explicitly selects that path for testing. Status and benchmark failure rows expose the last recorded backend failure reason (shared across candidates of the same GPU backend). This is a defensive fix for potential runtime incompatibilities, not proof of the specific failure seen on the user's Angelica instance.

Vector geometry swaps are additionally deferred until the replacement has actually been drawn from its GPU buffer; a full upload budget no longer makes the previous mesh disappear for a frame. Pending native meshes remain bounded by the visible mesh cache.

### Angelica 2.2.46 texture upload compatibility

The transformed GLSMTextures methods do not implement FloatBuffer glTexSubImage2D or ShortBuffer glTexSubImage3D. All GPU terrain subimage uploads now use reusable native-order direct ByteBuffers, populated through typed views without additional copies, with explicit byte limits. Floating point RGBA32F and unsigned-short R16UI formats are unchanged. This covers preview columns, voxel atlas pages/table, dense volume fallback, material palette, tint and shape textures. The preview failure reason is retained after backend disable. CI disassembles packaged GPU classes to assert texture-upload descriptors are supported by the pinned Angelica API; Mesa tests remain separate. This checks linkage signatures, not execution inside Angelica.

### Consistent shading

A new persistent rendering preference (default on, `-Ddiorama.consistentShading=true`) preserves confirmed CPU pixels over approximate GPU previews and refinement, uses approximate results only as gap coverage, and schedules canonical refinement even for session-only maps. When confirmed history already exists, dirty updates go directly to the CPU canonical path. This avoids replacing previously shaded terrain with flat GPU approximations; newly explored gaps may still be temporarily approximate. Turning off the preference restores the former performance-first behaviour. Native vector mode remains intentionally stylised and is not canonical lighting.

### Fullscreen UI refresh

Responsive toolbar: Center player, Go to XYZ, Waypoints, layer, renderer, Rendering (direct GPU settings), Settings, Export and Deposits. Export and deposit filters open compact panels instead of permanently obscuring terrain. Go to XYZ centers the projected viewport without teleporting or requesting chunks; X/Z are bounded to the world range and Y to 0–256. Zoom +/- and mouse wheel, bottom status bar and consistent input hit-testing. The rendering menu is directly accessible from the map. Existing keyboard and waypoint behavior remain available.

### Linear-light approximate shading

GPU heightfield input colours now blend material/tint in linear light. Heightfield and voxel shaders apply default-style ambient/sun colour, height shading, side-face attenuation, saturation/exposure and sRGB encoding rather than shading sRGB values directly. Voxel transparent layers accumulate in linear light before grading. The optional directional/sky samples remain bounded approximations; native vectors use the same unoccluded daylight grade. The heightfield adds a cheap neighbouring-column sky term. This targets the fixed default style and does not reproduce canonical corner occlusion, water absorption, all geometry or full shadow reach. No claim of benchmark parity is made.

Benchmark UI now uses aligned columns on wider displays, alternating row backgrounds, highlighted recommendations, All/GPU/CPU filters, scrolling and a copy-results button (CSV text). Failed candidates retain their recorded failure string instead of reading the latest global error at display time.

The map toolbar now uses custom flat dark controls with active/hover states and retains vanilla click handling. It relayouts on layer/server permission changes, adds the player position/heading, fixed north compass and horizontal block scale, and shows player XYZ in the status bar. Canonical refinement retains provisional gap pixels during unstable updates rather than making partially explored terrain disappear.
