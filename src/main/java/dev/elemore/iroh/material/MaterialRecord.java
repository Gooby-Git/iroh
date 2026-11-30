package dev.elemore.iroh.material;

/**
 * NR-4: one material as the GPU sees it, 16 bytes (uvec4). All fields are 8-bit unorm unless noted.
 * <pre>
 * w0: smoothness | f0 << 8 | metal << 16 | emission << 24
 * w1: sss | porosity << 8 | ao << 16 | pomDepth << 24   (pomDepth 0 = no real heightmap; the field is named "height")
 * w2: flags (16) | emissiveFraction << 16 | normalStrength << 24
 * w3: ior | emissionR << 8 | emissionG << 16 | emissionB << 24
 * </pre>
 * smoothness is LabPBR's PERCEPTUAL smoothness: perceptual roughness = 1 - smoothness, GGX alpha = roughness^2
 * (see {@link #ggxAlpha()}; the same convention as {@code RtMaterialRules.Surface}). metal: 0 = dielectric, 1..8 = LabPBR
 * predefined metals (iron, gold, aluminum, chrome, copper, lead, platinum, silver), 9 = metal with the albedo as F0.
 * f0 is the dielectric F0 (0..0.9 in LabPBR). emission is the peak emissive level; emissiveFraction the share of texels that emit.
 * emissionRgb is the heuristic emission tint (0 = use the albedo as colour, like LabPBR). ior is 1 + v / 100.
 */
public record MaterialRecord(int smoothness, int f0, int metal, int emission,
                             int sss, int porosity, int ao, int height,
                             int flags, int emissiveFraction, int normalStrength,
                             int ior, int emR, int emG, int emB) {

    public static final int METAL_NONE = 0, METAL_ALBEDO = 9;

    public static final int F_HAS_SPEC = 1;       // a real or heuristic _s plane covers this sprite
    public static final int F_HAS_NORMAL = 1 << 1; // a pack _n plane covers this sprite
    public static final int F_GEN_NORMAL = 1 << 2; // normals generated from albedo luminance (height is not a real heightmap)
    public static final int F_WATER = 1 << 3;
    public static final int F_GLASS = 1 << 4;      // transmissive
    public static final int F_METAL = 1 << 5;
    public static final int F_EMISSIVE = 1 << 6;
    public static final int F_FOLIAGE = 1 << 7;    // leaves / plants: SSS candidates
    public static final int F_ICE = 1 << 8;
    public static final int F_HEURISTIC = 1 << 9;  // values came from the vanilla heuristic table, not a pack
    public static final int F_OLD_PBR = 1 << 10;
    public static final int F_EMISSION_TINT = 1 << 11; // w3 rgb is a colour to use instead of the albedo

    /** Lambert, F0 0.04, no emission: the DEFAULT material. */
    public static final MaterialRecord DEFAULT = new MaterialRecord(0, 10, 0, 0, 0, 0, 255, 0, 0, 0, 0, 50, 0, 0, 0);

    public MaterialRecord {
        smoothness = c8(smoothness); f0 = c8(f0); metal = c8(metal); emission = c8(emission);
        sss = c8(sss); porosity = c8(porosity); ao = c8(ao); height = c8(height);
        flags &= 0xFFFF; emissiveFraction = c8(emissiveFraction); normalStrength = c8(normalStrength);
        ior = c8(ior); emR = c8(emR); emG = c8(emG); emB = c8(emB);
    }

    private static int c8(int v) {
        return v < 0 ? 0 : Math.min(v, 255);
    }

    public float roughness() {
        return 1f - smoothness / 255f;
    }

    public float ggxAlpha() {
        float r = roughness();
        return r * r;
    }

    public boolean has(int flag) {
        return (flags & flag) != 0;
    }

    public MaterialRecord withFlags(int add) {
        return new MaterialRecord(smoothness, f0, metal, emission, sss, porosity, ao, height, flags | add, emissiveFraction,
                normalStrength, ior, emR, emG, emB);
    }

    /** Write the four words at {@code table[index * 4]}. */
    public void pack(int[] table, int index) {
        int o = index * MaterialIds.RECORD_INTS;
        table[o] = smoothness | f0 << 8 | metal << 16 | emission << 24;
        table[o + 1] = sss | porosity << 8 | ao << 16 | height << 24;
        table[o + 2] = flags | emissiveFraction << 16 | normalStrength << 24;
        table[o + 3] = ior | emR << 8 | emG << 16 | emB << 24;
    }

    public static MaterialRecord unpack(int[] table, int index) {
        int o = index * MaterialIds.RECORD_INTS;
        int a = table[o], b = table[o + 1], c = table[o + 2], d = table[o + 3];
        return new MaterialRecord(a & 255, a >>> 8 & 255, a >>> 16 & 255, a >>> 24,
                b & 255, b >>> 8 & 255, b >>> 16 & 255, b >>> 24,
                c & 0xFFFF, c >>> 16 & 255, c >>> 24, d & 255, d >>> 8 & 255, d >>> 16 & 255, d >>> 24);
    }
}
