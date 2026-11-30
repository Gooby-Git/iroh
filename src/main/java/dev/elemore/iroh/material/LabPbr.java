// SPDX-License-Identifier: LGPL-3.0-or-later
// Copyright (c) 2026 ComfyFluffy and contributors (Caustica)
// Derived from Caustica commit 330acd2d: src/main/java/dev/comfyfluffy/caustica/rt/material/RtLabPbr.java (the file has no header;
//   the project licence is LGPL-3.0-or-later, LICENSE.md). Modified by Iroh contributors (NR-4): see the class comment.
package dev.elemore.iroh.material;

/**
 * NR-4: LabPBR 1.3 decoder and encoder for the {@code _s} (specular) and {@code _n} (normal) planes, plus the OldPBR
 * (SEUS-style) variants. Texels are ARGB ints ({@code a << 24 | r << 16 | g << 8 | b}). No allocation: decoders fill a
 * caller-owned out object.
 * <p>
 * Derived from Caustica's {@code rt/material/RtLabPbr.java} (LGPL-3.0-or-later per Caustica's LICENSE.md, commit 330acd2d;
 * the file itself carries no header), copyright ComfyFluffy and contributors. Modification notice: rewritten for byte
 * texels, an out-parameter instead of a record, an encoder, the normal plane, OldPBR, and the conductor tables exposed
 * for upload; the conductor values (complex IOR of the 8 LabPBR metals) are physical constants kept as received.
 * <pre>
 * _s: R perceptual smoothness; G 0..229 dielectric F0 = G/255, 230..237 predefined metal, 238..255 metal with the albedo as F0
 *     (255 is the specified value; 238..254 are reserved and treated the same); B 0..64 porosity = B/64, 65..255 SSS = (B-65)/190;
 *     A 0..254 emission = A/254, 255 none.
 * _n: R,G tangent normal xy (z rebuilt), B ambient occlusion (255 = none), A height (255 = 1.0).
 * </pre>
 * OldPBR (UNVERIFIED layout, from memory of the SEUS pack format): _s R smoothness, G metalness (>= 128 metal, albedo as F0),
 * B emission; _n RGB normal with z in blue, A height, no AO.
 */
public final class LabPbr {
    private LabPbr() {}

    public static final int METAL_FIRST = 230, METAL_LAST = 237, METAL_ALBEDO = 255, METALS = 8;
    public static final String[] METAL_NAMES = {"iron", "gold", "aluminum", "chrome", "copper", "lead", "platinum", "silver"};

    /** Complex index of refraction per metal and RGB channel (n, k). Row = metal 230..237. */
    public static final float[][] METAL_N = {
            {2.9114f, 2.9497f, 2.5845f}, {0.18299f, 0.42108f, 1.3734f}, {1.3456f, 0.96521f, 0.61722f}, {3.1071f, 3.1812f, 2.3230f},
            {0.27105f, 0.67693f, 1.3164f}, {1.9100f, 1.8300f, 1.4400f}, {2.3757f, 2.0847f, 1.8453f}, {0.15943f, 0.14512f, 0.13547f}};
    public static final float[][] METAL_K = {
            {3.0893f, 2.9318f, 2.7670f}, {3.4242f, 2.3459f, 1.7704f}, {7.4746f, 6.3995f, 5.3031f}, {3.3314f, 3.3291f, 3.1350f},
            {3.6092f, 2.6248f, 2.2921f}, {3.5100f, 3.4000f, 3.1800f}, {4.2655f, 3.7153f, 3.1365f}, {3.9291f, 3.1900f, 2.3808f}};

    /** Normal-incidence reflectance of metal {@code metal} (0..7) in channel {@code ch} (0..2). */
    public static float metalF0(int metal, int ch) {
        float n = METAL_N[metal][ch], k = METAL_K[metal][ch];
        float nm1 = n - 1f, np1 = n + 1f;
        return (nm1 * nm1 + k * k) / (np1 * np1 + k * k);
    }

    /** Decoded {@code _s} texel. Roughness is perceptual (1 - smoothness); the GGX alpha is its square. */
    public static final class Specular {
        public float smoothness, roughness, alpha, metalness, f0r, f0g, f0b, emission, sss, porosity;
        /** 0 = dielectric, 1..8 = predefined metal, 9 = albedo-as-F0 metal */
        public int metalId;
    }

    /** Decoded {@code _n} texel. */
    public static final class Normal {
        public float x, y, z, ao, height;
    }

    private static int ch(int argb, int shift) {
        return argb >>> shift & 255;
    }

    public static void decodeSpec(int texel, float albedoR, float albedoG, float albedoB, Specular o) {
        int r = ch(texel, 16), g = ch(texel, 8), b = ch(texel, 0), a = ch(texel, 24);
        o.smoothness = r / 255f;
        o.roughness = 1f - o.smoothness;
        o.alpha = o.roughness * o.roughness;
        if (g <= 229) {
            o.metalness = 0f; o.metalId = 0;
            o.f0r = o.f0g = o.f0b = g / 255f;
        } else if (g <= METAL_LAST) {
            o.metalness = 1f; o.metalId = g - METAL_FIRST + 1;
            o.f0r = metalF0(g - METAL_FIRST, 0); o.f0g = metalF0(g - METAL_FIRST, 1); o.f0b = metalF0(g - METAL_FIRST, 2);
        } else {
            o.metalness = 1f; o.metalId = MaterialRecord.METAL_ALBEDO;
            o.f0r = clamp01(albedoR); o.f0g = clamp01(albedoG); o.f0b = clamp01(albedoB);
        }
        if (b <= 64) { o.porosity = b / 64f; o.sss = 0f; } else { o.porosity = 0f; o.sss = (b - 65) / 190f; }
        o.emission = a == 255 ? 0f : a / 254f;
    }

    /** LabPBR 1.3 {@code _n} texel. z is rebuilt from xy; xy longer than 1 is normalised. */
    public static void decodeNormal(int texel, Normal o) {
        float x = ch(texel, 16) / 255f * 2f - 1f, y = ch(texel, 8) / 255f * 2f - 1f;
        float l2 = x * x + y * y;
        if (l2 > 1f) { float s = (float) (1.0 / Math.sqrt(l2)); x *= s; y *= s; l2 = 1f; }
        o.x = x; o.y = y; o.z = (float) Math.sqrt(1f - l2);
        o.ao = ch(texel, 0) / 255f;
        o.height = ch(texel, 24) / 255f;
    }

    /** OldPBR {@code _s}: R smoothness, G metalness (>= 128 = metal, albedo as F0), B emission, dielectric F0 0.04. */
    public static void decodeSpecOld(int texel, float albedoR, float albedoG, float albedoB, Specular o) {
        int r = ch(texel, 16), g = ch(texel, 8), b = ch(texel, 0);
        o.smoothness = r / 255f; o.roughness = 1f - o.smoothness; o.alpha = o.roughness * o.roughness;
        if (g >= 128) {
            o.metalness = 1f; o.metalId = MaterialRecord.METAL_ALBEDO;
            o.f0r = clamp01(albedoR); o.f0g = clamp01(albedoG); o.f0b = clamp01(albedoB);
        } else {
            o.metalness = 0f; o.metalId = 0; o.f0r = o.f0g = o.f0b = 0.04f;
        }
        o.porosity = 0f; o.sss = 0f; o.emission = b / 255f;
    }

    /** OldPBR {@code _n}: RGB is the normal (z in blue), A the height; no AO. */
    public static void decodeNormalOld(int texel, Normal o) {
        float x = ch(texel, 16) / 255f * 2f - 1f, y = ch(texel, 8) / 255f * 2f - 1f, z = ch(texel, 0) / 255f * 2f - 1f;
        float l2 = x * x + y * y + z * z;
        float s = l2 > 1e-8f ? (float) (1.0 / Math.sqrt(l2)) : 0f;
        o.x = x * s; o.y = y * s; o.z = l2 > 1e-8f ? Math.max(0f, z * s) : 1f;
        o.ao = 1f;
        o.height = ch(texel, 24) / 255f;
    }

    /**
     * Encode a {@code _s} texel. {@code green}: 0..229 F0 byte, 230..237 metal, 255 albedo metal. {@code blue}: porosity 0..64
     * or SSS 65..255 (see {@link #sssByte}). {@code emission}: 0..254, 255 = none.
     */
    public static int encodeSpec(int smoothness, int green, int blue, int emission) {
        return (emission & 255) << 24 | (smoothness & 255) << 16 | (green & 255) << 8 | (blue & 255);
    }

    public static int sssByte(float sss01) {
        return 65 + Math.round(clamp01(sss01) * 190f);
    }

    public static int emissionByte(float emission01) {
        return emission01 <= 0f ? 255 : Math.min(254, Math.round(clamp01(emission01) * 254f));
    }

    public static int encodeNormal(float x, float y, int ao8, int height8) {
        int r = Math.round((clamp(x, -1f, 1f) * 0.5f + 0.5f) * 255f), g = Math.round((clamp(y, -1f, 1f) * 0.5f + 0.5f) * 255f);
        return (height8 & 255) << 24 | r << 16 | g << 8 | (ao8 & 255);
    }

    /** The flat normal texel: xy 128 (decodes to ~0), no AO, no height. */
    public static final int FLAT_NORMAL = 128 << 16 | 128 << 8 | 255;

    static float clamp01(float v) {
        return v < 0f ? 0f : Math.min(v, 1f);
    }

    static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : Math.min(v, hi);
    }
}
