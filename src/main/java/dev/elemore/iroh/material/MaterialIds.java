package dev.elemore.iroh.material;

/**
 * NR-4: the id contract between the material system and every native render tier (NR-1's G-buffer B, the compose passes,
 * RT hit shading). Fixes RQ-RTPLAN-a: the RT G-buffer's 6-bit material field is too small for modded packs, so the
 * shaders get a 16-bit MATERIAL id per atlas cell instead.
 * <ul>
 *   <li>{@link #DEFAULT} (0) is the plain Lambert / unknown material; every unmapped cell and every overflow sprite uses it.</li>
 *   <li>A sprite id is a dense {@code int} in registration order (CPU side only: names, animation hooks).</li>
 *   <li>Many sprites share one material (identical records are deduplicated), so 65535 ids are enough for any real pack;
 *       a pack that exceeds them degrades the extra sprites to {@link #DEFAULT} and counts them
 *       ({@link MaterialSnapshot#overflowSprites()}) instead of failing.</li>
 *   <li>G-buffer B word 3 (RT-PLAN 2.2, "material id u16 + sprite flags u16"): {@link #packGBuffer}.</li>
 * </ul>
 */
public final class MaterialIds {
    private MaterialIds() {}

    public static final int DEFAULT = 0;
    public static final int MAX = 0xFFFF;
    /** ints per material record in the GPU table (16 bytes, std430 uvec4) */
    public static final int RECORD_INTS = 4;
    public static final int RECORD_BYTES = RECORD_INTS * 4;

    /** G-buffer B word: low 16 bits material id, high 16 bits the record's flags (so a shader can branch without the table). */
    public static int packGBuffer(int materialId, int flags) {
        return (materialId & 0xFFFF) | (flags << 16);
    }

    public static int gbufferMaterial(int word) {
        return word & 0xFFFF;
    }

    public static int gbufferFlags(int word) {
        return word >>> 16;
    }
}
