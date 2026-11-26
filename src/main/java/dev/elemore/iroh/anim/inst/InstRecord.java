package dev.elemore.iroh.anim.inst;

import org.lwjgl.system.MemoryUtil;

/**
 * FWA-6: one instance of the permanent layer as the vertex shader reads it ({@code anim_inst.vsh}, binding 1, one
 * {@code uvec4} per instance, 16 bytes). Pure packing, shared by the game and the tests.
 * <pre>
 *  x: bits 0..11 local position (x | z << 4 | y << 8, AnimSectionMask order), 12..23 model id, 24..31 flags
 *  y: bits 0..15 packed light short (CompressedVertexBuilder.packLight, bit 0 cleared: the model vertex owns the
 *     FSR-Q7b sprite bit), 16..31 pivot height above the block origin, signed, 1/16 block
 *  z: bits 0..15 phase (unorm, one full turn), 16..31 amplitude (unorm of {@link #AMP_MAX} radians)
 *  w: bits 0..15 main sway cycles per {@link InstRules#TIME_WRAP} s, 16..31 cross sway cycles
 * </pre>
 */
public final class InstRecord {
    private InstRecord() {}

    public static final int BYTES = 16;
    public static final int MAX_MODELS = 4096;
    /** largest encodable amplitude, radians (matches anim_inst.vsh) */
    public static final double AMP_MAX = 0.25;

    public static int word0(int localIdx, int model, int flags) {
        return (localIdx & 0xFFF) | (model & 0xFFF) << 12 | (flags & 0xFF) << 24;
    }

    public static int word1(int lightShort, int pivot16) {
        return (lightShort & 0xFFFE) | (Math.max(-32768, Math.min(32767, pivot16)) & 0xFFFF) << 16;
    }

    public static int word2(double phaseTurns, double amplitudeRad) {
        int p = (int) Math.floor(((phaseTurns % 1.0) + 1.0) % 1.0 * 65536.0) & 0xFFFF;
        int a = (int) Math.round(Math.max(0, Math.min(1, amplitudeRad / AMP_MAX)) * 65535.0);
        return p | a << 16;
    }

    public static int word3(int cycles, int crossCycles) {
        return (cycles & 0xFFFF) | (crossCycles & 0xFFFF) << 16;
    }

    public static void put(long ptr, int w0, int w1, int w2, int w3) {
        MemoryUtil.memPutInt(ptr, w0);
        MemoryUtil.memPutInt(ptr + 4, w1);
        MemoryUtil.memPutInt(ptr + 8, w2);
        MemoryUtil.memPutInt(ptr + 12, w3);
    }

    public static int localIdx(int w0) { return w0 & 0xFFF; }

    public static int model(int w0) { return w0 >>> 12 & 0xFFF; }

    public static int light(int w1) { return w1 & 0xFFFF; }

    public static int pivot16(int w1) { return w1 >> 16; }

    public static double amplitude(int w2) { return (w2 >>> 16) / 65535.0 * AMP_MAX; }

    public static double phase(int w2) { return (w2 & 0xFFFF) / 65536.0; }
}
