# LOD rewrite (Distant Terrain from scratch, Rust backend + full Vulkan)

Status: PLAN ONLY. Owner 2026-11-30: "We do not need to act upon this now, just keep this in mind when you start
working on remaking the LOD's." Starts when the Rust rewrite of the LOD section begins (after the current order:
shader parity, RT ladder; see DECISIONS "LOD rewrite targets").

Sources (owner-relayed, Gemini app, read in full 2026-11-30):
- docs/research/app-lod-native-engine.md (+ figs-lod-native-engine/): "VulkanMod Native LOD Engine" phased spec.
- docs/research/app-lod-eminus-architecture.md (+ figs-lod-eminus-architecture/): Eminus reverse-engineering + Iroh pillars.

## 1. Targets (owner, binding)

| target | definition we will measure |
|---|---|
| Visuals at least 2x better, "closer to Voxy or Eminus" | Side-by-side shot sets on fixed seeds/poses vs (a) today's Iroh LOD and (b) Voxy and Eminus run in an OpenGL Sodium reference clone (screenshots only, no code). Checklist must all pass: real block textures, exact biome tint, corner AO matching Smooth Lighting, textured water with depth falloff, plants/leaves (simplified), no holes/rings (LOD-GAPS invariant), no Moire shimmer, no z-fighting to max distance, seamless vanilla edge, snow stays white. Owner judges the final pair. |
| Performance at least 1.5x today's LOD | Same flight path + settings (RD, lod.distance 4096 and 12288, 1440p, RX 9070 XT RADV): whole-frame avg fps and 1% low with LODs on >= 1.5x the current Iroh LOD (baseline jar = lod line at rewrite start), AND LOD GPU ms (timestamps) and VRAM no worse. Measured, never modelled. Four interleaved launches (perf gate rule). |

Baseline is the CURRENT Iroh Distant Terrain, which is already Vulkan-native (Vista on GpuCore: voxel heap on the GPU,
mesh.comp, GPU cull, composite into main depth). Both documents assume a "Blaze3D/OpenGL-bridged" baseline, so their
4.27x / 1.54-2.73x / 15.5x figures do NOT apply to us. Our 1.5x has to come from real wins (below), and Phase 0
captures the baseline first.

## 2. Architecture we intend (verdicts on the two documents)

ADOPT (sound, fits Iroh):
- A1 Rust owns data: ingest snapshots, 3D sections, priority-weighted surface-preserving downsample (>=2 of 8 children
  solid, top-surface bias, water surface kept, snow tint carried, max light kept), cascade, store, and the binary greedy
  mesher (bitmask face cull over a 1-voxel halo, 2D merge keyed on material+biome+light+4 AO). Java keeps only the
  Vulkan side. One shared windows/levels function (Levels.drawn rule from LOD-GAPS) used by Rust and Java.
- A2 Packed quads in one SSBO "gigabuffer" + one static UINT32 quad index buffer, programmable vertex pulling (no vertex
  input). Format to settle by test: 8-byte quad (doc 1: x/y/z 5b, w/h 5b, localBiome 7b, light 4+4, 4x2b AO,
  materialId 16b; face from bucket) vs 12-byte (doc 2: 6-bit coords for 64^3 sections, sprite id + RGB565 tint). Lean
  8 bytes + per-section biome palette + material table; widen only if biome blend needs per-quad colour.
- A3 Six face-direction buckets per section per layer (opaque/cutout, translucent); whole-bucket backface cull.
- A4 Sub-allocation inside a few large device buffers (VMA virtual block or our own free list), frees retired after
  framesInFlight+1 (timeline or frame fence). No per-section VkBuffer. Join/leave frees 100%.
- A5 GPU cull in compute, outside any render pass: vanilla-overlap reject, frustum, camera-inside-AABB forced visible,
  Hi-Z against current-frame vanilla depth (reuse Iroh's Hi-Z chain, FSR HZ work), bucket backface; compacted
  vkCmdDrawIndexedIndirectCount with maxDrawCount clamped to live count. Two-phase Hi-Z (LOD occluding LOD) = MEASURE.
  Skip main-camera Hi-Z in shadow/reflection passes.
- A6 Real textures: texture array (sampler2DArray) baked on resource reload, per-face layers, full mips with
  alpha-coverage preservation, anisotropy; atlas+textureGrad fallback when layers exceed maxImageArrayLayers.
  Tint mask baked from BakedQuad.isTinted (exact, no grey heuristic). Anti-Moire: footprint-driven fade to the 1x1 mip.
- A7 Corner AO per 0fps rule (side1&&side2 -> 0 else 3-(s1+s2+c)) with diagonal flip; brightness curve tuned to match
  vanilla Smooth Lighting in side-by-sides.
- A8 Depth: NO reverse-Z anywhere (owner 2026-11-30: could massively break compatibility). LOD-private D32F standard-Z
  with its own projection whose near plane sits just inside the vanilla edge (precision comes from the pushed-out near
  plane, not from reverse-Z); composite against vanilla by linear depth;
  keep writing a depth the rest of the frame (FSR, clouds, particles, weather) can use (VL-6a rule). Single oversized
  fullscreen triangle for composite/fog passes, no vertex buffer. Never use exact depth==0 sentinels.
- A9 Vanilla edge: 1-2 chunk overlap + dithered fade, widened with camera speed.
- A10 Streaming: outward-first by (ring, distance), crosshair bias under spyglass/zoom, keep sections behind the camera
  resident (LRU), retain caches across setting changes (no rebuild on detail/distance change), flush dirty edits before
  chunk unload/RD shrink, a failed section never stalls its queue. Upload through a bounded per-frame staging budget.
- A11 Explored-border skirts (solid side walls, water walls to surface) so frontiers never show hollow cross-sections.
- A12 Plants: simplified compact clutter records in a cutout range (Eminus "Simplified plant geometry" idea, our own code).
- A13 Shader packs, three tiers: (1) overlay fallback past pack fog, (2) DH-style interface (already shipped:
  shaderpack/LodPull, dh_* programs; fix RQ-LODGAPS-a there), (3) Iroh native fragment contract
  (iroh_lod_shade / iroh_lod_viewPosition / optional vertex hook), example pack under MIT/CC0.
- A14 GPU timestamps per LOD stage in the profiler/Telemetry; debug views (level heat map, Hi-Z, AO-only, cull counts,
  heap occupancy).
- A15 Legacy renderer kept behind a switch until the 1.5x is measured, then deleted.

MEASURE FIRST (adopt only with numbers on RX 9070 XT RADV, and Windows NVIDIA where it matters):
- M1 WBOIT translucent water with Beer-Lambert + Fresnel vs sorted translucent buckets (doc 2 prefers sorted for glass).
- M2 Two-phase Hi-Z. M3 Mesh-shader path over the same quad buffer. M4 Half-res bilateral SSAO in composite.
- M5 Section size 32^3 vs 64^3 per level (cull granularity vs meshing batch). M6 Dedicated transfer queue + QFOT vs
  in-stream copies (GpuCore today). M7 Storage codec: keep Vista's codec (libdeflater/lz4_flex) vs zstd (Rust crate).
  M8 Height fog + unified atmospheric fog in composite vs current FogDecision.

NOT TAKEN (with reason):
- Java JCTools/SQLite/LMDB stack (doc 1/2 storage): the backend is Rust by owner decision; Vista's own packfile store
  stays unless M7 shows a win. SQLite only if we ever need it, and then WAL + checkpoint/close on exit. Never RocksDB.
- macOS / MoltenVK / KosmicKrisp tiers: Iroh targets Linux + Windows.
- Reverse-Z in any form, global or LOD-private (owner 2026-11-30): MC 1.21.1 vanilla, mods and shader packs assume
  standard Z.
- Owner 2026-11-30 confirmed: ignore macOS support, the Java/SQLite storage stack and reverse-Z.
- Copying anything from Eminus (PolyForm Shield), Voxy or Distant Horizons: study only (licence rule 4).
- The documents' speedup numbers and late-2026 driver/date claims: UNVERIFIED models.

## 3. Ladder (each rung testable; written when the rewrite starts)

LR-0 recon + baseline capture (fps, 1% low, LOD GPU ms, VRAM at 4096/12288; shot sets vs Voxy/Eminus reference clone)
-> LR-1 Rust section model + downsample + greedy mesher + pack/unpack tests (boundary values, >512 biomes, merge keys)
-> LR-2 gigabuffer + quad index + PVP opaque draw (untextured) behind a switch, LOD-GAPS invariant green
-> LR-3 texture array + tint mask + AO + anti-Moire (visual gate vs references)
-> LR-4 compute cull + Hi-Z + indirect count (perf gate starts)
-> LR-5 water/translucent (M1) + fog + edge fade + skirts + plants
-> LR-6 shader-pack tiers 1-3 + Navidson
-> LR-7 measured >= 1.5x and owner visual sign-off -> delete legacy.
