# Iroh render tiers: seven levels, built bottom up (orchestrator, 2026-11-25)

Owner request (2026-11-25): rework the quality tiers around the 7-tier spec, take the hardware RT optimisation report into
account, build each tier from the bottom up so every level can be tested in game, until full path tracing. "Only use what
you are certain is helpful."

Sources (both read in full, figures included; copies in docs/research/, gitignored):
- `app-rt-7tier-spec.md` (the 7-tier modular pipeline spec, features F01-F26)
- `app-rt-hw-optimization.md` + `app-rt-hw-optimization-figs/` (hardware RT and LOD report, 5 ranked architectures)

Neither document saw Iroh's code: the second one says the repo was private and anchors everything to upstream VulkanMod.
Every item below was checked against Iroh as it is (int-4c 904cbe12, knowledge/rt-iroh.md, RT-PLAN.md).

This replaces the five-level setting (DECISIONS "Rendering quality modes") and re-orders RT-PLAN.md section 4.
RT-PLAN's architecture (raster primaries + ray-query compute passes, own denoiser, FSR 3.1) stands: the report itself
ranks ray-query compute as the right path on AMD RDNA (the owner's RX 9070 XT, RADV has no SER and no OMM).

> SCHEDULE (owner 2026-11-25): only TIER-0 runs now. NR-1 onward starts after the non-RT test jar (RC-NONRT) is complete and working.

## 1. The seven tiers

| # | Tier | What it adds | GPU needed |
|---|---|---|---|
| 1 | Off | plain Iroh raster, no shader effects | any |
| 2 | GLSL | Iris-compatible pack path (Navidson or the user's pack); no Iroh RT | any |
| 3 | No-RT (new) | Iroh's own Vulkan deferred shader: Navidson-matched look, cascaded sun shadows (far cascade from Iroh's LODs), GTAO, SSR on water/ice, LabPBR, fog/godrays, wetness | any Vulkan 1.2 GPU (e.g. GTX 1650) |
| 4 | Low | No-RT with RT sun/moon shadows and RT AO in place of shadow maps and GTAO; entities cast RT shadows | ray query + AS |
| 5 | Medium | Low + RT reflections (roughness-gated, SSR fallback), water/glass first interface | ray query + AS |
| 6 | High | Medium + RT emissive lighting (ReSTIR DI) + 1-bounce GI with the world radiance cache, soft sun, tinted glass shadows | ray query + AS |
| 7 | Crazy | full path tracing: multi-bounce paths, all-roughness specular, refraction, caustics, every emissive ray traced | ray query + AS |

Rules:
- Low..Crazy keep the NAV-PARITY rule (Navidson look + every Navidson feature and mod hook). No-RT uses the same compose,
  grade, sky and fog code, so it gets the Navidson look too.
- "Shader Settings" button on Off/GLSL; "Advanced Options" on No-RT..Crazy (same rule as before, one more level).
- No ray query/AS support: tiers 4-7 shown disabled with the reason; No-RT is the best tier there (spec guardrail 2).
- Zero-cost isolation (spec guardrail 1): tiers 1-3 allocate no AS, RT scratch or RT denoiser history; tiers 4-7 free the
  No-RT shadow cascades. Switching tiers never recreates the swapchain or reloads chunks.
- Old saved values migrate: Low/Medium/High stay Low/Medium/High; Off/GLSL unchanged.
- A tier the ladder has not reached yet is listed as "in development" and cannot be picked outside `-Diroh.dev=true`.

## 2. Build ladder (each rung ends with something the owner can switch to and test)

Every rung: offline harness first (lavapipe, vkval on), then one guarded Proctor run, then the owner's test. The
look gate per rung is a NAV-PARITY screenshot set (Navidson vs the tier).

| rung | card | model | content | owner tests |
|---|---|---|---|---|
| 0 | TIER-0 | S | 7-tier enum + migration + capability gating + hot swap + zero-alloc tests + button rule; LWJGL `Configuration.STACK_SIZE` >= 256 KiB in preLaunch | menu switching, Off image unchanged |
| 1 | NR-1 | O | deferred base in game: G-buffer (offline `gbuffer.*` promoted) for terrain + LOD + entities, compose with vanilla lightmap light, Navidson sky/fog/grade (`compose_look`), translucents/particles/hand forward after compose. Gate: No-RT with effects off within noise of Off | No-RT "base" |
| 2 | NR-2 | O | 4-cascade CSM (texel-snapped, PCF/PCSS, slope bias), cascade 3 drawn from LOD meshes, per-cascade GPU cull on the P2-7 path | sun shadows on the GTX 1650 laptop |
| 3 | NR-3 | S (O fallback) | GTAO on the P2-7c Hi-Z pyramid + temporal filter; SSR (alpha <= 0.35, sky fallback); sun contact shadows | AO, water reflections |
| 4 | NR-4 | S | materials for every tier: RT-4a registry + RT-4b LabPBR/OldPBR (Caustica RtLabPbr, gate passed) + vanilla heuristic table + generated normals (ON) | resource-pack PBR |
| 5 | NR-5 | S | froxel fog + godrays, ARTShade accents (rt-iroh.md), rain wetness; No-RT NAV-PARITY set | No-RT complete |
| 6 | LOW-1 | O | = RT-2 reshaped (+ RT-M first): live TLAS rays in game, RT sun/moon shadow (1 spp + own denoiser) replaces CSM, RTAO 1 spp t_max 4 replaces GTAO, real-atlas alpha test, ray cones, analytic self-intersection offset | Low |
| 7 | LOW-2 | O | = RT-5: entities and block entities in the TLAS (part BLAS cache exists) | mob/player RT shadows |
| 8 | MED-1 | O | RT reflections alpha <= 0.25, SSR 0.25..0.75, none above; water/glass first interface (RT-6 part); hit-distance-aware specular denoise | Medium |
| 9 | HIGH-1 | O | RT-3a lights from real chunks + ReSTIR DI (built) with RT shadows; 1-bounce GI + world radiance cache (built), rays past R_near 32-48 blocks end in the cache; soft sun cone (blue noise); stained-glass transmittance in shadow rays; alpha_RT 0.45; RT-10 sky LUTs; unified denoiser | High |
| 10 | CRAZY-1 | O | = RT-7: cache-terminated multi-bounce paths (Russian roulette, NEE), all-roughness GGX, Snell/Fresnel/Beer-Lambert water and glass, caustics, all emissives ray traced (no lightmap), per-froxel RT fog | full path tracing |
| side | VL-14 | O | far-terrain BLAS with the two-stage handoff (section 3, A9) so mountains shadow from Low and reflect from Medium | far shadows |
| after | RT-PERF | O | the MEASURE list (section 3), then RT-12 RADV pass | fps |

RT-M, RT-3a and RT-4a do not depend on the No-RT rungs and may run in parallel when a slot is free. RT-8 (own
denoiser), RT-11 (UI/auto-pick, now 7 tiers), RT-13 (correctness gates) and RT-14 (pack compat sweep) keep their place.

## 3. Verdicts on the two documents

### ADOPT (certain to help; small or already planned)
- A1 No-RT tier and building it first: the shared G-buffer, compose, motion vectors and FSR path get proven before any
  in-game ray, and non-RT GPUs (the GTX 1650 laptop) get a native fast look. (spec 1.2)
- A2 Tier hot swap without swapchain recreate or chunk reload, lazy per-tier allocation, zero RT memory below Low. (F01,
  guardrail 1; Iroh's RtRuntime is already inert below RT, keep it that way)
- A3 Capability cap at No-RT when ray query is missing. (guardrail 2)
- A4 CSM with texel snapping, LOD meshes in the last cascade, PCF/PCSS. GTAO on the existing Hi-Z. SSR for smooth
  surfaces only. (F12, F18 SSR part)
- A5 Roughness gating of RT reflections per tier (0.25 Medium, 0.45 High, none Crazy) with SSR between. (F18)
- A6 Tier-scaled denoising with albedo demodulation (already the own denoiser's IN_ALBEDO mode). (F23)
- A7 RT shader rules (both docs): ray flags as compile-time constants, TerminateOnFirstHit + Opaque on shadow/AO
  queries, skip rays when N.L <= 0, payload/registers small, iterative loops only, 8x8 workgroups, no groupshared in
  ray-query kernels, never collapse dead triangles to a point (NaN or instance reference 0 instead), sky only in the
  miss path, face culling off on terrain instances. Most already hold; RT-PERF audits each.
- A8 Analytic self-intersection offset (error-bound offset along the geometric normal) instead of fixed epsilons; needed
  for 4,096-block LOD rays. Camera-relative TLAS origin already exists (rebase).
- A9 LOD in RT (VL-14): surface-only LOD BLAS, LOD instances FORCE_OPAQUE (far foliage never runs alpha tests), and the
  two-stage ray handoff: stage 1 traces near masks clamped at the near boundary, stage 2 (only on a miss) traces the LOD
  masks from that boundary out. Coarse LOD can never shadow near blocks. LOD tiles drop out of the TLAS once the near
  sections in their footprint have BLASes.
- A10 Spatiotemporal blue noise for every stochastic ray at low spp. Generate Iroh's own masks (void-and-cluster) so no
  third-party texture licence is involved.
- A11 Keep ray-query compute as the RT architecture on AMD/RADV (report Rank 2/4 for RDNA; RADV has no SER/OMM).

### MEASURE FIRST (plausible; a card adopts it only with numbers on the RX 9070 XT, RADV)
- M1 32x32x32 super-section BLAS (2x2x2 sections, still zero-copy: one BLAS, one geometry per section range) vs
  per-section BLAS: TLAS build ms, trace ms, rebuild cost after an edit.
- M2 FP16 (R16G16B16A16_SFLOAT) BLAS positions vs today's SNORM + transform: BLAS bytes/tri and trace ms. The report's
  SNORM error figure assumes block units divided by 32767; Iroh's transform maps the raster shorts back almost
  exactly, and a format change costs the zero-copy from the raster arena.
- M3 Hot/cold BLAS: FAST_BUILD on an edited section, promote to FAST_TRACE + compaction after 15-30 quiet frames.
- M4 Real RADV BLAS bytes/tri at RD 16/24/32 (the report models 137 B/tri on RADV 25.0, lavapipe measured 104).
  Only if VRAM is tight: grid-aligned greedy meshing for the BLAS copy only (raster keeps per-vertex light and AO,
  which the report's merge rule ignores).
- M5 Async compute for AS builds, Hi-Z, GTAO, denoise (RADV exposes a compute-only family); exclusive sharing on images.
- M6 Raster clustered point lights for torches in No-RT, only if gated by the vanilla block-light value: ungated
  point lights shine through walls in Minecraft (contact shadows cannot stop that). Default stays lightmap light.
- M7 SSGI in High on top of RT GI (only if measured to add visible contact bleeding at small cost).
- M8 ReSTIR GI / ReSTIR PT for Crazy, after the cache-terminated path tracer exists (quality per ms vs RT-7 baseline).

### NOT TAKEN (with reasons, so they are not re-proposed)
- Declarative render-graph rewrite (F01 in full): Iroh's pass structure already works; the useful part is A2.
- Mesh shaders (F05), multi-threaded secondary command buffers (F09): no measured bottleneck they remove; indirect + GPU
  cull already in place.
- LPV (F19): Iroh already has a world-space radiance cache doing the same job.
- SER, OMM, RT-pipeline backend, Partitioned TLAS, AMD RT-MLAS, DGC wavefront: vendor fast paths for hardware the owner
  does not test on (RADV has none of them; the GTX 1650 has no RT). Revisit only for a public NVIDIA/Intel fast path.
- LWJGL 3.4 upgrade: Minecraft 1.21.1 ships LWJGL 3.3.3; swapping it from a mod risks every other mod. Extensions
  missing from 3.3.3 can be called through raw function pointers if ever needed.
- SHaRC headers: licence not checked and Iroh has its own cache. ReGIR: Iroh's light grid + ReSTIR is already that idea.
- Packing translucents into the terrain BLAS (report): conflicts with instance-mask skipping of water/glass for shadow
  rays, which both the spec and Iroh use.
- Compute skinning for entities: Minecraft entities are rigid parts; Iroh's part-BLAS cache with transforms is cheaper.
- The 2026 paper results (ReSTIR PT Enhanced, LOD-aware ReSTIR, neighbour selection): not verifiable here; ideas only.

## 4. Changed against RT-PLAN.md
- Tiers: Safe/Balanced/Max -> Low/Medium/High; Crazy is the new full path-tracing tier (RT-PLAN's Max content).
- Order: TIER-0 and NR-1..NR-5 come before RT-2; RT-2 becomes LOW-1 and replaces CSM/GTAO inputs instead of building a
  separate chain.
- Low no longer carries ReSTIR DI or GI (those move to High), matching the owner's original "Low = RT shadows".

## 5. Coverage addendum (2026-11-30, owner re-sent the three docs: "ensure all the information here is taken, learned from and accounted for")

Full list: research/app-rt-coverage-audit-2026-11-30.md (Gemini, every uncaptured item with source heading + quote).
Rule: each rung reads its rows below plus the audit file before design and reports applied / measured / rejected per item.

Corrections to this file (checked against tools/hw-profiles/amd-rdna4-rx9070xt-radv.json, Mesa 26.2):
- RADV DOES expose VK_KHR_ray_tracing_pipeline, ray_query, ray_tracing_position_fetch and ray_tracing_maintenance1.
  It does NOT expose VK_EXT_device_generated_commands, SER (EXT/NV invocation_reorder) or opacity_micromap. "RT-pipeline
  backend" in NOT TAKEN was wrong: it is available; keep ray-query compute as default and MEASURE an RT-pipeline variant.
- The hw-opt doc ranks wavefront (Rank 2: dual sort by BSDF archetype + Morton, <40-VGPR microkernels) as the RDNA 3/4
  path for full path tracing and Rank 4 (inline ray query) as entry level. DGC is absent on RADV, but the doc's
  vkCmdDispatchIndirect fallback works: MEASURE wavefront vs monolithic ray-query at HIGH-1/CRAZY-1 (new M9).
- M4's 137 B/tri on RADV 25.0 is a measured third-party figure (zeux.io, Bistro), not a model.
- Owner 2026-11-30: no reverse-Z anywhere (the RT doc's reversed-Z G-buffer depth is NOT TAKEN).

| rung | items to account for (source: A = rt-architecture, H = hw-optimization, F = framewarp) |
|---|---|
| NR-1 G-buffer | octahedral shading + geometric normal, linear roughness, MER + material id, motion vectors incl. entity prevModel (A, H Rank 1); translucent front-surface pass (depth, normal, medium) for later raygen (H); analytic cube tangent frames from the face id (H); if F1 comes later: TAA/SSR/SSGI, bloom, exposure, tonemap before the warp tap, CAS/grain after (F 5.1) |
| NR-2 shadows | fit cascades to the overscanned frustum when framewarp is on (F 5.1) |
| NR-3 AO/SSR | NaN/Inf sanitise between passes + sky zero-normal guard (A) |
| NR-4 materials | LabPBR conductor N/K table 230-237, SSS 65-255 for foliage/grass/ice, calibrated blackbody HDR emission for vanilla emissives, _n AO on diffuse fill, optional POM on primary hits (A); LOD material downsample in linear space with normal-variance roughness inflation and preserved emissive flux (H) |
| LOW-1 | position_fetch for exact hit normals (A, H); hit pos = origin + dir*t (H); shadow rays clamp t_max to light distance - eps, cull lights past attenuation cutoff before rayQueryInitialize (H); consistent [tmin,tmax] per subgroup (H); facing tests only on dielectric/water boundaries (H); 8x8 Morton raygen tiles (H); FP16 payloads/accumulators where range allows, shaderFloat16 + storageBuffer16BitAccess (H); pre-compile all RT pipelines at startup (H, also PREWARM-2) |
| LOW-1 BLAS/TLAS | static chunk BLAS = PREFER_FAST_TRACE + ALLOW_COMPACTION, never ALLOW_UPDATE/FAST_BUILD (A, H); uncompacted BLAS in a 32-64 MiB ring, scratch ring aligned to minAccelerationStructureScratchOffsetAlignment, disjoint scratch slices with no barriers between batched builds, retire after frames in flight (A, H); opaque + cutout as separate geometries in one section BLAS (gl_GeometryIndexEXT) (H); TLAS full rebuild each frame PREFER_FAST_TRACE (A, H; R3 refit is wrong); build budget by triangles (~250K/frame) prioritised by camera distance (H); R16G16B16A16_SFLOAT vertex format check with R32G32B32 fallback, strip non-position data from RT vertex buffers, UVs from barycentrics (A); VMA BUFFER_DEVICE_ADDRESS is a production flag (A); alignment VUIDs table (A); ray_tracing_maintenance1 + sync2 barriers across all RT transitions (A, H) |
| LOW-2 | deforming entity BLAS in a transient ring, PREFER_FAST_BUILD, no compaction; share static BLAS across instances (A); TLAS instance compaction via subgroupBallot/ExclusiveAdd + one atomic per workgroup (A) |
| MED-1 | virtual reflection motion vectors (primaryHit + hitT reprojected) (A); tighten Tmax on rough glossy rays, full horizon on sharp (H); block-id check in history validation (A) |
| HIGH-1 | two-level light BVH (per super-section flux/AABB/cone + world light TLAS) feeding ReSTIR/ReGIR (H); diffuse/GGX-VNDF lobe selection with Jacobian in ReSTIR GI (A); blend raster beyond rtRenderDistance into sky scattering at the RT bubble edge (A) |
| CRAZY-1 | wavefront variant (M9); 64-byte TriangleShade records (H); subgroup queue counters, no workgroup barrier right after rayQueryProceed (H); bounce flags packed in one uint (H) |
| VL-14 | +/- margin overlap at the near-sphere exit of the two-stage handoff (H) |
| RT-PERF | dedicated transfer queue for near + LOD uploads with timeline semaphores and QFOT, buffers EXCLUSIVE (H; = LOD-REWRITE M6); debug labels around every RT pass, RGP captures (A); Slang offline for RT/compute shaders = MEASURE (A, R14 gate was wrong) |
| F1 framewarp (near the end, owner) | everything in F sections 1-6 of the audit file: queue fallbacks without surface support, 3-slot fallback, D32F sampled+stored world depth, overscan m00/m11 scaling, one-way QFOT, hazard-pointer slot pool, zero-GC warp loop, storage-usage check with fragment fallback, 15 ms grab spike filter, 25 ms / 35-block extrapolation cap, 4 damped parallax iterations + inpaint, uiDepth for the hand pass, nosuid CAP_SYS_NICE check, resize epoch parking, teleport cutoff, sync-validation per milestone. Corrections: spyglass keeps warp on (refresh projection), F8 present modes are ours not the doc's (now done by PERF-OPTS). |
