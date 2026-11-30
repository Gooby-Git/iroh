# Parchment UI: orchestrator notes on the owner's spec (2026-11-30)

Spec: parchment_video_settings_ui_technical_design_document.md (this folder, Gemini-written). Look: mockup-video-tab.jpeg.
Owner: "when the mod is ready for release I want to have the UI redesigned to look like this with the MD file attached
used as a guide to follow along with the photo." Supersedes the earlier spec in ~/Pictures/Iroh-UI (kept for ideas).
When: LAST, after full RT and every feature, before release.

Corrections to apply when the card runs (the spec guessed at Iroh from a jar name):
1. "nonrt build" gating: there is no RT-less build; rc-nonrt3 was a test-jar name. Gate RT only on device caps
   (VK_KHR_ray_tracing_pipeline / ray_query / AS), greyed with a reason, as the tier row does today.
2. Raytracing ON/OFF pill: Iroh has seven render tiers (Off, GLSL, No-RT, Low, Medium, High, Crazy). Keep the pill look
   for real booleans; the Video tab needs the tier as a segmented strip (or pill + tier strip). Decide with the owner's
   mockup look, not by dropping tiers.
3. FSR 3.1 strip: use Iroh's real modes (incl. Native AA). Under GLSL packs the row reads "Basic upscaling (shader
   packs)" with packRenderScale; FSR only on native shaders (owner rule). No FSR4/DLSS/XeSS entries (GPL build).
4. LOD Distance 32m-512m in the mockup is placeholder: use lod.distance's real range (blocks, up to 12288+).
5. Tabs: the 7 tabs drop pages we have (Iroh/RT settings, Distant Terrain detail, Animations, About). Map: RT and tier
   detail -> Shaders or Video; Distant Terrain -> LODs; Animations (FWA) -> Quality; About (GPL licence, NOTICE,
   attributions: legally required to stay reachable) -> footer link or Advanced.
6. Perf options from PERF-OPTS (present mode, caches, pre-compile, memory pool, VRAM, GPU) keep their ids; only move pages.
7. Blur: MC 1.21.1 already blurs in Screen.render -> renderBackground; never blur again (FIX-MENUBLUR double-blur trap).
8. Font: any bundled TTF must be GPL-compatible (e.g. OFL) with NOTICE row; keep default-font fallback for CJK.
9. Staged Apply with ReloadImpact mask: matches our "requires restart"/live split; keep tooltipLayoutTest-style
   tests for every tab at GUI scale 1-4 and 1280x720 / 1920x1080 / 3440x1440.
10. Shader pack list: reuse ShaderPackScreen/PackOptionsScreen logic inside the Shaders tab, restyled.
