# FWA plan: Fancy World Animations features in Iroh (card FWA-0, 2026-11-25)

Research only. No Iroh code changed, nothing built or launched. Source studied (read-only, untrusted data):
`~/Projects/iroh/reference/FancyWorldAnimations` (git clone, branches incl. `1.21.1`, `main` = MC 26.3 at 967ee23d)
and `~/Projects/iroh/reference/FancyWorldAnimations-1.21.1` (plain checkout of branch `1.21.1`, commit 04ee2fb3, mod 1.3.10).
Both are under the gitignored `reference/`. Nothing from them was built or run.

## 1. Licence verdict

| item | finding |
|---|---|
| Code | MIT. `LICENSE` is the stock MIT text but the copyright line is the unfilled template `Copyright (c) <year> <copyright holders>`; `fabric.mod.json` says `"license": "MIT"`, author `maDU59_`; GitHub API says MIT (spdx). All 224 commits but 2 are by maDU59; two one-commit contributors (Bawnorton, miqueaslell-code, nanakytim: tiny). |
| Assets | `assets/fwa/icon.png` (1080x1080 logo, author's own, no separate licence) and `lang/en_us.json`, `lang/es_ar.json` (es_ar is likely a contributor translation), `blacklist.json` (a block/mod id list). No textures, models, sounds or shaders: the mod reuses the resource pack's own block models at runtime. We take none of the assets (own lang keys, own icon). |
| Copied from Minecraft / other mods | Nothing pasted from Mojang found: the vanilla hooks are thin mixins (`@ModifyReturnValue` on `ChestLidController.getOpenness`, `@Redirect` on `ModelPart.setPos`, `@WrapOperation` on `BookModel.setupAnim`); `AnimationRenderer.getShade` re-implements the public `Level.getShade` weighting (a formula, not Mojang text). Compat code touches Sodium/Iris/Scholar/Map Atlases APIs through `isModLoaded` gates and name strings only. Mod-id strings in `ModCompat` are plain data. |
| Other licences | None in the tree (no vendored libs, no third-party headers, no `NOTICE`). `gradle-wrapper.jar` is Gradle's (Apache-2.0); we never take it. |

**Verdict: legally permissible.** MIT code may be copied into LGPL-3.0 Iroh with the MIT notice kept. Recommendation anyway:

1. **Do not port the renderer.** Its design (every animated block re-emitted as a model through immediate-mode `BufferBuilder` each frame) is the cost the owner already hit: 71.7% of frame time in a trial chamber (`elemore-core/CHANGELOG.md`, FWA row). Iroh needs a different architecture (section 4), so there is little to copy anyway.
2. **May copy with attribution** (add to `NOTICE` in the same commit, SKILL rule 4): the pure, Minecraft-free math: `utils/Curves.java` (easing), the per-animation pivot/angle tables (`DoorAnimation`, `TrapDoorAnimation`, `FenceGateAnimation`, `LeverAnimation`, `ButtonAnimation` kinematics), `SwingingBlockHelper` chain-grouping rules, `blacklist.json` default ids, and the mod-id registrations in `ModCompat.registerAnimations`. Copy only when a card names the file; otherwise write fresh from the observed behaviour (animation feel is not copyrightable; the code is).
3. **Never copy**: icon.png, lang files, config UI classes, the Gradle wrapper, anything under `compat/` that is Sodium/Iris internals glue (clean-room rule 5 applies to our Sodium/Iris stand-ins: FWA's Sodium mixin `BlockRendererMixin` and Iris `ShadowRendererMixin` are written against those mods' internals and are of no use to us).
4. **Open point for the owner** (low risk): the template copyright line means the licensor name is not stated in `LICENSE`. We attribute to "maDU59_ (Fancy World Animations)" as the repo metadata does; if we copy a file, also keep a `// Adapted from FancyWorldAnimations (MIT), maDU59_` header on it.

NOTICE text to add when a file is copied (one block, list the files):

```
Fancy World Animations (FWA), https://github.com/maDU59/FancyWorldAnimations
  Copyright (c) maDU59_ and contributors. MIT License (full text in licenses/FWA-MIT.txt).
  Files adapted (modified, see git history): <list per copy commit, e.g.
    src/main/java/dev/elemore/iroh/anim/Curves.java  <- fr/madu59/fwa/utils/Curves.java (branch 1.21.1, 04ee2fb3)>
```

and the licence text saved as `licenses/FWA-MIT.txt` (stock MIT text, "Copyright (c) maDU59_ and contributors"). No NOTICE entry is needed for a card that writes everything fresh.

## 2. Versions, loaders, APIs

- Fabric only for the mod itself plus separate NeoForge branches (not relevant). Branch `1.21.1` exists (fabric.mod.json: `minecraft 1.21.1`, java >=21, fabric-api `*`, fabricloader >=0.18.2; built with Mojang mappings, `fabric_version 0.116.8+1.21.1`, ModMenu 11.0.4). `main` targets MC 26.3 (needs MC > 26.2, Java 25): irrelevant to us. Every branch is mod version 1.3.10.
- Client-only (`"environment": "client"`), no server, no network packets, no registries added.
- APIs used: Fabric `WorldRenderEvents.AFTER_ENTITIES` (draws every frame), `ClientChunkEvents.CHUNK_UNLOAD`, `ClientLifecycleEvents`, `ClientPlayConnectionEvents.DISCONNECT`, `ClientWorldEvents`, `ResourceManagerHelper` reload listener (blacklist), `/fwaConfig` client command, ModMenu entry, Mixin extras (`@WrapOperation`, `@Local`, `@ModifyReturnValue`).
- Mixins (client config `fwa.client.mixins.json`, `defaultRequire 1`, plugin `ModCompatPlugin` gating by `isModLoaded`):

| mixin | target | what it does |
|---|---|---|
| ClientLevelMixin | `ClientLevel.sendBlockUpdated` HEAD | state change old->new starts an animation |
| LevelChunkMixin | `LevelChunk.replaceWithPacketData` RETURN | scans freshly received sections (palette `maybeHas`) for permanently animated blocks |
| RenderChunkRegionMixin | `RenderChunkRegion.getBlockState` HEAD cancel | the chunk mesher sees AIR at animated positions (block hidden from the terrain mesh) |
| SetSectionDirtyInvoker, GetContentHeightInvoker | `LevelRenderer.setSectionDirty` invoker, config screen | trigger remesh at anim start/end |
| BlockEntityRenderDispatcherMixin | `BlockEntityRenderDispatcher.render` HEAD cancel | hides the original BER while the animated copy draws |
| ChestLidControllerMixin | `ChestLidController.getOpenness` (ModifyReturnValue) | chest easing |
| ShulkerBoxModelMixin | `ShulkerBoxRenderer.render` redirect of `ModelPart.setPos` | idle lid bob when fully open |
| BellRendererMixin, LecternRendererMixin | `BellRenderer.render` (WrapOperation), `LecternRenderer.render` `BookModel.setupAnim` | idle bell sway, lectern book animation |
| AbstractSignRendererMixin | sign renderer (branch 1.21.1 only) | sign animation hook |
| compat/vulkanmod/BlockRendererMixin | `net.vulkanmod.render.chunk.build.renderer.BlockRenderer.renderBlock` HEAD cancel, gated by `isModLoaded("vulkanmod")` | FWA's own VulkanMod support |
| compat/sodium, compat/iris, compat/scholar | Sodium `BlockRenderer.renderModel` (swaps in a 0.0002-scale invisible model), Iris `ShadowRenderer.renderEntities` (draws in the shadow pass), Scholar | other-mod bridges |

Under Iroh the stock FWA 1.21.1 jar would be wrong: Iroh is mod id `iroh` and does not `provides vulkanmod`, so FWA's vulkanmod mixin does not apply; `RenderChunkRegionMixin` applies to a vanilla class Iroh's mesher does not read (Iroh builds from `RenderRegion`), so animated blocks would draw twice (static in the mesh plus animated copy). UNVERIFIED (static read, no run). FWA is NOT in `instances/Vulkan/mods` today (369 jars); an old `config/fwa.json` remains in four instances (owner values: `animation_render_distance 32`, `infinite_animation_render_distance 64`, `shadow_animation_render_distance 0.4`, `lantern_state false`, `lantern_override false`, `chain_state false`), and the elemore-core CHANGELOG shows it was in the GL pack during the 2026-11 profiling.

## 3. Feature list (from `FancyWorldAnimationsClient.typeOf`, `anims/*`, `SettingsManager`)

How it works in the mod: a block-state change (or a chunk scan) creates an `Animation`; the mesher hides that block; each frame the mod re-emits the block's baked quads through the vanilla `MultiBufferSource` with a pose derived from an easing curve; on completion the block is un-hidden (remesh). Permanent ones (lanterns, chains, bell, lectern, end portal frame eye, jukebox disc) stay hidden and animate forever within a radius.

| # | feature | kind | trigger | how (pose) | config rows in FWA |
|---|---|---|---|---|---|
| 1 | doors (incl. DramaticDoors, Alex's Caves gingerbread, Every Compat) | one-shot | `OPEN` property change | rotate model about hinge edge (AABB of the closed state), thickness offset | state, easing, speed, redstone |
| 2 | trapdoors | one-shot | OPEN | rotate about the hinge edge | state, easing, speed, redstone |
| 3 | fence gates | one-shot | OPEN | two-leaf split (`ModelSplitHelper` slices model quads by position), each swings | state, easing, speed, redstone |
| 4 | levers | one-shot | POWERED | handle quads split from base and rotated | state, easing, speed, split |
| 5 | buttons | one-shot | POWERED | press-in translate | state, easing, speed |
| 6 | repeaters | one-shot | DELAY | slide the torch | state, easing, speed |
| 7 | layered cauldron / lava cauldron | one-shot | LEVEL | fluid level lerp | state, easing, speed |
| 8 | composters | one-shot | LEVEL | fill level lerp | state, easing, speed |
| 9 | chiseled bookshelves | one-shot | slot change (BE items; Scholar compat) | book pops in/out | state, easing, speed |
| 10 | big dripleaf | one-shot | TILT | leaf tilt | state, easing, speed |
| 11 | redstone dust | one-shot | POWER | colour lerp old->new | state, easing, speed |
| 12 | campfire | one-shot | LIT | fire/log fade | state, speed |
| 13 | vault | one-shot | VaultState | lid opening | state, easing |
| 14 | chests / ender chest | BER | BE lid | easing on `ChestLidController.getOpenness` | easing |
| 15 | shulker box | BER, permanent while open | opened | idle lid bob | state, speed |
| 16 | jukebox disc | permanent | HAS_RECORD | disc spins | state, easing, speed, infinite |
| 17 | lectern | permanent + BER | HAS_BOOK | book idle float / page turn | state, easing, speed, infinite |
| 18 | bell | permanent (BER) | always | idle sway | state, speed, infinite |
| 19 | end portal frame | permanent | HAS_EYE | eye bob/preview | state, easing, speed, infinite |
| 20 | lanterns (incl. hardcore_torches, wilderwild, Alex's), hanging only | permanent | always (hanging) | pendulum with per-block phase, weather coupling | state, override, speed, intensity, weather |
| 21 | chains (vertical, grouped with the lantern at their end) | permanent | always | the whole chain swings (SwingingBlockHelper groups chain + lantern, `chain_grounded` stops grounded chains) | state, grounded, swing speed/intensity |
| 22 | tripwire hook | disabled in source (commented out) | | | |

Global options: `mod_toggle`, `animation_render_distance` (default 96 in 1.3.10, owner pack 32), `infinite_animation_render_distance` (default 256 in source; 64 in owner config), `shadow_animation_render_distance` (0.8, shadow-map distance factor); `fwa-blacklist.json` (mods and block ids to skip); API (`AnimationAdditions`, `AnimationDisabler`, `SwingDriver(s)`, `HangingSwing`, `BlackListOverrides`) for other mods to register blocks. Config is `config/fwa.json`; screen via ModMenu and `/fwaConfig`.

## 4. Design for Iroh

Principle: **zero CPU work per frame for idle blocks, and bounded work only for blocks that are mid-animation.** FWA pays per frame for every swinging lantern and chain in a 256-block radius; Iroh does not repeat that.

New package `dev.elemore.iroh.anim` (client-only), Mixins in `iroh-compat.mixins.json` style files, option group "Animations".

### 4.1 Common core (all features)
- `AnimKind` registry: block -> kind, cached per `Block` (like FWA's `typeOfCache`), mod blacklist (`iroh-anim-blacklist.json` in config, defaults copied from FWA's list with attribution if used), add-on registration for modded doors/lanterns (our own tiny API, no FWA API compatibility needed: no pack mod calls it; to verify `grep -r "fr/madu59/fwa" ` over the 369 jars = 0 expected).
- Trigger: HEAD inject on `ClientLevel.sendBlockUpdated` (old and new state); chunk-load scan using the section palette (`PalettedContainer.maybeHas`) only for permanent kinds. Pure decision function `AnimDecider(oldState,newState)->Optional<AnimPlan>` testable headless.
- Mesh mask: one check per section build in Iroh's `BuildTask` (a `Long2ObjectMap<AnimSectionMask>` lookup per SECTION, not per block; only sections with an entry test positions). Mask holds block positions to skip (and, for permanent layer, to emit into the instance layer instead). This is Iroh's own mesher: no `RenderChunkRegion` mixin needed. Remesh at anim start and at end uses the important-rebuild path (exempt from `ChunkDeferPolicy`).
- Settings: new `IrohOptions.Category.ANIMATIONS` (tab beside VIDEO/QUALITY/PERFORMANCE/SHADERS/ADVANCED) with `Opt` rows (section 6), JSON in `config/iroh.json`, lang keys `iroh.options.animations.*`.
- Coexistence: if mod id `fwa` is present, Iroh anim layer disables itself and logs one WARN (the stock jar would double draw).

### 4.2 One-shot animations (features 1-13): "transient overlay"
- Idle cost: none. The final state lives in the normal chunk mesh. The animated copy exists only during the 0.15-0.6 s of the animation (timeline `AnimClock`, game-time ticks + partial tick).
- Active cost: per animation about 6-80 baked quads transformed on the CPU into a pooled array and written through a `QuadBatch` (preallocated, reused) to the existing entity/moving-block `RenderType`s (`cutoutMipped` / `translucentMovingBlock`). At most a few dozen animations alive at once; negligible.
- Start/end each cost one section remesh on Iroh's async mesher (FWA pays the same; measure in FWA-3 with the existing remesh counters).
- Pose maths: pure `AnimPose` functions, Minecraft-free, unit-tested (end pose equals static pose, no pop; monotone progress; reverse mid-animation continues from current angle: FWA tracks `reverseCount`).
- Light and shade: sampled once at start (and on neighbour light change); shade uses the same weights as `Level.getShade` (public behaviour).

### 4.3 BER-side (features 14, 15, 17b, 18): thin mixins on vanilla renderers
- Chest easing, shulker bob, bell sway, lectern book: tiny `@ModifyReturnValue`/`@WrapOperation` mixins on `ChestLidController.getOpenness`, `ShulkerBoxRenderer`, `BellRenderer`, `LecternRenderer`. Targets are NOT touched by any Iroh mixin (grep of `src/main/java` and mixin json: no `ChestLidController`, `ShulkerBoxRenderer`, `BellRenderer`, `LecternRenderer`, `BlockEntityRenderDispatcher`, `ClientLevel`, `LevelChunk` mixins). Cost is per drawn BER only (no new objects). Collision risk is with pack mods: `enhancedblockentities` (bakes chests, bells, signs, shulkers into the chunk mesh, which makes the BER never run, so these animations silently do nothing there; document) and any mod redirecting the same calls (scan: `tools/overwrite_scan.py` + `tools/injector_scan.py`, FWA-8).

### 4.4 Permanent animations (features 16-21): GPU instanced layer, the part that makes Iroh cheaper than FWA
- Static vertex buffer per animated model state (lantern, soul lantern, chain axis variants, bell, end portal eye, disc) uploaded once from the baked model (resource reload hook); per-section instance list `{pos, phase, amplitude, light, state-id}` built in the section mesh task from the palette scan and updated only on block/light change. No per-frame CPU per block.
- Vertex shader applies the pendulum (rotation about the hanging pivot) and the idle sway/spin: `angle = A * sin(w * (t + phase))`; chains animate the whole group about the top pivot with the lantern at the end (grouped at instance build time by the SwingingBlockHelper rules, rewritten).
- Visibility: reuse the visible-section list from `SectionGraph` (GPU terrain cull results already exist, `vulkanmod.md` P2-7) so out-of-view sections issue no draw; radius from the setting. One indirect/instanced draw per visible section with instances, or one draw per frame over a compacted instance buffer.
- The hidden block is masked from the section mesh (4.1), so no double draw.
- Shadow pass: the same instance buffer drawn in Iroh's shadow pass within `shadowFactor` of the radius (FWA: 0.8 factor).
- Shader-pack mode (Iris loader): treated as a third-party draw (policy in `iris-loader.md` section 10); needs a block-id vertex attribute equivalent to Iris `mc_Entity`; first version emits "moving block" id (UNVERIFIED how Navidson reacts).

### 4.5 RT and LOD interaction
- **LOD (Vista / Iroh Distant Terrain)**: no exclusion needed. Animations exist only for loaded client chunks within the animation radius (<= 64 blocks default), LOD covers beyond the loaded render distance, and the LOD meshes come from stored heightfield/block samples with no animated state. Add one assertion in FWA-1: LOD never reads `AnimSectionMask`.
- **RT BLAS**: Iroh's BLAS reads the section arena in place (`VulkanModSections`). A block masked from the mesh is absent from the BLAS: a door would drop out of ray-traced shadow/reflection for its 0.3 s, and permanently animated lanterns would never exist in the RT world. Options: (a) accept for one-shots (brief, dynamic RT objects are already entities); (b) for permanent items keep the static quads in the arena but flagged "raster-hidden / RT-visible" (needs a per-quad flag or a second index range) so RT sees an un-swung lantern and the raster layer shows the swinging one; (c) feed the animated copy to RT-5's block-entity capture as a transient BLAS instance. This needs a design decision against `RtEntityBudget` and RT-5; it is why FWA-7 is an [O] card and the first drop (FWA-1..4) is raster-only with RT showing the settled state. Not improvised here: flagged as an open question for the owner (below).

### 4.6 Performance estimate (design target, UNVERIFIED until measured)
| feature class | idle CPU/frame | active CPU | GPU | extra remesh |
|---|---|---|---|---|
| one-shot (1-13) | 0 | few us per active animation | negligible | 2 sections per interaction |
| BER hooks (14,15,18,17b) | 0 added | one float per drawn BER | none | none |
| permanent (16-21) | 0 (build list on section change) | 0 | one instanced draw per visible section with instances; vertex-shader work only | 1 when a lantern/chain is placed or removed |
FWA reference point: same scene, 71.7% of the frame at 18 fps with 256-block permanent radius. Acceptance: the trial-chamber scene (hundreds of lanterns/chains) within 3% of the same scene with animations off.

## 5. Pack and mod collisions (static)

- Iroh mixins on FWA targets: none (above). VulkanMod/Iroh `BlockRenderer.renderBlock(BlockState, BlockPos, Vector3f)` is the same method FWA's own vulkanmod mixin targets, so a stock FWA jar COULD half-work if the mod id check passed; we deliberately do not depend on that.
- Pack mods to check in FWA-8 (not yet scanned, UNVERIFIED): `enhancedblockentities` (chests/bells/signs baked into the mesh), `continuity`/`polaris`/`terrain_slabs` (FRAPI mesh transforms: the mask must run before them, i.e. at block selection in `BuildTask`), `lootr` (container renders), `dramaticdoors`/Every Compat (door classes: classify by `DoorBlock` subclass first, name second), `lambdynlights`, `moreculling`/`cull-fewer-leaves` (LeafCulling), any pack mod with `ClientLevel.sendBlockUpdated` or `LevelChunk.replaceWithPacketData` mixins. Run `python3 -I ~/Projects/iroh/tools/injector_scan.py` and `tools/overwrite_scan.py` after FWA-1/5 (Iroh adds mixins on `ClientLevel`, `LevelChunk` and four renderers).
- No other mod in the pack calls the FWA API (to confirm in FWA-8: grep of 369 jars for `fr/madu59/fwa`).

## 6. Settings (Iroh options screen, group "Animations", new tab)

| id | type | default | notes |
|---|---|---|---|
| animEnabled | bool | true | master |
| animDistance | int blocks 8..128 | 32 | one-shot radius (owner pack value) |
| animPermanentDistance | int blocks 8..128 | 64 | permanent layer radius (owner pack value; FWA default 256 is the trap) |
| animSpeed | int % 50..200 | 100 | global multiplier |
| animRedstone | bool | true | animate redstone-triggered doors/gates |
| animDoors, animTrapdoors, animFenceGates, animLevers, animButtons, animRepeaters | bool | true | one-shot toggles |
| animCauldron, animComposter, animDripleaf, animRedstoneDust, animBookshelf, animCampfire, animVault | bool | true | |
| animChest, animShulker, animJukebox, animLectern, animBell, animEndFrame | bool | true | |
| animLantern, animChain | bool | true | owner decision 2026-11-25: default ON (the GL pack had both off in fwa.json; the FWA-6 instanced layer makes them cheap); NOT imported from fwa.json |
| animSwingIntensity, animSwingWeather | int %, bool | 100, true | rain/wind coupling (Tempest weather read is a later option) |
| animEasing | choice DEFAULT/LINEAR/BOUNCE | DEFAULT | one global choice, not per feature |
Migration: `PackMigration` imports `config/fwa.json` values once (the two distances only) when `iroh.json` has no anim keys. FWA-3 (owner 2026-11-25): `lantern_state` / `chain_state` are not imported, so the pack's `false` values do not turn swinging off.

## 7. Cards

Model [S] Sonnet, [O] Opus. Offline harness first, game last. Each card ends with `./build.sh` and its named gradle test; Proctor only in FWA-9.

| card | model | scope | files | acceptance |
|---|---|---|---|---|
| **FWA-1** core + settings | S | `AnimKind` registry + blacklist + `AnimDecider` (old/new state to plan), `ClientLevel.sendBlockUpdated` and chunk-scan hooks, `AnimSectionMask` + `BuildTask` skip, `Category.ANIMATIONS` with all rows + lang + fwa.json migration, coexistence guard for mod `fwa`. No drawing yet. | new `dev/elemore/iroh/anim/*`, `config/IrohOptions.java`, option screen glue (`Options.java`), `iroh-compat.mixins.json` (new mixin file `iroh-anim.mixins.json`), `PackMigration` | `animCoreTest` (decider table: every kind, every old/new pair incl. placing an already-open door = no anim, blacklist, mask lookup per section), `injector_scan.py` clean, optionsLayout tests unchanged, LOD never reads the mask |
| **FWA-2** one-shot kinematics | S | `AnimPose` + `Curves` (copy with NOTICE or rewrite), door / trapdoor / fence gate / lever / button / repeater pivot and angle maths, reverse-mid-animation continuity, `ModelSplit` for gate and lever (slice quads by position) | `anim/pose/*`, `anim/Curves.java`, `NOTICE`, `licenses/FWA-MIT.txt` if copied | `animPoseTest`: end pose equals static pose to 1e-5, monotone, reverse continuity, hinge sides L/R and four facings golden values |
| **FWA-3** transient overlay renderer | O | `AnimBatch` writing transformed quads through Iroh's entity/moving-block path (cutout, translucent), light/shade, shadow pass, mesh remesh begin/end with `ChunkDeferPolicy` exemption, shader-pack mode block id, no double draw, no popping at start/end (draw overlay one frame before the mask lands, drop it one frame after the remesh) | `anim/render/*`, `BuildTask`/`WorldRenderer` hooks, frame executor seam | `animReplayTest` (lavapipe, vkval on): recorded frame with an open door vs overlay at progress 1.0, pixel parity; zero validation errors; remesh counter shows 2 per interaction; allocation test: steady state allocates 0 per frame |
| **FWA-4** state animations | S | cauldron / composter level, dripleaf tilt, redstone dust colour, chiseled bookshelf, campfire, vault, end portal frame, jukebox disc as `AnimPlan` kinds on the FWA-3 renderer | `anim/kinds/*` | `animKindsTest` (decider + pose per kind), `animReplayTest` extended<br>Done in card/FWA-4: kinds as `KindPlan` parts (fRef / visibility / SCALE-TINT-RIGID), cauldron across blocks, repeater torch added; vault and jukebox stay static; details in knowledge/anim.md. |
| **FWA-5** BER hooks | S | chest easing, shulker bob, bell sway, lectern book via four small mixins; `enhancedblockentities` detection (skip + log) | `mixin/anim/*`, `iroh-anim.mixins.json` | `animBerHookTest` (pure easing/openness functions), `injector_scan.py` + `overwrite_scan.py` zero new hits against the 369 pack jars |
| **FWA-6** permanent layer (lanterns, chains) | O | instanced pendulum layer: model VBO, per-section instance lists, vertex shader, chain/lantern grouping, visibility from the section graph + radius, shadow pass, light updates, shader-pack mode | `anim/inst/*`, shader sources `*.vert`, `WorldRenderer` | `animInstTest` (grouping rules, instance list lifecycle on place/break/chunk unload), `animInstReplay` lavapipe + vkval: idle frame cost 0 CPU allocations, draw count = visible sections only |
| **FWA-7** RT and animated blocks | O | resolve 4.5: RT sees animated blocks (flagged raster-hidden quads or transient BLAS), per `RtEntityBudget`; first needs the owner's answer to the question below | `rt/game/*`, mesher flag | `rtEntities` + `rtWorldReplay` green; door shadow in RT replay matches settled state at animation end |
| **FWA-8** pack compat sweep | S | scan 369 jars for mixins on the new targets and for `fr/madu59/fwa` references, enhancedblockentities / continuity / polaris / terrain_slabs / dramaticdoors / Every Compat behaviour by bytecode, default blacklist, door/lantern class-based classification for modded blocks, knowledge `pack-compat.md` rows | `anim/AnimKind` data, `tools/` scan output, knowledge | scan report in the card; blacklist test |
| **FWA-9** Proctor ladder | P (Sonnet) | one guarded game under SYSTEM SAFETY: door open/close frame sequence, lantern idle (swing on), chest/lectern, Navidson shaders on, RT on, trial-chamber perf capture vs animations off, validation count | none | Proctor lines per scenario, perf within 3%, 0 validation errors, no double draw, no missing blocks after animation end |

Order: FWA-1, FWA-2 (parallel), FWA-3, FWA-4/FWA-5 (parallel), FWA-6, FWA-8 (can run after FWA-1), FWA-7 (needs owner answer), FWA-9 last. Cut line for a first useful release: FWA-1..FWA-5 + FWA-9 (doors, gates, levers, cauldrons, chests... with lanterns/chains still off by default, matching the owner's pack).

## 8. Open questions

1. (Owner, FWA-7) RT: is it acceptable for animated blocks to be absent from ray-traced shadow/reflection while animating (one-shots, about 0.3 s), and for swinging lanterns to be traced static? Default plan: yes for one-shots, static-in-BLAS for permanent.
2. (Owner) Default state of lantern and chain swinging: plan keeps both OFF (matches the pack's current fwa.json and the trial-chamber profile). Confirm.
3. (Opus, FWA-3) Do animations need to be present for ReplayMod/Flashback-type tools? FWA has a `FlashbackCompat`; not planned.
4. (FWA-1) `ClientLevel.sendBlockUpdated` vs Iroh's own chunk-update path: choose the one that also fires for server-sent multi-block updates (verify in the decider test with a fake packet sequence).

## 9. Facts to carry (also in knowledge/pack-compat.md)
- FWA 1.21.1 branch exists (1.3.10, Mojang names), client-only, MIT, no vendored assets worth taking.
- Stock FWA under Iroh would double draw (its vulkanmod gate checks mod id `vulkanmod`; its chunk hide mixin targets `RenderChunkRegion`, not Iroh's `RenderRegion`).
- FWA permanent animations are the cost (71.7% frame time in a trial chamber at the 256-block default); the pack config uses 32/64 with lantern/chain off.
