package dev.elemore.iroh.deferred;

/**
 * NR-1: the No-RT G-buffer layout, Java twin of {@code assets/vulkanmod/shaders/include/gbuffer.glsl} (bit for bit; the
 * deferredReplay harness renders with the GLSL and decodes with this class). Minecraft-free.
 * <p>
 * Bandwidth budget (formats chosen for it): one RGBA32UI opaque texel (16 B) + one RG32UI translucent texel (8 B) per
 * pixel, written only by terrain (24 B/px storage, the opaque one cleared once per frame). 1440p native (3.69 Mpx): 59 MB
 * opaque + 30 MB translucent = 89 MB per frame, about 13 GB/s at 144 fps with the clear (2% of an RX 9070 XT's 640 GB/s);
 * FSR Quality at 1440p (1.64 Mpx) 39 MB. Depth stays the main depth (format per device, never hard-coded); motion vectors
 * are the velocity image (FSR path), so the G-buffer carries none.
 * <p>
 * Opaque words: x shading normal oct16x2; y albedo sRGB rgb8 | roughness8 (perceptual, GGX alpha = r^2) << 24;
 * z geometric normal oct8x2 | block light8 << 16 | sky light8 << 24; w material id u16 | flags u8 << 16 | LabPBR f0 byte << 24
 * ({@code MaterialIds.packGBuffer(id, flags | f0 << 8)}). Translucent (16-bit channels): x, y normal oct16; z material id; w medium u8 | flags u8 << 8.
 */
public final class GBufferLayout {
    private GBufferLayout() {}

    /** VK_FORMAT_R32G32B32A32_UINT / VK_FORMAT_R16G16B16A16_UINT (R32G32_UINT: lavapipe stores garbage, deferredReplay) */
    public static final int OPAQUE_FORMAT = 107, TRANSLUCENT_FORMAT = 95;
    public static final int OPAQUE_BYTES = 16, TRANSLUCENT_BYTES = 8;

    public static final int F_VALID = 1, F_SPRITE = 2, F_ENTITY = 4, F_LOD = 8, F_AXIS = 16, F_EMISSIVE = 32;
    public static final int MEDIUM_NONE = 0, MEDIUM_WATER = 1, MEDIUM_GLASS = 2, MEDIUM_ICE = 3, MEDIUM_OTHER = 4;

    public static long bytes(int w, int h) {
        return (long) w * h * (OPAQUE_BYTES + TRANSLUCENT_BYTES);
    }

    static int u8(float v) {
        return (int) (Math.min(1f, Math.max(0f, v)) * 255f + 0.5f);
    }

    /** octahedral projection of a unit vector, components in [-1, 1] */
    static float[] oct(float x, float y, float z) {
        float s = Math.abs(x) + Math.abs(y) + Math.abs(z);
        x /= s;
        y /= s;
        z /= s;
        float ox = x, oy = y;
        if (z < 0f) {
            ox = (1f - Math.abs(y)) * (x >= 0f ? 1f : -1f);
            oy = (1f - Math.abs(x)) * (y >= 0f ? 1f : -1f);
        }
        return new float[]{Math.max(-1f, Math.min(1f, ox)), Math.max(-1f, Math.min(1f, oy))};
    }

    static float[] unoct(float ox, float oy) {
        float x = ox, y = oy, z = 1f - Math.abs(ox) - Math.abs(oy);
        if (z < 0f) {
            x = (1f - Math.abs(oy)) * (ox >= 0f ? 1f : -1f);
            y = (1f - Math.abs(ox)) * (oy >= 0f ? 1f : -1f);
        }
        float l = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / l, y / l, z / l};
    }

    public static int oct16(float x, float y, float z) {
        float[] o = oct(x, y, z);
        return (Math.round(o[0] * 32767f) + 32768) | (Math.round(o[1] * 32767f) + 32768) << 16;
    }

    public static float[] unoct16(int v) {
        return unoct(clamp1(((v & 0xFFFF) - 32768f) / 32767f), clamp1(((v >>> 16) - 32768f) / 32767f));
    }

    public static int oct8(float x, float y, float z) {
        float[] o = oct(x, y, z);
        return (Math.round(o[0] * 127f) + 128) | (Math.round(o[1] * 127f) + 128) << 8;
    }

    public static float[] unoct8(int v) {
        return unoct(clamp1(((v & 0xFF) - 128f) / 127f), clamp1((((v >>> 8) & 0xFF) - 128f) / 127f));
    }

    private static float clamp1(float v) {
        return Math.max(-1f, Math.min(1f, v));
    }

    /** {@code gbPackOpaque}: normals are unit vectors {x, y, z}; colours 0..1 */
    public static int[] packOpaque(float[] nShade, float[] nGeo, float[] albedoSrgb, float roughness, float block, float sky,
                                   int materialId, int flags, int f0Byte) {
        return new int[]{
                oct16(nShade[0], nShade[1], nShade[2]),
                u8(albedoSrgb[0]) | u8(albedoSrgb[1]) << 8 | u8(albedoSrgb[2]) << 16 | u8(roughness) << 24,
                oct8(nGeo[0], nGeo[1], nGeo[2]) | u8(block) << 16 | u8(sky) << 24,
                dev.elemore.iroh.material.MaterialIds.packGBuffer(materialId, (flags & 0xFF) | (f0Byte & 0xFF) << 8)};
    }

    public static float[] albedo(int[] g) {
        return new float[]{(g[1] & 0xFF) / 255f, (g[1] >>> 8 & 0xFF) / 255f, (g[1] >>> 16 & 0xFF) / 255f};
    }

    public static float roughness(int[] g) { return (g[1] >>> 24) / 255f; }
    public static float blockLight(int[] g) { return (g[2] >>> 16 & 0xFF) / 255f; }
    public static float skyLight(int[] g) { return (g[2] >>> 24) / 255f; }
    public static int material(int[] g) { return dev.elemore.iroh.material.MaterialIds.gbufferMaterial(g[3]); }
    public static int flags(int[] g) { return g[3] >>> 16 & 0xFF; }
    public static int f0Byte(int[] g) { return g[3] >>> 24; }
    public static boolean valid(int[] g) { return (flags(g) & F_VALID) != 0; }

    /** four 16-bit channels as ints */
    public static int[] packTranslucent(float[] n, int materialId, int medium, int flags) {
        int o = oct16(n[0], n[1], n[2]);
        return new int[]{o & 0xFFFF, o >>> 16, materialId & 0xFFFF, (medium & 0xFF) | (flags & 0xFF) << 8};
    }

    public static int medium(int[] t) { return t[3] & 0xFF; }
    public static int translucentFlags(int[] t) { return t[3] >>> 8 & 0xFF; }
    public static int translucentMaterial(int[] t) { return t[2]; }
    public static float[] translucentNormal(int[] t) { return unoct16(t[0] | t[1] << 16); }
}
