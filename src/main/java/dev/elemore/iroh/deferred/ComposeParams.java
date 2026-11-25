package dev.elemore.iroh.deferred;

import java.nio.ByteBuffer;

/**
 * NR-1: the compose pass's per-frame parameters (compose.frag {@code Params}, std140, {@link #BYTES} bytes). One instance is
 * reused every frame; {@link #write} stores with absolute puts only (no allocation). Minecraft-free.
 */
public final class ComposeParams {
    public static final int BYTES = 176;
    /** effect bits (compose.frag flags.x) */
    public static final int E_SKY = 1, E_FOG = 2, E_GRADE = 4, E_ALL = E_SKY | E_FOG | E_GRADE;

    /** inverse of the MVP the G-buffer terrain was drawn with, column-major */
    public final float[] invMVP = new float[16];
    public final float[] fogColor = new float[4];
    public float fogStart, fogEnd;
    public int fogShape;
    /** post.comp's g[0..2] (RtLookModel.apply's 12 post floats); the identity grade when the look is off */
    public final float[] post = {0, 0, 0, 0, 1, 1, 0, 0, 1.15f, 0.97f, 16f, 0.20f};
    public int width, height;
    public int effects;
    /** FSR-Q7b voxel frame: compose writes the forward voxel variant's alpha marker */
    public boolean voxelSprites;

    public void write(ByteBuffer b, int o) {
        for (int i = 0; i < 16; i++) b.putFloat(o + i * 4, invMVP[i]);
        for (int i = 0; i < 4; i++) b.putFloat(o + 64 + i * 4, fogColor[i]);
        b.putFloat(o + 80, fogStart).putFloat(o + 84, fogEnd).putFloat(o + 88, fogShape).putFloat(o + 92, 0f);
        for (int i = 0; i < 12; i++) b.putFloat(o + 96 + i * 4, post[i]);
        b.putFloat(o + 144, width).putFloat(o + 148, height).putFloat(o + 152, 1f / Math.max(1, width)).putFloat(o + 156, 1f / Math.max(1, height));
        b.putInt(o + 160, effects).putInt(o + 164, voxelSprites ? 1 : 0).putInt(o + 168, 0).putInt(o + 172, 0);
    }
}
