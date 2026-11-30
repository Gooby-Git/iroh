package dev.elemore.iroh.deferred;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.renderer.ShaderInstance;
import net.vulkanmod.vulkan.Drawer;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;

/**
 * NR-2: entities and block entities as shadow casters, without a second entity render. Between AFTER_OPAQUE_TERRAIN and
 * AFTER_ENTITIES every immediate batch the game draws (BufferUploader.drawWithShader) is recorded when it is an opaque or
 * cutout entity program (blend off, depth write on, a float3 position first and a float2 uv0): the vertex / index buffer
 * ranges it was drawn from (this frame's Drawer buffers: alive until the frame ends), its texture, its model-view. The
 * shadow pass then draws the same ranges into the near cascades with mvp = cascade x inverse(view) x model-view.
 * No allocation per frame (fixed arrays); render thread only. Off: {@link #capturing} stays false (one static read).
 */
public final class ShadowCasters {
    private ShadowCasters() {}

    public static final int MAX = 4096;
    public static volatile boolean capturing;

    static int count, dropped;
    static final long[] vb = new long[MAX], vbOff = new long[MAX], ib = new long[MAX], ibOff = new long[MAX], view = new long[MAX];
    static final int[] indexType = new int[MAX], drawCount = new int[MAX], stride = new int[MAX], uvOffset = new int[MAX];
    static final boolean[] indexed = new boolean[MAX];
    static final VulkanImage[] texture = new VulkanImage[MAX];
    static final float[] modelView = new float[MAX * 16];

    static void begin() {
        for (int i = 0; i < count; i++) texture[i] = null;
        count = dropped = 0;
        capturing = true;
    }

    static void end() {
        capturing = false;
    }

    private static final String[] NOT_CASTERS = {"shadow", "glint", "eyes", "emissive", "decal", "beacon", "energy", "lightning", "leash", "outline", "alpha"};

    /** the program is a shadow caster by its name (cutout / solid entity types; not shadows, glints, eyes, beams, outlines) */
    static boolean casterProgram(String name) {
        if (name == null) return false;
        boolean family = name.startsWith("rendertype_entity_") || name.startsWith("rendertype_armor_cutout") || name.startsWith("rendertype_item_entity");
        if (!family) return false;
        for (String no : NOT_CASTERS)
            if (name.contains(no)) return false;
        return true;
    }

    public static void capture(ShaderInstance shader, VertexFormat format, VertexFormat.Mode mode) {
        if (!Drawer.lastDrawn) return;
        if (mode != VertexFormat.Mode.QUADS && mode != VertexFormat.Mode.TRIANGLES) return;
        if (net.vulkanmod.vulkan.shader.PipelineState.blendInfo.enabled || !net.vulkanmod.vulkan.VRenderSystem.depthMask) return;
        if (!casterProgram(shader.getName())) return;
        if (format.getElements().isEmpty() || format.getElements().get(0) != VertexFormatElement.POSITION || !format.contains(VertexFormatElement.UV0))
            return;
        VulkanImage tex = VTextureSelector.getBoundTexture(0);
        if (tex == null) return;
        if (count >= MAX) {
            dropped++;
            return;
        }
        int i = count++;
        vb[i] = Drawer.lastVb;
        vbOff[i] = Drawer.lastVbOffset;
        indexed[i] = Drawer.lastIndexed;
        ib[i] = Drawer.lastIb;
        ibOff[i] = Drawer.lastIbOffset;
        indexType[i] = Drawer.lastIndexType;
        drawCount[i] = Drawer.lastCount;
        stride[i] = format.getVertexSize();
        uvOffset[i] = format.getOffset(VertexFormatElement.UV0);
        texture[i] = tex;
        view[i] = tex.getImageView();
        RenderSystem.getModelViewMatrix().get(modelView, i * 16);
    }
}
