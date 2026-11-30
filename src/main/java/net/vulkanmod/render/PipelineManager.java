package net.vulkanmod.render;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.RenderType;
import net.vulkanmod.render.chunk.build.thread.ThreadBuilderPack;
import net.vulkanmod.render.shader.ShaderLoadUtil;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;

import java.util.function.Function;

public abstract class PipelineManager {
    public static VertexFormat terrainVertexFormat;

    public static void setTerrainVertexFormat(VertexFormat format) {
        terrainVertexFormat = format;
    }

    static GraphicsPipeline
            terrainShader, terrainShaderEarlyZ,
            fastBlitPipeline, cloudsPipeline;
    /** P2-7a (iroh.terrain.mdi): world-arena terrain (firstInstance = section offset from a frame origin, terrain_world.vsh); null when the vertex format is not the compressed one */
    static GraphicsPipeline terrainWorldShader, terrainWorldShaderEarlyZ;

    private static Function<TerrainRenderType, GraphicsPipeline> shaderGetter;

    public static void init() {
        // Iroh P3-6: FULL pack mode meshes 36-byte sections from the start (restart-only switch); default unchanged
        setTerrainVertexFormat(dev.elemore.iroh.shaderpack.runtime.PackStartup.FULL
                ? CustomVertexFormat.PACK_WIDE_TERRAIN : CustomVertexFormat.COMPRESSED_TERRAIN);
        createBasicPipelines();
        setDefaultShader();
        ThreadBuilderPack.defaultTerrainBuilderConstructor();
    }

    public static void setDefaultShader() {
        setShaderGetter(
                renderType -> renderType == TerrainRenderType.TRANSLUCENT ? (gbufferFrame ? terrainGbTrans : terrainShaderEarlyZ)
                        : gbufferFrame ? (spriteFrame ? terrainGbVoxel : terrainGb) : (spriteFrame ? terrainVoxel : terrainShader));
        defaultGetter = true;
    }

    /** FSR-Q7b: the define of the voxel-reactive terrain variant (terrain.vsh / terrain_world.vsh / terrain.fsh) */
    public static final String VOXEL_SPRITES_DEFINE = "IROH_VOXEL_SPRITES";
    /** FSR-Q7b: voxel-reactive variants of terrain / terrain_world (same json, same names); built the first frame they are wanted */
    static GraphicsPipeline terrainVoxel, terrainWorldVoxel;
    private static boolean voxelFailed;
    /** FSR-Q7b: this world frame draws opaque terrain with the sprite-marker variant (knowledge/fsr.md G.10) */
    private static boolean spriteFrame;

    /**
     * FSR-Q7b, once per world frame (TemporalRuntime, render thread, before terrain): {@code want} = Voxel-Aware reactive mask with a
     * temporal upscaler and the velocity pass this frame. Opaque terrain then draws with the variant that writes the animated-sprite
     * marker into the colour alpha. Returns whether it does: not with another terrain program (mod / pack getter), not without the
     * compressed vertex, not after a failed build (logged once). Default path: nothing is built, the getter is unchanged.
     */
    public static boolean beginSpriteFrame(boolean want) {
        spriteFrame = false;
        if (!want || !defaultGetter || voxelFailed || terrainVertexFormat != CustomVertexFormat.COMPRESSED_TERRAIN)
            return false;
        if (terrainVoxel == null) {
            try {
                terrainVoxel = createPipeline("terrain", terrainVertexFormat, VOXEL_SPRITES_DEFINE);
                if (terrainWorldShader != null)
                    terrainWorldVoxel = createPipeline("terrain_world", terrainVertexFormat, VOXEL_SPRITES_DEFINE);
                net.vulkanmod.Initializer.LOGGER.info("Iroh: voxel reactive mask: sprite-marker terrain variant built (terrain{})",
                        terrainWorldVoxel != null ? " + terrain_world" : "");
            } catch (RuntimeException e) {
                voxelFailed = true;
                if (terrainVoxel != null) terrainVoxel.cleanUp();
                terrainVoxel = terrainWorldVoxel = null;
                net.vulkanmod.Initializer.LOGGER.warn("Iroh: voxel reactive mask: sprite-marker terrain variant failed ({}); no sprite class this session", e.toString());
                return false;
            }
        }
        spriteFrame = true;
        return true;
    }

    /** NR-1: the No-RT G-buffer defines (terrain.vsh/.fsh, terrain_early_z.fsh) */
    public static final String GBUFFER_DEFINE = "IROH_GBUFFER", GBUFFER_TRANSLUCENT_DEFINE = "IROH_GBUFFER_TRANSLUCENT";
    /** NR-1: No-RT G-buffer variants (opaque, opaque + sprite marker, translucent front surface; world-arena twins). Built the first frame they are wanted. */
    static GraphicsPipeline terrainGb, terrainGbVoxel, terrainGbTrans, terrainWorldGb, terrainWorldGbVoxel, terrainWorldGbTrans;
    private static boolean gbufferFailed;
    /** NR-1: this world frame draws terrain with the G-buffer variants */
    private static boolean gbufferFrame;

    /**
     * NR-1, once per world frame before terrain (DeferredRuntime): {@code want} = the No-RT tier runs its G-buffer this frame.
     * Same rules as {@link #beginSpriteFrame}: only with the default terrain getter and the compressed vertex, nothing built
     * on the default path, a failed build is logged once and the tier draws without a G-buffer for the session.
     */
    public static boolean beginGBufferFrame(boolean want) {
        gbufferFrame = false;
        if (!want || !defaultGetter || gbufferFailed || terrainVertexFormat != CustomVertexFormat.COMPRESSED_TERRAIN)
            return false;
        if (terrainGb == null) {
            try {
                String both = GBUFFER_DEFINE + "\n#define " + VOXEL_SPRITES_DEFINE;
                String trans = GBUFFER_DEFINE + "\n#define " + GBUFFER_TRANSLUCENT_DEFINE;
                terrainGb = createGBufferPipeline("terrain", GBUFFER_DEFINE, false);
                terrainGbVoxel = createGBufferPipeline("terrain", both, false);
                terrainGbTrans = createGBufferPipeline("terrain_early_z", trans, true);
                if (terrainWorldShader != null) {
                    terrainWorldGb = createGBufferPipeline("terrain_world", GBUFFER_DEFINE, false);
                    terrainWorldGbVoxel = createGBufferPipeline("terrain_world", both, false);
                    terrainWorldGbTrans = createGBufferPipeline("terrain_world_early_z", trans, true);
                }
                net.vulkanmod.Initializer.LOGGER.info("Iroh: No-RT G-buffer terrain variants built ({} pipelines)", terrainWorldGb != null ? 6 : 3);
            } catch (RuntimeException e) {
                gbufferFailed = true;
                destroyGBufferPipelines();
                net.vulkanmod.Initializer.LOGGER.warn("Iroh: No-RT G-buffer terrain variants failed ({}); the No-RT tier draws without a G-buffer this session", e.toString());
                return false;
            }
        }
        gbufferFrame = true;
        return true;
    }

    /** NR-1: world end (or any exit from the world phase) */
    public static void endGBufferFrame() {
        gbufferFrame = false;
    }

    public static boolean gbufferFrame() {
        return gbufferFrame;
    }

    private static void destroyGBufferPipelines() {
        for (GraphicsPipeline p : new GraphicsPipeline[]{terrainGb, terrainGbVoxel, terrainGbTrans, terrainWorldGb, terrainWorldGbVoxel, terrainWorldGbTrans})
            if (p != null) p.cleanUp();
        terrainGb = terrainGbVoxel = terrainGbTrans = terrainWorldGb = terrainWorldGbVoxel = terrainWorldGbTrans = null;
        gbufferFrame = false;
    }

    /**
     * NR-1: {@code configName}'s json with the material samplers appended (opaque: Sampler3 cell map, Sampler5 _s, Sampler6 _n
     * = bindings 4, 5, 6; translucent: Sampler3 cell map, Sampler4 material table = 4, 5); the same shader files with
     * {@code defines}. The pipeline binds the material textures itself (Pipeline.materialSamplers).
     */
    private static GraphicsPipeline createGBufferPipeline(String configName, String defines, boolean translucent) {
        Pipeline.Builder pipelineBuilder = new Pipeline.Builder(terrainVertexFormat, configName);
        JsonObject config = ShaderLoadUtil.getJsonConfig("basic", configName).deepCopy();
        com.google.gson.JsonArray samplers = config.getAsJsonArray("samplers");
        for (String n : translucent ? new String[]{"Sampler3", "Sampler4"} : new String[]{"Sampler3", "Sampler5", "Sampler6"}) {
            JsonObject o = new JsonObject();
            o.addProperty("name", n);
            samplers.add(o);
        }
        pipelineBuilder.parseBindings(config);
        ShaderLoadUtil.loadShaders(pipelineBuilder, config, configName, "basic", defines);
        GraphicsPipeline p = pipelineBuilder.createGraphicsPipeline();
        p.materialSamplers = translucent ? Pipeline.MATERIAL_TRANSLUCENT : Pipeline.MATERIAL_OPAQUE;
        return p;
    }

    /** FSR-Q7b: world end (or any exit from the world phase): back to the default terrain pipelines */
    public static void endSpriteFrame() {
        spriteFrame = false;
    }

    /** FSR-Q7b: the sprite-marker variant draws this frame */
    public static boolean spriteFrame() {
        return spriteFrame;
    }

    private static void createBasicPipelines() {
        terrainShaderEarlyZ = createPipeline("terrain_early_z" /* lower-case: ResourceLocation rejects "Z" (boot ERROR "Invalid path in mod resource-pack iroh") */, terrainVertexFormat);
        terrainShader = createPipeline("terrain", terrainVertexFormat);
        fastBlitPipeline = createPipeline("blit", CustomVertexFormat.NONE);
        cloudsPipeline = createPipeline("clouds", DefaultVertexFormat.POSITION_COLOR);
        if (terrainVertexFormat == CustomVertexFormat.COMPRESSED_TERRAIN) { // terrain_world.vsh reads the compressed vertex only
            terrainWorldShaderEarlyZ = createPipeline("terrain_world_early_z", terrainVertexFormat);
            terrainWorldShader = createPipeline("terrain_world", terrainVertexFormat);
        }
    }

    private static GraphicsPipeline createPipeline(String configName, VertexFormat vertexFormat) {
        return createPipeline(configName, vertexFormat, null);
    }

    private static GraphicsPipeline createPipeline(String configName, VertexFormat vertexFormat, String define) {
        Pipeline.Builder pipelineBuilder = new Pipeline.Builder(vertexFormat, configName);

        JsonObject config = ShaderLoadUtil.getJsonConfig("basic", configName);
        pipelineBuilder.parseBindings(config);

        ShaderLoadUtil.loadShaders(pipelineBuilder, config, configName, "basic", define);

        return pipelineBuilder.createGraphicsPipeline();
    }

    public static GraphicsPipeline getTerrainShader(TerrainRenderType renderType) {
        return shaderGetter.apply(renderType);
    }

    public static void setShaderGetter(Function<TerrainRenderType, GraphicsPipeline> consumer) {
        shaderGetter = consumer;
        defaultGetter = false; // another terrain program (a mod or pack path): world-arena drawing stays off (P2-7a)
    }

    /** P2-7a: the world-arena terrain pipeline of a layer (translucent: early-Z variant, as {@link #setDefaultShader}); null if unavailable */
    public static GraphicsPipeline getTerrainWorldShader(TerrainRenderType renderType) {
        return renderType == TerrainRenderType.TRANSLUCENT ? (gbufferFrame && terrainWorldGbTrans != null ? terrainWorldGbTrans : terrainWorldShaderEarlyZ)
                : gbufferFrame && terrainWorldGb != null ? (spriteFrame ? terrainWorldGbVoxel : terrainWorldGb) // NR-1
                : (spriteFrame && terrainWorldVoxel != null ? terrainWorldVoxel : terrainWorldShader); // FSR-Q7b
    }

    /** P2-7a: world-arena terrain can draw (compressed vertex format, pipelines built, default terrain shaders) */
    public static boolean terrainWorldAvailable() {
        return terrainWorldShader != null && terrainWorldShaderEarlyZ != null && defaultGetter;
    }

    private static boolean defaultGetter;

    public static GraphicsPipeline getTerrainDirectShader(RenderType renderType) {
        return terrainShader;
    }

    public static GraphicsPipeline getTerrainIndirectShader(RenderType renderType) {
        return terrainShaderEarlyZ;
    }

    public static GraphicsPipeline getFastBlitPipeline() {
        return fastBlitPipeline;
    }

    public static GraphicsPipeline getCloudsPipeline() {
        return cloudsPipeline;
    }

    public static void destroyPipelines() {
        terrainShaderEarlyZ.cleanUp();
        terrainShader.cleanUp();
        fastBlitPipeline.cleanUp();
        cloudsPipeline.cleanUp();
        if (terrainWorldShader != null) terrainWorldShader.cleanUp();
        if (terrainVoxel != null) terrainVoxel.cleanUp();           // FSR-Q7b
        if (terrainWorldVoxel != null) terrainWorldVoxel.cleanUp();
        terrainVoxel = terrainWorldVoxel = null;
        spriteFrame = false;
        if (terrainWorldShaderEarlyZ != null) terrainWorldShaderEarlyZ.cleanUp();
        destroyGBufferPipelines(); // NR-1
        terrainWorldShader = terrainWorldShaderEarlyZ = null;
    }
}
