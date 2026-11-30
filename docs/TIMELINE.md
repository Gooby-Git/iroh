# Iroh timeline estimate (made 2026-11-23, orchestrator)

Basis: pace measured 2026-11-22/23 with the current workflow (3-4 agents, Gemini research on Google quota, one guarded game at a time, orchestrator acks guard halts). Observed: about 12-15 cards per working day; one in-game ladder pass takes 45-60 min and usually finds 1-2 bugs, so a gate takes 2-4 passes. Assumes agents run most of the day and the Claude weekly limit is not hit (a hit adds the days until reset). Re-estimate after each phase gate; record slips here.

| # | Section | State 2026-11-23 | Estimate (done by) | Confidence |
|---|---|---|---|---|
| A | int-2b gate I-0 passes, merge to main, install in Vulkan instance | v10 in build; ladder steps 1-4 green on v7 | Nov 24-25 | high |
| B | Phase 1 ladder rest (I-1 shutdown, I-2 in-session, I-4/I-5 render scale + FSR 3.1, I-6/I-7) | cards exist, not run | Nov 26-29 | medium |
| C | Load speed + C2ME decision + profiles (L-6 install, L-T A/B, R-PROF, R-SITES if gated in) | L-2..L-6 built, L-6 measured, R-PROF running | Nov 26-30 (in parallel with B) | medium |
| D | Java 25 switch (A/B 27 vs 25, compact headers, AOT cache; Vulkan instance then main pack) | JDK 25 installed, elemore-core built on 25 | Nov 26-29 (game slot shared with B) | high |
| E | Phase 2 core performance (back-ports, Vulkan 1.3 paths, threading/memory) | partly done in rc-series | Dec 1-8 | medium |
| F | Phase 3 Iris shader packs, Navidson first (int-3b: I-8 Vista, I-9 Navidson, pack zoo) | built offline (P3-1..P3-11), fixes ported | Dec 5-15 | medium |
| G | Phase 4 upscaling on AMD (FSR 3.1 native, FSR 4 Windows-only path, UI, fetcher) | FSR 3.1 native built in int-4c | Dec 10-20 | medium |
| G2 | DLSS (Phase 4, NVIDIA) | code path planned/partly built | blocked until an NVIDIA GPU can test it | low |
| H | Phase 5 ray tracing core (AS, dynamic geometry, materials, path tracer, hybrid preset) | RT adapter (structures) + harnesses in int-4c | Jan 5-25 | low |
| I | Phase 6 denoising + radiance cache | P6-6 parked, not green | Jan 20 - Feb 10 | low |
| J | Phase 7 the Iroh look (Navidson in RT) | not started | Feb 5-20 | low |
| K | Phase 8 frame generation + latency | not started (FI descriptor bug RQ-V0-a open) | Feb 15-28 | low |
| L | Phase 9 Vista on Iroh api | api 4.1 in int-3b; overlaps F | Dec 10-20 (with F) | medium |
| M | Phase 10 release (full regression, packaging) | - | early-mid March 2027 | low |

Biggest risks: RT path tracer + denoiser quality on RDNA4 (H/I); intermittent native heap corruption (run 7, culprit unknown) resurfacing; DLSS untestable on the owner's AMD GPU; weekly Claude limits during heavy Opus phases (H/I).

## Re-estimate 2026-11-24 (evening, orchestrator)

Pace observed 2026-11-24: about 15 cards merged in one day (US-REV, R1-REV, J-25d x3, W-1, P-GLOW4C, 3B-REG, R-OOMHOOK, P2-4, P2-6, P2-10, P2-11, P2-12, P2-13, R-P213BC), helped by offline-only gating between batched in-game runs. Bottlenecks now: in-game/perf runs (need an idle machine; owner gaming pauses), Antigravity quota out until ~Nov 30, Claude weekly use ~60%.
Scope changes: DLSS and FSR 4 parked/removed (saves G2 + the FSR 4 path); FSR 3.1 quality plan (18 cards incl. the owner's option list) added; Vista rewrite INTO Iroh (new, large); elemore-core licence conversion (pack side, ~2 days); GitHub backups done.

| # | Section | Was (Nov 23) | Now | Confidence |
|---|---|---|---|---|
| A | int-2b gate, main, install | Nov 24-25 | DONE Nov 24 (v16o installed, release on GitHub) | - |
| B | Phase 1 rest | Nov 26-29 | Nov 25-27 (ladders green on 2b/3b/4c; leftovers ride batch 4) | high |
| C | Load speed + C2ME + profiles | Nov 26-30 | Nov 26-30 (unchanged, parallel) | medium |
| D | Java 25 switch | Nov 26-29 | mostly DONE (Java 25 bytecode on all branches; 27-vs-25 A/B left) | high |
| E | Phase 2 core performance | Dec 1-8 | Nov 25 - Dec 5 (7 of 15 cards built offline; in-game A/B + P2-7a/b/c GPU-driven terrain left) | medium |
| F | Phase 3 shader packs | Dec 5-15 | Nov 28 - Dec 10 (3b ladder green, i9 crash fixed; Navidson perf re-measure owed) | medium |
| G | Phase 4 upscaling (FSR 3.1 quality + options, no DLSS/FSR 4) | Dec 10-20 | Nov 27 - Dec 15 (3.1.6 upgrade is small; quality cards Q1-Q17) | medium |
| G2 | DLSS | blocked | DROPPED (owner) | - |
| L' | Vista rewritten into Iroh (own settings tab, Rust kept) | (was L: Dec 10-20, api only) | Dec 1 - Jan 5 (design first; big) | low |
| H | Phase 5 RT core | Jan 5-25 | Dec 15 - Jan 15 (R1-HANG + review fixes, rt-safe PASS in game) | low |
| I | Phase 6 denoise + radiance cache | Jan 20 - Feb 10 | Jan 10 - Feb 1 | low |
| J | Phase 7 Iroh look | Feb 5-20 | Jan 25 - Feb 10 | low |
| K | Phase 8 frame gen + latency | Feb 15-28 | Jan 15 - Feb 5 (FSR FG core already built in 4c; upgrade to 3.1.6) | low |
| M | Phase 10 release | early-mid March 2027 | mid-late February 2027 | low |

Faster still, by phasing the release: "Iroh 1.0" = Sodium + Iris replacement that beats both, FSR 3.1 with the full option set, Vista built in, Linux + Windows (H/I/J/K deferred to 2.0): about early-mid January 2027 (medium-low). Ray tracing / path tracing ships as 2.0 around February.

## Re-estimate 2026-11-25 (evening, orchestrator)

Owner rule since Nov 24: ray tracing ships in the full release (no RT-less 1.0), so the target is the full release.
Offline building is ahead of plan; the in-game batch is now the bottleneck (many items built and gated offline, unverified in game).

| # | Section | Was (Nov 24) | Now | Confidence |
|---|---|---|---|---|
| B | Phase 1 rest | Nov 25-27 | Nov 26-28 (needs the in-game batch) | medium |
| E | Phase 2 core perf | Nov 25 - Dec 5 | Nov 26 - Dec 3 (P2-4/6/7abc/10-13 built + merged on all lines; in-game A/B left) | medium |
| F | Phase 3 shader packs | Nov 28 - Dec 10 | Nov 28 - Dec 8 (4 zoo packs load offline; in-game apply + UI-PACKS rest) | medium |
| G | FSR 3.1 quality | Nov 27 - Dec 15 | Nov 27 - Dec 12 (Q1-Q7 done, Q7b running, ~10 cards left) | medium |
| L' | Vista in Iroh | Dec 1 - Jan 5 | Nov 28 - Dec 15 (VL-0..VL-11 + R-VL5a built offline; VL-12 in game, VL-13/14/15 left) | medium |
| N | FancyWorldAnimations port (new, owner Nov 25) | - | Nov 26 - Dec 10 (FWA-1..9) | medium |
| H | RT core | Dec 15 - Jan 15 | Dec 10 - Jan 10 | low |
| I/J/K | denoise, Iroh look (+ARTShade accents), frame gen | Jan 10 - Feb 10 | Jan 5 - Feb 5 | low |
| M | Full release (RT included) | mid-late Feb 2027 | mid February 2027 | low |

## Added 2026-11-30 (owner)

- POLARIS-INT: Polaris (chamfer + surface slope) built into Iroh as an option, before the full release and before the parchment UI pass. See DECISIONS "Polaris integrated into Iroh as an option". Size estimate M (mesher work + lighting + LOD match + tests); not scheduled yet.
