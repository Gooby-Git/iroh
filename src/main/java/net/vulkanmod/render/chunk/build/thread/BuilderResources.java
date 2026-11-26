package net.vulkanmod.render.chunk.build.thread;

import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.build.renderer.BlockRenderer;
import net.vulkanmod.render.chunk.build.renderer.FluidRenderer;
import net.vulkanmod.render.chunk.build.RenderRegion;
import net.vulkanmod.render.chunk.build.color.TintCache;
import net.vulkanmod.render.chunk.build.light.LightMode;
import net.vulkanmod.render.chunk.build.light.LightPipeline;
import net.vulkanmod.render.chunk.build.light.data.ArrayLightDataCache;
import net.vulkanmod.render.chunk.build.light.data.QuadLightData;
import net.vulkanmod.render.chunk.build.light.flat.FlatLightPipeline;
import net.vulkanmod.render.chunk.build.light.smooth.NewSmoothLightPipeline;
import net.vulkanmod.render.chunk.build.light.smooth.SmoothLightPipeline;

public class BuilderResources {
    public final ThreadBuilderPack builderPack = new ThreadBuilderPack();
    public final TintCache tintCache = new TintCache();
    /** HITCH-1: block states of the region being built, reused by every task of this builder (one task at a time). */
    public final net.minecraft.world.level.block.state.BlockState[] regionBlocks = new net.minecraft.world.level.block.state.BlockState[net.vulkanmod.render.chunk.build.RenderRegion.BLOCK_COUNT];

    public final BlockRenderer blockRenderer;
    public final FluidRenderer fluidRenderer;

    public final ArrayLightDataCache lightDataCache = new ArrayLightDataCache();
    public final QuadLightData quadLightData = new QuadLightData();

    private RenderRegion region;

    private int totalBuildTime = 0, buildCount = 0;

    public BuilderResources() {
        LightPipeline flatLightPipeline = new FlatLightPipeline(this.lightDataCache);

        LightPipeline smoothLightPipeline;
        if (Initializer.CONFIG.ambientOcclusion == LightMode.SUB_BLOCK) {
            smoothLightPipeline = new NewSmoothLightPipeline(lightDataCache);
        }
        else {
            smoothLightPipeline = new SmoothLightPipeline(lightDataCache);
        }

        this.blockRenderer = new BlockRenderer(flatLightPipeline, smoothLightPipeline);
        this.fluidRenderer = new FluidRenderer(flatLightPipeline, smoothLightPipeline);

        this.blockRenderer.setResources(this);
        this.fluidRenderer.setResources(this);
    }

    public void update(RenderRegion region, RenderSection renderSection) {
        this.region = region;
        this.blockRenderer.prepareForWorld(region, true);
        // Iroh (P1-6b): face-cull vetoes + leaf culling, read once per mesh task (null = none, zero per-face cost)
        this.blockRenderer.setFaceCullHooks(dev.elemore.iroh.apiimpl.FaceCullHooks.snapshot());
        this.blockRenderer.setShadeHooks(dev.elemore.iroh.apiimpl.ShadeHooks.snapshot()); // Iroh P1-10

        this.lightDataCache.reset(region, renderSection.xOffset(), renderSection.yOffset(), renderSection.zOffset());
    }

    public void clear() {
        builderPack.clearAll();
    }

    /** Upstream VulkanMod babff0c: frees the native builder memory; only after the owning thread has stopped. */
    public void free() {
        builderPack.freeAll();
    }

    public void updateBuildStats(int buildTime) {
        this.buildCount++;
        this.totalBuildTime += buildTime;
    }

    public RenderRegion getRegion() {
        return region;
    }

    public int getTotalBuildTime() {
        return totalBuildTime;
    }

    public int getBuildCount() {
        return buildCount;
    }

    public void resetCounters() {
        totalBuildTime = 0;
        buildCount = 0;
    }
}
