package dev.elemore.iroh.deferred;

import dev.elemore.iroh.api.FrameStage;
import dev.elemore.iroh.api.IrohFrame;
import dev.elemore.iroh.api.RenderPath;
import dev.elemore.iroh.tier.RenderTier;
import net.vulkanmod.render.PipelineManager;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumSet;

/**
 * NR-1: the No-RT tier's frame (docs/RT-TIERS.md rung 1; knowledge/rt-iroh.md "No-RT (NR-1)").
 * <p>
 * Design (forward-lit colour + side G-buffer): every draw keeps writing the forward colour exactly as in the Off tier;
 * the opaque terrain layers additionally write the opaque G-buffer texel (MRT, a nested phase of the main pass,
 * {@link GBufferTargets}) and the translucent layer the front-surface texel. With every effect off the picture is Off's by
 * construction (the G-buffer variant computes fragColor with the forward code), and nothing a mod draws in between can be
 * overwritten by a deferred resolve. The look passes then work on that picture: E_SKY (AFTER_SKY), E_FOG mountain mist
 * (WORLD_END, alpha blend by depth), E_GRADE (BEFORE_HUD, after the upscaler, hand included). Later rungs relight with the
 * G-buffer as a delta on the forward colour ({@code + albedo * (L_new - L_lightmap)}), which keeps that property.
 * <p>
 * Switches: tier No-RT (iroh.json renderTier / the tier row, hot swap); {@code -Diroh.deferred.effects=sky,fog,grade}
 * (default all three; {@code none} = base only); {@code -Diroh.deferred.gbuffer=false} (no G-buffer: look passes only);
 * {@code -Diroh.deferred.view=albedo|normal|geo|light|relight|material|flags|translucent} (debug view).
 * Off: one volatile read per hook site, nothing allocated, no hook registered.
 */
public final class DeferredRuntime {
    private DeferredRuntime() {}

    static final Logger LOG = LoggerFactory.getLogger("Iroh");
    public static final int E_SKY = 1, E_FOG = 2, E_GRADE = 4;
    static final int EFFECTS = parseEffects(System.getProperty("iroh.deferred.effects", "sky,fog,grade"));
    static final boolean GBUFFER = !"false".equals(System.getProperty("iroh.deferred.gbuffer"));
    /** NR-2: -Diroh.deferred.view=shadow (ShadowPass view pipeline; the G-buffer views are 1..8) */
    static final int VIEW_SHADOW = 9;
    static final int VIEW = parseView(System.getProperty("iroh.deferred.view", ""));
    /** NR-2: -Diroh.deferred.stats=true logs the shadow pass counts every 5 s */
    static final boolean STATS = Boolean.getBoolean("iroh.deferred.stats");

    /** the No-RT tier is selected (tier row / config); read once per hook site */
    private static volatile boolean wanted;
    private static boolean initialised, unsupported, failed;
    private static GBufferTargets targets;
    private static LookPasses look;
    private static ShadowFrame shadows;
    private static IrohFrame.Registration[] hooks;
    /** this world frame: terrain draws the G-buffer variants; which phase is open */
    private static boolean frameGb, opaqueOpen, opaqueDone, transOpen;

    static int parseEffects(String s) {
        int e = 0;
        for (String p : s.toLowerCase(java.util.Locale.ROOT).split("[,; ]+"))
            e |= switch (p) {
                case "sky" -> E_SKY;
                case "fog", "mist" -> E_FOG;
                case "grade" -> E_GRADE;
                case "all" -> E_SKY | E_FOG | E_GRADE;
                default -> 0;
            };
        return e;
    }

    static int parseView(String s) {
        return switch (s) {
            case "albedo" -> 1;
            case "normal" -> 2;
            case "geo" -> 3;
            case "light" -> 4;
            case "relight" -> 5;
            case "material" -> 6;
            case "flags" -> 7;
            case "translucent" -> 8;
            case "shadow" -> VIEW_SHADOW; // NR-2: shadow visibility, tinted per cascade
            default -> 0;
        };
    }

    /** Tier row applier / launch (IrohOptions): render thread. Leaving No-RT frees everything at once. */
    public static void tierChanged(RenderTier tier) {
        boolean on = tier == RenderTier.NO_RT;
        initialised = true;
        if (on == wanted) return;
        wanted = on;
        if (on) install();
        else uninstall();
        LOG.info("Iroh: No-RT tier {} (effects {}, G-buffer {}{})", on ? "on" : "off", effectsString(), GBUFFER ? "on" : "off",
                VIEW != 0 ? ", debug view " + VIEW : "");
    }

    static String effectsString() {
        if (EFFECTS == 0) return "none";
        return ((EFFECTS & E_SKY) != 0 ? "sky " : "") + ((EFFECTS & E_FOG) != 0 ? "fog " : "") + ((EFFECTS & E_GRADE) != 0 ? "grade" : "").trim();
    }

    private static void lazyInit() {
        if (initialised) return;
        initialised = true;
        RenderTier t = RenderTier.parse(dev.elemore.iroh.config.IrohOptions.config().renderTier);
        if (t == RenderTier.NO_RT) tierChanged(t);
    }

    private static void install() {
        if (hooks != null) return;
        EnumSet<RenderPath> raster = EnumSet.of(RenderPath.RASTER);
        hooks = new IrohFrame.Registration[]{
                IrohFrame.addHook(FrameStage.BEFORE_MAIN_PASS, 0, raster, c -> look().beforeMainPass(c)),
                IrohFrame.addHook(FrameStage.AFTER_SKY, 0, raster, c -> look().sky(c)),
                // NR-2: after the LOD composite (priority 0) so the depth copy holds the LODs; entities: before FSR's opaque copy
                IrohFrame.addHook(FrameStage.AFTER_OPAQUE_TERRAIN, 500, raster, c -> shadows().opaqueDone(c, frameGb)),
                IrohFrame.addHook(FrameStage.AFTER_ENTITIES, 0, raster, c -> shadows().entitiesDone(c)),
                // after the LOD composite (AFTER_OPAQUE_TERRAIN at priority 0) only matters for later rungs; mist covers it at WORLD_END
                IrohFrame.addHook(FrameStage.WORLD_END, 1000, raster, DeferredRuntime::worldEnd),
                IrohFrame.addHook(FrameStage.BEFORE_HUD, 1000, raster, c -> look().grade(c)),
        };
    }

    private static void uninstall() {
        if (hooks != null)
            for (IrohFrame.Registration r : hooks) r.close();
        hooks = null;
        release();
    }

    /** Frees the G-buffer images and the look objects (deferred frees). Never inside an open phase. */
    public static void release() {
        closePhases();
        PipelineManager.endGBufferFrame();
        frameGb = false;
        if (targets != null) targets.free();
        if (look != null) look.close();
        look = null;
        if (shadows != null) shadows.close();
        shadows = null;
    }

    static ShadowFrame shadows() {
        if (shadows == null) shadows = new ShadowFrame();
        return shadows;
    }

    static LookPasses look() {
        if (look == null) look = new LookPasses();
        return look;
    }

    /** -Diroh.deferred effects / view, for the look passes */
    static int effects() {
        return EFFECTS;
    }

    // ---------------------------------------------------------------------------------------------------- frame hooks

    /** WorldRenderEvents.START (WorldStages), render thread: the G-buffer variants for this world frame, or not. */
    public static void worldStart() {
        lazyInit();
        frameGb = false;
        opaqueOpen = opaqueDone = transOpen = false;
        if (!wanted) {
            if (PipelineManager.gbufferFrame()) PipelineManager.endGBufferFrame();
            return;
        }
        if (!GBUFFER || unsupported || failed) return;
        if (!(Renderer.getInstance().getMainPass() instanceof DefaultMainPass)) return;
        if (!formatsChecked()) return;
        if (targets == null) targets = new GBufferTargets();
        frameGb = PipelineManager.beginGBufferFrame(true);
    }

    private static boolean formatsChecked;

    private static boolean formatsChecked() {
        if (formatsChecked) return !unsupported;
        formatsChecked = true;
        String why = GBufferFormats.check();
        if (why != null) {
            unsupported = true;
            LOG.warn("Iroh: No-RT G-buffer off on this device ({}); the tier runs its look passes only", why);
        }
        return !unsupported;
    }

    /** WorldRenderer.renderSectionLayer, before the layer's pipeline bind (render thread). */
    public static void beforeLayer(TerrainRenderType type) {
        if (!frameGb || type == null) return;
        try {
            if (type == TerrainRenderType.TRANSLUCENT) {
                if (opaqueOpen) endOpaque();
                if (!transOpen && !net.minecraft.client.Minecraft.useShaderTransparency()) // Fabulous: translucents go to their own target
                    transOpen = mainPass().beginExtraPhase(targets.translucentPhase);
            } else if (!opaqueOpen && !opaqueDone && type.ordinal() <= TerrainRenderType.CUTOUT.ordinal()) {
                opaqueOpen = mainPass().beginExtraPhase(targets.opaquePhase);
            }
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    /** WorldRenderer.renderSectionLayer, after the layer (render thread). */
    public static void afterLayer(TerrainRenderType type) {
        if (!frameGb || type == null) return;
        if (type == TerrainRenderType.TRANSLUCENT && transOpen) {
            transOpen = false;
            mainPass().endExtraPhase();
        }
    }

    /** WorldRenderEvents.BEFORE_ENTITIES (WorldStages): the opaque terrain is done; LODs and entities draw in the plain pass. */
    public static void afterOpaqueTerrain() {
        if (opaqueOpen) endOpaque();
    }

    private static void endOpaque() {
        opaqueOpen = false;
        opaqueDone = true;
        mainPass().endExtraPhase();
    }

    /** api 4 main join (IrohGpuDevice.beginMainRendering): close an open phase so the mod draws into the plain main pass. */
    public static void yieldToJoin() {
        if (!opaqueOpen && !transOpen) return;
        closePhases();
    }

    private static void closePhases() {
        if (opaqueOpen) {
            opaqueOpen = false;
            opaqueDone = true;
        }
        transOpen = false;
        if (Renderer.getInstance() != null && Renderer.getInstance().getMainPass() instanceof DefaultMainPass d && d.extraPhaseOpen())
            d.endExtraPhase();
    }

    private static void worldEnd(dev.elemore.iroh.api.FrameContext c) {
        closePhases();
        PipelineManager.endGBufferFrame();
        boolean gb = frameGb;
        frameGb = false;
        if (gb && VIEW != 0 && VIEW < VIEW_SHADOW) readForView();
        look().worldEnd(c, gb);
    }

    /**
     * Debug view only (production does not sample the G-buffer in NR-1): both images to SHADER_READ_ONLY in one pass
     * break, so the api 4 draw that samples them inside the joined main pass finds them readable (Proctor D, 2026-11-29:
     * sampled in COLOR_ATTACHMENT_OPTIMAL = VUID imageLayout errors). The next phase begin transitions them back.
     */
    private static void readForView() {
        GBufferTargets t = targets;
        if (t == null || t.opaque() == null) return;
        net.vulkanmod.vulkan.texture.VulkanImage.endPassRunResume(() -> {
            try (org.lwjgl.system.MemoryStack st = org.lwjgl.system.MemoryStack.stackPush()) {
                var cb = Renderer.getCommandBuffer();
                for (VulkanImage img : new VulkanImage[]{t.opaque(), t.translucent()})
                    if (img != null && img.getCurrentLayout() != org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED)
                        VulkanImage.transitionLayout(st, cb, img, img.getCurrentLayout(), org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, org.lwjgl.vulkan.VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT);
            }
        });
    }

    private static DefaultMainPass mainPass() {
        return (DefaultMainPass) Renderer.getInstance().getMainPass();
    }

    private static void fail(RuntimeException e) {
        failed = true;
        closePhases();
        PipelineManager.endGBufferFrame();
        frameGb = false;
        LOG.warn("Iroh: No-RT G-buffer off for this session ({}); the tier keeps its look passes", e.toString());
    }

    /** api 4 external textures {@code iroh:gbuffer} / {@code iroh:gbuffer_translucent}: null when not allocated. */
    public static VulkanImage gbufferImage(boolean translucent) {
        GBufferTargets t = targets;
        if (t == null) return null;
        return translucent ? t.translucent() : t.opaque();
    }

    public static boolean active() {
        return wanted;
    }

    public static long gbufferBytes() {
        GBufferTargets t = targets;
        return t == null ? 0 : t.bytes();
    }
}
