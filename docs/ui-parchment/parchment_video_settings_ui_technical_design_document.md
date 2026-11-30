# Technical Design Document: Parchment Video Settings UI for Iroh (VulkanMod Fork)

This document specifies the architecture, visual design system, widget implementations, Vulkan rendering integration, and configuration lifecycle required to replace or extend VulkanMod's default `VOptionScreen` with the parchment-folio settings interface.

> **Codebase Alignment Note:** Analysis of `iroh-rc-nonrt3.jar` confirms a Fabric-based VulkanMod fork bundling Fabric Resource Loader / Renderer APIs and `lwjgl-shaderc 3.3.3` for runtime GLSL-to-SPIR-V compilation, alongside a `nonrt3` build classifier indicating ray-tracing capability gating. Because compiled `.class` bytecode inside the JAR was not decompiled, class and package references below follow standard VulkanMod conventions (`net.vulkanmod.config.*`, `net.vulkanmod.vulkan.*`). Substitute your fork's refactored root package (e.g., `net.iroh.*`) where applicable.

---

## 1. Visual System & Layout Specification

The UI replaces VulkanMod's flat translucent dark panels with a skeuomorphic layered-parchment folio floating over a blurred live world backdrop.

### Color & Material Tokens

| Token | Hex / RGBA | Usage |
| :--- | :--- | :--- |
| `INK_PRIMARY` | `#231E1B` | Primary labels, active slider track, active tab text, pill toggle track, Apply button fill |
| `INK_SECONDARY` | `#5C5147` | Min/max slider bounds, inactive track segments, subtle rule dividers (`rgba(35, 30, 27, 0.25)`) |
| `PARCHMENT_BASE` | `#EDE0C8` | Primary sheet surface highlight / Apply button text |
| `PARCHMENT_EDGE` | `#D7C3A1` | Aged paper vignette and stacked underlay pages |
| `TAB_VIDEO` | `#8F9CB2` | Active/inactive "Video" folder tab |
| `TAB_QUALITY` | `#8EA675` | "Quality" folder tab |
| `TAB_PERFORMANCE` | `#D6985C` | "Performance" folder tab |
| `TAB_SHADERS` | `#9B7AA3` | "Shaders" folder tab |
| `TAB_LODS` | `#B75C5B` | "LODs" folder tab |
| `TAB_TELEMETRY` | `#6DA4AE` | "Telemetry" folder tab |
| `TAB_ADVANCED` | `#A48875` | "Advanced" folder tab |

### Responsive Geometry & Scaling

To remain legible across Minecraft GUI scales (`1x`–`4x`) and aspect ratios (`16:9`, `21:9`, `4:3`), compute layout bounds dynamically in `Screen#init()`:

* **Folio Container:** Width clamped to `min(width - 48, 560)` logical GUI pixels; height clamped to `min(height - 56, 310)` logical GUI pixels, centered on screen.
* **Tab Strip:** Positioned flush along the top edge (`folioY - tabHeight + overlap`), with `tabHeight = 24px` and `overlap = 4px` so the active tab visually merges into the top parchment edge while inactive tabs tuck behind it with a drop-shadow seam.
* **Content Viewport:** Internal padding `24px` horizontal, `20px` top, `44px` bottom (reserving space for the pinned footer action bar). If a tab contains more than 5–6 rows, wrap the rows inside a clipped vertical scroll container (`scissor` test) with a minimalist ink scrollbar along the right margin.
* **Row Cadence:** Standard row height `40px`–`44px`, separated by `1px` horizontal sepia dividers inset `24px` from left and right edges.

### Typography

The design uses a rounded, clean monoline sans-serif style rather than Minecraft's blocky default bitmap font. Two integration paths are viable:

1. **Custom Resource-Pack TrueType Font (Recommended):** Bundle a `.ttf` font under `assets/<modid>/font/ui_parchment.json` (using Minecraft's native `truetype` font provider) and render via `Component.withStyle(s -> s.withFont(PARCHMENT_FONT_ID))`. This requires zero custom Vulkan glyph-atlas code and scales cleanly with HiDPI/GUI scale.
2. **Default Font Fallback:** Expose a toggle in `Advanced` to fall back to Minecraft's active resource-pack font for non-Latin CJK/Cyrillic glyph coverage.

---

## 2. Navigation & Tab Architecture

Extend VulkanMod's `OptionPage` registry into a 7-tab top-navigation model:

| Tab Index | Tab Title | Config Domain & Typical Controls |
| :---: | :--- | :--- |
| 0 | **Video** | Render Distance, FSR 3.1 upscaling preset, Raytracing master switch, GLSL Shaders toggle/profile, LOD Distance |
| 1 | **Quality** | Graphics mode, Clouds, Biome Blend, Entity Shadows, Mipmap Levels, Anisotropic Filtering |
| 2 | **Performance** | Chunk Builder Threads, Frame Queue Size, Indirect Draw, Entity/Block Culling, VSync & FPS Cap |
| 3 | **Shaders** | GLSL shader pack list, `shaderc` optimization level, SPIR-V disk cache toggle, live reload button |
| 4 | **LODs** | LOD detail bias, mesh simplification quality, update budget per frame, fog blend distance |
| 5 | **Telemetry** | Frame-time graph overlay, VRAM/Staging buffer usage HUD, GPU device info, Vulkan validation stats |
| 6 | **Advanced** | Device selection (multi-GPU), Swapchain present mode (`FIFO`/`MAILBOX`/`IMMEDIATE`), Memory allocator tuning, UI Font override |

### Tab Widget Behavior (`ParchmentTabBar`)

* **Rendering Order:** Render all inactive tabs first (with a bottom-edge shadow gradient where they meet the folio), then render the parchment folio body, then render the active tab on top with its bottom border omitted and a subtle parchment-tint fade at the seam so it reads as a continuous tabbed card.
* **Overflow Handling:** On narrow screens (`folioWidth < 420px`), compact tab horizontal padding and support mouse-wheel horizontal scrolling or `<` / `>` chevrons.
* **Keyboard Navigation:** Support `Tab` / `Shift+Tab` for widget focus and `Ctrl+Tab` / `Ctrl+Shift+Tab` (or `[` / `]`) to switch tabs without losing staged changes on other tabs.

---

## 3. Custom Widget Library Specification

Build a themed widget hierarchy extending VulkanMod's base `OptionWidget` (or a new `ParchmentWidget` base class implementing `GuiEventListener` and `Renderable`) to match each control in the Video tab.

### 3.1 Dual-Readout Slider (`ParchmentSliderWidget`)

Used for **Render Distance** (`2`–`32 Chunks`, displaying normalized `%` above the thumb and formatted unit on the right) and **LOD Distance** (`32m`–`512m`, displaying current value above the thumb and min/max bounds below).

* **Layout Variants:**
  * `FULL_WIDTH` (Render Distance): Label top-left, percentage/value centered over the track or aligned to the thumb X-coordinate, formatted value top-right; full-width `2px` track below with `min`/`max` labels underneath the endpoints.
  * `INLINE_RIGHT` (LOD Distance): Label vertically centered on the left (~28% width); track and metric labels occupy the right ~72%.
* **Visuals:** Active left track segment in `INK_PRIMARY` (`2px` height), inactive right segment in `INK_SECONDARY` (`1.5px` height), vertical rounded capsule thumb (`6px x 14px`, `INK_PRIMARY`).
* **Interaction:** Click-to-jump, click-and-drag, mouse-wheel fine stepping when hovered, and Left/Right arrow keys when focused. Clamp thumb label X so it never collides with min/max labels.

### 3.2 Segmented Option Selector (`ParchmentSegmentedWidget`)

Used for **FSR 3.1** (`Disabled`, `Performance`, `Balanced`, `Quality`, `Ultra Quality`).

* **Backing Option:** Binds to `CyclingOption<FsrQualityMode>` (enum).
* **Layout:** Single horizontal strip partitioned equally (or proportionally by text width + padding) with `1px` vertical hairline dividers and an outer `1px` rounded border (`radius = 2px`).
* **Active State:** The selected segment draws a `2px` `INK_PRIMARY` inner/outer highlight border, slightly warmer/brighter parchment tint, and prepends a `✓` glyph before the option label.
* **Hover State:** Subtle translucent ink wash (`rgba(35, 30, 27, 0.08)`) over hovered unselected segments.

### 3.3 Labeled Pill Toggle (`ParchmentSwitchWidget`)

Used for **Raytracing** (`ON` / `OFF`).

* **Backing Option:** Binds to `SwitchOption`.
* **Visuals:** Flanking `ON` (left) and `OFF` (right) text labels with a `34px x 16px` dark pill track (`INK_PRIMARY`) and an animated `12px x 12px` rounded-square parchment knob (`PARCHMENT_BASE`) that interpolates smoothly (`120ms` ease-out) toward the active label.
* **State Polarity Clarity:** Align the knob position directly with the active label (`ON` = knob left + `ON` bolded in `INK_PRIMARY`, `OFF` muted; `OFF` = knob right + `OFF` bolded, `ON` muted) so users can read state unambiguously at a glance.
* **`nonrt` Build Feature Gating:** Because the target JAR is `iroh-rc-nonrt3.jar`, query runtime Vulkan device extensions (`VK_KHR_ray_tracing_pipeline` / `VK_KHR_ray_query`) and a build-time capability flag (e.g., `IrohBuildInfo.RAYTRACING_ENABLED`). If unsupported or compiled out in a `nonrt` build, lock the toggle to `OFF`, render at `45%` opacity, and display a parchment-styled tooltip explaining why Raytracing is unavailable in this build or GPU.

### 3.4 Checkmark Dropdown (`ParchmentDropdownWidget`)

Used for **GLSL Shaders** (`[✓] Enabled ▾`).

* **Backing Option:** Binds to a custom `ShaderPipelineOption` (or `CyclingOption<ShaderMode>` with values such as `Disabled`, `Enabled`, or quick-select shader presets).
* **Closed State:** Bordered box (`1px` `INK_PRIMARY`) containing a left-aligned checkbox icon (`✓` when active), current mode text, and right-aligned downward triangle caret (`▾`).
* **Expanded Overlay:** Renders in a **deferred top-layer pass** (after all rows and the footer button, outside the scroll scissor rect) as a floating parchment card with drop shadow so the popup menu is never clipped by adjacent rows or the bottom folio edge. Clicking outside or pressing `Esc` dismisses the overlay.

### 3.5 Primary Action Button (`ParchmentActionButton`)

Used for **Apply** in the bottom-right corner.

* **Visuals:** `116px x 26px` rounded rectangle (`radius = 3px`), `INK_PRIMARY` fill, `1px` outer hairline offset by `1.5px` (creating the double-framed stamp look), `PARCHMENT_BASE` text.
* **Dirty State Feedback:**
  * **Clean (no pending changes):** Muted opacity (`55%`), non-interactive cursor.
  * **Dirty (pending changes):** Full `100%` opacity with subtle warm hover lift.
  * **Warning State (requires swapchain/shader rebuild):** Optional subtle asterisk or tooltip listing which subsystems will reload upon clicking Apply.

---

## 4. VulkanMod Rendering Pipeline Integration

VulkanMod intercepts Minecraft's GUI draw calls and routes them through its own `GuiRenderer` and `VRenderSystem` command-buffer submission pipeline. Designing the parchment UI with VulkanMod's batching model in mind avoids unnecessary pipeline switches and frame drops while the menu is open.

### 4.1 Texture Atlas & 9-Slice Rendering

Avoid generating dozens of separate `VulkanImage` textures per widget. Pack all UI chrome into a **single sprite sheet** (`assets/<modid>/textures/gui/parchment_ui_atlas.png`, e.g., `1024x1024` RGBA8):

* **Parchment Folio Sheet:** Use a **9-slice (nine-patch)** texture (`corner = 32px`) for the outer torn/stacked parchment edges, paired with a seamlessly tileable (or UV-stretched) crinkled-paper center quad. This preserves crisp torn edges at every window aspect ratio without distorting corners.
* **Tab Silhouettes:** Store one grayscale/white rounded folder-tab 9-slice sprite in the atlas and multiply it by per-tab vertex color (`TAB_VIDEO`, `TAB_QUALITY`, etc.) in the vertex buffer. This renders all 7 tabs in a **single textured draw batch** without binding 7 separate textures.
* **Icons & Chrome:** Pack the checkmark (`✓`), dropdown caret (`▾`), checkbox outline, pill switch mask, and subtle divider noise into the same atlas.

### 4.2 Background Blur Pass

The design features a smooth Gaussian-blurred world background behind the parchment folio.

* **Minecraft 1.20.5+ Native Integration:** If your VulkanMod fork targets MC 1.20.5+, hook into `Screen#renderBackground` / `GameRenderer#processBlurEffect` so VulkanMod's existing post-processing blur pipeline executes automatically before the folio draws.
* **Custom Vulkan Blur (for older MC targets or stronger bokeh blur):** Implement a lightweight 2-pass separable Kawase blur (quarter-res offscreen `VulkanImage` ping-pong targets, compiled from GLSL to SPIR-V using your already-bundled `lwjgl-shaderc`) executed once per frame when `minecraft.screen instanceof ParchmentOptionScreen`. Gate blur behind a fallback dark vignette if VRAM is constrained or when opened from the Title Screen.

### 4.3 Render Pass Ordering (`ParchmentOptionScreen#render`)

Submit draw calls in strict back-to-front order to minimize Vulkan pipeline/descriptor rebinds:

1. **Pass 1 — World Backdrop:** Blurred scene (or darkened panorama on title screen) + subtle warm radial vignette.
2. **Pass 2 — Inactive Tabs & Folio Drop Shadow:** Drawn from `parchment_ui_atlas.png` (single texture bind).
3. **Pass 3 — Parchment Folio Body + Active Tab:** Drawn from `parchment_ui_atlas.png`, seamlessly merging the active tab into the sheet.
4. **Pass 4 — Scissored Content Rows:** Enable Vulkan dynamic scissor (`VRenderSystem.enableScissor(...)`) for the inner content region; draw dividers, slider tracks, segmented borders, switches, and closed dropdown boxes, followed by text labels. Disable scissor.
5. **Pass 5 — Footer Bar:** Draw the `Apply` button (and optional `Reset` / `Cancel` secondary link).
6. **Pass 6 — Deferred Overlays:** Draw any open dropdown menu (`GLSL Shaders` popup) and hover tooltips last so they render cleanly above all other elements.

---

## 5. Configuration Binding, Staging & Apply Lifecycle

VulkanMod's configuration system uses `Option<T>` objects backed by `Config` fields (`Options.java`) that accumulate pending values until `apply()` is invoked.

### Staged Transaction Model

1. **Editing:** Interacting with any widget calls `option.setNewValue(val)` without immediately mutating live Vulkan state. `ParchmentOptionScreen` marks `hasPendingChanges = true` and enables the `Apply` button.
2. **Change Categorization:** Tag each `Option<T>` with a `ReloadImpact` bitmask:
   * `NONE` — Applied live via uniform/config field update (e.g., telemetry overlay toggle, LOD distance uniform).
   * `CHUNK_REBUILD` — Triggers `WorldRenderer#rebuildAll()` (e.g., Render Distance, LOD Distance if geometry cache must resize).
   * `SHADER_RECOMPILE` — Invokes your `shaderc` GLSL-to-SPIR-V pipeline compiler and recreates affected `GraphicsPipeline` objects (e.g., toggling `GLSL Shaders` or changing FSR/shader defines).
   * `SWAPCHAIN_RECREATE` — Calls `Renderer.scheduleSwapChainUpdate()` (e.g., FSR 3.1 render-scale target reallocation, VSync/present mode, Raytracing pipeline toggle).
3. **Applying:** Clicking **Apply** executes:

```java
public void applyChanges() {
    int impactMask = 0;
    for (Option<?> option : getAllModifiedOptions()) {
        option.apply();
        impactMask |= option.getReloadImpact();
    }
    Config.write(); // Persist JSON config to disk

    if ((impactMask & SWAPCHAIN_RECREATE) != 0) {
        Renderer.scheduleSwapChainUpdate();
    }
    if ((impactMask & SHADER_RECOMPILE) != 0) {
        ShaderPipelineManager.reloadAsync(); // Uses bundled shaderc
    }
    if ((impactMask & CHUNK_REBUILD) != 0) {
        WorldRenderer.getInstance().setNeedsUpdate();
    }
    this.hasPendingChanges = false;
}
```

4. **Unsaved Changes Guard:** If the user presses `Esc` with `hasPendingChanges == true`, either revert staged values automatically (matching standard VulkanMod behavior) or show a compact parchment confirmation strip (`Discard` / `Apply`).

---

## 6. Asset Pipeline & Directory Structure

Organize new source files and resource assets cleanly so they do not conflict with upstream VulkanMod merges:

```text
src/main/
├── java/net/<modid>/config/gui/parchment/
│   ├── ParchmentOptionScreen.java      // Main Screen subclass & layout controller
│   ├── ParchmentTheme.java             // Color tokens, metrics, 9-slice UV rects
│   ├── ParchmentTabBar.java            // 7-tab folder header + seamless active join
│   ├── ParchmentScrollPanel.java       // Scissored vertical row container
│   ├── DeferredOverlayLayer.java       // Dropdown popups & tooltips
│   └── widget/
│       ├── ParchmentSliderWidget.java      // Dual-readout & inline-right sliders
│       ├── ParchmentSegmentedWidget.java   // FSR 3.1 multi-option strip
│       ├── ParchmentSwitchWidget.java      // ON/OFF pill toggle + capability lock
│       ├── ParchmentDropdownWidget.java    // Checkmark combo box
│       └── ParchmentActionButton.java      // Double-framed Apply button
└── resources/assets/<modid>/
    ├── font/
    │   └── parchment_ui.json               // TTF font definition (optional)
    ├── lang/
    │   └── en_us.json                      // Keys: iroh.options.tab.*, iroh.options.fsr.*, etc.
    └── textures/gui/
        └── parchment_ui_atlas.png          // 9-slice parchment, tabs, icons, switches
```

### Mixin Entry Point

Hook into the exact mixin VulkanMod already uses to intercept Vanilla's `VideoSettingsScreen` (typically `OptionsScreenMixin`), routing the "Video Settings..." button to `new ParchmentOptionScreen(this)` instead of `new VOptionScreen(this)`. Retain a hidden config flag (`"useLegacyUi": false`) so developers can toggle back to the original screen during debugging.

---

## 7. Phased Implementation Plan & Verification Checklist

1. **Phase 1 — Screen Shell & Atlas (1–2 days):** Author `parchment_ui_atlas.png`, implement `ParchmentTheme` and 9-slice quad helpers using VulkanMod's `GuiRenderer`, wire up `ParchmentOptionScreen` with the 7-tab header and blurred background.
2. **Phase 2 — Video Tab Widgets (2–3 days):** Implement all 5 custom widgets (`Slider`, `Segmented`, `Switch`, `Dropdown`, `ActionButton`), bind them to existing `Config` options plus new `FSR 3.1`, `Raytracing`, `GLSL Shaders`, and `LOD Distance` option definitions, and add `nonrt` hardware/build gating.
3. **Phase 3 — Remaining 6 Tabs & Scroll Container (2 days):** Migrate existing VulkanMod `Quality`, `Performance`, and `Advanced` blocks into the parchment row system, then populate `Shaders`, `LODs`, and `Telemetry` tabs.
4. **Phase 4 — Polish & Regression Testing (1–2 days):**
   * Verify pixel-crisp 9-slice corners and text legibility at GUI Scales `1`, `2`, `3`, and `4`, plus `1280x720`, `1920x1080`, and `3440x1440`.
   * Verify Vulkan validation layers (`VK_LAYER_KHRONOS_validation`) report zero scissor-rect out-of-bounds warnings or descriptor leaks when rapidly switching tabs, resizing the window, or triggering `Apply` (swapchain recreation + `shaderc` reload).
   * Verify full keyboard accessibility (`Tab`, Arrow keys, `Enter`/`Space`, `Esc`) and confirm `Raytracing` gracefully locks with a clear explanation on `nonrt` builds or non-RT GPUs.