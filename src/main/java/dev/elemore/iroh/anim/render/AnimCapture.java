package dev.elemore.iroh.anim.render;

import net.fabricmc.fabric.api.renderer.v1.material.BlendMode;
import net.fabricmc.fabric.api.renderer.v1.material.RenderMaterial;
import net.fabricmc.fabric.api.renderer.v1.material.ShadeMode;
import net.fabricmc.fabric.api.util.TriState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.build.frapi.mesh.MutableQuadViewImpl;
import net.vulkanmod.render.chunk.build.frapi.render.AbstractBlockRenderContext;
import net.vulkanmod.render.chunk.build.light.LightMode;
import net.vulkanmod.render.chunk.build.light.LightPipeline;
import net.vulkanmod.render.chunk.build.light.data.ArrayLightDataCache;
import net.vulkanmod.render.chunk.build.light.flat.FlatLightPipeline;
import net.vulkanmod.render.chunk.build.light.smooth.NewSmoothLightPipeline;
import net.vulkanmod.render.chunk.build.light.smooth.SmoothLightPipeline;
import net.vulkanmod.render.model.quad.QuadUtils;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.render.vertex.format.I32_SNorm;
import net.vulkanmod.vulkan.util.ColorUtil;

/**
 * FWA-3: runs the section mesher's own per-block path (FRAPI context, the same flat / smooth light pipelines over the same
 * light-data cache, colouring, shade hooks, face-cull hooks, AO start index, FSR-Q7b sprite bit) for ONE block on the
 * render thread, against the live client level, and records the quads into {@link AnimQuads} instead of a section
 * buffer. So the overlay's last frame is exactly what the rebuilt section will contain, AO and tint included (a
 * hand-written flat-light rule would pop on every AO model at the hand-over).
 *
 * <p>Differences from BlockRenderer.renderBlock, on purpose: culling is OFF while recording (a swinging door shows faces
 * that are culled at rest); the at-rest cull result is kept per face ({@link AnimQuads#culledAtRest}) and applied by
 * {@link AnimOverlay} only while a part is at rest. One instance, reused; allocation per call is the result only.
 */
public final class AnimCapture extends AbstractBlockRenderContext {
    private final ArrayLightDataCache lightCache = new ArrayLightDataCache();
    private TerrainRenderType blockLayer;
    private AnimQuads out;
    private final boolean spriteMark = net.vulkanmod.render.PipelineManager.terrainVertexFormat
            == net.vulkanmod.render.vertex.CustomVertexFormat.COMPRESSED_TERRAIN;

    public AnimCapture() {
        super();
        LightPipeline flat = new FlatLightPipeline(this.lightCache);
        LightPipeline smooth = Initializer.CONFIG.ambientOcclusion == LightMode.SUB_BLOCK
                ? new NewSmoothLightPipeline(this.lightCache) : new SmoothLightPipeline(this.lightCache);
        this.setupLightPipelines(flat, smooth);
        this.random = new SingleThreadedRandomSource(42L);
    }

    /** The quads of {@code state} at {@code pos} as the mesher would write them now; null when the model gives none. */
    public AnimQuads capture(BlockAndTintGetter level, BlockState state, BlockPos pos, int blockId) {
        BakedModel model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
        BlockPos at = pos.immutable();
        this.seed = state.getSeed(at);
        this.blockLayer = TerrainRenderType.getRemapped(TerrainRenderType.get(ItemBlockRenderTypes.getChunkRenderType(state)));
        Vec3 off = state.getOffset(level, at);
        AnimQuads q = new AnimQuads(32);
        // the mesher's Vector3f: set(x & 15, y & 15, z & 15) then add(offset), float arithmetic
        q.baseX = (float) (at.getX() & 15) + (float) off.x;
        q.baseY = (float) (at.getY() & 15) + (float) off.y;
        q.baseZ = (float) (at.getZ() & 15) + (float) off.z;
        q.emission = state.getLightEmission();
        q.blockId = blockId;
        for (Direction d : Direction.values())
            q.dirShade[d.get3DDataValue()] = level.getShade(d, true);
        this.out = q;
        this.prepareForWorld(level, false);
        this.setFaceCullHooks(dev.elemore.iroh.apiimpl.FaceCullHooks.snapshot());
        this.setShadeHooks(dev.elemore.iroh.apiimpl.ShadeHooks.snapshot());
        this.lightCache.reset(level, at.getX() & ~15, at.getY() & ~15, at.getZ() & ~15); // BuilderResources.update: section origin
        this.prepareForBlock(state, at, model.useAmbientOcclusion());
        try {
            model.emitBlockQuads(level, state, at, this.randomSupplier, this);
            // faces the mesher culls at rest (culling on, same block, same hooks)
            this.prepareForWorld(level, true);
            this.prepareForBlock(state, at, model.useAmbientOcclusion());
            int mask = 0;
            for (Direction d : Direction.values())
                if (!this.shouldRenderFace(d))
                    mask |= 1 << d.get3DDataValue();
            q.culledAtRest = mask;
        } finally {
            this.out = null;
            this.renderRegion = null;
            this.setFaceCullHooks(null);
            this.setShadeHooks(null);
        }
        return q.count == 0 ? null : q;
    }

    /** BlockRenderer.endRenderQuad + bufferQuad, recording instead of writing a section buffer */
    @Override
    protected void endRenderQuad(MutableQuadViewImpl quad) {
        final RenderMaterial mat = quad.material();
        final int colorIndex = mat.disableColorIndex() ? -1 : quad.colorIndex();
        final TriState aoMode = mat.ambientOcclusion();
        final boolean ao = this.useAO && (aoMode == TriState.TRUE || (aoMode == TriState.DEFAULT && this.defaultAO));
        final boolean emissive = mat.emissive();
        final boolean vanillaShade = mat.shadeMode() == ShadeMode.VANILLA;
        BlendMode blend = mat.blendMode();
        TerrainRenderType layer = blend == BlendMode.DEFAULT ? this.blockLayer
                : TerrainRenderType.getRemapped(TerrainRenderType.get(blend.blockRenderLayer));

        LightPipeline lightPipeline = ao ? this.smoothLightPipeline : this.flatLightPipeline;
        colorizeQuad(quad, colorIndex);
        shadeQuad(quad, lightPipeline, emissive, vanillaShade);

        AnimQuads q = this.out;
        int k = q.add();
        float[] br = this.quadLightData.br;
        int[] lm = this.quadLightData.lm;
        int idx = QuadUtils.getIterationStartIdx(br, lm);
        int spriteBit = 0, lightMask = ~0;
        if (spriteMark) {
            lightMask = ~net.vulkanmod.render.vertex.VertexBuilder.CompressedVertexBuilder.SPRITE_LIGHT_BIT;
            if (layer != TerrainRenderType.TRANSLUCENT && layer != TerrainRenderType.TRIPWIRE
                    && dev.elemore.iroh.upscale.AnimatedSprites.quadAnimated(quad.getU(0), quad.getU(1), quad.getU(2), quad.getU(3),
                    quad.getV(0), quad.getV(1), quad.getV(2), quad.getV(3)))
                spriteBit = net.vulkanmod.render.vertex.VertexBuilder.CompressedVertexBuilder.SPRITE_LIGHT_BIT;
        }
        Vec3i n = quad.getFacingDirection().getNormal();
        q.packedNormal[k] = I32_SNorm.packNormal(n.getX(), n.getY(), n.getZ());
        float u0 = Float.MAX_VALUE, v0 = Float.MAX_VALUE, u1 = -Float.MAX_VALUE, v1 = -Float.MAX_VALUE;
        for (int v = 0; v < 4; v++) {
            int i = k * 4 + v;
            q.pos[i * 3] = quad.getX(idx);
            q.pos[i * 3 + 1] = quad.getY(idx);
            q.pos[i * 3 + 2] = quad.getZ(idx);
            q.color[i] = ColorUtil.ARGB.toRGBA(quad.getColor(idx));
            q.light[i] = (lm[idx] & lightMask) | spriteBit;
            q.uv[i * 2] = quad.getU(idx);
            q.uv[i * 2 + 1] = quad.getV(idx);
            u0 = Math.min(u0, quad.getU(v));
            u1 = Math.max(u1, quad.getU(v));
            v0 = Math.min(v0, quad.getV(v));
            v1 = Math.max(v1, quad.getV(v));
            idx = (idx + 1) & 3;
        }
        q.sprite[k * 4] = u0;
        q.sprite[k * 4 + 1] = v0;
        q.sprite[k * 4 + 2] = u1;
        q.sprite[k * 4 + 3] = v1;
        Direction cull = quad.cullFace();
        q.cull[k] = (byte) (cull == null ? -1 : cull.get3DDataValue());
        q.layer[k] = (byte) layer.ordinal();
        q.tinted[k] = colorIndex >= 0;
        q.shaded[k] = quad.hasShade() && !emissive && !dev.elemore.iroh.rt.game.RtMeshMode.tintOnly;
        q.computeFaceNormal(k);
    }
}
