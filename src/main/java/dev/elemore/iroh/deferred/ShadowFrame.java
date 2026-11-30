package dev.elemore.iroh.deferred;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.elemore.iroh.api.FrameContext;
import dev.elemore.iroh.gpu.DepthFormats;
import dev.elemore.iroh.gpu.GpuCore;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.memory.buffer.IndirectBuffer;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * NR-2: the No-RT tier's cascaded sun shadows in the game frame (docs/RT-TIERS.md rung 2; knowledge/rt-iroh.md "No-RT
 * shadows (NR-2)"). Raster path, overworld-like dimensions (sky light, no ceiling), G-buffer frames only.
 * <ol>
 *   <li>AFTER_OPAQUE_TERRAIN (after the LOD composite): fit the cascades, copy the main depth (terrain + LODs), draw every
 *       built section touching a cascade (WorldRenderer.forShadowSections: CPU box test per cascade; per-area indirect
 *       commands of the light-facing buckets) into the four cascades, start capturing entity batches;</li>
 *   <li>AFTER_ENTITIES: replay the captured entity batches into cascades 0 and 1, copy the main depth again, G-buffer to
 *       SHADER_READ_ONLY, then the apply pass (ShadowPass.apply: relight delta on the forward colour) in the main pass.</li>
 * </ol>
 * Translucent terrain, particles, clouds, weather and the hand come later and are not darkened (water then blends over
 * the shadowed bottom). Failures turn shadows off for the session with one log line; the tier keeps its other passes.
 */
final class ShadowFrame implements AutoCloseable {
    private ShadowPass pass;
    private boolean dead, active, loggedArena;
    private int format = -1;
    private final double[] light = new double[3], cam = new double[3], fwd = new double[3];
    private final Matrix4f invView = new Matrix4f(), tmp = new Matrix4f(), mv = new Matrix4f();
    private final float[] mvp = new float[16];
    private final float[] modelViewIn = new float[16];
    /** stats (F3 / log): sections and draws last frame */
    int sectionsLast, terrainDrawsLast, entityDrawsLast;
    boolean lodDrawn;
    private long lastStatsLog;

    static boolean shadowDimension(ClientLevel level) {
        return level.dimensionType().hasSkyLight() && !level.dimensionType().hasCeiling();
    }

    private boolean ready(ShadowSettings.Quality q) {
        if (dead) return false;
        if (pass != null && pass.quality == q) return true;
        if (pass != null) {
            pass.close();
            pass = null;
        }
        try {
            if (format < 0) {
                GpuCore core = GpuCore.get(); // the api 4 target rule (attachment, sampled, transfer): what createTarget accepts
                format = DepthFormats.pickShadow(core.device::supportsDepthTarget);
                DeferredRuntime.LOG.info("Iroh: No-RT shadow cascades {}", format == 0 ? "off (no sampled depth format)" : DepthFormats.name(format));
            }
            if (format == 0) {
                dead = true;
                return false;
            }
            pass = new ShadowPass(GpuCore.get(), q, format, DeferredRuntime.VIEW == DeferredRuntime.VIEW_SHADOW);
            DeferredRuntime.LOG.info("Iroh: No-RT shadows ready ({}, 4 x {}^2 {}, {} MiB)", q, pass.size, DepthFormats.name(format), pass.bytes() >> 20);
            return true;
        } catch (RuntimeException | LinkageError e) {
            return die(e);
        }
    }

    private boolean die(Throwable e) {
        dead = true;
        active = false;
        ShadowCasters.end();
        DeferredRuntime.LOG.warn("Iroh: No-RT shadows off for this session ({})", e.toString());
        if (pass != null) pass.close();
        pass = null;
        return false;
    }

    // ------------------------------------------------------------------------------------------------ AFTER_OPAQUE_TERRAIN

    void opaqueDone(FrameContext c, boolean gbufferFrame) {
        active = false;
        ShadowSettings.Quality q = ShadowSettings.Quality.parse(net.vulkanmod.Initializer.CONFIG.noRtShadows);
        if (q == ShadowSettings.Quality.OFF) {
            if (pass != null) {
                pass.close();
                pass = null;
            }
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (!gbufferFrame || level == null || !shadowDimension(level) || !ready(q)) return;
        WorldRenderer wr = WorldRenderer.getInstance();
        try {
            boolean sun = ShadowMath.lightDir(level.getTimeOfDay(c.partialTick()), ShadowMath.SUN_STEP_DEG, light);
            float k = ShadowMath.strength(light[1], sun ? ShadowSettings.SUN_SHARE : ShadowSettings.MOON_SHARE,
                    level.getRainLevel(c.partialTick()), level.getThunderLevel(c.partialTick()));
            boolean debugView = DeferredRuntime.VIEW == DeferredRuntime.VIEW_SHADOW;
            if (k <= 1e-3f && !debugView) return; // nothing to darken (low sun, storm): no shadow work at all
            var cp = c.cameraPos();
            cam[0] = cp.x();
            cam[1] = cp.y();
            cam[2] = cp.z();
            Matrix4fc v = c.viewMatrix(), p = c.projectionMatrix();
            double fx = -v.m02(), fy = -v.m12(), fz = -v.m22(), fl = Math.sqrt(fx * fx + fy * fy + fz * fz);
            fwd[0] = fx / fl;
            fwd[1] = fy / fl;
            fwd[2] = fz / fl;
            int near = ShadowSettings.distance(net.vulkanmod.Initializer.CONFIG.noRtShadowDistance);
            double last = ShadowSettings.lastFar(near, dev.elemore.iroh.lod.LodFeature.active(), wr.getRenderDistance() * 16);
            pass.fitCascades(cam, fwd, 1.0 / Math.abs(p.m00()), 1.0 / Math.abs(p.m11()), 1.0, near, last, light);
            float[] fog = RenderSystem.getShaderFogColor();
            pass.writeBlock(light, k, fwd, RenderSystem.getShaderFogStart(), RenderSystem.getShaderFogEnd(),
                    RenderSystem.getShaderFogShape().ordinal(), fog[3]);
            GpuCore core = GpuCore.get();
            core.runOutsideMainPass(() -> {
                core.fitPhase(pass.depth0);
                core.fitPhase(pass.depth1);
                core.mainDepthCopy(pass.depth0);
                drawTerrain(wr);
            });
            if (dev.elemore.iroh.lod.LodFeature.active()) // cascade 3: Distant Terrain casts too (its own pass break)
                lodDrawn = dev.elemore.iroh.lod.render.LodHost.drawShadow(pass.viewProj[3], pass.cascades[3], pass.format);
            ShadowCasters.begin();
            active = true;
        } catch (RuntimeException e) {
            die(e);
        }
    }

    private int openCascade = -1;
    private final boolean[] begun = new boolean[ShadowMath.CASCADES];
    private boolean multi, cutoutOk;
    private long atlasView, quadsId;
    private int quadsType;
    private IndirectBuffer ib;
    private VkCommandBuffer cb;

    private final WorldRenderer.ShadowAreaSink sink = this::area;
    private final int[] masks = new int[512];
    private int lightMask;

    /**
     * Facing buckets a caster needs: the faces turned toward the light (+ the UNDEFINED bucket: cross quads, models).
     * Bits as QuadFacing: X_POS 0, X_NEG 1, Y_POS 2, Y_NEG 3, Z_POS 4, Z_NEG 5, UNDEFINED 6.
     */
    static int lightFacingMask(double[] l) {
        int m = 1 << 6;
        double eps = 1e-3;
        if (l[0] > -eps) m |= 1;
        if (l[0] < eps) m |= 1 << 1;
        if (l[1] > -eps) m |= 1 << 2;
        if (l[1] < eps) m |= 1 << 3;
        if (l[2] > -eps) m |= 1 << 4;
        if (l[2] < eps) m |= 1 << 5;
        return m;
    }

    /** Inside a pass break: every cascade cleared and drawn (sections), then the barrier for the apply pass and later passes. */
    private void drawTerrain(WorldRenderer wr) {
        cb = pass.commands();
        pass.raster.beginFrame(GpuCore.get().frameSlot());
        ShadowRaster.barrierBeforeWrite(cb);
        VulkanImage atlas = blockAtlas();
        cutoutOk = atlas != null && atlas.getCurrentLayout() == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
        atlasView = atlas == null ? 0L : atlas.getImageView();
        multi = net.vulkanmod.vulkan.device.IndirectDrawCaps.useTerrainIndirect();
        ib = wr.frameIndirectBuffer();
        var quads = Renderer.getDrawer().getQuadsIndexBuffer().getIndexBuffer();
        quadsId = quads.getId();
        quadsType = quads.indexType.value;
        java.util.Arrays.fill(begun, false);
        openCascade = -1;
        lightMask = lightFacingMask(light);
        terrainDrawsLast = 0;
        int n = ib == null ? -1 : wr.forShadowSections(pass.viewProj, ShadowMath.CASCADES, cam[0], cam[1], cam[2], sink);
        if (n < 0 && !loggedArena) {
            loggedArena = true;
            DeferredRuntime.LOG.info("Iroh: No-RT shadows: terrain casters need the per-area path (terrain.mdi is on): entities and LODs only");
        }
        sectionsLast = Math.max(0, n);
        if (openCascade >= 0) pass.raster.endPass(cb);
        for (int c = 0; c < ShadowMath.CASCADES; c++)
            if (!begun[c]) { // nothing in it: cleared to "lit" all the same
                pass.raster.beginPass(cb, pass.cascadeView(c), pass.size, true);
                pass.raster.endPass(cb);
            }
        if (multi && ib != null) ib.submitUploads();
        ShadowRaster.barrierAfterWrite(cb);
        pass.rawBound();
    }

    private void area(int cascade, DrawBuffers db, int count, int[] idx) {
        if (cascade != openCascade) {
            if (openCascade >= 0) pass.raster.endPass(cb);
            pass.raster.beginPass(cb, pass.cascadeView(cascade), pass.size, true);
            begun[cascade] = true;
            openCascade = cascade;
        }
        java.util.Arrays.fill(masks, 0, count, lightMask);
        var o = db.origin();
        float ox = (float) (o.x + DrawBuffers.POS_OFFSET - cam[0]), oy = (float) (o.y + DrawBuffers.POS_OFFSET - cam[1]),
                oz = (float) (o.z + DrawBuffers.POS_OFFSET - cam[2]);
        var allowed = net.vulkanmod.Initializer.CONFIG.uniqueOpaqueLayer ? TerrainRenderType.COMPACT_RENDER_TYPES : TerrainRenderType.SEMI_COMPACT_RENDER_TYPES;
        for (TerrainRenderType t : TerrainRenderType.VALUES) {
            if (t == TerrainRenderType.TRANSLUCENT || t == TerrainRenderType.TRIPWIRE || !allowed.contains(t)) continue;
            var buf = db.getAreaBuffer(t);
            if (buf == null) continue;
            int draws = db.writePackCommands(count, idx, masks, t);
            if (draws == 0) continue;
            int stride = DrawBuffers.packCommandStride();
            long off = 0;
            if (multi) {
                ib.recordCopyCmd(MemoryUtil.memByteBuffer(DrawBuffers.packCommandPtr(), draws * stride));
                off = ib.getOffset();
            }
            boolean cut = t.alphaCutout > 0f && cutoutOk;
            if (!pass.raster.bindTerrain(cb, cut, atlasView, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)) pass.raster.bindTerrain(cb, false, 0L, 0);
            pass.raster.push(cb, pass.viewProj[cascade], ox, oy, oz, cut ? t.alphaCutout : 0f);
            ShadowRaster.bindBuffers(cb, buf.getId(), 0L, quadsId, 0L, quadsType);
            ShadowRaster.drawIndexed(cb, multi, multi ? ib.getId() : 0L, off, DrawBuffers.packCommandPtr(), draws, stride);
            terrainDrawsLast += multi ? 1 : draws;
        }
    }

    static VulkanImage blockAtlas() {
        var tex = Minecraft.getInstance().getTextureManager().getTexture(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS, null);
        var gl = tex == null ? null : net.vulkanmod.gl.VkGlTexture.getTexture(tex.getId());
        return gl == null ? null : gl.getVulkanImage();
    }

    // ------------------------------------------------------------------------------------------------ AFTER_ENTITIES

    void entitiesDone(FrameContext c) {
        ShadowCasters.end();
        if (!active || pass == null) return;
        active = false;
        try {
            GpuCore core = GpuCore.get();
            invView.set(c.viewMatrix()).invert();
            VulkanImage gb = DeferredRuntime.gbufferImage(false);
            if (gb == null) return;
            core.runOutsideMainPass(() -> {
                drawEntities();
                core.mainDepthCopy(pass.depth1);
                try (MemoryStack st = MemoryStack.stackPush()) { // the opaque G-buffer is read below (NR-1 readForView rule)
                    if (gb.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL && gb.getCurrentLayout() != VK_IMAGE_LAYOUT_UNDEFINED)
                        VulkanImage.transitionLayout(st, Renderer.getCommandBuffer(), gb, gb.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
                                VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
                }
            });
            core.profileBegin(ShadowPass.OWNER, "apply");
            pass.apply(c.projectionMatrix(), c.viewMatrix(), DeferredRuntime.VIEW == DeferredRuntime.VIEW_SHADOW,
                    core.externalTexture("iroh:gbuffer"), core.externalTexture(GpuCore.LIGHTMAP));
            core.profileEnd(ShadowPass.OWNER);
            long now = System.nanoTime();
            if (DeferredRuntime.STATS && now - lastStatsLog > 5_000_000_000L) {
                lastStatsLog = now;
                DeferredRuntime.LOG.info("Iroh: No-RT shadows: {} section-cascades, {} terrain draws, {} entity draws ({} dropped), LODs {}, {} sets refused",
                        sectionsLast, terrainDrawsLast, entityDrawsLast, ShadowCasters.dropped, lodDrawn, pass.raster.setsRefused);
            }
        } catch (RuntimeException e) {
            die(e);
        }
    }

    /** captured entity batches into cascades 0 and 1 (LOAD), inside the pass break */
    private void drawEntities() {
        entityDrawsLast = 0;
        int n = ShadowCasters.count;
        if (n == 0) return;
        VkCommandBuffer cb = pass.commands();
        for (int c = 0; c < 2; c++) {
            pass.raster.beginPass(cb, pass.cascadeView(c), pass.size, false);
            tmp.set(pass.viewProj[c]).mul(invView);
            for (int i = 0; i < n; i++) {
                VulkanImage t = ShadowCasters.texture[i];
                if (t == null || t.getCurrentLayout() != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) continue;
                if (!pass.raster.bindEntity(cb, ShadowCasters.stride[i], ShadowCasters.uvOffset[i], ShadowCasters.view[i], VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)) continue;
                System.arraycopy(ShadowCasters.modelView, i * 16, modelViewIn, 0, 16);
                mv.set(modelViewIn);
                tmp.mul(mv, mv).get(mvp);
                pass.raster.push(cb, mvp, 0, 0, 0, 0.1f);
                ShadowRaster.bindBuffers(cb, ShadowCasters.vb[i], ShadowCasters.vbOff[i], ShadowCasters.indexed[i] ? ShadowCasters.ib[i] : 0L,
                        ShadowCasters.ibOff[i], ShadowCasters.indexType[i]);
                if (ShadowCasters.indexed[i]) vkCmdDrawIndexed(cb, ShadowCasters.drawCount[i], 1, 0, 0, 0);
                else vkCmdDraw(cb, ShadowCasters.drawCount[i], 1, 0, 0);
                entityDrawsLast++;
            }
            pass.raster.endPass(cb);
        }
        ShadowRaster.barrierAfterWrite(cb);
        pass.rawBound();
    }

    @Override
    public void close() {
        ShadowCasters.end();
        active = false;
        if (pass != null) pass.close();
        pass = null;
    }
}
